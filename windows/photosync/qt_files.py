"""Detailed FoneSync browser. All previews are read-only and local."""
import os
from collections import Counter
from datetime import datetime
from pathlib import Path
from zipfile import ZipFile
from xml.etree import ElementTree
from PySide6.QtCore import QAbstractTableModel, QModelIndex, Qt, QTimer, QUrl, QBuffer, QIODevice
from PySide6.QtGui import QDesktopServices, QPixmap
from PySide6.QtPdf import QPdfDocument
from PySide6.QtPdfWidgets import QPdfView
from PySide6.QtWidgets import (QAbstractItemView, QButtonGroup, QComboBox, QFrame, QHeaderView,
    QHBoxLayout, QLabel, QLineEdit, QMessageBox, QPlainTextEdit, QPushButton, QScrollArea,
    QSplitter, QStackedWidget, QTableView, QVBoxLayout, QWidget)
from .file_browser_model import TYPES, filter_files, scan_files, size_label
from .gallery_model import is_link
from .file_delete import move_to_trash, trash_path
from .qt_common import Tasks, title, button, decode_image

COLUMNS=("Name","Modified","Type","Size","Folder")
SYMBOLS={"PDF":"▣","Word":"W","Excel":"X","PowerPoint":"P","Pictures":"▧","Videos":"▶","Text":"≡","E-mail":"✉","Archives":"▤"}

def open_local(path, parent, folder=False):
    try:
        if is_link(path):
            raise OSError("This file is a link.")
        p=os.path.dirname(path) if folder else path
        if not os.path.exists(p):
            raise OSError("File is no longer available. Refresh the library.")
        if not QDesktopServices.openUrl(QUrl.fromLocalFile(p)):
            raise OSError("Windows could not open the selected item.")
    except OSError as e:
        QMessageBox.warning(parent,"PhotoSync",str(e))

def text_preview(path):
    """Bound text/Office preview reads; never execute macros or external links."""
    if is_link(path):
        raise OSError("Preview unavailable for links.")
    ext=Path(path).suffix.casefold()
    limit=128*1024
    if ext in (".docx",".xlsx",".pptx"):
        names={".docx":"word/document.xml",".xlsx":"xl/workbook.xml",".pptx":"ppt/slides/slide1.xml"}
        with ZipFile(path) as z:
            entry=z.getinfo(names[ext])
            if entry.file_size>2*1024*1024:
                return "This document is too large for a quick text preview. Open it in its normal application."
            data=z.read(entry)
        if b"<!DOCTYPE" in data.upper() or b"<!ENTITY" in data.upper():
            return "Preview unavailable for this document."
        doc=ElementTree.fromstring(data)
        if ext==".xlsx":
            return "Workbook sheets\n\n"+"\n".join(el.attrib.get("name","") for el in doc.iter() if el.tag.rsplit("}",1)[-1]=="sheet")
        paragraphs=[]
        for el in doc.iter():
            if el.tag.rsplit("}",1)[-1]=="p":
                paragraphs.append("".join(t.text or "" for t in el.iter() if t.tag.rsplit("}",1)[-1]=="t"))
        return "\n".join(paragraphs)[:limit] or "No text found. Open the original document."
    with open(path,"rb") as f:
        data=f.read(limit+1)
    truncated=len(data)>limit
    data=data[:limit]
    if data.startswith((b"\xff\xfe",b"\xfe\xff")):
        text=data.decode("utf-16",errors="replace")
    else:
        text=data.decode("utf-8-sig",errors="replace")
    return text+("\n\n[Preview limited to 128 KB]" if truncated else "")

