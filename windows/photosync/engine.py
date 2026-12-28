"""Two-way sync planner and executor.

Every file is identified by its SHA-256 hash. The state database remembers the
hash of each file at the moment it was last in sync, which is how we tell
"deleted here" apart from "new over there", and "edited here" apart from
"edited over there".

    L = SHA-256 of the local file (None = missing)
    R = SHA-256 of the Drive file (None = missing)
    S = SHA-256 recorded at last sync (None = never synced)

Google Drive reports a SHA-256 for every uploaded file. If it ever leaves one
out, the Drive file's hash is "md5:<md5>" and is matched against the local
file's MD5 instead (see reconcile).

The same rules are implemented in the Android app (SyncPlanner.java).
"""
from __future__ import annotations

import hashlib
import json
import os
import posixpath
import uuid
from dataclasses import dataclass, field
from typing import Callable, Optional
from .safe_paths import relative


@dataclass
class Entry:
    hash: str                   # SHA-256 hex, or "md5:<hex>" for a Drive file without SHA-256
    size: int = 0
    mtime: float = 0.0          # seconds since epoch
    id: Optional[str] = None    # Drive file id (remote entries only)
    md5: Optional[str] = None   # kept for the fallback check


def same_content(local: Entry, remote: Entry) -> bool:
    if remote.hash.startswith("md5:"):
        return local.md5 is not None and local.md5 == remote.hash[4:]
    return local.hash == remote.hash


def reconcile(local: dict, remote: dict, state: dict, state_md5: dict) -> None:
    """Give MD5-only Drive files a SHA-256 when their content is known: from the
    local file at the same path, or from the last sync (also covers files that
    were since deleted or renamed locally)."""
    for p, r in list(remote.items()):
        if not r.hash.startswith("md5:"):
            continue
        if p in local and same_content(local[p], r):
            r.hash = local[p].hash
        elif p in state and state_md5.get(p) == r.hash[4:]:
            r.hash = state[p]


@dataclass
class Action:
    kind: str                   # see KINDS
    path: str
    dest: Optional[str] = None  # for moves
    reason: str = ""


def skip_deleted(actions, L, R, S, gone):
    """A photo found only on this device (never synced here) that another device deleted (its fingerprint
    is in `gone`, the list of recently deleted files) goes to this device's Recycle bin instead of being
    uploaded again - unless that same photo still exists elsewhere on the remote."""
    there = {e.md5 for e in R.values() if e.md5}
    out = []
    for a in actions:
        e = L.get(a.path)
        if (a.kind == "upload" and a.path not in S and e is not None and e.md5
                and e.md5 in gone and e.md5 not in there):
            out.append(Action("delete_local", a.path, reason="deleted on another device (it's in their Recycle Bin)"))
        else:
            out.append(a)
    return out


KINDS = (
    "record",         # identical on both sides, just remember it
    "upload",         # new or changed locally -> Drive
    "download",       # new or changed on Drive -> local
    "delete_local",   # deleted on Drive -> move local copy to trash
    "delete_remote",  # deleted locally -> move Drive copy to Drive trash
    "move_local",     # renamed/moved on Drive -> rename locally (no download)
    "move_remote",    # renamed/moved locally -> rename on Drive (no upload)
    "conflict",       # changed on both sides -> keep both
    "forget",         # gone everywhere -> drop from state
)


