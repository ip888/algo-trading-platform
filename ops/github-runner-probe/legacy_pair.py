"""Offline only. Require private broker evidence and a complete committed backup."""
from datetime import datetime, timezone
from decimal import Decimal
import sqlite3


def require(condition):
    if not condition:
        raise ValueError("Legacy pair not proven")


def positive(value):
    number = Decimal(str(value))
    require(number.is_finite() and number > 0)
    return number


def instant(value):
    stamp = datetime.fromisoformat(value.replace("Z", "+00:00"))
    require(stamp.tzinfo is not None)
    return stamp


def match(trade, entry, exit_row, orders):
    if (trade["entry_client_order_id"] is not None or trade["status"] != "CLOSED"
            or any(trade[k] != 0 for k in ("partial_qty_sold", "partial_pnl",
                                           "partial_exits_executed", "observed_take_profit_qty"))
            or trade["take_profit"] != entry["intended_take_profit"]):
        return False
    for key, row in (("entry", entry), ("exit", exit_row)):
        order = orders[row["client_order_id"]]
        recorded = instant(trade[key + "_time"])
        filled = instant(order["filled_at"])
        created = datetime.strptime(row["created_at"], "%Y-%m-%d %H:%M:%S").replace(tzinfo=timezone.utc)
        if not (created <= filled and abs((recorded - filled).total_seconds()) <= 2
                and positive(trade[key + "_price"]) == positive(order["filled_avg_price"])
                and positive(trade["quantity"]) == positive(order["filled_qty"])):
            return False
    return True


def rehearse_pair(source, observation, symbol):
    """Return only an isolated copy. Other symbols remain subject to release gates."""
    require(not source.in_transaction and observation["completed"] is True
            and observation["orders_complete"] is True)
    for name in ("positions", "orders"):
        require(observation[name] == {"status": "ok", "value": []})
    proof = observation["durable_intent_orders"]
    require(proof["status"] == "observed")
    orders = {o["client_order_id"]: o for o in proof["orders"]}
    require(len(orders) == len(proof["orders"]))
    copy = sqlite3.connect(":memory:")
    try:
        source.backup(copy)
        copy.row_factory = sqlite3.Row
        require(copy.execute("PRAGMA integrity_check").fetchone()[0] == "ok")
        with copy:
            copy.execute("BEGIN IMMEDIATE")
            require(not copy.execute("SELECT 1 FROM trades WHERE status IS NOT 'CLOSED'").fetchone())
            rows = []
            for kind, state, side, qty in (("entry", "ACKNOWLEDGED", "buy", "intended_qty"),
                                           ("exit", "CONSUMED", "sell", "quantity")):
                table = "broker_" + kind + "_intents"
                row, = copy.execute(f"SELECT * FROM {table} WHERE broker='alpaca' AND symbol=?", (symbol,))
                client = row["client_order_id"]
                order = orders[client]
                require(client and row["state"] == state and order["sqlite_state"] == state
                        and order["lookup_status"] == "observed" and order["broker_status"] == "filled"
                        and order["side"] == side and order["symbol"] == symbol
                        and positive(order["filled_qty"]) == positive(row[qty]) == positive(order["qty"]))
                rows.append(row)
            entry, sell = rows
            require(sell["trade_id"] is None and sell["observed_fill_qty"] == 0
                    and sell["observed_fill_avg_price"] is None)
            require(instant(orders[entry["client_order_id"]]["filled_at"])
                    < instant(orders[sell["client_order_id"]]["filled_at"]))
            require(not copy.execute("SELECT 1 FROM trades WHERE entry_client_order_id IN (?,?)",
                                     (entry["client_order_id"], sell["client_order_id"])).fetchone())
            candidates = copy.execute("SELECT * FROM trades WHERE broker='alpaca' AND symbol=?", (symbol,))
            trade, = [t for t in candidates if match(t, entry, sell, orders)]
            for kind, row in zip(("entry", "exit"), rows):
                archive = "archived_" + kind + "_intents"
                table = "broker_" + kind + "_intents"
                copy.execute(f"""CREATE TABLE IF NOT EXISTS {archive} AS SELECT *,
                    NULL AS matched_trade_id, CURRENT_TIMESTAMP AS archived_at FROM {table} WHERE 0""")
                copy.execute(f"CREATE UNIQUE INDEX IF NOT EXISTS archived_{kind}_identity ON {archive}(client_order_id)")
                copy.execute(f"CREATE UNIQUE INDEX IF NOT EXISTS archived_{kind}_trade "
                             f"ON {archive}(matched_trade_id)")
                args = (row["client_order_id"],)
                require(copy.execute(f"INSERT INTO {archive} SELECT *,?,CURRENT_TIMESTAMP FROM {table} WHERE client_order_id=?",
                                     (trade["id"], *args)).rowcount == 1)
                saved, = copy.execute(f"SELECT * FROM {archive} WHERE client_order_id=?", args)
                require(all(saved[k] == row[k] for k in row.keys()) and saved["matched_trade_id"] == trade["id"])
                require(copy.execute(f"DELETE FROM {table} WHERE client_order_id=?", args).rowcount == 1)
            require(not copy.execute("PRAGMA foreign_key_check").fetchone())
        return copy
    except BaseException:
        copy.close()
        raise
