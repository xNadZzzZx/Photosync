import os
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0,os.path.dirname(os.path.dirname(__file__)))
from PIL import Image
from PIL.TiffImagePlugin import IFDRational
from photosync.gallery_model import scan_library
from photosync.media_details import read_details,coordinate,details_text


class DetailsTest(unittest.TestCase):
    def test_exif_and_file_information(self):
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp)/"photo.jpg"
            exif=Image.Exif()
            exif[271]="Test manufacturer"
            exif[272]="Test camera"
            exif[36867]="2024:07:02 11:30:45"
            exif[33437]=IFDRational(28,10)
            exif[33434]=IFDRational(1,125)
            exif[34855]=100
            Image.new("RGB",(640,480),"red").save(p,exif=exif)
            item=scan_library(tmp)[0]
            before=p.read_bytes()
            d=read_details(tmp,item)
            self.assertEqual(dict(d["Image"])["Resolution"],"640 × 480 pixels")
            self.assertEqual(dict(d["Image"])["Date taken (EXIF)"],"2024-07-02 11:30:45")
            self.assertEqual(dict(d["Camera"])["Camera model"],"Test camera")
            self.assertEqual(dict(d["Camera"])["Exposure"],"1/125 s")
            self.assertEqual(dict(d["Camera"])["Aperture"],"f/2.8")
            self.assertIn("GPS: Not recorded",details_text(d))
            self.assertEqual(p.read_bytes(),before)
            p.write_bytes(b"changed")
            with self.assertRaises(OSError):
                read_details(tmp,item)

    def test_missing_exif_and_coordinates(self):
        with tempfile.TemporaryDirectory() as tmp:
            Image.new("RGB",(120,80)).save(Path(tmp)/"plain.png")
            d=read_details(tmp,scan_library(tmp)[0])
            self.assertEqual(dict(d["Image"])["Date taken (EXIF)"],"Not recorded")
            self.assertIn("Gallery date (estimated)",dict(d["Image"]))
        self.assertAlmostEqual(coordinate((52,30,0),"N",90),52.5)
        self.assertAlmostEqual(coordinate((21,15,0),b"W",180),-21.25)
        self.assertIsNone(coordinate((92,0,0),"N",90))
        self.assertIsNone(coordinate((20,60,0),"E",180))

if __name__=="__main__":
    unittest.main(verbosity=2)
