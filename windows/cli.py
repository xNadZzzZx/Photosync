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

FROZEN = getattr(sys, "frozen", False)          # running as photosync.exe
HERE = os.path.dirname(sys.executable if FROZEN else os.path.abspath(__file__))
sys.path.insert(0, HERE)
from photosync.engine import plan, execute, check_safety, MassDeleteError  # noqa: E402
from photosync.state import State  # noqa: E402
from photosync.localfs import LocalFS  # noqa: E402
from photosync.drive import Auth, Drive, DriveError  # noqa: E402
from photosync.nas import Nas, NasError, NeedOtp  # noqa: E402
from photosync import secret  # noqa: E402

APP_DIR = os.path.join(os.environ.get("LOCALAPPDATA") or os.path.expanduser("~/.local/share"), "PhotoSync")
CONFIG = os.path.join(APP_DIR, "config.json")
DEFAULTS = {
    "local_folder": os.path.join(os.path.expanduser("~"), "Pictures", "PhotoSync"),
    "google_enabled": True,
    "drive_folder": "PhotoSync",
    "nas_enabled": False,
    "nas_quickconnect_id": "",
    "nas_lan_url": "",
    "nas_user": "",
    "nas_password": "",
    "nas_device_id": "",
    "nas_folder": "/photo/PhotoSync",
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
    with open(CONFIG, "w", encoding="utf-8") as f:
        json.dump(cfg, f, indent=2)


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

    if not cfg["google_enabled"] and not cfg["nas_enabled"]:
        print("\nNeither Google Drive nor the NAS is on, so there is nothing to sync with.")
    cfg["interval_minutes"] = max(1, int(ask("\nSync every how many minutes", cfg["interval_minutes"])))
    save_config(cfg)
    print("\nSettings saved to", CONFIG)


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
    return out


def sync_once(cfg, dry_run=False, allow_mass_delete=False):
    with Lock() as lk:
        if lk is None:
            log.info("Another sync is already running; skipping.")
            return
        db = State(os.path.join(APP_DIR, "state-sha256.db"))
        blocked = []
        try:
            for label, name, make in targets(cfg, db):
                ts = db.target(name)
                remote = None
                try:
                    local = LocalFS(cfg["local_folder"], db, os.path.join(APP_DIR, "trash"))
                    remote = make(ts)
                    t0 = time.time()
                    L, R, S = local.scan(), remote.list_all(), ts.all()
                    actions = plan(L, R, S, ts.md5s())
                    work = [a for a in actions if a.kind not in ("record", "forget")]
                    if dry_run:
                        print(f"\n{label}: {len(L)} files on this PC, {len(R)} there. Would do {len(work)} changes:")
                        for a in work:
                            print(f"  {a.kind:13} {a.path}" + (f" -> {a.dest}" if a.dest else "") + f"   ({a.reason})")
                        continue
                    if not allow_mass_delete:
                        check_safety(actions, max(len(S), 1), cfg["max_deletes_without_asking"], cfg["max_delete_ratio"])
                    counts = execute(actions, local, remote, ts, cfg["device_name"].replace(" ", "-"),
                                     time.strftime("%Y%m%d-%H%M"), lambda m: log.info(f"[{label}] {m}"))
                    if work:
                        log.info(f"[{label}] sync finished in {time.time() - t0:.0f}s: " + ", ".join(
                            f"{k} {v}" for k, v in sorted(counts.items()) if k not in ("record", "forget")))
                except MassDeleteError as e:
                    blocked.append(f"{label}: {e}")
                except Exception as e:       # one target down (offline, Google blocked...) - keep the other going
                    log.warning(f"[{label}] sync failed, will retry: {e}")
                finally:
                    if hasattr(remote, "logout"):
                        remote.logout()
        finally:
            db.close()
        if blocked:
            raise MassDeleteError(" / ".join(blocked))


def cmd_sync(args):
    try:
        sync_once(load_config(), args.dry_run, args.allow_mass_delete)
    except MassDeleteError as e:
        log.warning(str(e))
        sys.exit(2)


def cmd_run(args):
    cfg = load_config()
    with open(PID_FILE, "w") as f:
        f.write(str(os.getpid()))
    with_ = [label for label, _, _ in targets(cfg, None)]
    log.info(f"PhotoSync running: {cfg['local_folder']} <-> {' + '.join(with_) or 'nothing'} every {cfg['interval_minutes']} min")
    while True:
        try:
            sync_once(cfg)
        except MassDeleteError as e:
            log.warning(str(e) + " Background sync paused until you run it by hand.")
            return
        except Exception as e:  # network down, laptop asleep, etc. - try again next round
            log.warning(f"Sync failed, will retry: {e}")
        time.sleep(cfg["interval_minutes"] * 60)


# ------------------------------------------------------------------ background
RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
PID_FILE = os.path.join(APP_DIR, "background.pid")


def background_command():
    if FROZEN:
        return [os.path.join(HERE, "photosync-background.exe"), "run"]
    pyw = os.path.join(os.path.dirname(sys.executable), "pythonw.exe")
    return [pyw if os.path.exists(pyw) else sys.executable, os.path.abspath(__file__), "run"]


def background_pid():
    try:
        with open(PID_FILE) as f:
            pid = int(f.read().strip())
    except (OSError, ValueError):
        return None
    if sys.platform == "win32":
        out = subprocess.run(["tasklist", "/FI", f"PID eq {pid}", "/NH"], capture_output=True, text=True).stdout
        return pid if str(pid) in out else None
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


def start_background():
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
    set_autostart(True)
    start_background()
    print("\nDone. PhotoSync now syncs in the background and starts when you log in.")
    print("Check on it any time with:  photosync status")
    if FROZEN:
        print(f"Keep this folder where it is ({HERE}); startup runs PhotoSync from here.")


def cmd_uninstall(args):
    stop_background()
    if sys.platform == "win32":
        set_autostart(False)
    print("Background sync is off and removed from startup.")
    print(f"Your photos and settings ({APP_DIR}) were not touched.")


def cmd_status(args):
    cfg = load_config()
    shown = {k: ("(saved, encrypted)" if k == "nas_password" and v else v) for k, v in cfg.items()}
    print(json.dumps(shown, indent=2))
    print("\nBackground sync:", "running" if background_pid() else "not running")
    p = os.path.join(APP_DIR, "photosync.log")
    if os.path.exists(p):
        with open(p, encoding="utf-8") as f:
            print("\nLast log lines:\n" + "".join(f.readlines()[-20:]))


def main():
    ap = argparse.ArgumentParser(prog="photosync", description="Two-way photo sync with Google Drive (SHA-256-based)")
    sub = ap.add_subparsers(dest="cmd")
    sub.add_parser("install", help="set up and start background sync").set_defaults(fn=cmd_install)
    sub.add_parser("uninstall", help="stop background sync").set_defaults(fn=cmd_uninstall)
    sub.add_parser("setup", help="choose folders and sign in").set_defaults(fn=cmd_setup)
    s = sub.add_parser("sync")
    s.add_argument("--dry-run", action="store_true")
    s.add_argument("--allow-mass-delete", action="store_true")
    s.set_defaults(fn=cmd_sync)
    sub.add_parser("run").set_defaults(fn=cmd_run)
    sub.add_parser("status").set_defaults(fn=cmd_status)
    args = ap.parse_args()
    double_clicked = args.cmd is None
    if double_clicked:   # opened from Explorer: install if needed, otherwise show status
        args.cmd, args.fn = ("status", cmd_status) if background_pid() else ("install", cmd_install)
    setup_logging(console=sys.stdout is not None)
    try:
        args.fn(args)
    finally:
        if double_clicked:
            input("\nPress Enter to close.")


if __name__ == "__main__":
    main()
