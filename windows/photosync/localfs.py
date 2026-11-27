"""Local folder: scanning with MD5, and file operations used by the engine."""
import hashlib
import os
import shutil
import sys
import time

from .engine import Entry

SKIP_NAMES = {"desktop.ini", "thumbs.db", ".ds_store", ".nomedia"}
TEMP_SUFFIX = ".photosync-part"


def md5_file(path: str) -> str:
    h = hashlib.md5()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def skipped(name: str) -> bool:
    n = name.lower()
    return n.startswith(".") or n in SKIP_NAMES or n.endswith(TEMP_SUFFIX) or n.endswith(".tmp")


class LocalFS:
    def __init__(self, root: str, state, trash_dir: str = None):
        self.root = os.path.abspath(root)
        self.state = state
        self.trash_dir = trash_dir  # used when the Windows Recycle Bin is unavailable
        self.entries: dict[str, Entry] = {}

    def abspath(self, rel: str) -> str:
        return os.path.join(self.root, *rel.split("/"))

    def scan(self) -> dict:
        if not os.path.isdir(self.root):
            raise FileNotFoundError(f"Sync folder not found: {self.root}")
        out = {}
        for dirpath, dirnames, filenames in os.walk(self.root):
            dirnames[:] = [d for d in dirnames if not skipped(d)]
            for name in filenames:
                if skipped(name):
                    continue
                full = os.path.join(dirpath, name)
                rel = os.path.relpath(full, self.root).replace(os.sep, "/")
                try:
                    st = os.stat(full)
                    md5 = self.state.cached_md5(rel, st.st_size, st.st_mtime_ns)
                    if md5 is None:
                        md5 = md5_file(full)
                        self.state.cache_md5(rel, st.st_size, st.st_mtime_ns, md5)
                except OSError:
                    continue  # file is being written or was just removed; next run gets it
                out[rel] = Entry(md5, st.st_size, st.st_mtime)
        self.state.prune_cache(set(out))
        self.state.commit()
        self.entries = out
        return out

    def entry(self, rel: str) -> Entry:
        return self.entries[rel]

    def temp_path(self, rel: str) -> str:
        p = self.abspath(rel) + TEMP_SUFFIX
        os.makedirs(os.path.dirname(p), exist_ok=True)
        return p

    def finish_download(self, tmp: str, rel: str, md5: str, mtime: float):
        got = md5_file(tmp)
        if got != md5:
            os.remove(tmp)
            raise IOError(f"MD5 mismatch after download ({got} != {md5})")
        if mtime:
            os.utime(tmp, (mtime, mtime))
        dest = self.abspath(rel)
        os.replace(tmp, dest)
        st = os.stat(dest)
        self.state.cache_md5(rel, st.st_size, st.st_mtime_ns, md5)
        self.entries[rel] = Entry(md5, st.st_size, st.st_mtime)

    def move(self, src: str, dst: str):
        s, d = self.abspath(src), self.abspath(dst)
        os.makedirs(os.path.dirname(d), exist_ok=True)
        os.replace(s, d)
        e = self.entries.pop(src)
        st = os.stat(d)
        self.state.cache_md5(dst, st.st_size, st.st_mtime_ns, e.md5)
        self.entries[dst] = e

    def trash(self, rel: str):
        p = self.abspath(rel)
        if not (sys.platform == "win32" and _recycle(p)):
            base = self.trash_dir or os.path.join(self.root, ".photosync-trash")
            dest = os.path.join(base, time.strftime("%Y-%m-%d"), *rel.split("/"))
            os.makedirs(os.path.dirname(dest), exist_ok=True)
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
