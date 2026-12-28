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
from photosync.file_delete import move_to_trash
from photosync.localfs import LocalFS, hash_file
from photosync.engine import Action, Entry, plan
from photosync.state import State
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
                with patch.object(cli, "background_pid", return_value=None), patch.object(cli, "make_nas") as nas:
                    nas.return_value.inventory.return_value=[]
                    window.verify_everything()
                    self.wait_for(lambda:not window.busy)
                    self.assertIn("Missing on NAS · DCIM/Camera/phone.jpg",window.log_view.toPlainText())
                    self.assertIn("Missing on NAS · Documents/note.txt",window.log_view.toPlainText())
                    self.assertEqual(nas.return_value.logout.call_count,2)
                    window.review_duplicates()
                    self.wait_for(lambda:not window.busy)
                    self.assertIn("0 exact duplicate groups",window.log_view.toPlainText())
                    self.assertFalse(window.fields["migration_mode"].isChecked())
                    window.fields["migration_mode"].setChecked(True)
                    self.assertTrue(window.collect()[0]["migration_mode"])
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
                # A displayed PDF must not keep the original file locked on Windows.
                original=files/"Documents"/"report.pdf"
                moved=original.with_name("temporary.pdf")
                original.rename(moved)
                moved.rename(original)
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
                from photosync.progress import Progress, FILE
                p=Progress([("NAS","nas",None),("FoneSync (NAS)","nasfiles",None)],
                    lambda data:cli.atomic_json(os.path.join(cli.APP_DIR,FILE),data))
                p.plan("nas",{"photo.jpg":Entry("p",size=100)}, {}, [])
                p.finish_target("nas","complete")
                action=Action("download","note.txt")
                p.plan("nasfiles",{}, {"note.txt":Entry("n",size=200)},[action])
                p.event("nasfiles","downloaded",action,200)
                p.event("nasfiles","done",action)
                p.finish_target("nasfiles","complete")
                p.finish()
                window.refresh_progress()
                count,bar,detail=window.progress_groups["FoneSync"]
                self.assertIn("1 / 1",count.text())
                self.assertIn("200 B",detail.text())
                self.assertEqual(bar.value(),100)
                cli.atomic_json(os.path.join(cli.APP_DIR,"sync-health.json"),
                                {"time":1234567,"targets":{"nas":{"label":"NAS","status":"complete","success":1234567}},
                                 "issues":["PhotoSync · DCIM/damaged.jpg · Unreadable or unsupported media"],
                                 "libraries":["PhotoSync"],"total":3,"pending":1,"message":"Review media"})
                window.refresh_status()
                self.assertIn("1 pending",window.health_summary.text())
                window.show_health()
                self.assertIn("damaged.jpg",window.log_view.toPlainText())
                self.assertIn("Last success",window.log_view.toPlainText())

            finally:
                window.close()
                self.app.processEvents()
            self.assertTrue((photos/"DCIM"/"Camera"/"phone.jpg").is_file())
            self.assertTrue((files/"Documents"/"note.txt").is_file())

    def test_fonesync_trash_preserves_history_and_excludes_recovery_copy(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ,{"LOCALAPPDATA":str(Path(tmp)/"appdata")}):
            import cli
            importlib.reload(cli)
            files=Path(tmp)/"files"
            (files/"Documents").mkdir(parents=True)
            p=files/"Documents"/"note.txt"
            p.write_text("Keep a recoverable copy",encoding="utf-8")
            cfg=cli.load_config()
            cfg.update(files_enabled=True,files_local_folder=str(files))
            cli.save_config(cfg)
            db=State(os.path.join(cli.APP_DIR,"state-fonesync.db"))
            try:
                sha,md5=hash_file(str(p))
                state=db.target("nasfiles")
                state.set("Documents/note.txt",sha,md5)
                state.commit()
                selected=scan_files(str(files))[0]
                with cli.Lock():
                    with self.assertRaises(OSError):
                        move_to_trash(cli,str(files),selected)
                self.assertTrue(p.exists())
                p.write_text("Changed after selection",encoding="utf-8")
                with self.assertRaises(OSError):
                    move_to_trash(cli,str(files),selected)
                p.write_text("Keep a recoverable copy",encoding="utf-8")
                selected=scan_files(str(files))[0]
                recovery=Path(move_to_trash(cli,str(files),selected))
                self.assertFalse(p.exists())
                self.assertEqual(recovery.read_text(encoding="utf-8"),"Keep a recoverable copy")
                self.assertEqual(scan_files(str(files)),[])
                local=LocalFS(str(files),db).scan()
                self.assertEqual(local,{})
                self.assertEqual(state.all()["Documents/note.txt"],sha)
                actions=plan(local,{"Documents/note.txt":Entry(sha,md5=md5)},state.all(),state.md5s())
                self.assertEqual([(a.kind,a.path) for a in actions],[("delete_remote","Documents/note.txt")])
            finally:
                db.close()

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
