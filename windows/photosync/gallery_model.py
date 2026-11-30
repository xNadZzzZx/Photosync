"""Read-only Windows gallery catalogue; independent of synchronization state."""
from dataclasses import dataclass
from datetime import datetime
import os
import stat
import time
from .localfs import skipped

IMAGES = frozenset("jpg jpeg png gif webp heic heif bmp dng avif".split())
VIDEOS = frozenset("mp4 mov 3gp mkv webm avi m4v 3g2".split())
PRIVATE = frozenset(("locked", "photosync-locked", "photosync-trash"))


@dataclass(frozen=True)
class Media:
    relative: str
    path: str
    modified: float
    size: int
    video: bool
    stamp: int

    @property
    def name(self):
        return self.relative.rsplit("/", 1)[-1]

    @property
    def album(self):
        return self.relative.rpartition("/")[0] or "(Library root)"


def private_name(name):
    return skipped(name) or name.casefold() in PRIVATE


def is_link(path):
    # Junctions and other Windows reparse points must not expose outside folders.
    s = os.lstat(path)
    return stat.S_ISLNK(s.st_mode) or bool(getattr(s, "st_file_attributes", 0) & 0x400)


def scan_library(root):
    if not os.path.isdir(root):
        raise OSError("Photo library is unavailable: " + root)
    root = os.path.abspath(root)
    if is_link(root):
        raise OSError("Select a real photo library folder, not a link or junction.")
    out = []
    def fail(exc):
        raise exc
    for directory, dirs, names in os.walk(root, onerror=fail, followlinks=False):
        if any(n.casefold() == ".nomedia" for n in names):
            dirs[:] = []
            continue
        dirs[:] = [n for n in dirs if not private_name(n) and not is_link(os.path.join(directory, n))]
        for name in names:
            if private_name(name):
                continue
            ext = name.rpartition(".")[2].lower()
            if ext not in IMAGES and ext not in VIDEOS:
                continue
            path = os.path.join(directory, name)
            try:
                if is_link(path):
                    continue
                s = os.stat(path)
            except FileNotFoundError:
                continue  # a concurrent sync removed a file; gallery refresh is non-destructive
            if not stat.S_ISREG(s.st_mode):
                continue
            relative = os.path.relpath(path, root).replace(os.sep, "/")
            out.append(Media(relative, path, s.st_mtime, s.st_size, ext in VIDEOS, s.st_mtime_ns))
    return out


def select_media(items, section="Pictures", query="", album="", favourites=(), sort="Newest first", now=None):
    needle = query.strip().casefold()
    result = []
    for item in items:
        if section == "Videos" and not item.video:
            continue
        if section == "Favourites" and item.relative not in favourites:
            continue
        if section == "Recent" and item.modified < (time.time() if now is None else now) - 7 * 86400:
            continue
        if album and item.album != album:
            continue
        if needle and needle not in item.relative.casefold():
            continue
        result.append(item)
    if sort == "Name A-Z":
        return sorted(result, key=lambda x: (x.name.casefold(), x.relative.casefold()))
    if sort == "Largest files":
        return sorted(result, key=lambda x: (-x.size, x.relative.casefold()))
    return sorted(result, key=lambda x: ((x.modified if sort == "Oldest first" else -x.modified), x.relative.casefold()))


def albums(items):
    groups = {}
    for item in select_media(items):
        groups.setdefault(item.album, []).append(item)
    return sorted(groups.items(), key=lambda g: (g[0].rsplit("/", 1)[-1].casefold() != "camera",
                                                   -g[1][0].modified, g[0].casefold()))


def date_group(item, group):
    if group == "None":
        return ""
    return datetime.fromtimestamp(item.modified).strftime({"Day": "%Y-%m-%d", "Month": "%Y-%m", "Year": "%Y"}[group])