def plan(local: dict[str, Entry], remote: dict[str, Entry],
         state: dict[str, str], state_md5: Optional[dict] = None) -> list[Action]:
    # Abort an unsafe inventory before reconciling or applying any deletion.
    for path in set(local) | set(remote) | set(state):
        relative(path)
    reconcile(local, remote, state, state_md5 or {})
    actions: list[Action] = []
    for p in sorted(set(local) | set(remote) | set(state)):
        L = local[p].hash if p in local else None
        R = remote[p].hash if p in remote else None
        S = state.get(p)
        if L and R:
            if L == R:
                if S != L:
                    actions.append(Action("record", p, reason="same SHA-256"))
            elif S is None:
                actions.append(Action("conflict", p, reason="different on both, never synced"))
            elif L == S:
                actions.append(Action("download", p, reason="changed on Drive"))
            elif R == S:
                actions.append(Action("upload", p, reason="changed locally"))
            else:
                actions.append(Action("conflict", p, reason="changed on both"))
        elif L:
            if S is None:
                actions.append(Action("upload", p, reason="new local file"))
            elif L == S:
                actions.append(Action("delete_local", p, reason="deleted on Drive"))
            else:
                actions.append(Action("upload", p, reason="edited locally, deleted on Drive; keeping edit"))
        elif R:
            if S is None:
                actions.append(Action("download", p, reason="new on Drive"))
            elif R == S:
                actions.append(Action("delete_remote", p, reason="deleted locally"))
            else:
                actions.append(Action("download", p, reason="edited on Drive, deleted locally; keeping edit"))
        else:
            actions.append(Action("forget", p, reason="gone everywhere"))
    return _detect_moves(actions, local, remote)


def _detect_moves(actions: list[Action], local: dict[str, Entry],
                  remote: dict[str, Entry]) -> list[Action]:
    """A rename shows up as delete + new with the same content. Turn those pairs
    into a move so the file is not transferred again. Candidates are looked up
    by MD5 (every file has one) and confirmed with SHA-256 when Drive has it."""
    out = list(actions)

    def pair(del_kind, new_kind, new_reason, move_kind, old_side, new_side, confirm):
        dels: dict[str, list[int]] = {}
        for i, a in enumerate(out):
            if a.kind == del_kind and old_side[a.path].md5:
                dels.setdefault(old_side[a.path].md5, []).append(i)
        for i, a in enumerate(out):
            if a.kind != new_kind or a.reason != new_reason:
                continue
            new = new_side[a.path]
            for j in dels.get(new.md5, []):
                if out[j].kind == del_kind and confirm(old_side[out[j].path], new):
                    src = out[j].path
                    out[j] = Action("_drop", src)
                    out[i] = Action(move_kind, src, dest=a.path, reason="renamed/moved (same content)")
                    break

    # Moved locally: Drive still has the old path, the PC/phone has the new one
    pair("delete_remote", "upload", "new local file", "move_remote", remote, local,
         lambda old_remote, new_local: same_content(new_local, old_remote))
    # Moved on Drive: the PC/phone still has the old path, Drive has the new one
    pair("delete_local", "download", "new on Drive", "move_local", local, remote,
         lambda old_local, new_remote: same_content(old_local, new_remote))
    return [a for a in out if a.kind != "_drop"]


def migration_plan(local, remote):
    """Merge as a first sync. No historical deletion, move, or one-sided edit wins."""
    actions = plan(local, remote, {})
    occupied = {p.casefold() for p in set(local) | set(remote)}
    for action in actions:
        if action.kind == "conflict":
            number = 1
            while True:
                dest = conflict_name(action.path, "import", str(number))
                number += 1
                if dest.casefold() not in occupied:
                    occupied.add(dest.casefold())
                    action.dest = dest
                    break
    return actions


def conflict_name(path: str, device: str, stamp: str) -> str:
    d, base = posixpath.split(path)
    stem, ext = posixpath.splitext(base)
    return posixpath.join(d, f"{stem} (conflict {device} {stamp}){ext}")


class MassDeleteError(Exception):
    pass


def check_safety(actions: list[Action], tracked: int, max_deletes: int,
                 max_ratio: float) -> None:
    dels = deletion_count(actions)
    if dels and (dels > max_deletes or (dels >= 2 and dels > max(tracked, 1) * max_ratio)):
        raise MassDeleteError("Sync stopped: " + deletion_summary(actions, tracked)
                             + ". Review the plan before allowing these deletions.")


def is_deletion(action):
    return action.kind in ("delete_local", "delete_remote")


def deletion_count(actions):
    return sum(is_deletion(a) for a in actions)


def deletion_summary(actions, tracked):
    local = sum(a.kind == "delete_local" for a in actions)
    remote = sum(a.kind == "delete_remote" for a in actions)
    return (f"{local + remote} planned deletions ({local} on this device, "
            f"{remote} on the remote; {tracked} previously tracked)")


