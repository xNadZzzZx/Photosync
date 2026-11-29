"""A stand-in for Proton's proton-drive tool: same commands and --json output, files kept in a folder
(FAKE_PROTON_DIR). /my-files is that folder; trash goes to a .trash folder next to it."""
import datetime
import hashlib
import json
import os
import shutil
import sys

ROOT = os.environ["FAKE_PROTON_DIR"]
FILES = os.path.join(ROOT, "my-files")
TRASH = os.path.join(ROOT, "trash")
LOG = os.path.join(ROOT, "calls.log")


def fail(msg):
    print(msg, file=sys.stderr)
    sys.exit(1)


def local(path):
    if not (path == "/my-files" or path.startswith("/my-files/")):
        fail(f"Path not supported: {path}")
    return os.path.join(FILES, *[p for p in path[len("/my-files"):].split("/") if p])


def node(p):
    st = os.stat(p)
    n = {"uid": p, "name": {"ok": True, "value": os.path.basename(p)},
         "type": "folder" if os.path.isdir(p) else "file",
         "modificationTime": datetime.datetime.fromtimestamp(st.st_mtime, datetime.timezone.utc).isoformat()}
    if n["type"] == "file":
        sha1 = hashlib.sha1(open(p, "rb").read()).hexdigest()
        n["activeRevision"] = {"claimedSize": st.st_size,
                               "claimedModificationTime": datetime.datetime.fromtimestamp(
                                   st.st_mtime, datetime.timezone.utc).isoformat().replace("+00:00", "Z"),
                               "claimedDigests": {"sha1": sha1, "sha1Verified": True}}
    return n


def main(argv):
    os.makedirs(FILES, exist_ok=True)
    os.makedirs(TRASH, exist_ok=True)
    with open(LOG, "a") as f:
        f.write(" ".join(argv) + "\n")
    args, opts, i = [], {}, 0
    while i < len(argv):
        a = argv[i]
        if a in ("--json", "-j", "-t", "--skip-thumbnails"):
            opts[a] = True
        elif a in ("-f", "-d", "--file-conflict-strategy", "--folder-conflict-strategy"):
            opts[a] = argv[i + 1]
            i += 1
        else:
            args.append(a)
        i += 1
    if args[:1] == ["version"]:
        print("proton-drive fake 0.0")
        return
    if args[:1] != ["filesystem"]:
        fail("unknown command")
    cmd, rest = args[1], args[2:]
    if cmd == "list":
        p = local(rest[0])
        if not os.path.isdir(p):
            fail(f"Node not found: {rest[0]}")
        print(json.dumps([node(os.path.join(p, n)) for n in sorted(os.listdir(p))]))
    elif cmd == "create-folder":
        parent = local(rest[0])
        if not os.path.isdir(parent):
            fail("Parent not found")
        os.makedirs(os.path.join(parent, rest[1]), exist_ok=True)
    elif cmd == "upload":
        *srcs, parent = rest
        dp = local(parent)
        if not os.path.isdir(dp):
            fail(f"Node not found: {parent}")
        for s in srcs:
            dst = os.path.join(dp, os.path.basename(s))
            if os.path.exists(dst) and opts.get("-f") != "create-new-revision":
                fail("conflict")
            shutil.copy2(s, dst)
    elif cmd == "download":
        *paths, folder = rest
        for p in paths:
            src = local(p)
            if not os.path.isfile(src):
                fail(f"Node not found: {p}")
            shutil.copy2(src, os.path.join(folder, os.path.basename(src)))
    elif cmd == "trash":
        for p in rest:
            src = local(p)
            if not os.path.exists(src):
                fail(f"Node not found: {p}")
            shutil.move(src, os.path.join(TRASH, os.path.basename(src) + "." + str(len(os.listdir(TRASH)))))
    elif cmd == "move":
        *srcs, parent = rest
        for s in srcs:
            src = local(s)
            shutil.move(src, os.path.join(local(parent), os.path.basename(src)))
    elif cmd == "rename":
        src = local(rest[0])
        os.rename(src, os.path.join(os.path.dirname(src), rest[1]))
    else:
        fail("unknown command " + cmd)


if __name__ == "__main__":
    main(sys.argv[1:])
