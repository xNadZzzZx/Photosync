"""Safe sync names and local containment checks.

The configured root is trusted. Existing descendants must not be symbolic links
or Windows name-surrogate reparse points (including directory junctions).
These checks are not a filesystem transaction or a lock against path races.
"""
import os
import re
import stat

_RESERVED = re.compile(r"(CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|COM[1-9\u00b9\u00b2\u00b3]|LPT[1-9\u00b9\u00b2\u00b3])", re.I)


def segment(name):
    if (not isinstance(name, str) or not name or name in (".", "..")
            or not name.rstrip(" .")
            or any(ord(c) < 32 or ord(c) == 127 or c in '/\\:*?"<>|' for c in name)
            or _RESERVED.fullmatch(name.split(".", 1)[0].strip())):
        raise ValueError(f"Invalid or non-portable sync filename: {name!r}")
    # Windows path normalization can make two distinct NAS names alias.
    # Linux/DSM preserves trailing spaces and dots; keep the exact name there.
    if os.name == "nt" and name.endswith((".", " ")):
        raise ValueError(f"Windows cannot safely preserve this filename: {name!r}; "
                         "review its name on the NAS or Android before syncing")
    return name


def relative(path):
    if not isinstance(path, str) or not path:
        raise ValueError(f"Invalid sync path: {path!r}")
    for part in path.split("/"):
        try:
            segment(part)
        except ValueError as exc:
            raise ValueError(f"Unsafe sync path {path!r}: {exc}") from exc
    return path


def child(parent, name):
    """Validate a provider's name as a single component, not a relative path."""
    try:
        segment(name)
    except ValueError as exc:
        raise ValueError(f"Unsafe filename under {parent!r}: {exc}") from exc
    return parent + "/" + name if parent else name


def redirected(st):
    # The high name-surrogate bit marks reparse points which redirect pathname
    # resolution. Do not blanket-reject unrelated attributes or cloud placeholders.
    return stat.S_ISLNK(st.st_mode) or bool(getattr(st, "st_reparse_tag", 0) & 0x20000000)


def safe_join(root, rel):
    relative(rel)
    base = os.path.realpath(root)
    current = base
    for part in rel.split("/"):
        current = os.path.join(current, part)
        try:
            st = os.lstat(current)
        except FileNotFoundError:
            continue
        if redirected(st):
            raise OSError(f"Redirected sync path: {rel!r}")
    if os.path.normcase(os.path.commonpath((base, os.path.realpath(current)))) != os.path.normcase(base):
        raise OSError(f"Sync path escapes its folder: {rel!r}")
    return os.path.join(root, *rel.split("/"))
