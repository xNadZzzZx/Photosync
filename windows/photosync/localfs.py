"""Local folder: scanning with SHA-256 (+ MD5 for the fallback), and file operations used by the engine."""
from __future__ import annotations
import hashlib
import os
import shutil
import stat
import sys
import time
import uuid

from .engine import Entry, same_content
from .safe_paths import relative, segment, redirected, safe_join

SKIP_NAMES = {"desktop.ini", "thumbs.db", ".ds_store", ".nomedia", "@eadir", "#recycle", "#snapshot"}  # + Synology's own
TEMP_SUFFIX = ".photosync-part"


def hash_file(path: str):
    """SHA-256 and MD5 in one read of the file."""
    sha, md5 = hashlib.sha256(), hashlib.md5()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            sha.update(chunk)
            md5.update(chunk)
    return sha.hexdigest(), md5.hexdigest()


def skipped(name: str) -> bool:
    n = name.lower()
    return n.startswith(".") or n in SKIP_NAMES or n.endswith(TEMP_SUFFIX) or n.endswith(".tmp") \
        or n.endswith(".crdownload") or n.endswith(".partial")


class LocalFS:
    def __init__(self, root: str, state, trash_dir: str = None):
        self.root = os.path.abspath(root)
        self.state = state
        self.trash_dir = trash_dir  # used when the Windows Recycle Bin is unavailable
        self.entries: dict[str, Entry] = {}

    def abspath(self, rel: str) -> str:
        return safe_join(self.root, rel)

    migration_mode = False

    def scan(self) -> dict:
        if not os.path.isdir(self.root):
            raise FileNotFoundError(f"Sync folder not found: {self.root}")
        out = {}

        def scan_error(exc):
            # os.walk normally hides listing failures; a partial scan looks like a deletion.
            raise OSError(f"Incomplete local scan: {exc}") from exc

        for dirpath, dirnames, filenames in os.walk(self.root, onerror=scan_error):
            dirnames[:] = [d for d in dirnames if not skipped(d)]
            for d in dirnames:
                segment(d)
                if redirected(os.lstat(os.path.join(dirpath, d))):
                    raise OSError(f"Incomplete local scan: redirected directory {d!r}")
            for name in filenames:
                if skipped(name):
                    continue
                segment(name)
                full = os.path.join(dirpath, name)
                rel = os.path.relpath(full, self.root).replace(os.sep, "/")
                try:
                    st = os.lstat(full)
                    if redirected(st) or not stat.S_ISREG(st.st_mode):
                        raise OSError(f"Not a regular file: {full}")
                    hashes = None if self.migration_mode else self.state.cached_hash(rel, st.st_size, st.st_mtime_ns)
                    if hashes is None:
                        hashes = hash_file(full)
                        after = os.lstat(full)
                        if (redirected(after) or not stat.S_ISREG(after.st_mode)
                                or (st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns)
                                != (after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns, after.st_ctime_ns)):
                            raise OSError(f"File changed while hashing: {full}")
                        self.state.cache_hash(rel, st.st_size, st.st_mtime_ns, *hashes)
                except OSError as exc:
                    raise OSError(f"Incomplete local scan: {full}: {exc}") from exc
                out[rel] = Entry(hashes[0], st.st_size, st.st_mtime, md5=hashes[1])
        self.state.prune_cache(set(out))
        self.state.commit()
        self.entries = out
        return out

    def entry(self, rel: str) -> Entry:
        return self.entries[rel]

    def assert_current(self, rel):
        """Check the actual bytes and path against the last scan, not the hash cache."""
        if not os.path.isdir(self.root):
            raise OSError("Storage unavailable: " + self.root)
        path = self.abspath(rel)
        expected = self.entries.get(rel)
        try:
            before = os.lstat(path)
        except FileNotFoundError:
            if expected is None:
                return
            raise OSError("Local file disappeared since scan: " + rel)
        if expected is None or redirected(before) or not stat.S_ISREG(before.st_mode):
            raise OSError("Local path changed since scan: " + rel)
        sha, md5 = hash_file(path)
        after = os.lstat(path)
        def signature(s):
            return s.st_dev, s.st_ino, s.st_size, s.st_mtime_ns, s.st_ctime_ns
        if redirected(after) or not stat.S_ISREG(after.st_mode) or signature(before) != signature(after):
            raise OSError("Local file changed during verification: " + rel)
        self.state.cache_hash(rel, after.st_size, after.st_mtime_ns, sha, md5)
        if sha != expected.hash or after.st_size != expected.size or after.st_mtime != expected.mtime:
            raise OSError("Local file changed since scan: " + rel)

    def temp_path(self, rel: str) -> str:
        parent = os.path.dirname(self.abspath(rel))
        os.makedirs(parent, exist_ok=True)
        # Unique staging file on the same filesystem as the final destination.
        # Use the normal file-creation mode (subject to umask / inherited ACL)
        # so a NAS-side sync does not unexpectedly make shared files private.
        path = os.path.join(parent, ".photosync-" + uuid.uuid4().hex + TEMP_SUFFIX)
        fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o666)
        os.close(fd)
        return path

    def finish_download(self, tmp: str, rel: str, remote: Entry) -> Entry:
        sha, md5 = hash_file(tmp)
        if not same_content(Entry(sha, md5=md5), remote):
            os.remove(tmp)
            raise IOError(f"hash mismatch after download ({sha} != {remote.hash})")
        if remote.mtime:
            os.utime(tmp, (remote.mtime, remote.mtime))
        dest = self.abspath(rel)
        self.assert_current(rel)
        self._place(tmp, dest)
        st = os.stat(dest)
        self.state.cache_hash(rel, st.st_size, st.st_mtime_ns, sha, md5)
        e = Entry(sha, st.st_size, st.st_mtime, md5=md5)
        self.entries[rel] = e
        return e

    def _place(self, src, dest):
        if self.migration_mode:
            if os.path.lexists(dest):
                raise FileExistsError(f"File appeared during migration: {dest}")
            os.rename(src, dest)  # Windows refuses to replace an existing destination
        else:
            os.replace(src, dest)

    def move(self, src: str, dst: str):
        s, d = self.abspath(src), self.abspath(dst)
        os.makedirs(os.path.dirname(d), exist_ok=True)
        if dst in self.entries:
            raise OSError("Move destination already existed: " + dst)
        self.assert_current(dst)
        self.assert_current(src)
        # On Windows rename refuses an existing destination; on POSIX use a
        # no-clobber hard link then unlink, for moves within this filesystem.
        if os.name == "nt":
            os.rename(s, d)
        else:
            os.link(s, d)
            os.unlink(s)
        e = self.entries.pop(src)
        st = os.stat(d)
        self.state.cache_hash(dst, st.st_size, st.st_mtime_ns, e.hash, e.md5)
        self.entries[dst] = e

    def trash(self, rel: str):
        p = self.abspath(rel)
        self.assert_current(rel)
        if not (sys.platform == "win32" and _recycle(p)):
            base = self.trash_dir or os.path.join(self.root, ".photosync-trash")
            dest = safe_join(base, time.strftime("%Y-%m-%d") + "/" + rel)
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            if os.path.lexists(dest):
                dest = os.path.join(os.path.dirname(dest), uuid.uuid4().hex + "_" + os.path.basename(dest))
            shutil.move(p, dest)
        self.entries.pop(rel, None)


def _recycle(path: str) -> bool:
    """Send a file to the Windows Recycle Bin."""
    import ctypes
    from ctypes import wintypes

    class SHFILEOPSTRUCTW(ctypes.Structure):
        _fields_ = [("hwnd", wintypes.HWND), ("wFunc", wintypes.UINT),
                    ("pFrom", wintypes.LPCWSTR), ("pTo", wintypes.LPCWSTR),
                    ("fFlags", ctypes.c_uint16), ("fAnyOperationsAborted", wintypes.BOOL),
                    ("hNameMappings", ctypes.c_void_p), ("lpszProgressTitle", wintypes.LPCWSTR)]
    FO_DELETE, FOF_ALLOWUNDO, FOF_NOCONFIRMATION, FOF_SILENT, FOF_NOERRORUI = 3, 0x40, 0x10, 0x4, 0x400
    op = SHFILEOPSTRUCTW(None, FO_DELETE, os.path.abspath(path) + "\0", None,
                         FOF_ALLOWUNDO | FOF_NOCONFIRMATION | FOF_SILENT | FOF_NOERRORUI, False, None, None)
    return ctypes.windll.shell32.SHFileOperationW(ctypes.byref(op)) == 0 and not os.path.exists(path)
