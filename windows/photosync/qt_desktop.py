"""Modern Windows shell, matching PhotoSync's Android palette and navigation."""
import os
import json
from .activity_export import export_activity_text
from datetime import datetime
from PySide6.QtCore import Qt,QSettings,QTimer,QLockFile,QSize,Signal
from PySide6.QtWidgets import (QApplication,QButtonGroup,QCheckBox,QFileDialog,QFormLayout,QFrame,
    QHBoxLayout,QGridLayout,QInputDialog,QLabel,QLineEdit,QMainWindow,QMessageBox,QPlainTextEdit,QPushButton,QScrollArea,
    QSpinBox,QStackedWidget,QTabWidget,QVBoxLayout,QWidget,QTableWidget,QTableWidgetItem,QHeaderView,QAbstractItemView,QProgressBar)
from .qt_common import Tasks,stylesheet,title,button,nav_icon
from .qt_gallery import Gallery,SECTIONS
from .qt_files import FileBrowser
from .device_activity import device_label
from .branding import app_icon,set_windows_app_id
from .desktop_settings import suggested_data_dir,validate_form,validate_storage,save_settings
from .progress import FILE as PROGRESS_FILE, summarize
from .file_browser_model import size_label
from .verify import duplicate_report, verify_library
from . import health

ICONS={"Pictures":("🖼","#287BC5"),"Videos":("🎬","#8554CA"),"Favourites":("♥","#D84C76"),
       "Recently added":("◷","#178A94"),"Imported":("↓","#138C74"),"Albums":("📁","#C47D22"),
       "Screenshots":("📱","#426BB9"),"FoneSync":("📄","#2B8FBD"),
       "Sync & activity":("↻","#287BC5"),"Settings":("⚙","#657891")}

def deletion_confirmation(parent, review):
    """Require explicit acknowledgment before approving the exact reviewed plan."""
    box = QMessageBox(parent)
    box.setWindowTitle("Confirm known deletions")
    box.setIcon(QMessageBox.Icon.Warning)
    box.setTextFormat(Qt.TextFormat.PlainText)
    total = review.local_count + review.remote_count
    box.setText(f"{total:,} file deletions need your confirmation — {review.library}")
    explanation = [
        f"Connected library: {review.target}",
        "",
        review.summary,
        "",
    ]
    if review.local_count:
        explanation.append(f"Files no longer present in {review.target} will be removed from this PC. "
                           "PhotoSync will move the local copies to the recycle bin or recovery folder.")
    if review.remote_count:
        explanation.append(f"Files deleted on this PC will be removed from {review.target}. "
                           "These deletions can also synchronize to your other devices.")
    if review.sources:
        explanation.extend(("", "Reported deletion source(s):"))
        explanation.extend(f"{name}: {count:,} files" for name,count in review.sources[:8])
        if len(review.sources)>8:
            explanation.append("More sources in Show Details.")
    explanation.extend(("", "Continue only if you recognize these deletions and want to apply them. "
                        "The exact list will be checked again before synchronization."))
    box.setInformativeText("\n".join(explanation))
    box.setDetailedText("\n".join(review.paths))
    acknowledge = QCheckBox("I recognize these deletions and want to apply them.")
    box.setCheckBox(acknowledge)
    confirm = box.addButton("Confirm deletions and sync", QMessageBox.ButtonRole.AcceptRole)
    cancel = box.addButton(QMessageBox.StandardButton.Cancel)
    cancel.setText("Cancel — do not apply")
    box.setDefaultButton(cancel)
    box.setEscapeButton(cancel)
    confirm.setEnabled(False)
    acknowledge.toggled.connect(confirm.setEnabled)
    acknowledge.toggled.connect(lambda checked:acknowledge.setText(("✓ " if checked else "")+"I recognize these deletions and want to apply them."))
    return box, confirm, acknowledge


