#!/usr/bin/env python3
"""PhotoSync for Windows - two-way sync between a PC folder and a Google Drive
folder and/or a Synology NAS folder, comparing files by SHA-256.

    photosync install            set up, preview, then sync in the background from every login
    photosync sync               sync once now
    photosync sync --dry-run     show what would happen, change nothing
    photosync status             settings, background state and the last log lines
    photosync uninstall          stop background sync and remove it from startup
    photosync setup              change folders, Google Drive or NAS settings
    photosync run                the background loop itself (started by install)

(From source: python cli.py <command>.)
"""
import argparse
import json
import logging
import logging.handlers
import os
import shutil
import signal
import socket
import subprocess
import sys
import time
import tempfile
import uuid

FROZEN = getattr(sys, "frozen", False)          # running as PhotoSync-x.y.z.exe
HERE = os.path.dirname(sys.executable if FROZEN else os.path.abspath(__file__))


def _console():
    """PhotoSync.exe has no window of its own, so it can run hidden in the background.
    When you open it yourself, it borrows the terminal it was started from, or opens
    its own window when double-clicked."""
    if not (FROZEN and sys.platform == "win32" and sys.stdout is None):
        return False
    if len(sys.argv) > 1 and sys.argv[1] in ("run", "prepare-upgrade", "prepare-uninstall"):
        return False
    import ctypes
    k = ctypes.windll.kernel32
    own = not k.AttachConsole(-1)
    if own:
        k.AllocConsole()
        k.SetConsoleTitleW("PhotoSync")
    sys.stdout = open("CONOUT$", "w", encoding="utf-8", buffering=1)
    sys.stderr = sys.stdout
    sys.stdin = open("CONIN$", "r", encoding="utf-8")
    if not own:
        print()
    return own
sys.path.insert(0, HERE)
from photosync.device_activity import valid_id  # noqa: E402
from photosync.deletion_review import deletion_review, preview_action, target_name  # noqa: E402
from photosync.engine import (plan, migration_plan, execute, check_safety, skip_deleted, MassDeleteError,
                              deletion_count, deletion_token)  # noqa: E402
from photosync.state import State  # noqa: E402
from photosync.progress import Progress, FILE as PROGRESS_FILE  # noqa: E402
from photosync.localfs import LocalFS  # noqa: E402
from photosync.drive import Auth, Drive, DriveError  # noqa: E402
from photosync.nas import Nas, NasError, NeedOtp  # noqa: E402
from photosync.proton import Proton, ProtonError, find_cli  # noqa: E402
from photosync import secret, health, album_styles  # noqa: E402
from photosync.version import VERSION  # noqa: E402

DEFAULT_APP_DIR = os.path.join(os.environ.get("LOCALAPPDATA") or os.path.expanduser("~/.local/share"), "PhotoSync")
LOCATION_FILE = os.path.join(DEFAULT_APP_DIR, "data-location.json")


def resolve_data_dir():
    if not os.path.isfile(LOCATION_FILE):
        return DEFAULT_APP_DIR
    with open(LOCATION_FILE, encoding="utf-8") as f:
        path = json.load(f)["path"]
    if not os.path.isabs(path) or not os.path.isdir(path):
        raise OSError("PhotoSync data folder is unavailable. Reconnect the drive: " + str(path))
    return path


DATA_LOCATION_ERROR = None
try:
    APP_DIR = resolve_data_dir()
except (OSError, ValueError, KeyError, TypeError) as e:
    DATA_LOCATION_ERROR = str(e)
    APP_DIR = DEFAULT_APP_DIR  # only for diagnostics; main refuses to sync
CONFIG = os.path.join(APP_DIR, "config.json")


def atomic_json(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix=".photosync-", dir=os.path.dirname(path))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(data, f, indent=2)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)
    finally:
        if os.path.exists(tmp):
            os.unlink(tmp)


def can_choose_data_dir():
    if DATA_LOCATION_ERROR or os.path.exists(LOCATION_FILE):
        return False
    # Never silently switch away from existing state or sign-in information.
    reserved = ("config.json", "state-sha256.db", "state-fonesync.db", "token.json",
                "client_secret.json", "background.pid", "sync.lock", "trash", "trash-fonesync")
    return not any(os.path.lexists(os.path.join(DEFAULT_APP_DIR, name)) for name in reserved)


