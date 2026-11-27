"""SQLite store: last-synced SHA-256 per path, plus a hash cache so unchanged
files are not re-hashed on every run."""
import sqlite3


class State:
    def __init__(self, db_path: str):
        self.db = sqlite3.connect(db_path)
        self.db.execute("CREATE TABLE IF NOT EXISTS synced (path TEXT PRIMARY KEY, hash TEXT NOT NULL, md5 TEXT)")
        self.db.execute("CREATE TABLE IF NOT EXISTS hashcache (path TEXT PRIMARY KEY, size INTEGER, "
                        "mtime_ns INTEGER, sha256 TEXT, md5 TEXT)")
        self.db.commit()

    # --- last-synced state ---
    def all(self) -> dict:
        return dict(self.db.execute("SELECT path, hash FROM synced"))

    def md5s(self) -> dict:
        return dict(self.db.execute("SELECT path, md5 FROM synced"))

    def set(self, path: str, h: str, md5: str = None):
        self.db.execute("INSERT OR REPLACE INTO synced VALUES (?, ?, ?)", (path, h, md5))

    def remove(self, path: str):
        self.db.execute("DELETE FROM synced WHERE path = ?", (path,))

    # --- hash cache ---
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
