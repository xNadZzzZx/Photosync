"""Model and headless Qt desktop smoke tests, with no remote sync or sign-in."""
import faulthandler
import importlib
import os
from pathlib import Path
import sys
import tempfile
import time
import threading
import unittest
from unittest.mock import patch

faulthandler.enable()
os.environ.setdefault("QT_QPA_PLATFORM","offscreen")
sys.path.insert(0,os.path.dirname(os.path.dirname(__file__)))
from PySide6.QtWidgets import QApplication,QPushButton
from PySide6.QtGui import QPainter,QPdfWriter,QWheelEvent,QDragEnterEvent,QDropEvent,QContextMenuEvent
from PySide6.QtCore import Qt,QPoint,QPointF,QMimeData,QUrl
from PySide6.QtTest import QTest
from PIL import Image
from photosync.file_browser_model import scan_files,filter_files
from photosync.file_delete import move_to_trash,move_many_to_trash
from photosync.localfs import LocalFS, hash_file
from photosync.engine import Entry, Action, plan
from photosync.state import State
from photosync.desktop_settings import suggested_data_dir,validate_storage
from photosync.qt_desktop import Window, deletion_confirmation
from photosync.deletion_review import deletion_review, preview_action
from photosync.qt_gallery import Viewer, MediaTile, export_mime
from photosync.qt_common import decode_image, stylesheet
from photosync.qt_media_details import MediaDetailsDialog
from photosync.gallery_model import scan_library
from photosync.photo_actions import trash_photo

class DesktopTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.app=QApplication.instance() or QApplication([])
        cls.app.setStyle("Fusion")
        cls.app.setQuitOnLastWindowClosed(False)

    def wait_for(self,condition):
        deadline=time.monotonic()+10
        while not condition() and time.monotonic()<deadline:
            self.app.processEvents()
            time.sleep(.025)
        self.assertTrue(condition())

    def test_z_deletion_confirmation_requires_acknowledgment(self):
        actions=[Action("delete_local","DCIM/a.jpg"), Action("delete_local","DCIM/b.jpg"),
                 Action("delete_remote","Pictures/c.jpg")]
        review=deletion_review("NAS","nas","exact-token",actions,502)
        self.assertEqual((review.local_count,review.remote_count),(2,1))
        self.assertEqual(review.target,"Synology NAS")
        self.assertEqual(review.token,"exact-token")
        self.assertIn("REMOVE FROM WINDOWS (2)",review.paths)
        self.assertIn("REMOVE FROM SYNOLOGY NAS (1)",review.paths)
        self.assertIn("Synology NAS",preview_action(actions[0],review.target))
        self.app.setStyleSheet(stylesheet(True))
        box,confirm,ack=deletion_confirmation(None,review)
        box.show()
        self.app.processEvents()
        try:
            self.assertIn("3 file deletions",box.text())
            self.assertIn("Remove from this Windows PC: 2 files",box.informativeText())
            self.assertIn("Remove from Synology NAS: 1 files",box.informativeText())
            self.assertFalse(confirm.isEnabled())
            self.assertTrue(ack.isVisible())
            QTest.mouseClick(ack,Qt.MouseButton.LeftButton,pos=QPoint(12,ack.height()//2))
            self.assertTrue(ack.isChecked())
            self.assertTrue(confirm.isEnabled())
            QTest.mouseClick(ack,Qt.MouseButton.LeftButton,pos=QPoint(12,ack.height()//2))
            self.assertFalse(confirm.isEnabled())
            self.assertIsNot(box.defaultButton(),confirm)
        finally:
            box.close()
            box.deleteLater()

    def test_desktop_and_file_browser(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ,{"LOCALAPPDATA":str(Path(tmp)/"appdata")}):
            import cli
            importlib.reload(cli)
            photos=Path(tmp)/"photos"
            files=Path(tmp)/"files"
            (photos/"DCIM"/"Camera").mkdir(parents=True)
            (files/"Documents"/"Projects").mkdir(parents=True)
            (files/"Cars").mkdir()
            Image.new("RGB",(240,160),"blue").save(photos/"DCIM"/"Camera"/"phone.jpg")
            (files/"Documents"/"Projects"/"note.txt").write_text("Hello from the phone",encoding="utf-8")
            (files/"Cars"/"expenses.csv").write_text("Item,Cost\nFuel,12",encoding="utf-8")
            print("  Qt smoke test: create PDF",flush=True)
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
            print("  Qt smoke test: construct main window",flush=True)
            window=Window(cli,self.app)
            window.show()
            try:
                with patch.object(cli, "background_pid", return_value=None), patch.object(cli, "make_nas") as nas:
                    nas.return_value.inventory.return_value=[]
                    window.verify_everything()
                    self.wait_for(lambda:not window.busy)
                    self.assertIn("Missing on NAS · DCIM/Camera/phone.jpg",window.log_view.toPlainText())
                    self.assertIn("Missing on NAS · Documents/Projects/note.txt",window.log_view.toPlainText())
                    self.assertEqual(nas.return_value.logout.call_count,2)
                    window.review_duplicates()
                    self.wait_for(lambda:not window.busy)
                    self.assertIn("0 exact duplicate groups",window.log_view.toPlainText())
                    self.assertFalse(window.fields["migration_mode"].isChecked())
                    window.fields["migration_mode"].setChecked(True)
                    self.assertTrue(window.collect()[0]["migration_mode"])
                self.wait_for(lambda:len(window.gallery.items)==1)
                self.assertEqual(window.gallery.items[0].relative,"DCIM/Camera/phone.jpg")
                self.assertFalse(window.nav["Pictures"].icon().isNull())
                image=decode_image(str(photos/"DCIM"/"Camera"/"phone.jpg"),96,96,True)
                self.assertFalse(image.isNull())
                self.assertEqual(image.pixelColor(0,0).alpha(),0)
                self.assertEqual(image.pixelColor(48,48).alpha(),255)
                media=window.gallery.items[0]
                mime=export_mime(media.path)
                self.assertEqual(mime.urls()[0].toLocalFile().replace("\\","/"),media.path.replace("\\","/"))
                self.assertEqual(bytes(mime.data('application/x-qt-windows-mime;value="Preferred DropEffect"')),b"\x01\x00\x00\x00")
                tile=next(x for x in window.gallery.content.findChildren(MediaTile) if x.item==media)
                with patch.object(window.gallery,"export_photo") as drag:
                    # A click alone must not trigger an export.
                    QTest.mousePress(tile,Qt.MouseButton.LeftButton,pos=QPoint(10,10))
                    from PySide6.QtGui import QMouseEvent
                    from PySide6.QtCore import QEvent
                    move=QMouseEvent(QEvent.Type.MouseMove,QPointF(55,55),Qt.MouseButton.NoButton,
                                     Qt.MouseButton.LeftButton,Qt.KeyboardModifier.NoModifier)
                    self.app.sendEvent(tile,move)
                    drag.assert_called_once()
                    self.assertEqual(drag.call_args.args[0],media)
                    tile.setDown(False)
                    QTest.mouseRelease(tile,Qt.MouseButton.LeftButton,pos=QPoint(55,55))

                self.assertFalse(window.windowIcon().isNull())
                window.navigate("Recently added")
                self.assertEqual(len(window.gallery.visible),1)
                self.assertFalse(window.gallery.sort.isEnabled())
                window.navigate("Pictures")
                self.wait_for(lambda:len(window.gallery.cache)>0)
                print("  Qt smoke test: context menus",flush=True)
                g=window.gallery
                item=g.items[0]
                tile=next(b for b in g.content.findChildren(QPushButton) if b.toolTip()==item.relative)
                with patch.object(g,"show_context_menu") as show:
                    event=QContextMenuEvent(QContextMenuEvent.Reason.Mouse,QPoint(5,5),tile.mapToGlobal(QPoint(5,5)))
                    self.app.sendEvent(tile,event)
                    show.assert_called_once()
                    self.assertEqual(show.call_args.args[1],item)
                    show.reset_mock()
                    event=QContextMenuEvent(QContextMenuEvent.Reason.Mouse,QPoint(5,5),g.content.mapToGlobal(QPoint(5,5)))
                    self.app.sendEvent(g.content,event)
                    show.assert_called_once()
                    self.assertIsNone(show.call_args.args[1])
                menu=g.context_menu(item)
                actions={a.text():a for a in menu.actions() if not a.isSeparator()}
                self.assertIn("Delete to recycle bin…",actions)
                with patch("photosync.qt_gallery.show_media_details") as show:
                    actions["Details"].trigger()
                    show.assert_called_once_with(g,g.source,item)
                details=MediaDetailsDialog(g,g.source,item)
                details.show()
                try:
                    self.wait_for(lambda:details.copy.isEnabled())
                    self.assertIn("Resolution:",details.body.toPlainText())
                    self.assertIn("Date taken (EXIF):",details.body.toPlainText())
                finally:
                    details.reject()
                    details.deleteLater()
                actions["Add to favourites"].trigger()
                self.assertIn(item.relative,g.favourites)
                menu.deleteLater()
                menu=g.context_menu()
                self.assertIn("New album…",[a.text() for a in menu.actions()])
                menu.deleteLater()
                menu=g.context_menu(album="DCIM/Camera")
                self.assertIn("Import into this album…",[a.text() for a in menu.actions()])
                menu.deleteLater()
                print("  Qt smoke test: open viewer",flush=True)
                viewer=Viewer(window.gallery,window.gallery.items,0)
                viewer.show()
                try:
                    self.wait_for(lambda:viewer.image_data is not None)
                    self.assertFalse(viewer.image_data.isNull())
                    base=viewer.image.transform().m11()
                    viewer.zoom_in.click()
                    self.assertGreater(viewer.image.transform().m11(),base)
                    event=QWheelEvent(QPointF(100,100),QPointF(100,100),QPoint(),QPoint(0,120),
                        Qt.MouseButton.NoButton,Qt.KeyboardModifier.NoModifier,Qt.ScrollPhase.NoScrollPhase,False)
                    old=viewer.image.transform().m11()
                    viewer.image.wheelEvent(event)
                    self.assertGreater(viewer.image.transform().m11(),old)
                    viewer.image.fit_photo()
                    self.assertAlmostEqual(viewer.image.transform().m11(),base,places=2)
                finally:
                    viewer.reject()
                    viewer.deleteLater()
                print("  Qt smoke test: drop a photo into the gallery",flush=True)
                source=Path(tmp)/"external.jpg"
                Image.new("RGB",(320,200),"red").save(source)
                mime=QMimeData()
                mime.setUrls([QUrl.fromLocalFile(str(source))])
                actions=Qt.DropAction.CopyAction|Qt.DropAction.MoveAction
                enter=QDragEnterEvent(QPoint(10,10),actions,mime,Qt.MouseButton.LeftButton,Qt.KeyboardModifier.NoModifier)
                self.app.sendEvent(window.gallery.content,enter)
                self.assertTrue(enter.isAccepted())
                self.assertEqual(enter.dropAction(),Qt.DropAction.CopyAction)
                drop=QDropEvent(QPointF(10,10),actions,mime,Qt.MouseButton.LeftButton,Qt.KeyboardModifier.NoModifier)
                self.app.sendEvent(window.gallery.content,drop)
                self.assertTrue(drop.isAccepted())
                self.assertEqual(drop.dropAction(),Qt.DropAction.CopyAction)
                self.wait_for(lambda:not window.busy and len(window.gallery.items)==2)
                self.assertEqual((photos/"DCIM"/"Camera"/"external.jpg").read_bytes(),source.read_bytes())
                window.navigate("Imported")
                self.assertEqual([x.name for x in window.gallery.visible],["external.jpg"])
                self.assertFalse(window.gallery.sort.isEnabled())
                window.navigate("Albums")
                window.gallery.make_album("Holiday",{"color":"#3E63DD","emoji":"🏖️","cover":""})
                self.wait_for(lambda:not window.busy and window.gallery.album=="DCIM/Holiday" and window.gallery.scan is None)
                self.assertTrue((photos/"DCIM"/"Holiday").is_dir())
                self.assertEqual(window.gallery.destination_album(),"DCIM/Holiday")
                self.assertEqual(window.gallery.album_styles["DCIM/Holiday"]["color"],"#3E63DD")
                source2=Path(tmp)/"IMG_20100101.jpg"
                Image.new("RGB",(320,200),"green").save(source2)
                mime2=QMimeData()
                mime2.setUrls([QUrl.fromLocalFile(str(source2))])
                enter2=QDragEnterEvent(QPoint(10,10),actions,mime2,Qt.MouseButton.LeftButton,Qt.KeyboardModifier.NoModifier)
                self.app.sendEvent(window.gallery.content,enter2)
                self.assertTrue(enter2.isAccepted())
                drop2=QDropEvent(QPointF(10,10),actions,mime2,Qt.MouseButton.LeftButton,Qt.KeyboardModifier.NoModifier)
                self.app.sendEvent(window.gallery.content,drop2)
                self.assertTrue(drop2.isAccepted())
                self.wait_for(lambda:not window.busy and len(window.gallery.items)==3)
                self.assertEqual((photos/"DCIM"/"Holiday"/source2.name).read_bytes(),source2.read_bytes())
                self.assertEqual([x.name for x in window.gallery.visible],[source2.name])
                window.gallery.use_as_cover(window.gallery.visible[0])
                self.wait_for(lambda:not window.busy and window.gallery.album_styles["DCIM/Holiday"]["cover"]==source2.name)
                window.navigate("Albums")
                self.wait_for(lambda:window.gallery.scan is None)
                tile=next(x for x in window.gallery.content.findChildren(QPushButton) if x.toolTip()=="DCIM/Holiday")
                self.assertIn("#3E63DD",tile.styleSheet())
                window.navigate("Imported")
                self.assertEqual([x.name for x in window.gallery.visible],[source2.name,"external.jpg"])
                self.assertEqual(window.gallery.destination_album(),"DCIM/Camera")
                self.assertFalse((photos/"Pictures"/"Imported").exists())
                print("  Qt smoke test: FoneSync selection and preview",flush=True)
                window.navigate("FoneSync")
                self.wait_for(lambda:window.files.model.rowCount()==3)
                f=window.files
                self.assertEqual([f.folder.itemData(i) for i in range(f.folder.count())],["","Cars","Documents"])
                f.folder_selected(f.folder.findData("Documents"))
                self.assertEqual(f.folder_path,"Documents")
                self.assertEqual(f.model.rowCount(),2)
                self.assertGreaterEqual(f.folder.findData("Documents/Projects"),0)
                f.folder_selected(f.folder.findData("Documents/Projects"))
                self.assertEqual(f.model.rowCount(),1)
                f.folder_parent()
                f.folder_parent()
                f.table.selectAll()
                self.assertEqual(len(f.selected_entries()),3)
                self.assertEqual(f.delete_button.text(),"Delete (3)")
                # Right-click a selected row without collapsing the bulk selection.
                pos=f.table.visualRect(f.model.index(0,0)).center()
                self.assertEqual(len(f.context_entries(pos)),3)
                bulk=f.context_menu(f.selected_entries())
                actions={a.text():a for a in bulk.actions() if not a.isSeparator()}
                self.assertNotIn("Open file",actions)
                self.assertIn("Delete (3) to recycle bin…",actions)
                actions["Copy full paths"].trigger()
                self.assertEqual(set(self.app.clipboard().text().splitlines()),
                                 {x.path for x in f.selected_entries()})
                actions["Copy files (3)"].trigger()
                self.assertEqual({os.path.normcase(os.path.normpath(url.toLocalFile())) for url in self.app.clipboard().mimeData().urls()},
                                 {os.path.normcase(os.path.normpath(x.path)) for x in f.selected_entries()})
                self.app.clipboard().clear()
                with patch.object(f,"delete_selected") as delete:
                    actions["Delete (3) to recycle bin…"].trigger()
                    self.assertEqual(len(delete.call_args.args[0]),3)
                    self.assertEqual(delete.call_args.args[1],str(files))
                bulk.deleteLater()
                with patch.object(f,"context_menu") as make_menu:
                    event=QContextMenuEvent(QContextMenuEvent.Reason.Mouse,pos,f.table.viewport().mapToGlobal(pos))
                    self.app.sendEvent(f.table.viewport(),event)
                    make_menu.assert_called_once()
                    self.assertEqual(len(make_menu.call_args.args[0]),3)
                f.table.clearSelection()
                self.assertEqual(len(f.context_entries(pos)),1)
                one=f.context_menu(f.selected_entries())
                self.assertIn("Open file",[a.text() for a in one.actions()])
                one.deleteLater()
                f.table.clearSelection()
                self.assertFalse(f.delete_button.isEnabled())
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
                print("  Qt smoke test: settings navigation",flush=True)
                window.navigate("Settings")
                gate=threading.Event()
                try:
                    window.work("Testing active task",lambda:gate.wait(5))
                    self.assertTrue(window.settings_tabs.isEnabled())
                    tabs=window.settings_tabs.tabBar()
                    QTest.mouseClick(tabs,Qt.MouseButton.LeftButton,pos=tabs.tabRect(1).center())
                    self.assertEqual(window.settings_tabs.currentIndex(),1)
                    QTest.mouseClick(tabs,Qt.MouseButton.LeftButton,pos=tabs.tabRect(2).center())
                    self.assertEqual(window.settings_tabs.currentIndex(),2)
                    self.assertFalse(window.fields["nas_folder"].isEnabled())
                finally:
                    gate.set()
                    self.wait_for(lambda:not window.busy)
                self.assertTrue(window.fields["nas_folder"].isEnabled())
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
                self.wait_for(lambda:"1 pending" in window.health_summary.text())
                window.show_health()
                self.assertIn("damaged.jpg",window.log_view.toPlainText())
                self.assertIn("Last success",window.log_view.toPlainText())

            finally:
                window.close()
                self.app.processEvents()
            self.assertTrue((photos/"DCIM"/"Camera"/"phone.jpg").is_file())
            self.assertTrue((files/"Documents"/"Projects"/"note.txt").is_file())

    def test_photo_recovery_keeps_sync_history(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ,{"LOCALAPPDATA":str(Path(tmp)/"appdata")}):
            import cli
            importlib.reload(cli)
            photos=Path(tmp)/"photos"
            (photos/"DCIM"/"Camera").mkdir(parents=True)
            file=photos/"DCIM"/"Camera"/"photo.jpg"
            file.write_bytes(b"photo bytes")
            cfg=cli.load_config()
            cfg.update(local_folder=str(photos))
            cli.save_config(cfg)
            db=State(os.path.join(cli.APP_DIR,"state-sha256.db"))
            try:
                sha,md5=hash_file(str(file))
                ts=db.target("nas")
                ts.set("DCIM/Camera/photo.jpg",sha,md5)
                ts.commit()
                item=scan_library(str(photos))[0]
                with cli.Lock():
                    with self.assertRaises(OSError):
                        trash_photo(cli,str(photos),item)
                file.write_bytes(b"changed")
                with self.assertRaises(OSError):
                    trash_photo(cli,str(photos),item)
                file.write_bytes(b"photo bytes")
                item=scan_library(str(photos))[0]
                target=Path(trash_photo(cli,str(photos),item))
                self.assertFalse(file.exists())
                self.assertEqual(target.read_bytes(),b"photo bytes")
                self.assertEqual(scan_library(str(photos)),[])
                self.assertEqual(LocalFS(str(photos),db).scan(),{})
                self.assertEqual(ts.all()["DCIM/Camera/photo.jpg"],sha)
            finally:
                db.close()

    def test_bulk_delete_preflights_every_file(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ,{"LOCALAPPDATA":str(Path(tmp)/"appdata")}):
            import cli
            importlib.reload(cli)
            root=Path(tmp)/"files"
            root.mkdir()
            a,b=root/"a.txt",root/"b.txt"
            a.write_text("a")
            b.write_text("b")
            cfg=cli.load_config()
            cfg.update(files_enabled=True,files_local_folder=str(root))
            cli.save_config(cfg)
            entries=scan_files(str(root))
            b.write_text("changed")
            with self.assertRaises(OSError):
                move_many_to_trash(cli,str(root),entries)
            self.assertTrue(a.exists())
            self.assertTrue(b.exists())
            moved,errors=move_many_to_trash(cli,str(root),scan_files(str(root)))
            self.assertEqual(len(moved),2)
            self.assertFalse(errors)
            self.assertEqual(Path(moved["a.txt"]).read_text(),"a")
            self.assertEqual(Path(moved["b.txt"]).read_text(),"changed")
            self.assertFalse(a.exists())
            self.assertFalse(b.exists())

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
