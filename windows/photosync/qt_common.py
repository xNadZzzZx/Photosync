"""Shared Qt styles and non-destructive worker helpers."""
import os
from concurrent.futures import ThreadPoolExecutor
from PySide6.QtCore import QObject, QTimer, Qt
from PySide6.QtGui import QImage, QPixmap, QPainter, QFont, QColor, QIcon
from PySide6.QtCore import Qt, QRectF
from PySide6.QtWidgets import QPushButton, QLabel
from PIL import Image, ImageOps, ImageDraw

def stylesheet(dark=True):
    bg, bar, card, text, muted, line, hover = (
        ("#18202D","#202B3A","#283546","#F4F7FC","#B6C5D8","#46566B","#35465C") if dark else
        ("#fcfcfc","#f4f4f4","#ffffff","#111111","#6b6b6b","#dddddd","#e9e9e9"))
    tint = "#254773" if dark else "#e1ebff"
    return f"""
    QWidget {{ background:{bg}; color:{text}; font-family:'Segoe UI'; font-size:13px; }}
    QMainWindow, QDialog {{ background:{bg}; }}
    QFrame#Sidebar {{ background:{bar}; border-radius:18px; }}
    QFrame#Sidebar QLabel {{ background:transparent; }}
    QFrame#Card {{ background:{card}; border:1px solid {line}; border-radius:14px; }}
    QFrame#Card QLabel {{ background:transparent; }}
    QLabel#Title {{ font-size:27px; font-weight:600; }}
    QLabel#Heading {{ font-size:18px; font-weight:600; }}
    QLabel#Muted {{ color:{muted}; }}
    QPushButton, QToolButton {{ border:0; border-radius:18px; background:{card}; padding:9px 15px; }}
    QPushButton:hover, QToolButton:hover {{ background:{hover}; }}
    QPushButton:pressed, QToolButton:pressed {{ background:{tint}; color:#3e7bfa; }}
    QPushButton:disabled {{ color:{muted}; background:{bar}; }}
    QPushButton#Primary:disabled {{ background:{bar}; color:{muted}; }}
    QPushButton#Primary {{ background:#3e7bfa; color:white; font-weight:600; }}
    QPushButton#Primary:hover {{ background:#4c8dff; }}
    QPushButton#Nav {{ text-align:left; border-radius:20px; background:transparent; padding:12px 16px; font-size:14px; }}
    QPushButton#Nav:hover {{ background:{hover}; }}
    QPushButton#Nav:checked, QPushButton#Filter:checked {{ background:{tint}; color:#3e7bfa; font-weight:600; }}
    QPushButton#Tile {{ border-radius:12px; padding:0; background:{card}; }}
    QPushButton#Filter {{ border-radius:12px; padding:8px 12px; }}
    QLineEdit, QComboBox, QSpinBox {{ border:1px solid {line}; border-radius:13px; padding:8px 12px; background:{card}; selection-background-color:#3e7bfa; }}
    QLineEdit:focus, QComboBox:focus, QSpinBox:focus {{ border-color:#3e7bfa; }}
    QComboBox::drop-down {{ border:0; width:20px; }}
    QComboBox QAbstractItemView {{ background:{card}; selection-background-color:{tint}; }}
    QCheckBox {{ spacing:10px; padding:6px; background:transparent; color:{text}; }}
    QCheckBox::indicator {{ width:20px; height:20px; border:2px solid {muted}; border-radius:5px; background:{card}; }}
    QCheckBox::indicator:hover {{ border-color:#60a5fa; }}
    QCheckBox::indicator:checked {{ background:#3e7bfa; border:3px solid #BBD9FF; }}
    QCheckBox::indicator:disabled {{ background:{bar}; border-color:{line}; }}
    QProgressBar {{ background:{line}; border:0; border-radius:4px; }}
    QProgressBar::chunk {{ background:#3e7bfa; border-radius:4px; }}
    QSlider::groove:horizontal {{ background:{line}; height:4px; border-radius:2px; }}
    QSlider::handle:horizontal {{ background:#3e7bfa; width:15px; margin:-6px 0; border-radius:7px; }}
    QScrollArea, QScrollArea > QWidget > QWidget {{ border:0; background:{bg}; }}
    QScrollBar:vertical {{ background:transparent; width:10px; margin:3px; }}
    QScrollBar::handle:vertical {{ background:{line}; min-height:25px; border-radius:3px; }}
    QScrollBar::add-line:vertical,QScrollBar::sub-line:vertical {{ height:0; }}
    QScrollBar::add-page:vertical,QScrollBar::sub-page:vertical {{ background:transparent; }}
    QTableView {{ background:{bg}; alternate-background-color:{card}; gridline-color:{line}; border:1px solid {line}; border-radius:8px; selection-background-color:{tint}; selection-color:{text}; }}
    QHeaderView::section {{ background:{bar}; color:{muted}; border:0; padding:9px; font-weight:600; }}
    QPlainTextEdit, QTextEdit {{ background:{card}; border:1px solid {line}; border-radius:9px; padding:8px; }}
    QSplitter::handle {{ background:{line}; }}
    QTabWidget::pane {{ border:0; }}
    QTabBar::tab {{ background:{bar}; padding:10px 15px; border-radius:12px; margin:3px; }}
    QTabBar::tab:selected {{ background:{tint}; color:#3e7bfa; }}
    QMenu {{ background:{card}; border:1px solid {line}; padding:5px; }}
    QMenu::item {{ padding:8px 24px 8px 14px; border-radius:5px; }}
    QMenu::item:selected {{ background:{tint}; }}
    QMenu::item:disabled {{ color:{muted}; }}
    QMenu::separator {{ height:1px; background:{line}; margin:4px 8px; }}
    QToolTip {{ background:{card}; color:{text}; border:1px solid {line}; }}
    """

