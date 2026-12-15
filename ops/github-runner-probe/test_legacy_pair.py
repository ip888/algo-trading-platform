import sqlite3
import unittest

from legacy_pair import rehearse_pair


class LegacyPairTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.executescript("""
        CREATE TABLE broker_entry_intents(broker,symbol,state,client_order_id,created_at,intended_qty,intended_take_profit);
        CREATE TABLE broker_exit_intents(broker,symbol,state,client_order_id,created_at,quantity,trade_id,observed_fill_qty,observed_fill_avg_price);
        CREATE TABLE trades(id,broker,symbol,status,entry_client_order_id,entry_time,exit_time,entry_price,exit_price,
            quantity,take_profit,partial_qty_sold,partial_pnl,partial_exits_executed,observed_take_profit_qty);
        INSERT INTO broker_entry_intents VALUES('alpaca','T','ACKNOWLEDGED','a','2026-12-03 16:00:00',2,12);
        INSERT INTO broker_exit_intents VALUES('alpaca','T','CONSUMED','b','2026-12-03 17:00:00',2,NULL,0,NULL);
        INSERT INTO trades VALUES(8,'alpaca','T','CLOSED',NULL,'2026-12-03T16:00:01Z','2026-12-03T17:00:01Z',10,11,2,12,0,0,0,0);
        """)
        self.orders = [dict(client_order_id=key, side=side, sqlite_state=state, symbol="T",
                            lookup_status="observed", broker_status="filled", qty="2", filled_qty="2",
                            filled_avg_price=str(price), filled_at=f"2026-12-03T{hour}:00:01Z")
                       for key, side, state, price, hour in [('a','buy','ACKNOWLEDGED',10,16),('b','sell','CONSUMED',11,17)]]
        self.obs = dict(completed=True, orders_complete=True, positions=dict(status="ok",value=[]),
                        orders=dict(status="ok",value=[]), durable_intent_orders=dict(status="observed",orders=self.orders))

    def test_pair(self):
        copy = rehearse_pair(self.db, self.obs, "T")
        self.addCleanup(copy.close)
        for kind in ("entry", "exit"):
            self.assertEqual(copy.execute(f"SELECT matched_trade_id FROM archived_{kind}_intents").fetchone()[0], 8)
            self.assertFalse(copy.execute(f"SELECT * FROM broker_{kind}_intents").fetchone())
            self.assertTrue(self.db.execute(f"SELECT * FROM broker_{kind}_intents").fetchone())

    def test_bad_evidence(self):
        for key, bad in dict(side="buy", symbol="X", client_order_id="x", filled_qty="1",
                             filled_avg_price="10", filled_at="2026-12-03T17:00:10Z", broker_status="new").items():
            with self.subTest(key=key), self.assertRaises((KeyError, ValueError)):
                previous = self.orders[1]
                self.orders[1] = dict(previous, **{key:bad})
                try:
                    rehearse_pair(self.db, self.obs, "T")
                finally:
                    self.orders[1] = previous

    def test_refuse_partial_or_ambiguous(self):
        for sql in ("UPDATE broker_exit_intents SET observed_fill_qty=1",
                    "UPDATE trades SET partial_qty_sold=1", "INSERT INTO trades SELECT * FROM trades"):
            fixture = sqlite3.connect(":memory:")
            self.addCleanup(fixture.close)
            self.db.backup(fixture)
            fixture.execute(sql)
            fixture.commit()
            with self.assertRaises(ValueError):
                rehearse_pair(fixture, self.obs, "T")

    def test_abort_second_move(self):
        self.db.executescript("""CREATE TRIGGER fail BEFORE DELETE ON broker_exit_intents
            BEGIN SELECT RAISE(ABORT, 'test'); END;""")
        with self.assertRaises(sqlite3.IntegrityError):
            rehearse_pair(self.db, self.obs, "T")
        self.assertTrue(self.db.execute("SELECT * FROM broker_entry_intents").fetchone())

    def test_reject_second_pair_for_same_trade(self):
        first = rehearse_pair(self.db, self.obs, "T")
        self.addCleanup(first.close)
        for kind, order, client in zip(("entry", "exit"), self.orders, ("c", "d")):
            row = self.db.execute(f"SELECT * FROM broker_{kind}_intents").fetchone()
            values = ",".join("?" for _ in row)
            first.execute(f"INSERT INTO broker_{kind}_intents VALUES({values})", row)
            first.execute(f"UPDATE broker_{kind}_intents SET client_order_id=?", (client,))
            order["client_order_id"] = client
        first.commit()
        with self.assertRaises(sqlite3.IntegrityError):
            rehearse_pair(first, self.obs, "T")

    def test_reject_duplicate_trade_in_old_exit_archive(self):
        self.db.executescript("""
            CREATE TABLE archived_exit_intents AS SELECT *, 9 AS matched_trade_id,
                CURRENT_TIMESTAMP AS archived_at FROM broker_exit_intents;
            UPDATE archived_exit_intents SET client_order_id='previous';
            INSERT INTO archived_exit_intents SELECT *, 9, CURRENT_TIMESTAMP
                FROM broker_exit_intents;
            UPDATE archived_exit_intents SET client_order_id='older' WHERE client_order_id='b';
        """)
        with self.assertRaises(sqlite3.IntegrityError):
            rehearse_pair(self.db, self.obs, "T")
