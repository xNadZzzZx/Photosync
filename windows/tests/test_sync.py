"""Simulates a PC and a phone syncing through one (fake) Google Drive folder."""
import hashlib
import os
import shutil
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
from photosync.engine import Entry, Action, plan, execute, check_safety, MassDeleteError, deletion_token  # noqa: E402
from photosync.localfs import LocalFS  # noqa: E402
from photosync.engine import migration_plan
from photosync.safe_paths import relative, segment  # noqa: E402
from photosync.state import State  # noqa: E402


class FakeDrive:
    def __init__(self):
        self.files = {}      # rel -> bytes
        self.entries = {}
        self.uploads = 0
        self.downloads = 0
        self.trashed = []
        self.n = 0
        self.md5_only = set()   # paths for which "Drive" reports no SHA-256

    def _e(self, rel):
        self.n += 1
        b = self.files[rel]
        md5 = hashlib.md5(b).hexdigest()
        h = "md5:" + md5 if rel in self.md5_only else hashlib.sha256(b).hexdigest()
        return Entry(h, len(b), 1000.0 + self.n, f"id{self.n}", md5=md5)

    def list_all(self):
        self.entries = {p: self.entries.get(p) or self._e(p) for p in self.files}
        return dict(self.entries)

    def entry(self, rel):
        return self.entries[rel]

    def upload(self, path, rel, mtime):
        self.uploads += 1
        with open(path, "rb") as f:
            self.files[rel] = f.read()
        self.entries[rel] = self._e(rel)
        return self.entries[rel]

    def download(self, e, tmp):
        self.downloads += 1
        rel = next(p for p, x in self.entries.items() if x.id == e.id)
        with open(tmp, "wb") as f:
            f.write(self.files[rel])

    def trash(self, rel):
        self.trashed.append(rel)
        del self.files[rel]
        del self.entries[rel]

    def move(self, src, dst):
        self.files[dst] = self.files.pop(src)
        self.entries[dst] = self.entries.pop(src)


class Device:
    def __init__(self, base, name, drive):
        self.root = os.path.join(base, name)
        os.makedirs(self.root)
        self.name = name
        self.db = State(os.path.join(base, name + ".db"))
        self.state = self.db.target("google")
        self.drive = drive
        self.log = []

    def write(self, rel, data):
        p = os.path.join(self.root, *rel.split("/"))
        os.makedirs(os.path.dirname(p), exist_ok=True)
        with open(p, "wb") as f:
            f.write(data)
        st = os.stat(p)  # make sure the MD5 cache sees the change
        os.utime(p, ns=(st.st_mtime_ns + 1_000_000_000, st.st_mtime_ns + 1_000_000_000))

    def read(self, rel):
        with open(os.path.join(self.root, *rel.split("/")), "rb") as f:
            return f.read()

    def files(self):
        out = set()
        for d, _, fs in os.walk(self.root):
            if ".photosync-trash" in d:
                continue
            for f in fs:
                out.add(os.path.relpath(os.path.join(d, f), self.root).replace(os.sep, "/"))
        return out

    def sync(self, safety=True, migration=False):
        local = LocalFS(self.root, self.db)
        local.migration_mode = migration
        L, R, S = local.scan(), self.drive.list_all(), self.state.all()
        actions = migration_plan(L, R) if migration else plan(L, R, S, self.state.md5s())
        if safety:
            check_safety(actions, max(len(S), 1), 20, 0.25)
        return execute(actions, local, self.drive, self.state, self.name, "20261127-1100", self.log.append)


