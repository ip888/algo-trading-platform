"""Offline 2026 ORB policy comparison. No network, broker, account or order interfaces."""

import argparse
from collections import Counter, defaultdict
from datetime import datetime
import hashlib
import json
import math
from pathlib import Path
import statistics as st
from zoneinfo import ZoneInfo

ET = ZoneInfo("America/New_York")
SYMBOLS = "SPY QQQ NVDA AAPL META MSFT ORCL AMD GLD XLF XLE XOP OIH URA XLP".split()
BLACKOUT = {"2026-10-29", "2026-11-04", "2026-11-05"}
SPLIT = "2026-12-01"
ARMS = (
    "prior",
    "pr",
    "leader",
    "rotation",
    "early",
    "combined",
    "unrestricted",
    "day_rotation",
    "prior_day_rotation",
    "reserve",
)


def read(path, symbol, interval):
    (chart,) = json.loads(path.read_bytes())["chart"]["result"]
    if chart["meta"]["symbol"] != symbol or chart["meta"]["dataGranularity"] != interval:
        raise ValueError("Series identity")
    (quote,) = chart["indicators"]["quote"]
    for i, stamp in enumerate(chart["timestamp"]):
        t = datetime.fromtimestamp(stamp, ET)
        day = t.date().isoformat()
        row = tuple(quote[k][i] for k in ("open", "high", "low", "close", "volume"))
        if not all(isinstance(v, (int, float)) and math.isfinite(v) and v > 0 for v in row[:4]):
            continue
        if not row[2] <= min(row[0], row[3]) <= max(row[0], row[3]) <= row[1]:
            continue
        yield day, t.hour * 60 + t.minute - 570, t.second, row


def load(folder, step):
    data = defaultdict(lambda: defaultdict(dict))
    history = defaultdict(dict)
    files = []
    for s in SYMBOLS:
        p = folder / f"{s}-1d.json"
        files.append(p)
        for day, _, _, row in read(p, s, "1d"):
            if day in history[s]:
                raise ValueError("duplicate daily bar")
            history[s][day] = row
        paths = sorted(folder.glob(f"{s}-{step}m*.json"))
        if not paths:
            raise ValueError("missing series " + s)
        for p in paths:
            files.append(p)
            for day, minute, sec, row in read(p, s, f"{step}m"):
                if (
                    day >= "2026-12-22"
                    or day < "2026-09-30"
                    or minute < 0
                    or minute >= 390
                    or sec
                    or minute % step
                ):
                    continue
                prev = data[day][s].get(minute)
                if prev and prev != row:
                    raise ValueError("conflicting intraday bars")
                data[day][s][minute] = row
    vix = defaultdict(dict)
    p = folder / "%5EVIX-5m.json"
    files.append(p)
    for day, minute, sec, row in read(p, "^VIX", "5m"):
        if not sec and minute % 5 == 0 and 0 <= minute < 390:
            vix[day][minute + 5] = row[3]
    digest = hashlib.sha256()
    for p in files:
        digest.update(p.read_bytes())
    return data, history, vix, digest.hexdigest()


def trend(history, day):
    rows = [history[d] for d in sorted(history) if d < day][-52:]
    if len(rows) != 52 or any(not r[4] or r[4] <= 0 for r in rows):
        return None
    close = [r[3] for r in rows]
    volume = rows[-1][4] >= 0.70 * st.mean(r[4] for r in rows[-21:-1])
    sma20 = st.mean(close[-20:])
    floor = max(
        st.mean(close[-50:]), close[-1] * 0.995, sma20 if sma20 < st.mean(close[-21:-1]) else 0
    )
    return floor, volume, [y / x - 1 for x, y in zip(close, close[1:])][-20:]


def strength(bars, minute, step):
    rows = [bars[i] for i in range(minute - 30, minute, step)]
    if any(not r[4] or r[4] <= 0 for r in rows):
        return None
    path = [rows[0][0]] + [r[3] for r in rows]
    moves = sum(abs(a - b) for a, b in zip(path, path[1:]))
    return path[-1] / path[0] - 1, abs(path[-1] - path[0]) / moves if moves else 0


