"""End-to-end: the real `photosync sync` code path against the simulated NAS,
plus one unreachable target that must not stop the other."""
import importlib
import json
import os
import shutil
import sys
import tempfile
import unittest
from unittest.mock import patch

HERE = os.path.dirname(__file__)
sys.path.insert(0, os.path.join(HERE, ".."))
sys.path.insert(0, HERE)
import fake_synology as F  # noqa: E402


class CliTest(unittest.TestCase):
    def test_exact_approval_does_not_authorize_another_target(self):
        from test_sync import FakeDrive
        from photosync.engine import MassDeleteError
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {"LOCALAPPDATA": os.path.join(tmp, "appdata")}):
            cli = importlib.import_module("cli")
            importlib.reload(cli)
            photo = os.path.join(tmp, "photos")
            files = os.path.join(tmp, "files")
            for root in (photo, files):
                os.makedirs(root)
                for i in range(4):
                    with open(os.path.join(root, f"{i}.jpg"), "wb") as f:
                        f.write(str(i).encode())
            cfg = cli.load_config()
            cfg.update(local_folder=photo, files_local_folder=files)
            a, b = FakeDrive(), FakeDrive()
            targets = [("PhotoSync NAS", "nas", lambda _: a),
                       ("FoneSync NAS", "nasfiles", lambda _: b)]
            with patch.object(cli, "targets", return_value=targets):
                cli.sync_once(cfg)
                for root in (photo, files):
                    for i in (0, 1):
                        os.unlink(os.path.join(root, f"{i}.jpg"))
                with self.assertRaises(MassDeleteError):
                    cli.sync_once(cfg)
                self.assertEqual(len(a.files), 4)
                self.assertEqual(len(b.files), 4)
                pending = {}
                cli.sync_once(cfg, dry_run=True, preview_log=lambda _: None, approval_requests=pending)
                self.assertEqual(set(pending), {"nas", "nasfiles"})
                self.assertEqual((pending["nas"].local_count, pending["nas"].remote_count), (0, 2))
                self.assertEqual(pending["nasfiles"].library, "FoneSync")
                self.assertEqual(pending["nas"].target, "Synology NAS")
                stale = pending["nas"][1]
                os.unlink(os.path.join(photo, "2.jpg"))
                with self.assertRaises(MassDeleteError):
                    cli.sync_once(cfg, approved_plan=("nas", stale))
                self.assertEqual(len(a.files), 4)
                pending = {}
                cli.sync_once(cfg, dry_run=True, preview_log=lambda _: None, approval_requests=pending)
                with self.assertRaises(MassDeleteError):  # FoneSync is still blocked
                    cli.sync_once(cfg, approved_plan=("nas", pending["nas"][1]))
                self.assertEqual(set(a.files), {"3.jpg"})
                self.assertEqual(len(b.files), 4)

    def test_sync_command_with_nas(self):
        tmp = tempfile.mkdtemp()
        try:
            os.environ["LOCALAPPDATA"] = os.path.join(tmp, "appdata")
            cli = importlib.import_module("cli")
            importlib.reload(cli)
            srv = F.start()
            F.reset()
            from photosync import nas as N, secret
            N.QC_URL = f"http://127.0.0.1:{srv.server_port}/qc/{{}}"
            N.QC_GLOBAL = f"http://127.0.0.1:{srv.server_port}/Serv.php"
            N.QC_SCHEME = "http"
            pc = os.path.join(tmp, "pc")
            os.makedirs(os.path.join(pc, "DCIM", "Camera"))
            with open(os.path.join(pc, "DCIM", "Camera", "a.jpg"), "wb") as f:
                f.write(b"photo a")
            cfg = cli.load_config()
            cfg.update(local_folder=pc, google_enabled=True, nas_enabled=True, nas_quickconnect_id="myid",
                       nas_user="photo", nas_password=secret.protect("secret"))
            cli.setup_logging(console=False)
            # Google has no key/sign-in here, so it fails - the NAS must still sync
            cli.sync_once(cfg)
            self.assertIn("/photo/PhotoSync/DCIM/Camera/a.jpg", F.FILES)
            progress_path = os.path.join(cli.APP_DIR, "sync-progress.json")
            with open(progress_path, encoding="utf-8") as f:
                progress = json.load(f)
            self.assertEqual(progress["status"], "incomplete")
            self.assertEqual(progress["targets"]["google"]["status"], "error")
            self.assertEqual(progress["targets"]["nas"]["status"], "complete")
            self.assertEqual(progress["targets"]["nas"]["completed"], 1)
            self.assertEqual(progress["targets"]["nas"]["uploaded"], len(b"photo a"))
            health_path = os.path.join(cli.APP_DIR, "sync-health.json")
            with open(health_path, encoding="utf-8") as f:
                report = json.load(f)
            self.assertEqual(len(report["issues"]), 1)  # intentionally invalid JPEG
            self.assertTrue(report["targets"]["nas"]["success"])
            self.assertIsNone(report["targets"]["google"]["success"])
            F.FILES["/photo/PhotoSync/DCIM/Camera/b.jpg"] = {"data": b"from phone", "mtime": 1700000000}
            cli.sync_once(cfg)
            with open(os.path.join(pc, "DCIM", "Camera", "b.jpg"), "rb") as f:
                self.assertEqual(f.read(), b"from phone")
            self.assertEqual(int(os.path.getmtime(os.path.join(pc, "DCIM", "Camera", "b.jpg"))), 1700000000)
            with open(progress_path, encoding="utf-8") as f:
                progress = json.load(f)
            nas = progress["targets"]["nas"]
            self.assertEqual(nas["matching"], 1)
            self.assertEqual(nas["planned"], 1)
            self.assertEqual(nas["completed"], 1)
            self.assertEqual(nas["downloaded"], len(b"from phone"))
            with open(health_path, encoding="utf-8") as f:
                before_preview = f.read()
            cli.sync_once(cfg, dry_run=True, preview_log=lambda _: None)
            with open(health_path, encoding="utf-8") as f:
                self.assertEqual(f.read(), before_preview)
            with open(progress_path, encoding="utf-8") as f:
                self.assertEqual(json.load(f), progress)
            with open(os.path.join(cli.APP_DIR, "photosync.log"), encoding="utf-8") as log_file:
                log = log_file.read()
            self.assertIn("[Google Drive] sync failed", log)
            self.assertIn("[NAS] upload: DCIM/Camera/a.jpg", log)
            # Both paths have sync history. Migration must restore each missing side.
            cfg.update(migration_mode=True, google_enabled=False)
            os.remove(os.path.join(pc, "DCIM", "Camera", "a.jpg"))
            F.FILES.pop("/photo/PhotoSync/DCIM/Camera/b.jpg")
            lines = []
            cli.sync_once(cfg, dry_run=True, preview_log=lines.append)
            self.assertIn("Migration mode", "".join(lines))
            self.assertFalse(any("delete_" in line for line in lines))
            cli.sync_once(cfg)
            self.assertEqual(F.FILES["/photo/PhotoSync/DCIM/Camera/b.jpg"]["data"], b"from phone")
            with open(os.path.join(pc, "DCIM", "Camera", "a.jpg"), "rb") as f:
                self.assertEqual(f.read(), b"photo a")
            cfg["migration_mode"] = False
            cli.sync_once(cfg)
            with open(progress_path, encoding="utf-8") as f:
                self.assertEqual(json.load(f)["targets"]["nas"]["planned"], 0)
            # Existing index and cache both describe the old bytes.
            F.FILES["/photo/PhotoSync/DCIM/Camera/a.jpg"]["data"] = b"photo z"
            cfg["migration_mode"] = True
            cli.sync_once(cfg)
            self.assertEqual(F.FILES["/photo/PhotoSync/DCIM/Camera/a (conflict import 1).jpg"]["data"], b"photo a")
            with open(os.path.join(pc, "DCIM", "Camera", "a.jpg"), "rb") as f:
                self.assertEqual(f.read(), b"photo z")
        finally:
            shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    unittest.main(verbosity=2)
