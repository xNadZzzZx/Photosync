"""Detailed FoneSync browser. All previews are read-only and local."""
import os
from collections import Counter
from datetime import datetime
from pathlib import Path
from zipfile import ZipFile
from xml.etree import ElementTree
from PySide6.QtCore import QAbstractTableModel, QModelIndex, Qt, QTimer, QUrl, QBuffer, QIODevice, QMimeData, QItemSelectionModel
from PySide6.QtGui import QDesktopServices, QPixmap, QShortcut, QKeySequence
from PySide6.QtPdf import QPdfDocument
from PySide6.QtPdfWidgets import QPdfView
from PySide6.QtWidgets import (QApplication,QMenu,QAbstractItemView, QButtonGroup, QComboBox, QFrame, QHeaderView,
    QHBoxLayout, QLabel, QLineEdit, QMessageBox, QPlainTextEdit, QPushButton, QScrollArea,
    QSplitter, QStackedWidget, QTableView, QVBoxLayout, QWidget)
from .file_browser_model import TYPES, filter_files, scan_files, size_label
from .gallery_model import is_link
from .file_delete import move_many_to_trash, trash_path, checked_source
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

class FileTableView(QTableView):
    """Right-click on an existing selection never collapses it."""
    def mousePressEvent(self,event):
        if event.button()==Qt.MouseButton.RightButton:
            index=self.indexAt(event.position().toPoint())
            if index.isValid():
                selection=self.selectionModel()
                if not selection.isRowSelected(index.row(),index.parent()):
                    selection.setCurrentIndex(index,QItemSelectionModel.SelectionFlag.ClearAndSelect |
                                              QItemSelectionModel.SelectionFlag.Rows)
                else:
                    selection.setCurrentIndex(index,QItemSelectionModel.SelectionFlag.NoUpdate)
            event.accept()
            return
        super().mousePressEvent(event)


