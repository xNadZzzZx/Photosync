import subprocess
import tempfile
from pathlib import Path
import unittest
import worker as w


class PlaybackTest(unittest.TestCase):
    def test_roundtrip(self):
        with tempfile.TemporaryDirectory() as root:
            w.SOURCE = Path(root)/"library"
            w.CACHE = Path(root)/"streams"
            w.SOURCE.mkdir()
            w.CACHE.mkdir()
            w.RESERVE = 0
            w.LEVELS = [720, 480, 1080]
            for dims in ["1920x1080", "1080x1920"]:
                audio = [] if dims.startswith("1080") else ["-f", "lavfi", "-i", "anullsrc"]
                subprocess.run([w.FF, "-v", "error", "-f", "lavfi", "-i", "testsrc2=s="+dims,
                                *audio, "-t", "1", "-c:v", "libx264", "-preset", "ultrafast",
                                str(w.SOURCE/(dims+"ł.mp4"))], check=True)
            originals = w.inventory({})
            (w.SOURCE/"Locked").mkdir()
            (w.SOURCE/"Locked"/"secret.mp4").write_bytes(b"private")
            (w.CACHE/"other.mp4").write_bytes(b"untouched")
            w.run(True)
            files = list(w.CACHE.glob("v1-*.mp4"))
            self.assertEqual(len(files), 6)
            for p in files:
                result = subprocess.run([w.FF, "-i", str(p), "-f", "null", "-"], capture_output=True, check=True)
                log = result.stderr.decode(errors="replace")
                self.assertIn("h264", log)
                q = p.stem.split("-")[-1][:-1]
                self.assertRegex(log, rf"Video: .*\b({q}x\d+|\d+x{q})\b")
                landscape = originals["1920x1080ł.mp4"]["md5"] in p.name
                self.assertEqual("Audio: aac" in log, landscape)
            self.assertEqual(w.inventory({}), originals)
            before = [w.signature(p) for p in files]
            w.run(True)
            self.assertEqual(before, [w.signature(p) for p in files])
            next(w.SOURCE.glob("*.mp4")).unlink()
            w.run(True)
            self.assertEqual(len(list(w.CACHE.glob("v1-*.mp4"))), 3)
            w.LIMIT = 100
            w.run(True)
            self.assertFalse(list(w.CACHE.glob("v1-*.mp4")))
            self.assertEqual((w.CACHE/"other.mp4").read_bytes(), b"untouched")


if __name__ == "__main__":
    unittest.main()