class SyncTests(unittest.TestCase):
    def setUp(self):
        self.base = tempfile.mkdtemp()
        self.drive = FakeDrive()
        self.pc = Device(self.base, "pc", self.drive)
        self.phone = Device(self.base, "phone", self.drive)

    def tearDown(self):
        shutil.rmtree(self.base, ignore_errors=True)

    def both(self):
        self.pc.sync(); self.phone.sync(); self.pc.sync()

    def test_unsafe_paths_abort_inventory_and_local_operations(self):
        for name in ("../outside.jpg", "/absolute.jpg", "DCIM//a.jpg",
                     "DCIM/../a.jpg", r"DCIM/a\b.jpg", "C:/file.jpg", "DCIM/CON.txt",
                     "a.jpg:stream", "DCIM/.", "DCIM/.. ", "DCIM/ . ", "NUL",
                     "LPT\u00b9.txt", "a\nb.jpg"):
            with self.subTest(path=name):
                with self.assertRaises(ValueError):
                    relative(name)
                with self.assertRaises(ValueError):
                    LocalFS(self.phone.root, self.phone.db).abspath(name)
        self.assertEqual(relative("DCIM/Za\u017c\u00f3\u0142\u0107 g\u0119\u015bl\u0105.jpg"),
                         "DCIM/Za\u017c\u00f3\u0142\u0107 g\u0119\u015bl\u0105.jpg")
        with self.assertRaises(ValueError):
            segment("a/b.jpg")
        self.phone.write("a.jpg", b"keep")
        self.both()
        before = self.phone.state.all()
        self.drive.files["../outside.jpg"] = b"bad"
        with self.assertRaises(ValueError):
            self.phone.sync()
        self.assertEqual(self.phone.state.all(), before)
        self.assertEqual(self.phone.read("a.jpg"), b"keep")
        self.assertFalse(os.path.exists(os.path.join(self.base, "outside.jpg")))

    def test_trailing_spaces_and_dots_are_not_traversal(self):
        names = ("Download/Brazil, Sao Paulo - Parque Ibirapeura park /photo.jpg ",
                 "Download/Brazil, Sao Paulo - Parque Ibirapeura park/photo.jpg",
                 "Download/another.folder./notes.txt")
        if os.name == "nt":
            for name in (names[0], names[2]):
                with self.assertRaisesRegex(ValueError, "Windows cannot safely preserve"):
                    relative(name)
            # Do not silently trim the name and overwrite another Windows file.
            self.phone.write(names[1], b"original")
            self.both()
            before = self.phone.state.all()
            self.drive.files[names[0]] = b"distinct"
            with self.assertRaisesRegex(ValueError, "Windows cannot safely preserve"):
                self.phone.sync()
            self.assertEqual(self.phone.read(names[1]), b"original")
            self.assertEqual(self.phone.state.all(), before)
            return
        for i, name in enumerate(names):
            self.phone.write(name, str(i).encode())
        self.both()
        self.assertEqual(self.pc.files(), set(names))
        for i, name in enumerate(names):
            self.assertEqual(self.pc.read(name), str(i).encode())
            self.assertIn(name, self.pc.state.all())
        self.assertEqual(self.pc.sync(), {})

    def test_redirected_directory_does_not_redirect_download_or_get_skipped(self):
        outside = os.path.join(self.base, "outside")
        os.makedirs(outside)
        target = os.path.join(outside, "keep.jpg")
        with open(target, "wb") as f:
            f.write(b"original")
        try:
            os.symlink(outside, os.path.join(self.phone.root, "redirect"), target_is_directory=True)
        except (OSError, NotImplementedError) as e:
            self.skipTest(f"Creating a symbolic link not available: {e}")
        lf = LocalFS(self.phone.root, self.phone.db)
        with self.assertRaises(OSError):
            lf.temp_path("redirect/keep.jpg")
        with self.assertRaises(OSError):
            lf.scan()
        with open(target, "rb") as f:
            self.assertEqual(f.read(), b"original")

    def test_new_files_reach_every_device(self):
        self.phone.write("IMG_1.jpg", b"one")
        self.pc.write("Holiday/IMG_2.jpg", b"two")
        self.both()
        self.assertEqual(self.pc.files(), {"IMG_1.jpg", "Holiday/IMG_2.jpg"})
        self.assertEqual(self.phone.files(), self.pc.files())

    def test_identical_files_on_both_sides_are_not_copied_again(self):
        for d in (self.pc, self.phone):
            d.write("IMG_1.jpg", b"same picture")
        self.pc.sync()          # uploads once
        self.phone.sync()       # MD5 matches Drive -> just recorded
        self.assertEqual(self.drive.uploads, 1)
        self.assertEqual(self.drive.downloads, 0)
        self.assertEqual(self.phone.files(), {"IMG_1.jpg"})

    def test_import_keeps_both_edits_and_avoids_existing_conflict_name(self):
        self.pc.write("pic.jpg", b"first")
        self.pc.sync()
        self.pc.write("pic.jpg", b"new version")
        self.pc.write("pic (conflict import 1).jpg", b"existing file")
        self.pc.sync(migration=True)
        self.assertEqual(self.pc.read("pic.jpg"), b"first")
        self.assertEqual(self.pc.read("pic (conflict import 1).jpg"), b"existing file")
        self.assertEqual(self.pc.read("pic (conflict import 2).jpg"), b"new version")
        self.assertEqual(self.drive.files, {p: self.pc.read(p) for p in self.pc.files()})
        self.assertEqual(self.pc.sync(), {})

    def test_second_run_does_nothing(self):
        self.pc.write("a.jpg", b"a")
        self.both()
        up, down = self.drive.uploads, self.drive.downloads
        self.both()
        self.assertEqual((self.drive.uploads, self.drive.downloads), (up, down))

    def test_delete_on_phone_deletes_on_pc(self):
        self.phone.write("a.jpg", b"a"); self.phone.write("b.jpg", b"b")
        self.phone.write("c.jpg", b"c"); self.phone.write("d.jpg", b"d")
        self.both()
        os.remove(os.path.join(self.phone.root, "a.jpg"))
        self.both()
        self.assertEqual(self.pc.files(), {"b.jpg", "c.jpg", "d.jpg"})
        self.assertIn("a.jpg", self.drive.trashed)

    def test_delete_on_pc_deletes_on_phone(self):
        for n in "abcd":
            self.pc.write(f"{n}.jpg", n.encode())
        self.both()
        os.remove(os.path.join(self.pc.root, "b.jpg"))
        self.both()
        self.assertEqual(self.phone.files(), {"a.jpg", "c.jpg", "d.jpg"})

    def test_edit_propagates(self):
        self.pc.write("a.jpg", b"v1")
        self.both()
        self.phone.write("a.jpg", b"v2 edited")
        self.both()
        self.assertEqual(self.pc.read("a.jpg"), b"v2 edited")

    def test_failed_download_preserves_original_and_history(self):
        self.pc.write("a.jpg", b"original")
        self.both()
        before = self.phone.state.all()
        self.pc.write("a.jpg", b"new version")
        self.pc.sync()

        def interrupted(entry, tmp):
            with open(tmp, "wb") as f:
                f.write(b"partial")
            raise OSError("simulated interrupted download")

        def corrupted(entry, tmp):
            with open(tmp, "wb") as f:
                f.write(b"bad version")  # same length as the new version

        for download in (interrupted, corrupted):
            with patch.object(self.drive, "download", side_effect=download):
                self.assertEqual(self.phone.sync().get("errors"), 1)
            self.assertEqual(self.phone.read("a.jpg"), b"original")
            self.assertEqual(self.phone.state.all(), before)
            self.assertEqual(self.phone.files(), {"a.jpg"})

        with patch("photosync.localfs.os.replace", side_effect=OSError("simulated replacement failure")):
            self.assertEqual(self.phone.sync().get("errors"), 1)
        self.assertEqual(self.phone.read("a.jpg"), b"original")
        self.assertEqual(self.phone.state.all(), before)
        self.assertEqual(self.phone.files(), {"a.jpg"})

        self.phone.sync()
        self.assertEqual(self.phone.read("a.jpg"), b"new version")
        self.assertEqual(self.phone.state.all(), self.pc.state.all())
        self.assertEqual(self.phone.files(), {"a.jpg"})

    def test_staging_files_are_unique_and_beside_destination(self):
        local = LocalFS(self.phone.root, self.phone.db)
        first = local.temp_path("album/a.jpg")
        second = local.temp_path("album/a.jpg")
        try:
            self.assertNotEqual(first, second)
            self.assertEqual(os.path.dirname(first), os.path.dirname(local.abspath("album/a.jpg")))
            self.assertEqual(local.scan(), {})
        finally:
            os.unlink(first)
            os.unlink(second)

    def test_edit_on_both_keeps_both(self):
        self.pc.write("a.jpg", b"v1")
        self.both()
        self.pc.write("a.jpg", b"pc edit")
        self.phone.write("a.jpg", b"phone edit")
        self.pc.sync(); self.phone.sync(); self.pc.sync()
        files = self.phone.files()
        self.assertEqual(len(files), 2)
        self.assertEqual(self.phone.files(), self.pc.files())
        contents = {self.phone.read(f) for f in files}
        self.assertEqual(contents, {b"pc edit", b"phone edit"})

    def test_rename_is_a_move_not_a_reupload(self):
        self.pc.write("IMG_5.jpg", b"big photo")
        for n in "wxyz":
            self.pc.write(f"{n}.jpg", n.encode())
        self.both()
        up, down = self.drive.uploads, self.drive.downloads
        os.makedirs(os.path.join(self.pc.root, "Album"))
        os.rename(os.path.join(self.pc.root, "IMG_5.jpg"), os.path.join(self.pc.root, "Album", "IMG_5.jpg"))
        self.both()
        self.assertEqual((self.drive.uploads, self.drive.downloads), (up, down))
        self.assertIn("Album/IMG_5.jpg", self.phone.files())
        self.assertNotIn("IMG_5.jpg", self.phone.files())

    def test_directory_listing_error_stops_sync(self):
        self.phone.write("album/a.jpg", b"photo")
        self.both()
        state_before = self.phone.state.all()
        with patch("photosync.localfs.os.scandir", side_effect=PermissionError("simulated read failure")):
            with self.assertRaisesRegex(OSError, "Incomplete local scan"):
                self.phone.sync()
        self.assertEqual(self.drive.files, {"album/a.jpg": b"photo"})
        self.assertEqual(self.phone.state.all(), state_before)
        self.assertEqual(self.drive.trashed, [])
        self.phone.sync()
        self.assertEqual(self.drive.files, {"album/a.jpg": b"photo"})

    def test_file_read_error_stops_sync(self):
        self.phone.write("a.jpg", b"photo")
        self.both()
        state_before = self.phone.state.all()
        self.phone.db.db.execute("DELETE FROM hashcache")
        self.phone.db.commit()
        with patch("photosync.localfs.hash_file", side_effect=PermissionError("simulated read failure")):
            with self.assertRaisesRegex(OSError, "Incomplete local scan"):
                self.phone.sync()
        self.assertEqual(self.drive.files, {"a.jpg": b"photo"})
        self.assertEqual(self.phone.state.all(), state_before)
        self.assertEqual(self.drive.trashed, [])
        self.phone.sync()
        self.assertEqual(self.drive.files, {"a.jpg": b"photo"})

    def test_file_changing_during_hash_stops_sync(self):
        from photosync.localfs import hash_file
        self.phone.write("a.jpg", b"photo")
        self.both()
        self.phone.db.db.execute("DELETE FROM hashcache")
        self.phone.db.commit()

        def changing_hash(path):
            result = hash_file(path)
            with open(path, "ab") as f:
                f.write(b"changed")
            return result

        with patch("photosync.localfs.hash_file", side_effect=changing_hash):
            with self.assertRaisesRegex(OSError, "File changed while hashing"):
                self.phone.sync()
        self.assertEqual(self.drive.files, {"a.jpg": b"photo"})
        self.assertEqual(self.drive.trashed, [])
        self.phone.sync()
        self.assertEqual(self.drive.files, {"a.jpg": b"photochanged"})

    def test_same_size_edit_after_scan_is_not_deleted(self):
        self.phone.write("a.jpg", b"original")
        self.both()
        local = LocalFS(self.phone.root, self.phone.db)
        local.scan()
        path = local.abspath("a.jpg")
        before = os.stat(path)
        with open(path, "wb") as f:
            f.write(b"changed!")
        os.utime(path, ns=(before.st_atime_ns, before.st_mtime_ns))
        with self.assertRaisesRegex(OSError, "changed since scan"):
            local.trash("a.jpg")
        self.assertEqual(self.phone.read("a.jpg"), b"changed!")

    def test_new_file_during_download_is_not_overwritten(self):
        self.pc.write("a.jpg", b"remote")
        self.pc.sync()
        local = LocalFS(self.phone.root, self.phone.db)
        L = local.scan()
        R = self.drive.list_all()
        actions = plan(L, R, self.phone.state.all(), self.phone.state.md5s())
        self.phone.write("a.jpg", b"created while syncing")
        self.assertEqual(execute(actions, local, self.drive, self.phone.state, "phone", "x", lambda _: None), {"errors": 1})
        self.assertEqual(self.phone.read("a.jpg"), b"created while syncing")
        self.assertNotIn("a.jpg", self.phone.state.all())

    def test_mass_delete_is_blocked(self):
        for i in range(40):
            self.phone.write(f"{i}.jpg", str(i).encode())
        self.both()
        for i in range(40):
            os.remove(os.path.join(self.phone.root, f"{i}.jpg"))
        with self.assertRaises(MassDeleteError):
            self.phone.sync()
        self.assertEqual(len(self.drive.files), 40)
        # Explicit one-shot approval still permits the intended deletion.
        counts = self.phone.sync(safety=False)
        self.assertEqual(counts.get("delete_remote"), 40)
        self.assertEqual(self.drive.files, {})

    def test_independent_deletion_limits_and_plan_approval(self):
        actions = [Action("delete_remote", f"album/{i}.jpg") for i in range(21)]
        victims = {a.path: Entry("sha" + a.path, 10, 123, a.path, "md5") for a in actions}
        with self.assertRaises(MassDeleteError):
            check_safety(actions, 100000, 20, .25)
        with self.assertRaises(MassDeleteError):
            check_safety(actions[:2], 3, 20, .25)
        check_safety(actions[:1], 1, 20, .25)
        check_safety(actions[:20], 1000, 20, .25)
        token = deletion_token(actions, {}, victims, "nas")
        self.assertEqual(token, deletion_token(list(reversed(actions)), {}, victims, "nas"))
        self.assertNotEqual(token, deletion_token(actions, {}, victims, "nasfiles"))
        self.assertNotEqual(token, deletion_token(actions[:20], {}, victims, "nas"))
        victims[actions[0].path].hash = "edited"
        self.assertNotEqual(token, deletion_token(actions, {}, victims, "nas"))

    @unittest.skipIf(sys.platform == "win32", "Windows uses the Recycle Bin")
    def test_deleted_files_go_to_trash_not_gone(self):
        for n in "abcd":
            self.pc.write(f"{n}.jpg", n.encode())
        self.both()
        os.remove(os.path.join(self.pc.root, "a.jpg"))
        self.both()
        trash = os.path.join(self.phone.root, ".photosync-trash")
        found = [f for _, _, fs in os.walk(trash) for f in fs]
        self.assertEqual(found, ["a.jpg"])

    def test_drive_without_sha256_falls_back_to_md5(self):
        self.drive.md5_only = {"a.jpg", "b.jpg"}
        self.pc.write("a.jpg", b"a"); self.pc.write("b.jpg", b"b")
        self.phone.write("b.jpg", b"b")          # identical file already on the phone
        self.both()
        self.assertEqual(self.drive.uploads, 2)
        self.assertEqual(self.drive.downloads, 1)  # only a.jpg; b.jpg matched by MD5
        up, down = self.drive.uploads, self.drive.downloads
        self.both()                                # stable: no loop of re-uploads
        self.assertEqual((self.drive.uploads, self.drive.downloads), (up, down))
        self.phone.write("a.jpg", b"a edited")
        self.both()
        self.assertEqual(self.pc.read("a.jpg"), b"a edited")
        # rename and delete must still be recognised for files Drive reports only by MD5
        up, down = self.drive.uploads, self.drive.downloads
        self.drive.md5_only.add("moved/b.jpg")
        os.makedirs(os.path.join(self.pc.root, "moved"))
        os.rename(os.path.join(self.pc.root, "b.jpg"), os.path.join(self.pc.root, "moved", "b.jpg"))
        self.both()
        self.assertEqual((self.drive.uploads, self.drive.downloads), (up, down))
        self.assertIn("moved/b.jpg", self.phone.files())
        os.remove(os.path.join(self.phone.root, "a.jpg"))
        self.both()
        self.assertNotIn("a.jpg", self.pc.files())
        self.assertEqual((self.drive.uploads, self.drive.downloads), (up, down))

    def test_plan_table(self):
        e = lambda m: Entry(m)
        cases = [
            ({"p": e("1")}, {"p": e("1")}, {}, "record"),
            ({"p": e("1")}, {"p": e("2")}, {}, "conflict"),
            ({"p": e("1")}, {"p": e("2")}, {"p": "1"}, "download"),
            ({"p": e("2")}, {"p": e("1")}, {"p": "1"}, "upload"),
            ({"p": e("2")}, {"p": e("3")}, {"p": "1"}, "conflict"),
            ({"p": e("1")}, {}, {}, "upload"),
            ({"p": e("1")}, {}, {"p": "1"}, "delete_local"),
            ({"p": e("2")}, {}, {"p": "1"}, "upload"),
            ({}, {"p": e("1")}, {}, "download"),
            ({}, {"p": e("1")}, {"p": "1"}, "delete_remote"),
            ({}, {"p": e("2")}, {"p": "1"}, "download"),
            ({}, {}, {"p": "1"}, "forget"),
        ]
        for L, R, S, want in cases:
            self.assertEqual([a.kind for a in plan(L, R, S)], [want], (L, R, S))


if __name__ == "__main__":
    unittest.main(verbosity=2)
