"""Health checks must never remove media, change sync status or spam notifications."""
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from photosync import health
from photosync.localfs import LocalFS
from photosync.state import State


class HealthTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        state = State(":memory:")
        self.addCleanup(state.close)
        self.local = LocalFS(str(self.root), state)
        self.local.migration_mode = True
        self.snapshot = {"targets": {"nas": {"label": "NAS", "status": "complete"}}}
        self.cache = {}
        self.previous = {}
        self.now = 1800000000

    def run_pass(self):
        self.local.scan()
        self.previous, notice = health.build_report(self.snapshot, {"PhotoSync": self.local},
                                                   self.cache, self.previous, self.now)
        return self.previous, notice

    def test_bad_media_and_recovery(self):
        path = self.root / "private.jpg"
        path.write_bytes(b"not an image")
        (self.root / "text.txt").write_text("ok")
        (self.root / "damaged.mp4").write_bytes(b"broken")
        report, notice = self.run_pass()
        self.assertEqual(len(report["issues"]), 2)
        self.assertEqual(report["total"], 2)
        self.assertIn("private.jpg", str(report["issues"]))
        self.assertNotIn("private", notice)
        self.assertEqual(self.snapshot["targets"]["nas"]["status"], "complete")
        self.assertEqual(path.read_bytes(), b"not an image")
        with patch.object(health, "decode_media") as check:
            self.assertFalse(self.run_pass()[1])
            check.assert_not_called()
        self.now += health.DAY
        self.assertTrue(self.run_pass()[1])
        Image.new("RGB", (20, 20)).save(path)
        (self.root / "damaged.mp4").unlink()
        report, notice = self.run_pass()
        self.assertFalse(notice)
        self.assertFalse(report["issues"])
        path.write_bytes(b"new damage")
        self.assertTrue(self.run_pass()[1])

    def test_last_success_and_dedup(self):
        self.run_pass()
        last = self.now
        self.now += 60
        self.snapshot["targets"]["nas"]["status"] = "error"
        report, notice = self.run_pass()
        self.assertIn("Sync", notice)
        self.assertEqual(report["targets"]["nas"]["success"], last)
        self.assertFalse(self.run_pass()[1])
        self.snapshot["targets"]["nas"]["status"] = "blocked"
        self.assertTrue(self.run_pass()[1])
        self.snapshot["targets"]["nas"]["status"] = "complete"
        self.assertFalse(self.run_pass()[1])
        self.assertEqual(self.previous["targets"]["nas"]["success"], self.now)

    def test_bounded_checks_resume_and_expire(self):
        for name in ("a.png", "b.png"):
            Image.new("RGB", (10, 10)).save(self.root / name)
        self.local.scan()
        with patch.object(health, "decode_media") as decode:
            cache = health.inspect_library(self.local, {}, self.now, limit=1)
            self.assertEqual(sum(bool(r["checked"]) for r in cache.values()), 1)
            cache = health.inspect_library(self.local, cache, self.now, limit=1)
            self.assertEqual(sum(bool(r["checked"]) for r in cache.values()), 2)
            health.inspect_library(self.local, cache, self.now + health.MONTH)
            self.assertEqual(decode.call_count, 4)


if __name__ == "__main__":
    unittest.main()