def make_day(day, data, history, vix, step, universe):
    bell = 210 if day == "2026-11-27" else 390
    end = bell - 15
    if day in BLACKOUT:
        return "blackout"
    # Reject a whole session symmetrically across arms, never fill a missing quote.
    if any(any(i not in data[s] for i in range(0, end + 1, step)) for s in universe):
        return "incomplete"
    if any(i not in vix for i in range(45, 120, 5)):
        return "vix"
    daily = {s: trend(history[s], day) for s in universe}
    if not all(daily.values()):
        return "history"
    cor = {}
    for s in universe:
        for k in universe:
            try:
                cor[s, k] = st.correlation(daily[s][2], daily[k][2])
            except st.StatisticsError:
                cor[s, k] = 1
    high, low, valid = {}, {}, {}
    for s in universe:
        rows = [data[s][i] for i in range(0, 30, step)]
        high[s], low[s] = max(r[1] for r in rows), min(r[2] for r in rows)
        valid[s] = all(r[4] and r[4] > 0 for r in rows)
    signals = {}
    for t in range(45, end - 45, step):
        if 150 <= t < 240 or t // 5 * 5 not in vix:
            continue
        vol = vix[t // 5 * 5]
        if vol < 10:
            continue
        power = {s: strength(data[s], t, step) for s in universe}
        benchmark = (
            st.mean(power[s][0] for s in ("SPY", "QQQ"))
            if power["SPY"] and power["QQQ"]
            else math.inf
        )
        options = []
        for s in universe:
            c = data[s][t - step][3]
            if not valid[s] or c <= high[s] * 1.002:
                continue
            floor, volume, _ = daily[s]
            score = 0
            if power[s] and power[s][0] > max(0, benchmark):
                score = (power[s][0] - benchmark) * power[s][1]
            options.append((s, volume and c >= floor, score, vol))
        signals[t] = options
    market = (
        "both_up"
        if all(data[s][45 - step][3] > data[s][0][0] for s in ("SPY", "QQQ"))
        else (
            "both_down"
            if all(data[s][45 - step][3] < data[s][0][0] for s in ("SPY", "QQQ"))
            else "mixed"
        )
    )
    return data, signals, cor, high, low, end, market


def choose(options, arm, held, marks, used, cor):
    losers = [s for s, p in held.items() if marks[s] <= p["price"] * 0.998]
    if losers and arm not in (
        "rotation",
        "combined",
        "unrestricted",
        "day_rotation",
        "prior_day_rotation",
    ):
        return None
    quality = arm == "leader" or (
        losers and arm in ("rotation", "combined", "day_rotation", "prior_day_rotation")
    )
    candidates = []
    for s, ok, score, vol in options:
        if s in used or (arm not in ("prior", "prior_day_rotation") and not ok):
            continue
        correlated = sum(cor[s, k] >= 0.60 for k in held)
        if correlated >= 3:
            continue
        if arm == "reserve":
            continue
        if quality and (score <= 0 or (losers and correlated)):
            continue
        candidates.append((s, score, vol, bool(losers)))
    if not candidates:
        return None
    return max(candidates, key=lambda x: x[1]) if quality else candidates[0]


def execution(row, stop, target):
    o, h, l, _, _ = row
    if o <= stop:
        return o, "stop"
    if o >= target:
        return target, "target"
    if l <= stop:
        return stop, "stop"
    if h >= target:
        return target, "target"
    return None


def replay(session, arm, step, bps, delay, breakeven=True, units=None):
    """Model normalized cash. Optional units specify a fixed daily whole-share budget."""
    if arm not in ARMS or step not in (1, 5) or delay not in (0, 1) or not 0 <= bps <= 100:
        raise ValueError("Invalid scenario")
    if units is not None and units <= 0:
        raise ValueError("Invalid whole-share reference")
    data, signals, cor, high, low, end, market = session
    cash = 1.0
    held, used = {}, set()
    fills, curve = [], [1.0]
    costs = bps / 20000
    deployed = 0
    last = -100
    pending = None
    halted = False
    for t in range(0, end + 1, step):
        # A signal at t uses only bars ending at or before t. Orders fill at t or later.
        prev = {s: data[s][t - step][3] for s in held}
        nav = cash + sum(prev[s] * p["qty"] for s, p in held.items())
        halted |= nav <= 0.985
        exits = {}
        for s, p in held.items():
            o = data[s][t][0]
            if o <= p["sl"]:
                exits[s] = (o, "stop")
            elif o >= p["tp"]:
                exits[s] = (p["tp"], "target")
            elif t == end:
                exits[s] = (o, "eod")
            elif prev[s] < low[s] * 0.998:
                exits[s] = (o, "orb")
            elif t - p["at"] >= 240:
                exits[s] = (o, "time")
            elif (
                arm in ("early", "combined")
                and t - p["at"] >= 2 * step
                and prev[s] < high[s]
                and data[s][t - 2 * step][3] < high[s]
            ):
                exits[s] = (o, "failure")
        permitted = signals.get(t, [])
        if units is not None:
            cap = units * min(0.25 * nav, 0.95 * cash)
            permitted = [r for r in permitted if data[r[0]][t - step][3] <= cap]
        if exits:
            pending = None
        if (
            not halted
            and not exits
            and len(held) < 4
            and pending is None
            and t - last >= 2
            and t in signals
            and t + delay * step < end - 45
            and not 150 <= t + delay * step < 240
        ):
            late = t + delay * step >= 120
            allow_late = arm in ("day_rotation", "prior_day_rotation") and t >= 120
            pick = choose(permitted, arm, held, prev, used, cor)
            if pick and (not late or (allow_late and pick[3])):
                pending = (t + delay * step, pick)
        if pending and t == pending[0] and delay:
            current = choose(permitted, arm, held, prev, used, cor)
            if not current or current[0] != pending[1][0] or current[3] != pending[1][3]:
                pending = None
        if pending and t == pending[0]:
            s, score, vol, added = pending[1]
            pending = None
            o = data[s][t][0]
            budget = min(0.25 * nav, 0.95 * cash)
            if units is not None:
                budget = math.floor(budget * units / o) * o / units
            if (
                not halted
                and budget > 0
                and (not added or arm == "unrestricted" or all(cor[s, k] < 0.60 for k in held))
            ):
                q = budget / o
                cash -= budget * (1 + costs)
                held[s] = dict(
                    price=o,
                    qty=q,
                    at=t,
                    added=added,
                    sl=o * (1 - min(1.0, max(0.5, vol * 0.065)) / 100),
                    tp=o * (1 + min(1.5, max(0.6, vol * 0.075)) / 100),
                )
                used.add(s)
                last = t
        if t < end:
            deployed += step * sum(
                p["qty"] * data[s][t][0] for s, p in held.items() if s not in exits
            )
        for s, p in list(held.items()):
            row = data[s][t]
            result = exits.get(s) or execution(row, p["sl"], p["tp"])
            if result:
                price, why = result
                cash += p["qty"] * price * (1 - costs)
                pnl = p["qty"] * (price * (1 - costs) - p["price"] * (1 + costs))
                fills.append((s, why, pnl, p["added"], t - p["at"]))
                del held[s]
            else:
                # Tightening based on completed close takes effect next bar only.
                c = row[3]
                p["sl"] = max(p["sl"], c * 0.988)
                if breakeven and c >= p["price"] * 1.002:
                    p["sl"] = max(p["sl"], p["price"])
                if c >= p["price"] * 1.01:
                    p["sl"] = max(p["sl"], c * 0.995)
        curve.append(cash + sum(p["qty"] * data[s][t][3] for s, p in held.items()))
    assert not held and math.isclose(cash, 1 + sum(f[2] for f in fills), abs_tol=1e-9)
    return dict(ret=cash - 1, curve=curve, fills=fills, usage=deployed / end, market=market)


def summarize(rows):
    nav = peak = 1.0
    dd = 0.0
    for row in rows:
        for x in row["curve"]:
            peak = max(peak, x * nav)
            dd = max(dd, 1 - nav * x / peak)
        nav *= 1 + row["ret"]
    fills = [f for row in rows for f in row["fills"]]
    extra = [f for f in fills if f[3]]
    return dict(
        days=len(rows),
        trades=len(fills),
        up=sum(r["ret"] > 1e-10 for r in rows),
        ret=round(100 * (nav - 1), 3),
        dd=round(100 * dd, 3),
        usage=round(100 * st.mean(r["usage"] for r in rows), 2),
        extra=len(extra),
        extra_bp=round(10000 * sum(f[2] for f in extra), 2),
        exits=dict(Counter(f[1] for f in fills)),
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("folder", type=Path)
    parser.add_argument("--step", type=int, choices=(1, 5), default=5)
    parser.add_argument("--units", type=int)
    parser.add_argument("--exclude", nargs="*", default=[])
    args = parser.parse_args()
    step = args.step
    data, history, vix, digest = load(args.folder, step)
    universe = [s for s in SYMBOLS if s not in args.exclude]
    if "SPY" not in universe or "QQQ" not in universe or not set(args.exclude) <= set(SYMBOLS):
        parser.error("Invalid universe")
    days = {
        day: make_day(day, data[day], history, vix[day], step, universe) for day in sorted(data)
    }
    kept = {d: x for d, x in days.items() if not isinstance(x, str)}
    if not kept:
        parser.error("No complete sessions")
    print(digest, "excluded", {d: x for d, x in days.items() if d not in kept})
    for cost, delay, be in [(5, 0, True), (10, 0, True), (5, 1, True), (5, 0, False)]:
        for arm in ARMS:
            results = {
                d: replay(x, arm, step, cost, delay, be, args.units) for d, x in kept.items()
            }
            groups = {
                "all": list(results.values()),
                "early": [x for d, x in results.items() if d < SPLIT],
                "late": [x for d, x in results.items() if d >= SPLIT],
            }
            for m in ("both_up", "both_down", "mixed"):
                groups[m] = [x for x in results.values() if x["market"] == m]
            print(
                cost,
                delay,
                int(be),
                arm,
                json.dumps({k: summarize(v) for k, v in groups.items() if v}),
            )
