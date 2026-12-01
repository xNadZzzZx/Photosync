"""Read-only Windows gallery catalogue; independent of synchronization state."""
from dataclasses import dataclass
from datetime import datetime
import os
import re
import sqlite3
from functools import lru_cache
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
    captured: float = 0
    added: float = 0
    import_seq: int = 0
    imported_ns: int = 0
    device: int = 0
    inode: int = 0
    changed: int = 0

    @property
    def taken(self):
        return self.captured or self.modified

    @property
    def date_added(self):
        return self.added or self.modified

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


_NAME_DATE = re.compile(r"(?<!\d)((?:19|20)\d{2})[-_]?([01]\d)[-_]?([0-3]\d)(?!\d)")


@lru_cache(maxsize=16384)
def capture_date(path, stamp, size, modified, video):
    # Pillow reads EXIF without decoding the full photograph.
    if not video:
        try:
            from PIL import Image
            with Image.open(path) as image:
                exif = image.getexif()
                nested = exif.get_ifd(34665)
                for tag, offset_tag in ((36867, 36881), (36868, 36882)):
                    value = nested.get(tag) or exif.get(tag)
                    offset = nested.get(offset_tag) or exif.get(offset_tag)
                    if isinstance(value, str):
                        try:
                            value = value.strip()
                            if isinstance(offset, str) and re.fullmatch(r"[+-]\d{2}:\d{2}", offset):
                                d = datetime.strptime(value + offset, "%Y:%m:%d %H:%M:%S%z")
                            else:
                                d = datetime.strptime(value, "%Y:%m:%d %H:%M:%S")
                            if d.timestamp() > 0:
                                return d.timestamp()
                        except (ValueError, OSError, OverflowError):
                            pass
        except Exception:
            pass  # unsupported, incomplete or malformed image: use filename or modification date
    for m in _NAME_DATE.finditer(os.path.basename(path)):
        try:
            d = datetime.strptime("".join(m.groups()), "%Y%m%d")
            if d.timestamp() > 0:
                return d.timestamp()
        except (ValueError, OSError, OverflowError):
            pass
    return modified


def scan_library(root, dates_db=None, now=None, album_dirs=None, import_records=None):
    """Read media; optionally remember first discovery in an app-data SQLite catalogue."""
    now = time.time() if now is None else now
    if not os.path.isdir(root):
        raise OSError("Photo library is unavailable: " + root)
    root = os.path.abspath(root)
    if is_link(root):
        raise OSError("Select a real photo library folder, not a link or junction.")
    out = []
    import_records = import_records or {}
    def fail(exc):
        raise exc
    for directory, dirs, names in os.walk(root, onerror=fail, followlinks=False):
        if any(n.casefold() == ".nomedia" for n in names):
            dirs[:] = []
            continue
        dirs[:] = [n for n in dirs if not private_name(n) and not is_link(os.path.join(directory, n))]
        if album_dirs is not None and not dirs:
            folder = os.path.relpath(directory, root).replace(os.sep, "/")
            if "/" in folder and folder.split("/")[0] in ("DCIM", "Pictures"):
                album_dirs.add(folder)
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
            # Windows creation time is different from the preserved modification time.
            created = getattr(s, "st_birthtime", s.st_ctime if os.name == "nt" else s.st_mtime)
            captured = capture_date(path, s.st_mtime_ns, s.st_size, s.st_mtime, ext in VIDEOS)
            record = import_records.get(relative)
            seq, imported_ns = record[2:] if record and record[:2] == (s.st_size, s.st_mtime_ns) else (0, 0)
            out.append(Media(relative, path, s.st_mtime, s.st_size, ext in VIDEOS, s.st_mtime_ns,
                             captured, created if 0 < created <= now else now, seq, imported_ns,
                             s.st_dev, s.st_ino, s.st_ctime_ns))
    if dates_db:
        try:
            out = remember_added(root, out, dates_db, now)
        except (OSError, sqlite3.Error):
            pass  # catalogue failure is not a synchronization failure
    return out


def remember_added(root, items, dates_db, now):
    from dataclasses import replace
    os.makedirs(os.path.dirname(os.path.abspath(dates_db)), exist_ok=True)
    identity = os.path.normcase(os.path.abspath(root))
    conn = sqlite3.connect(dates_db, timeout=15)
    try:
        with conn:
            conn.execute("CREATE TABLE IF NOT EXISTS library (root TEXT PRIMARY KEY)")
            conn.execute("CREATE TABLE IF NOT EXISTS added (root TEXT, path TEXT, date REAL NOT NULL, PRIMARY KEY(root,path))")
            initialized = conn.execute("SELECT 1 FROM library WHERE root=?", (identity,)).fetchone() is not None
            previous = dict(conn.execute("SELECT path,date FROM added WHERE root=?", (identity,)))
            result, fresh = [], []
            for item in items:
                added = previous.get(item.relative)
                if added is None:
                    added = now if initialized else item.date_added
                    fresh.append((identity, item.relative, added))
                result.append(replace(item, added=added))
            conn.executemany("INSERT OR IGNORE INTO added(root,path,date) VALUES(?,?,?)", fresh)
            if items:
                conn.execute("INSERT OR IGNORE INTO library(root) VALUES(?)", (identity,))
            return result
    finally:
        conn.close()


def select_media(items, section="Pictures", query="", album="", favourites=(), sort="Newest first", now=None):
    needle = query.strip().casefold()
    result = []
    for item in items:
        if section == "Imported" and not item.import_seq:
            continue
        if section == "Videos" and not item.video:
            continue
        if section == "Favourites" and item.relative not in favourites:
            continue
        if section in ("Recent", "Recently added") and item.date_added < (time.time() if now is None else now) - 30 * 86400:
            continue
        if album and item.album != album:
            continue
        if needle and needle not in item.relative.casefold():
            continue
        result.append(item)
    if section == "Imported":
        return sorted(result, key=lambda x: (-x.import_seq, x.relative.casefold()))
    if section in ("Recent", "Recently added"):
        return sorted(result, key=lambda x: (-x.date_added, x.relative.casefold()))
    if sort == "Date added – newest first":
        return sorted(result, key=lambda x: (-x.date_added, x.relative.casefold()))
    if sort == "Date added – oldest first":
        return sorted(result, key=lambda x: (x.date_added, x.relative.casefold()))
    if sort == "Name A-Z":
        return sorted(result, key=lambda x: (x.name.casefold(), x.relative.casefold()))
    if sort == "Largest files":
        return sorted(result, key=lambda x: (-x.size, x.relative.casefold()))
    return sorted(result, key=lambda x: ((x.taken if sort == "Oldest first" else -x.taken), x.relative.casefold()))


def albums(items, empty=()):
    groups = {}
    for item in select_media(items):
        groups.setdefault(item.album, []).append(item)
    for folder in empty:
        groups.setdefault(folder, [])
    return sorted(groups.items(), key=lambda g: (g[0].rsplit("/", 1)[-1].casefold() != "camera",
                                                   -g[1][0].taken if g[1] else 0, g[0].casefold()))


def date_group(item, group, by_added=False, by_imported=False):
    if group == "None":
        return ""
    stamp = item.imported_ns / 1e9 if by_imported else item.date_added if by_added else item.taken
    return datetime.fromtimestamp(stamp).strftime({"Day": "%Y-%m-%d", "Month": "%Y-%m", "Year": "%Y"}[group])