def choose_data_dir(path):
    global APP_DIR, CONFIG, SECRET, PID_FILE, STOP_FILE, INSTALLED_EXE
    if not can_choose_data_dir():
        raise ValueError("Existing PhotoSync data must be preserved; changing its location requires migration.")
    if not os.path.isabs(path):
        raise ValueError("Select an absolute data folder path.")
    path = os.path.realpath(path)
    if os.path.normcase(path) != os.path.normcase(os.path.realpath(DEFAULT_APP_DIR)):
        os.makedirs(path, exist_ok=True)
        if os.listdir(path):
            raise ValueError("Select a new or empty folder for PhotoSync data.")
        atomic_json(LOCATION_FILE, {"path": path})
    APP_DIR = path
    CONFIG = os.path.join(path, "config.json")
    SECRET = os.path.join(path, "client_secret.json")
    PID_FILE = os.path.join(path, "background.pid")
    STOP_FILE = os.path.join(path, "stop.request")
    INSTALLED_EXE = os.path.join(path, "bin", "PhotoSync.exe")
DEFAULTS = {
    "local_folder": os.path.join(os.path.expanduser("~"), "Pictures", "PhotoSync"),
    "google_enabled": True,
    "drive_folder": "PhotoSync",
    "nas_enabled": False,
    "migration_mode": False,
    "nas_quickconnect_id": "",
    "nas_lan_url": "",
    "nas_user": "",
    "nas_password": "",
    "nas_device_id": "",
    "nas_folder": "/photo/PhotoSync",
    "files_enabled": False,
    "files_local_folder": os.path.join(os.path.expanduser("~"), "FoneSync"),
    "files_nas_folder": "/FoneSync",
    "files_nas": True,
    "files_google": False,
    "files_drive_folder": "FoneSync",
    "files_proton": False,
    "files_proton_folder": "/my-files/FoneSync",
    "proton_enabled": False,
    "proton_cli": "",
    "proton_folder": "/my-files/PhotoSync",
    "interval_minutes": 5,
    "device_name": socket.gethostname(),
    "max_deletes_without_asking": 20,
    "max_delete_ratio": 0.25,
}

log = logging.getLogger("photosync")


def load_config():
    cfg = dict(DEFAULTS)
    if os.path.exists(CONFIG):
        with open(CONFIG, encoding="utf-8") as f:
            cfg.update(json.load(f))
    return cfg


def save_config(cfg):
    os.makedirs(APP_DIR, exist_ok=True)
    atomic_json(CONFIG, cfg)


def setup_logging(console=True):
    os.makedirs(APP_DIR, exist_ok=True)
    log.setLevel(logging.INFO)
    fh = logging.handlers.RotatingFileHandler(os.path.join(APP_DIR, "photosync.log"),
                                              maxBytes=2_000_000, backupCount=3, encoding="utf-8")
    fh.setFormatter(logging.Formatter("%(asctime)s %(message)s"))
    log.addHandler(fh)
    if console and sys.stdout:
        log.addHandler(logging.StreamHandler(sys.stdout))


SECRET = os.path.join(APP_DIR, "client_secret.json")


def client_secret_path():
    for p in (SECRET, os.path.join(HERE, "client_secret.json")):
        if os.path.exists(p):
            return p
    raise DriveError("Google key not found. Run:  photosync setup  (README, step 1).")


def ask_for_client_secret():
    if os.path.exists(SECRET):
        return
    print("PhotoSync needs the Google key file you downloaded in step 1 (client_secret_....json).")
    while True:
        p = input("Drag the file into this window (or type its path) and press Enter: ").strip().strip('"').strip("'")
        if os.path.isfile(p):
            with open(p, encoding="utf-8") as f:
                if "installed" not in json.load(f):
                    print("That is not a 'Desktop app' key - create one as described in README step 1.4.")
                    continue
            os.makedirs(APP_DIR, exist_ok=True)
            shutil.copyfile(p, SECRET)
            print("Key saved.\n")
            return
        print("File not found, try again.")


def auth():
    return Auth(client_secret_path(), os.path.join(APP_DIR, "token.json"))


def ask(prompt, current):
    v = input(f"{prompt} [{current}]: ").strip().strip('"')
    return v or current


def yes(prompt, default):
    v = input(f"{prompt} [{'Y/n' if default else 'y/N'}] ").strip().lower()
    return default if not v else v in ("y", "yes")


def activity_identity():
    """An installation identifier, not the NAS authentication device token."""
    path = os.path.join(APP_DIR, "device-identity.json")
    try:
        with open(path, encoding="utf-8") as f:
            identity = json.load(f)["id"]
        if not valid_id(identity):
            raise ValueError("Invalid local device identity")
        return identity
    except FileNotFoundError:
        identity = uuid.uuid4().hex
        atomic_json(path, {"id": identity})
        return identity


