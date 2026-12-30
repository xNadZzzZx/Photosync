from pathlib import Path
import tempfile
import unittest
from photosync.external_photo import is_photo_path, FORMATS


class ExternalPhoto(unittest.TestCase):
    def test_picture_paths(self):
        with tempfile.TemporaryDirectory() as root:
            for ext in FORMATS:
                self.assertTrue(is_photo_path(str(Path(root) / ("Łódź 1" + ext.upper()))))
            for arg in ("run", "prepare-upgrade", "prepare-uninstall", "--version",
                        "https://example.invalid/a.png", str(Path(root) / "a.png.exe")):
                self.assertFalse(is_photo_path(arg))

    def test_per_user_registration(self):
        source = (Path(__file__).resolve().parents[1] / "installer.iss").read_text()
        registry = source.split("[Registry]")[1].split("[Run]")[0]
        self.assertIn("ChangesAssociations=yes", source)
        self.assertEqual(registry.count('"""{app}\\PhotoSync.exe"" ""%1"""'), 2)
        for ext in FORMATS:
            self.assertIn('Classes\\' + ext + '\\OpenWithProgids', registry)
            self.assertIn('ValueName: "' + ext + '"; ValueData: "PhotoSync.Image"', registry)
        for line in registry.splitlines():
            if line.startswith("Root:"):
                self.assertTrue(line.startswith("Root: HKCU;"))
                self.assertNotIn("UserChoice", line)
                self.assertNotIn("uninsdeletekey", line.split("OpenWithProgids")[-1] if "OpenWithProgids" in line else "")


if __name__ == "__main__":
    unittest.main()
