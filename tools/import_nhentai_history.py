"""Merge a self-nhentai SQLite history into a stopped, migrated Komga database."""

import argparse
from contextlib import closing
from datetime import datetime
from pathlib import Path
import sqlite3


def connect(path, writable=False):
    mode = "rw" if writable else "ro"
    return sqlite3.connect(f"{path.resolve(strict=True).as_uri()}?mode={mode}", uri=True)


def merge(history: Path, database: Path, apply=False):
    if history.samefile(database):
        raise ValueError("Expected separate history and Komga databases")
    with closing(connect(history)) as old:
        columns = {row[1] for row in old.execute("PRAGMA table_info(download_history)")}
        if "id" not in columns:
            raise ValueError("Missing download_history.id")
        column = "download_time" if "download_time" in columns else "NULL"
        rows = old.execute(f"SELECT id, {column} FROM download_history")
        legacy = {}
        invalid = 0
        for raw, timestamp in rows:
            text = str(raw).strip()
            if not text.isascii() or not text.isdecimal() or len(text) > 19 or not 0 < int(text) < 2**63:
                invalid += 1
                continue
            try:
                downloaded = datetime.fromisoformat(str(timestamp)).isoformat(" ")
            except ValueError:
                downloaded = None
            legacy[int(text)] = downloaded

    with closing(connect(database, apply)) as target, target:
        target.execute("BEGIN IMMEDIATE" if apply else "BEGIN")
        existing = {row[0] for row in target.execute("SELECT GALLERY_ID FROM NHENTAI_HISTORY")}
        library = {row[0] for row in target.execute("SELECT GALLERY_ID FROM NHENTAI_LIBRARY_SOURCE")}
        missing = (legacy.keys() | library) - existing
        if apply:
            target.executemany(
                "INSERT OR IGNORE INTO NHENTAI_HISTORY (GALLERY_ID, DOWNLOADED_AT) "
                "VALUES (?, coalesce(?,CURRENT_TIMESTAMP))",
                ((item, legacy.get(item)) for item in sorted(missing)),
            )
        return dict(legacy=len(legacy), invalid=invalid, library=len(library),
                    shared=len(library & legacy.keys()), existing=len(existing),
                    added=len(missing), total=len(existing) + len(missing))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("history", type=Path)
    parser.add_argument("database", type=Path)
    parser.add_argument("--apply", action="store_true", help="Write missing IDs after backup and shutdown")
    args = parser.parse_args()
    print("Applied" if args.apply else "Dry run", merge(args.history, args.database, args.apply))