class FileBrowser(QWidget):
    def __init__(self,cli,parent=None):
        super().__init__(parent)
        self.cli=cli
        self.items=[]
        self.source=""
        self.active=False
        self.scan=None
        self.deleting=False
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
        self.folder_path=""
        self.folder_children={}
        self.folder_up=button("‹ Up",self.folder_parent)
        self.folder_up.setEnabled(False)
        self.folder=QComboBox()
        self.folder.addItem("All folders","")
        self.folder.setMinimumWidth(155)
        self.folder.setMaximumWidth(360)
        self.folder.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToMinimumContentsLengthWithIcon)
        self.folder.setMinimumContentsLength(18)
        self.folder.setMaxVisibleItems(12)
        self.folder.setToolTip("Choose a main folder, then browse its subfolders")
        self.date=QComboBox()
        for label,days in (("Any date",0),("Last 7 days",7),("Last 30 days",30),("Last year",365)):
            self.date.addItem(label,days)
        self.more=QComboBox()
        for k in TYPES:
            self.more.addItem(k,k)
        self.more.setToolTip("All file type filters")
        row.addWidget(self.folder_up)
        row.addWidget(self.folder,1)
        row.addWidget(self.date)
        row.addWidget(self.more)
        self.count=title("0 files","Muted")
        row.addWidget(self.count)
        layout.addLayout(row)
        split=QSplitter(Qt.Orientation.Horizontal)
        self.table=FileTableView()
        self.model=FilesTable(self)
        self.table.setModel(self.model)
        self.table.setAlternatingRowColors(True)
        self.table.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
        self.table.setSelectionMode(QAbstractItemView.SelectionMode.ExtendedSelection)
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
        selection=QHBoxLayout()
        selection.addWidget(button("Select all shown",self.table.selectAll))
        selection.addWidget(button("Clear selection",self.table.clearSelection))
        selection.addStretch()
        self.selected_count=title("0 selected","Muted")
        selection.addWidget(self.selected_count)
        layout.addLayout(selection)
        self.table.selectionModel().selectionChanged.connect(self.selection_changed)
        self.table.setContextMenuPolicy(Qt.ContextMenuPolicy.CustomContextMenu)
        self.table.customContextMenuRequested.connect(self.show_context_menu)
        self.delete_shortcut=QShortcut(QKeySequence("Delete"),self.table)
        self.delete_shortcut.setContext(Qt.ShortcutContext.WidgetWithChildrenShortcut)
        self.delete_shortcut.activated.connect(self.delete_selected)
        self.status=title("Enable FoneSync in settings to see your files.","Muted")
        self.status.setWordWrap(True)
        layout.addWidget(self.status)
        self.search.textChanged.connect(self.apply_filter)
        self.folder.activated.connect(self.folder_selected)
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
        if self.scan is not None or self.deleting:
            return
        try:
            if not os.path.isfile(self.cli.CONFIG) or not self.cli.load_config()["files_enabled"]:
                self.items=[]
                self.rebuild_folders()
                self.apply_filter()
                self.status.setText("Enable FoneSync and save its local folder in Settings.")
                return
            path=self.cli.load_config()["files_local_folder"]
            if path!=self.source:
                self.source=path
                self.items=[]
                self.folder_path=""
                self.rebuild_folders()
                self.apply_filter()
            self.status.setText("Reading the local FoneSync library...")
            self.scan=self.tasks.submit(lambda:scan_files(path),self.loaded,self.failed)
        except Exception as e:
            self.failed(str(e))

    def loaded(self,items):
        self.scan=None
        if items!=self.items:
            self.items=items
            self.rebuild_folders()
            counts=Counter(x.kind for x in items)
            for k,b in self.types.items():
                b.setText(f"{k}  {len(items) if k=='All files' else counts[k]:,}")
            self.apply_filter()
        self.status.setText("Ctrl-click or Shift-click to select multiple files · Ctrl+A selects all shown · right-click selected files for actions")

    def failed(self,error):
        self.scan=None
        self.items=[]
        self.rebuild_folders()
        self.apply_filter()
        self.status.setText("FoneSync unavailable: "+error)

    def rebuild_folders(self):
        children={}
        for item in self.items:
            parts=item.relative.split("/")[:-1]
            parent=""
            for part in parts:
                full=parent+"/"+part if parent else part
                children.setdefault(parent,set()).add(full)
                children.setdefault(full,set())
                parent=full
        self.folder_children=children
        while self.folder_path and self.folder_path not in children:
            self.folder_path=self.folder_path.rpartition("/")[0]
        self.show_folder_level()

    def show_folder_level(self):
        path=self.folder_path
        self.folder.blockSignals(True)
        self.folder.clear()
        if path:
            self.folder.addItem(path.rsplit("/",1)[-1]+" (all files)",path)
            self.folder.addItem("All folders","")
        else:
            self.folder.addItem("All folders","")
        for child in sorted(self.folder_children.get(path,()),key=str.casefold):
            label=child.rsplit("/",1)[-1]
            if self.folder_children.get(child):
                label+="  ›"
            self.folder.addItem(label,child)
        self.folder.setCurrentIndex(0)
        self.folder.blockSignals(False)
        self.folder_up.setEnabled(bool(path))
        self.folder.setToolTip(path or "All folders — choose a main folder")

    def folder_selected(self,index):
        path=self.folder.itemData(index)
        if path is None:
            return
        self.folder_path=path
        self.show_folder_level()
        self.apply_filter()

    def folder_parent(self):
        self.folder_path=self.folder_path.rpartition("/")[0]
        self.show_folder_level()
        self.apply_filter()

    def apply_filter(self,*args):
        rows=filter_files(self.items,self.search.text(),self.kind,self.folder_path,self.date.currentData() or 0)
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
        self.delete_button.setText("Delete")
        self.selected_count.setText("0 selected")
        self.preview_text.clear()
        self.picture.clear()
        self.preview.setCurrentWidget(self.preview_text)

    def selected_entries(self):
        return [self.model.rows[index.row()] for index in self.table.selectionModel().selectedRows()
                if 0<=index.row()<len(self.model.rows)]

    def selection_changed(self,*args):
        items=self.selected_entries()
        if len(items)==1:
            index=self.table.selectionModel().selectedRows()[0]
            self.select_row(index)
        else:
            self.clear_preview()
            if items:
                self.name.setText(f"{len(items):,} files selected")
                self.details.setText("Total size: "+size_label(sum(x.size for x in items)))
                self.preview_text.setPlainText("Multiple files selected. Use Delete to move them to the FoneSync recycle bin.")
        self.selected_count.setText(f"{len(items):,} selected")
        self.delete_button.setText(f"Delete ({len(items):,})" if items else "Delete")
        self.delete_button.setEnabled(bool(items) and not self.deleting)

    def select_row(self,index,previous=None):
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

    def delete_selected(self,items=None,source=None):
        items=list(self.selected_entries() if items is None else items)
        root=self.source if source is None else source
        if root!=self.source:
            QMessageBox.warning(self,"FoneSync","The library changed. Review the selection again.")
            return
        if not items or self.deleting:
            return
        window=self.window()
        if getattr(window,"busy",False) or self.scan is not None:
            QMessageBox.information(self,"FoneSync","Finish the current operation or library refresh before deleting files.")
            return
        msg=QMessageBox(self)
        msg.setIcon(QMessageBox.Icon.Warning)
        msg.setWindowTitle("Delete selected FoneSync files?")
        msg.setTextFormat(Qt.TextFormat.PlainText)
        msg.setText(f"Move {len(items):,} selected file(s) to the FoneSync recycle bin?\n\nTotal size: {size_label(sum(x.size for x in items))}")
        msg.setInformativeText("Previously synchronized files may also be deleted from the NAS and your other devices during the next sync. Remote edits or files not yet synchronized may reappear. Recoverable local copies will be kept.")
        paths=[x.relative for x in items[:1000]]
        if len(items)>1000:
            paths.append(f"... and {len(items)-1000:,} other selected files.")
        msg.setDetailedText("\n".join(paths))
        msg.setStandardButtons(QMessageBox.StandardButton.Yes|QMessageBox.StandardButton.Cancel)
        msg.setDefaultButton(QMessageBox.StandardButton.Cancel)
        msg.button(QMessageBox.StandardButton.Yes).setText("Move selected files to recycle bin")
        if msg.exec()!=QMessageBox.StandardButton.Yes:
            return
        if getattr(window,"busy",False) or self.scan is not None:
            QMessageBox.information(self,"FoneSync","The library is busy. Review your selection and try again.")
            return
        self.deleting=True
        self.table.clearSelection()
        self.clear_preview()
        def task():
            try:
                return move_many_to_trash(self.cli,root,items)
            except Exception as e:
                return {},[str(e)]
        def done(result):
            self.deleting=False
            moved,errors=result
            self.items=[x for x in self.items if x.relative not in moved]
            self.rebuild_folders()
            self.apply_filter()
            text=f"{len(moved):,} of {len(items):,} selected files moved to the FoneSync recycle bin."
            if errors:
                text+="\nStopped: "+errors[0]+"\nFiles not moved remain in the library."
                QMessageBox.warning(self,"FoneSync",text)
            else:
                QMessageBox.information(self,"FoneSync",text+"\nThe next synchronization will process these deletions.")
            self.refresh()
        window.work("Moving selected FoneSync files to recycle bin…",task,done)

    def context_entries(self,pos):
        index=self.table.indexAt(pos)
        if not index.isValid():
            return []
        selection=self.table.selectionModel()
        if not selection.isRowSelected(index.row(),index.parent()):
            selection.setCurrentIndex(index,QItemSelectionModel.SelectionFlag.ClearAndSelect |
                                      QItemSelectionModel.SelectionFlag.Rows)
        return self.selected_entries()

    def show_context_menu(self,pos):
        items=self.context_entries(pos)
        menu=self.context_menu(items)
        try:
            menu.exec(self.table.viewport().mapToGlobal(pos))
        finally:
            menu.deleteLater()

    def context_menu(self,items):
        # Capture the exact selection and library, even if a refresh happens
        # while the menu is open. Mutating actions retain the sync lock.
        items=tuple(items)
        root=self.source
        menu=QMenu(self)
        def add(text,fn,enabled=True):
            action=menu.addAction(text)
            action.setEnabled(enabled)
            action.triggered.connect(lambda checked=False:fn())
            return action
        busy=self.deleting or getattr(self.window(),"busy",False) or self.scan is not None
        if items:
            if len(items)==1:
                add("Open file",lambda:self.context_open(root,items[0]))
            if len({item.folder for item in items})==1:
                add("Open containing folder",lambda:self.context_open(root,items[0],True))
            suffix="" if len(items)==1 else f" ({len(items):,})"
            menu.addSeparator()
            add("Copy files"+suffix,lambda:self.copy_files(root,items))
            add("Copy file names",lambda:QApplication.clipboard().setText("\n".join(x.name for x in items)))
            add("Copy full paths",lambda:QApplication.clipboard().setText("\n".join(x.path for x in items)))
            add("Properties",lambda:self.selection_properties(items))
            menu.addSeparator()
            add("Delete"+suffix+" to recycle bin…",lambda:self.delete_selected(items,root),not busy)
            menu.addSeparator()
        add("Select all shown",self.table.selectAll,bool(self.model.rows))
        add("Clear selection",self.table.clearSelection,bool(self.selected_entries()))
        add("Refresh",self.refresh,not busy)
        add("Open FoneSync recycle bin",self.open_trash)
        return menu

    def context_open(self,root,item,folder=False):
        try:
            if root!=self.source or not os.path.isdir(root) or is_link(root):
                raise OSError("The FoneSync library changed or is unavailable.")
            path=checked_source(root,item)
            open_local(path,self,folder)
        except (OSError,ValueError) as e:
            QMessageBox.warning(self,"FoneSync",str(e))

    def copy_files(self,root,items):
        try:
            if root!=self.source or not os.path.isdir(root) or is_link(root):
                raise OSError("The FoneSync library changed or is unavailable.")
            paths=[checked_source(root,item) for item in items]
            mime=QMimeData()
            mime.setUrls([QUrl.fromLocalFile(path) for path in paths])
            # Windows Explorer paste should copy, not cut or move.
            mime.setData('application/x-qt-windows-mime;value="Preferred DropEffect"',b"\x01\x00\x00\x00")
            QApplication.clipboard().setMimeData(mime)
            self.status.setText(f"{len(paths):,} file(s) copied to clipboard · paste into File Explorer")
        except (OSError,ValueError) as e:
            QMessageBox.warning(self,"FoneSync",str(e))

    def selection_properties(self,items):
        total=sum(x.size for x in items)
        if len(items)==1:
            x=items[0]
            text=f"{x.name}\nType: {x.kind}\nSize: {size_label(x.size)} ({x.size:,} bytes)\nModified: {datetime.fromtimestamp(x.modified):%Y-%m-%d %H:%M}\nFolder: {x.folder}"
        else:
            text=f"{len(items):,} selected files\nTotal size: {size_label(total)} ({total:,} bytes)\nFolders: {len({x.folder for x in items}):,}"
        box=QMessageBox(QMessageBox.Icon.Information,"FoneSync properties",text,QMessageBox.StandardButton.Ok,self)
        box.setTextFormat(Qt.TextFormat.PlainText)
        paths=[x.relative for x in items[:1000]]
        if len(items)>1000:
            paths.append(f"… and {len(items)-1000:,} other files")
        box.setDetailedText("\n".join(paths))
        box.exec()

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
