"""Read-only, copyable details dialog used by the viewer and gallery."""
from PySide6.QtWidgets import QDialog,QVBoxLayout,QHBoxLayout,QPlainTextEdit
from PySide6.QtCore import Qt
from .qt_common import Tasks,button,title
from .media_details import read_details,details_text


class MediaDetailsDialog(QDialog):
    def __init__(self,parent,root,item):
        super().__init__(parent)
        self.setWindowTitle("Video details" if item.video else "Photo details")
        self.resize(620,590)
        layout=QVBoxLayout(self)
        heading=title(item.name,"Heading")
        heading.setTextFormat(Qt.TextFormat.PlainText)
        heading.setWordWrap(True)
        layout.addWidget(heading)
        self.body=QPlainTextEdit()
        self.body.setReadOnly(True)
        self.body.setPlainText("Reading file information…")
        layout.addWidget(self.body,1)
        row=QHBoxLayout()
        self.copy=button("Copy details",self.copy_details)
        self.copy.setEnabled(False)
        row.addWidget(self.copy)
        row.addStretch()
        row.addWidget(button("Close",self.accept,"Primary"))
        layout.addLayout(row)
        self.tasks=Tasks(self,1)
        self.tasks.submit(lambda:read_details(root,item),self.loaded,self.failed)

    def loaded(self,sections):
        self.body.setPlainText(details_text(sections))
        self.copy.setEnabled(True)

    def failed(self,error):
        self.body.setPlainText("Details unavailable: "+error)

    def copy_details(self):
        from PySide6.QtWidgets import QApplication
        QApplication.clipboard().setText(self.body.toPlainText())

    def done(self,result):
        self.tasks.close()
        super().done(result)


def show_media_details(parent,root,item):
    box=MediaDetailsDialog(parent,root,item)
    try:
        box.exec()
    finally:
        box.deleteLater()
