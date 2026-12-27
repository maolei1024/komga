import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

from import_nhentai_history import merge


class IntakeHistoryTest(unittest.TestCase):
    def test_preview_apply_and_repeat_preserve_removed_books(self):
        migration = (Path(__file__).resolve().parents[1] / "komga/src/flyway/resources/db/migration/sqlite"
                     / "V20261226120000__nhentai_intake.sql")
        with tempfile.TemporaryDirectory() as temp:
            history = Path(temp) / "old.sqlite"
            database = Path(temp) / "new.sqlite"
            old = sqlite3.connect(history)
            old.executescript("""
                CREATE TABLE download_history(id text, download_time text);
                INSERT INTO download_history VALUES ('1','2025-01-02 12:00:00'),('2',NULL),('2',NULL),('bad',NULL);
            """)
            old.close()
            db = sqlite3.connect(database)
            db.execute("CREATE TABLE BOOK_ENRICHMENT_SOURCE(BOOK_ID text, INPUT_JSON text)")
            for i, site in [(2, "nhentai.net"), (3, "nhentai.net"), (4, "other.test")]:
                db.execute("INSERT INTO BOOK_ENRICHMENT_SOURCE VALUES(?, ?)",
                           (str(i), json.dumps(dict(galleryId=i, sourceUrl=f"https://{site}/g/{i}/"))))
            db.executescript(migration.read_text())
            db.close()
            expected = dict(legacy=2, invalid=1, library=2, shared=1, existing=2, added=1, total=3)
            self.assertEqual(merge(history, database), expected)
            self.assertEqual(merge(history, database, apply=True), expected)
            self.assertEqual(merge(history, database, apply=True)["added"], 0)
            db = sqlite3.connect(database)
            db.execute("""UPDATE BOOK_ENRICHMENT_SOURCE SET INPUT_JSON='{"galleryId":5,"sourceUrl":"https://nhentai.net/g/5/"}'""")
            db.execute("DELETE FROM BOOK_ENRICHMENT_SOURCE")
            self.assertEqual(db.execute("SELECT GALLERY_ID FROM NHENTAI_HISTORY ORDER BY 1").fetchall(),
                             [(1,), (2,), (3,), (5,)])
            db.close()
