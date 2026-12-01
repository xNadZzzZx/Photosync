"""Copy explicitly selected media into the existing synchronized Windows library.

No sync-state changes, no source deletion and no replacement of existing files.
A completed copy is published from an excluded staging file on the same volume.
"""
import hashlib
import os
import stat
import sqlite3
import tempfile

from .gallery_model import IMAGES, VIDEOS, is_link, private_name
from .safe_paths import relative, safe_join, segment
from .import_history import FILENAME, connect_history, record_import

DEFAULT_ALBUM = "DCIM/Camera"
MEDIA_EXTENSIONS = IMAGES | VIDEOS


def import_album(album=""):
    """An open public album takes precedence over the normal camera folder."""
    if not album or album == "(Library root)":
        return DEFAULT_ALBUM
    relative(album)
    if any(private_name(p) or p.endswith((" ", ".")) for p in album.split("/")):
        raise ValueError("Choose a public photo album.")
    return album


def is_media_path(path):
    name = os.path.basename(path)
    return not private_name(name) and name.rpartition(".")[2].casefold() in MEDIA_EXTENSIONS


def _identity(st):
    return st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns


def _matches_handle(actual, expected):
    # Windows file-descriptor stats can omit inode/device information.
    return (stat.S_ISREG(actual.st_mode)
            and (actual.st_size, actual.st_mtime_ns) == (expected.st_size, expected.st_mtime_ns)
            and (not actual.st_ino or (actual.st_ino, actual.st_dev) == (expected.st_ino, expected.st_dev)))


def _regular(path):
    st = os.lstat(path)
    if is_link(path) or not stat.S_ISREG(st.st_mode):
        raise OSError("Not an ordinary media file: " + path)
    return st


def _inside(path, root):
    path = os.path.normcase(os.path.realpath(path))
    root = os.path.normcase(os.path.realpath(root))
    try:
        return os.path.commonpath((path, root)) == root
    except ValueError:
        return False


def _destination(root, album):
    if not os.path.isdir(root) or is_link(root):
        raise OSError("The configured photo library is unavailable or redirected.")
    current = root
    parts = album.split("/")
    if parts[0] not in ("DCIM", "Pictures") and not os.path.isdir(safe_join(root, album)):
        raise ValueError("Choose an existing synchronized album, or create one under Pictures.")
    for i, part in enumerate(parts):
        if os.path.lexists(os.path.join(current, ".nomedia")):
            raise OSError("This album is hidden by a .nomedia file.")
        current = safe_join(root, "/".join(parts[:i+1]))
        try:
            os.mkdir(current)
        except FileExistsError:
            pass
        if not os.path.isdir(current) or is_link(current):
            raise OSError("Album is not a real directory: " + current)
    if os.path.lexists(os.path.join(current, ".nomedia")):
        raise OSError("This album is hidden by a .nomedia file.")
    return current


def _existing_matches(path, digest, length):
    """Treat only a stable, byte-identical file as a duplicate."""
    before = _regular(path)
    if before.st_size != length:
        return False
    h = hashlib.sha256()
    with open(path, "rb") as f:
        if not _matches_handle(os.fstat(f.fileno()), before):
            raise OSError("Existing file changed while checking duplicates.")
        for block in iter(lambda: f.read(1024 * 1024), b""):
            h.update(block)
    if _identity(_regular(path)) != _identity(before):
        raise OSError("Existing file changed while checking duplicates.")
    return h.digest() == digest


