"""Two-way sync planner and executor.

Every file is identified by its MD5. The state database remembers the MD5 of
each file at the moment it was last in sync, which is how we tell
"deleted here" apart from "new over there", and "edited here" apart from
"edited over there".

    L = MD5 of the local file (None = missing)
    R = MD5 of the Drive file (None = missing)
    S = MD5 recorded at last sync (None = never synced)

The same rules are implemented in the Android app (SyncPlanner.java).
"""
from __future__ import annotations

import posixpath
from dataclasses import dataclass, field
from typing import Callable, Optional


@dataclass
class Entry:
    md5: str
    size: int = 0
    mtime: float = 0.0          # seconds since epoch
    id: Optional[str] = None    # Drive file id (remote entries only)


@dataclass
class Action:
    kind: str                   # see KINDS
    path: str
    dest: Optional[str] = None  # for moves
    reason: str = ""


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
         state: dict[str, str]) -> list[Action]:
    actions: list[Action] = []
    for p in sorted(set(local) | set(remote) | set(state)):
        L = local[p].md5 if p in local else None
        R = remote[p].md5 if p in remote else None
        S = state.get(p)
        if L and R:
            if L == R:
                if S != L:
                    actions.append(Action("record", p, reason="same MD5"))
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
    """A rename shows up as delete + new with the same MD5. Turn those pairs
    into a move so the file is not transferred again."""
    out = list(actions)

    def pair(del_kind: str, new_kind: str, new_side: dict[str, Entry],
             old_side: dict[str, Entry], move_kind: str):
        dels: dict[str, list[int]] = {}
        for i, a in enumerate(out):
            if a.kind == del_kind:
                dels.setdefault(old_side[a.path].md5, []).append(i)
        for i, a in enumerate(out):
            if a.kind != new_kind or a.path not in new_side:
                continue
            if a.reason not in ("new local file", "new on Drive"):
                continue
            md5 = new_side[a.path].md5
            if dels.get(md5):
                j = dels[md5].pop(0)
                src = out[j].path
                out[j] = Action("_drop", src)
                out[i] = Action(move_kind, src, dest=a.path, reason="renamed/moved (same MD5)")

    # Moved locally: Drive still has old path (delete_remote), local has new path (upload)
    pair("delete_remote", "upload", local, remote, "move_remote")
    # Moved on Drive: local still has old path (delete_local), Drive has new path (download)
    pair("delete_local", "download", remote, local, "move_local")
    return [a for a in out if a.kind != "_drop"]


def conflict_name(path: str, device: str, stamp: str) -> str:
    d, base = posixpath.split(path)
    stem, ext = posixpath.splitext(base)
    return posixpath.join(d, f"{stem} (conflict {device} {stamp}){ext}")


class MassDeleteError(Exception):
    pass


def check_safety(actions: list[Action], tracked: int, max_deletes: int,
                 max_ratio: float) -> None:
    dels = sum(a.kind in ("delete_local", "delete_remote") for a in actions)
    if dels and dels > max_deletes and dels > tracked * max_ratio:
        raise MassDeleteError(
            f"Sync stopped: it would delete {dels} of {tracked} files. "
            "If that is intended, run once with --allow-mass-delete.")


def execute(actions: list[Action], local, remote, state, device: str,
            stamp: str, log: Callable[[str], None] = print) -> dict[str, int]:
    """Apply actions. `local`/`remote` follow the LocalFS / Remote interfaces;
    state is updated after every successful step so an interruption is safe."""
    counts: dict[str, int] = {}
    for a in actions:
        try:
            if a.kind == "record":
                state.set(a.path, local.entry(a.path).md5)
            elif a.kind == "upload":
                e = local.entry(a.path)
                r = remote.upload(local.abspath(a.path), a.path, e.mtime)
                if r.md5 != e.md5:
                    raise IOError(f"MD5 mismatch after upload ({r.md5} != {e.md5})")
                state.set(a.path, e.md5)
            elif a.kind == "download":
                r = remote.entry(a.path)
                tmp = local.temp_path(a.path)
                remote.download(r, tmp)
                local.finish_download(tmp, a.path, r.md5, r.mtime)
                state.set(a.path, r.md5)
            elif a.kind == "delete_local":
                local.trash(a.path)
                state.remove(a.path)
            elif a.kind == "delete_remote":
                remote.trash(a.path)
                state.remove(a.path)
            elif a.kind == "move_local":
                md5 = local.entry(a.path).md5
                local.move(a.path, a.dest)
                state.remove(a.path)
                state.set(a.dest, md5)
            elif a.kind == "move_remote":
                md5 = remote.entry(a.path).md5
                remote.move(a.path, a.dest)
                state.remove(a.path)
                state.set(a.dest, md5)
            elif a.kind == "conflict":
                new = conflict_name(a.path, device, stamp)
                local.move(a.path, new)
                e = local.entry(new)
                r = remote.upload(local.abspath(new), new, e.mtime)
                if r.md5 != e.md5:
                    raise IOError("MD5 mismatch after conflict upload")
                state.set(new, e.md5)
                r = remote.entry(a.path)
                tmp = local.temp_path(a.path)
                remote.download(r, tmp)
                local.finish_download(tmp, a.path, r.md5, r.mtime)
                state.set(a.path, r.md5)
            elif a.kind == "forget":
                state.remove(a.path)
            counts[a.kind] = counts.get(a.kind, 0) + 1
            if a.kind not in ("record", "forget"):
                log(f"{a.kind}: {a.path}" + (f" -> {a.dest}" if a.dest else "") + f"  ({a.reason})")
        except Exception as ex:  # keep going with other files
            counts["errors"] = counts.get("errors", 0) + 1
            log(f"ERROR {a.kind} {a.path}: {ex}")
    state.commit()
    return counts
