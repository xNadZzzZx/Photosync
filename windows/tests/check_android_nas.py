"""JVM integration check. Pass the compiled classpath as the only argument."""
import subprocess
import sys
import tempfile

import fake_synology as fake


if __name__ == "__main__":
    server = fake.start()
    try:
        for mode in ("upload", "download", "roundtrip"):
            fake.reset()
            fake.CFG["damage_upload"] = mode == "upload"
            fake.CFG["damage_download"] = mode == "download"
            with tempfile.TemporaryDirectory() as folder:
                subprocess.run(["java", "-cp", sys.argv[1], "dev.photosync.app.NasVerification",
                                f"http://127.0.0.1:{server.server_port}", folder, mode],
                               check=True, timeout=90)
            assert fake.CFG["md5_tasks"] > 0
            if mode == "roundtrip":
                assert "/photo/PhotoSync/photo.jpg" not in fake.FILES
                assert fake.FILES["/photo/#recycle/PhotoSync/photo.jpg"]["data"] == b"edit"
                assert "/photo/PhotoSync/.photosync-devices/0123456789abcdef0123456789abcdef.json" in fake.FILES
            print(mode, "passed")
    finally:
        server.shutdown()
        server.server_close()