class FilesTable(QAbstractTableModel):
    def __init__(self,parent=None):
        super().__init__(parent)
        self.rows=[]
        self.column=1
        self.order=Qt.SortOrder.DescendingOrder

    def rowCount(self,parent=QModelIndex()):
        return 0 if parent.isValid() else len(self.rows)

    def columnCount(self,parent=QModelIndex()):
        return 0 if parent.isValid() else len(COLUMNS)

    def headerData(self,section,orientation,role=Qt.ItemDataRole.DisplayRole):
        if role==Qt.ItemDataRole.DisplayRole and orientation==Qt.Orientation.Horizontal:
            return COLUMNS[section]
        return None

    def data(self,index,role=Qt.ItemDataRole.DisplayRole):
        if not index.isValid():
            return None
        x=self.rows[index.row()]
        if role==Qt.ItemDataRole.ToolTipRole:
            return x.relative
        if role==Qt.ItemDataRole.TextAlignmentRole and index.column()==3:
            return Qt.AlignmentFlag.AlignRight|Qt.AlignmentFlag.AlignVCenter
        if role==Qt.ItemDataRole.DisplayRole:
            return (SYMBOLS.get(x.kind,"·")+"  "+x.name,datetime.fromtimestamp(x.modified).strftime("%Y-%m-%d %H:%M"),
                    x.kind,size_label(x.size),x.folder)[index.column()]
        return None

    def replace(self,items):
        self.beginResetModel()
        self.rows=list(items)
        self._sort()
        self.endResetModel()

    def _sort(self):
        col=self.column
        self.rows.sort(key=lambda x: ((x.name.casefold(),x.modified,x.kind,x.size,x.folder.casefold())[col],x.relative.casefold()),
                       reverse=self.order==Qt.SortOrder.DescendingOrder)

    def sort(self,column,order=Qt.SortOrder.AscendingOrder):
        if column<0:
            return
        self.column,self.order=column,order
        self.beginResetModel()
        self._sort()
        self.endResetModel()