def registered_devices(cfg):
    """Read registry data from each enabled NAS library, without a sync."""
    rows, errors = [], []
    for label, key, make in targets(cfg, None):
        if key not in ("nas", "nasfiles"):
            continue
        remote = None
        try:
            remote = make(None)
            for record in remote.read_activity():
                rows.append(dict(record, library="FoneSync" if key.endswith("files") else "PhotoSync"))
        except Exception as e:
            errors.append(f"{label}: {e}")
        finally:
            if remote is not None:
                remote.logout()
    return rows, errors


def make_nas(cfg, state=None, otp=None, password=None):
    return Nas(cfg["nas_quickconnect_id"], cfg["nas_lan_url"], cfg["nas_user"],
               password if password is not None else secret.unprotect(cfg["nas_password"]),
               cfg["nas_folder"], state, cfg["nas_device_id"] or None, otp)


def setup_nas(cfg):
    import getpass
    print("\nSynology NAS (tip: make a NAS user that can only access the photo folder)")
    cfg["nas_quickconnect_id"] = ask("QuickConnect ID (the part before .quickconnect.to)", cfg["nas_quickconnect_id"])
    cfg["nas_lan_url"] = ask("Home address of the NAS, optional, faster at home (e.g. http://192.168.1.20:5000)",
                             cfg["nas_lan_url"] or "none")
    if cfg["nas_lan_url"].lower() in ("none", "-"):
        cfg["nas_lan_url"] = ""
    cfg["nas_user"] = ask("NAS user name", cfg["nas_user"])
    cfg["nas_folder"] = "/" + ask("NAS folder (shared folder + path, same as on the phone)", cfg["nas_folder"]).strip("/")
    while True:
        pw = getpass.getpass("NAS password (not shown while typing; Enter keeps the saved one): ")
        if not pw and cfg["nas_password"]:
            pw = secret.unprotect(cfg["nas_password"])
        otp = None
        while True:
            try:
                n = make_nas(cfg, otp=otp, password=pw).connect()
                break
            except NeedOtp as e:
                otp = input(f"{e}. Enter the 6-digit code from your authenticator app: ").strip()
            except NasError as e:
                print(f"Could not connect: {e}")
                n = None
                break
        if n:
            cfg["nas_password"] = secret.protect(pw)
            cfg["nas_device_id"] = n.device_id or ""
            print(f"Connected to the NAS via {n.via}.")
            n.logout()
            return True
        if not yes("Try again?", True):
            return False


def cmd_setup(args):
    cfg = load_config()
    print("PhotoSync setup - press Enter to keep the value in [brackets].\n")
    cfg["local_folder"] = ask("Folder on this PC to sync", cfg["local_folder"])
    os.makedirs(cfg["local_folder"], exist_ok=True)

    cfg["google_enabled"] = yes("\nSync with Google Drive?", cfg["google_enabled"])
    if cfg["google_enabled"]:
        ask_for_client_secret()
        cfg["drive_folder"] = ask("Google Drive folder (same one the phone uses)", cfg["drive_folder"]).strip("/")
        signed_in = os.path.exists(os.path.join(APP_DIR, "token.json"))
        if not signed_in or yes("Sign in to Google again?", False):
            save_config(cfg)
            auth().sign_in()

    cfg["nas_enabled"] = yes("\nSync with your Synology NAS?", cfg["nas_enabled"])
    if cfg["nas_enabled"] and not setup_nas(cfg):
        cfg["nas_enabled"] = False
        print("NAS sync left off. Run  photosync setup  again to retry.")

    cfg["files_enabled"] = yes("\nFoneSync: keep a folder of any files (documents, downloads...) in sync with the NAS too?",
                               cfg.get("files_enabled", False))
    if cfg["files_enabled"]:
        cfg["files_local_folder"] = ask("Folder on this PC for FoneSync", cfg["files_local_folder"])
        os.makedirs(cfg["files_local_folder"], exist_ok=True)
        print("Each phone folder appears inside it (e.g. Download, Documents).")
        has_nas = bool(cfg["nas_quickconnect_id"] or cfg["nas_lan_url"])
        cfg["files_nas"] = has_nas and yes("  FoneSync with the NAS?", cfg.get("files_nas", True))
        if cfg["files_nas"]:
            cfg["files_nas_folder"] = "/" + ask("  NAS shared folder for FoneSync", cfg["files_nas_folder"]).strip("/")
        cfg["files_google"] = yes("  FoneSync with Google Drive too?", cfg.get("files_google", False))
        if cfg["files_google"]:
            cfg["files_drive_folder"] = ask("  Google Drive folder for FoneSync", cfg["files_drive_folder"]).strip("/")
        cfg["files_proton"] = yes("  FoneSync with Proton Drive too?", cfg.get("files_proton", False))
        if cfg["files_proton"]:
            if not find_cli(cfg.get("proton_cli", "")) and not setup_proton(cfg):
                cfg["files_proton"] = False
            else:
                f = ask("  Proton Drive folder for FoneSync (inside My files)",
                        cfg["files_proton_folder"][len("/my-files"):].strip("/") or "FoneSync")
                cfg["files_proton_folder"] = "/my-files/" + f.strip("/")
        if not (cfg["files_nas"] or cfg["files_google"] or cfg["files_proton"]):
            print("  FoneSync has nowhere to sync to, so it stays off.")
            cfg["files_enabled"] = False

    cfg["proton_enabled"] = yes("\nSync with Proton Drive too?", cfg.get("proton_enabled", False))
    if cfg["proton_enabled"] and not setup_proton(cfg):
        cfg["proton_enabled"] = False
        print("Proton Drive left off. Run  photosync setup  again to retry.")

    if not cfg["google_enabled"] and not cfg["nas_enabled"] and not cfg["proton_enabled"]:
        print("\nNothing is turned on (Google Drive, NAS or Proton Drive), so there is nothing to sync with.")
    cfg["interval_minutes"] = max(1, int(ask("\nSync every how many minutes", cfg["interval_minutes"])))
    save_config(cfg)
    print("\nSettings saved to", CONFIG)