class Window(QMainWindow):
    verification_progress = Signal(str)
    def __init__(self,cli,app):
        super().__init__()
        self.cli,self.app=cli,app
        self.prefs=QSettings("PhotoSync","Desktop")
        self.dark=self.prefs.value("dark",True,type=bool)
        self.app.setStyleSheet(stylesheet(self.dark))
        self.setWindowTitle("PhotoSync "+cli.VERSION)
        icon=app_icon()
        if not icon.isNull():
            app.setWindowIcon(icon)
            self.setWindowIcon(icon)
        self.resize(1260,820)
        self.setMinimumSize(920,620)
        self.busy=False
        self.tasks=Tasks(self,1)
        self.status_tasks=Tasks(self,1)
        self.status_pending=False
        self.review_box=None
        self.preview_text=""
        self.last_log_text=None
        self.fields={}
        self.browse_buttons=[]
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
        brand_row=QHBoxLayout()
        logo=QLabel()
        logo.setPixmap(icon.pixmap(36,36))
        logo.setFixedSize(40,40)
        brand_row.addWidget(logo)
        brand=title("PhotoSync")
        brand_row.addWidget(brand,1)
        side.addLayout(brand_row)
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
        self.side_progress=QProgressBar()
        self.side_progress.setTextVisible(False)
        self.side_progress.setFixedHeight(7)
        self.side_progress.hide()
        side.addWidget(self.side_progress)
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
        self.verification_progress.connect(self.status.setText)
        self.status.setWordWrap(True)
        right.addWidget(self.status)
        shell.addLayout(right,1)
        self.timer=QTimer(self)
        self.timer.setInterval(2000)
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
        b=QPushButton(name.replace("&","&&"))
        b.setIcon(nav_icon(*ICONS[name]))
        b.setIconSize(QSize(25,25))
        b.setObjectName("Nav")
        b.setCheckable(True)
        b.clicked.connect(lambda checked=False,n=name:self.navigate(n))
        self.navgroup.addButton(b)
        self.nav[name]=b
        side.addWidget(b)

    def update_counts(self,counts):
        for name,count in counts.items():
            self.nav[name].setText(name.replace("&","&&")+f"   {count:,}")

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
        actions=QGridLayout()
        actions.setSpacing(6)
        for i,(label,fn,role) in enumerate((("Preview",lambda:self.run_sync(True),""),
            ("Sync now",lambda:self.run_sync(False),"Primary"),
            ("Review deletions",lambda:self.run_sync(True,review=True),""),
            ("Start background",self.start_background,""),
            ("Pause background",self.pause_background,""))):
            b=button(label,fn,role)
            b.setToolTip("Review the exact deletion list and confirm intentional changes" if i==2 else label)
            self.actions.append(b)
            actions.addWidget(b,i//3,i%3)
        for i in range(3):
            actions.setColumnStretch(i,1)
        cl.addLayout(actions)
        verify=button("Verify everything",self.verify_everything)
        verify.setToolTip("Compare local files with Synology and decode local photos and videos. No files are changed.")
        self.actions.append(verify)
        review=button("Review duplicates",self.review_duplicates)
        review.setToolTip("Read same-size candidates across your PC and Synology. This may transfer a lot of data. No files are deleted.")
        self.actions.append(review)
        checks=QHBoxLayout()
        checks.addWidget(verify)
        checks.addWidget(review)
        checks.addWidget(button("Health report",self.show_health))
        checks.addStretch()
        cl.addLayout(checks)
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
        progress_card,pl=self.card("Synchronization progress")
        self.progress_groups={}
        for library in ("PhotoSync","FoneSync"):
            heading=QHBoxLayout()
            heading.addWidget(title(library,"Heading"))
            count=title("No progress recorded","Muted")
            heading.addStretch()
            heading.addWidget(count)
            pl.addLayout(heading)
            bar=QProgressBar()
            bar.setTextVisible(False)
            bar.setFixedHeight(8)
            bar.setRange(0,100)
            bar.setValue(0)
            pl.addWidget(bar)
            detail=title("","Muted")
            detail.setWordWrap(True)
            pl.addWidget(detail)
            self.progress_groups[library]=(count,bar,detail)
        self.progress_detail=title("Progress is available after the next sync.","Muted")
        self.progress_detail.setWordWrap(True)
        pl.addWidget(self.progress_detail)
        self.health_summary=title("Media checks start after sync.","Muted")
        self.health_summary.setWordWrap(True)
        pl.addWidget(self.health_summary)
        l.addWidget(progress_card)
        log_card,log=self.card("Recent activity")
        self.log_view=QPlainTextEdit()
        self.log_view.setReadOnly(True)
        self.log_view.setLineWrapMode(QPlainTextEdit.LineWrapMode.WidgetWidth)
        log.addWidget(self.log_view,1)
        tools=QHBoxLayout()
        tools.addWidget(button("Export activity (.txt)",self.export_activity))
        tools.addStretch()
        tools.addWidget(button("↻ Refresh activity",self.refresh_log))
        log.addLayout(tools)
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
        if self.preview_text:
            text+="\n\nPREVIEW\n"+self.preview_text
        if text==self.last_log_text:
            return
        self.last_log_text=text
        bar=self.log_view.verticalScrollBar()
        follow=bar.value()>=bar.maximum()-4
        old=bar.value()
        self.log_view.setPlainText(text)
        bar.setValue(bar.maximum() if follow else min(old,bar.maximum()))

    def export_activity(self):
        path,_=QFileDialog.getSaveFileName(self,"Export synchronization activity",
            os.path.join(os.path.expanduser("~"),"PhotoSync-activity-"+datetime.now().strftime("%Y%m%d-%H%M")+".txt"),
            "Text files (*.txt)")
        if not path:
            return
        try:
            export_activity_text(self.cli.APP_DIR,path,self.preview_text)
            self.status.setText("Activity exported · "+path)
        except (OSError,ValueError) as e:
            QMessageBox.warning(self,"PhotoSync",str(e))

    def refresh_status(self):
        if self.busy or self.stack.currentWidget() is self.activity_page:
            self.refresh_log()
        if self.status_pending:
            return
        self.status_pending=True
        def check():
            running=self.cli.background_pid() is not None
            paused=running and os.path.exists(self.cli.STOP_FILE)
            text="Finishing current pass" if paused else "Background sync running" if running else "Background sync stopped"
            if os.path.exists(os.path.join(self.cli.APP_DIR,"sync.lock")) and not paused:
                text="Synchronization in progress"
            return text
        def update(text):
            self.status_pending=False
            self.side_status.setText(text)
            self.bg.setText(text+(" · Migration mode on" if self.cfg.get("migration_mode") else ""))
            self.refresh_progress()
            report=health.load(os.path.join(self.cli.APP_DIR,health.REPORT))
            if report:
                self.health_summary.setText(self.health_text(report))
        self.status_tasks.submit(check,update,lambda _:update("Background status unavailable"))

    def refresh_progress(self):
        try:
            with open(os.path.join(self.cli.APP_DIR,PROGRESS_FILE),encoding="utf-8") as f:
                snap=json.load(f)
            if snap.get("version")!=1:
                raise ValueError("Unknown progress version")
        except (OSError,ValueError,TypeError):
            for count,bar,detail in self.progress_groups.values():
                count.setText("No progress recorded")
                bar.setRange(0,100)
                bar.setValue(0)
                detail.setText("")
            self.progress_detail.setText("Progress will appear after the next synchronization.")
            self.side_progress.hide()
            return
        active=snap.get("status")=="running" and os.path.exists(os.path.join(self.cli.APP_DIR,"sync.lock"))
        for library,(count,bar,detail) in self.progress_groups.items():
            data=summarize(snap,library)
            if not data["enabled"]:
                count.setText("Not enabled in this pass")
                bar.setRange(0,100)
                bar.setValue(0)
                detail.setText("")
                continue
            total,done=data["planned"],data["completed"]
            pending,failed=data["pending"],data["failed"]
            if data["known"]:
                count.setText(f"{done:,} / {total:,} changes · {pending:,} pending"+(f" · {failed:,} failed" if failed else ""))
                bar.setRange(0,100)
                ok=all(r["status"]=="complete" for r in data["rows"])
                bar.setValue(min(100,100*done//total) if total else (100 if ok else 0))
            else:
                count.setText(f"{done:,} completed · remaining total not yet known")
                if active:
                    bar.setRange(0,0)
                else:
                    bar.setRange(0,100)
                    bar.setValue(0)
            up,down=data["uploaded"],data["downloaded"]
            ut,dt=data["upload_total"],data["download_total"]
            lines=[f"↑ {data['upload_files']:,} files · {size_label(up)} / {size_label(ut)}  |  ↓ {data['download_files']:,} files · {size_label(down)} / {size_label(dt)}"
                   + ("" if data["known"] else " (known targets only)")]
            lines.append(f"Data remaining: {size_label(max(0,ut-up)+max(0,dt-down))}"+("" if data["known"] else " (known targets only)"))
            for target in data["rows"]:
                state=target["status"]
                if not active and state in ("waiting","scanning","listing","syncing"):
                    state="interrupted"
                parts=[target["label"]+": "+state.capitalize()]
                if target["matching"] is not None:
                    parts.append(f"{target['matching']:,} already matching at scan")
                if target["errors"]:
                    parts.append(f"{target['errors']:,} error(s)")
                if target["message"]:
                    parts.append(target["message"])
                lines.append(" · ".join(parts))
            detail.setText("\n".join(lines))
        key=snap.get("current_target")
        current=snap.get("targets",{}).get(key)
        if active and snap.get("checking_media"):
            self.progress_detail.setText("Transfers finished · Checking local media")
            self.side_status.setText("Checking local media")
            self.side_progress.setRange(0,0)
            self.side_progress.show()
        elif active and current:
            stage={"scanning":"Scanning PC files","listing":"Checking remote library","syncing":"Synchronizing","complete":"Finishing target"}.get(current["status"],current["status"])
            text=current["label"]+" · "+stage
            if current.get("operation") and current.get("current"):
                text+=" · "+current["operation"]+" "+current["current"]
            self.progress_detail.setText(text)
            self.side_status.setText(text[:180])
            self.side_progress.show()
            total=current["planned"]
            if total is None:
                self.side_progress.setRange(0,0)
            else:
                self.side_progress.setRange(0,100)
                self.side_progress.setValue(min(100,100*current["completed"]//total) if total else 0)
        else:
            self.side_progress.hide()
            finished=snap.get("finished_at")
            stamp=datetime.fromtimestamp(finished).strftime("%Y-%m-%d %H:%M") if finished else ""
            outcome={"complete":"Last pass completed","incomplete":"Last pass had errors or was blocked","running":"Last pass interrupted"}.get(snap.get("status"),"Last pass")
            if snap.get("health_error"):
                outcome+=" · Health check incomplete"
                self.health_summary.setText("Health report could not be updated. See activity log.")
            self.progress_detail.setText(outcome+(" · "+stamp if stamp else "")+" · File sizes count after each completed transfer; not network traffic. Operations are counted per target.")
            if snap.get("status")!="complete":
                self.side_status.setText(outcome)
            elif not self.busy:
                self.side_status.setText(outcome+(" · "+stamp if stamp else ""))

    def work(self,label,fn,done=None):
        if self.busy:
            return
        self.busy=True
        self.status.setText(label)
        # Keep the tabs and their contents visible; only disable editing and actions.
        controls=list(self.actions)+list(self.fields.values())+self.browse_buttons
        enabled=[(w,w.isEnabled()) for w in controls]
        for w,_ in enabled:
            w.setEnabled(False)
        def finish():
            self.busy=False
            for w,was_enabled in enabled:
                w.setEnabled(was_enabled)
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

    @staticmethod
    def health_text(report):
        if not report.get("libraries"):
            return "Media check unavailable · review the activity log"
        checked=report["total"]-report["pending"]
        return (f"Local media · {checked:,} of {report['total']:,} checked · "
                f"{report['pending']:,} pending · {len(report['issues']):,} need review")

    def show_health(self):
        report=health.load(os.path.join(self.cli.APP_DIR,health.REPORT))
        if not report:
            self.status.setText("No health report yet. Run a sync first.")
            return
        def stamp(t):
            return datetime.fromtimestamp(t).strftime("%Y-%m-%d %H:%M") if t else "No successful pass recorded"
        lines=["SYNC HEALTH · "+stamp(report["time"])]
        for row in report["targets"].values():
            lines.append(f"{row['label']} · {row['status']} · Last success · {stamp(row['success'])}")
        lines.extend(["", self.health_text(report), "Checked libraries · "+", ".join(report["libraries"]),
                      "Unsupported formats can also fail. Keep originals until you review these files.", ""])
        lines.extend(report["issues"])
        self.log_view.setPlainText("\n".join(lines))
        self.status.setText(report["message"] or "Health report ready")

    def review_duplicates(self):
        def task():
            c=self.saved_config()
            if self.cli.background_pid():
                raise ValueError("Pause background sync before reviewing duplicates.")
            libraries=[]
            with self.cli.Lock() as lock:
                if lock is None:
                    raise ValueError("Wait for synchronization to finish.")
                try:
                    for _,name,make in self.cli.targets(c,None):
                        if name=="nas":
                            libraries.append(("PhotoSync",c["local_folder"],make(None)))
                        elif name=="nasfiles":
                            libraries.append(("FoneSync",c["files_local_folder"],make(None)))
                    if not libraries:
                        raise ValueError("Enable Synology for PhotoSync or FoneSync first.")
                    return duplicate_report(libraries,self.verification_progress.emit)
                finally:
                    for _,_,nas in libraries:
                        nas.logout()
        def done(lines):
            self.log_view.setPlainText("EXACT COPIES · SHA-256\n"+"\n".join(lines))
            self.status.setText(lines[0])
        self.work("Comparing files across folders…",task,done)

    def verify_everything(self):
        def task():
            c=self.saved_config()
            if self.cli.background_pid():
                raise ValueError("Pause background sync before verifying your libraries.")
            lines=[]
            with self.cli.Lock() as lock:
                if lock is None:
                    raise ValueError("Another sync is running. Please wait for it to finish.")
                for label,name,make in self.cli.targets(c,None):
                    if name not in ("nas","nasfiles"):
                        continue
                    lines.append(label)
                    nas=None
                    try:
                        nas=make(None)
                        root=c["local_folder" if name=="nas" else "files_local_folder"]
                        lines.extend(verify_library(root,nas,self.verification_progress.emit))
                    except Exception as exc:
                        lines.append(f"Verification incomplete · {exc}")
                    finally:
                        if nas is not None:
                            nas.logout()
            if not lines:
                raise ValueError("Enable Synology for PhotoSync or FoneSync first.")
            return lines
        def done(lines):
            self.log_view.setPlainText("SYNOLOGY VERIFICATION\n"+"\n".join(lines))
            self.status.setText("Verification report ready · review activity")
        self.work("Verifying Synology copies…",task,done)

    def run_sync(self,preview,review=False,approved_plan=None):
        if self.busy or self.review_box is not None:
            return
        self.preview_text=""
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
            if preview:
                self.preview_text="\n".join(lines) if lines else "No preview results. Check the activity log for errors."
            self.refresh_log()
            self.status.setText("Preview complete · review activity" if preview else "Sync pass complete · check activity for errors")
            if not preview:
                report=health.load(os.path.join(self.cli.APP_DIR,health.REPORT))
                if report.get("message"):
                    self.show_health()
            self.gallery.refresh()
            self.files.refresh()
            if review:
                QTimer.singleShot(0,lambda:self.review_deletions(pending))
        self.work("Checking local and remote libraries…" if preview else "Synchronizing…",task,done)

    def review_deletions(self,pending):
        if not pending:
            QMessageBox.information(self,"Review deletions",
                "No large deletion plans were found in completed checks. See the activity log for any failed checks.")
            return
        names=list(pending)
        if len(names)==1:
            name=names[0]
        else:
            labels=[f"{pending[n].library} — {pending[n].target} "
                    f"({pending[n].local_count + pending[n].remote_count:,} deletions)" for n in names]
            selected,ok=QInputDialog.getItem(self,"Review deletions",
                "Choose the library whose deletions you recognize:",labels,0,False)
            if not ok:
                return
            name=names[labels.index(selected)]
        review=pending[name]
        box,confirm,acknowledge=deletion_confirmation(self,review)
        self.review_box=box
        def finished(_):
            approved=box.clickedButton() is confirm and acknowledge.isChecked()
            self.review_box=None
            box.deleteLater()
            if approved:
                QTimer.singleShot(0,lambda:self.run_sync(False,approved_plan=(name,review.token)))
        box.finished.connect(finished)
        box.open()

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
            self.browse_buttons.append(browse_button)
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
        migration=self.form_card(fl,"Migration","For this PC only. The next sync copies missing files back and keeps both versions of conflicts. Turn off after all devices finish importing. Other devices and NAS tasks keep their own settings.")
        self.check(migration,"migration_mode","Merge PhotoSync and FoneSync without syncing deletions")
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
        self.settings_tabs.addTab(self.build_devices(),"Devices")
        save=button("Save settings",self.save,"Primary")
        self.actions.append(save)
        l.addWidget(save,0,Qt.AlignmentFlag.AlignRight)
        return page

    def build_devices(self):
        page=QWidget()
        l=QVBoxLayout(page)
        l.addWidget(title("Registered devices","Heading"))
        note=title("Devices running the updated PhotoSync report their name, last NAS contact and recorded deletions. Older clients and deletions outside PhotoSync may have an unknown source. These records are informational, not access permissions.","Muted")
        note.setWordWrap(True)
        l.addWidget(note)
        self.device_table=QTableWidget(0,5)
        self.device_table.setHorizontalHeaderLabels(["Device","Platform","Library","Last reported","Recorded deletions"])
        self.device_table.setEditTriggers(QAbstractItemView.EditTrigger.NoEditTriggers)
        self.device_table.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
        self.device_table.verticalHeader().hide()
        self.device_table.horizontalHeader().setSectionResizeMode(0,QHeaderView.ResizeMode.Stretch)
        self.device_table.horizontalHeader().setSectionResizeMode(3,QHeaderView.ResizeMode.ResizeToContents)
        l.addWidget(self.device_table,1)
        self.device_status=title("Select Refresh devices to read the saved NAS libraries.","Muted")
        self.device_status.setWordWrap(True)
        l.addWidget(self.device_status)
        refresh=button("Refresh devices",self.refresh_devices,"Primary")
        self.actions.append(refresh)
        l.addWidget(refresh,0,Qt.AlignmentFlag.AlignRight)
        return page

    def refresh_devices(self):
        def task():
            return self.cli.registered_devices(self.saved_config())
        def done(result):
            rows,errors=result
            self.device_table.setRowCount(len(rows))
            for i,record in enumerate(sorted(rows,key=lambda x:(x["name"].casefold(),x["library"]))):
                try:
                    seen=datetime.fromtimestamp(record["seen"]).strftime("%Y-%m-%d %H:%M")
                except (ValueError,OverflowError,OSError):
                    seen="Unknown"
                values=(record["name"]+" · "+record["id"][:8],record["platform"],record["library"],seen,str(len(record["deleted"])))
                for j,value in enumerate(values):
                    self.device_table.setItem(i,j,QTableWidgetItem(value))
            message=f"{len({r['id'] for r in rows}):,} reported device(s) across the enabled NAS libraries."
            if not rows:
                message+=" Updated clients appear after their next NAS sync."
            if errors:
                message+=" Some libraries could not be read: "+"; ".join(errors)
            self.device_status.setText(message)
        self.work("Reading registered NAS devices…",task,done)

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
            self.cfg=self.cli.load_config()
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
        self.status_tasks.close()
        self.gallery.close_tasks()
        self.files.close_tasks()
        self.tasks.close()
        event.accept()

def launch(cli):
    set_windows_app_id()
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
