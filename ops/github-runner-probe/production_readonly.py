"""Executed in-memory on the existing Machine. No order or filesystem writes."""
import json
import os
from pathlib import Path
import sqlite3
import urllib.request
from datetime import datetime, timezone

def broker_clock_fresh(clock, now):
    if not isinstance(clock, dict) or type(clock.get("is_open")) is not bool:
        return False
    raw = clock.get("timestamp")
    if not isinstance(raw, str):
        return False
    try:
        timestamp = datetime.fromisoformat(raw.replace("Z", "+00:00"))
        if timestamp.tzinfo is None or timestamp.utcoffset() is None:
            return False
        return abs((timestamp.astimezone(timezone.utc) - now).total_seconds()) <= 30
    except (ValueError, TypeError, OverflowError):
        return False

# Match the live history scope without changing the physical inventory flags.
# An unknown broker or a cross-account order/lot reference cannot be ignored.
def only_retired_open_rows(db):
    return db.execute("""
        SELECT NOT EXISTS (
            SELECT 1 FROM trades t
            WHERE (t.status IS NULL OR t.status NOT IN ('CLOSED','CANCELLED'))
              AND (lower(trim(t.broker)) IS NOT 'tradier'
                   OR EXISTS (SELECT 1 FROM broker_entry_intents e
                              WHERE e.client_order_id=t.entry_client_order_id)
                   OR EXISTS (SELECT 1 FROM broker_exit_intents x
                              WHERE x.trade_id=t.id OR x.client_order_id=t.entry_client_order_id)
                   OR EXISTS (SELECT 1 FROM protected_exit_amendments a WHERE a.lot_id=t.id))
        )
    """).fetchone()[0] == 1

def assess_session_start(get, account, clock, db):
    """Preflight only. Never start a release on an unprovable intraday baseline."""
    from decimal import Decimal
    from datetime import timedelta
    from zoneinfo import ZoneInfo, ZoneInfoNotFoundError
    if (account.get('status') != 'ACTIVE' or account.get('trading_blocked') is not False
            or account.get('account_blocked') is not False or not isinstance(account.get('id'), str)
            or not account['id'].strip()):
        return False
    moment = datetime.fromisoformat(clock['timestamp'].replace('Z', '+00:00'))
    try:
        local = moment.astimezone(ZoneInfo('America/New_York'))
    except ZoneInfoNotFoundError:
        # UTC midnight includes extra history before the NY day during the regular session.
        local = moment.astimezone(timezone.utc)
    day = local.date().isoformat()
    if db.execute("SELECT 1 FROM session_risk_trips WHERE broker='alpaca' AND trading_date=?", (day,)).fetchone():
        return False
    rows = db.execute("SELECT account FROM session_risk_checkpoints WHERE broker='alpaca' AND day=?", (day,)).fetchall()
    if rows:
        return rows == [(account['id'],)]
    baseline = Decimal(str(account['last_equity']))
    if not baseline.is_finite() or baseline <= 0 or any(
            Decimal(str(account[k])) != baseline for k in ('equity','cash')):
        return False
    start = local.replace(hour=0, minute=0, second=0, microsecond=0).astimezone(timezone.utc)
    cutoff = start.isoformat()
    # Mirror the application's insert-only predicate before entering maintenance.
    if db.execute("""
        SELECT 1 FROM trades WHERE lower(trim(broker)) IS NOT 'tradier' AND
          (status IS NULL OR status NOT IN ('CLOSED','CANCELLED')
           OR julianday(entry_time) IS NULL OR julianday(entry_time)>=julianday(?)
           OR (exit_time IS NOT NULL AND (julianday(exit_time) IS NULL OR julianday(exit_time)>=julianday(?))))
        UNION ALL SELECT 1 FROM broker_entry_intents WHERE broker='alpaca' COLLATE NOCASE
          AND (julianday(updated_at) IS NULL OR julianday(updated_at)>=julianday(?))
        UNION ALL SELECT 1 FROM broker_exit_intents WHERE broker='alpaca' COLLATE NOCASE
          AND (julianday(created_at) IS NULL OR julianday(created_at)>=julianday(?))
        LIMIT 1
    """, (cutoff,) * 4).fetchone():
        return False
    after = (start-timedelta(seconds=1)).strftime('%Y-%m-%dT%H:%M:%SZ')
    return (get('/v2/orders?status=all&limit=1&after='+after) == []
            and get('/v2/account/activities?page_size=1&after='+after) == [])