def title(text, name="Title"):
    label = QLabel(text)
    label.setObjectName(name)
    label.setTextFormat(Qt.TextFormat.PlainText)
    return label

def button(text, callback, role=""):
    b = QPushButton(text)
    if role:
        b.setObjectName(role)
    b.setCursor(Qt.CursorShape.PointingHandCursor)
    b.clicked.connect(lambda checked=False: callback())
    return b

class Tasks(QObject):
    """Poll futures on the Qt thread. Workers never access widgets."""
    def __init__(self, parent, workers=2):
        super().__init__(parent)
        self.pool=ThreadPoolExecutor(max_workers=workers)
        self.pending=[]
        self.timer=QTimer(self)
        self.timer.setInterval(75)
        self.timer.timeout.connect(self.poll)
        self.timer.start()

    def submit(self, fn, done, error=None):
        f=self.pool.submit(fn)
        self.pending.append((f,done,error))
        return f

    def poll(self):
        ready=[x for x in self.pending if x[0].done()]
        self.pending=[x for x in self.pending if x not in ready]
        for f,done,error in ready:
            if f.cancelled():
                continue
            try:
                value=f.result()
            except Exception as e:
                if error:
                    error(str(e))
            else:
                done(value)

    def close(self):
        self.timer.stop()
        self.pending.clear()
        self.pool.shutdown(wait=False,cancel_futures=True)

def decode_image(path, width, height, crop=False):
    """Bound preview size; respect EXIF rotation. Returns QImage, never QPixmap."""
    from .gallery_model import is_link
    try:
        if is_link(path):
            return QImage()
        with Image.open(path) as src:
            src.draft("RGB",(width,height))
            image=ImageOps.exif_transpose(src).convert("RGB")
            if crop:
                image=ImageOps.fit(image,(width,height),Image.Resampling.LANCZOS)
                return rounded_image(image)
            else:
                image.thumbnail((width,height),Image.Resampling.LANCZOS)
            w,h=image.size
            raw=image.tobytes()
            return QImage(raw,w,h,w*3,QImage.Format.Format_RGB888).copy()
    except (OSError,ValueError,Image.DecompressionBombError):
        return QImage()


def rounded_image(image):
    """Antialiased transparent corners for square gallery thumbnails only."""
    image=image.convert("RGBA")
    w,h=image.size
    radius=max(3,min(12,round(min(w,h)*0.085)))
    mask=Image.new("L",(w*3,h*3))
    ImageDraw.Draw(mask).rounded_rectangle((0,0,w*3-1,h*3-1),radius=radius*3,fill=255)
    image.putalpha(mask.resize((w,h),Image.Resampling.LANCZOS))
    return QImage(image.tobytes(),w,h,w*4,QImage.Format.Format_RGBA8888).copy()


def nav_icon(glyph,color):
    """Coloured Android-like icon chips, independent of OS emoji colour support."""
    pix=QPixmap(64,64)
    pix.fill(Qt.GlobalColor.transparent)
    p=QPainter(pix)
    try:
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(QColor(color))
        p.drawRoundedRect(QRectF(2,2,60,60),15,15)
        p.setPen(QColor("#ffffff"))
        f=QFont("Segoe UI Emoji")
        f.setPixelSize(34)
        p.setFont(f)
        p.drawText(QRectF(0,0,64,64),Qt.AlignmentFlag.AlignCenter,glyph)
    finally:
        p.end()
    return QIcon(pix)
