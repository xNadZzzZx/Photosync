"""Recoverable photo operations using the existing library and sync lock."""
import os
import stat
import tempfile

from .gallery_model import is_link, private_name
from .safe_paths import relative, safe_join
from .photo_import import _configured_root

TRASH = ".photosync-trash"


def recovery_path(root):
    root = os.path.abspath(root)
    if not os.path.isdir(root) or is_link(root):
        raise OSError("Photo library is unavailable or redirected.")
    dest = safe_join(root, TRASH)
    if os.path.lexists(dest) and (not os.path.isdir(dest) or is_link(dest)):
        raise OSError("PhotoSync recycle bin is not a real folder.")
    return dest


def checked_media(root, item):
    relative(item.relative)
    parts = item.relative.split("/")
    if any(private_name(part) for part in parts):
        raise ValueError("Private media cannot be removed here.")
    path = safe_join(root, item.relative)
    if os.path.normcase(os.path.abspath(path)) != os.path.normcase(os.path.abspath(item.path)):
        raise ValueError("This file is not in the configured photo library.")
    current = root
    for part in parts:
        if os.path.lexists(os.path.join(current, ".nomedia")):
            raise OSError("This album is hidden by a .nomedia file.")
        current = os.path.join(current, part)
        if is_link(current):
            raise OSError("File or album is redirected.")
    st = os.lstat(path)
    if not stat.S_ISREG(st.st_mode) or (
        st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns
    ) != (item.device, item.inode, item.size, item.stamp, item.changed):
        raise OSError("The photo changed since it was displayed. Refresh and try again.")
    return path


def trash_photo(cli, source_root, item):
    """Keep a recoverable copy, do not edit sync history or permanently delete."""
    with cli.Lock() as lock:
        if lock is None:
            raise OSError("Synchronization is running. Try again when this pass finishes.")
        root = _configured_root(cli, source_root)
        full = checked_media(root, item)
        dest = recovery_path(root)
        os.makedirs(dest, exist_ok=True)
        recovery_path(root)
        batch = tempfile.mkdtemp(prefix="deleted-", dir=dest)
        target = os.path.join(batch, *item.relative.split("/"))
        try:
            os.makedirs(os.path.dirname(target), exist_ok=True)
            checked_media(root, item)
            os.replace(full, target)
            return target
        except BaseException:
            # An unsuccessful move may leave empty directories, but never
            # remove a file that has already reached the recovery folder.
            for directory, _, _ in os.walk(batch, topdown=False):
                try:
                    os.rmdir(directory)
                except OSError:
                    pass
            raise
