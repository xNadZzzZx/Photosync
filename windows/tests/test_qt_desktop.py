"""Model and headless Qt desktop smoke tests, with no remote sync or sign-in."""
import importlib
import os
from pathlib import Path
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

os.environ.setdefault("QT_QPA_PLATFORM","offscreen")
sys.path.insert(0,os.path.dirname(os.path.dirname(__file__)))
from PySide6.QtWidgets import QApplication
from PySide6.QtGui import QPainter,QPdfWriter
from PIL import Image
from photosync.file_browser_model import scan_files,filter_files
from photosync.desktop_settings import suggested_data_dir,validate_storage
from photosync.qt_desktop import Window
from photosync.qt_gallery import Viewer

class DesktopTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.app=QApplication.instance() or QApplication([])
        cls.app.setStyle("Fusion")

    def wait_for(self,condition):
        deadline=time.monotonic()+10
        while not condition() and time.monotonic()<deadline:
            self.app.processEvents()
            time.sleep(.025)
        self.assertTrue(condition())

    def test_desktop_and_file_browser(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ,{"LOCALAPPDATA":str(Path(tmp)/"appdata")}):
            import cli
            importlib.reload(cli)
            photos=Path(tmp)/"photos"
            files=Path(tmp)/"files"
            (photos/"DCIM"/"Camera").mkdir(parents=True)
            (files/"Documents").mkdir(parents=True)
            (files/"Cars").mkdir()
            Image.new("RGB",(240,160),"blue").save(photos/"DCIM"/"Camera"/"phone.jpg")
            (files/"Documents"/"note.txt").write_text("Hello from the phone",encoding="utf-8")
            (files/"Cars"/"expenses.csv").write_text("Item,Cost\nFuel,12",encoding="utf-8")
            writer=QPdfWriter(str(files/"Documents"/"report.pdf"))
            painter=QPainter(writer)
            painter.drawText(100,100,"A test PDF")
            painter.end()
            del painter,writer
            (files/"Documents"/".photosync-index.json").write_text("{}")
            entries=scan_files(str(files))
            self.assertEqual(len(entries),3)
            self.assertEqual(len(filter_files(entries,folder="Documents")),2)
            self.assertEqual(len(filter_files(entries,kind="PDF")),1)
            self.assertEqual(len(filter_files(entries,query="note")),1)
            cfg=cli.load_config()
            cfg.update(local_folder=str(photos),files_local_folder=str(files),files_enabled=True,
                       google_enabled=False,nas_enabled=True,nas_quickconnect_id="test",
                       nas_user="test",nas_folder="/PhotoSync",files_nas_folder="/FoneSync")
            cli.save_config(cfg)
            window=Window(cli,self.app)
            window.show()
            try:
                self.wait_for(lambda:len(window.gallery.items)==1)
                self.assertEqual(window.gallery.items[0].relative,"DCIM/Camera/phone.jpg")
                self.wait_for(lambda:len(window.gallery.cache)>0)
                viewer=Viewer(window.gallery,window.gallery.items,0)
                viewer.show()
                try:
                    self.wait_for(lambda:viewer.image_data is not None)
                    self.assertFalse(viewer.image_data.isNull())
                finally:
                    viewer.reject()
                    viewer.deleteLater()
                window.navigate("FoneSync")
                self.wait_for(lambda:window.files.model.rowCount()==3)
                window.files.select_kind("PDF")
                self.assertEqual(window.files.model.rowCount(),1)
                window.files.table.setCurrentIndex(window.files.model.index(0,0))
                self.wait_for(lambda:window.files.pdf.pageCount()==1)
                window.files.select_kind("All files")
                window.files.search.setText("note")
                self.assertEqual(window.files.model.rowCount(),1)
                window.files.table.setCurrentIndex(window.files.model.index(0,0))
                self.wait_for(lambda:"Hello from the phone" in window.files.preview_text.toPlainText())
                window.navigate("Settings")
                self.assertEqual(window.fields["nas_folder"].text(),"/PhotoSync")
                self.assertEqual(window.fields["files_local_folder"].text(),str(files))
                old_dark=window.dark
                window.toggle_theme()
                self.assertNotEqual(window.dark,old_dark)
                self.assertEqual(cli.load_config()["nas_folder"],"/PhotoSync")
            finally:
                window.close()
                self.app.processEvents()
            self.assertTrue((photos/"DCIM"/"Camera"/"phone.jpg").is_file())
            self.assertTrue((files/"Documents"/"note.txt").is_file())

    def test_data_directory_suggestion_and_preservation(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ,{"LOCALAPPDATA":str(Path(tmp)/"appdata")}):
            import cli
            importlib.reload(cli)
            other=Path(tmp)/"storage"
            other.mkdir()
            (other/"keep.txt").write_text("keep")
            self.assertEqual(suggested_data_dir(cli,str(other)),str(other/"PhotoSyncData"))
            cfg=cli.load_config()
            photos=Path(tmp)/"photos"
            photos.mkdir()
            cfg.update(local_folder=str(photos),files_enabled=False)
            cli.save_config(cfg)
            (Path(cli.APP_DIR)/"state-sha256.db").touch()
            with self.assertRaises(ValueError):
                suggested_data_dir(cli,str(other))
            modified=dict(cfg,local_folder=str(other))
            with self.assertRaises(ValueError):
                validate_storage(cli,modified,{"data_dir":cli.APP_DIR})
            self.assertEqual((other/"keep.txt").read_text(),"keep")

if __name__=="__main__":
    unittest.main(verbosity=2)
