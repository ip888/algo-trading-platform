import sqlite3
import unittest

from intent_archive import rehearse, _archive


class ArchiveTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.executescript("""
            CREATE TABLE broker_entry_intents(broker, symbol, client_order_id UNIQUE,
                state, intended_qty, PRIMARY KEY(broker,symbol));
            CREATE TABLE broker_exit_intents(state, observed_fill_qty);
            CREATE TABLE trades(id INTEGER PRIMARY KEY, broker, symbol,
                entry_client_order_id, status, quantity, exit_time, exit_price,
                partial_qty_sold, observed_take_profit_qty, partial_exits_executed, partial_pnl);
            INSERT INTO broker_entry_intents VALUES('alpaca','TEST','a','ACKNOWLEDGED',2);
            INSERT INTO trades VALUES(1,'alpaca','TEST','a','CLOSED',2,'2026-01-02',1,0,0,0,0);
        """)

    def test_copy_and_restart(self):
        copy = rehearse(self.db, {'a': 1})
        self.addCleanup(copy.close)
        again = rehearse(copy, {})
        self.addCleanup(again.close)
        original = self.db.execute("SELECT * FROM broker_entry_intents").fetchone()
        self.assertEqual(again.execute("SELECT * FROM archived_entry_intents").fetchone()[:-2],
                         original)
        again.execute("INSERT INTO broker_entry_intents VALUES('alpaca','TEST','b','PENDING',1)")
        self.assertEqual(self.db.execute("SELECT client_order_id FROM broker_entry_intents").fetchone(), ('a',))

    def test_reject_unverified(self):
        for proof in [{}, {'a': 2}, {'b': 1}]:
            with self.assertRaises(ValueError):
                rehearse(self.db, proof)

    def test_require_explicit_zero_partial_history(self):
        for field in ("partial_qty_sold", "observed_take_profit_qty",
                      "partial_exits_executed", "partial_pnl"):
            for value in (None, 1, -1):
                with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                    try:
                        self.db.execute(f"UPDATE trades SET {field}=?", (value,))
                        _archive(self.db, {"a": 1})
                    finally:
                        self.db.rollback()

    def test_reject_reused_trade_in_existing_archive(self):
        self.db.executescript("""
            CREATE TABLE archived_entry_intents AS SELECT *, 1 AS matched_trade_id,
                CURRENT_TIMESTAMP AS archived_at FROM broker_entry_intents;
            UPDATE archived_entry_intents SET client_order_id='previous';
        """)
        with self.assertRaises(sqlite3.IntegrityError):
            rehearse(self.db, {"a": 1})

    def test_reject_unsafe(self):
        for sql in ["UPDATE trades SET status='OPEN'",
                    "UPDATE trades SET partial_qty_sold=1",
                    "UPDATE trades SET observed_take_profit_qty=1",
                    "UPDATE trades SET entry_client_order_id=NULL",
                    "UPDATE broker_entry_intents SET state='CONSUMED'",
                    "INSERT INTO broker_exit_intents VALUES('CONSUMED',1)",
                    "INSERT INTO trades SELECT 2,broker,symbol,entry_client_order_id,status,"
                    "quantity,exit_time,exit_price,0,0,0,0 FROM trades"]:
            with self.subTest(sql=sql), self.assertRaises(ValueError):
                with self.db:
                    self.db.execute(sql)
                    _archive(self.db, {'a': 1})
            self.assertEqual(self.db.execute("SELECT count(*) FROM broker_entry_intents").fetchone(), (1,))

    def test_injected_failure_rolls_back(self):
        self.db.executescript("""CREATE TRIGGER fail BEFORE DELETE ON broker_entry_intents
            BEGIN SELECT RAISE(ABORT, 'injected'); END;""")
        with self.assertRaises(sqlite3.IntegrityError), self.db:
            self.db.execute("BEGIN IMMEDIATE")
            _archive(self.db, {'a': 1})
        self.assertEqual(self.db.execute("SELECT count(*) FROM broker_entry_intents").fetchone(), (1,))
        self.assertIsNone(self.db.execute(
            "SELECT 1 FROM sqlite_master WHERE name='archived_entry_intents'").fetchone())
