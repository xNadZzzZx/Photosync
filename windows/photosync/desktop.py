"""Windows desktop interface. The existing CLI remains available for automation."""
import contextlib
import io
import os
import queue
import shutil
import subprocess
import threading
import tkinter as tk
from tkinter import ttk, filedialog, messagebox, simpledialog
from .gallery import Gallery


def launch(cli):
    root = tk.Tk()
    root.title("PhotoSync " + cli.VERSION)
    root.geometry("1120x780")
    root.minsize(790, 580)
    if cli.DATA_LOCATION_ERROR:
        messagebox.showerror("PhotoSync", cli.DATA_LOCATION_ERROR, parent=root)
        root.destroy()
        return
    cli.setup_logging(console=False)
    cfg = cli.load_config()
    # A new NAS-only user need not sign into Google unless they enable it.
    if not os.path.isfile(cli.CONFIG):
        cfg["google_enabled"] = False
    jobs = queue.Queue()
    busy = False
    values = {}
    inputs = []
    status = tk.StringVar(value="Ready")
    background = tk.StringVar(value="")
    book = ttk.Notebook(root)
    book.pack(fill="both", expand=True, padx=14, pady=(12, 6))
    pictures = ttk.Frame(book, padding=12)
    overview = ttk.Frame(book, padding=14)
    folders = ttk.Frame(book, padding=14)
    nas = ttk.Frame(book, padding=14)
    cloud = ttk.Frame(book, padding=14)
    book.add(pictures, text="Gallery")
    book.add(overview, text="Sync & activity")
    book.add(folders, text="Folders")
    book.add(nas, text="Synology NAS")
    book.add(cloud, text="Cloud accounts")
    gallery = Gallery(pictures, cli)
    book.bind("<<NotebookTabChanged>>", lambda _: gallery.set_active(book.select() == str(pictures)))
    footer = ttk.Frame(root, padding=10)
    footer.pack(fill="x")
    ttk.Label(footer, textvariable=status, wraplength=530).pack(side="left", fill="x", expand=True)

    def button(parent, title, command, **kw):
        b = ttk.Button(parent, text=title, command=command)
        b.pack(**kw)
        inputs.append(b)
        return b

    def heading(parent, text):
        ttk.Label(parent, text=text, font=("Segoe UI", 14, "bold")).pack(anchor="w", pady=(7, 8))

    def field(parent, key, label, browse=None, password=False, initial=None):
        line = ttk.Frame(parent)
        line.pack(fill="x", pady=4)
        ttk.Label(line, text=label, width=26).pack(side="left")
        v = tk.StringVar(value=str(cfg.get(key, "") if initial is None else initial))
        values[key] = v
        e = ttk.Entry(line, textvariable=v, show="*" if password else "")
        e.pack(side="left", fill="x", expand=True)
        inputs.append(e)
        if browse:
            def pick():
                p = (filedialog.askdirectory(parent=root) if browse == "dir"
                     else filedialog.askopenfilename(parent=root))
                if p:
                    v.set(os.path.normpath(p))
            button(line, "Browse...", pick, side="left", padx=(6, 0))
        return v

    def check(parent, key, label):
        v = tk.BooleanVar(value=bool(cfg.get(key, False)))
        values[key] = v
        w = ttk.Checkbutton(parent, text=label, variable=v)
        w.pack(anchor="w", pady=3)
        inputs.append(w)
        return v

    def append(text):
        activity.configure(state="normal")
        activity.insert("end", str(text) + "\n")
        activity.see("end")
        activity.configure(state="disabled")

    def refresh_log():
        p = os.path.join(cli.APP_DIR, "photosync.log")
        try:
            with open(p, "rb") as f:
                f.seek(max(0, os.path.getsize(p) - 50000))
                text = f.read().decode("utf-8", errors="replace")
        except OSError:
            text = "No activity yet."
        activity.configure(state="normal")
        activity.delete("1.0", "end")
        activity.insert("end", text)
        activity.see("end")
        activity.configure(state="disabled")

    def set_busy(on):
        nonlocal busy
        busy = on
        for w in inputs:
            w.configure(state="disabled" if on else "normal")
        save_button.configure(state="disabled" if on else "normal")

    def work(label, task, finished=None):
        if busy:
            return
        set_busy(True)
        status.set(label)
        def run():
            try:
                result = task()
                jobs.put((True, result, finished))
            except Exception as e:
                jobs.put((False, str(e), finished))
        threading.Thread(target=run, daemon=True).start()

    def tick():
        try:
            while True:
                ok, result, callback = jobs.get_nowait()
                set_busy(False)
                if ok:
                    status.set("Completed")
                    if callback:
                        callback(result)
                else:
                    status.set("Action failed")
                    messagebox.showerror("PhotoSync", result, parent=root)
        except queue.Empty:
            pass
        try:
            running = cli.background_pid() is not None
            stopping = running and os.path.exists(cli.STOP_FILE)
            background.set("Background sync: " + ("finishing current pass" if stopping else "running" if running else "stopped"))
        except Exception:
            background.set("Background status unavailable")
        root.after(1500, tick)

    heading(overview, "Your shared photo and file library")
    ttk.Label(overview, textvariable=background).pack(anchor="w", pady=(0, 10))
    ttk.Label(overview, text="Configure your folders and accounts, save, then preview before synchronizing.",
              wraplength=720).pack(anchor="w", pady=(0, 8))
    bar = ttk.Frame(overview)
    bar.pack(fill="x")
    def saved_cfg():
        if not os.path.isfile(cli.CONFIG):
            raise ValueError("Save your settings first.")
        return cli.load_config()

    def run_sync(preview, review=False, approved_plan=None):
        def task():
            c = saved_cfg()
            if cli.background_pid():
                raise ValueError("Pause background sync and wait for it to finish before running a manual sync.")
            if not cli.targets(c, None):
                raise ValueError("Enable at least one sync target in Settings.")
            lines, pending = [], {}
            cli.sync_once(c, dry_run=preview, preview_log=lines.append,
                          approved_plan=approved_plan, approval_requests=pending)
            return lines, pending
        def done(result):
            lines, pending = result
            refresh_log()
            if preview:
                append("\nPREVIEW\n" + ("\n".join(lines) if lines else "No preview results. Check the log for errors."))
            status.set("Preview complete - check activity" if preview else "Sync pass complete - check activity for errors")
            if review:
                if not pending:
                    messagebox.showinfo("Large deletions", "No large deletion plan found. Check the activity log.")
                    return
                options = "\n".join(f"{name}: {row[0]} — {row[2]}" for name,row in pending.items())
                name = simpledialog.askstring("Choose deletion target", options + "\n\nEnter the target ID to review:")
                if name not in pending:
                    return
                label, token, summary, paths = pending[name]
                sample = "\n".join(paths[:10])
                if messagebox.askyesno("Approve this deletion plan?", label + "\n" + summary + "\n" + sample
                                       + "\n\nSee Preview for the full list. Only approve intentional deletions."):
                    run_sync(False, approved_plan=(name, token))
        work("Preparing preview..." if preview else "Synchronizing...", task, done)

    button(bar, "Preview", lambda: run_sync(True), side="left", padx=3)
    button(bar, "Sync now", lambda: run_sync(False), side="left", padx=3)
    button(bar, "Review large deletes", lambda: run_sync(True, review=True), side="left", padx=3)

    autostart = tk.BooleanVar(value=True)
    ac = ttk.Checkbutton(overview, text="Start PhotoSync when I sign in to Windows", variable=autostart)
    ac.pack(anchor="w", pady=8)
    inputs.append(ac)

    def start():
        c = saved_cfg()
        if not cli.targets(c, None):
            raise ValueError("Enable a sync target first.")
        if not cli.FROZEN or os.path.basename(cli.sys.executable).lower() != "photosync.exe":
            raise ValueError("Install PhotoSync using the Windows Setup installer before starting background sync.")
        cli.set_autostart(auto_choice)
        cli.start_background()

    def start_clicked():
        nonlocal auto_choice
        auto_choice = bool(autostart.get())
        work("Starting background sync...", start)
    auto_choice = True
    button(bar, "Start background", start_clicked, side="left", padx=3)
    def pause():
        cli.set_autostart(False)
        cli.request_background_stop()
    button(bar, "Pause background", lambda: work("Requesting safe pause...", pause), side="left", padx=3)
    heading(overview, "Recent activity")
    logframe = ttk.Frame(overview)
    logframe.pack(fill="both", expand=True)
    activity = tk.Text(logframe, wrap="word", height=14, state="disabled", font=("Consolas", 10))
    scroll = ttk.Scrollbar(logframe, command=activity.yview)
    activity.configure(yscrollcommand=scroll.set)
    scroll.pack(side="right", fill="y")
    activity.pack(fill="both", expand=True)
    button(overview, "Refresh activity", refresh_log, anchor="e", pady=5)

    heading(folders, "Local storage")
    field(folders, "local_folder", "Local photo copy (PC)", "dir")
    check(folders, "files_enabled", "Enable FoneSync documents and files")
    field(folders, "files_local_folder", "Local FoneSync copy (PC)", "dir")
    field(folders, "data_dir", "Windows settings/database", "dir", initial=cli.APP_DIR)
    ttk.Label(folders, text="PhotoSync downloads the existing shared NAS library into the local photo folder above. It may already contain photos; no new shared NAS folder is required. Application data is only for settings, logs and the database; choose a separate empty folder for that on a new PC, or leave it unchanged.",
              wraplength=690).pack(anchor="w", pady=8)
    field(folders, "interval_minutes", "Sync interval (minutes)")
    field(folders, "device_name", "Device name")
    heading(nas, "Synology NAS connection")
    ttk.Label(nas, text="Use exactly the same NAS photo and FoneSync paths as on your Android devices. Do not create a separate NAS folder for Windows.", wraplength=720).pack(anchor="w", pady=(0, 8))
    check(nas, "nas_enabled", "Sync photos with Synology NAS")
    field(nas, "nas_quickconnect_id", "QuickConnect ID")
    field(nas, "nas_lan_url", "LAN URL (prefer HTTPS)")
    field(nas, "nas_user", "Username")
    field(nas, "password", "Password", password=True, initial="")
    field(nas, "otp", "2-step code (if required)", password=True, initial="")
    field(nas, "nas_folder", "Existing NAS photo folder")
    check(nas, "files_nas", "Sync FoneSync files with NAS")
    field(nas, "files_nas_folder", "Existing NAS FoneSync folder")
    heading(cloud, "Google Drive")
    check(cloud, "google_enabled", "Sync photos with Google Drive")
    field(cloud, "drive_folder", "Google photo folder")
    field(cloud, "google_key", "Desktop OAuth JSON", "file", initial="")
    check(cloud, "files_google", "Sync FoneSync with Google Drive")
    field(cloud, "files_drive_folder", "Google FoneSync folder")
    heading(cloud, "Proton Drive")
    check(cloud, "proton_enabled", "Sync photos with Proton Drive")
    field(cloud, "proton_cli", "Proton executable", "file")
    field(cloud, "proton_folder", "Proton photo folder")
    check(cloud, "files_proton", "Sync FoneSync with Proton Drive")
    field(cloud, "files_proton_folder", "Proton FoneSync folder")

    def form():
        c = dict(cli.load_config())
        extra = {}
        for k, v in values.items():
            val = v.get()
            if k in ("password", "otp", "data_dir", "google_key"):
                extra[k] = val
            else:
                c[k] = val.strip() if isinstance(val, str) else val
        c["interval_minutes"] = int(c["interval_minutes"])
        if not 1 <= c["interval_minutes"] <= 1440:
            raise ValueError("Choose an interval between 1 and 1440 minutes.")
        for k in ("nas_folder", "files_nas_folder"):
            if not c[k].strip("/"):
                raise ValueError("Choose a specific NAS folder, not the server root.")
            c[k] = "/" + c[k].strip("/")
        if not any(c[k] for k in ("nas_enabled", "google_enabled", "proton_enabled")) and not c["files_enabled"]:
            raise ValueError("Enable at least one sync target. For your existing NAS library, enable Synology NAS on its tab.")
        if c["files_enabled"] and not any(c[k] for k in ("files_nas", "files_google", "files_proton")):
            raise ValueError("Choose at least one FoneSync target.")
        if (c["nas_enabled"] or (c["files_enabled"] and c["files_nas"])) and (
                not c["nas_user"] or not (c["nas_quickconnect_id"] or c["nas_lan_url"])):
            raise ValueError("Enter the NAS address and username.")
        return c, extra

    def validate_storage(c, extra):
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
        old = cli.load_config()
        keys = ("local_folder", "files_local_folder", "nas_folder", "files_nas_folder",
                "nas_user", "nas_quickconnect_id", "nas_lan_url", "drive_folder",
                "files_drive_folder", "proton_folder", "files_proton_folder")
        if any(os.path.isfile(os.path.join(cli.APP_DIR, x)) for x in ("state-sha256.db", "state-fonesync.db")):
            if any(c[k] != old[k] for k in keys):
                raise ValueError("Sync history exists. Changing library paths or NAS identity requires a safe migration; existing settings were not changed.")

    def save():
        try:
            c, extra = form()
            validate_storage(c, extra)
            if cli.background_pid() or os.path.exists(os.path.join(cli.APP_DIR, "sync.lock")):
                raise ValueError("Pause background sync and wait for the current pass to finish before saving settings.")
        except Exception as e:
            messagebox.showerror("PhotoSync", str(e), parent=root)
            return

        def task():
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
        def saved(_):
            values["password"].set("")
            values["otp"].set("")
            values["google_key"].set("")
            values["data_dir"].set(cli.APP_DIR)
            book.select(overview)
            gallery.refresh()
            status.set("Settings saved. Preview before starting synchronization.")
            refresh_log()
        work("Saving settings and checking selected accounts (browser sign-in may open)...", task, saved)

    save_button = ttk.Button(footer, text="Save settings", command=save)
    save_button.pack(side="right")
    def close():
        if busy:
            messagebox.showinfo("PhotoSync", "Please finish the current operation before closing.", parent=root)
        else:
            root.destroy()
    root.protocol("WM_DELETE_WINDOW", close)
    refresh_log()
    if not os.path.isfile(cli.CONFIG):
        book.select(folders)
        status.set("First setup: choose local storage, connect your existing NAS or cloud library, and save.")
    else:
        book.select(pictures)
        gallery.set_active(True)
    tick()
    root.mainloop()
