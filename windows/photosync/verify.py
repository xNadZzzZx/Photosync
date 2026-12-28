"""Read-only comparison of local libraries with Synology, independent of sync history."""
import os
from pathlib import Path

from .gallery_model import IMAGES, VIDEOS, is_link
from .localfs import hash_file, skipped


def decode_media(path):
    """Raise if a local image or video stream cannot be read."""
    ext = path.suffix[1:].lower()
    if ext in IMAGES:
        from PIL import Image, ImageSequence
        with Image.open(path) as image:
            image.verify()
        with Image.open(path) as image:
            for frame in ImageSequence.Iterator(image):
                frame.load()
    elif ext in VIDEOS:
        import av
        with av.open(str(path), mode="r", options={"protocol_whitelist": "file"}) as video:
            if not video.streams.video:
                raise ValueError("No video track")
            count = 0
            for frame in video.decode(video=0):
                if frame.is_corrupt:
                    raise ValueError("Damaged video frame")
                count += 1
            if not count:
                raise ValueError("No readable frames")
    else:
        return False
    return True


def verify_library(root, nas, progress=lambda message: None):
    root = Path(root)
    if not root.is_dir():
        raise FileNotFoundError(f"Library unavailable: {root}")

    issues = []
    matched = decoded = checked = 0
    progress("Reading Synology file list…")
    remaining = {rel: size for rel, size, _ in nas.inventory()}

    def scan_error(exc):
        raise exc  # a partial listing must never be reported as missing files

    for directory, dirs, names in os.walk(root, onerror=scan_error):
        dirs[:] = [d for d in dirs if not skipped(d) and not is_link(Path(directory) / d)]
        for name in sorted(names):
            if skipped(name):
                continue
            path = Path(directory) / name
            rel = path.relative_to(root).as_posix()
            size = remaining.pop(rel, None)
            checked += 1
            progress(f"Checking file {checked} · {rel}")
            try:
                if is_link(path) or not path.is_file():
                    raise ValueError("Link or special file")
                before = path.stat()
                if size is None:
                    issues.append(f"Missing on NAS · {rel}")
                elif before.st_size != size:
                    issues.append(f"Different size · {rel}")
                elif hash_file(path)[1] != nas.md5_of(nas._abs(rel)):
                    issues.append(f"Different contents · {rel}")
                elif path.stat().st_mtime_ns != before.st_mtime_ns:
                    issues.append(f"Changed during check · {rel}")
                else:
                    matched += 1
            except Exception as exc:
                issues.append(f"Comparison incomplete · {rel} · {exc}")
                continue
            try:
                decoded += int(decode_media(path))
            except Exception as exc:
                issues.append(f"Cannot decode or unsupported format · {rel} · {exc}")
    issues.extend(f"Missing on PC · {rel}" for rel in sorted(remaining))
    summary = (f"{checked} local files · {matched} matching NAS copies · "
               f"{decoded} local media decoded · {len(issues)} findings")
    return [summary, *issues]
