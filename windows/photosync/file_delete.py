"""Explicit user-requested FoneSync deletion, with a recoverable local copy."""
import os
import stat
import tempfile
from .gallery_model import is_link, private_name

TRASH = ".photosync-trash"


def trash_path(root):
    root = os.path.abspath(root)
    if not os.path.isdir(root) or is_link(root):
        raise OSError("FoneSync folder is unavailable or is a link.")
    dest = os.path.join(root, TRASH)
    if os.path.lexists(dest) and (not os.path.isdir(dest) or is_link(dest)):
        raise OSError("FoneSync recycle bin is not a real folder.")
    return dest


def checked_source(root, item):
    # Never trust a stale table selection or traverse a link.
    parts = item.relative.split("/")
    if not parts or any(not p or p in (".", "..") or private_name(p)
                        or "\\" in p or ":" in p for p in parts):
        raise ValueError("This path cannot be deleted from FoneSync.")
    full = os.path.join(root, *parts)
    if os.path.normcase(os.path.abspath(full)) != os.path.normcase(os.path.abspath(item.path)):
        raise ValueError("This file does not belong to the configured FoneSync library.")
    path = root
    for part in parts:
        path = os.path.join(path, part)
        if is_link(path):
            raise OSError("This file or parent folder is a link. Deletion refused.")
    s = os.stat(full)
    if not stat.S_ISREG(s.st_mode) or (
        s.st_dev, s.st_ino, s.st_size, s.st_mtime_ns, s.st_ctime_ns
    ) != (item.device, item.inode, item.size, item.stamp, item.changed):
        raise OSError("The selected file changed. Refresh FoneSync before deleting.")
    return full


def move_to_trash(cli, source_root, item):
    """Move one selected file on the same volume under the engine's sync lock.

    The sync engine excludes dot directories, and its unchanged history will
    detect an ordinary local deletion on the next pass. Never purge the bin.
    """
    with cli.Lock() as lock:
        if lock is None:
            raise OSError("Synchronization is running. Try again when the current pass finishes.")
        cfg = cli.load_config()
        if not os.path.isfile(cli.CONFIG) or not cfg["files_enabled"]:
            raise ValueError("FoneSync is not enabled.")
        root = os.path.abspath(cfg["files_local_folder"])
        if os.path.normcase(root) != os.path.normcase(os.path.abspath(source_root)):
            raise ValueError("The FoneSync folder changed. Refresh the library.")
        dest = trash_path(root)
        full = checked_source(root, item)
        os.makedirs(dest, exist_ok=True)
        if is_link(dest):
            raise OSError("FoneSync recycle bin is a link.")
        # Each deletion gets a unique directory with the original relative path.
        # os.replace is atomic on the same volume; do not fall back to copy/delete.
        batch = tempfile.mkdtemp(prefix="deleted-", dir=dest)
        target = os.path.join(batch, *item.relative.split("/"))
        try:
            os.makedirs(os.path.dirname(target), exist_ok=True)
            full = checked_source(root, item)
            os.replace(full, target)
        except Exception:
            # Leave no file behind if the move failed. Do not recursively delete.
            parent = os.path.dirname(target)
            while parent != dest:
                try:
                    os.rmdir(parent)
                except OSError:
                    break
                if parent == batch:
                    break
                parent = os.path.dirname(parent)
            raise
        return target
