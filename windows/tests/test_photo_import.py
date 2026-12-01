"""Import tests: use the real local inventory and lock, without contacting any NAS."""
import importlib
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0,os.path.dirname(os.path.dirname(__file__)))
from photosync.photo_import import import_album,import_media,create_album
from photosync.import_history import FILENAME, read_imports
from photosync.gallery_model import scan_library, select_media, albums, date_group
from photosync.localfs import LocalFS
from photosync.engine import plan
from photosync.state import State


class ImportTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.base=Path(self.temp.name)
        env=patch.dict(os.environ,{"LOCALAPPDATA":str(self.base/"appdata")})
        env.start()
        self.addCleanup(env.stop)
        import cli
        self.cli=importlib.reload(cli)
        self.root=self.base/"photos"
        self.root.mkdir()
        cfg=self.cli.load_config()
        cfg.update(local_folder=str(self.root))
        self.cli.save_config(cfg)

    def source(self,folder,name,data):
        d=self.base/folder
        d.mkdir(exist_ok=True)
        p=d/name
        p.write_bytes(data)
        return p

    def test_copy_and_collision_never_replace_existing_file(self):
        a=self.source("a","photo.jpg",b"original")
        b=self.source("b","photo.jpg",b"different")
        os.utime(a,(1700000000,1700000000))
        result=import_media(self.cli,str(self.root),"",[a,b])
        self.assertEqual(result,(["DCIM/Camera/photo.jpg","DCIM/Camera/photo (2).jpg"],0,[]))
        first=self.root/"DCIM"/"Camera"/"photo.jpg"
        second=first.with_name("photo (2).jpg")
        self.assertEqual(first.read_bytes(),b"original")
        self.assertEqual(second.read_bytes(),b"different")
        self.assertEqual(first.stat().st_mtime_ns,a.stat().st_mtime_ns)
        self.assertEqual(a.read_bytes(),b"original")
        self.assertEqual(b.read_bytes(),b"different")
        self.assertEqual(import_media(self.cli,str(self.root),"",[a,b,first]),([],3,[]))
        db=State(str(self.base/"test.db"))
        try:
            local=LocalFS(str(self.root),db).scan()
            self.assertEqual(set(local),set(result[0]))
            actions=plan(local,{},{})
            self.assertEqual({(x.kind,x.path) for x in actions},{("upload",p) for p in result[0]})
        finally:
            db.close()

    def test_album_and_invalid_inputs(self):
        src=self.source("external","photo.png",b"image")
        note=self.source("external","note.txt",b"document")
        self.assertEqual(import_album("DCIM/Camera"),"DCIM/Camera")
        self.assertEqual(import_album("Other"),"Other")
        self.assertEqual(import_album("(Library root)"),"DCIM/Camera")
        with self.assertRaises(ValueError):
            import_album("Pictures/../Other")
        copied,skipped,errors=import_media(self.cli,str(self.root),"DCIM/Camera",[src,note])
        self.assertEqual(copied,["DCIM/Camera/photo.png"])
        self.assertEqual(skipped,0)
        self.assertEqual(len(errors),1)
        self.assertTrue(note.exists())
        self.assertFalse((self.root/"DCIM"/"Camera"/"note.txt").exists())

    def test_new_album_and_persistent_import_order(self):
        # Actual capture dates intentionally run opposite to import order.
        first=self.source("external","IMG_20250920.jpg",b"newer capture")
        second=self.source("external","IMG_20120615.jpg",b"older capture")
        result=import_media(self.cli,str(self.root),"",[first])
        self.assertEqual(result,(["DCIM/Camera/IMG_20250920.jpg"],0,[]))
        folder=create_album(self.cli,str(self.root),"Holiday")
        self.assertEqual(folder,"Pictures/Holiday")
        folders=set()
        existing=scan_library(str(self.root),album_dirs=folders)
        self.assertIn((folder,[]),albums(existing,folders))
        result=import_media(self.cli,str(self.root),folder,[second])
        self.assertEqual(result,(["Pictures/Holiday/IMG_20120615.jpg"],0,[]))
        synced=self.root/"DCIM"/"Camera"/"IMG_20261010.jpg"
        synced.write_bytes(b"from phone, not imported on this PC")
        history=os.path.join(self.cli.APP_DIR,FILENAME)
        # Re-read persisted history independently, as on restart.
        def scan():
            return scan_library(str(self.root),import_records=read_imports(history,str(self.root)))
        items=scan()
        self.assertEqual([x.name for x in select_media(items,"Imported")],[second.name,first.name])
        self.assertEqual([x.name for x in select_media(items)],[synced.name,first.name,second.name])
        self.assertEqual(date_group(select_media(items,"Imported")[0],"Year"),"2012")
        self.assertEqual(len(select_media(items,"Imported",query="holiday")),1)
        self.assertEqual(import_media(self.cli,str(self.root),folder,[second]),([],1,[]))
        self.assertEqual([x.name for x in select_media(scan(),"Imported")],[second.name,first.name])
        (self.root/folder/second.name).unlink()
        self.assertEqual([x.name for x in select_media(scan(),"Imported")],[first.name])
        self.assertFalse((self.root/"Pictures"/"Imported").exists())
        self.assertTrue(first.exists())
        self.assertTrue(second.exists())
        with self.assertRaises(ValueError):
            create_album(self.cli,str(self.root),"../bad")
        with self.assertRaises(ValueError):
            create_album(self.cli,str(self.root),"Locked")

    def test_lock_and_failed_copy(self):
        src=self.source("external","photo.jpg",b"image")
        with self.cli.Lock():
            with self.assertRaisesRegex(OSError,"Synchronization is running"):
                import_media(self.cli,str(self.root),"",[src])
        with patch("photosync.photo_import.os.fsync",side_effect=OSError("interrupted copy")):
            copied,skipped,errors=import_media(self.cli,str(self.root),"",[src])
        self.assertEqual(copied,[])
        self.assertEqual(skipped,0)
        self.assertEqual(len(errors),1)
        self.assertTrue(src.exists())
        self.assertFalse(any(p.is_file() for p in self.root.rglob("*")))

    def test_hidden_album_rejected(self):
        src=self.source("external","photo.jpg",b"image")
        (self.root/"DCIM").mkdir()
        (self.root/"DCIM"/".nomedia").touch()
        copied,skipped,errors=import_media(self.cli,str(self.root),"",[src])
        self.assertEqual(copied,[])
        self.assertEqual(len(errors),1)
        self.assertFalse((self.root/"DCIM"/"Camera").exists())


if __name__=="__main__":
    unittest.main(verbosity=2)
