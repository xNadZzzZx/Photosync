"""One-file Windows viewer. Does not open a library or start a sync."""
from pathlib import Path

FORMATS = {".png": "png", ".jpg": "jpeg", ".jpeg": "jpeg", ".bmp": "bmp", ".webp": "webp"}


def is_photo_path(value):
    return Path(value).is_absolute() and Path(value).suffix.lower() in FORMATS


def show_photo(value):
    from PySide6.QtGui import QImageReader
    from PySide6.QtWidgets import QApplication, QMainWindow, QMessageBox
    from .qt_gallery import PhotoCanvas
    from .branding import set_windows_app_id

    set_windows_app_id()
    app = QApplication.instance() or QApplication([])
    app.setApplicationName("PhotoSync")
    path = Path(value)
    if not is_photo_path(value) or not path.is_file():
        QMessageBox.warning(None, "PhotoSync", "This picture is unavailable.")
        return
    reader = QImageReader(str(path), FORMATS[path.suffix.lower()].encode("ascii"))
    reader.setAutoDetectImageFormat(False)
    reader.setAutoTransform(True)
    image = reader.read()
    if image.isNull():
        QMessageBox.warning(None, "PhotoSync", "Cannot open this picture. " + reader.errorString())
        return
    window = QMainWindow()
    window.setWindowTitle(f"{path.name} — PhotoSync")
    canvas = PhotoCanvas(window)
    window.setCentralWidget(canvas)
    toolbar = window.addToolBar("View")
    toolbar.setMovable(False)
    for label, action in [("Fit", canvas.fit_photo), ("100%", canvas.actual_size),
                          ("−", lambda: canvas.zoom(0.8)), ("+", lambda: canvas.zoom(1.25))]:
        toolbar.addAction(label).triggered.connect(action)
    window.resize(980, 720)
    window.show()
    canvas.set_photo(image)
    app.exec()
