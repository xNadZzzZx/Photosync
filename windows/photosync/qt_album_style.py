"""Album appearance editor, matching Android's colour/emoji/picture options."""
from PySide6.QtGui import QColor,QIcon,QPixmap
from PySide6.QtWidgets import (QColorDialog,QComboBox,QDialog,QDialogButtonBox,
    QFormLayout,QHBoxLayout,QLabel,QLineEdit,QVBoxLayout,QWidget)
from .qt_common import button

COLORS = (("Red","#E5484D"),("Orange","#F76B15"),("Gold","#FFC53D"),
          ("Green","#30A46C"),("Teal","#12A594"),("Sky blue","#0090FF"),
          ("Blue","#3E63DD"),("Purple","#8E4EC6"),("Pink","#D6409F"),("Gray","#8D8D8D"))
EMOJIS = ("❤️","⭐","🏖️","✈️","🐶","🐱","👶","🎉","🎂","🏠","🚗","🍕","⚽","🎵",
          "📷","🌲","🏔️","💼","🎓","🎄","👨‍👩‍👧","💍","🛠️","📄")


class AlbumAppearanceDialog(QDialog):
    def __init__(self,parent,album="",initial=None,pictures=(),creating=False):
        super().__init__(parent)
        initial=initial or {}
        self.setWindowTitle("New album" if creating else "Album colour and icon")
        self.setMinimumWidth(420)
        layout=QVBoxLayout(self)
        form=QFormLayout()
        self.name=QLineEdit()
        self.name.setPlaceholderText("Album name (under DCIM)")
        if creating:
            form.addRow("Name",self.name)
        else:
            label=QLabel(album)
            label.setWordWrap(True)
            form.addRow("Album",label)
        self.colors=QComboBox()
        self.colors.addItem("Default colour","")
        for label,value in COLORS:
            self.add_color(label,value)
        current=initial.get("color","")
        if current and self.colors.findData(current)<0:
            self.add_color("Custom colour",current)
        self.colors.setCurrentIndex(max(0,self.colors.findData(current)))
        row=QWidget()
        rl=QHBoxLayout(row)
        rl.setContentsMargins(0,0,0,0)
        rl.addWidget(self.colors,1)
        rl.addWidget(button("Custom…",self.choose_color))
        form.addRow("Colour",row)
        self.emoji=QLineEdit(initial.get("emoji",""))
        self.emoji.setMaxLength(64)
        self.emoji.setPlaceholderText("Type your own emoji or symbol")
        icons=QComboBox()
        icons.addItem("Pick an icon…","")
        for emoji in EMOJIS:
            icons.addItem(emoji,emoji)
        icons.activated.connect(lambda _:self.emoji.setText(icons.currentData()))
        row2=QWidget()
        r2=QHBoxLayout(row2)
        r2.setContentsMargins(0,0,0,0)
        r2.addWidget(self.emoji,1)
        r2.addWidget(icons)
        form.addRow("Icon",row2)
        self.cover=QComboBox()
        self.cover.addItem("Default album cover","")
        # A long album must not create an enormous menu. Any other photo can
        # be chosen directly via its right-click menu.
        for filename in list(dict.fromkeys(pictures))[:300]:
            self.cover.addItem(filename,filename)
        current_cover=initial.get("cover","")
        if current_cover and self.cover.findData(current_cover)<0:
            self.cover.addItem(current_cover+" (current cover)",current_cover)
        self.cover.setCurrentIndex(max(0,self.cover.findData(current_cover)))
        if not creating:
            self.cover.setMaximumWidth(360)
            form.addRow("Cover picture",self.cover)
        layout.addLayout(form)
        note=QLabel("Album colours and icons sync through the photo NAS library. "
                    "A cover uses a picture already in that album; no additional photo copy is created.")
        note.setWordWrap(True)
        layout.addWidget(note)
        buttons=QDialogButtonBox(QDialogButtonBox.StandardButton.Ok|QDialogButtonBox.StandardButton.Cancel)
        buttons.button(QDialogButtonBox.StandardButton.Ok).setText("Create album" if creating else "Save")
        buttons.accepted.connect(self.accept)
        buttons.rejected.connect(self.reject)
        layout.addWidget(buttons)
        if creating:
            ok=buttons.button(QDialogButtonBox.StandardButton.Ok)
            ok.setEnabled(False)
            self.name.textChanged.connect(lambda text:ok.setEnabled(bool(text.strip())))

    def add_color(self,label,value):
        pix=QPixmap(20,20)
        pix.fill(QColor(value))
        self.colors.addItem(QIcon(pix),label,value)

    def choose_color(self):
        value=self.colors.currentData() or "#3E63DD"
        c=QColorDialog.getColor(QColor(value),self,"Choose album colour")
        if c.isValid():
            value=c.name().upper()
            if self.colors.findData(value)<0:
                self.add_color("Custom "+value,value)
            self.colors.setCurrentIndex(self.colors.findData(value))

    def appearance(self):
        return {"color":self.colors.currentData() or "", "emoji":self.emoji.text().strip(),
                "cover":self.cover.currentData() or ""}
