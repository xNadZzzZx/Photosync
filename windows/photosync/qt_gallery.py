"""Android-inspired photo gallery and native Qt media viewer."""
import json
import os
import sqlite3
from collections import OrderedDict
from datetime import datetime
from PySide6.QtCore import Qt, QTimer, QSize, QUrl, QEvent, Signal, QMimeData
from PySide6.QtGui import QIcon, QPixmap, QShortcut, QKeySequence, QPainter, QDrag
from PySide6.QtMultimedia import QAudioOutput, QMediaPlayer
from PySide6.QtMultimediaWidgets import QVideoWidget
from PySide6.QtWidgets import (QApplication,QMenu,QComboBox,QDialog,QFrame,QGridLayout,QHBoxLayout,QLabel,QLineEdit,
    QMessageBox,QPushButton,QScrollArea,QSlider,QStackedWidget,QVBoxLayout,QWidget,
    QGraphicsView,QGraphicsScene,QGraphicsPixmapItem,QFileDialog,QInputDialog)
from .gallery_model import scan_library, select_media, albums, date_group, is_link
from .qt_common import Tasks, button, title, decode_image
from .qt_files import open_local
from .photo_import import import_album, import_media, is_media_path, MEDIA_EXTENSIONS, create_album, new_album_path
from .import_history import FILENAME as IMPORT_HISTORY, read_imports
from .photo_actions import checked_media, trash_photo, recovery_path
from .safe_paths import safe_join
from .album_styles import read_styles, edit_style, style_value, album_key, EMPTY
from .qt_album_style import AlbumAppearanceDialog
from .qt_media_details import show_media_details

SECTIONS=("Pictures","Videos","Favourites","Recently added","Imported","Albums","Screenshots")

class PhotoCanvas(QGraphicsView):
    """Fit-to-window by default; zoom around the pointer and pan by dragging."""
    zoom_changed=Signal(int)

    def __init__(self,parent=None):
        super().__init__(parent)
        self.setScene(QGraphicsScene(self))
        self.photo=QGraphicsPixmapItem()
        self.photo.setTransformationMode(Qt.TransformationMode.SmoothTransformation)
        self.scene().addItem(self.photo)
        self.message=self.scene().addText("")
        self.setRenderHint(QPainter.RenderHint.SmoothPixmapTransform)
        self.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.setTransformationAnchor(QGraphicsView.ViewportAnchor.AnchorUnderMouse)
        self.setResizeAnchor(QGraphicsView.ViewportAnchor.AnchorViewCenter)
        self.setDragMode(QGraphicsView.DragMode.ScrollHandDrag)
        self.setFrameShape(QFrame.Shape.NoFrame)
        self.fit_mode=True
        self.fit_scale=1.0
        self.fit_timer=QTimer(self)
        self.fit_timer.setSingleShot(True)
        self.fit_timer.timeout.connect(self.refit_if_needed)
        self.fitting=False

    def clear(self,message=""):
        self.photo.setPixmap(QPixmap())
        self.resetTransform()
        self.fit_mode=True
        self.fit_scale=1.0
        self.message.setPlainText(message)
        self.message.setDefaultTextColor(self.palette().color(self.foregroundRole()))
        self.scene().setSceneRect(self.message.boundingRect())
        self.zoom_changed.emit(0)

    def set_photo(self,image,reset=True):
        self.photo.setPixmap(QPixmap.fromImage(image))
        self.message.setPlainText("")
        self.scene().setSceneRect(self.photo.boundingRect())
        if reset:
            self.fit_photo()

    def refit_if_needed(self):
        if self.fit_mode:
            self.fit_photo()

    def fit_photo(self):
        if self.photo.pixmap().isNull() or self.fitting:
            return
        self.fitting=True
        try:
            self.fit_mode=True
            self.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
            self.setVerticalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
            self.resetTransform()
            self.fitInView(self.photo,Qt.AspectRatioMode.KeepAspectRatio)
            # Do not enlarge small images by default.
            if self.transform().m11()>1:
                self.resetTransform()
            self.fit_scale=self.transform().m11()
            self.centerOn(self.photo)
            self.zoom_changed.emit(round(100*self.fit_scale))
        finally:
            self.fitting=False

    def zoom(self,factor):
        if self.photo.pixmap().isNull():
            return
        current=self.transform().m11()
        target=max(self.fit_scale,min(max(8.0,self.fit_scale),current*factor))
        if target<=self.fit_scale*1.001:
            self.fit_photo()
            return
        self.fit_mode=False
        self.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAsNeeded)
        self.setVerticalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAsNeeded)
        self.scale(target/current,target/current)
        self.zoom_changed.emit(round(100*self.transform().m11()))

    def actual_size(self):
        if self.photo.pixmap().isNull():
            return
        self.zoom(1.0/self.transform().m11())

    def wheelEvent(self,event):
        delta=event.angleDelta().y()
        if not delta:
            delta=event.pixelDelta().y()*8
        if delta:
            self.zoom(1.25**max(-4,min(4,delta/120)))
            event.accept()
        else:
            super().wheelEvent(event)

    def resizeEvent(self,event):
        super().resizeEvent(event)
        if hasattr(self,"fit_timer") and self.fit_mode and not self.fitting:
            self.fit_timer.start(0)


