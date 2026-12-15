import hashlib,json,sqlite3,urllib.parse
from pathlib import Path


def check(condition):
    if not condition:
        raise ValueError("Archive evidence mismatch")


def evidence(db, get):
    db.row_factory = sqlite3.Row
    tables = ("broker_entry_intents", "broker_exit_intents")
    journals = [[dict(r) for r in db.execute(
        f"SELECT * FROM {name} ORDER BY client_order_id")] for name in tables]
    check(list(map(len, journals)) == [2, 1])
    linked = []
    for row in journals[0]:
        candidates = db.execute("""
            SELECT * FROM trades WHERE entry_client_order_id=?
            OR (entry_client_order_id IS NULL AND broker=? AND symbol=?
                AND abs(julianday(entry_time)-julianday(?))*86400 <= 3)
        """, (row["client_order_id"], row["broker"], row["symbol"], row["created_at"]))
        trade, = candidates.fetchall()
        linked.append(dict(trade))
    check(len({r["id"] for r in linked}) == 2)
    orders = []
    for journal, side in zip(journals, ("buy", "sell")):
        for row in journal:
            key = row["client_order_id"]
            order = get("/v2/orders:by_client_order_id?" + urllib.parse.urlencode({"client_order_id": key}))
            check(order["client_order_id"] == key and order["status"] == "filled"
                  and order["symbol"] == row["symbol"] and order["side"] == side)
            orders.append({k: order[k] for k in ("client_order_id", "side", "symbol", "qty", "filled_qty",
                                                "filled_avg_price", "filled_at")})
    return journals, linked, orders

# Digest binds all original columns, both matched lots and the independently
# verified broker fills. Even a schema change requires a new review.
REVIEWED = "72303c40e99297afc782347396c7063c9d9b9673b4188ceed7b04a38a01e5018"


# The Alpaca-only runtime never restores this unrelated historical Tradier
# record. Bind every column and leave the record untouched, including status.
LEGACY_OTHER_BROKER = "61947c466881f190f7886bfb41ccbf6988452bdf8e4b9019b7d4e2db29516a48"


def validate(db, get):
    db.row_factory = sqlite3.Row
    outstanding = [dict(r) for r in db.execute("SELECT * FROM trades WHERE status='OPEN' LIMIT 2")]
    if outstanding:
        check(len(outstanding) == 1 and outstanding[0]["broker"] == "tradier"
              and outstanding[0]["entry_client_order_id"] is None)
        check(hashlib.sha256(json.dumps(outstanding,sort_keys=True).encode()).hexdigest()
              == LEGACY_OTHER_BROKER)
    # closeOrphanedOpenTrades records terminal CANCELLED rows separately.
    # Never select those as proof, or allow unresolved/unknown statuses.
    check(not db.execute("""SELECT 1 FROM trades
        WHERE status IS NULL OR status NOT IN ('CLOSED','CANCELLED','OPEN')
           OR (status='CANCELLED' AND (exit_time IS NULL OR exit_price IS NOT NULL
               OR pnl IS NOT NULL OR entry_client_order_id IN
               (SELECT client_order_id FROM broker_entry_intents
                UNION SELECT client_order_id FROM broker_exit_intents))) LIMIT 1""").fetchone())
    check(not db.execute("SELECT 1 FROM sqlite_master WHERE type='trigger' AND "
                         "tbl_name IN ('broker_entry_intents','broker_exit_intents')").fetchone())
    proof = evidence(db, get)
    if outstanding:
        check(all(row["broker"] == "alpaca" and row["symbol"] != outstanding[0]["symbol"]
                  for journal in proof[0] for row in journal))
    check(all(t["status"] == "CLOSED" for t in proof[1]))
    check(hashlib.sha256(json.dumps(proof, sort_keys=True).encode()).hexdigest() == REVIEWED)
    return proof