def setup_proton(cfg):
    """Proton Drive works through Proton's own proton-drive tool; sign-in happens in the browser."""
    exe = find_cli(cfg.get("proton_cli", ""))
    if not exe:
        print("\nPhotoSync uses Proton's official Proton Drive tool (proton-drive.exe) for this.")
        print("  1. Download it from  https://proton.me/download/drive/cli  (Windows version)")
        print("  2. Put proton-drive.exe in your Downloads folder (or anywhere) and come back here.")
        exe = ask("Where is proton-drive.exe? (Enter = look in Downloads again)", "").strip().strip('"')
        exe = find_cli(exe)
        if not exe:
            print("proton-drive.exe not found.")
            return False
    # keep a copy next to PhotoSync so it keeps working if Downloads is tidied up
    keep = os.path.join(APP_DIR, "bin", os.path.basename(exe))
    try:
        if os.path.abspath(exe) != os.path.abspath(keep):
            os.makedirs(os.path.dirname(keep), exist_ok=True)
            shutil.copy2(exe, keep)
            exe = keep
    except OSError:
        pass
    cfg["proton_cli"] = exe
    test = Proton(exe, cfg["proton_folder"])
    try:
        test._run("filesystem", "list", "/my-files")
        print("Proton Drive: already signed in.")
    except ProtonError:
        print("\nSigning in to Proton: your browser opens. Sign in there, then come back to this window.")
        subprocess.call([exe, "auth", "login"])
        try:
            test._run("filesystem", "list", "/my-files")
        except ProtonError as e:
            print(f"Still not signed in: {e}")
            return False
    folder = ask("Proton Drive folder (inside My files)", cfg["proton_folder"][len("/my-files"):].strip("/") or "PhotoSync")
    cfg["proton_folder"] = "/my-files/" + folder.strip("/")
    print(f"OK - PhotoSync will keep {cfg['proton_folder']} on Proton Drive in sync with this PC.")
    print("Deleted photos go to Proton's trash, so you can restore them there.")
    return True


class Lock:
    """Make sure only one sync runs at a time."""
    def __init__(self):
        self.path = os.path.join(APP_DIR, "sync.lock")
        self.fd = None

    def __enter__(self):
        os.makedirs(APP_DIR, exist_ok=True)
        if os.path.exists(self.path) and time.time() - os.path.getmtime(self.path) > 6 * 3600:
            os.remove(self.path)  # stale lock from a crash
        try:
            self.fd = os.open(self.path, os.O_CREAT | os.O_EXCL | os.O_WRONLY)
        except FileExistsError:
            return None
        return self

    def __exit__(self, *a):
        if self.fd is not None:
            os.close(self.fd)
            os.remove(self.path)


