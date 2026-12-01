"""Album styles converge without touching media or synchronization history."""
from contextlib import contextmanager
from copy import deepcopy
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0,os.path.dirname(os.path.dirname(__file__)))
from photosync.album_styles import (EMPTY, FILENAME, read_styles, edit_style,
                                    sync_styles, validate_record, winners)
from photosync.photo_import import create_album
from photosync.gallery_model import scan_library


class Device:
    def __init__(self, base, identity):
        self.APP_DIR = str(base / "appdata")
        Path(self.APP_DIR).mkdir(parents=True)
        self.root = base / "photos"
        self.root.mkdir()
        (self.root / "Pictures" / "Holiday").mkdir(parents=True)
        self.CONFIG = str(base / "config.json")
        Path(self.CONFIG).touch()
        self.id = identity
        self.cfg = {"local_folder": str(self.root), "nas_folder": "/PhotoSync",
                    "nas_quickconnect_id": "nas", "nas_lan_url": "", "nas_user": "photos"}

    def activity_identity(self):
        return self.id

    def load_config(self):
        return dict(self.cfg)

    @contextmanager
    def Lock(self):
        yield True

    def atomic_json(self, path, data):
        Path(path).write_text(json.dumps(data),encoding="utf-8")


class Remote:
    def __init__(self):
        self.records = {}
        self.writes = 0

    def read_album_style_records(self):
        return deepcopy(self.records)

    def write_album_style_record(self, record):
        self.records[record["id"]] = validate_record(deepcopy(record), record["id"])
        self.writes += 1


class AlbumStyleTest(unittest.TestCase):
    def test_create_and_sync_appearance_between_devices(self):
        with tempfile.TemporaryDirectory() as tmp:
            a = Device(Path(tmp)/"pc","1"*32)
            b = Device(Path(tmp)/"phone","2"*32)
            remote = Remote()
            folder = "Pictures/Holiday"
            # Same schema on Windows and Android. A cover stores a filename,
            # never a Windows drive or Android absolute path.
            value = {"color":"#3e63dd","emoji":"🏖️","cover":"beach.jpg"}
            photo = a.root / folder / "beach.jpg"
            photo.write_bytes(b"photo bytes")
            with patch("photosync.album_styles.time.time_ns",return_value=1700000000000000000):
                edit_style(a,str(a.root),folder,value)
                sync_styles(a,a.cfg,remote)
                sync_styles(b,b.cfg,remote)
                self.assertEqual(read_styles(b,b.cfg)[folder]["color"],"#3E63DD")
                self.assertEqual(read_styles(b,b.cfg)[folder]["cover"],"beach.jpg")
                self.assertEqual(read_styles(b,b.cfg)[folder]["emoji"],"🏖️")
                edit_style(b,str(b.root),folder,{"color":"#E5484D","emoji":"❤️","cover":""})
                sync_styles(b,b.cfg,remote)
                sync_styles(a,a.cfg,remote)
                self.assertEqual(read_styles(a,a.cfg)[folder]["color"],"#E5484D")
                edit_style(a,str(a.root),folder,EMPTY)
                sync_styles(a,a.cfg,remote)
                sync_styles(b,b.cfg,remote)
                self.assertTrue(all(not read_styles(b,b.cfg)[folder][k] for k in EMPTY))
            writes=remote.writes
            sync_styles(a,a.cfg,remote)
            sync_styles(b,b.cfg,remote)
            self.assertEqual(remote.writes,writes)
            self.assertEqual(photo.read_bytes(),b"photo bytes")
            self.assertEqual([x.relative for x in scan_library(str(a.root))],[folder+"/beach.jpg"])
            self.assertFalse((a.root/FILENAME).exists())

    def test_styled_new_album_and_validation(self):
        with tempfile.TemporaryDirectory() as tmp:
            a=Device(Path(tmp)/"pc","3"*32)
            album=create_album(a,str(a.root),"Family",{"color":"#30A46C","emoji":"👨‍👩‍👧","cover":""})
            self.assertEqual(album,"Pictures/Family")
            self.assertTrue((a.root/album).is_dir())
            self.assertEqual(read_styles(a,a.cfg)[album]["emoji"],"👨‍👩‍👧")
            for path in ("../escape","Pictures/Locked","Pictures/.hidden"):
                with self.assertRaises(ValueError):
                    edit_style(a,str(a.root),path,EMPTY)
            with self.assertRaises(ValueError):
                edit_style(a,str(a.root),album,{"cover":"../secret.jpg"})
            with self.assertRaises(ValueError):
                edit_style(a,str(a.root),album,{"color":"red; border:0"})
            (a.root/album/".nomedia").touch()
            with self.assertRaises(OSError):
                edit_style(a,str(a.root),album,EMPTY)

    def test_tied_revision_and_endpoint_scope(self):
        with tempfile.TemporaryDirectory() as tmp:
            a=Device(Path(tmp)/"pc","1"*32)
            r=Remote()
            path="Pictures/Holiday"
            for identity,color in (("2"*32,"#0090FF"),("3"*32,"#FFC53D")):
                r.write_album_style_record({"v":1,"id":identity,"styles":{path:{
                    "rev":1700000000000,"color":color,"emoji":"","cover":""}}})
            self.assertEqual(winners(r.records)[path]["color"],"#FFC53D")
            sync_styles(a,a.cfg,r)
            self.assertEqual(read_styles(a,a.cfg)[path]["color"],"#FFC53D")
            a.cfg["nas_folder"]="/DifferentLibrary"
            self.assertEqual(read_styles(a,a.cfg),{})

if __name__=="__main__":
    unittest.main(verbosity=2)