def move(db, proof):
    check(db.in_transaction)
    journals, linked, orders = proof
    by_symbol = {r["symbol"]: r["id"] for r in linked}
    check(len(by_symbol) == 2)
    for kind, rows in zip(("entry", "exit"), journals):
        source = f"broker_{kind}_intents"
        archive = f"archived_{kind}_intents"
        db.execute(f"CREATE TABLE {archive} AS SELECT *, CAST(NULL AS INTEGER) AS matched_trade_id,"
                   f"CURRENT_TIMESTAMP AS archived_at FROM {source} WHERE 0")
        db.execute(f"CREATE UNIQUE INDEX archived_{kind}_identity ON {archive}(client_order_id)")
        db.execute(f"CREATE UNIQUE INDEX archived_{kind}_trade ON {archive}(matched_trade_id)")
        for row in rows:
            key = row["client_order_id"]
            trade = by_symbol[row["symbol"]]
            check(db.execute(f"INSERT INTO {archive} SELECT *, ?, CURRENT_TIMESTAMP FROM {source} "
                             "WHERE client_order_id=?", (trade, key)).rowcount == 1)
            saved, = db.execute(f"SELECT * FROM {archive} WHERE client_order_id=?", (key,))
            check(saved["matched_trade_id"] == trade and all(saved[k] == v for k,v in row.items()))
            check(db.execute(f"DELETE FROM {source} WHERE client_order_id=?", (key,)).rowcount == 1)
        check(not db.execute(f"SELECT 1 FROM {source}").fetchone())
    check(not db.execute("PRAGMA foreign_key_check").fetchone())
    check([r[0] for r in db.execute("PRAGMA integrity_check")] == ["ok"])


def restore_trial(reader, target, proof):
    """Check a separate, reopened backup and run the move on its restore first."""
    import os
    import time
    from contextlib import closing
    deadline = time.monotonic() + 25

    def progress(status, remaining, total):
        check(time.monotonic() < deadline)

    target.parent.mkdir(mode=0o700, exist_ok=True)
    check(not target.parent.is_symlink())
    os.close(os.open(target, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600))
    with closing(sqlite3.connect(str(target))) as backup:
        reader.backup(backup, pages=128, progress=progress)
    with closing(sqlite3.connect(target.as_uri()+"?mode=ro", uri=True)) as saved, \
            closing(sqlite3.connect(":memory:")) as trial:
        saved.backup(trial, pages=128, progress=progress)
        check(trial.execute("PRAGMA integrity_check").fetchall() == [("ok",)])
        check(trial.execute("PRAGMA page_count").fetchone()[0] ==
              reader.execute("PRAGMA page_count").fetchone()[0])
        trial.row_factory = sqlite3.Row
        trial.execute("PRAGMA foreign_keys=ON")
        with trial:
            trial.execute("BEGIN IMMEDIATE")
            move(trial, proof)


def transfer(path, target, get, guard):
    from contextlib import closing
    with closing(sqlite3.connect(path.as_uri()+"?mode=rw", uri=True, timeout=3)) as db, \
            closing(sqlite3.connect(path.as_uri()+"?mode=ro", uri=True, timeout=3)) as reader:
        db.execute("PRAGMA foreign_keys=ON")
        with db:
            db.execute("BEGIN IMMEDIATE")
            proof = validate(db, get)
            restore_trial(reader, target, proof)
            guard()
            move(db, proof)


def archive_reviewed(result, get, owner, backup_id):
    import urllib.request
    path = Path("/data/trades.db")
    check(all(result.get(k) is True for k in (
        "db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
        "alpaca_live_read_access", "positions_response_valid", "orders_response_complete",
        "bot_health_endpoint_ok", "account_flat")))
    check(result.get("alpaca_market_open") is False and result.get("db_broker_intents_clear") is False)
    if owner is None:
        db = sqlite3.connect(path.as_uri()+"?mode=ro", uri=True)
        try:
            db.execute("BEGIN")
            validate(db, get)
        finally:
            db.close()
        return

    def guard():
        check(get("/v2/clock")["is_open"] is False)
        check(get("/v2/positions") == [] and get("/v2/orders?status=open&nested=true&limit=500") == [])
        marker = Path("/data/deployment-maintenance.json")
        check(not marker.is_symlink() and json.loads(marker.read_text())["deployment_id"] == owner)
        with urllib.request.urlopen("http://127.0.0.1:8080/api/trading/paused",timeout=3) as response:
            check(json.load(response)["paused"] is True)

    check(result.get("entries_paused") is True and result.get("maintenance_owner_verified") is True)
    transfer(path, path.parent/"deploy-backups"/("prearchive-"+backup_id+".db"), get, guard)
