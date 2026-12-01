import os
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0,os.path.dirname(os.path.dirname(__file__)))
from photosync.activity_export import export_activity_text


class ActivityExportTest(unittest.TestCase):
    def test_log_rotations_and_preview_not_config(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)/"appdata"
            root.mkdir()
            (root/"photosync.log.1").write_text("Earlier error\n",encoding="utf-8")
            (root/"photosync.log").write_text("Current error: zdjęcie.jpg\n",encoding="utf-8")
            (root/"config.json").write_text("private configuration",encoding="utf-8")
            dest=Path(tmp)/"activity.txt"
            export_activity_text(str(root),str(dest),"Delete preview")
            text=dest.read_text(encoding="utf-8")
            self.assertLess(text.index("Earlier error"),text.index("Current error"))
            self.assertIn("zdjęcie.jpg",text)
            self.assertIn("Delete preview",text)
            self.assertNotIn("private configuration",text)
            with self.assertRaises(ValueError):
                export_activity_text(str(root),str(root/"photosync.log"))
            self.assertIn("Current error",(root/"photosync.log").read_text(encoding="utf-8"))

if __name__=="__main__":
    unittest.main(verbosity=2)
