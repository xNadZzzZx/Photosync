"""Read-only comparison of local libraries with Synology, independent of sync history."""
import os
from collections import defaultdict
from pathlib import Path

from .gallery_model import IMAGES, VIDEOS, is_link
from .localfs import hash_file, skipped


def duplicate_report(libraries, progress=lambda message: None):
    """Compare distinct paths across shares. Collapse matching PC/NAS mirrors in each group."""
    sizes = defaultdict(list)
    problems = []
    for label, root, nas in libraries:
        progress(f"Listing {label}…")
        try:
            for rel, size, _ in nas.inventory():
                if size and not skipped(Path(rel).name):
                    sizes[size].append((label, rel, nas, None))
        except Exception as exc:
            problems.append(f"{label} NAS listing incomplete · {exc}")
        def on_error(exc):
            problems.append(f"{label} PC listing incomplete · {exc}")
        for directory, dirs, names in os.walk(root, onerror=on_error):
            for name in dirs[:]:
                try:
                    if not skipped(name) and not is_link(Path(directory) / name):
                        continue
                except OSError as exc:
                    on_error(exc)
                dirs.remove(name)
            for name in names:
                if skipped(name):
                    continue
                path = Path(directory) / name
                try:
                    if is_link(path) or not path.is_file():
                        continue
                    size = path.stat().st_size
                    if size:
                        sizes[size].append((label, path.relative_to(root).as_posix(), None, path))
                except OSError as exc:
                    on_error(exc)

    lines = []
    groups = checked = 0
    for size, candidates in sorted(sizes.items(), reverse=True):
        if len({(label, rel) for label, rel, _, _ in candidates}) < 2:
            continue
        hashes = defaultdict(lambda: defaultdict(list))
        for label, rel, nas, path in candidates:
            checked += 1
            side = "NAS" if nas is not None else "PC"
            progress(f"Checking duplicate candidate {checked} · {side} · {rel}")
            try:
                if nas is not None:
                    digest = nas.file_sha256(rel, size)
                else:
                    before = path.stat()
                    digest = hash_file(path)[0]
                    after = path.stat()
                    if before.st_size != size or after.st_size != size or before.st_mtime_ns != after.st_mtime_ns:
                        raise OSError("File changed during scan")
                hashes[digest][(label, rel)].append(side)
            except Exception as exc:
                problems.append(f"Could not compare · {side} · {label}/{rel} · {exc}")
        for paths in hashes.values():
            if len(paths) < 2:
                continue
            groups += 1
            lines.append(f"\nGroup {groups} · {len(paths)} paths · {size:,} bytes each")
            for (label, rel), sides in sorted(paths.items()):
                lines.append(f"  {' + '.join(sorted(sides))} · {label}/{rel}")
    return [f"{groups} exact duplicate groups · {len(problems)} scan errors · no files changed",
            *problems, *lines]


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
