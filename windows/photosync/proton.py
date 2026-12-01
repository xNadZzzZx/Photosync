"""Proton Drive as a sync target, through Proton's official command-line tool (proton-drive.exe).

The tool does the encryption and talks to Proton; PhotoSync runs it for each step (list a folder,
upload, download, move, rename, trash) and reads its --json output. Sign-in happens once in the
browser ("proton-drive auth login"); the tool keeps the session in Windows Credential Manager.

Files are compared by MD5 like the NAS: from the local cache, from a shared list in the Proton
folder (.photosync-index.json, written after each sync), by checking Proton's SHA-1 against the
file on this PC, or, as a last resort, by downloading it once. Deleted files go to Proton's trash.
"""
from __future__ import annotations

import hashlib
import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from datetime import datetime

from .engine import Entry
from .safe_paths import relative, segment

INDEX = ".photosync-index.json"


class ProtonError(Exception):
    pass


def _hashes(path):
    md5, sha1 = hashlib.md5(), hashlib.sha1()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            md5.update(b)
            sha1.update(b)
    return md5.hexdigest(), sha1.hexdigest()


def _time(v):
    if not v:
        return 0.0
    if isinstance(v, (int, float)):
        return float(v) / (1000 if v > 1e11 else 1)
    try:
        return datetime.fromisoformat(str(v).replace("Z", "+00:00")).timestamp()
    except ValueError:
        return 0.0


def find_cli(configured=""):
    """proton-drive.exe: the configured path, next to PhotoSync, in Downloads, or on PATH."""
    cands = [configured] if configured else []
    local = os.environ.get("LOCALAPPDATA", "")
    home = os.path.expanduser("~")
    for name in ("proton-drive.exe", "proton-drive"):
        cands += [os.path.join(local, "PhotoSync", "bin", name), os.path.join(home, "Downloads", name),
                  os.path.join(local, "Programs", "proton-drive", name)]
        p = shutil.which(name)
        if p:
            cands.append(p)
    for c in cands:
        if c and os.path.isfile(c):
            return c
    return ""


