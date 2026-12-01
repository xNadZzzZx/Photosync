"""Human-readable deletion review; does not change planning or approval tokens."""
from typing import NamedTuple
from collections import Counter
from .device_activity import device_label


class DeletionReview(NamedTuple):
    label: str
    token: str
    summary: str
    paths: list
    library: str
    target: str
    local_count: int
    remote_count: int
    tracked: int
    sources: list


def target_name(key, fallback):
    return {"nas": "Synology NAS", "nasfiles": "Synology NAS",
            "google": "Google Drive", "drivefiles": "Google Drive",
            "proton": "Proton Drive", "protonfiles": "Proton Drive"}.get(key, fallback)


def deletion_review(label, key, token, actions, tracked, sources=None, local_name='This Windows PC'):
    sources = sources or {}
    target = target_name(key, label)
    library = "FoneSync" if key.endswith("files") else "PhotoSync"
    local = [a.path for a in actions if a.kind == "delete_local"]
    remote = [a.path for a in actions if a.kind == "delete_remote"]
    summary = (f"Remove from this Windows PC: {len(local):,} files\n"
               f"Remove from {target}: {len(remote):,} files\n"
               f"Previously tracked in this library: {tracked:,} files")
    groups = Counter()
    paths = []
    if local:
        paths.append(f"REMOVE FROM WINDOWS ({len(local):,})")
        for path in local:
            event = sources.get(path)
            name = device_label(event) if event else "Unknown device"
            groups[name] += 1
            paths.append(f"{path}  |  Reported by: {name}")
    if remote:
        paths.append(f"REMOVE FROM {target.upper()} ({len(remote):,})")
        groups[local_name + " (local deletion)"] += len(remote)
        paths.extend(remote)
    return DeletionReview(label, token, summary, paths, library, target,
                          len(local), len(remote), tracked, groups.most_common())


def preview_action(action, target):
    if action.kind == "delete_local":
        return f"Remove from Windows: {action.path} (deleted or no longer present in {target})"
    if action.kind == "delete_remote":
        return f"Remove from {target}: {action.path} (deleted on this Windows PC)"
    reason = action.reason.replace(" on Drive", " on " + target)
    return f"{action.kind:13} {action.path}" + (
        f" -> {action.dest}" if action.dest else "") + f"   ({reason})"
