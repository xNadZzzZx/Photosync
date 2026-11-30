"""Shared desktop configuration validation and account setup."""
import os
import shutil
import subprocess


def suggested_data_dir(cli, path):
    path = os.path.abspath(path)
    if os.path.normcase(os.path.realpath(path)) == os.path.normcase(os.path.realpath(cli.APP_DIR)):
        return path
    if not cli.can_choose_data_dir():
        raise ValueError("Existing settings and synchronization history must remain in their current folder.")
    if os.path.isdir(path) and os.listdir(path):
        base = os.path.join(path, "PhotoSyncData")
        candidate = base
        number = 2
        while os.path.exists(candidate) and (not os.path.isdir(candidate) or os.listdir(candidate)):
            candidate = base + "-" + str(number)
            number += 1
        return candidate
    return path


def validate_form(cli, c):
    c = dict(c)
    c["interval_minutes"] = int(c["interval_minutes"])
    if not 1 <= c["interval_minutes"] <= 1440:
        raise ValueError("Choose an interval between 1 and 1440 minutes.")
    for k in ("nas_folder", "files_nas_folder"):
        if not c[k].strip("/"):
            raise ValueError("Choose a specific NAS folder, not the server root.")
        c[k] = "/" + c[k].strip("/")
    if not any(c[k] for k in ("nas_enabled", "google_enabled", "proton_enabled")) and not c["files_enabled"]:
        raise ValueError("Enable at least one sync target.")
    if c["files_enabled"] and not any(c[k] for k in ("files_nas", "files_google", "files_proton")):
        raise ValueError("Choose at least one FoneSync target.")
    if (c["nas_enabled"] or (c["files_enabled"] and c["files_nas"])) and (
            not c["nas_user"] or not (c["nas_quickconnect_id"] or c["nas_lan_url"])):
        raise ValueError("Enter the NAS address and username.")
    return c


def validate_storage(cli, c, extra):
    paths = [("Photo library", c["local_folder"]), ("Application data", extra["data_dir"])]
    if c["files_enabled"]:
        paths.append(("FoneSync library", c["files_local_folder"]))
    normalized = []
    for label, path in paths:
        if not os.path.isabs(path):
            raise ValueError(label + ": choose an absolute folder.")
        full = os.path.normcase(os.path.realpath(path))
        for other_label, other in normalized:
            try:
                common = os.path.commonpath([full, other])
            except ValueError:
                continue
            if common in (full, other):
                raise ValueError(label + " overlaps " + other_label)
        normalized.append((label, full))
    if cli.FROZEN:
        install = os.path.normcase(os.path.realpath(cli.HERE))
        for label, full in normalized:
            try:
                common = os.path.commonpath([full, install])
            except ValueError:
                continue
            if common in (full, install):
                raise ValueError(label + " overlaps the PhotoSync installation folder. Choose a separate directory.")
    old = cli.load_config()
    photo_history = os.path.isfile(os.path.join(cli.APP_DIR, "state-sha256.db"))
    file_history = os.path.isfile(os.path.join(cli.APP_DIR, "state-fonesync.db"))
    keys = []
    if photo_history:
        keys.extend(("local_folder", "nas_folder", "drive_folder", "proton_folder"))
        if not os.path.isdir(c["local_folder"]):
            raise ValueError("The existing photo library is unavailable. Reconnect its drive before saving.")
    if file_history:
        keys.extend(("files_local_folder", "files_nas_folder", "files_drive_folder", "files_proton_folder"))
        if c["files_enabled"] and not os.path.isdir(c["files_local_folder"]):
            raise ValueError("The existing FoneSync library is unavailable. Reconnect its drive before saving.")
    if photo_history or file_history:
        keys.extend(("nas_user", "nas_quickconnect_id", "nas_lan_url"))
    if any(c[k] != old[k] for k in keys):
        raise ValueError("Sync history exists. Changing library paths or NAS identity requires a safe migration; existing settings were not changed.")


def save_settings(cli, c, extra):
    validate_storage(cli, c, extra)
    if cli.background_pid() or os.path.exists(os.path.join(cli.APP_DIR, "sync.lock")):
        raise ValueError("Wait for synchronization to finish before saving settings.")
    if os.path.normcase(os.path.realpath(extra["data_dir"])) != os.path.normcase(os.path.realpath(cli.APP_DIR)):
        # Close log handlers before switching the new installation's data directory.
        cli.choose_data_dir(extra["data_dir"])
        for h in cli.log.handlers[:]:
            cli.log.removeHandler(h)
            h.close()
        cli.setup_logging(console=False)
    for key in ("local_folder", "files_local_folder"):
        if key == "files_local_folder" and not c["files_enabled"]:
            continue
        os.makedirs(c[key], exist_ok=True)
    if c["nas_enabled"] or (c["files_enabled"] and c["files_nas"]):
        password = extra["password"] or (cli.secret.unprotect(c["nas_password"]) if c["nas_password"] else "")
        n = cli.make_nas(c, otp=extra["otp"] or None, password=password).connect()
        try:
            c["nas_password"] = cli.secret.protect(password)
            c["nas_device_id"] = n.device_id or ""
        finally:
            n.logout()
    if c["google_enabled"] or (c["files_enabled"] and c["files_google"]):
        if extra["google_key"]:
            import json
            with open(extra["google_key"], encoding="utf-8") as f:
                if "installed" not in json.load(f):
                    raise ValueError("Select a Google Desktop app OAuth JSON.")
            if os.path.isfile(os.path.join(cli.APP_DIR, "token.json")):
                raise ValueError("Existing Google account sign-in is preserved; leave OAuth JSON blank.")
            if os.path.abspath(extra["google_key"]) != os.path.abspath(cli.SECRET):
                shutil.copyfile(extra["google_key"], cli.SECRET)
        a = cli.auth()
        if not a.token or not a.token.get("refresh_token"):
            a.sign_in()
        else:
            a.access_token()
    if c["proton_enabled"] or (c["files_enabled"] and c["files_proton"]):
        exe = cli.find_cli(c["proton_cli"])
        if not exe:
            raise ValueError("Select Proton's official proton-drive executable.")
        c["proton_cli"] = exe
        p = cli.Proton(exe, c["proton_folder"])
        try:
            p._run("filesystem", "list", "/my-files")
        except cli.ProtonError:
            subprocess.run([exe, "auth", "login"], check=True, timeout=300,
                           creationflags=0x08000000)
            p._run("filesystem", "list", "/my-files")
    cli.save_config(c)
