"""Gallery catalogue and thumbnail tests; no sync or remote writes."""
import os
from datetime import datetime
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(__file__)))
from photosync.gallery_model import scan_library, select_media, albums, date_group
from photosync.gallery import thumbnail
from PIL import Image


class GalleryTest(unittest.TestCase):
    def test_shared_library_sections(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            files = ["DCIM/Camera/one.jpg", "Pictures/Camera/two.png", "DCIM/Camera/movie.mp4",
                     "Pictures/Screenshots/three.webp", "Locked/secret.jpg", "PhotoSync-Locked/secret.jpg",
                     ".hidden/a.jpg", "Private/.nomedia", "Private/secret.png", "Documents/file.pdf",
                     "Pictures/downloading.jpg.photosync-part", "#recycle/deleted.jpg"]
            for name in files:
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"media")
                os.utime(path, (1700000000, 1700000000))
            items = scan_library(folder)
            self.assertEqual(len(items), 4)
            self.assertEqual([x.name for x in select_media(items, "Videos")], ["movie.mp4"])
            self.assertEqual(len(select_media(items, query="camera")), 3)
            self.assertEqual(len(select_media(items, album="DCIM/Camera")), 2)
            self.assertEqual([x.name for x in select_media(items, "Favourites",
                favourites={"Pictures/Camera/two.png"})], ["two.png"])
            self.assertEqual(len(albums(items)), 3)
            self.assertEqual(len(select_media(items, "Recently added", now=items[0].date_added+1)), 4)
            self.assertEqual(len(select_media(items, "Recently added", now=max(x.date_added for x in items)+31*86400)), 0)
            self.assertEqual(len(select_media(items, sort="Name A-Z")), 4)
            self.assertEqual(date_group(items[0], "Year"), "2023")
            self.assertTrue((root / "Locked/secret.jpg").exists())
            self.assertEqual(len(list(root.rglob("*.jpg"))), 5)

    def test_capture_and_import_dates_are_independent(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder) / "photos"
            root.mkdir()
            db = str(Path(folder) / "dates.db")
            now = datetime(2026, 11, 30, 12).timestamp()
            existing = root / "newer.jpg"
            exif = Image.Exif()
            exif[36867] = "2024:07:10 12:00:00"
            Image.new("RGB", (20, 20)).save(existing, exif=exif)
            os.utime(existing, (now-90*86400, now-90*86400))
            first = scan_library(str(root), db, now)
            older = root / "older.jpg"
            exif[36867] = "2015:06:15 12:00:00"
            Image.new("RGB", (20, 20)).save(older, exif=exif)
            os.utime(older, (now, now))
            items = scan_library(str(root), db, now+60)
            self.assertEqual([x.name for x in select_media(items)], ["newer.jpg", "older.jpg"])
            added = select_media(items, "Recently added", now=now+60)
            self.assertEqual(added[0].name, "older.jpg")
            self.assertEqual(date_group(added[0], "Year"), "2015")
            self.assertEqual(date_group(added[0], "Year", True), "2026")
            old_added = added[0].date_added
            os.utime(older, (now+120, now+120))
            again = scan_library(str(root), db, now+120)
            self.assertEqual(next(x for x in again if x.name == "older.jpg").date_added, old_added)
            self.assertEqual(next(x for x in again if x.name == "newer.jpg").date_added, first[0].date_added)
            self.assertTrue(older.exists())

    def test_filename_fallback(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "IMG_20150615_120000.jpg"
            Image.new("RGB", (20, 20)).save(path)
            item = scan_library(folder)[0]
            self.assertEqual(date_group(item, "Day"), "2015-06-15")

    def test_preview_and_unavailable_folder(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "photo.jpg"
            Image.new("RGB", (800, 400), "red").save(path)
            item = scan_library(folder)[0]
            im = thumbnail(item, (100,100))
            self.assertEqual(im.size, (100,50))
            path.unlink()
            self.assertIsNone(thumbnail(item, (100,100)))
            with self.assertRaises(OSError):
                scan_library(str(Path(folder) / "missing"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
