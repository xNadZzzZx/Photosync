"""PhotoSync against a simulated Synology: QuickConnect, 2-step login, and
full two-way sync between a PC and a phone through the NAS - and through
Google Drive and the NAS at the same time."""
import json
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

    def test_incomplete_getinfo_requires_independent_absence_check(self):
        F._mkdirs("/photo/PhotoSync/DCIM/Camera")
        F.FILES["/photo/PhotoSync/DCIM/Camera/still.jpg"]={"data":b"photo","mtime":1700000000}
        n=self.nas()
        n.connect()
        try:
            F.CFG["INCOMPLETE_GETINFO"]=True
            n.assert_current("DCIM/Camera/deleted.jpg",None)
            n.assert_current("DCIM/Removed/deleted.jpg",None)
            with self.assertRaisesRegex(N.NasError,"still exists"):
                n.assert_current("DCIM/Camera/still.jpg",None)
            F.CFG["INCOMPLETE_LIST"]=True
            with self.assertRaisesRegex(N.NasError,"complete NAS directory listing"):
                n.assert_current("DCIM/Camera/deleted.jpg",None)
        finally:
            n.logout()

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
    def test_device_registration_and_matching_deletion_source(self):
        self.write("phone","DCIM/a.jpg",b"photo")
        identity="1"*32
        first=self.nas()
        first.enable_activity(identity,"Pixel")
        self.sync("phone",remote=first)
        self.sync("pc")
        phone,_=self.dev("phone")
        os.unlink(os.path.join(phone,"DCIM","a.jpg"))
        sender=self.nas()
        sender.enable_activity(identity,"Pixel")
        self.sync("phone",remote=sender)
        root,db=self.dev("pc")
        local=LocalFS(root,db).scan()
        ts=db.target("nas")
        receiver=self.nas(ts)
        try:
            records=receiver.read_activity()
            self.assertEqual(len(records),1)
            self.assertEqual(records[0]["id"],identity)
            self.assertEqual(records[0]["name"],"Pixel")
            remote=receiver.list_all()
            self.assertFalse(any(".photosync-devices" in path for path in remote))
            actions=plan(local,remote,ts.all(),ts.md5s())
            sources=receiver.deletion_sources(actions,local)
            self.assertEqual(sources["DCIM/a.jpg"]["id"],identity)
            self.assertEqual(sources["DCIM/a.jpg"]["name"],"Pixel")
            from photosync.device_activity import source_for
            notes=receiver._read_index()["deleted"]
            self.assertIsNone(source_for("DCIM/a.jpg",local["DCIM/a.jpg"],notes,[]))
        finally:
            receiver.logout()

    def test_album_appearance_metadata_does_not_enter_file_plan(self):
        from photosync.album_styles import winners
        self.write("pc","Pictures/Holiday/beach.jpg",b"photo")
        self.sync("pc")
        n=self.nas().connect()
        try:
            self.assertEqual(n.read_album_style_records(),{})
            record={"v":1,"id":"1"*32,"styles":{"Pictures/Holiday":{
                "rev":1700000000000,"color":"#3E63DD","emoji":"🏖️","cover":"beach.jpg"}}}
            n.write_album_style_record(record)
            self.assertEqual(n.read_album_style_records(),{"1"*32:record})
            self.assertEqual(winners(n.read_album_style_records())["Pictures/Holiday"]["cover"],"beach.jpg")
            self.assertEqual(set(n.list_all()),{"Pictures/Holiday/beach.jpg"})
        finally:
            n.logout()
        self.sync("phone")
        self.assertEqual(self.files("phone"),{"Pictures/Holiday/beach.jpg"})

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

    def test_existing_nas_folder_with_trailing_space_is_preserved(self):
        rel = "Download/Brazil, Sao Paulo - Parque Ibirapeura park /photo.jpg"
        full = "/photo/PhotoSync/" + rel
        if os.name == "nt":
            # The NAS can contain names normal Windows APIs cannot represent.
            F._mkdirs(full.rsplit("/", 1)[0])
            F.FILES[full] = {"data": b"original", "mtime": 1700000000}
            n = self.nas()
            try:
                with self.assertRaisesRegex(ValueError, "Windows cannot safely preserve"):
                    n.list_all()
                self.assertEqual(F.FILES[full]["data"], b"original")
            finally:
                n.logout()
            return
        self.write("phone", rel, b"original")
        self.assertEqual(self.sync("phone"), {"upload": 1})
        self.assertIn(full, F.FILES)
        self.assertEqual(self.sync("tablet"), {"download": 1})
        self.assertEqual(self.files("tablet"), {rel})
        self.assertEqual(self.sync("tablet"), {})

    def test_nas_edit_after_scan_blocks_delete_and_overwrite(self):
        self.write("phone", "a.jpg", b"original")
        self.sync("phone")
        root, st = self.dev("phone")
        ts = st.target("nas")
        n = self.nas(ts)
        try:
            n.list_all()
            remote = "/photo/PhotoSync/a.jpg"
            F.FILES[remote]["data"] = b"changed!"  # preserve size AND mtime
            with self.assertRaisesRegex(N.NasError, "changed since scan"):
                n.trash("a.jpg")
            self.assertEqual(F.FILES[remote]["data"], b"changed!")
            self.assertNotIn("a.jpg", n._tomb or {})
            # A second stale client cannot overwrite the edited file either.
            F.FILES[remote]["data"] = b"original"
            n.list_all()
            F.FILES[remote]["data"] = b"another!"
            with self.assertRaisesRegex(N.NasError, "changed since scan"):
                n.upload(os.path.join(root, "a.jpg"), "a.jpg", 0)
            self.assertEqual(F.FILES[remote]["data"], b"another!")
        finally:
            n.logout()

    def test_simultaneous_new_upload_does_not_overwrite(self):
        self.write("phone", "a.jpg", b"phone")
        self.write("pc", "a.jpg", b"computer")
        p = self.nas()
        q = self.nas()
        try:
            p.list_all(); q.list_all()
            p.upload(os.path.join(self.dev("phone")[0], "a.jpg"), "a.jpg", 0)
            with self.assertRaises(N.NasError):
                q.upload(os.path.join(self.dev("pc")[0], "a.jpg"), "a.jpg", 0)
            self.assertEqual(F.FILES["/photo/PhotoSync/a.jpg"]["data"], b"phone")
        finally:
            p.logout(); q.logout()

    def test_same_size_corrupt_upload_not_recorded_as_synced(self):
        self.write("phone", "DCIM/a.jpg", b"original")
        root, st = self.dev("phone")
        F.CFG["CORRUPT_UPLOAD"] = True
        self.assertEqual(self.sync("phone"), {"errors": 1})
        remote = F.FILES["/photo/PhotoSync/DCIM/a.jpg"]
        self.assertEqual(len(remote["data"]), len(b"original"))
        self.assertNotEqual(remote["data"], b"original")
        self.assertNotIn("DCIM/a.jpg", st.target("nas").all())
        self.assertIsNone(st.target("nas").remote_md5("DCIM/a.jpg", len(b"original"), remote["mtime"]))
        with open(os.path.join(root, "DCIM", "a.jpg"), "rb") as f:
            self.assertEqual(f.read(), b"original")

    def test_nas_forgets_md5_task(self):
        """Error 599 (NAS lost the MD5 task): retried, then the file is read instead; sync goes on."""
        self.write("tab", "DCIM/a.jpg", b"A" * 1000)
        self.write("tab", "DCIM/b.jpg", b"B" * 1000)
        self.assertEqual(self.sync("tab").get("upload"), 2)
        self.assertEqual(F.CFG["md5_tasks"], 2)           # each upload independently verified on the NAS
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
        index = json.loads(F.FILES["/photo/PhotoSync/.photosync-index.json"]["data"])
        self.assertEqual(index["files"], {})
        self.assertEqual(index["deleted"], {})
        n.migration_mode = True
        n.list_all()
        with self.assertRaisesRegex(N.NasError, "Migration cannot overwrite"):
            n.upload(os.path.join(self.dev("pc")[0], "pic.jpg"), "pic.jpg", 0)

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
