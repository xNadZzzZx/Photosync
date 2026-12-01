"""Local-only import history. No extra copies or synchronization metadata."""
import os
import sqlite3
import time

FILENAME = "gallery-imports.db"


def library_key(root):
    return os.path.normcase(os.path.abspath(root))


def connect_history(path):
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    conn = sqlite3.connect(path, timeout=15)
    try:
        with conn:
            conn.execute("""CREATE TABLE IF NOT EXISTS imports (
                seq INTEGER PRIMARY KEY AUTOINCREMENT,
                root TEXT NOT NULL, path TEXT NOT NULL,
                size INTEGER NOT NULL, stamp INTEGER NOT NULL,
                imported_ns INTEGER NOT NULL, UNIQUE(root, path))""")
        return conn
    except BaseException:
        conn.close()
        raise


def record_import(conn, root, relative, st):
    """Call only after publishing the complete file; order by sequence, not EXIF."""
    with conn:
        conn.execute("""INSERT OR REPLACE INTO imports(root,path,size,stamp,imported_ns)
            VALUES(?,?,?,?,?)""",
            (library_key(root), relative, st.st_size, st.st_mtime_ns, time.time_ns()))


def read_imports(path, root):
    if not os.path.isfile(path):
        return {}
    conn = sqlite3.connect(path, timeout=15)
    try:
        return {p: (size, stamp, seq, imported_ns)
                for p, size, stamp, seq, imported_ns in conn.execute(
                    "SELECT path,size,stamp,seq,imported_ns FROM imports WHERE root=?", (library_key(root),))}
    finally:
        conn.close()
