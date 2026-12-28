"""Per-device NAS activity. Advisory metadata only; never authorizes a deletion."""
import re
import time
from collections import Counter

DIRECTORY = ".photosync-devices"
ID_RE = re.compile(r"[0-9a-f]{32}\Z")
RETENTION = 180 * 86400
MAX_RECORDS = 10000


def valid_id(value):
    return isinstance(value, str) and ID_RE.fullmatch(value) is not None


def clean_record(raw, identity, now=None):
    if not valid_id(identity) or not isinstance(raw, dict) or raw.get("id") != identity:
        return None
    if raw.get("v") != 1 or not isinstance(raw.get("name"), str):
        return None
    now = time.time() if now is None else now
    try:
        seen = int(raw["seen"])
    except (KeyError, ValueError, TypeError, OverflowError):
        return None
    deletions = {}
    source = raw.get("deleted", {})
    if isinstance(source, dict):
        for path, row in source.items():
            if not isinstance(path, str) or not isinstance(row, list) or len(row) != 3:
                continue
            try:
                size, md5, stamp = int(row[0]), str(row[1]).lower(), int(row[2])
            except (ValueError, TypeError, OverflowError):
                continue
            if size >= 0 and re.fullmatch(r"[a-f0-9]{32}", md5) and now-RETENTION <= stamp <= now+86400:
                deletions[path] = [str(size), md5, str(stamp)]
    ordered = sorted(deletions.items(), key=lambda item: int(item[1][2]), reverse=True)
    return {"v": 1, "id": identity, "name": raw["name"][:100],
            "platform": str(raw.get("platform", "Unknown"))[:30], "seen": seen,
            "deleted": dict(ordered[:MAX_RECORDS])}


def source_for(path, entry, tombstones, records):
    """Match the exact path, content and timestamp in the existing deletion note.
    An old note, outside edit, missing record or ambiguous match stays unknown.
    """
    row = tombstones.get(path)
    if not isinstance(row, list) or len(row) < 3 or entry is None or not entry.md5:
        return None
    try:
        fingerprint = (int(row[0]), str(row[1]).lower(), int(row[2]))
    except (TypeError, ValueError, OverflowError):
        return None
    if fingerprint[:2] != (entry.size, entry.md5.lower()) or fingerprint[2] < time.time()-RETENTION:
        return None
    hits = []
    for record in records:
        event = record.get("deleted", {}).get(path)
        if event is not None and tuple(map(str, event)) == tuple(map(str, fingerprint)):
            hits.append(record)
    if len(hits) != 1:
        return None
    hit = hits[0]
    return {"id": hit["id"], "name": hit["name"], "platform": hit["platform"],
            "time": fingerprint[2]}


def device_label(record):
    return f"{record['name']} ({record['platform']} · {record['id'][:8]})"
