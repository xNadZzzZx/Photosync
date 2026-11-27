"""SQLite store: last-synced MD5 per path, plus an MD5 cache so unchanged
files are not re-hashed on every run."""
import sqlite3


class State:
    def __init__(self, db_path: str):
        self.db = sqlite3.connect(db_path)
        self.db.execute("CREATE TABLE IF NOT EXISTS synced (path TEXT PRIMARY KEY, md5 TEXT NOT NULL)")
        self.db.execute("CREATE TABLE IF NOT EXISTS md5cache (path TEXT PRIMARY KEY, size INTEGER, mtime_ns INTEGER, md5 TEXT)")
        self.db.commit()

    # --- last-synced state ---
    def all(self) -> dict:
        return dict(self.db.execute("SELECT path, md5 FROM synced"))

    def set(self, path: str, md5: str):
        self.db.execute("INSERT OR REPLACE INTO synced VALUES (?, ?)", (path, md5))

    def remove(self, path: str):
        self.db.execute("DELETE FROM synced WHERE path = ?", (path,))

    # --- md5 cache ---
    def cached_md5(self, path: str, size: int, mtime_ns: int):
        row = self.db.execute("SELECT size, mtime_ns, md5 FROM md5cache WHERE path = ?", (path,)).fetchone()
        if row and row[0] == size and row[1] == mtime_ns:
            return row[2]
        return None

    def cache_md5(self, path: str, size: int, mtime_ns: int, md5: str):
        self.db.execute("INSERT OR REPLACE INTO md5cache VALUES (?, ?, ?, ?)", (path, size, mtime_ns, md5))

    def prune_cache(self, keep: set):
        for (p,) in self.db.execute("SELECT path FROM md5cache").fetchall():
            if p not in keep:
                self.db.execute("DELETE FROM md5cache WHERE path = ?", (p,))

    def commit(self):
        self.db.commit()
