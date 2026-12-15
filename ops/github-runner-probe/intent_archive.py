"""Offline migration rehearsal. No broker access, production path or deployment hook.

Pass a complete SQLite backup and independently reconciled entry IDs mapped to
closed trade IDs. Only unambiguous, fully filled entries are eligible. Exit
intents require separate fill evidence and always prevent this migration.
"""
import sqlite3


def rehearse(source, verified_entries):
    """Return a private in-memory copy. Never mutate the caller's database."""
    if source.in_transaction:
        raise ValueError("Expected a committed backup")
    copy = sqlite3.connect(":memory:")
    try:
        source.backup(copy)
        copy.execute("PRAGMA foreign_keys=ON")
        if copy.execute("PRAGMA integrity_check").fetchall() != [("ok",)]:
            raise ValueError("Backup integrity failed")
        with copy:
            copy.execute("BEGIN IMMEDIATE")
            _archive(copy, verified_entries)
            if copy.execute("PRAGMA foreign_key_check").fetchone():
                raise ValueError("Foreign key failure")
        return copy
    except BaseException:
        copy.close()
        raise


def _archive(db, verified):
    if not db.in_transaction:
        raise ValueError("Transaction required")
    if db.execute("SELECT 1 FROM broker_exit_intents LIMIT 1").fetchone():
        raise ValueError("Exit journal requires independent reconciliation")
    if db.execute("SELECT 1 FROM trades WHERE status IS NOT 'CLOSED' LIMIT 1").fetchone():
        raise ValueError("Unresolved trade")
    eligible = db.execute("""
        SELECT e.client_order_id, t.id
        FROM broker_entry_intents e JOIN trades t
          ON t.entry_client_order_id=e.client_order_id
         AND t.broker=e.broker AND t.symbol=e.symbol
        WHERE e.broker='alpaca' AND e.state='ACKNOWLEDGED'
          AND t.quantity=e.intended_qty AND t.quantity>0
          AND t.exit_time IS NOT NULL AND t.exit_price>0
          AND t.partial_qty_sold=0 AND t.partial_exits_executed=0
          AND t.observed_take_profit_qty=0 AND t.partial_pnl=0
    """).fetchall()
    count = db.execute("SELECT count(*) FROM broker_entry_intents").fetchone()[0]
    if not count and not verified:
        return
    if len(eligible) != count or len(dict(eligible)) != count or dict(eligible) != verified:
        raise ValueError("Incomplete or ambiguous reconciliation")
    db.execute("""CREATE TABLE IF NOT EXISTS archived_entry_intents AS
        SELECT e.*, t.id AS matched_trade_id, CURRENT_TIMESTAMP AS archived_at
        FROM broker_entry_intents e CROSS JOIN trades t WHERE 0""")
    db.execute("""CREATE UNIQUE INDEX IF NOT EXISTS archived_entry_identity
                  ON archived_entry_intents(client_order_id)""")
    db.execute("""CREATE UNIQUE INDEX IF NOT EXISTS archived_entry_trade
                  ON archived_entry_intents(matched_trade_id)""")
    for client, trade in eligible:
        written = db.execute("""INSERT INTO archived_entry_intents
            SELECT e.*, ?, CURRENT_TIMESTAMP FROM broker_entry_intents e
            WHERE client_order_id=?""", (trade, client))
        if written.rowcount != 1:
            raise ValueError("Archive insert failed")
        removed = db.execute("""DELETE FROM broker_entry_intents
            WHERE client_order_id=? AND state='ACKNOWLEDGED'""", (client,))
        if removed.rowcount != 1:
            raise ValueError("Journal changed")
    if db.execute("SELECT 1 FROM broker_entry_intents LIMIT 1").fetchone():
        raise ValueError("Journal not empty")
