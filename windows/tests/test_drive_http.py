"""Runs the real Drive client against a small fake Drive REST server."""
import hashlib
import http.server
import json
import os
import shutil
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch
import urllib.parse

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
from photosync import drive as D  # noqa: E402
from photosync.engine import plan, execute  # noqa: E402
from photosync.localfs import LocalFS  # noqa: E402
from photosync.state import State  # noqa: E402

FILES = {}      # id -> dict(name, parents, mimeType, data, trashed, modifiedTime)
SESSIONS = {}
NEXT = [0]


def new_id():
    NEXT[0] += 1
    return f"f{NEXT[0]}"


def meta(fid):
    f = FILES[fid]
    m = {"id": fid, "name": f["name"], "mimeType": f["mimeType"], "modifiedTime": f["modifiedTime"]}
    if f["mimeType"] != D.FOLDER:
        m.update(md5Checksum=hashlib.md5(f["data"]).hexdigest(), size=str(len(f["data"])))
        if not f["name"].startswith("nosha"):    # simulate Drive leaving SHA-256 out
            m["sha256Checksum"] = hashlib.sha256(f["data"]).hexdigest()
    return m


class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass

    def send(self, obj, code=200, headers=None):
        b = json.dumps(obj).encode()
        self.send_response(code)
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n) if n else b""

    def do_GET(self):
        u = urllib.parse.urlparse(self.path); q = urllib.parse.parse_qs(u.query)
        assert self.headers["Authorization"] == "Bearer TOKEN"
        if u.path == "/drive/v3/files":
            parent = q["q"][0].split("'")[1]
            parent = "ROOT" if parent == "root" else parent
            items = [meta(i) for i, f in FILES.items() if parent in f["parents"] and not f["trashed"]]
            return self.send({"files": items})
        fid = u.path.rsplit("/", 1)[1]
        if q.get("alt") == ["media"]:
            data = FILES[fid]["data"]
            self.send_response(200); self.send_header("Content-Length", str(len(data))); self.end_headers()
            return self.wfile.write(data)
        return self.send({"parents": FILES[fid]["parents"]})

    def do_POST(self):
        u = urllib.parse.urlparse(self.path); m = json.loads(self.body() or b"{}")
        if u.path == "/drive/v3/files":
            fid = new_id()
            FILES[fid] = dict(name=m["name"], parents=["ROOT" if p == "root" else p for p in m["parents"]],
                              mimeType=m["mimeType"], data=b"", trashed=False, modifiedTime="2026-01-01T00:00:00.000Z")
            return self.send({"id": fid})
        if u.path == "/upload/drive/v3/files":
            s = new_id(); SESSIONS[s] = (None, m)
            return self.send({}, headers={"Location": f"http://127.0.0.1:{PORT}/session/{s}"})

    def do_PATCH(self):
        u = urllib.parse.urlparse(self.path); q = urllib.parse.parse_qs(u.query); m = json.loads(self.body() or b"{}")
        fid = u.path.rsplit("/", 1)[1]
        if u.path.startswith("/upload/"):
            s = new_id(); SESSIONS[s] = (fid, m)
            return self.send({}, headers={"Location": f"http://127.0.0.1:{PORT}/session/{s}"})
        f = FILES[fid]
        if "trashed" in m: f["trashed"] = m["trashed"]
        if "name" in m: f["name"] = m["name"]
        if "addParents" in q:
            f["parents"] = [p for p in f["parents"] if p not in q["removeParents"][0].split(",")] + [q["addParents"][0]]
        return self.send({"id": fid})

    def do_PUT(self):
        s = self.path.rsplit("/", 1)[1]; fid, m = SESSIONS.pop(s); data = self.body()
        if fid is None:
            fid = new_id()
            FILES[fid] = dict(name=m["name"], parents=m["parents"], mimeType="image/jpeg", trashed=False)
        FILES[fid]["data"] = data
        FILES[fid]["modifiedTime"] = m.get("modifiedTime", "2026-01-01T00:00:00.000Z")
        return self.send(meta(fid))


