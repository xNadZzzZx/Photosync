import hashlib
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import Mock

import av
from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from photosync.verify import verify_library, decode_media, duplicate_report


class VerificationTests(unittest.TestCase):
    def test_global_duplicates_collapse_mirrors_and_report_unreadable_files(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            photos, docs = root / "photos", root / "docs"
            photos.mkdir()
            docs.mkdir()
            (photos / "photo.jpg").write_bytes(b"same")
            (photos / "other.jpg").write_bytes(b"diff")
            (photos / "mirrored.jpg").write_bytes(b"unique")
            (photos / ".photosync-trash").mkdir()
            (photos / ".photosync-trash" / "old.jpg").write_bytes(b"same")
            nas, files = Mock(), Mock()
            nas.inventory.return_value = [("photo.jpg", 4, 1), ("mirrored.jpg", 6, 1)]
            nas.file_sha256.return_value = hashlib.sha256(b"same").hexdigest()
            files.inventory.return_value = [("OneDrive/renamed.jpg", 4, 2), ("offline.jpg", 4, 2)]
            files.file_sha256.side_effect = [hashlib.sha256(b"same").hexdigest(), OSError("offline")]
            report = "\n".join(duplicate_report([("PhotoSync", photos, nas), ("FoneSync", docs, files)]))
            self.assertIn("1 exact duplicate groups · 1 scan errors", report)
            self.assertIn("NAS + PC · PhotoSync/photo.jpg", report)
            self.assertIn("NAS · FoneSync/OneDrive/renamed.jpg", report)
            self.assertIn("offline.jpg", report)
            self.assertNotIn("mirrored.jpg", report)
            self.assertNotIn("other.jpg", report)
            self.assertNotIn("old.jpg", report)
            nas.file_sha256.assert_called_once_with("photo.jpg", 4)

    def test_read_only_fresh_comparison_and_decode(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            Image.new("RGB", (10, 10)).save(root / "good.png")
            (root / "bad.jpg").write_bytes(b"oops")
            (root / "local.txt").write_bytes(b"hi")
            (root / ".photosync-index.json").write_text("{}")
            before = {p.name: p.read_bytes() for p in root.iterdir()}
            cloud = {"good.png": before["good.png"], "bad.jpg": b"same", "other.txt": b"hi"}
            nas = Mock(spec=["inventory", "md5_of", "_abs"])
            nas.inventory.return_value = [(k, len(v), 1) for k, v in cloud.items()]
            nas._abs.side_effect = lambda p: p
            nas.md5_of.side_effect = lambda p: hashlib.md5(cloud[p]).hexdigest()
            report = verify_library(root, nas)
            self.assertIn("1 matching NAS copies", report[0])
            self.assertIn("1 local media decoded", report[0])
            self.assertIn("Different contents · bad.jpg", report)
            self.assertIn("Missing on NAS · local.txt", report)
            self.assertIn("Missing on PC · other.txt", report)
            self.assertIn("Cannot decode", str(report))
            self.assertEqual(before, {p.name: p.read_bytes() for p in root.iterdir()})
            cloud["bad.jpg"] = b"oops"
            self.assertIn("2 matching NAS copies", verify_library(root, nas)[0])
            self.assertEqual(nas.md5_of.call_count, 4)

    def test_video(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "clip.mp4"
            with av.open(str(path), "w") as out:
                stream = out.add_stream("mpeg4", rate=24)
                stream.width = stream.height = 32
                image = av.VideoFrame(32, 32, "yuv420p")
                for packet in stream.encode(image) + stream.encode():
                    out.mux(packet)
            self.assertTrue(decode_media(path))
            path.write_bytes(b"broken video")
            with self.assertRaises(av.FFmpegError):
                decode_media(path)


if __name__ == "__main__":
    unittest.main()
