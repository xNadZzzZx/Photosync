"""Consistent Windows shell, installer and Qt window branding."""
import os
import sys
from pathlib import Path
from PySide6.QtGui import QIcon

APP_ID = "PhotoSync.Desktop"


def app_icon():
    if getattr(sys, "frozen", False):
        assets = Path(sys._MEIPASS) / "assets"
    else:
        assets = Path(__file__).resolve().parents[1] / "assets"
    for filename in ("photosync.ico", "photosync.png"):
        path = assets / filename
        if path.is_file():
            icon = QIcon(str(path))
            if not icon.isNull():
                return icon
    return QIcon()


def set_windows_app_id():
    """Must run before creating a top-level window."""
    if os.name == "nt":
        try:
            import ctypes
            ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID(APP_ID)
        except (AttributeError, OSError):
            pass  # The application still starts on an unsupported shell.