class FakeAuth:
    token = {}
    def access_token(self): return "TOKEN"


class DriveHttpTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        global PORT
        cls.srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), H)
        PORT = cls.srv.server_port
        threading.Thread(target=cls.srv.serve_forever, daemon=True).start()
        D.API = f"http://127.0.0.1:{PORT}/drive/v3"
        D.UPLOAD_API = f"http://127.0.0.1:{PORT}/upload/drive/v3"

    def test_cloud_filename_with_separator_rejected(self):
        client = D.Drive(FakeAuth(), "PhotoSync")
        client.root_id = "ROOT"
        bad = {"name": "folder/photo.jpg", "mimeType": "image/jpeg",
               "md5Checksum": "abc", "id": "bad"}
        with patch.object(client, "_children", return_value=[bad]):
            with self.assertRaises(ValueError):
                client.list_all()

    def test_round_trip(self):
        base = tempfile.mkdtemp()
        try:
            pc, phone = os.path.join(base, "pc"), os.path.join(base, "phone")
            os.makedirs(os.path.join(pc, "Trip")); os.makedirs(phone)
            with open(os.path.join(pc, "Trip", "IMG_1.jpg"), "wb") as f: f.write(b"x" * 300_000)
            with open(os.path.join(phone, "IMG_2.jpg"), "wb") as f: f.write(b"phone pic")
            with open(os.path.join(phone, "nosha.jpg"), "wb") as f: f.write(b"md5 only")

            def sync(root, name):
                db = State(os.path.join(base, name + ".db"))
                st = db.target("google")
                lf = LocalFS(root, db); dr = D.Drive(FakeAuth(), "PhotoSync/Camera")
                return execute(plan(lf.scan(), dr.list_all(), st.all(), st.md5s()), lf, dr, st, name, "x", lambda m: None)

            self.assertEqual(sync(pc, "pc").get("upload"), 1)
            c = sync(phone, "phone")
            self.assertEqual((c.get("upload"), c.get("download"), c.get("errors")), (2, 1, None))
            self.assertEqual(sync(pc, "pc").get("download"), 2)
            self.assertEqual(sync(phone, "phone"), {})      # nothing left to do, incl. the MD5-only file
            self.assertEqual(sync(pc, "pc"), {})
            with open(os.path.join(phone, "Trip", "IMG_1.jpg"), "rb") as f:
                self.assertEqual(f.read(), b"x" * 300_000)
            # MD5-only file renamed on the phone -> still a move, then deleted on the PC
            os.rename(os.path.join(phone, "nosha.jpg"), os.path.join(phone, "nosha-renamed.jpg"))
            self.assertEqual(sync(phone, "phone"), {"move_remote": 1})
            self.assertEqual(sync(pc, "pc"), {"move_local": 1})
            os.remove(os.path.join(pc, "nosha-renamed.jpg"))
            self.assertEqual(sync(pc, "pc"), {"delete_remote": 1})
            self.assertEqual(sync(phone, "phone"), {"delete_local": 1})
            # rename on phone -> Drive move, then PC follows
            os.rename(os.path.join(phone, "IMG_2.jpg"), os.path.join(phone, "Trip", "renamed.jpg"))
            self.assertEqual(sync(phone, "phone").get("move_remote"), 1)
            self.assertEqual(sync(pc, "pc").get("move_local"), 1)
            self.assertTrue(os.path.exists(os.path.join(pc, "Trip", "renamed.jpg")))
            # nested Drive folders were created once
            folders = [f["name"] for f in FILES.values() if f["mimeType"] == D.FOLDER]
            self.assertEqual(sorted(folders), ["Camera", "PhotoSync", "Trip"])
        finally:
            shutil.rmtree(base, ignore_errors=True)


if __name__ == "__main__":
    unittest.main(verbosity=2)