def targets(cfg, db):
    """The places this PC syncs with, each with its own sync history."""
    out = []
    if cfg["google_enabled"]:
        out.append(("Google Drive", "google", lambda ts: Drive(auth(), cfg["drive_folder"])))
    if cfg["nas_enabled"]:
        out.append(("NAS", "nas", lambda ts: make_nas(cfg, ts)))
    if cfg.get("files_enabled"):              # FoneSync: the same folder of any files with each place turned on
        if cfg.get("files_nas", True) and cfg["nas_quickconnect_id"] + cfg["nas_lan_url"]:
            def make_files(ts):
                n = make_nas(cfg, ts)
                n.folder = "/" + cfg["files_nas_folder"].strip("/")
                return n
            out.append(("FoneSync (NAS)", "nasfiles", make_files))
        if cfg.get("files_google"):
            out.append(("FoneSync (Google Drive)", "drivefiles", lambda ts: Drive(auth(), cfg["files_drive_folder"])))
        if cfg.get("files_proton"):
            out.append(("FoneSync (Proton Drive)", "protonfiles",
                        lambda ts: Proton(find_cli(cfg.get("proton_cli", "")) or "proton-drive",
                                          cfg["files_proton_folder"], ts, cfg["files_local_folder"])))
    if cfg.get("proton_enabled"):
        out.append(("Proton Drive", "proton", lambda ts: Proton(find_cli(cfg.get("proton_cli", "")) or "proton-drive",
                                                                cfg["proton_folder"], ts, cfg["local_folder"])))
    return out


def deletion_scope(cfg, name, remote):
    files = name.endswith("files")
    fields = [name, os.path.normcase(os.path.abspath(cfg["files_local_folder" if files else "local_folder"]))]
    if name.startswith("nas"):
        fields.extend(cfg.get(k, "") for k in ("nas_quickconnect_id", "nas_lan_url", "nas_user",
                                                "files_nas_folder" if files else "nas_folder"))
    elif name.startswith("proton"):
        fields.extend(cfg.get(k, "") for k in ("proton_cli", "files_proton_folder" if files else "proton_folder"))
    else:
        fields.extend((cfg.get("files_drive_folder" if files else "drive_folder", ""),
                       getattr(remote, "root_id", "")))
    return fields