check_session_start = False
expected_maintenance_id = None
result = {}
connection = None
try:
    connection = sqlite3.connect("file:/data/trades.db?mode=ro", uri=True, timeout=5)
    connection.execute("PRAGMA query_only=ON")
    # SQLite/Python does not implicitly keep a transaction across SELECTs.
    # Evaluate integrity, journals, lots and exit obligations on one read-only
    # snapshot. Otherwise concurrent reconciliation can combine incompatible
    # pre/post-write states into a falsely clear release gate.
    connection.execute("BEGIN")
    result["db_readonly_opened"] = True
    result["db_integrity_ok"] = connection.execute("PRAGMA quick_check").fetchone()[0] == "ok"
    result["db_trade_table_present"] = connection.execute(
        "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='trades'"
    ).fetchone()[0] == 1
    try:
        result["db_broker_intents_clear"] = connection.execute(
            """SELECT NOT EXISTS (SELECT 1 FROM broker_entry_intents)
                      AND NOT EXISTS (SELECT 1 FROM broker_exit_intents)"""
        ).fetchone()[0] == 1
    except sqlite3.Error:
        result["db_broker_intents_clear"] = None
    # A flat broker account does not establish that the local inventory is reconciled.
    # CANCELLED is an existing terminal trade status; any other nonterminal or
    # unrecognized status (including NULL) remains an explicit release blocker.
    try:
        result["db_open_trades_clear"] = connection.execute(
            "SELECT NOT EXISTS (SELECT 1 FROM trades WHERE status IS NULL OR status NOT IN ('CLOSED', 'CANCELLED'))"
        ).fetchone()[0] == 1
    except sqlite3.Error:
        result["db_open_trades_clear"] = None
    # Separate flag: unresolved exits are never eligible for historical intent
    # archive handling. Missing schema/evidence is UNKNOWN, not clear.
    try:
        result["db_exit_obligations_clear"] = connection.execute(
            """SELECT NOT EXISTS (SELECT 1 FROM urgent_exit_incidents)
                      AND NOT EXISTS (
                          SELECT 1 FROM protected_exit_amendments a
                          LEFT JOIN trades t ON t.id = a.lot_id
                          WHERE t.id IS NULL OR t.status IS NULL OR t.status <> 'CLOSED'
                      )"""
        ).fetchone()[0] == 1
    except sqlite3.Error:
        result["db_exit_obligations_clear"] = None
    # This is separate from physical emptiness. Other consumers rely on the
    # original flags. Never delete, archive, or mark a fill from this probe.
    try:
        legacy = result.get("db_open_trades_clear") is False and only_retired_open_rows(connection)
        result["db_only_retired_open_rows"] = legacy
        result["db_alpaca_lot_pending"] = connection.execute(
            "SELECT EXISTS(SELECT 1 FROM trades WHERE lower(trim(broker))='alpaca' AND status='OPEN')"
        ).fetchone()[0] == 1
        result["db_recovery_readable"] = connection.execute("""
            SELECT (? OR NOT EXISTS (
                SELECT 1 FROM trades WHERE status IS NULL OR status NOT IN ('OPEN','CLOSED','CANCELLED')
                   OR (status='OPEN' AND (lower(broker) IS NOT 'alpaca' OR coalesce(trim(symbol),'')=''))))
              AND NOT EXISTS (
                SELECT 1 FROM broker_entry_intents WHERE lower(broker) IS NOT 'alpaca'
                   OR coalesce(trim(client_order_id),'')='' OR coalesce(trim(symbol),'')=''
                   )
              AND NOT EXISTS (
                SELECT 1 FROM broker_exit_intents WHERE lower(broker) IS NOT 'alpaca'
                   OR coalesce(trim(client_order_id),'')='' OR coalesce(trim(symbol),'')=''
                   )
              AND NOT EXISTS (
                SELECT 1 FROM urgent_exit_incidents WHERE lower(broker) IS NOT 'alpaca'
                   OR coalesce(trim(symbol),'')='')
              AND NOT EXISTS (
                SELECT 1 FROM protected_exit_amendments a LEFT JOIN trades t ON t.id=a.lot_id
                WHERE t.id IS NULL OR lower(t.broker) IS NOT 'alpaca' OR t.status NOT IN ('OPEN','CLOSED'))
        """, (legacy,)).fetchone()[0] == 1
        # Match the terminal intent links checked by TradeDatabase.hasUnresolvedBrokerIntents.
        result["db_intents_terminal"] = result["db_recovery_readable"] and connection.execute("""
            SELECT NOT EXISTS (
                SELECT 1 FROM broker_entry_intents e WHERE e.state IS NOT 'ACKNOWLEDGED'
                   OR e.intended_qty IS NULL OR e.intended_qty<=0
                   OR (SELECT count(*) FROM trades t WHERE t.broker=e.broker AND t.symbol=e.symbol
                       AND t.entry_client_order_id=e.client_order_id AND t.status='CLOSED'
                       AND t.quantity=e.intended_qty)<>1)
              AND NOT EXISTS (
                SELECT 1 FROM broker_exit_intents x WHERE x.state IS NOT 'CONSUMED' OR NOT EXISTS (
                    SELECT 1 FROM trades t WHERE t.id=x.trade_id AND t.broker=x.broker
                      AND t.symbol=x.symbol AND t.status='CLOSED'))
        """).fetchone()[0] == 1
    except sqlite3.Error:
        result["db_recovery_readable"] = result["db_intents_terminal"] = None
except Exception:
    result["db_readonly_opened"] = False
finally:
    if connection is not None:
        connection.close()