def deletion_token(actions, local, remote, scope):
    """Fingerprint exactly the destructive part of the plan, not unrelated uploads."""
    rows = []
    for a in sorted((a for a in actions if is_deletion(a)), key=lambda a: (a.kind, a.path)):
        e = (local if a.kind == "delete_local" else remote)[a.path]
        rows.append((a.kind, a.path, e.hash, e.md5, e.id, e.size, e.mtime))
    return hashlib.sha256(json.dumps([scope, rows], ensure_ascii=True,
                                     separators=(",", ":")).encode("ascii")).hexdigest()


def execute(actions: list[Action], local, remote, state, device: str,
            stamp: str, log: Callable[[str], None] = print, progress=None) -> dict[str, int]:
    """Apply actions. `local`/`remote` follow the LocalFS / Remote interfaces;
    state is updated after every successful step so an interruption is safe.
    The state stores the local file's SHA-256 and MD5."""
    counts: dict[str, int] = {}

    def notify(event, action, size=0):
        if progress is not None:
            try:
                progress(event, action, size)
            except Exception:
                pass  # status reporting must never change sync behavior
    def check_remote(path, expected):
        if hasattr(remote, "assert_current"):
            remote.assert_current(path, expected)

    def upload(path):
        local.assert_current(path)
        e = local.entry(path)
        r = remote.upload(local.abspath(path), path, e.mtime)
        if not same_content(e, r):
            raise IOError("hash mismatch after upload")
        state.set(path, e.hash, e.md5)
        notify("uploaded", a, e.size)

    def download(path):
        r = remote.entry(path)
        tmp = local.temp_path(path)
        try:
            remote.download(r, tmp)
            r = remote.entry(path)          # a remote may only learn the fingerprint while downloading
            e = local.finish_download(tmp, path, r)
            state.set(path, e.hash, e.md5)
            notify("downloaded", a, e.size)
        finally:
            # Remove only this transfer's staging file; the destination is never unlinked.
            try:
                os.unlink(tmp)
            except OSError:
                pass

    for a in actions:
        notify("begin", a)
        try:
            relative(a.path)
            if a.dest is not None:
                relative(a.dest)
            if a.kind == "record":
                e = local.entry(a.path)
                state.set(a.path, e.hash, e.md5)
            elif a.kind == "upload":
                upload(a.path)
            elif a.kind == "download":
                download(a.path)
            elif a.kind == "delete_local":
                check_remote(a.path, None)
                local.trash(a.path)
                state.remove(a.path)
            elif a.kind == "delete_remote":
                local.assert_current(a.path)
                remote.trash(a.path)
                state.remove(a.path)
            elif a.kind == "move_local":
                e = local.entry(a.path)
                check_remote(a.path, None)
                check_remote(a.dest, remote.entry(a.dest))
                local.move(a.path, a.dest)
                state.remove(a.path)
                state.set(a.dest, e.hash, e.md5)
            elif a.kind == "move_remote":
                local.assert_current(a.path)
                local.assert_current(a.dest)
                remote.move(a.path, a.dest)
                state.remove(a.path)
                e = local.entry(a.dest)
                state.set(a.dest, e.hash, e.md5)
            elif a.kind == "conflict":
                new = a.dest or conflict_name(a.path, device, stamp + "-" + uuid.uuid4().hex[:12])
                local.move(a.path, new)
                upload(new)
                download(a.path)
            elif a.kind == "forget":
                state.remove(a.path)
            counts[a.kind] = counts.get(a.kind, 0) + 1
            notify("done", a)
            if a.kind not in ("record", "forget"):
                log(f"{a.kind}: {a.path}" + (f" -> {a.dest}" if a.dest else "") + f"  ({a.reason})")
        except Exception as ex:  # keep going with other files
            counts["errors"] = counts.get("errors", 0) + 1
            notify("error", a)
            log(f"ERROR {a.kind} {a.path}: {ex}")
    state.commit()
    return counts