class Viewer(QDialog):
    def __init__(self, gallery, items, index):
        super().__init__(gallery)
        self.gallery,self.items,self.index=gallery,items,index
        self.setWindowTitle("PhotoSync · Viewer")
        self.resize(1050,740)
        self.tasks=Tasks(self,1)
        self.generation=0
        self.pending=None
        self.image_data=None
        self.slides=QTimer(self)
        self.slides.setInterval(3000)
        self.slides.timeout.connect(lambda:self.move(1))
        l=QVBoxLayout(self)
        top=QHBoxLayout()
        self.name=title("","Heading")
        self.name.setWordWrap(True)
        top.addWidget(self.name,1)
        self.fav=button("♡",self.star)
        top.addWidget(self.fav)
        top.addWidget(button("Details",self.details))
        top.addWidget(button("Open file",lambda:open_local(self.current.path,self)))
        top.addWidget(button("Full screen",self.full))
        l.addLayout(top)
        self.stack=QStackedWidget()
        self.image=PhotoCanvas()
        self.stack.addWidget(self.image)
        self.video=QVideoWidget()
        self.stack.addWidget(self.video)
        l.addWidget(self.stack,1)
        self.zoom_controls=QWidget()
        zoom_row=QHBoxLayout(self.zoom_controls)
        zoom_row.setContentsMargins(0,0,0,0)
        zoom_row.addStretch()
        self.zoom_out=button("🔍 −  Zoom out",lambda:self.image.zoom(0.8))
        self.zoom_in=button("🔍 +  Zoom in",lambda:self.image.zoom(1.25))
        self.zoom_out.setToolTip("Zoom out (mouse wheel down)")
        self.zoom_in.setToolTip("Zoom in (mouse wheel up)")
        self.zoom_label=title("Fit","Muted")
        zoom_row.addWidget(self.zoom_out)
        zoom_row.addWidget(self.zoom_label)
        zoom_row.addWidget(self.zoom_in)
        zoom_row.addWidget(button("Fit to window",self.image.fit_photo))
        actual=button("100%",self.image.actual_size)
        actual.setToolTip("Show one pixel per decoded image pixel (large images use a bounded preview)")
        zoom_row.addWidget(actual)
        zoom_row.addStretch()
        self.image.zoom_changed.connect(lambda n:self.zoom_label.setText(f"{n}%" if n else "Fit"))
        l.addWidget(self.zoom_controls)
        self.player=QMediaPlayer(self)
        self.audio=QAudioOutput(self)
        self.player.setAudioOutput(self.audio)
        self.player.setVideoOutput(self.video)
        playback=QHBoxLayout()
        self.play=button("▶ Play / pause",self.play_pause)
        self.position=QSlider(Qt.Orientation.Horizontal)
        self.position.sliderMoved.connect(self.player.setPosition)
        self.player.positionChanged.connect(self.position.setValue)
        self.player.durationChanged.connect(lambda n:self.position.setRange(0,min(n,2147483647)))
        self.player.errorOccurred.connect(lambda *_:self.caption.setText("Video playback unavailable. Try Open file."))
        playback.addWidget(self.play)
        playback.addWidget(self.position,1)
        l.addLayout(playback)
        bottom=QHBoxLayout()
        bottom.addWidget(button("‹  Previous",lambda:self.move(-1)))
        self.caption=title("","Muted")
        self.caption.setAlignment(Qt.AlignmentFlag.AlignCenter)
        bottom.addWidget(self.caption,1)
        self.slide_button=button("Slideshow",self.toggle_slides)
        bottom.addWidget(self.slide_button)
        bottom.addWidget(button("Next  ›",lambda:self.move(1)))
        l.addLayout(bottom)
        self.resize_timer=QTimer(self)
        self.resize_timer.setSingleShot(True)
        self.resize_timer.timeout.connect(lambda:self.fit() if self.image.fit_mode else None)
        for key,fn in (("Left",lambda:self.move(-1)),("Right",lambda:self.move(1)),("F11",self.full),
                       ("+",lambda:self.image.zoom(1.25)),("-",lambda:self.image.zoom(0.8)),("0",self.image.fit_photo)):
            shortcut=QShortcut(QKeySequence(key),self)
            shortcut.activated.connect(fn)
        self.show_item()

    @property
    def current(self):
        return self.items[self.index]

    def move(self,step):
        self.index=(self.index+step)%len(self.items)
        self.show_item()

    def show_item(self):
        self.generation+=1
        token=self.generation
        x=self.current
        self.player.stop()
        self.player.setSource(QUrl())
        self.name.setText(x.name)
        self.fav.setText("♥  Favourite" if x.relative in self.gallery.favourites else "♡  Favourite")
        self.caption.setText(f"{self.index+1:,} / {len(self.items):,}    ·    {datetime.fromtimestamp(x.taken):%d %b %Y  %H:%M}")
        self.play.setVisible(x.video)
        self.position.setVisible(x.video)
        self.zoom_controls.setVisible(not x.video)
        if self.pending:
            self.pending.cancel()
        self.image_data=None
        self.image.clear()
        if x.video:
            self.stack.setCurrentWidget(self.video)
            try:
                if is_link(x.path):
                    raise OSError("File is a link.")
                self.player.setSource(QUrl.fromLocalFile(x.path))
            except OSError as e:
                self.caption.setText(str(e))
            return
        self.stack.setCurrentWidget(self.image)
        self.image.clear("Loading…")
        def done(im):
            if token!=self.generation:
                return
            if im.isNull():
                self.image.clear("Preview unavailable · open the original file")
                return
            self.image_data=im
            self.image.set_photo(im)
        self.pending=self.tasks.submit(lambda:decode_image(x.path,6000,6000),done)

    def fit(self):
        if self.image_data is not None:
            self.image.fit_photo()

    def resizeEvent(self,event):
        super().resizeEvent(event)
        if hasattr(self,"resize_timer"):
            self.resize_timer.start(100)

    def star(self):
        try:
            self.gallery.toggle_favourite(self.current)
            self.fav.setText("♥  Favourite" if self.current.relative in self.gallery.favourites else "♡  Favourite")
        except OSError as e:
            QMessageBox.warning(self,"PhotoSync",str(e))

    def details(self):
        show_media_details(self,self.gallery.source,self.current)

    def play_pause(self):
        if self.player.playbackState()==QMediaPlayer.PlaybackState.PlayingState:
            self.player.pause()
        else:
            self.player.play()

    def toggle_slides(self):
        if self.slides.isActive():
            self.slides.stop()
            self.slide_button.setText("Slideshow")
        else:
            self.slides.start()
            self.slide_button.setText("Stop slideshow")

    def full(self):
        self.showNormal() if self.isFullScreen() else self.showFullScreen()

    def done(self,result):
        self.generation+=1
        self.slides.stop()
        self.player.stop()
        self.player.setSource(QUrl())
        self.tasks.close()
        super().done(result)