try:
    # The Machine exec environment can differ from the Java process environment.
    env = {}
    for entry in Path("/proc/1/environ").read_bytes().split(b"\0"):
        if b"=" in entry:
            key, value = entry.split(b"=", 1)
            env[key.decode()] = value.decode()
    result['admin_token_configured']=len(env.get('TRADING_ADMIN_TOKEN',os.environ.get('TRADING_ADMIN_TOKEN','')))>=32
except Exception:
    result['admin_token_configured']=False

class LocalOnly(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args):raise ValueError("Local redirect refused")

def dashboard_read(path,timeout=5):
    if path not in ('health','heartbeat','trading/paused'):
        raise ValueError('Unknown health check')
    token=env.get('TRADING_ADMIN_TOKEN',os.environ.get('TRADING_ADMIN_TOKEN',''))
    if len(token)<32:raise ValueError('Dashboard unavailable')
    request=urllib.request.Request('http://127.0.0.1:8080/api/'+path,method='GET',
                                   headers={'Authorization':'Bearer '+token})
    return urllib.request.build_opener(urllib.request.ProxyHandler({}),LocalOnly()).open(request,timeout=timeout)

try:
    with dashboard_read('health',timeout=10) as response:
        health = json.load(response)
        result["bot_health_endpoint_ok"] = response.status == 200 and health.get("status") == "healthy"
        entry = health.get("releaseEntryState")
        if entry in ("OPEN_READY", "PREOPEN_ARMED", "NEXT_SESSION_PENDING"):
            result["entry_state"] = entry
except Exception:
    result["bot_health_endpoint_ok"] = False

try:
    properties = {}
    config = Path("/app/config.properties")
    if config.exists():
        for line in config.read_text().splitlines():
            if line.strip() and not line.lstrip().startswith(("#", "!")) and "=" in line:
                key, value = line.split("=", 1)
                properties[key.strip()] = value.strip()
    def setting(name):
        return env.get(name, os.environ.get(name, properties.get(name, "")))
    base = setting("APCA_API_BASE_URL").rstrip("/")
    if base != "https://api.alpaca.markets":
        raise ValueError("Live endpoint not verified")
    key, secret = setting("APCA_API_KEY_ID"), setting("APCA_API_SECRET_KEY")
    if not key or not secret:
        raise ValueError("Broker read credentials unavailable")
    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *args):
            raise ValueError("Redirect refused")
    opener = urllib.request.build_opener(NoRedirect())
    def get(path):
        request = urllib.request.Request(base + path, method="GET", headers={
            "APCA-API-KEY-ID": key, "APCA-API-SECRET-KEY": secret})
        with opener.open(request, timeout=10) as response:
            return json.load(response)
    account = get("/v2/account")
    positions = get("/v2/positions")
    orders = get("/v2/orders?status=open&nested=true&limit=500")
    result["alpaca_live_read_access"] = isinstance(account, dict) and account.get("status") == "ACTIVE"
    result["positions_response_valid"] = isinstance(positions, list)
    result["orders_response_complete"] = isinstance(orders, list) and len(orders) < 500
    result["account_flat"] = positions == [] and orders == []

    try:
        clock = get("/v2/clock")
        is_open = clock.get("is_open") if isinstance(clock, dict) else None
        result["alpaca_market_open"] = is_open if type(is_open) is bool else None
        result["alpaca_clock_fresh"] = broker_clock_fresh(clock, datetime.now(timezone.utc))
        if check_session_start and is_open is True and result["alpaca_clock_fresh"] and result["account_flat"]:
            try:
                with sqlite3.connect("file:/data/trades.db?mode=ro", uri=True, timeout=5) as risk_db:
                    risk_db.execute("PRAGMA query_only=ON")
                    risk_db.execute("BEGIN")
                    result["session_start_verified"] = assess_session_start(get, account, clock, risk_db)
            except Exception:
                result["session_start_verified"] = False
    except Exception:
        result["alpaca_market_open"] = None
        result["alpaca_clock_fresh"] = False
except Exception:
    result["alpaca_live_read_access"] = False

result["completed"] = True
try:
    with dashboard_read('trading/paused') as response:
        pause=json.load(response)
        result['maintenance_active']=pause.get('maintenance') is True
        result['entries_paused']=pause.get('paused') is True
except Exception:
    result['maintenance_active']=False
if expected_maintenance_id is not None:
    marker = Path("/data/deployment-maintenance.json")
    try:
        if marker.is_symlink():
            raise ValueError("Invalid maintenance marker")
        held = json.loads(marker.read_text())
        result["maintenance_owner_verified"] = (
            isinstance(held, dict) and held.get("deployment_id") == expected_maintenance_id
            and type(held.get("was_paused")) is bool
        )
    except (OSError, ValueError):
        result["maintenance_owner_verified"] = False
try:
    with dashboard_read('heartbeat') as response:
        components=json.load(response).get('components',{})
        ages=[v for k,v in components.items() if k.startswith('Profile-')]
        result['profile_cycle_age_seconds']=max(ages) if ages and all(type(v) in (int,float) and v>=0 for v in ages) else None
except Exception:
    result['profile_cycle_age_seconds']=None
print(json.dumps(result, sort_keys=True))

