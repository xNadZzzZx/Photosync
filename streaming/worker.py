"""PhotoSync private playback copies. Mount originals read-only."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time

SOURCE = Path("/originals")
CACHE = Path("/streams")
LIMIT = int(os.getenv("CACHE_GB", "30")) * 10**9
RESERVE = int(os.getenv("RESERVE_GB", "15")) * 10**9
FF = os.getenv("FFMPEG", "ffmpeg")
RATES = {480: 700, 720: 1800, 1080: 3800}
LEVELS = [int(x) for x in os.getenv("QUALITY", "720,480").split(",")]
if not set(LEVELS) <= RATES.keys() or LIMIT <= 0 or RESERVE < 0:
    raise ValueError("Check quality and disk limits")
VIDEO = {".mp4", ".mov", ".mkv", ".3gp", ".avi", ".m4v", ".webm"}
MANAGED = re.compile(r"v1-[0-9a-f]{32}-(480|720|1080)p\.mp4")


def signature(p):
    stat = p.stat()
    return [stat.st_ino, stat.st_size, stat.st_mtime_ns, stat.st_ctime_ns]


def inventory(old):
    items = {}
    def failed(error):
        raise error
    for root, dirs, names in os.walk(SOURCE, onerror=failed):
        dirs[:] = [d for d in dirs if not d.startswith((".", "#", "@"))
                   and d.lower() != "locked" and not (Path(root)/d).is_symlink()]
        for name in names:
            p = Path(root)/name
            if (name.startswith((".", "#", "@")) or p.suffix.lower() not in VIDEO
                    or p.is_symlink() or not p.is_file()):
                continue
            key = str(p.relative_to(SOURCE))
            sig = signature(p)
            prior = old.get(key, {})
            if prior.get("sig") == sig:
                items[key] = prior
                continue
            with p.open("rb") as f:
                digest = hashlib.file_digest(f, "md5").hexdigest()
            if signature(p) != sig:
                raise OSError("Busy source, retry later")
            items[key] = {"sig": sig, "md5": digest}
    return items


def convert(p, dest, q, sig, available):
    rate = RATES[q]
    # Fit the long and short edges, including autorotated phone clips. Never upscale.
    long = {480: 854, 720: 1280, 1080: 1920}[q]
    scale = (f"scale=w='min(iw,if(gte(iw,ih),{long},{q}))':"
             f"h='min(ih,if(gte(iw,ih),{q},{long}))':"
             "force_original_aspect_ratio=decrease:force_divisible_by=2,setsar=1")
    fd, tmp = tempfile.mkstemp(prefix=".encoding-", suffix=".mp4", dir=CACHE)
    os.close(fd)
    tmp = Path(tmp)
    try:
        # A file size limit in ffmpeg can silently truncate. Stop and discard instead.
        cmd = [FF, "-nostdin", "-v", "error", "-xerror", "-y", "-protocol_whitelist", "file",
               "-format_whitelist", "mov,matroska,webm,avi", "-threads", "2", "-i", str(p), "-map", "0:V:0", "-map", "0:a:0?",
               "-map_metadata", "-1", "-map_chapters", "-1", "-vf", scale,
               "-c:v", "libx264", "-threads", "2", "-preset", "veryfast", "-crf", "23",
               "-maxrate", f"{rate}k", "-bufsize", f"{2*rate}k", "-pix_fmt", "yuv420p",
               "-g", "60", "-c:a", "aac", "-b:a", "96k", "-ac", "2", "-movflags", "+faststart", str(tmp)]
        with subprocess.Popen(cmd, stderr=subprocess.DEVNULL) as proc:
            try:
                while proc.poll() is None:
                    if tmp.stat().st_size >= available or shutil.disk_usage(CACHE).free < RESERVE:
                        return 0
                    time.sleep(.25)
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait()
        if proc.returncode:
            raise OSError("Could not encode clip")
        size = tmp.stat().st_size
        if not 0 < size < min(sig[1], available) or signature(p) != sig or shutil.disk_usage(CACHE).free < RESERVE:
            return 0
        tmp.replace(dest)
        return size
    finally:
        tmp.unlink(missing_ok=True)


def run(once=False):
    if CACHE.resolve().is_relative_to(SOURCE.resolve()) or SOURCE.resolve().is_relative_to(CACHE.resolve()):
        raise ValueError("Use separate mounts")
    index = CACHE/".index.json"
    old = json.loads(index.read_text("utf8")) if index.exists() else {}
    items = inventory(old)
    if not items and old and not any(SOURCE.iterdir()) and not (SOURCE/".photosync-index.json").exists():
        raise OSError("Check original mount before clearing cache")
    pending = CACHE/".index.tmp"
    pending.write_text(json.dumps(items), encoding="utf8")
    pending.replace(index)
    wanted = {f"v1-{item['md5']}-{q}p.mp4" for item in items.values() for q in LEVELS}
    files = []
    for p in CACHE.iterdir():
        if p.is_symlink() or not p.is_file():
            continue
        if MANAGED.fullmatch(p.name):
            if p.name not in wanted:
                p.unlink()
            else:
                files.append(p)
        elif re.fullmatch(r"\.encoding-[a-z0-9_]+\.mp4", p.name):
            p.unlink()
    used = sum(p.stat().st_size for p in files)
    for p in sorted(files, key=lambda x: x.stat().st_mtime):
        if used <= LIMIT:
            break
        used -= p.stat().st_size
        p.unlink()
    made = failed = 0
    for key, item in sorted(items.items(), key=lambda x: -x[1]["sig"][2]):
        for q in LEVELS:
            if not once and not scheduled():
                return
            dest = CACHE/f"v1-{item['md5']}-{q}p.mp4"
            available = min(LIMIT-used, shutil.disk_usage(CACHE).free-RESERVE)
            if dest.exists() or dest.is_symlink() or available < 1024:
                continue
            try:
                size = convert(SOURCE/key, dest, q, item["sig"], available)
                used += size
                made += int(size > 0)
            except OSError:
                failed += 1
    print(f"Videos {len(items)}, created {made}, failed {failed}, cache {used} bytes", flush=True)


def scheduled():
    return 1 <= time.localtime().tm_hour < 6


if __name__ == "__main__":
    os.umask(0o077)
    if hasattr(os, "nice"):
        os.nice(10)
    last = None
    print("PhotoSync converter ready. Local time", time.ctime(), flush=True)
    first = os.getenv("INITIAL_RUN") == "1" and not (CACHE/".initialized").exists()
    while True:
        today = time.strftime("%Y-%m-%d")
        if (scheduled() and last != today) or first:
            try:
                run(once=not scheduled())
                (CACHE/".initialized").touch()
                first = False
                last = today
            except (OSError, ValueError) as error:
                print("Scan deferred", type(error).__name__, flush=True)
        time.sleep(600)