def sync_once(cfg, dry_run=False, allow_mass_delete=False, preview_log=print,
              approved_plan=None, approval_requests=None):
    with Lock() as lk:
        if lk is None:
            log.info("Another sync is already running; skipping.")
            if approval_requests is not None:
                raise OSError("Another sync is already running. Review again when it finishes.")
            return
        db = State(os.path.join(APP_DIR, "state-sha256.db"))
        dbf = None                                          # FoneSync: its own folder and its own database
        blocked = []
        selected = targets(cfg, db)
        libraries = {}
        notice = ""
        progress = None if dry_run else Progress(selected, lambda data: atomic_json(os.path.join(APP_DIR, PROGRESS_FILE), data))
        interrupted = True
        try:
            for label, name, make in selected:
                files = name.endswith("files")
                if files and dbf is None:
                    dbf = State(os.path.join(APP_DIR, "state-fonesync.db"))
                sdb = dbf if files else db
                ts = sdb.target(name)
                remote = None
                try:
                    if progress:
                        progress.stage(name, "scanning")
                    local = LocalFS(cfg["files_local_folder"] if files else cfg["local_folder"], sdb,
                                    os.path.join(APP_DIR, "trash-fonesync" if files else "trash"))
                    remote = make(ts)
                    if not dry_run and hasattr(remote, "enable_activity"):
                        try:
                            remote.enable_activity(activity_identity(), cfg["device_name"])
                        except Exception as e:
                            log.warning("Device activity unavailable: %s", e)
                    t0 = time.time()
                    migration = cfg.get("migration_mode", False)
                    local.migration_mode = migration
                    log.info("[%s] %s: checking local files", label, "Preview" if dry_run else "Sync")
                    L, S = local.scan(), ts.all()
                    libraries["FoneSync" if files else "PhotoSync"] = local
                    if isinstance(remote, Nas):
                        remote.migration_mode = migration
                    if progress:
                        progress.stage(name, "listing")
                    if hasattr(remote, "known"):        # NAS: only files we have or had need a fingerprint first
                        remote.known = set(L) | set(S)
                    log.info("[%s] Checking remote files", label)
                    R = remote.list_all()
                    log.info("[%s] Compared %s local and %s remote files", label, len(L), len(R))
                    if migration:
                        (preview_log if dry_run else log.info)(f"[{label}] Migration mode · merging without deletions")
                    actions = migration_plan(L, R) if migration else plan(L, R, S, ts.md5s())
                    if not migration and hasattr(remote, "deleted_md5s") and any(a.kind == "upload" and a.path not in S for a in actions):
                        # photos deleted elsewhere: to this PC's Recycle bin, not uploaded again
                        actions = skip_deleted(actions, L, R, S, remote.deleted_md5s())
                    work = [a for a in actions if a.kind not in ("record", "forget")]
                    token = deletion_token(actions, L, R, deletion_scope(cfg, name, remote))
                    problem = None
                    try:
                        check_safety(actions, max(len(S), 1), cfg["max_deletes_without_asking"], cfg["max_delete_ratio"])
                    except MassDeleteError as e:
                        problem = e
                    approved = approved_plan is not None and tuple(approved_plan) == (name, token)
                    if approved_plan and approved_plan[0] == name and not approved and deletion_count(actions):
                        problem = MassDeleteError("Deletion plan changed; review and approve it again.")
                    if dry_run:
                        preview_log(f"\n{label}: {len(L)} files on this PC, {len(R)} there. Would do {len(work)} changes:")
                        for a in work:
                            preview_log("  " + preview_action(a, target_name(name, label)))
                        if problem:
                            log.info("[%s] Reviewing %s planned deletions", label, deletion_count(actions))
                        sources = remote.deletion_sources(actions, L) if problem and hasattr(remote, "deletion_sources") else {}
                        review = deletion_review(label, name, token, actions, len(S), sources, cfg["device_name"])
                        if deletion_count(actions):
                            preview_log(review.summary)
                        if problem:
                            if approval_requests is not None:
                                preview_log("Your confirmation is required. Choose Review & confirm deletions to review the affected files and continue.")
                                approval_requests[name] = review
                            else:
                                preview_log(f"Approval required. After reviewing: photosync sync --approve-delete-plan {name} {token}")
                        continue
                    if problem and not approved and not allow_mass_delete:
                        raise problem
                    if progress:
                        progress.plan(name, L, R, actions)
                    counts = execute(actions, local, remote, ts, cfg["device_name"].replace(" ", "-"),
                                     time.strftime("%Y%m%d-%H%M"), lambda m: log.info(f"[{label}] {m}"),
                                     progress=(lambda event, action, size: progress.event(name, event, action, size)) if progress else None)
                    if progress:
                        errors = counts.get("errors", 0)
                        progress.finish_target(name, "error" if errors else "complete",
                                               "See activity log for failed operations." if errors else "", errors)
                    if name == "nas" and not counts.get("errors"):
                        try:
                            album_styles.sync_styles(sys.modules[__name__], cfg, remote)
                        except Exception as e:
                            log.warning("[%s] Album appearance sync unavailable: %s", label, e)
                    if work:
                        log.info(f"[{label}] sync finished in {time.time() - t0:.0f}s: " + ", ".join(
                            f"{k} {v}" for k, v in sorted(counts.items()) if k not in ("record", "forget")))
                except MassDeleteError as e:
                    blocked.append(f"{label}: {e}")
                    if progress:
                        progress.finish_target(name, "blocked", str(e))
                except Exception as e:       # one target down (offline, Google blocked...) - keep the other going
                    log.warning(f"[{label}] sync failed, will retry: {e}")
                    if progress:
                        progress.finish_target(name, "error", "Target unavailable or synchronization failed. See activity log.", 1)
                    if dry_run:
                        preview_log(f"{label}: CHECK FAILED — {e}")
                finally:
                    if hasattr(remote, "logout"):
                        remote.logout()
            interrupted = False
        finally:
            try:
                db.close()
                if dbf is not None:
                    dbf.close()
            except BaseException:
                interrupted = True
                raise
            finally:
                if progress:
                    if not interrupted:
                        progress.data["checking_media"] = True
                        progress.publish(True)
                        try:
                            report, notice = health.update(APP_DIR, progress.data, libraries, atomic_json)
                            if report["message"]:
                                log.warning(report["message"])
                        except Exception as exc:
                            log.warning("Health check incomplete: %s", exc)
                            notice = "Health check incomplete. Check the activity log."
                            progress.data["health_error"] = True
                        finally:
                            progress.data["checking_media"] = False
                    progress.finish(interrupted)
        if blocked:
            error = MassDeleteError(" / ".join(blocked))
            error.notice = notice
            raise error
        return notice


def cmd_sync(args):
    try:
        sync_once(load_config(), args.dry_run, args.allow_mass_delete,
                  approved_plan=getattr(args, "approve_delete_plan", None))
    except MassDeleteError as e:
        log.warning(str(e))
        sys.exit(2)


