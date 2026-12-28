"""Album appearance metadata, independent of photo/file synchronization state.

One NAS record per device; merge each album by (revision, device ID).
The empty style is a reset, not a deletion of any album or media.
"""
import json
import os
import re
import time

from .gallery_model import private_name, IMAGES, is_link
from .safe_paths import relative, segment, safe_join

DIRECTORY = ".photosync-album-styles"
FILENAME = "album-styles.json"
MAX_BYTES = 8 * 1024 * 1024
MAX_ALBUMS = 10000
MAX_DEVICES = 128
ID = re.compile(r"[0-9a-f]{32}\Z")
COLOR = re.compile(r"#[0-9a-fA-F]{6}\Z")
EMPTY = {"color": "", "emoji": "", "cover": ""}
PRIVATE = {"locked", "photosync-locked", "photosync-trash"}


def album_key(path):
    relative(path)
    if len(path) > 1024 or any(private_name(p) or p.lower() in PRIVATE
                               or p.endswith((" ", ".")) for p in path.split("/")):
        raise ValueError("Invalid shared album path.")
    return path


def style_value(value):
    color = value.get("color", "")
    emoji = value.get("emoji", "")
    cover = value.get("cover", "")
    if not isinstance(color, str) or (color and not COLOR.fullmatch(color)):
        raise ValueError("Invalid album colour.")
    if not isinstance(emoji, str) or len(emoji.encode("utf-16-le")) > 128 or any(ord(c) < 32 or ord(c) == 127 for c in emoji):
        raise ValueError("Album icon text is too long or contains control characters.")
    if not isinstance(cover, str):
        raise ValueError("Invalid album cover.")
    if cover:
        segment(cover)
        if private_name(cover) or cover.endswith((" ", ".")) or cover.rpartition(".")[2].lower() not in IMAGES:
            raise ValueError("Choose a picture from this album.")
    return {"color": color.upper(), "emoji": emoji, "cover": cover}


def validate_record(raw, identity):
    if not isinstance(raw, dict) or raw.get("v") != 1 or raw.get("id") != identity or not ID.fullmatch(identity):
        raise ValueError("Invalid album style record.")
    styles = raw.get("styles")
    if not isinstance(styles, dict) or len(styles) > MAX_ALBUMS:
        raise ValueError("Invalid or oversized album style list.")
    out = {}
    for path, row in styles.items():
        album_key(path)
        if not isinstance(row, dict):
            raise ValueError("Invalid album style.")
        rev = row.get("rev")
        if type(rev) is not int or not 0 < rev < 2**53-1:
            raise ValueError("Invalid album style revision.")
        out[path] = dict(style_value(row), rev=rev)
    return {"v": 1, "id": identity, "styles": out}


def empty_record(identity):
    return {"v": 1, "id": identity, "styles": {}}


def combine_own(a, b):
    """Keep edits from the same installation even after a local cache loss."""
    out = dict(a["styles"])
    for key, row in b["styles"].items():
        if key not in out or row["rev"] > out[key]["rev"]:
            out[key] = row
    return dict(a, styles=out)


def winners(records):
    chosen = {}
    for identity, record in records.items():
        for path, row in record["styles"].items():
            pair = (row["rev"], identity)
            if path not in chosen or pair > chosen[path][0]:
                chosen[path] = (pair, row)
    return {path: row for path, (_, row) in chosen.items()}


def scope(cfg):
    # Local-only key: never put endpoint or account details into NAS records.
    return json.dumps([cfg.get(k, "") for k in ("nas_quickconnect_id", "nas_lan_url", "nas_user", "nas_folder")],
                      ensure_ascii=False)


def _load(cli, cfg):
    path = os.path.join(cli.APP_DIR, FILENAME)
    try:
        with open(path, encoding="utf-8") as f:
            data = json.load(f)
    except FileNotFoundError:
        data = {"v": 1, "libraries": {}}
    if not isinstance(data, dict) or data.get("v") != 1 or not isinstance(data.get("libraries"), dict):
        raise ValueError("Invalid local album style data.")
    root = os.path.normcase(os.path.abspath(cfg["local_folder"]))
    local = data["libraries"].get(root, {})
    if not isinstance(local, dict):
        raise ValueError("Invalid local album style library.")
    identity = cli.activity_identity()
    own = validate_record(local.get("own", empty_record(identity)), identity)
    raw_seen = local.get("seen", {}) if local.get("scope") == scope(cfg) else {}
    if not isinstance(raw_seen, dict) or len(raw_seen) > MAX_DEVICES:
        raise ValueError("Invalid cached album styles.")
    seen = {key: validate_record(record, key) for key, record in raw_seen.items()}
    return path, data, root, own, seen


def _save(cli, cfg, state, own, seen):
    path, data, root, _, _ = state
    data["libraries"][root] = {"scope": scope(cfg), "own": own, "seen": seen}
    cli.atomic_json(path, data)


def read_styles(cli, cfg):
    # Reading an empty cache should not create a new device ID.
    if not os.path.isfile(os.path.join(cli.APP_DIR, FILENAME)):
        return {}
    _, _, _, own, seen = _load(cli, cfg)
    seen[own["id"]] = combine_own(own, seen.get(own["id"], empty_record(own["id"])))
    return winners(seen)


def save_locked(cli, cfg, album, value):
    """Caller owns the normal synchronization lock."""
    album_key(album)
    value = style_value(value)
    root = os.path.abspath(cfg["local_folder"])
    path = safe_join(root, album)
    if not os.path.isdir(path) or is_link(root) or is_link(path):
        raise OSError("Album no longer exists.")
    current = root
    for part in album.split("/"):
        if os.path.lexists(os.path.join(current, ".nomedia")):
            raise OSError("Hidden albums cannot share their appearance.")
        current = os.path.join(current, part)
        if is_link(current):
            raise OSError("Album is redirected.")
    if os.path.lexists(os.path.join(current, ".nomedia")):
        raise OSError("Hidden albums cannot share their appearance.")
    state = _load(cli, cfg)
    own, seen = state[3:]
    own = combine_own(own, seen.get(own["id"], empty_record(own["id"])))
    seen[own["id"]] = own
    last = winners(seen).get(album, {}).get("rev", 0)
    value["rev"] = max(time.time_ns() // 1000000, last + 1)
    own["styles"][album] = value
    own = validate_record(own, own["id"])
    _save(cli, cfg, state, own, seen)
    return value


def edit_style(cli, source_root, album, value):
    with cli.Lock() as lock:
        if lock is None:
            raise OSError("Synchronization is running. Try again when this pass finishes.")
        cfg = cli.load_config()
        if not os.path.isfile(cli.CONFIG) or os.path.normcase(os.path.abspath(cfg["local_folder"])) != os.path.normcase(os.path.abspath(source_root)):
            raise ValueError("The configured photo library changed.")
        return save_locked(cli, cfg, album, value)


def sync_styles(cli, cfg, remote):
    """Only invoked for the photo NAS target after a real file sync."""
    state = _load(cli, cfg)
    own, _ = state[3:]
    records = remote.read_album_style_records()
    own = combine_own(own, records.get(own["id"], empty_record(own["id"])))
    if own["styles"] and own != records.get(own["id"]):
        remote.write_album_style_record(own)
    if own["styles"]:
        records[own["id"]] = own
    _save(cli, cfg, state, own, records)
