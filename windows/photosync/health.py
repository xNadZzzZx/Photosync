"""Local media checks and alert summaries, separate from synchronization decisions."""
from pathlib import Path
import hashlib
import json
import time

from .gallery_model import IMAGES, VIDEOS, is_link
from .verify import decode_media

REPORT = "sync-health.json"
CACHE = "media-checks.json"
MONTH = 30 * 86400
DAY = 86400


def load(path):
    try:
        data = json.loads(Path(path).read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def inspect_library(local, previous, now, limit=80, seconds=30):
    """Check new content first, then recheck old results. Never write into a library."""
    current, todo = {}, []
    deadline = time.monotonic() + seconds
    for rel, entry in local.entries.items():
        ext = Path(rel).suffix[1:].lower()
        if ext not in IMAGES and ext not in VIDEOS:
            continue
        row = previous.get(rel)
        if not isinstance(row, dict) or row.get("hash") != entry.hash:
            row = {"hash": entry.hash, "checked": 0}
        current[rel] = row
        checked = row["checked"]
        if not checked or now < checked or now - checked >= (DAY if row.get("issue") else MONTH):
            todo.append((checked, -entry.mtime, rel))
    for index, (_, _, rel) in enumerate(sorted(todo)):
        if index >= limit or time.monotonic() >= deadline:
            break
        path = Path(local.abspath(rel))
        issue = ""
        try:
            if is_link(path) or not path.is_file():
                raise OSError("Unavailable file")
            before = path.stat()
            decode_media(path)
            after = path.stat()
            if (before.st_size, before.st_mtime_ns) != (after.st_size, after.st_mtime_ns):
                continue
        except ImportError:
            issue = "Decoder unavailable"
        except OSError as exc:
            issue = "Cannot read file" if isinstance(exc, (PermissionError, FileNotFoundError)) else "Unreadable or unsupported media"
        except Exception:
            issue = "Unreadable or unsupported media"
        current[rel] = {"hash": local.entries[rel].hash, "checked": now, "issue": issue}
    return current


def build_report(snapshot, libraries, cache, previous, now):
    targets, issues, pending, total = {}, [], 0, 0
    alerts = []
    for key, row in snapshot["targets"].items():
        success = row["status"] == "complete"
        last = previous.get("targets", {}).get(key, {}).get("success")
        targets[key] = {"label": row["label"], "status": row["status"], "success": now if success else last}
        if not success:
            alerts.append(key + "/" + row["status"])
    for label, local in libraries.items():
        rows = inspect_library(local, cache.get(label, {}), now)
        cache[label] = rows
        total += len(rows)
        for rel, row in rows.items():
            if not row["checked"]:
                pending += 1
            if row.get("issue"):
                issues.append(f"{label} · {rel} · {row['issue']}")
    messages = []
    if alerts:
        messages.append(f"Sync needs attention on {len(alerts)} target(s).")
    if issues:
        messages.append(f"{len(issues)} media file(s) need review.")
    signature = hashlib.sha256(json.dumps(sorted(alerts + issues)).encode()).hexdigest()
    last_alert = previous.get("alert_at", 0)
    changed = previous.get("signature") != signature
    notify = bool(messages) and (changed or now - last_alert >= DAY or now < last_alert)
    report = {"time": now, "targets": targets, "issues": issues, "total": total,
              "pending": pending, "signature": signature, "libraries": sorted(libraries),
              "alert_at": now if notify else last_alert, "message": " ".join(messages)}
    return report, report["message"] if notify else ""


def update(app_dir, snapshot, libraries, write):
    cache_path, report_path = Path(app_dir) / CACHE, Path(app_dir) / REPORT
    cache, previous = load(cache_path), load(report_path)
    report, notice = build_report(snapshot, libraries, cache, previous, time.time())
    write(cache_path, cache)
    write(report_path, report)
    return report, notice


def desktop_alert(message):
    """Used by the standalone Windows background process, outside the sync lock."""
    from PySide6.QtCore import QTimer
    from PySide6.QtWidgets import QApplication, QStyle, QSystemTrayIcon
    app = QApplication.instance() or QApplication([])
    if not QSystemTrayIcon.isSystemTrayAvailable() or not QSystemTrayIcon.supportsMessages():
        return
    icon = QSystemTrayIcon(app.style().standardIcon(QStyle.StandardPixmap.SP_MessageBoxWarning))
    icon.show()
    icon.showMessage("PhotoSync", message + " Open Sync & activity for details.",
                     QSystemTrayIcon.MessageIcon.Warning, 8000)
    QTimer.singleShot(8500, app.quit)
    app.exec()
    icon.hide()