def cmd_run(args):
    if background_pid() or os.path.exists(STOP_FILE):
        return
    if not os.path.isfile(CONFIG):
        return
    with open(PID_FILE, "w") as f:
        f.write(str(os.getpid()))
    try:
        while not os.path.exists(STOP_FILE):
            cfg = load_config()
            stop = False
            try:
                notice = sync_once(cfg)
            except MassDeleteError as e:
                log.warning(str(e) + " Background sync paused until you run it by hand.")
                notice = getattr(e, "notice", "Synchronization paused.")
                stop = True
            except Exception as e:
                log.warning(f"Sync failed, will retry: {e}")
                notice = "Synchronization failed. Check the activity log."
            if notice and sys.platform == "win32":
                try:
                    health.desktop_alert(notice)
                except Exception as exc:
                    log.warning("Could not display notification: %s", exc)
            if stop:
                return
            deadline = time.monotonic() + max(1, cfg["interval_minutes"]) * 60
            while time.monotonic() < deadline and not os.path.exists(STOP_FILE):
                time.sleep(1)
    finally:
        try:
            with open(PID_FILE) as f:
                own = f.read().strip() == str(os.getpid())
            if own:
                os.remove(PID_FILE)
        except OSError:
            pass
        log.info("Background sync stopped.")


# ------------------------------------------------------------------ background
RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
PID_FILE = os.path.join(APP_DIR, "background.pid")
STOP_FILE = os.path.join(APP_DIR, "stop.request")
INSTALLED_EXE = os.path.join(APP_DIR, "bin", "PhotoSync.exe")   # the copy that runs at login


def background_command():
    if FROZEN:
        exe = sys.executable if os.path.basename(sys.executable).lower() == "photosync.exe" else INSTALLED_EXE
        return [exe, "run"]
    pyw = os.path.join(os.path.dirname(sys.executable), "pythonw.exe")
    return [pyw if os.path.exists(pyw) else sys.executable, os.path.abspath(__file__), "run"]


def background_pid():
    try:
        with open(PID_FILE) as f:
            pid = int(f.read().strip())
    except (OSError, ValueError):
        return None
    if sys.platform == "win32":
        import csv
        out = subprocess.run(["tasklist", "/FI", f"PID eq {pid}", "/FO", "CSV", "/NH"],
                             capture_output=True, text=True, creationflags=0x08000000).stdout
        return pid if any(len(row) >= 2 and row[1] == str(pid)
                          and row[0].lower() in ("photosync.exe", "python.exe", "pythonw.exe")
                          for row in csv.reader(out.splitlines())) else None
    try:
        os.kill(pid, 0)
        return pid
    except OSError:
        return None


def stop_background():
    pid = background_pid()
    if pid:
        os.kill(pid, signal.SIGTERM)
        print("Stopped the running background sync.")
    if os.path.exists(PID_FILE):
        os.remove(PID_FILE)


def request_background_stop():
    # Cooperative pause: finish the current pass before stopping.
    os.makedirs(APP_DIR, exist_ok=True)
    with open(STOP_FILE, "w"):
        pass


def start_background():
    if background_pid():
        return
    if os.path.exists(STOP_FILE):
        os.remove(STOP_FILE)
    flags = 0x00000008 | 0x00000200 if sys.platform == "win32" else 0  # DETACHED_PROCESS | NEW_PROCESS_GROUP
    subprocess.Popen(background_command(), creationflags=flags, close_fds=True,
                     stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def set_autostart(on):
    import winreg
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_SET_VALUE) as k:
        if on:
            winreg.SetValueEx(k, "PhotoSync", 0, winreg.REG_SZ, subprocess.list2cmdline(background_command()))
        else:
            try:
                winreg.DeleteValue(k, "PhotoSync")
            except FileNotFoundError:
                pass


def cmd_install(args):
    if sys.platform != "win32":
        sys.exit("install is for Windows. Use  photosync run  to sync in the foreground.")
    if not os.path.exists(CONFIG):
        cmd_setup(args)
    print("\nPreview of the next sync (nothing is changed yet):")
    sync_once(load_config(), dry_run=True)
    if input("\nStart background sync now and at every login? [Y/n] ").strip().lower() in ("n", "no"):
        return
    stop_background()
    if FROZEN and os.path.normcase(sys.executable) != os.path.normcase(INSTALLED_EXE):
        os.makedirs(os.path.dirname(INSTALLED_EXE), exist_ok=True)
        for _ in range(10):                     # the old copy may take a moment to exit
            try:
                shutil.copyfile(sys.executable, INSTALLED_EXE)
                break
            except PermissionError:
                time.sleep(0.5)
        print(f"Installed PhotoSync {VERSION}.")
    set_autostart(True)
    start_background()
    print("\nDone. PhotoSync now syncs in the background and starts when you log in.")
    if FROZEN:
        print("You can delete the downloaded file; a copy is kept in", os.path.dirname(INSTALLED_EXE))
        print("To update later, just open the newer PhotoSync-x.y.z.exe.")


