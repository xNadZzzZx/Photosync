"""PhotoSync for the Synology NAS: keeps a folder on the NAS in two-way sync with Proton Drive.

Run by DSM's Task Scheduler (no Docker, no SSH needed):

    python3 /volume1/photo/photosync-nas.pyz /volume1/photo/PhotoSync

It downloads Proton's official proton-drive tool for the NAS's processor by itself. The first run
writes a sign-in link into "PhotoSync NAS - status.txt" next to the synced folder: open it on any
phone or PC and sign in to Proton. Every run after that syncs and writes the result into that file.
Photos deleted on Proton go to the NAS Recycle Bin (#recycle); photos deleted on the NAS go to
Proton's trash.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import platform
import re
import stat
import subprocess
import sys
import time
import traceback
import urllib.request

from photosync.engine import plan, execute, check_safety, skip_deleted, MassDeleteError
from photosync.localfs import LocalFS
from photosync.proton import Proton, ProtonError
from photosync.state import State
from photosync.version import VERSION

INDEX_URL = "https://proton.me/download/drive/cli/index.html"


class Run:
    def __init__(self, folder, proton_folder, data=None):
        self.folder = os.path.abspath(folder).rstrip("/")
        share_root = self.folder.count("/") <= 2                       # e.g. /volume1/FoneSync (a whole shared folder)
        # the status file goes next to the synced folder; for a whole shared folder, inside it as a hidden file
        self.share = self.folder if share_root else os.path.dirname(self.folder)
        prefix = "." if share_root else ""
        self.data = data or os.path.join(self.share, ".photosync-nas")  # hidden, never synced
        self.status_file = os.path.join(self.share, prefix + "PhotoSync NAS - status.txt")
        self.allow_file = os.path.join(self.share, prefix + "PhotoSync NAS - allow deletes.txt")
        self.key = hashlib.sha1(self.folder.encode()).hexdigest()[:10]  # one history per synced folder
        self.proton_folder = proton_folder
        os.makedirs(self.data, exist_ok=True)
        os.chmod(self.data, 0o700)
        self.cli = os.path.join(self.data, "proton-drive")
        self.log_lines = []
        os.environ["PROTON_DRIVE_CACHE_DIR"] = os.path.join(self.data, "proton")
        os.environ["PROTON_DRIVE_CREDENTIALS_STORE"] = "unsafe_file"   # DSM has no keychain

    # ------------------------------------------------------------------ status file and log
    def log(self, msg):
        line = time.strftime("%Y-%m-%d %H:%M ") + f"[{os.path.basename(self.folder)}] " + msg
        print(line, flush=True)
        self.log_lines.append(line)
        with open(os.path.join(self.data, "log.txt"), "a", encoding="utf-8") as f:
            f.write(line + "\n")

    def status(self, headline, extra=""):
        try:
            with open(os.path.join(self.data, "log.txt"), encoding="utf-8") as f:
                tail = f.readlines()[-40:]
        except OSError:
            tail = []
        with open(self.status_file, "w", encoding="utf-8") as f:
            f.write(f"PhotoSync NAS {VERSION} - Proton Drive sync\n")
            f.write(f"Folder: {self.folder}  <->  Proton Drive {self.proton_folder}\n\n")
            f.write(headline + "\n")
            if extra:
                f.write("\n" + extra + "\n")
            f.write("\n---- recent log ----\n" + "".join(tail))

    # ------------------------------------------------------------------ Proton's tool
    def ensure_cli(self):
        if os.path.isfile(self.cli) and self._works():
            return
        m = platform.machine().lower()
        arches = {"x86_64": ["linux-x64", "linux-x64-baseline"], "amd64": ["linux-x64", "linux-x64-baseline"],
                  "aarch64": ["linux-arm64"], "arm64": ["linux-arm64"]}.get(m)
        if not arches:
            raise SystemExit(f"This NAS's processor ({m}) isn't supported by Proton's tool.")
        page = urllib.request.urlopen(INDEX_URL, timeout=60).read().decode("utf-8", "replace")
        for arch in arches:
            found = re.findall(r"https://proton\.me/download/drive/cli/(\d+(?:\.\d+)+)/" + re.escape(arch)
                               + r"/proton-drive\b[^0-9a-f]*([0-9a-f]{128})?", page)
            if not found:
                continue
            found.sort(key=lambda x: [int(p) for p in x[0].split(".")])
            ver, sha = found[-1]
            url = f"https://proton.me/download/drive/cli/{ver}/{arch}/proton-drive"
            self.log(f"Downloading Proton's tool {ver} ({arch})")
            data = urllib.request.urlopen(url, timeout=300).read()
            if sha and hashlib.sha512(data).hexdigest() != sha:
                raise SystemExit("Proton's tool didn't match its published checksum; not using it.")
            tmp = self.cli + ".part"
            with open(tmp, "wb") as f:
                f.write(data)
            os.chmod(tmp, os.stat(tmp).st_mode | stat.S_IXUSR | stat.S_IXGRP)
            os.replace(tmp, self.cli)
            if self._works():
                return
            self.log(f"{arch} build doesn't run on this NAS, trying the next one")
        raise SystemExit("Couldn't get a working copy of Proton's tool for this NAS.")

    def _works(self):
        try:
            return subprocess.run([self.cli, "version"], capture_output=True, timeout=60).returncode == 0
        except (OSError, subprocess.TimeoutExpired):
            return False

    def signed_in(self):
        try:
            Proton(self.cli, self.proton_folder)._run("filesystem", "list", "/my-files")
            return True
        except ProtonError:
            return False

    def sign_in(self):
        """Puts the sign-in link in the status file and waits (up to 20 minutes) for you to use it."""
        p = subprocess.Popen([self.cli, "auth", "login", "--json"], stdout=subprocess.PIPE,
                             stderr=subprocess.STDOUT, text=True)
        url = None
        t0 = time.time()
        for line in p.stdout:
            m = re.search(r"https://\S+", line)
            if m and not url:
                url = m.group(0).rstrip('"}')
                self.status("ACTION NEEDED: sign in to Proton Drive",
                            "Open this link on your phone or PC and sign in (it's Proton's own page):\n\n"
                            f"    {url}\n\nThis run waits 20 minutes for you. If it runs out, the next "
                            "scheduled run makes a new link here.")
                self.log("Waiting for Proton sign-in (link in the status file)")
                break
            if time.time() - t0 > 120:
                break
        try:
            p.wait(timeout=20 * 60)
        except subprocess.TimeoutExpired:
            p.kill()
            self.status("Not signed in to Proton Drive yet - the sign-in link expired.",
                        "The next scheduled run makes a new link here.")
            return False
        return self.signed_in()

    # ------------------------------------------------------------------ one sync pass
    def sync(self):
        old = os.path.join(self.data, "state.db")                      # (1.4.45 kept one file for the photo folder)
        db_path = os.path.join(self.data, f"state-{self.key}.db")
        if os.path.exists(old) and not os.path.exists(db_path) and not self.folder.count("/") <= 2:
            os.replace(old, db_path)
        db = State(db_path)
        try:
            ts = db.target("proton")
            trash = (os.path.join(self.folder, "#recycle") if self.share == self.folder        # = NAS Recycle Bin
                     else os.path.join(self.share, "#recycle", os.path.basename(self.folder)))
            local = LocalFS(self.folder, db, trash)
            remote = Proton(self.cli, self.proton_folder, ts, local_root=self.folder)
            try:
                L, S = local.scan(), ts.all()
                remote.known = set(L) | set(S)
                R = remote.list_all()
                actions = plan(L, R, S, ts.md5s())
                if any(a.kind == "upload" and a.path not in S for a in actions):
                    actions = skip_deleted(actions, L, R, S, remote.deleted_md5s())
                allow = os.path.exists(self.allow_file)
                if not allow:
                    check_safety(actions, max(len(S), 1), 20, 0.25)
                # Consume the explicit one-shot marker before execution, even if a crash interrupts sync.
                if allow:
                    os.remove(self.allow_file)
                counts = execute(actions, local, remote, ts, "NAS", time.strftime("%Y%m%d-%H%M"), self.log)
                counts.pop("record", None)
                counts.pop("forget", None)
                names = {"upload": "uploaded to Proton", "download": "downloaded to the NAS",
                         "delete_remote": "deleted on Proton (in its trash)",
                         "delete_local": "deleted on the NAS (in its Recycle Bin)",
                         "move_local": "moved on the NAS", "move_remote": "moved on Proton",
                         "conflict": "changed in both places (both kept)", "errors": "problems (see log)"}
                words = ", ".join(f"{v} {names.get(k, k)}" for k, v in sorted(counts.items())) or "up to date"
                self.log(f"Proton Drive: {words}")
                self.status(f"OK - last sync {time.strftime('%Y-%m-%d %H:%M')}: {words}",
                            f"{len(L)} files on the NAS. Deleted photos: from Proton -> NAS Recycle Bin, "
                            "from the NAS -> Proton's trash.")
            finally:
                remote.logout()
        except MassDeleteError as e:
            self.log(f"Paused: {e}")
            self.status("PAUSED - many photos would be deleted at once.",
                        f"{e}\n\nIf that was you, create an empty file named\n    {os.path.basename(self.allow_file)}\n"
                        f"in {self.share} (e.g. with File Station). The next run goes ahead and removes the file.")
        finally:
            db.close()


def main():
    here = os.path.dirname(os.path.abspath(sys.argv[0]))
    ap = argparse.ArgumentParser(description="PhotoSync NAS: two-way sync of a NAS folder with Proton Drive")
    ap.add_argument("folder", nargs="?", default=os.path.join(here, "PhotoSync"),
                    help="the folder on the NAS to sync (default: PhotoSync next to this file)")
    ap.add_argument("--proton-folder", default=None,
                    help="folder in Proton Drive (default: /my-files/<name of the NAS folder>)")
    ap.add_argument("--data", default=None,
                    help="where the Proton tool and sign-in are kept; point a second task at the first one's "
                         ".photosync-nas folder to reuse its sign-in")
    a = ap.parse_args()
    if not os.path.isdir(a.folder):
        raise SystemExit(f"Folder not found: {a.folder}")
    r = Run(a.folder, a.proton_folder or "/my-files/" + os.path.basename(os.path.abspath(a.folder).rstrip("/")), a.data)
    lock = os.path.join(r.data, f"running-{r.key}.lock")
    if os.path.exists(lock) and time.time() - os.path.getmtime(lock) < 6 * 3600:
        print("Another run is still going; skipping.")
        return
    open(lock, "w").close()
    try:
        r.ensure_cli()
        if not r.signed_in() and not r.sign_in():
            return
        r.sync()
    except SystemExit as e:
        r.log(str(e))
        r.status("PROBLEM: " + str(e))
    except Exception as e:                     # keep the reason visible for the next look at the status file
        r.log("Failed: " + str(e))
        r.status("PROBLEM - will retry at the next scheduled run: " + str(e), traceback.format_exc())
    finally:
        try:
            os.remove(lock)
        except OSError:
            pass


if __name__ == "__main__":
    main()
