"""Read-only FoneSync file catalogue. Never changes sync history or library files."""
from dataclasses import dataclass
from datetime import datetime
import os
import stat
import time
from .gallery_model import is_link, private_name, IMAGES, VIDEOS

TYPES = ("All files", "PDF", "Word", "Excel", "PowerPoint", "Pictures", "Videos", "Text", "E-mail", "Archives", "Other")
EXTENSIONS = {
    "PDF": {"pdf"}, "Word": {"doc", "docx", "odt", "rtf"},
    "Excel": {"xls", "xlsx", "xlsm", "ods", "csv"},
    "PowerPoint": {"ppt", "pptx", "odp"},
    "Pictures": IMAGES, "Videos": VIDEOS,
    "Text": {"txt", "md", "log", "json", "xml", "ini", "yaml", "yml"},
    "E-mail": {"eml", "msg"}, "Archives": {"zip", "rar", "7z", "tar", "gz"},
}

@dataclass(frozen=True)
class FileEntry:
    relative: str
    path: str
    modified: float
    size: int
    stamp: int
    device: int
    inode: int
    changed: int

    @property
    def name(self):
        return self.relative.rsplit("/", 1)[-1]

    @property
    def folder(self):
        return self.relative.rpartition("/")[0] or "(Library root)"

    @property
    def kind(self):
        ext = self.name.rpartition(".")[2].casefold()
        return next((k for k, exts in EXTENSIONS.items() if ext in exts), "Other")


def scan_files(root):
    root = os.path.abspath(root)
    if not os.path.isdir(root) or is_link(root):
        raise OSError("FoneSync folder is unavailable or is a link: " + root)
    out = []
    def fail(exc):
        raise exc
    for directory, dirs, names in os.walk(root, followlinks=False, onerror=fail):
        dirs[:] = [n for n in dirs if not private_name(n) and not is_link(os.path.join(directory,n))]
        for name in names:
            if private_name(name):
                continue
            path = os.path.join(directory,name)
            try:
                if is_link(path):
                    continue
                s = os.stat(path)
            except FileNotFoundError:
                continue
            if stat.S_ISREG(s.st_mode):
                out.append(FileEntry(os.path.relpath(path,root).replace(os.sep,"/"),path,s.st_mtime,s.st_size,s.st_mtime_ns,s.st_dev,s.st_ino,s.st_ctime_ns))
    return out


def filter_files(items, query="", kind="All files", folder="", days=0, sort="Newest first", now=None):
    q = query.strip().casefold()
    cutoff = (time.time() if now is None else now) - days*86400 if days else None
    out = [x for x in items if (not q or q in x.relative.casefold())
           and (kind == "All files" or x.kind == kind)
           and (not folder or x.folder == folder or x.folder.startswith(folder+"/"))
           and (cutoff is None or x.modified >= cutoff)]
    if sort == "Name A-Z":
        key = lambda x: (x.name.casefold(),x.relative.casefold())
    elif sort == "Largest files":
        key = lambda x: (-x.size,x.relative.casefold())
    elif sort == "Folder":
        key = lambda x: (x.folder.casefold(),x.name.casefold())
    elif sort == "Oldest first":
        key = lambda x: (x.modified,x.relative.casefold())
    else:
        key = lambda x: (-x.modified,x.relative.casefold())
    return sorted(out,key=key)


def size_label(n):
    for unit in ("B","KB","MB","GB"):
        if n < 1024 or unit == "GB":
            return f"{n:.0f} {unit}" if unit == "B" else f"{n:.1f} {unit}"
        n /= 1024
