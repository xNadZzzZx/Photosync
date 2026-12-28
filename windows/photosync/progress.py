"""Best-effort progress snapshots for Windows. No sync decisions depend on these."""
import time

FILE = "sync-progress.json"
WORK = {"upload", "download", "conflict", "move_local", "move_remote", "delete_local", "delete_remote"}


class Progress:
    def __init__(self, targets, writer, clock=time.monotonic):
        self.writer = writer
        self.clock = clock
        self.last_write = float("-inf")
        self.data = {"version": 1, "status": "running", "started_at": time.time(),
                     "finished_at": None, "current_target": None, "targets": {}}
        for label, key, _ in targets:
            self.data["targets"][key] = {
                "label": label, "library": "FoneSync" if key.endswith("files") else "PhotoSync",
                "status": "waiting", "planned": None, "completed": 0, "failed": 0,
                "errors": 0, "upload_total": 0, "download_total": 0,
                "uploaded": 0, "downloaded": 0, "upload_files": 0, "download_files": 0,
                "local_files": None, "remote_files": None, "matching": None,
                "current": "", "operation": "", "message": ""}
        self.publish(True)

    def publish(self, force=False):
        now = self.clock()
        if not force and now - self.last_write < 0.5:
            return
        self.last_write = now
        self.data["updated_at"] = time.time()
        # A full drive, antivirus or UI reading the JSON must not stop synchronization.
        try:
            self.writer(self.data)
        except Exception:
            pass

    def stage(self, key, status):
        row = self.data["targets"][key]
        row["status"] = status
        row["current"] = ""
        row["operation"] = ""
        self.data["current_target"] = key
        self.publish(True)

    def plan(self, key, local, remote, actions):
        row = self.data["targets"][key]
        row.update(status="syncing", planned=0, local_files=len(local), remote_files=len(remote),
                   matching=sum(1 for p in local.keys() & remote.keys()
                                if local[p].hash == remote[p].hash))
        for action in actions:
            if action.kind not in WORK:
                continue
            row["planned"] += 1
            if action.kind in ("upload", "conflict"):
                row["upload_total"] += max(0, local[action.path].size)
            if action.kind in ("download", "conflict"):
                row["download_total"] += max(0, remote[action.path].size)
        self.publish(True)

    def event(self, key, event, action, size=0):
        if action.kind not in WORK:
            return
        row = self.data["targets"][key]
        if event == "begin":
            row["operation"] = action.kind
            row["current"] = action.path
        elif event == "uploaded":
            row["uploaded"] += max(0, size)
            row["upload_files"] += 1
        elif event == "downloaded":
            row["downloaded"] += max(0, size)
            row["download_files"] += 1
        elif event == "done":
            row["completed"] += 1
        elif event == "error":
            row["failed"] += 1
        self.publish()

    def finish_target(self, key, status, message="", errors=0):
        row = self.data["targets"][key]
        row.update(status=status, current="", operation="", errors=errors, message=message)
        self.publish(True)

    def finish(self, interrupted=False):
        rows = list(self.data["targets"].values())
        if interrupted:
            for row in rows:
                if row["status"] in ("waiting", "scanning", "listing", "syncing"):
                    row["status"] = "interrupted"
        self.data.update(status="complete" if not interrupted and all(
            r["status"] == "complete" for r in rows) else "incomplete",
                         finished_at=time.time(), current_target=None)
        self.publish(True)


def summarize(snapshot, library):
    rows = [r for r in snapshot.get("targets", {}).values() if r["library"] == library]
    known = [r for r in rows if r["planned"] is not None]
    planned = sum(r["planned"] for r in known)
    completed = sum(r["completed"] for r in known)
    failed = sum(r["failed"] for r in known)
    return {"enabled": bool(rows), "known": len(known) == len(rows),
            "planned": planned, "completed": completed, "failed": failed,
            "pending": max(0, planned-completed-failed),
            "upload_files": sum(r["upload_files"] for r in rows),
            "download_files": sum(r["download_files"] for r in rows),
            "uploaded": sum(r["uploaded"] for r in rows),
            "downloaded": sum(r["downloaded"] for r in rows),
            "upload_total": sum(r["upload_total"] for r in rows),
            "download_total": sum(r["download_total"] for r in rows),
            "rows": rows}
