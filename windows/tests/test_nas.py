"""PhotoSync against a simulated Synology: QuickConnect, 2-step login, and
full two-way sync between a PC and a phone through the NAS - and through
Google Drive and the NAS at the same time."""
import os
import shutil
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
sys.path.insert(0, os.path.dirname(__file__))
import fake_synology as F  # noqa: E402
from photosync import nas as N  # noqa: E402
from photosync.engine import plan, execute, skip_deleted  # noqa: E402
from photosync.localfs import LocalFS  # noqa: E402
from photosync.state import State  # noqa: E402
from test_sync import FakeDrive  # noqa: E402


class NasTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.srv = F.start()
        cls.port = cls.srv.server_port
        N.QC_URL = f"http://127.0.0.1:{cls.port}/qc/{{}}"
        N.QC_GLOBAL = f"http://127.0.0.1:{cls.port}/Serv.php"
        N.QC_SCHEME = "http"

    def setUp(self):
        F.reset()
        self.base = tempfile.mkdtemp()
        self.dbs = {}

    def tearDown(self):
        for st in self.dbs.values():
            st.close()
        shutil.rmtree(self.base, ignore_errors=True)

    def nas(self, state=None, **kw):
        args = dict(quickconnect_id="myid", lan_url="http://127.0.0.1:1", user="photo",
                    password="secret", folder="/photo/PhotoSync", state=state)
        args.update(kw)
        return N.Nas(**args)

    def dev(self, name):
        root = os.path.join(self.base, name)
        os.makedirs(root, exist_ok=True)
        if name not in self.dbs:
            self.dbs[name] = State(os.path.join(self.base, name + ".db"))
        return root, self.dbs[name]

    def sync(self, name, target="nas", remote=None):
        root, st = self.dev(name)
        ts = st.target(target)
        lf = LocalFS(root, st)
        r = remote or self.nas(ts)
        L, S = lf.scan(), ts.all()
        if hasattr(r, "known"):
            r.known = set(L) | set(S)          # as the app does: only files we have or had need a fingerprint
        R = r.list_all()
        actions = plan(L, R, S, ts.md5s())
        if hasattr(r, "deleted_md5s"):
            actions = skip_deleted(actions, L, R, S, r.deleted_md5s())
        counts = execute(actions, lf, r, ts, name, "x", lambda m: None)
        if hasattr(r, "logout"):
            r.logout()
        counts.pop("record", None)
        counts.pop("forget", None)
        return counts

    def write(self, name, rel, data):
        root, _ = self.dev(name)
        p = os.path.join(root, *rel.split("/"))
        os.makedirs(os.path.dirname(p), exist_ok=True)
        with open(p, "wb") as f:
            f.write(data)

    def files(self, name):
        root, _ = self.dev(name)
        return {os.path.relpath(os.path.join(d, f), root).replace(os.sep, "/")
                for d, _, fs in os.walk(root) if ".photosync-trash" not in d for f in fs}

    # ------------------------------------------------------------------
    def test_quickconnect_used_when_home_address_unreachable(self):
        n = self.nas().connect()
        self.assertEqual(n.via, f"http://127.0.0.1:{self.port}")       # the direct address QuickConnect gave

    def test_quickconnect_relay_when_direct_fails(self):
        F.CFG["DIRECT_OK"] = False                                       # ping check says "not your NAS"
        n = self.nas().connect()
        self.assertEqual(n.via, f"http://127.0.0.1:{self.port}")       # relay address from request_tunnel
        self.assertTrue(n.sid)

    def test_unknown_quickconnect_id(self):
        with self.assertRaises(N.NasError) as c:
            self.nas(quickconnect_id="nobody", lan_url="").connect()
        self.assertIn("nobody", str(c.exception))

    def test_home_address_preferred(self):
        n = self.nas(lan_url=f"http://127.0.0.1:{self.port}").connect()
        self.assertEqual(n.via, f"http://127.0.0.1:{self.port}")

    def test_wrong_password(self):
        with self.assertRaises(N.NasError) as c:
            self.nas(password="nope").connect()
        self.assertIn("password", str(c.exception))

    def test_two_step_code_once_then_remembered(self):
        F.CFG["REQUIRE_OTP"] = True
        with self.assertRaises(N.NeedOtp):
            self.nas().connect()
        n = self.nas(otp="123456").connect()
        self.assertEqual(n.device_id, "DEV1")
        self.nas(device_id="DEV1").connect()          # no code needed any more

    def test_two_way_through_nas(self):
        self.write("phone", "Camera/IMG_1.jpg", b"x" * 200_000)
        self.write("phone", "Camera/a, b & ć.jpg", b"odd name")
        self.write("pc", "Holiday/IMG_2.jpg", b"pc pic")
        self.assertEqual(self.sync("phone"), {"upload": 2})
        self.assertEqual(self.sync("pc"), {"upload": 1, "download": 2})
        self.assertEqual(self.sync("phone"), {"download": 1})
        self.assertEqual(self.files("pc"), self.files("phone"))
        self.assertEqual(len(self.files("pc")), 3)
        # nothing changes -> nothing happens, and the NAS computes no new MD5s
        F.CFG["md5_tasks"] = 0
        self.assertEqual(self.sync("pc"), {})
        self.assertEqual(self.sync("phone"), {})
        self.assertEqual(F.CFG["md5_tasks"], 0)
        # rename into another folder on the PC -> moved on the NAS, no transfer
        root, _ = self.dev("pc")
        os.makedirs(os.path.join(root, "Best"))
        os.rename(os.path.join(root, "Camera", "IMG_1.jpg"), os.path.join(root, "Best", "IMG_1-top.jpg"))
        self.assertEqual(self.sync("pc"), {"move_remote": 1})
        self.assertIn("/photo/PhotoSync/Best/IMG_1-top.jpg", F.FILES)
        self.assertEqual(self.sync("phone"), {"move_local": 1})
        self.assertIn("Best/IMG_1-top.jpg", self.files("phone"))
        # delete on the phone -> NAS Recycle Bin -> removed on the PC
        root, _ = self.dev("phone")
        os.remove(os.path.join(root, "Holiday", "IMG_2.jpg"))
        self.assertEqual(self.sync("phone"), {"delete_remote": 1})
        self.assertIn("/photo/#recycle/PhotoSync/Holiday/IMG_2.jpg", F.FILES)
        self.assertEqual(self.sync("pc"), {"delete_local": 1})
        self.assertNotIn("Holiday/IMG_2.jpg", self.files("pc"))
        # edit on the PC -> phone gets the new version
        self.write("pc", "Camera/a, b & ć.jpg", b"edited on pc")
        self.assertEqual(self.sync("pc"), {"upload": 1})
        self.assertEqual(self.sync("phone"), {"download": 1})

    def test_nas_forgets_md5_task(self):
        """Error 599 (NAS lost the MD5 task): retried, then the file is read instead; sync goes on."""
        self.write("tab", "DCIM/a.jpg", b"A" * 1000)
        self.write("tab", "DCIM/b.jpg", b"B" * 1000)
        self.assertEqual(self.sync("tab").get("upload"), 2)
        self.assertEqual(F.CFG["md5_tasks"], 2)
        F.FILES.pop("/photo/PhotoSync/.photosync-index.json")   # no shared list: the slow way
        self.write("pc", "DCIM/a.jpg", b"A" * 1000)          # files already here must be compared first
        self.write("pc", "DCIM/b.jpg", b"B" * 1000)
        F.CFG["MD5_599"] = 1                                # one hiccup: retry gets it
        self.assertEqual(self.sync("pc"), {})               # same files: nothing to move
        self.assertGreater(F.CFG["stops"], 0)               # finished tasks are tidied away
        F.FILES.pop("/photo/PhotoSync/.photosync-index.json", None)
        F.CFG["MD5_599"] = 10**6                            # NAS never answers: files are read instead
        self.write("phone", "DCIM/a.jpg", b"A" * 1000)
        self.write("phone", "DCIM/c.jpg", b"C" * 500)
        self.assertEqual(self.sync("phone"), {"download": 1, "upload": 1})
        F.CFG["MD5_599"] = 0
        self.assertEqual(self.sync("tab"), {"download": 1})

    def test_empty_device_checks_each_download_once(self):
        """Check downloaded bytes independently, then reuse the verified cache."""
        for i in range(4):
            self.write("tab", f"DCIM/{i}.jpg", bytes([i + 1]) * 400)
        self.sync("tab")
        F.FILES.pop("/photo/PhotoSync/.photosync-index.json")
        F.CFG["md5_tasks"] = 0
        self.assertEqual(self.sync("phone"), {"download": 4})
        self.assertEqual(F.CFG["md5_tasks"], 4)
        self.assertEqual(self.sync("phone"), {})          # remembered: nothing asked, nothing to do
        self.assertEqual(F.CFG["md5_tasks"], 4)
        self.write("phone", "DCIM/0.jpg", b"changed" * 50)  # an edit still goes up
        self.assertEqual(self.sync("phone"), {"upload": 1})

    def test_new_device_skips_deleted_photos(self):
        """A new device holding photos that were deleted elsewhere puts them in its Recycle bin, uploads the rest."""
        self.write("tab", "DCIM/keep.jpg", b"K" * 300)
        self.write("tab", "DCIM/gone.jpg", b"G" * 300)
        self.sync("tab")
        os.remove(os.path.join(self.dev("tab")[0], "DCIM", "gone.jpg"))
        self.assertEqual(self.sync("tab"), {"delete_remote": 1})          # deleted on the tablet -> NAS Recycle Bin
        # a new phone that still has both photos (e.g. restored from a backup), under another name too
        self.write("phone", "DCIM/keep.jpg", b"K" * 300)
        self.write("phone", "Old/gone-copy.jpg", b"G" * 300)
        self.write("phone", "DCIM/new.jpg", b"N" * 300)
        self.assertEqual(self.sync("phone"), {"delete_local": 1, "upload": 1})
        self.assertEqual(self.files("phone"), {"DCIM/keep.jpg", "DCIM/new.jpg"})
        self.assertEqual(self.sync("phone"), {})

    def test_fonesync_any_files_separate_folder(self):
        """FoneSync: documents in their own NAS shared folder, separate from the photos."""
        root, st = self.dev("tabfiles")
        for name, data in (("Download/bill.pdf", b"%PDF-1.4 bill"), ("Documents/notes.txt", b"hello")):
            self.write("tabfiles", name, data)
        r = self.nas(st.target("nasfiles"), folder="/FoneSync")
        self.assertEqual(self.sync("tabfiles", "nasfiles", remote=r), {"upload": 2})
        self.assertIn("/FoneSync/Download/bill.pdf", F.FILES)
        self.assertNotIn("/photo/PhotoSync/Download/bill.pdf", F.FILES)
        r2 = self.nas(self.dev("pcfiles")[1].target("nasfiles"), folder="/FoneSync")
        self.assertEqual(self.sync("pcfiles", "nasfiles", remote=r2), {"download": 2})
        self.assertEqual(self.files("pcfiles"), {"Download/bill.pdf", "Documents/notes.txt"})

    def test_new_device_checks_download_even_with_shared_list(self):
        """The shared index cannot vouch for the transferred bytes."""
        for i in range(5):
            self.write("tab", f"DCIM/{i}.jpg", bytes([i]) * 300)
        self.assertEqual(self.sync("tab").get("upload"), 5)
        self.assertIn("/photo/PhotoSync/.photosync-index.json", F.FILES)
        F.CFG["md5_tasks"] = 0
        self.assertEqual(self.sync("phone"), {"download": 5})
        self.assertEqual(F.CFG["md5_tasks"], 5)
        self.assertEqual(self.files("phone"), {f"DCIM/{i}.jpg" for i in range(5)})

    def test_migration_racing_upload_preserves_other_device(self):
        self.write("pc", "pic.jpg", b"from PC")
        root, _ = self.dev("pc")
        nas = self.nas(lan_url=f"http://127.0.0.1:{self.port}", quickconnect_id=None)
        nas.migration_mode = True
        try:
            nas.list_all()
            path = "/photo/PhotoSync/pic.jpg"
            F.FILES[path] = {"data": b"from phone", "mtime": 1700000000}
            with self.assertRaises(N.NasError):
                nas.upload(os.path.join(root, "pic.jpg"), "pic.jpg", 1700000000)
            self.assertEqual(F.FILES[path]["data"], b"from phone")
        finally:
            nas.logout()

    def test_review_renamed_copy_without_writing_index(self):
        from photosync.verify import duplicate_report
        self.write("pc", "DCIM/camera.jpg", b"identical")
        self.sync("pc")
        self.write("tablet", "OneDrive/renamed.jpg", b"identical")
        root, _ = self.dev("tablet")
        before = {p: dict(v) for p, v in F.FILES.items()}
        nas = self.nas()
        try:
            report = "\n".join(duplicate_report([("PhotoSync", root, nas)]))
        finally:
            nas.logout()
        self.assertIn("NAS · PhotoSync/DCIM/camera.jpg", report)
        self.assertIn("PC · PhotoSync/OneDrive/renamed.jpg", report)
        self.assertEqual(before, F.FILES)

    def test_same_size_corrupt_upload_not_recorded(self):
        self.write("pc", "pic.jpg", b"good")
        _, db = self.dev("pc")
        ts = db.target("nas")
        n = self.nas(ts)
        F.CFG["damage_upload"] = True
        try:
            self.assertEqual(self.sync("pc", remote=n), {"errors": 1})
        finally:
            F.CFG.pop("damage_upload")
        self.assertEqual(ts.all(), {})
        self.assertEqual(n.entries, {})
        self.assertNotIn("/photo/PhotoSync/.photosync-index.json", F.FILES)

    def test_same_size_corrupt_download_not_installed(self):
        self.write("pc", "pic.jpg", b"good")
        self.sync("pc")
        F.FILES.pop("/photo/PhotoSync/.photosync-index.json")
        F.CFG["damage_download"] = True
        try:
            self.assertEqual(self.sync("phone"), {"errors": 1})
        finally:
            F.CFG.pop("damage_download")
        root, db = self.dev("phone")
        self.assertFalse(os.path.exists(os.path.join(root, "pic.jpg")))
        self.assertEqual(db.target("nas").all(), {})
        self.assertEqual(self.sync("phone"), {"download": 1})

    def test_google_and_nas_together(self):
        drive = FakeDrive()

        def both(name):
            self.sync(name, "google", drive)
            self.sync(name, "nas")

        self.write("phone", "Camera/1.jpg", b"one")
        self.write("phone", "Camera/2.jpg", b"two")
        self.write("pc", "Camera/3.jpg", b"three")
        for _ in range(2):
            both("phone"); both("pc")
        self.assertEqual(self.files("pc"), {"Camera/1.jpg", "Camera/2.jpg", "Camera/3.jpg"})
        self.assertEqual(self.files("phone"), self.files("pc"))
        self.assertEqual(set(drive.files), self.files("pc"))
        self.assertEqual({p for p in F.FILES if "#recycle" not in p and ".photosync-index" not in p},
                         {"/photo/PhotoSync/" + f for f in self.files("pc")})
        # deleted on the phone: gone everywhere, and it does not come back
        root, _ = self.dev("phone")
        os.remove(os.path.join(root, "Camera", "2.jpg"))
        for _ in range(3):
            both("phone"); both("pc")
        self.assertNotIn("Camera/2.jpg", self.files("pc"))
        self.assertNotIn("Camera/2.jpg", self.files("phone"))
        self.assertNotIn("Camera/2.jpg", drive.files)
        self.assertNotIn("/photo/PhotoSync/Camera/2.jpg", F.FILES)
        # Google unreachable for a while: phone and PC still sync through the NAS
        self.write("phone", "Camera/4.jpg", b"four")
        self.sync("phone", "nas"); self.sync("pc", "nas")
        self.assertIn("Camera/4.jpg", self.files("pc"))
        # Google back: everything catches up, nothing duplicated
        both("pc"); both("phone")
        self.assertIn("Camera/4.jpg", drive.files)
        self.assertEqual(len(self.files("phone")), 3)


if __name__ == "__main__":
    unittest.main(verbosity=2)