class FileBrowser(QWidget):
    def __init__(self,cli,parent=None):
        super().__init__(parent)
        self.cli=cli
        self.items=[]
        self.source=""
        self.active=False
        self.scan=None
        self.selected=None
        self.preview_generation=0
        self.tasks=Tasks(self)
        layout=QVBoxLayout(self)
        layout.setContentsMargins(0,0,0,0)
        top=QHBoxLayout()
        top.addWidget(title("FoneSync"))
        top.addStretch()
        self.search=QLineEdit()
        self.search.setPlaceholderText("Search file or folder name")
        self.search.setClearButtonEnabled(True)
        self.search.setMinimumWidth(230)
        top.addWidget(self.search)
        top.addWidget(button("↻  Refresh",self.refresh))
        top.addWidget(button("Recycle bin",self.open_trash))
        layout.addLayout(top)
        layout.addWidget(title("Your synced documents and files from every device","Muted"))
        filters=QHBoxLayout()
        self.kind="All files"
        self.types={}
        self.group=QButtonGroup(self)
        self.group.setExclusive(True)
        for kind in ("All files","PDF","Word","Excel","Pictures","Videos","Text","Other"):
            b=QPushButton(kind)
            b.setObjectName("Filter")
            b.setCheckable(True)
            b.clicked.connect(lambda checked=False,k=kind:self.select_kind(k))
            self.group.addButton(b)
            self.types[kind]=b
            filters.addWidget(b)
        self.types["All files"].setChecked(True)
        filters.addStretch()
        layout.addLayout(filters)
        row=QHBoxLayout()
        self.folder=QComboBox()
        self.folder.addItem("All folders","")
        self.folder.setMinimumWidth(155)
        self.date=QComboBox()
        for label,days in (("Any date",0),("Last 7 days",7),("Last 30 days",30),("Last year",365)):
            self.date.addItem(label,days)
        self.more=QComboBox()
        for k in TYPES:
            self.more.addItem(k,k)
        self.more.setToolTip("All file type filters")
        row.addWidget(self.folder,1)
        row.addWidget(self.date)
        row.addWidget(self.more)
        self.count=title("0 files","Muted")
        row.addWidget(self.count)
        layout.addLayout(row)
        split=QSplitter(Qt.Orientation.Horizontal)
        self.table=QTableView()
        self.model=FilesTable(self)
        self.table.setModel(self.model)
        self.table.setAlternatingRowColors(True)
        self.table.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
        self.table.setSelectionMode(QAbstractItemView.SelectionMode.SingleSelection)
        self.table.setEditTriggers(QAbstractItemView.EditTrigger.NoEditTriggers)
        self.table.verticalHeader().hide()
        self.table.verticalHeader().setDefaultSectionSize(36)
        self.table.setShowGrid(False)
        self.table.setSortingEnabled(True)
        self.table.sortByColumn(1,Qt.SortOrder.DescendingOrder)
        h=self.table.horizontalHeader()
        h.setSectionResizeMode(0,QHeaderView.ResizeMode.Stretch)
        h.setSectionResizeMode(4,QHeaderView.ResizeMode.Stretch)
        for col,w in ((1,145),(2,90),(3,85)):
            self.table.setColumnWidth(col,w)
        self.table.selectionModel().currentChanged.connect(self.select_row)
        self.table.doubleClicked.connect(lambda _:self.open_selected())
        split.addWidget(self.table)
        panel=QFrame()
        panel.setObjectName("Card")
        right=QVBoxLayout(panel)
        self.name=title("Select a file","Heading")
        self.name.setWordWrap(True)
        right.addWidget(self.name)
        self.details=title("File information and preview will appear here.","Muted")
        self.details.setWordWrap(True)
        self.details.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
        right.addWidget(self.details)
        actions=QHBoxLayout()
        self.open_button=button("Open file",self.open_selected,"Primary")
        self.folder_button=button("Open folder",self.open_folder)
        self.delete_button=button("Delete",self.delete_selected)
        self.delete_button.setToolTip("Move to FoneSync recycle bin; synchronized deletions affect other devices")
        self.delete_button.setEnabled(False)
        self.open_button.setEnabled(False)
        self.folder_button.setEnabled(False)
        actions.addWidget(self.open_button)
        actions.addWidget(self.folder_button)
        actions.addWidget(self.delete_button)
        right.addLayout(actions)
        self.preview=QStackedWidget()
        self.preview_text=QPlainTextEdit()
        self.preview_text.setReadOnly(True)
        self.preview.addWidget(self.preview_text)
        self.picture=QLabel()
        self.picture.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.preview.addWidget(self.picture)
        self.pdf=QPdfDocument(self)
        self.pdf_buffer=None
        self.pdf_view=QPdfView()
        self.pdf_view.setDocument(self.pdf)
        self.pdf_view.setPageMode(QPdfView.PageMode.MultiPage)
        self.pdf_view.setZoomMode(QPdfView.ZoomMode.FitToWidth)
        self.preview.addWidget(self.pdf_view)
        right.addWidget(self.preview,1)
        split.addWidget(panel)
        split.setStretchFactor(0,3)
        split.setStretchFactor(1,2)
        split.setSizes([700,390])
        layout.addWidget(split,1)
        self.status=title("Enable FoneSync in settings to see your files.","Muted")
        self.status.setWordWrap(True)
        layout.addWidget(self.status)
        self.search.textChanged.connect(self.apply_filter)
        self.folder.currentIndexChanged.connect(self.apply_filter)
        self.date.currentIndexChanged.connect(self.apply_filter)
        self.more.currentIndexChanged.connect(lambda _:self.select_kind(self.more.currentData()))
        self.timer=QTimer(self)
        self.timer.setInterval(30000)
        self.timer.timeout.connect(lambda:self.refresh() if self.active else None)
        self.timer.start()

    def set_active(self,on):
        self.active=on
        if on:
            self.refresh()

    def select_kind(self,kind):
        self.kind=kind
        self.more.blockSignals(True)
        self.more.setCurrentIndex(self.more.findData(kind))
        self.more.blockSignals(False)
        self.group.setExclusive(False)
        for k,b in self.types.items():
            b.setChecked(k==kind)
        self.group.setExclusive(True)
        self.apply_filter()

    def refresh(self):
        if self.scan is not None:
            return
        try:
            if not os.path.isfile(self.cli.CONFIG) or not self.cli.load_config()["files_enabled"]:
                self.items=[]
                self.apply_filter()
                self.status.setText("Enable FoneSync and save its local folder in Settings.")
                return
            path=self.cli.load_config()["files_local_folder"]
            if path!=self.source:
                self.source=path
                self.items=[]
                self.apply_filter()
            self.status.setText("Reading the local FoneSync library...")
            self.scan=self.tasks.submit(lambda:scan_files(path),self.loaded,self.failed)
        except Exception as e:
            self.failed(str(e))

    def loaded(self,items):
        self.scan=None
        if items!=self.items:
            self.items=items
            selected=self.folder.currentData()
            self.folder.blockSignals(True)
            self.folder.clear()
            self.folder.addItem("All folders","")
            folders=set()
            for x in items:
                parts=x.folder.split("/")
                folders.update("/".join(parts[:i]) for i in range(1,len(parts)+1))
            for name in sorted(folders,key=str.casefold):
                self.folder.addItem(name,name)
            self.folder.setCurrentIndex(max(0,self.folder.findData(selected)))
            self.folder.blockSignals(False)
            counts=Counter(x.kind for x in items)
            for k,b in self.types.items():
                b.setText(f"{k}  {len(items) if k=='All files' else counts[k]:,}")
            self.apply_filter()
        self.status.setText("Local synchronized files · search by name or folder · click a row to preview")

    def failed(self,error):
        self.scan=None
        self.items=[]
        self.apply_filter()
        self.status.setText("FoneSync unavailable: "+error)

    def apply_filter(self,*args):
        rows=filter_files(self.items,self.search.text(),self.kind,self.folder.currentData() or "",self.date.currentData() or 0)
        self.clear_preview()
        self.model.replace(rows)
        self.count.setText(f"{len(rows):,} files")

    def clear_preview(self):
        self.selected=None
        self.preview_generation+=1
        old=self.pdf
        self.pdf=QPdfDocument(self)
        self.pdf_view.setDocument(self.pdf)
        old.close()
        old.deleteLater()
        self.pdf_buffer=None
        self.name.setText("Select a file")
        self.details.setText("File information and preview will appear here.")
        self.open_button.setEnabled(False)
        self.folder_button.setEnabled(False)
        self.delete_button.setEnabled(False)
        self.preview_text.clear()
        self.picture.clear()
        self.preview.setCurrentWidget(self.preview_text)

    def select_row(self,index,previous):
        self.clear_preview()
        if not index.isValid() or index.row()>=len(self.model.rows):
            return
        entry=self.model.rows[index.row()]
        self.selected=entry
        self.name.setText(entry.name)
        self.details.setText(f"{entry.kind}  ·  {size_label(entry.size)}\n{datetime.fromtimestamp(entry.modified):%Y-%m-%d %H:%M}\n{entry.folder}")
        self.open_button.setEnabled(True)
        self.folder_button.setEnabled(True)
        self.delete_button.setEnabled(True)
        try:
            if is_link(entry.path):
                raise OSError("File is a link.")
            suffix=Path(entry.path).suffix.casefold()
            if suffix==".pdf":
                # Loading from a bounded memory buffer avoids holding a Windows
                # file handle open while sync or a user moves the original PDF.
                token=self.preview_generation
                self.preview_text.setPlainText("Loading PDF…")
                def read_pdf():
                    if is_link(entry.path):
                        raise OSError("File is a link.")
                    limit=32*1024*1024
                    with open(entry.path,"rb") as f:
                        data=f.read(limit+1)
                    if len(data)>limit:
                        raise ValueError("PDF exceeds the 32 MB preview limit. Use Open file.")
                    return data
                def show_pdf(data):
                    if token!=self.preview_generation:
                        return
                    self.pdf_buffer=QBuffer(self.pdf)
                    self.pdf_buffer.setData(data)
                    self.pdf_buffer.open(QIODevice.OpenModeFlag.ReadOnly)
                    self.pdf.load(self.pdf_buffer)
                    self.preview.setCurrentWidget(self.pdf_view)
                def pdf_error(error):
                    if token==self.preview_generation:
                        self.preview_text.setPlainText("Preview unavailable: "+error)
                self.tasks.submit(read_pdf,show_pdf,pdf_error)
            elif entry.kind=="Pictures":
                token=self.preview_generation
                self.preview_text.setPlainText("Loading image...")
                def show(im):
                    if token!=self.preview_generation:
                        return
                    if im.isNull():
                        self.preview_text.setPlainText("Image preview unavailable. Open the file in Windows.")
                    else:
                        self.picture.setPixmap(QPixmap.fromImage(im))
                        self.preview.setCurrentWidget(self.picture)
                width,height=max(100,self.preview.width()-12),max(100,self.preview.height()-12)
                self.tasks.submit(lambda:decode_image(entry.path,width,height),show)
            elif entry.kind=="Text" or suffix in (".csv",".docx",".xlsx",".pptx",".eml"):
                token=self.preview_generation
                self.preview_text.setPlainText("Loading preview...")
                def show_text(text):
                    if token==self.preview_generation:
                        self.preview_text.setPlainText(text)
                self.tasks.submit(lambda:text_preview(entry.path),show_text,lambda e:show_text("Preview unavailable: "+e))
            else:
                self.preview_text.setPlainText("Preview not supported for this file type.\nUse Open file to view it in its normal Windows application.")
        except Exception as e:
            self.preview_text.setPlainText("Preview unavailable: "+str(e))

    def open_selected(self):
        if self.selected:
            open_local(self.selected.path,self)

    def open_folder(self):
        if self.selected:
            open_local(self.selected.path,self,True)

    def delete_selected(self):
        item=self.selected
        if item is None:
            return
        if getattr(self.window(),"busy",False):
            QMessageBox.information(self,"FoneSync","Finish the current operation before deleting files.")
            return
        msg=QMessageBox(self)
        msg.setIcon(QMessageBox.Icon.Warning)
        msg.setWindowTitle("Delete from FoneSync?")
        msg.setTextFormat(Qt.TextFormat.PlainText)
        msg.setText("Move this file to the FoneSync recycle bin?\n\n"+item.relative)
        msg.setInformativeText("When this file has already synchronized, the next sync can also delete its copy from the NAS and your other devices. Remote edits or files not yet synchronized may reappear. A recoverable local copy will be kept.")
        msg.setStandardButtons(QMessageBox.StandardButton.Yes|QMessageBox.StandardButton.Cancel)
        msg.setDefaultButton(QMessageBox.StandardButton.Cancel)
        msg.button(QMessageBox.StandardButton.Yes).setText("Move to recycle bin")
        if msg.exec()!=QMessageBox.StandardButton.Yes:
            return
        self.clear_preview()
        try:
            target=move_to_trash(self.cli,self.source,item)
        except (OSError,ValueError) as e:
            QMessageBox.warning(self,"FoneSync",str(e))
            self.refresh()
            return
        self.items=[x for x in self.items if x.relative!=item.relative]
        self.apply_filter()
        self.status.setText("Moved to recycle bin. The next sync will process the deletion.")
        self.refresh()
        QMessageBox.information(self,"FoneSync","File moved to the recycle bin.\n\nRecoverable copy:\n"+target)

    def open_trash(self):
        try:
            cfg=self.cli.load_config()
            if not cfg["files_enabled"]:
                raise ValueError("Enable FoneSync first.")
            path=trash_path(cfg["files_local_folder"])
            if not os.path.isdir(path):
                QMessageBox.information(self,"FoneSync","The FoneSync recycle bin is empty.")
                return
            if not QDesktopServices.openUrl(QUrl.fromLocalFile(path)):
                raise OSError("Windows could not open the recycle bin.")
        except (OSError,ValueError) as e:
            QMessageBox.warning(self,"FoneSync",str(e))

    def close_tasks(self):
        self.pdf.close()
        self.tasks.close()
