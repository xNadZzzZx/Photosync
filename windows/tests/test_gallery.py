"""Gallery catalogue and thumbnail tests; no sync or remote writes."""
import os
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
            self.assertEqual(len(select_media(items, "Recent", now=1700000001)), 4)
            self.assertEqual(len(select_media(items, "Recent", now=1700000000 + 8*86400)), 0)
            self.assertEqual(len(select_media(items, sort="Name A-Z")), 4)
            self.assertEqual(date_group(items[0], "Year"), "2023")
            self.assertTrue((root / "Locked/secret.jpg").exists())
            self.assertEqual(len(list(root.rglob("*.jpg"))), 5)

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