def cmd_uninstall(args):
    stop_background()
    if sys.platform == "win32":
        set_autostart(False)
    print("Background sync is off and removed from startup.")
    print(f"Your photos and settings ({APP_DIR}) were not touched.")


def cmd_status(args):
    print(f"PhotoSync {VERSION}\n")
    cfg = load_config()
    shown = {k: ("(saved, encrypted)" if k == "nas_password" and v else v) for k, v in cfg.items()}
    print(json.dumps(shown, indent=2))
    print("\nBackground sync:", "running" if background_pid() else "not running")
    p = os.path.join(APP_DIR, "photosync.log")
    if os.path.exists(p):
        with open(p, encoding="utf-8") as f:
            print("\nLast log lines:\n" + "".join(f.readlines()[-20:]))


def main():
    if sys.platform == "win32" and len(sys.argv) == 2:
        from photosync.external_photo import is_photo_path, show_photo
        if is_photo_path(sys.argv[1]):
            show_photo(sys.argv[1])
            return
    if sys.platform == "win32" and len(sys.argv) == 1:
        from photosync.qt_desktop import launch
        launch(sys.modules[__name__])
        return
    if DATA_LOCATION_ERROR:
        raise SystemExit(DATA_LOCATION_ERROR)
    if len(sys.argv) == 2 and sys.argv[1] in ("prepare-upgrade", "prepare-uninstall"):
        # Called by the installer: do not kill a live sync, and never remove user data.
        if background_pid() or os.path.exists(os.path.join(APP_DIR, "sync.lock")):
            raise SystemExit(2)
        if sys.argv[1] == "prepare-uninstall":
            set_autostart(False)
        raise SystemExit(0)
    ap = argparse.ArgumentParser(prog="photosync", description="Two-way photo sync with Google Drive (SHA-256-based)")
    sub = ap.add_subparsers(dest="cmd")
    sub.add_parser("install", help="set up and start background sync").set_defaults(fn=cmd_install)
    sub.add_parser("uninstall", help="stop background sync").set_defaults(fn=cmd_uninstall)
    sub.add_parser("setup", help="choose folders and sign in").set_defaults(fn=cmd_setup)
    s = sub.add_parser("sync")
    s.add_argument("--dry-run", action="store_true")
    approvals = s.add_mutually_exclusive_group()
    approvals.add_argument("--allow-mass-delete", action="store_true",
                           help="legacy broad override for this manual run; prefer --approve-delete-plan")
    approvals.add_argument("--approve-delete-plan", nargs=2, metavar=("TARGET", "TOKEN"),
                           help="approve only the exact target and token printed by Preview")
    s.set_defaults(fn=cmd_sync)
    sub.add_parser("run").set_defaults(fn=cmd_run)
    sub.add_parser("status").set_defaults(fn=cmd_status)
    ap.add_argument("--version", action="version", version=f"PhotoSync {VERSION}")
    own_window = _console()
    args = ap.parse_args()
    double_clicked = args.cmd is None
    setup_logging(console=sys.stdout is not None)
    try:
        if not double_clicked:
            args.fn(args)
        elif not os.path.exists(CONFIG) or (FROZEN and os.path.normcase(sys.executable) != os.path.normcase(INSTALLED_EXE)):
            print(f"PhotoSync {VERSION}\n")
            cmd_install(args)        # first time, or a newer version was opened: set up / update
        else:
            menu(args)
    except MassDeleteError as e:
        print(e)
    finally:
        if double_clicked or own_window:
            input("\nPress Enter to close.")


def menu(args):
    """What you see when you open PhotoSync after it is set up."""
    while True:
        print(f"\nPhotoSync {VERSION} - background sync is " + ("running" if background_pid() else "NOT running"))
        print("  1  Sync now\n  2  Preview (show what would change)\n  3  Status and recent log\n"
              "  4  Settings (folders, Google Drive, NAS, Proton Drive)\n  5  Start background sync\n  6  Stop background sync\n  0  Close")
        c = input("Choose: ").strip()
        args.dry_run, args.allow_mass_delete = c == "2", False
        if c in ("1", "2"):
            sync_once(load_config(), args.dry_run)
            print("Done.")
        elif c == "3":
            cmd_status(args)
        elif c == "4":
            cmd_setup(args)
        elif c == "5":
            cmd_install(args)
        elif c == "6":
            cmd_uninstall(args)
        elif c in ("0", ""):
            return


if __name__ == "__main__":
    main()