class Proton:
    known = None        # paths this PC has or synced before: only those need a fingerprint first

    def __init__(self, cli, folder="/my-files/PhotoSync", state=None, local_root=None):
        self.cmd = list(cli) if isinstance(cli, (list, tuple)) else [cli]
        self.folder = "/" + folder.strip("/")
        if not self.folder.startswith("/my-files"):
            self.folder = "/my-files" + self.folder
        self.state = state
        self.local_root = local_root
        self.entries = {}
        self.dirs = set()
        self._index = None
        self._tomb = None
        self._index_changed = False

    # ------------------------------------------------------------------ running the tool
    def _run(self, *args, want_json=True, timeout=1800):
        cmd = self.cmd + list(args) + (["--json"] if want_json else [])
        flags = 0x08000000 if sys.platform == "win32" else 0          # CREATE_NO_WINDOW
        try:
            r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace",
                               timeout=timeout, creationflags=flags)
        except FileNotFoundError:
            raise ProtonError("proton-drive tool not found - run PhotoSync setup")
        except subprocess.TimeoutExpired:
            raise ProtonError(f"Proton Drive did not answer ({args[0]} {args[1] if len(args) > 1 else ''})")
        if r.returncode != 0:
            msg = (r.stderr or r.stdout or "").strip().splitlines()
            msg = msg[-1] if msg else f"exit code {r.returncode}"
            low = msg.lower()
            if ("auth" in low and "login" in low) or "not logged" in low or "sign in" in low or "authenticat" in low:
                msg += " - run PhotoSync setup to sign in to Proton again"
            raise ProtonError(f"Proton Drive: {msg}")
        if not want_json:
            return r.stdout
        out = r.stdout.strip()
        if not out:
            return []
        try:
            return json.loads(out)
        except ValueError:
            start = out.find("[") if out.find("[") >= 0 else out.find("{")
            return json.loads(out[start:]) if start >= 0 else []

    def _path(self, rel):
        return self.folder + ("/" + relative(rel) if rel else "")

    def _list(self, rel_dir):
        return self._run("filesystem", "list", self._path(rel_dir)) or []

    def _rel_of(self, path):
        if path == self.folder:
            return ""
        return path[len(self.folder) + 1:] if path.startswith(self.folder + "/") else None

    def _ensure_dir(self, rel_dir):
        """Creates the folder (and its parents) on Proton when missing."""
        if rel_dir in self.dirs:
            return
        parts = self._path(rel_dir).strip("/").split("/")      # my-files, PhotoSync, album...
        path = "/" + parts[0]
        for p in parts[1:]:
            nxt = path + "/" + p
            rel = self._rel_of(nxt)
            if rel is None or rel not in self.dirs:
                names = {(n.get("name") or {}).get("value") for n in (self._run("filesystem", "list", path) or [])
                         if n.get("type") == "folder"}
                if p not in names:
                    self._run("filesystem", "create-folder", path, p, want_json=False)
                if rel is not None:
                    self.dirs.add(rel)
            path = nxt

    # ------------------------------------------------------------------ shared list
    def _read_index(self):
        if self._index is None:
            self._index = {}
            td = tempfile.mkdtemp(prefix="photosync-proton-")
            try:
                self._run("filesystem", "download", self._path(INDEX), td, "-f", "remove", want_json=False)
                with open(os.path.join(td, INDEX), encoding="utf-8") as f:
                    self._index = json.load(f) or {}
            except (ProtonError, OSError, ValueError):
                pass
            finally:
                shutil.rmtree(td, ignore_errors=True)
            self._tomb = dict(self._index.get("deleted", {}) or {})
        return self._index

    def deleted_md5s(self):
        self._read_index()
        return {v[1] for v in self._tomb.values() if len(v) >= 2 and v[1]}

    def save_index(self):
        if not self._index_changed or not self.entries:
            return
        files = {rel: [str(e.size), str(int(e.mtime)), e.md5] for rel, e in self.entries.items() if e.md5}
        self._index = None
        old_tomb = dict(self._tomb or {})
        deleted = dict(self._read_index().get("deleted", {}) or {})
        deleted.update(old_tomb)
        cutoff = time.time() - 180 * 86400
        deleted = {k: v for k, v in deleted.items() if k not in self.entries and len(v) >= 3 and float(v[2]) > cutoff}
        td = tempfile.mkdtemp(prefix="photosync-proton-")
        try:
            p = os.path.join(td, INDEX)
            with open(p, "w", encoding="utf-8") as f:
                json.dump({"v": 1, "by": socket.gethostname(), "files": files, "deleted": deleted}, f)
            self._run("filesystem", "upload", p, self.folder, "-f", "create-new-revision", "-t", want_json=False)
            self._index_changed = False
        finally:
            shutil.rmtree(td, ignore_errors=True)

    # ------------------------------------------------------------------ the sync's Remote interface
    def list_all(self) -> dict:
        found = []                     # (rel, size, mtime, sha1)
        stack = [""]
        self.dirs = set()
        self._ensure_dir("")            # the PhotoSync folder on Proton (made on first use)
        while stack:
            d = stack.pop()
            for n in self._list(d):
                name = (n.get("name") or {}).get("value")
                if not name:
                    raise ValueError("Incomplete Proton listing: missing filename")
                segment(name)
                if name.startswith("."):
                    continue
                rel = f"{d}/{name}" if d else name
                if n.get("type") == "folder":
                    self.dirs.add(rel)
                    stack.append(rel)
                elif n.get("type") == "file":
                    rev = n.get("activeRevision") or {}
                    size = int(rev.get("claimedSize") or 0)
                    mtime = _time(rev.get("claimedModificationTime")) or _time(n.get("modificationTime"))
                    sha1 = ((rev.get("claimedDigests") or {}).get("sha1") or "").lower()
                    found.append((rel, size, int(mtime), sha1))
        idx_files = None
        self.entries = {}
        for rel, size, mtime, sha1 in found:
            md5 = self.state.remote_md5(rel, size, mtime) if self.state else None
            if not md5:
                if idx_files is None:
                    idx_files = self._read_index().get("files", {}) or {}
                k = idx_files.get(rel)
                if k and len(k) >= 3 and str(k[0]) == str(size) and str(k[1]) == str(mtime):
                    md5 = k[2]
            if not md5 and self.local_root:                     # the same file here? Proton's SHA-1 says so
                lp = os.path.join(self.local_root, *rel.split("/"))
                if sha1 and os.path.isfile(lp) and os.path.getsize(lp) == size:
                    m, s = _hashes(lp)
                    if s == sha1:
                        md5 = m
            if not md5 and (self.known is None or rel in self.known):
                md5 = self._md5_by_download(rel)
            if md5:
                if self.state:
                    self.state.cache_remote_md5(rel, size, mtime, md5)
                self.entries[rel] = Entry("md5:" + md5, size, float(mtime), self._path(rel), md5=md5)
            else:                       # new to this PC: fingerprint learned while downloading
                self.entries[rel] = Entry(f"pending:{size}:{mtime}:{rel}", size, float(mtime), self._path(rel))
        if self.state:
            self.state.commit()
        if len(found) and (idx_files is None or any(e.md5 is None for e in self.entries.values())
                           or len(idx_files or {}) != len(found)):
            self._index_changed = True
        return dict(self.entries)

    def _md5_by_download(self, rel):
        td = tempfile.mkdtemp(prefix="photosync-proton-")
        try:
            self._run("filesystem", "download", self._path(rel), td, "-f", "remove", want_json=False)
            return _hashes(os.path.join(td, rel.rsplit("/", 1)[-1]))[0]
        finally:
            shutil.rmtree(td, ignore_errors=True)

    def entry(self, rel):
        return self.entries[rel]

    def upload(self, local_path, rel, mtime) -> Entry:
        d, name = rel.rsplit("/", 1) if "/" in rel else ("", rel)
        self._ensure_dir(d)
        src, td = local_path, None
        if os.path.basename(local_path) != name:               # the tool keeps the file's own name
            td = tempfile.mkdtemp(prefix="photosync-proton-")
            src = os.path.join(td, name)
            shutil.copy2(local_path, src)
        try:
            self._run("filesystem", "upload", src, self._path(d), "-f", "create-new-revision", want_json=False)
        finally:
            if td:
                shutil.rmtree(td, ignore_errors=True)
        size = os.path.getsize(local_path)
        md5 = _hashes(local_path)[0]
        if self.state:
            self.state.cache_remote_md5(rel, size, int(mtime), md5)
        e = Entry("md5:" + md5, size, float(int(mtime)), self._path(rel), md5=md5)
        self.entries[rel] = e
        self._index_changed = True
        return e

    def download(self, entry: Entry, tmp_path):
        td = tempfile.mkdtemp(prefix="photosync-proton-")
        try:
            self._run("filesystem", "download", entry.id, td, "-f", "remove", want_json=False)
            got = os.path.join(td, entry.id.rsplit("/", 1)[-1])
            if not os.path.isfile(got):
                raise ProtonError("Proton Drive: download produced no file")
            md5 = _hashes(got)[0]
            shutil.move(got, tmp_path)
        finally:
            shutil.rmtree(td, ignore_errors=True)
        if entry.md5 is None:                                   # learned while downloading: remember it
            rel = entry.id[len(self.folder) + 1:]
            if self.state:
                self.state.cache_remote_md5(rel, entry.size, int(entry.mtime), md5)
                self.state.commit()
            self.entries[rel] = Entry("md5:" + md5, entry.size, entry.mtime, entry.id, md5=md5)
            self._index_changed = True

    def trash(self, rel):
        e = self.entries.pop(rel)
        self._run("filesystem", "trash", e.id, want_json=False)          # Proton's trash: restorable there
        self._index_changed = True
        self._read_index()
        if e.md5:
            self._tomb[rel] = [str(e.size), e.md5, str(int(time.time()))]
        if self.state:
            self.state.forget_remote(rel)

    def move(self, src, dst):
        e = self.entries[src]
        sd, sn = src.rsplit("/", 1) if "/" in src else ("", src)
        dd, dn = dst.rsplit("/", 1) if "/" in dst else ("", dst)
        path = e.id
        if sd != dd:
            self._ensure_dir(dd)
            self._run("filesystem", "move", path, self._path(dd), want_json=False)
            path = self._path(f"{dd}/{sn}" if dd else sn)
        if sn != dn:
            self._run("filesystem", "rename", path, dn, want_json=False)
        del self.entries[src]
        self.entries[dst] = Entry(e.hash, e.size, e.mtime, self._path(dst), md5=e.md5)
        if self.state:
            self.state.forget_remote(src)
            if e.md5:
                self.state.cache_remote_md5(dst, e.size, int(e.mtime), e.md5)
        self._index_changed = True

    def logout(self):
        try:
            self.save_index()
        except Exception:
            pass
