"""SQLite store.

- hashcache: SHA-256/MD5 of local files by (size, mtime), shared by all targets,
  so unchanged files are never hashed twice.
- synced_<target>: last-synced hash per path, one table per sync target
  (google, nas), because each target is synced on its own.
- rcache_<target>: MD5 of files on a target that has no stored checksums
  (the NAS), by (size, mtime), so the NAS only computes each MD5 once.
"""
from __future__ import annotations
import re
import sqlite3


class State:
    def __init__(self, db_path: str):
        self.db = sqlite3.connect(db_path)
        self.db.execute("CREATE TABLE IF NOT EXISTS hashcache (path TEXT PRIMARY KEY, size INTEGER, "
                        "mtime_ns INTEGER, sha256 TEXT, md5 TEXT)")
        self.db.commit()

    def target(self, name: str) -> "TargetState":
        return TargetState(self.db, name)

    # --- local hash cache ---
    def cached_hash(self, path: str, size: int, mtime_ns: int):
        row = self.db.execute("SELECT size, mtime_ns, sha256, md5 FROM hashcache WHERE path = ?", (path,)).fetchone()
        if row and row[0] == size and row[1] == mtime_ns:
            return row[2], row[3]
        return None

    def cache_hash(self, path: str, size: int, mtime_ns: int, sha256: str, md5: str):
        self.db.execute("INSERT OR REPLACE INTO hashcache VALUES (?, ?, ?, ?, ?)", (path, size, mtime_ns, sha256, md5))

    def prune_cache(self, keep: set):
        for (p,) in self.db.execute("SELECT path FROM hashcache").fetchall():
            if p not in keep:
                self.db.execute("DELETE FROM hashcache WHERE path = ?", (p,))

    def commit(self):
        self.db.commit()

    def close(self):
        self.db.commit()
        self.db.close()


class TargetState:
    """Sync history with one target. This is the `state` object the engine uses."""

    def __init__(self, db, name: str):
        if not re.fullmatch(r"[a-z0-9_]+", name):
            raise ValueError(name)
        self.db, self.t, self.rc = db, f"synced_{name}", f"rcache_{name}"
        db.execute(f"CREATE TABLE IF NOT EXISTS {self.t} (path TEXT PRIMARY KEY, hash TEXT NOT NULL, md5 TEXT)")
        db.execute(f"CREATE TABLE IF NOT EXISTS {self.rc} (path TEXT PRIMARY KEY, size INTEGER, mtime INTEGER, md5 TEXT)")
        db.commit()

    def all(self) -> dict:
        return dict(self.db.execute(f"SELECT path, hash FROM {self.t}"))

    def md5s(self) -> dict:
        return dict(self.db.execute(f"SELECT path, md5 FROM {self.t}"))

    def set(self, path: str, h: str, md5: str = None):
        self.db.execute(f"INSERT OR REPLACE INTO {self.t} VALUES (?, ?, ?)", (path, h, md5))

    def remove(self, path: str):
        self.db.execute(f"DELETE FROM {self.t} WHERE path = ?", (path,))

    def commit(self):
        self.db.commit()

    # --- remote checksum cache (NAS) ---
    def remote_md5(self, path: str, size: int, mtime: int):
        row = self.db.execute(f"SELECT size, mtime, md5 FROM {self.rc} WHERE path = ?", (path,)).fetchone()
        return row[2] if row and row[0] == size and row[1] == mtime else None

    def cache_remote_md5(self, path: str, size: int, mtime: int, md5: str):
        self.db.execute(f"INSERT OR REPLACE INTO {self.rc} VALUES (?, ?, ?, ?)", (path, size, mtime, md5))

    def forget_remote(self, path: str):
        self.db.execute(f"DELETE FROM {self.rc} WHERE path = ?", (path,))