def _publish(source, root, album):
    name = os.path.basename(source)
    segment(name)
    if name.endswith((" ", ".")) or not is_media_path(source):
        raise ValueError("Choose a supported photo or video file.")
    before = _regular(source)
    # Dropping an existing library file is not a request to duplicate or move it.
    if _inside(source, root):
        return None
    directory = _destination(root, album)
    fd, stage = tempfile.mkstemp(prefix=".photosync-import-", suffix=".tmp", dir=directory)
    try:
        digest = hashlib.sha256()
        length = 0
        with os.fdopen(fd, "wb") as out:
            with open(source, "rb") as src:
                if not _matches_handle(os.fstat(src.fileno()), before):
                    raise OSError("Source changed before import.")
                for block in iter(lambda: src.read(1024 * 1024), b""):
                    out.write(block)
                    digest.update(block)
                    length += len(block)
                if not _matches_handle(os.fstat(src.fileno()), before):
                    raise OSError("Source changed during import.")
            out.flush()
            os.fsync(out.fileno())
        if _identity(_regular(source)) != _identity(before) or length != before.st_size:
            raise OSError("Source changed during import.")
        os.utime(stage, ns=(before.st_atime_ns, before.st_mtime_ns))
        stem, ext = os.path.splitext(name)
        for i in range(1, 10001):
            candidate = name if i == 1 else f"{stem} ({i}){ext}"
            segment(candidate)
            rel = album + "/" + candidate
            target = safe_join(root, rel)
            if _destination(root, album) != directory:
                raise OSError("Album changed during import.")
            if os.path.lexists(target):
                if _existing_matches(target, digest.digest(), length):
                    return None
                continue
            try:
                # Windows rename fails if the destination exists. On POSIX, a
                # hard link is the atomic create-if-absent operation.
                if os.name == "nt":
                    os.rename(stage, target)
                else:
                    os.link(stage, target)
                return rel
            except FileExistsError:
                continue
        raise OSError("Could not find an unused filename.")
    finally:
        if os.path.exists(stage):
            os.unlink(stage)


def _configured_root(cli, source_root):
    if not os.path.isfile(cli.CONFIG):
        raise ValueError("Save your PhotoSync settings before importing.")
    root = os.path.abspath(cli.load_config()["local_folder"])
    if os.path.normcase(root) != os.path.normcase(os.path.abspath(source_root)):
        raise ValueError("The configured photo folder changed. Reopen the gallery.")
    if not os.path.isdir(root) or is_link(root):
        raise OSError("The configured photo library is unavailable or redirected.")
    return root


def new_album_path(name):
    name = name.strip()
    segment(name)
    if private_name(name) or name.endswith((".", " ")):
        raise ValueError("Choose a public album name.")
    return "Pictures/" + name


def create_album(cli, source_root, name, style=None):
    """Create (or open) a real folder under the existing Pictures root."""
    album = new_album_path(name)
    with cli.Lock() as lock:
        if lock is None:
            raise OSError("Synchronization is running. Try again when this pass finishes.")
        root = _configured_root(cli, source_root)
        _destination(root, album)
        if style and any(style.values()):
            from .album_styles import save_locked
            save_locked(cli, cli.load_config(), album, style)
    return album


def import_media(cli, source_root, album, paths):
    """Copy a batch under the same lock as synchronization.

    Return imported relative paths, already-present count, and per-file errors.
    An incomplete copy is never visible to synchronization.
    """
    album = import_album(album)
    copied, skipped, errors = [], 0, []
    paths = list(dict.fromkeys(os.path.abspath(os.fspath(p)) for p in paths))
    if not paths:
        return copied, skipped, errors
    with cli.Lock() as lock:
        if lock is None:
            raise OSError("Synchronization is running. Try importing when this pass finishes.")
        root = _configured_root(cli, source_root)
        history = connect_history(os.path.join(cli.APP_DIR, FILENAME))
        try:
            for path in paths:
                try:
                    result = _publish(path, root, album)
                except (OSError, ValueError) as e:
                    errors.append(f"{os.path.basename(path)}: {e}")
                    continue
                if result is None:
                    skipped += 1
                    continue
                copied.append(result)
                try:
                    record_import(history, root, result, _regular(safe_join(root, result)))
                except (OSError, ValueError, sqlite3.Error) as e:
                    errors.append(f"{result}: copied successfully, but history could not be recorded: {e}")
        finally:
            history.close()
    return copied, skipped, errors
