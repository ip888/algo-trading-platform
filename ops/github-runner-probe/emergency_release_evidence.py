"""Owner-side, offline evidence gaps for a future emergency release.

Consumes an already decrypted observation over stdin. Never contacts an API, reads
keys, changes SQLite, places orders, or authorizes a deployment. Existing capture
has no proof of a mutation barrier or linked order coverage, so it cannot authorize
an in-session restart, even if every available observation is favorable.
"""
import datetime as dt
import json
import sys

UTC = dt.timezone.utc
MAX_AGE = dt.timedelta(seconds=120)
MAX_CAPTURE = dt.timedelta(seconds=60)


def _dict(value):
    return value if isinstance(value, dict) else {}


def _bool(value):
    return value if type(value) is bool else None


def _time(value, utc_only=False):
    if not isinstance(value, str):
        return None
    try:
        item = dt.datetime.fromisoformat(value.replace("Z", "+00:00"))
        if item.tzinfo is None or (utc_only and item.utcoffset() != dt.timedelta(0)):
            return None
        return item.astimezone(UTC)
    except (ValueError, OverflowError):
        return None


def _value(snapshot, key, expected):
    item = _dict(snapshot.get(key))
    value = item.get("value")
    return value if item.get("status") == "ok" and isinstance(value, expected) else None


def _empty_rows(value):
    return not value if isinstance(value, list) and all(isinstance(row, dict) for row in value) else None


def assess(snapshot, now):
    """Only tri-state fields; no account data, symbols, order IDs or raw logs."""
    snapshot = _dict(snapshot)
    status = _dict(snapshot.get("status"))
    database = _dict(snapshot.get("database"))
    started = _time(snapshot.get("observed_at"), utc_only=True)
    finished = _time(snapshot.get("capture_finished_at"), utc_only=True)
    valid_now = isinstance(now, dt.datetime) and now.tzinfo is not None
    fresh = bool(valid_now and started and finished
                 and started <= finished <= now
                 and finished - started <= MAX_CAPTURE
                 and now - started <= MAX_AGE)
    source = (snapshot.get("schema_version") == 1 and snapshot.get("broker") == "alpaca"
              and snapshot.get("mode") == "read_only" and snapshot.get("completed") is True)
    if not source or not fresh:
        return {"snapshot_fresh": fresh, "snapshot_schema_recognized": source,
                "release_authorized": False}
    clock = _value(snapshot, "clock", dict)
    info = _dict(snapshot.get("session"))
    broker_time = _time(_dict(clock).get("timestamp"))
    opened, closed = _time(info.get("open")), _time(info.get("close"))
    broker_open = _bool(_dict(clock).get("is_open"))
    clock_consistent = None
    if broker_time and opened and closed and opened < closed and broker_open is not None:
        clock_consistent = (abs(broker_time - started) <= dt.timedelta(seconds=30)
                            and broker_open == (opened <= broker_time < closed)
                            and broker_open == (opened <= now < closed)
                            and _bool(status.get("clock_consistent")) is True)
    positions = _value(snapshot, "positions", list)
    orders = _value(snapshot, "orders", list)
    complete = _bool(status.get("orders_complete"))
    db_ok = database.get("status") == "ok" and database.get("integrity_ok") is True
    reconciled = _dict(snapshot.get("position_reconciliation")).get("status")
    return {
        "snapshot_fresh": True,
        "snapshot_schema_recognized": True,
        "clock_consistent": clock_consistent,
        "market_open": broker_open if clock_consistent is True else None,
        "app_healthy": _bool(status.get("app_healthy")),
        "account_active": _bool(status.get("account_active")),
        "maintenance_active": _bool(status.get("maintenance_active")),
        "entries_paused": _bool(status.get("entries_paused")),
        "db_integrity_ok": db_ok,
        "positions_clear": _empty_rows(positions),
        "orders_complete": complete,
        "orders_clear": _empty_rows(orders) if complete is True else None,
        "activities_complete": _bool(status.get("activities_complete")),
        "positions_reconciled": True if reconciled == "matched" else False if reconciled == "difference_observed" else None,
        "entry_journal_empty": _empty_rows(database.get("broker_entry_intents")) if db_ok else None,
        "exit_journal_empty": _empty_rows(database.get("broker_exit_intents")) if db_ok else None,
        "protection_observed": _bool(status.get("protection_observed")),
        # Do not infer these from the first-generation observation or user-supplied
        # booleans. Its open-order listing lacks verified bracket linkage. A
        # maintenance pause only suppresses entries; exit mutations can still race.
        "linked_broker_protection_verified": None,
        "urgent_incidents_clear": None,
        "protected_amendments_clear": None,
        "old_process_write_barrier_verified": None,
        "restart_risk_recovery_verified": None,
        "release_authorized": False,
    }


def main():
    try:
        report = json.load(sys.stdin)
        print(json.dumps(assess(report, dt.datetime.now(UTC)), sort_keys=True))
    except (ValueError, TypeError, OverflowError):
        print(json.dumps({"snapshot_schema_recognized": False, "release_authorized": False}))
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
