"""Modern Windows shell, matching PhotoSync's Android palette and navigation."""
import os
from PySide6.QtCore import Qt,QSettings,QTimer,QLockFile
from PySide6.QtWidgets import (QApplication,QButtonGroup,QCheckBox,QFileDialog,QFormLayout,QFrame,
    QHBoxLayout,QInputDialog,QLabel,QLineEdit,QMainWindow,QMessageBox,QPlainTextEdit,QPushButton,QScrollArea,
    QSpinBox,QStackedWidget,QTabWidget,QVBoxLayout,QWidget)
from .qt_common import Tasks,stylesheet,title,button
from .qt_gallery import Gallery,SECTIONS
from .qt_files import FileBrowser
from .desktop_settings import suggested_data_dir,validate_form,validate_storage,save_settings

ICONS={"Pictures":"▧","Videos":"▶","Favourites":"♡","Recently added":"◷","Albums":"▤","Screenshots":"▣",
       "FoneSync":"▱","Sync & activity":"↻","Settings":"⚙"}

class Window(QMainWindow):
    def __init__(self,cli,app):
        super().__init__()
        self.cli,self.app=cli,app
        self.prefs=QSettings("PhotoSync","Desktop")
        self.dark=self.prefs.value("dark",True,type=bool)
        self.app.setStyleSheet(stylesheet(self.dark))
        self.setWindowTitle("PhotoSync "+cli.VERSION)
        self.resize(1260,820)
        self.setMinimumSize(920,620)
        self.busy=False
        self.tasks=Tasks(self,1)
        self.fields={}
        self.actions=[]
        self.cfg=cli.load_config()
        if not os.path.isfile(cli.CONFIG):
            self.cfg["google_enabled"]=False
        outer=QWidget()
        self.setCentralWidget(outer)
        shell=QHBoxLayout(outer)
        shell.setContentsMargins(10,10,14,10)
        shell.setSpacing(18)
        self.sidebar=QFrame()
        self.sidebar.setObjectName("Sidebar")
        self.sidebar.setFixedWidth(242)
        side=QVBoxLayout(self.sidebar)
        side.setContentsMargins(12,15,12,14)
        side.setSpacing(4)
        brand=title("PhotoSync")
        brand.setContentsMargins(12,4,0,9)
        side.addWidget(brand)
        side.addWidget(title("  Your shared library","Muted"))
        self.nav={}
        self.navgroup=QButtonGroup(self)
        self.navgroup.setExclusive(True)
        for name in SECTIONS:
            self.add_nav(side,name)
        side.addSpacing(14)
        side.addWidget(title("  Files & devices","Muted"))
        for name in ("FoneSync","Sync & activity","Settings"):
            self.add_nav(side,name)
        side.addStretch()
        self.side_status=title("Not synced yet","Muted")
        self.side_status.setWordWrap(True)
        self.side_status.setContentsMargins(10,8,8,5)
        side.addWidget(self.side_status)
        self.theme=button("☀  Light mode" if self.dark else "☾  Dark mode",self.toggle_theme)
        side.addWidget(self.theme)
        version=title("Version "+cli.VERSION,"Muted")
        version.setContentsMargins(10,4,0,0)
        side.addWidget(version)
        shell.addWidget(self.sidebar)
        right=QVBoxLayout()
        right.setSpacing(8)
        top=QHBoxLayout()
        top.addWidget(button("☰",lambda:self.sidebar.setVisible(not self.sidebar.isVisible())))
        top.addStretch()
        self.top_status=title("One library · all your devices","Muted")
        top.addWidget(self.top_status)
        top.addWidget(button("⚙  Settings",lambda:self.navigate("Settings")))
        right.addLayout(top)
        self.stack=QStackedWidget()
        self.gallery=Gallery(cli)
        self.gallery.counts_changed.connect(self.update_counts)
        self.files=FileBrowser(cli)
        self.activity_page=self.build_activity()
        self.settings_page=self.build_settings()
        for p in (self.gallery,self.files,self.activity_page,self.settings_page):
            self.stack.addWidget(p)
        right.addWidget(self.stack,1)
        self.status=title("Ready","Muted")
        self.status.setWordWrap(True)
        right.addWidget(self.status)
        shell.addLayout(right,1)
        self.timer=QTimer(self)
        self.timer.setInterval(3500)
        self.timer.timeout.connect(self.refresh_status)
        self.timer.start()
        self.refresh_log()
        self.refresh_status()
        if os.path.isfile(cli.CONFIG):
            self.navigate("Pictures")
        else:
            self.navigate("Settings")
            self.status.setText("First setup: choose Windows storage, enter your existing NAS paths, then save.")

    def add_nav(self,side,name):
        b=QPushButton(ICONS[name]+"   "+name)
        b.setObjectName("Nav")
        b.setCheckable(True)
        b.clicked.connect(lambda checked=False,n=name:self.navigate(n))
        self.navgroup.addButton(b)
        self.nav[name]=b
        side.addWidget(b)

    def update_counts(self,counts):
        for name,count in counts.items():
            self.nav[name].setText(f"{ICONS[name]}   {name}   {count:,}")

    def toggle_theme(self):
        self.dark=not self.dark
        self.prefs.setValue("dark",self.dark)
        self.app.setStyleSheet(stylesheet(self.dark))
        self.theme.setText("☀  Light mode" if self.dark else "☾  Dark mode")

    def navigate(self,name):
        self.nav[name].setChecked(True)
        if name in SECTIONS:
            self.stack.setCurrentWidget(self.gallery)
            self.gallery.navigate(name)
        elif name=="FoneSync":
            self.stack.setCurrentWidget(self.files)
        elif name=="Sync & activity":
            self.stack.setCurrentWidget(self.activity_page)
            self.refresh_log()
        else:
            self.stack.setCurrentWidget(self.settings_page)
        self.gallery.set_active(name in SECTIONS)
        self.files.set_active(name=="FoneSync")

    def card(self,heading,description=""):
        f=QFrame()
        f.setObjectName("Card")
        l=QVBoxLayout(f)
        l.setContentsMargins(20,18,20,18)
        l.setSpacing(12)
        l.addWidget(title(heading,"Heading"))
        if description:
            d=title(description,"Muted")
            d.setWordWrap(True)
            l.addWidget(d)
        return f,l

    def build_activity(self):
        page=QWidget()
        l=QVBoxLayout(page)
        l.setContentsMargins(0,0,0,0)
        l.addWidget(title("Sync and activity"))
        card,cl=self.card("Shared library","Review a preview before a first synchronization. Your NAS folders remain the same as on your phones.")
        self.bg=title("Background sync: stopped","Muted")
        cl.addWidget(self.bg)
        row=QHBoxLayout()
        for label,fn,role in (("Preview",lambda:self.run_sync(True),""),("Sync now",lambda:self.run_sync(False),"Primary"),
                              ("Review large deletes",lambda:self.run_sync(True,review=True),""),
                              ("Start background",self.start_background,""),("Pause background",self.pause_background,"")):
            b=button(label,fn,role)
            self.actions.append(b)
            row.addWidget(b)
        row.addStretch()
        cl.addLayout(row)
        self.autostart=QCheckBox("Start PhotoSync at Windows sign-in")
        self.autostart.setChecked(True)
        try:
            import winreg
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER,self.cli.RUN_KEY) as key:
                winreg.QueryValueEx(key,"PhotoSync")
        except OSError:
            self.autostart.setChecked(False)
        except ImportError:
            pass
        self.actions.append(self.autostart)
        cl.addWidget(self.autostart)
        l.addWidget(card)
        log_card,log=self.card("Recent activity")
        self.log_view=QPlainTextEdit()
        self.log_view.setReadOnly(True)
        self.log_view.setLineWrapMode(QPlainTextEdit.LineWrapMode.NoWrap)
        log.addWidget(self.log_view,1)
        log.addWidget(button("↻ Refresh activity",self.refresh_log),0,Qt.AlignmentFlag.AlignRight)
        l.addWidget(log_card,1)
        return page

    def refresh_log(self):
        p=os.path.join(self.cli.APP_DIR,"photosync.log")
        try:
            with open(p,"rb") as f:
                f.seek(max(0,os.path.getsize(p)-64000))
                text=f.read().decode("utf-8",errors="replace")
        except OSError:
            text="No activity yet."
        self.log_view.setPlainText(text)
        self.log_view.verticalScrollBar().setValue(self.log_view.verticalScrollBar().maximum())

    def refresh_status(self):
        try:
            running=self.cli.background_pid() is not None
            paused=running and os.path.exists(self.cli.STOP_FILE)
            text="Finishing current pass" if paused else "Background sync running" if running else "Background sync stopped"
            if os.path.exists(os.path.join(self.cli.APP_DIR,"sync.lock")):
                text="Synchronization in progress" if not paused else text
            self.side_status.setText(text)
            self.bg.setText(text)
        except Exception:
            self.side_status.setText("Background status unavailable")

    def work(self,label,fn,done=None):
        if self.busy:
            return
        self.busy=True
        self.status.setText(label)
        for w in self.actions:
            w.setEnabled(False)
        self.settings_tabs.setEnabled(False)
        def finish():
            self.busy=False
            self.settings_tabs.setEnabled(True)
            for w in self.actions:
                w.setEnabled(True)
        def ok(value):
            finish()
            self.status.setText("Completed")
            if done:
                done(value)
            self.refresh_status()
        def fail(error):
            finish()
            self.status.setText("Action failed")
            QMessageBox.warning(self,"PhotoSync",error)
        self.tasks.submit(fn,ok,fail)

    def saved_config(self):
        if not os.path.isfile(self.cli.CONFIG):
            raise ValueError("Save your settings first.")
        c=self.cli.load_config()
        if not self.cli.targets(c,None):
            raise ValueError("Enable at least one sync target.")
        return c

    def run_sync(self,preview,review=False,approved_plan=None):
        def task():
            c=self.saved_config()
            if self.cli.background_pid():
                raise ValueError("Pause background sync and wait for it to stop before a manual sync.")
            lines, pending=[], {}
            self.cli.sync_once(c,dry_run=preview,preview_log=lines.append,
                               approved_plan=approved_plan,approval_requests=pending)
            return lines,pending
        def done(result):
            lines,pending=result
            self.refresh_log()
            if preview:
                self.log_view.appendPlainText("\nPREVIEW\n"+("\n".join(lines) if lines else "No preview results. Check the activity log for errors."))
            self.status.setText("Preview complete · review activity" if preview else "Sync pass complete · check activity for errors")
            self.gallery.refresh()
            self.files.refresh()
            if review:
                self.review_deletions(pending)
        self.work("Preparing preview…" if preview else "Synchronizing…",task,done)

    def review_deletions(self,pending):
        if not pending:
            QMessageBox.information(self,"Large deletions","No large deletion plan was found. Check Preview and the activity log.")
            return
        names=list(pending)
        labels=[pending[name][0]+" ["+name+"]" for name in names]
        selected,ok=QInputDialog.getItem(self,"Choose deletion target","Approve one target:",labels,0,False)
        if not ok:
            return
        name=names[labels.index(selected)]
        label,token,summary,paths=pending[name]
        box=QMessageBox(self)
        box.setWindowTitle("Approve this deletion plan?")
        box.setIcon(QMessageBox.Icon.Warning)
        box.setText(label+"\n"+summary)
        box.setInformativeText("Only approve intentional deletions. The exact plan will be checked again before syncing.")
        box.setDetailedText("\n".join(paths))
        box.setStandardButtons(QMessageBox.StandardButton.Yes|QMessageBox.StandardButton.Cancel)
        box.setDefaultButton(QMessageBox.StandardButton.Cancel)
        if box.exec()==QMessageBox.StandardButton.Yes:
            self.run_sync(False,approved_plan=(name,token))

    def start_background(self):
        auto=self.autostart.isChecked()
        def task():
            self.saved_config()
            if not self.cli.FROZEN or os.path.basename(self.cli.sys.executable).lower()!="photosync.exe":
                raise ValueError("Install PhotoSync using the Windows installer before starting background sync.")
            self.cli.set_autostart(auto)
            self.cli.start_background()
        self.work("Starting background sync…",task)

    def pause_background(self):
        def task():
            self.cli.set_autostart(False)
            self.cli.request_background_stop()
        self.work("Requesting safe pause…",task,lambda _:self.autostart.setChecked(False))

    def scroll_page(self):
        scroll=QScrollArea()
        scroll.setWidgetResizable(True)
        content=QWidget()
        l=QVBoxLayout(content)
        l.setContentsMargins(0,8,12,8)
        l.setSpacing(12)
        scroll.setWidget(content)
        return scroll,l

    def form_card(self,container,heading,description):
        card,layout=self.card(heading,description)
        form=QFormLayout()
        form.setFieldGrowthPolicy(QFormLayout.FieldGrowthPolicy.AllNonFixedFieldsGrow)
        form.setVerticalSpacing(10)
        form.setHorizontalSpacing(18)
        layout.addLayout(form)
        container.addWidget(card)
        return form

    def field(self,form,key,label,browse=None,initial=None,password=False):
        value=str(self.cfg.get(key,"") if initial is None else initial)
        e=QLineEdit(value)
        e.setMinimumWidth(200)
        if password:
            e.setEchoMode(QLineEdit.EchoMode.Password)
        self.fields[key]=e
        if not browse:
            form.addRow(label,e)
        else:
            wrap=QWidget()
            row=QHBoxLayout(wrap)
            row.setContentsMargins(0,0,0,0)
            row.addWidget(e,1)
            def pick():
                current=e.text().strip()
                if not os.path.isdir(current):
                    current=os.path.dirname(current)
                if browse=="dir":
                    p=QFileDialog.getExistingDirectory(self,"Choose folder",current)
                else:
                    p,_=QFileDialog.getOpenFileName(self,"Choose file",current)
                if not p:
                    return
                p=os.path.normpath(p)
                if key=="data_dir":
                    try:
                        proposed=suggested_data_dir(self.cli,p)
                        if proposed!=p:
                            answer=QMessageBox.question(self,"Dedicated application data folder",
                                "This folder contains other files. Use a dedicated subfolder instead?\n\n"+proposed)
                            if answer!=QMessageBox.StandardButton.Yes:
                                return
                        p=proposed
                    except (OSError,ValueError) as ex:
                        QMessageBox.warning(self,"PhotoSync",str(ex))
                        return
                e.setText(p)
            browse_button=button("Browse…",pick)
            row.addWidget(browse_button)
            form.addRow(label,wrap)
            if key=="data_dir" and not self.cli.can_choose_data_dir():
                e.setReadOnly(True)
                browse_button.setEnabled(False)
        return e

    def check(self,form,key,label):
        c=QCheckBox(label)
        c.setChecked(bool(self.cfg.get(key,False)))
        self.fields[key]=c
        form.addRow(c)
        return c

    def build_settings(self):
        page=QWidget()
        l=QVBoxLayout(page)
        l.setContentsMargins(0,0,0,0)
        l.addWidget(title("Sync and settings"))
        self.settings_tabs=QTabWidget()
        l.addWidget(self.settings_tabs,1)
        folders,fl=self.scroll_page()
        local=self.form_card(fl,"Local storage","Choose folders on your PC. These are copies of the existing shared library, not new NAS albums.")
        self.field(local,"local_folder","Local photo copy","dir")
        self.check(local,"files_enabled","Enable FoneSync documents and files")
        self.field(local,"files_local_folder","Local FoneSync copy","dir")
        data=self.form_card(fl,"Application data","Only settings, database and logs. Choose a dedicated empty folder, or let PhotoSync suggest a subfolder. Existing history stays in place.")
        self.field(data,"data_dir","Settings / database","dir",initial=self.cli.APP_DIR)
        interval=QSpinBox()
        interval.setRange(1,1440)
        interval.setValue(int(self.cfg["interval_minutes"]))
        interval.setSuffix(" min")
        self.fields["interval_minutes"]=interval
        data.addRow("Sync interval",interval)
        self.field(data,"device_name","Device name")
        fl.addStretch()
        self.settings_tabs.addTab(folders,"Folders")
        nas,nl=self.scroll_page()
        nf=self.form_card(nl,"Synology NAS","Enter exactly the existing NAS paths used by Android. HTTPS is preferred for the connection.")
        self.check(nf,"nas_enabled","Sync photos with Synology NAS")
        self.field(nf,"nas_quickconnect_id","QuickConnect ID")
        self.field(nf,"nas_lan_url","LAN URL")
        self.field(nf,"nas_user","Username")
        self.field(nf,"password","Password (blank keeps saved)",initial="",password=True)
        self.field(nf,"otp","2-step code (if required)",initial="",password=True)
        self.field(nf,"nas_folder","Existing NAS photo folder")
        self.check(nf,"files_nas","Sync FoneSync files with NAS")
        self.field(nf,"files_nas_folder","Existing NAS FoneSync folder")
        nl.addStretch()
        self.settings_tabs.addTab(nas,"Synology NAS")
        cloud,cl=self.scroll_page()
        gf=self.form_card(cl,"Google Drive","Optional. Use the same Google folder and account as your other devices if enabled.")
        self.check(gf,"google_enabled","Sync photos with Google Drive")
        self.field(gf,"drive_folder","Google photo folder")
        self.field(gf,"google_key","Desktop OAuth JSON","file",initial="")
        self.check(gf,"files_google","Sync FoneSync with Google Drive")
        self.field(gf,"files_drive_folder","Google FoneSync folder")
        pf=self.form_card(cl,"Proton Drive","Optional. Uses Proton's official local executable and sign-in.")
        self.check(pf,"proton_enabled","Sync photos with Proton Drive")
        self.field(pf,"proton_cli","Proton executable","file")
        self.field(pf,"proton_folder","Proton photo folder")
        self.check(pf,"files_proton","Sync FoneSync with Proton Drive")
        self.field(pf,"files_proton_folder","Proton FoneSync folder")
        cl.addStretch()
        self.settings_tabs.addTab(cloud,"Cloud accounts")
        save=button("Save settings",self.save,"Primary")
        self.actions.append(save)
        l.addWidget(save,0,Qt.AlignmentFlag.AlignRight)
        return page

    def collect(self):
        c=dict(self.cli.load_config())
        extra={}
        for key,w in self.fields.items():
            value=w.isChecked() if isinstance(w,QCheckBox) else w.value() if isinstance(w,QSpinBox) else w.text().strip()
            if key in ("password","otp","data_dir","google_key"):
                extra[key]=w.text() if key=="password" else value
            else:
                c[key]=value
        return validate_form(self.cli,c),extra

    def save(self):
        try:
            c,extra=self.collect()
            path=extra["data_dir"]
            if not path or not os.path.isabs(path):
                raise ValueError("Choose an absolute Windows settings/database folder.")
            proposed=suggested_data_dir(self.cli,path)
            if os.path.normcase(proposed)!=os.path.normcase(os.path.abspath(path)):
                self.settings_tabs.setCurrentIndex(0)
                answer=QMessageBox.question(self,"Application data",
                    "The database folder contains other files. Use this dedicated subfolder?\n\n"+proposed)
                if answer!=QMessageBox.StandardButton.Yes:
                    return
                self.fields["data_dir"].setText(proposed)
                extra["data_dir"]=proposed
            try:
                validate_storage(self.cli,c,extra)
            except ValueError:
                self.settings_tabs.setCurrentIndex(0)
                raise
            if self.cli.background_pid() or os.path.exists(os.path.join(self.cli.APP_DIR,"sync.lock")):
                raise ValueError("Pause background synchronization and wait for the current pass to finish before saving.")
        except (OSError,ValueError) as e:
            QMessageBox.warning(self,"PhotoSync",str(e))
            return
        def done(_):
            for key in ("password","otp","google_key"):
                self.fields[key].clear()
            self.fields["data_dir"].setText(self.cli.APP_DIR)
            self.fields["data_dir"].setReadOnly(True)
            self.navigate("Sync & activity")
            self.status.setText("Settings saved · preview before starting synchronization")
            self.refresh_log()
            self.gallery.refresh()
            self.files.refresh()
        self.work("Saving settings and checking selected accounts…",lambda:save_settings(self.cli,c,extra),done)

    def closeEvent(self,event):
        if self.busy:
            QMessageBox.information(self,"PhotoSync","Finish the current operation before closing.")
            event.ignore()
            return
        self.timer.stop()
        self.gallery.close_tasks()
        self.files.close_tasks()
        self.tasks.close()
        event.accept()

def launch(cli):
    app=QApplication.instance() or QApplication([])
    app.setApplicationName("PhotoSync")
    app.setStyle("Fusion")
    if cli.DATA_LOCATION_ERROR:
        QMessageBox.critical(None,"PhotoSync",cli.DATA_LOCATION_ERROR)
        return
    os.makedirs(cli.DEFAULT_APP_DIR,exist_ok=True)
    lock=QLockFile(os.path.join(cli.DEFAULT_APP_DIR,"desktop-ui.lock"))
    lock.setStaleLockTime(0)
    if not lock.tryLock(0):
        QMessageBox.information(None,"PhotoSync","PhotoSync is already open.")
        return
    try:
        cli.setup_logging(console=False)
        window=Window(cli,app)
        window.show()
        app.exec()
    finally:
        lock.unlock()