def export_mime(path):
    """File URL plus explicit Windows copy operation, never cut/move."""
    mime=QMimeData()
    mime.setUrls([QUrl.fromLocalFile(path)])
    mime.setData('application/x-qt-windows-mime;value="Preferred DropEffect"',b"\x01\x00\x00\x00")
    return mime


class MediaTile(QPushButton):
    def __init__(self,text,gallery,item):
        super().__init__(text)
        self.gallery,self.item=gallery,item
        self.press_pos=None

    def mousePressEvent(self,event):
        self.press_pos=event.position().toPoint() if event.button()==Qt.MouseButton.LeftButton else None
        super().mousePressEvent(event)

    def mouseMoveEvent(self,event):
        if (self.press_pos is not None and event.buttons() & Qt.MouseButton.LeftButton
                and (event.position().toPoint()-self.press_pos).manhattanLength()>=QApplication.startDragDistance()):
            self.press_pos=None
            self.setDown(False)
            self.gallery.export_photo(self.item,self.icon().pixmap(96,96))
            event.accept()
            return
        super().mouseMoveEvent(event)

    def mouseReleaseEvent(self,event):
        self.press_pos=None
        super().mouseReleaseEvent(event)


class Gallery(QWidget):
    counts_changed=Signal(dict)
    PAGE=96
    def __init__(self,cli,parent=None):
        super().__init__(parent)
        self.cli=cli
        self.setAcceptDrops(True)
        self.items,self.visible=[],[]
        self.folder_dirs=set()
        self.album_styles={}
        self.section="Pictures"
        self.album=""
        self.page=0
        self.pages=1
        self.source=""
        self.fav_file=""
        self.favourites=set()
        self.active=False
        self.scan=None
        self.import_refresh_pending=False
        self.dragging=False
        self.drag_render_pending=False
        self.scan_tasks=Tasks(self,1)
        self.decode_tasks=Tasks(self,3)
        self.cache=OrderedDict()
        self.generation=0
        self.tile_jobs=[]
        self.layout=QVBoxLayout(self)
        self.layout.setContentsMargins(0,0,0,0)
        top=QHBoxLayout()
        self.back=button("‹  Albums",self.back_to_albums)
        self.back.hide()
        top.addWidget(self.back)
        self.heading=title("Pictures")
        top.addWidget(self.heading,1)
        self.search=QLineEdit()
        self.search.setPlaceholderText("Search photos or albums")
        self.search.setClearButtonEnabled(True)
        self.search.setMinimumWidth(200)
        top.addWidget(self.search)
        self.new_album_button=button("＋ New album",self.prompt_new_album)
        top.addWidget(self.new_album_button)
        top.addWidget(button("＋ Import",self.choose_import,"Primary"))
        top.addWidget(button("↻ Refresh",self.refresh))
        self.layout.addLayout(top)
        tools=QHBoxLayout()
        self.info=title("No photos loaded","Muted")
        tools.addWidget(self.info,1)
        self.sort=QComboBox()
        self.sort.addItems(["Newest first","Oldest first","Date added – newest first","Date added – oldest first","Name A-Z","Largest files"])
        tools.addWidget(self.sort)
        self.group=QComboBox()
        self.group.addItems(["Day","Month","Year","None"])
        self.group.setCurrentText("Day")
        tools.addWidget(self.group)
        tools.addWidget(title("▪","Muted"))
        self.slider=QSlider(Qt.Orientation.Horizontal)
        self.slider.setRange(92,260)
        self.slider.setValue(162)
        self.slider.setFixedWidth(125)
        self.slider.setToolTip("Picture size")
        tools.addWidget(self.slider)
        tools.addWidget(title("■","Muted"))
        self.layout.addLayout(tools)
        self.scroll=QScrollArea()
        self.scroll.setWidgetResizable(True)
        self.scroll.viewport().installEventFilter(self)
        self.scroll.setAcceptDrops(True)
        self.scroll.viewport().setAcceptDrops(True)
        self.content=QWidget()
        self.content.setAcceptDrops(True)
        self.content.installEventFilter(self)
        self.grid=QGridLayout(self.content)
        self.grid.setContentsMargins(0,8,0,0)
        self.grid.setSpacing(5)
        self.grid.setAlignment(Qt.AlignmentFlag.AlignTop|Qt.AlignmentFlag.AlignLeft)
        self.scroll.setWidget(self.content)
        self.bind_menu(self.content)
        self.bind_menu(self.scroll.viewport())
        self.layout.addWidget(self.scroll,1)
        bottom=QHBoxLayout()
        self.prev=button("‹",lambda:self.change_page(-1))
        self.next=button("›",lambda:self.change_page(1))
        self.page_label=title("","Muted")
        bottom.addStretch()
        bottom.addWidget(self.prev)
        bottom.addWidget(self.page_label)
        bottom.addWidget(self.next)
        self.layout.addLayout(bottom)
        self.drop_hint=title("Drop photos or videos here to import copies.","Muted")
        self.drop_hint.setWordWrap(True)
        self.layout.addWidget(self.drop_hint)
        self.status=title("Select your synchronized photo folder in Settings.","Muted")
        self.layout.addWidget(self.status)
        self.debounce=QTimer(self)
        self.debounce.setSingleShot(True)
        self.debounce.timeout.connect(self.render)
        self.search.textChanged.connect(lambda _:self.schedule(True))
        self.slider.valueChanged.connect(lambda _:self.schedule())
        self.sort.currentTextChanged.connect(lambda _:self.schedule(True))
        self.group.currentTextChanged.connect(lambda _:self.schedule(True))
        self.timer=QTimer(self)
        self.timer.setInterval(30000)
        self.timer.timeout.connect(lambda:self.refresh() if self.active else None)
        self.timer.start()
        self.render()

    def eventFilter(self,obj,event):
        if obj is self.scroll.viewport() and event.type()==QEvent.Type.Resize and hasattr(self,"debounce"):
            self.schedule()
        kind=event.type()
        if kind in (QEvent.Type.DragEnter,QEvent.Type.DragMove,QEvent.Type.Drop):
            target=obj.property("importAlbum")
            if obj is self.scroll.viewport() or obj is getattr(self,"content",None) or target:
                self.handle_import_drop(event,kind==QEvent.Type.Drop,target or None)
                return True
        return super().eventFilter(obj,event)

    def dragEnterEvent(self,event):
        self.handle_import_drop(event,False)

    def dragMoveEvent(self,event):
        self.handle_import_drop(event,False)

    def dropEvent(self,event):
        self.handle_import_drop(event,True)

    def destination_album(self):
        return import_album(self.album)

    def handle_import_drop(self,event,dropped,album=None):
        if event.source() is self:
            event.ignore()
            return
        mime=event.mimeData()
        paths=[url.toLocalFile() for url in mime.urls() if url.isLocalFile()] if mime.hasUrls() else []
        if not paths or not any(is_media_path(p) for p in paths) or not (event.possibleActions() & Qt.DropAction.CopyAction):
            event.ignore()
            return
        # Always copy. Never tell Explorer it should remove the source files.
        event.setDropAction(Qt.DropAction.CopyAction)
        event.accept()
        if dropped:
            self.start_import(paths,album)

    def choose_import(self, destination=None):
        patterns=" ".join("*."+ext for ext in sorted(MEDIA_EXTENSIONS))
        paths,_=QFileDialog.getOpenFileNames(self,"Import photos and videos","","Photos and videos ("+patterns+")")
        if paths:
            self.start_import(paths,destination)

    def prompt_new_album(self):
        if getattr(self.window(),"busy",False):
            QMessageBox.information(self,"PhotoSync","Finish the current operation before creating an album.")
            return
        dialog=AlbumAppearanceDialog(self,creating=True)
        try:
            if dialog.exec()==QDialog.DialogCode.Accepted:
                self.make_album(dialog.name.text(),dialog.appearance())
        finally:
            dialog.deleteLater()

    def make_album(self,name,appearance=None):
        window=self.window()
        if getattr(window,"busy",False):
            return
        try:
            if not os.path.isfile(self.cli.CONFIG):
                raise ValueError("Save your PhotoSync settings before creating an album.")
            root=os.path.abspath(self.cli.load_config()["local_folder"])
            new_album_path(name)
            if appearance is not None:
                appearance=style_value(appearance)
        except (OSError,ValueError) as e:
            QMessageBox.warning(self,"PhotoSync",str(e))
            return
        def done(album):
            window.navigate("Albums")
            self.folder_dirs.add(album)
            self.search.clear()
            self.open_card(album)
            self.emit_counts()
            self.import_refresh_pending=self.scan is not None
            if self.scan is None:
                self.refresh()
            window.status.setText("Album ready · drop photos here to import directly into "+album)
        window.work("Creating album…",lambda:create_album(self.cli,root,name,appearance),done)

    def start_import(self,paths,destination=None):
        window=self.window()
        if getattr(window,"busy",False):
            QMessageBox.information(self,"PhotoSync","Finish the current operation before importing.")
            return
        try:
            if not os.path.isfile(self.cli.CONFIG):
                raise ValueError("Save your PhotoSync settings before importing.")
            root=os.path.abspath(self.cli.load_config()["local_folder"])
            album=import_album(destination) if destination is not None else self.destination_album()
        except (OSError,ValueError) as e:
            QMessageBox.warning(self,"PhotoSync",str(e))
            return
        paths=tuple(paths)
        def task():
            return import_media(self.cli,root,album,paths)
        def done(result):
            copied,skipped,errors=result
            message=f"{len(copied):,} imported · {skipped:,} already present · {len(errors):,} issue(s)"
            if copied:
                message+=" · "+album+" · will synchronize on the next enabled photo sync"
                if self.section=="Imported":
                    self.page=0
                    self.scroll.verticalScrollBar().setValue(0)
                if self.scan is not None:
                    self.import_refresh_pending=True
                else:
                    self.refresh()
            window.status.setText(message)
            if errors:
                box=QMessageBox(QMessageBox.Icon.Warning,"PhotoSync import",message,QMessageBox.StandardButton.Ok,self)
                box.setTextFormat(Qt.TextFormat.PlainText)
                box.setDetailedText("\n".join(errors))
                box.exec()
        window.work("Importing copies into "+album+"…",task,done)

    def schedule(self,reset=False):
        if reset:
            self.page=0
            self.scroll.verticalScrollBar().setValue(0)
        self.debounce.start(160)

    def set_active(self,on):
        self.active=on
        if on:
            self.refresh()

    def navigate(self,section):
        self.section,self.album=section,""
        self.page=0
        self.scroll.verticalScrollBar().setValue(0)
        self.render()

    def back_to_albums(self):
        self.navigate("Albums")

    def refresh(self):
        if self.scan is not None:
            return
        try:
            if not os.path.isfile(self.cli.CONFIG):
                self.status.setText("Save your sync settings first.")
                return
            cfg=self.cli.load_config()
            path=os.path.abspath(cfg["local_folder"])
            fav=os.path.join(self.cli.APP_DIR,"gallery-favourites.json")
            if path!=self.source or fav!=self.fav_file:
                self.source,self.fav_file=path,fav
                self.items,self.favourites=[],set()
                self.folder_dirs=set()
                self.album_styles={}
                self.cache.clear()
                self.album=""
                self.page=0
                try:
                    with open(fav,encoding="utf-8") as f:
                        self.favourites=set(json.load(f))
                except (OSError,ValueError,TypeError):
                    pass
                self.render()
            self.status.setText("Refreshing synchronized files…")
            dates_db=os.path.join(self.cli.APP_DIR,"gallery-dates.db")
            imports_db=os.path.join(self.cli.APP_DIR,IMPORT_HISTORY)
            def scan():
                folders=set()
                warning=""
                try:
                    records=read_imports(imports_db,path)
                except (OSError,sqlite3.Error) as e:
                    records={}
                    warning=" · Import history unavailable: "+str(e)
                try:
                    styles=read_styles(self.cli,cfg)
                except (OSError,ValueError,TypeError,KeyError) as e:
                    styles=None
                    warning+=" · Album appearance unavailable: "+str(e)
                return scan_library(path,dates_db,album_dirs=folders,import_records=records),folders,warning,styles
            self.scan=self.scan_tasks.submit(scan,self.loaded,self.failed)
        except Exception as e:
            self.failed(str(e))

    def loaded(self,result):
        self.scan=None
        items,folders,warning,styles=result
        changed=styles is not None and styles!=self.album_styles
        if styles is not None:
            self.album_styles=styles
        if set(items)!=set(self.items) or folders!=self.folder_dirs or changed:
            self.items=items
            self.folder_dirs=folders
            self.render()
        self.emit_counts()
        self.status.setText("Local synchronized library · capture dates · imported on this PC"+warning)
        if self.import_refresh_pending:
            self.import_refresh_pending=False
            self.refresh()

    def failed(self,error):
        self.scan=None
        self.items=[]
        self.folder_dirs=set()
        self.album_styles={}
        self.render()
        self.status.setText("Gallery unavailable: "+error)
        self.emit_counts()
        if self.import_refresh_pending:
            self.import_refresh_pending=False
            self.refresh()

    def emit_counts(self):
        self.counts_changed.emit({"Pictures":len(self.items),"Videos":sum(x.video for x in self.items),
            "Favourites":sum(x.relative in self.favourites for x in self.items),
            "Recently added":len(select_media(self.items,"Recently added")),
            "Imported":len(select_media(self.items,"Imported")),"Albums":len(albums(self.items,self.folder_dirs)),
            "Screenshots":sum("screenshot" in x.relative.casefold() for x in self.items)})

    def render(self):
        if self.dragging:
            self.drag_render_pending=True
            return
        self.generation+=1
        token=self.generation
        for f in self.tile_jobs:
            f.cancel()
        self.tile_jobs=[]
        oldpos=self.scroll.verticalScrollBar().value()
        while self.grid.count():
            item=self.grid.takeAt(0)
            if item.widget():
                item.widget().deleteLater()
        self.heading.setText(self.album or self.section)
        try:
            self.drop_hint.setText("Drop files here, or drag photos out to copy · imports to "+self.destination_album())
        except ValueError:
            self.drop_hint.setText("Choose a public DCIM or Pictures album to import.")
        self.sort.setEnabled(self.section not in ("Recently added","Imported"))
        self.new_album_button.setVisible(self.section=="Albums")
        self.back.setVisible(bool(self.album))
        section="Pictures" if self.section in ("Albums","Screenshots") else self.section
        self.visible=select_media(self.items,section,self.search.text(),self.album,self.favourites,self.sort.currentText())
        if self.section=="Screenshots":
            self.visible=[x for x in self.visible if "screenshot" in x.relative.casefold()]
        is_albums=self.section=="Albums" and not self.album
        if is_albums:
            existing={x.album for x in self.items}
            query=self.search.text().strip().casefold()
            empty={p for p in self.folder_dirs-existing if query in p.casefold()}
            cards=[(g[0] if g else None,name,len(g)) for name,g in albums(self.visible,empty)]
        else:
            cards=[(x,i,None) for i,x in enumerate(self.visible)]
        self.pages=max(1,(len(cards)+self.PAGE-1)//self.PAGE)
        self.page=min(self.page,self.pages-1)
        self.page_label.setText(f"{self.page+1} / {self.pages}")
        self.prev.setEnabled(self.page>0)
        self.next.setEnabled(self.page+1<self.pages)
        self.info.setText(f"{len(cards):,} {'albums' if is_albums else 'items'}")
        width=max(200,self.scroll.viewport().width())
        side=self.slider.value()
        cols=max(1,(width-6)//(side+6))
        side=max(72,min(270,(width-6)//cols-6))
        row,col,last=0,0,None
        by_imported=self.section=="Imported"
        by_added=self.section=="Recently added" or self.sort.currentText().startswith("Date added")
        group=self.group.currentText() if not is_albums and (by_imported or by_added or self.sort.currentText() in ("Newest first","Oldest first")) else "None"
        current=cards[self.page*self.PAGE:(self.page+1)*self.PAGE]
        media_by_path={x.relative:x for x in self.items} if is_albums else {}
        for item,target,count in current:
            appearance=self.album_styles.get(target,EMPTY) if is_albums else EMPTY
            if is_albums and appearance.get("cover"):
                cover=media_by_path.get(target+"/"+appearance["cover"])
                if cover is not None and not cover.video:
                    item=cover
            heading=date_group(item,group,by_added,by_imported) if item else ""
            if heading and heading!=last:
                if col:
                    row+=1
                    col=0
                h=title(heading,"Heading")
                h.setContentsMargins(5,12,0,6)
                self.grid.addWidget(h,row,0,1,cols)
                row+=1
                last=heading
            tile=QWidget()
            tl=QVBoxLayout(tile)
            tl.setContentsMargins(0,0,0,0)
            tl.setSpacing(3)
            caption_text="Empty album" if item is None else "▶ Video" if item.video else item.name.rpartition(".")[2].upper()
            b=QPushButton(caption_text) if is_albums else MediaTile(caption_text,self,item)
            b.setObjectName("Tile")
            if is_albums and item is None and appearance.get("emoji"):
                b.setText(appearance["emoji"]+"\nEmpty album")
            b.setFixedSize(side,side)
            b.setIconSize(QSize(side-3,side-3))
            color=appearance.get("color","")
            if color:
                b.setStyleSheet("QPushButton#Tile { border:3px solid "+color+"; border-radius:12px; padding:2px; }")
                b.setIconSize(QSize(max(1,side-10),max(1,side-10)))
            b.setToolTip(target if is_albums else item.relative)
            if is_albums:
                b.setAcceptDrops(True)
                b.setProperty("importAlbum",target)
                b.installEventFilter(self)
            b.clicked.connect(lambda checked=False,t=target:self.open_card(t))
            tl.addWidget(b)
            prefix=(appearance.get("emoji","")+"  ") if appearance.get("emoji") else ""
            caption=(prefix+target.rsplit("/",1)[-1]+f" · {count:,}" if is_albums else
                     ("♥  " if item.relative in self.favourites else "")+item.name)
            label=title(caption[:max(12,side//7)],"Muted")
            label.setTextFormat(Qt.TextFormat.PlainText)
            label.setToolTip(target if is_albums else item.relative)
            label.setFixedWidth(side)
            tl.addWidget(label)
            self.grid.addWidget(tile,row,col)
            for widget in (tile,b,label):
                self.bind_menu(widget,None,target) if is_albums else self.bind_menu(widget,item)
            if item is not None and not item.video:
                key=(item.path,item.stamp,item.size,side)
                if key in self.cache:
                    pix=self.cache[key]
                    self.cache.move_to_end(key)
                    if not pix.isNull():
                        b.setText("")
                        b.setIcon(QIcon(pix))
                else:
                    def done(im,key=key,b=b,token=token):
                        if token!=self.generation:
                            return
                        pix=QPixmap.fromImage(im)
                        self.cache[key]=pix
                        while len(self.cache)>320:
                            self.cache.popitem(last=False)
                        if not pix.isNull():
                            b.setText("")
                            b.setIcon(QIcon(pix))
                    self.tile_jobs.append(self.decode_tasks.submit(lambda x=item,s=side:decode_image(x.path,s-3,s-3,True),done))
            col+=1
            if col==cols:
                row+=1
                col=0
        if not current:
            message="No files imported on this PC yet." if self.section=="Imported" else "No matching synchronized photos or videos."
            self.grid.addWidget(title(message,"Muted"),0,0)
        self.scroll.verticalScrollBar().setValue(oldpos)

    def bind_menu(self,widget,item=None,album=None):
        widget.setContextMenuPolicy(Qt.ContextMenuPolicy.CustomContextMenu)
        widget.customContextMenuRequested.connect(
            lambda pos,w=widget,x=item,a=album:self.show_context_menu(w.mapToGlobal(pos),x,a))

    def show_context_menu(self,pos,item=None,album=None):
        menu=self.context_menu(item,album)
        try:
            menu.exec(pos)
        finally:
            menu.deleteLater()

    def context_menu(self,item=None,album=None):
        menu=QMenu(self)
        def add(text,fn,enabled=True):
            action=menu.addAction(text)
            action.setEnabled(enabled)
            action.triggered.connect(lambda checked=False:fn())
            return action
        busy=getattr(self.window(),"busy",False)
        if item is not None:
            add("Open",lambda:self.open_photo(item))
            add("Open original",lambda:open_local(item.path,self))
            add("Open containing folder",lambda:open_local(item.path,self,folder=True))
            add("Copy file path",lambda:QApplication.clipboard().setText(item.path))
            menu.addSeparator()
            add("Remove from favourites" if item.relative in self.favourites else "Add to favourites",
                lambda:self.context_favourite(item),not busy)
            add("Details",lambda:self.photo_details(item))
            if not item.video and item.album!="(Library root)":
                add("Use as album cover",lambda:self.use_as_cover(item),not busy)
            menu.addSeparator()
            add("Delete to recycle bin…",lambda:self.delete_photo(item),not busy)
        else:
            if album:
                add("Open album",lambda:self.open_card(album))
                add("Import into this album…",lambda:self.choose_import(album),not busy)
                add("Open album in Explorer",lambda:self.open_album_folder(album))
                if album!="(Library root)":
                    add("Album colour and icon…",lambda:self.edit_appearance(album),not busy)
                menu.addSeparator()
            else:
                add("Import photos and videos…",self.choose_import,not busy)
                if self.album:
                    add("Open album in Explorer",lambda:self.open_album_folder(self.album))
                    if self.album!="(Library root)":
                        add("Album colour and icon…",lambda:self.edit_appearance(self.album),not busy)
            add("New album…",self.prompt_new_album,not busy)
            add("Refresh",self.refresh)
            menu.addSeparator()
            add("Open PhotoSync recycle bin",self.open_photo_trash)
        return menu

    def edit_appearance(self,album):
        if getattr(self.window(),"busy",False):
            return
        try:
            album_key(album)
        except ValueError as e:
            QMessageBox.warning(self,"PhotoSync",str(e))
            return
        pictures=[x.name for x in self.items if x.album==album and not x.video]
        dialog=AlbumAppearanceDialog(self,album,self.album_styles.get(album),pictures)
        try:
            if dialog.exec()==QDialog.DialogCode.Accepted:
                self.save_appearance(album,dialog.appearance())
        finally:
            dialog.deleteLater()

    def use_as_cover(self,item):
        if getattr(self.window(),"busy",False):
            return
        try:
            checked_media(self.source,item)
        except (OSError,ValueError) as e:
            QMessageBox.warning(self,"PhotoSync",str(e))
            return
        value=dict(self.album_styles.get(item.album,EMPTY))
        value["cover"]=item.name
        self.save_appearance(item.album,value)

    def save_appearance(self,album,value):
        window=self.window()
        if getattr(window,"busy",False):
            return
        root=self.source
        try:
            value=style_value(value)
        except ValueError as e:
            QMessageBox.warning(self,"PhotoSync",str(e))
            return
        def done(style):
            self.album_styles[album]=style
            self.render()
            if self.scan is not None:
                self.import_refresh_pending=True
            else:
                self.refresh()
            window.status.setText("Album appearance saved · shared at the next photo NAS sync")
        window.work("Saving album appearance…",lambda:edit_style(self.cli,root,album,value),done)

    def context_favourite(self,item):
        try:
            checked_media(self.source,item)
            self.toggle_favourite(item)
        except (OSError,ValueError) as e:
            QMessageBox.warning(self,"PhotoSync",str(e))

    def open_photo(self,item):
        try:
            checked_media(self.source,item)
        except (OSError,ValueError) as e:
            QMessageBox.warning(self,"PhotoSync",str(e))
            return
        if item in self.visible:
            self.open_card(self.visible.index(item))
        else:
            v=Viewer(self,[item],0)
            v.exec()
            v.deleteLater()

    def export_photo(self,item,pixmap=None):
        try:
            path=checked_media(self.source,item)
        except (OSError,ValueError) as e:
            QMessageBox.warning(self,"PhotoSync",str(e))
            return
        drag=QDrag(self)
        drag.setMimeData(export_mime(path))
        if pixmap is not None and not pixmap.isNull():
            drag.setPixmap(pixmap)
        self.dragging=True
        try:
            drag.exec(Qt.DropAction.CopyAction,Qt.DropAction.CopyAction)
        finally:
            self.dragging=False
            if self.drag_render_pending:
                self.drag_render_pending=False
                self.schedule()
            drag.deleteLater()

    def photo_details(self,item):
        show_media_details(self,self.source,item)

    def open_album_folder(self,album):
        try:
            path=self.source if album=="(Library root)" else safe_join(self.source,album)
            open_local(path,self)
        except (OSError,ValueError) as e:
            QMessageBox.warning(self,"PhotoSync",str(e))

    def open_photo_trash(self):
        try:
            if not self.source:
                raise ValueError("Configure your photo library first.")
            path=recovery_path(self.source)
            if not os.path.isdir(path):
                QMessageBox.information(self,"PhotoSync","The photo recycle bin is empty.")
                return
            open_local(path,self)
        except (OSError,ValueError) as e:
            QMessageBox.warning(self,"PhotoSync",str(e))

    def delete_photo(self,item):
        window=self.window()
        if getattr(window,"busy",False):
            return
        root=self.source
        box=QMessageBox(QMessageBox.Icon.Warning,"Delete photo or video",
            "Move this file to the PhotoSync recycle bin?\n\n"+item.relative,
            QMessageBox.StandardButton.Yes|QMessageBox.StandardButton.Cancel,self)
        box.setTextFormat(Qt.TextFormat.PlainText)
        box.setInformativeText("This removes the file from the shared library. Previously synchronized copies may also be removed from your NAS and other devices during the next sync. A recovery copy will be kept on this PC.")
        box.setDefaultButton(QMessageBox.StandardButton.Cancel)
        box.button(QMessageBox.StandardButton.Yes).setText("Move to recycle bin")
        if box.exec()!=QMessageBox.StandardButton.Yes:
            return
        def done(target):
            self.items=[x for x in self.items if x.relative!=item.relative]
            self.render()
            self.emit_counts()
            if self.scan is not None:
                self.import_refresh_pending=True
            else:
                self.refresh()
            window.status.setText("Moved to PhotoSync recycle bin · "+item.name)
        window.work("Moving photo to recycle bin…",lambda:trash_photo(self.cli,root,item),done)

    def open_card(self,target):
        if isinstance(target,str):
            self.album=target
            self.page=0
            self.scroll.verticalScrollBar().setValue(0)
            self.render()
        else:
            v=Viewer(self,list(self.visible),target)
            v.exec()
            v.deleteLater()

    def change_page(self,n):
        self.page=max(0,min(self.pages-1,self.page+n))
        self.scroll.verticalScrollBar().setValue(0)
        self.render()

    def toggle_favourite(self,item):
        new=set(self.favourites)
        if item.relative in new:
            new.remove(item.relative)
        else:
            new.add(item.relative)
        self.cli.atomic_json(self.fav_file,sorted(new))
        self.favourites=new
        self.render()
        self.emit_counts()

    def close_tasks(self):
        self.generation+=1
        self.timer.stop()
        self.scan_tasks.close()
        self.decode_tasks.close()
