"""Two-way sync through Proton Drive (with a stand-in for Proton's proton-drive tool)."""
import os
import shutil
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
from photosync.engine import plan, execute, skip_deleted  # noqa: E402
from photosync.localfs import LocalFS  # noqa: E402
from photosync.proton import Proton  # noqa: E402
from photosync.state import State  # noqa: E402

FAKE = os.path.join(os.path.dirname(__file__), "fake_proton.py")


class ProtonTests(unittest.TestCase):
    def setUp(self):
        self.base = tempfile.mkdtemp()
        self.cloud = os.path.join(self.base, "cloud")
        os.environ["FAKE_PROTON_DIR"] = self.cloud
        self.dbs = {}

    def tearDown(self):
        for st in self.dbs.values():
            st.close()
        shutil.rmtree(self.base, ignore_errors=True)

    def dev(self, name):
        root = os.path.join(self.base, name)
        os.makedirs(root, exist_ok=True)
        if name not in self.dbs:
            self.dbs[name] = State(os.path.join(self.base, name + ".db"))
        return root, self.dbs[name]

    def sync(self, name):
        root, st = self.dev(name)
        ts = st.target("proton")
        lf = LocalFS(root, st)
        r = Proton([sys.executable, FAKE], "/my-files/PhotoSync", ts, local_root=root)
        L, S = lf.scan(), ts.all()
        r.known = set(L) | set(S)
        R = r.list_all()
        actions = skip_deleted(plan(L, R, S, ts.md5s()), L, R, S, r.deleted_md5s())
        counts = execute(actions, lf, r, ts, name, "x", lambda m: None)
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
        t = time.time() - 3600
        os.utime(p, (t, t))

    def files(self, name):
        root, _ = self.dev(name)
        return {os.path.relpath(os.path.join(d, f), root).replace(os.sep, "/")
                for d, _, fs in os.walk(root) if ".photosync-trash" not in d for f in fs}

    def cloud_files(self):
        top = os.path.join(self.cloud, "my-files", "PhotoSync")
        return {os.path.relpath(os.path.join(d, f), top).replace(os.sep, "/")
                for d, _, fs in os.walk(top) for f in fs if not f.startswith(".")}

    def calls(self, word):
        with open(os.path.join(self.cloud, "calls.log")) as f:
            return sum(1 for line in f if word in line)

    def test_two_way(self):
        self.write("pc", "Camera/a.jpg", b"A" * 500)
        self.write("pc", "Holiday/b.jpg", b"B" * 700)
        self.assertEqual(self.sync("pc"), {"upload": 2})
        self.assertEqual(self.cloud_files(), {"Camera/a.jpg", "Holiday/b.jpg"})
        self.assertEqual(self.sync("tab"), {"download": 2})
        self.assertEqual(self.files("tab"), {"Camera/a.jpg", "Holiday/b.jpg"})
        self.assertEqual(self.sync("pc"), {})                       # nothing to do, nothing re-uploaded
        # the tablet deletes one, moves one, adds one
        root, _ = self.dev("tab")
        os.remove(os.path.join(root, "Camera", "a.jpg"))
        os.makedirs(os.path.join(root, "Best"))
        os.rename(os.path.join(root, "Holiday", "b.jpg"), os.path.join(root, "Best", "b2.jpg"))
        self.write("tab", "Camera/c.jpg", b"C" * 300)
        self.assertEqual(self.sync("tab"), {"delete_remote": 1, "move_remote": 1, "upload": 1})
        self.assertEqual(self.cloud_files(), {"Best/b2.jpg", "Camera/c.jpg"})
        self.assertTrue(os.listdir(os.path.join(self.cloud, "trash")))   # deleted = in Proton's trash
        self.assertEqual(self.sync("pc"), {"delete_local": 1, "move_local": 1, "download": 1})
        self.assertEqual(self.files("pc"), {"Best/b2.jpg", "Camera/c.jpg"})

    def test_new_device_reads_list_not_files(self):
        for i in range(4):
            self.write("pc", f"Camera/{i}.jpg", bytes([i + 1]) * 400)
        self.sync("pc")
        # a new device that already has the same photos: no downloads needed to compare them
        for i in range(4):
            self.write("phone", f"Camera/{i}.jpg", bytes([i + 1]) * 400)
        before = self.calls("download")
        self.assertEqual(self.sync("phone"), {})
        self.assertEqual(self.calls("download") - before, 1)     # just the shared list

    def test_deleted_elsewhere_not_uploaded_again(self):
        self.write("pc", "Camera/keep.jpg", b"K" * 300)
        self.write("pc", "Camera/gone.jpg", b"G" * 300)
        self.sync("pc")
        os.remove(os.path.join(self.dev("pc")[0], "Camera", "gone.jpg"))
        self.assertEqual(self.sync("pc"), {"delete_remote": 1})
        self.write("phone", "Camera/gone.jpg", b"G" * 300)
        self.write("phone", "Camera/new.jpg", b"N" * 300)
        self.assertEqual(self.sync("phone"), {"delete_local": 1, "upload": 1, "download": 1})
        self.assertEqual(self.cloud_files(), {"Camera/keep.jpg", "Camera/new.jpg"})


if __name__ == "__main__":
    unittest.main(verbosity=1)
