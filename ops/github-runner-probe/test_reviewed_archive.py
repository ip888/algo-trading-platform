import hashlib
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

import release
import reviewed_archive as archive


class ReviewedArchiveTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name)/"db"
        self.backup = Path(tmp.name)/"backup"
        self.db = sqlite3.connect(self.path)
        self.addCleanup(self.db.close)
        self.db.executescript("""
            CREATE TABLE trades(id,broker,symbol,entry_client_order_id,entry_time,status);
            CREATE TABLE broker_entry_intents(broker,symbol,client_order_id,created_at);
            CREATE TABLE broker_exit_intents(broker,symbol,client_order_id,created_at);
            INSERT INTO trades VALUES(1,'alpaca','A','a','2026-01-01','CLOSED'),
                                     (2,'alpaca','B',NULL,'2026-01-02','CLOSED');
            INSERT INTO broker_entry_intents VALUES('alpaca','A','a','2026-01-01'),('alpaca','B','b','2026-01-02');
            INSERT INTO broker_exit_intents VALUES('alpaca','B','c','2026-01-03');
        """)
        self.db.executescript("""
            ALTER TABLE trades ADD COLUMN exit_time;
            ALTER TABLE trades ADD COLUMN exit_price;
            ALTER TABLE trades ADD COLUMN pnl;
        """)
        self.price = "2"
        proof = archive.evidence(self.db, self.get)
        digest = hashlib.sha256(json.dumps(proof,sort_keys=True).encode()).hexdigest()
        self.enterContext(patch.object(archive,"REVIEWED",digest))

    def get(self, url):
        key = url[-1]
        return dict(client_order_id=key,status="filled",symbol="A" if key=="a" else "B",
                    side="sell" if key=="c" else "buy",filled_at="2026-01-02",qty="1",
                    filled_qty="1",filled_avg_price=self.price)

    def test_restore_and_move(self):
        archive.transfer(self.path,self.backup,self.get,lambda: None)
        backup = sqlite3.connect(self.backup)
        self.addCleanup(backup.close)
        for side, count in (("entry",2),("exit",1)):
            query = f"SELECT count(*) FROM broker_{side}_intents"
            self.assertEqual(count,backup.execute(query).fetchone()[0])
            self.assertEqual(0,self.db.execute(query).fetchone()[0])
            self.assertEqual(count,self.db.execute(f"SELECT count(*) FROM archived_{side}_intents").fetchone()[0])

    def test_unrelated_terminal_cancellation_is_untouched(self):
        self.db.executescript("INSERT INTO trades VALUES(3,'b','X',NULL,'2025-10-01',"
                              "'CANCELLED','2025-10-02',NULL,NULL)")
        archive.transfer(self.path,self.backup,self.get,lambda: None)
        self.assertEqual("CANCELLED",self.db.execute("SELECT status FROM trades WHERE id=3").fetchone()[0])

    def test_reject_unresolved_or_linked_cancellations(self):
        for status, client, stamp in (("OPEN",None,None),("UNKNOWN",None,None),(None,None,None),
                                      ("CANCELLED","a","2025-10-02"),("CANCELLED",None,None)):
            with self.subTest(status=status,client=client), self.assertRaises(ValueError):
                with self.db:
                    self.db.execute("INSERT INTO trades VALUES(3,'b','X',?,'2025-10-01',?,?,NULL,NULL)",
                                    (client,status,stamp))
                    archive.validate(self.db,self.get)

    def test_unrelated_other_broker_must_match_every_column(self):
        self.db.executescript("INSERT INTO trades VALUES(3,'tradier','X',NULL,'2025-10-01',"
                              "'OPEN',NULL,NULL,NULL)")
        with self.assertRaises(ValueError):
            archive.validate(self.db,self.get)
        row = dict(self.db.execute("SELECT * FROM trades WHERE id=3").fetchone())
        digest = hashlib.sha256(json.dumps([row],sort_keys=True).encode()).hexdigest()
        with patch.object(archive,"LEGACY_OTHER_BROKER",digest):
            archive.validate(self.db,self.get)
            for change in ("symbol='Y'", "broker='alpaca'", "status='UNKNOWN'"):
                with self.subTest(change=change), self.assertRaises(ValueError), self.db:
                    self.db.execute("UPDATE trades SET "+change+" WHERE id=3")
                    archive.validate(self.db,self.get)
            archive.transfer(self.path,self.backup,self.get,lambda: None)
            self.assertEqual(row,dict(self.db.execute("SELECT * FROM trades WHERE id=3").fetchone()))

    def test_changed_broker(self):
        self.price = "3"
        with self.assertRaises(ValueError):
            archive.transfer(self.path,self.backup,self.get,lambda: None)
        self.assertFalse(self.backup.exists())

    def test_changed_lot(self):
        self.db.executescript("UPDATE trades SET id=3 WHERE id=2")
        with self.assertRaises(ValueError):
            archive.transfer(self.path,self.backup,self.get,lambda: None)
        self.assertFalse(self.backup.exists())

    def test_guard_failure(self):
        with self.assertRaises(ValueError):
            archive.transfer(self.path,self.backup,self.get,lambda: archive.check(False))
        self.assertEqual(2,self.db.execute("SELECT count(*) FROM broker_entry_intents").fetchone()[0])

    def test_existing_backup(self):
        self.backup.write_bytes(b"old")
        with self.assertRaises(FileExistsError):
            archive.transfer(self.path,self.backup,self.get,lambda: None)
        self.assertEqual(b"old",self.backup.read_bytes())

    def test_second_move_failure_rolls_back(self):
        proof = archive.validate(self.db,self.get)
        self.db.executescript("CREATE TRIGGER stop BEFORE DELETE ON broker_exit_intents "
                              "BEGIN SELECT RAISE(ABORT,'test'); END;")
        with self.assertRaises(sqlite3.IntegrityError), self.db:
            self.db.execute("BEGIN IMMEDIATE")
            archive.move(self.db,proof)
        self.assertEqual(2,self.db.execute("SELECT count(*) FROM broker_entry_intents").fetchone()[0])

    def test_runner_payload(self):
        source = Path(release.__file__).with_name("production_readonly.py").read_text()
        for owner in (None,"a"*40+"-"+"b"*16):
            code = release.archive_source(source,owner,"test")
            compile(code,"runner","exec")
            self.assertEqual(1,code.count("print(json.dumps("))
