"""Local ORB opportunity study. No network, production state or order interface."""

import argparse
from collections import Counter, defaultdict
from dataclasses import dataclass, replace
from functools import lru_cache
import json
import math
from pathlib import Path
import statistics as st

if __package__:
    from . import orb_portfolio as orb
else:
    import orb_portfolio as orb

HORIZONS = (15, 30, 60)
ARMS = ("hold", "cash_add", "exit_only", "switch")


def score(momentum, benchmark, efficiency, rvol, risk, bps):
    """Relative ranking statistic for closed bars, not an expected return."""
    inputs = (momentum, benchmark, efficiency, rvol, risk, bps)
    if (
        not all(type(x) in (float, int) and math.isfinite(x) for x in inputs)
        or not 0 <= efficiency <= 1
        or rvol <= 0
        or risk < 0
        or not 0 <= bps <= 100
    ):
        raise ValueError("Invalid score inputs")
    return ((momentum - benchmark) * efficiency * min(2.0, rvol) - bps / 10000) / max(risk, 0.001)


def usable(bar):
    # orb.read already validates the OHLC envelope.
    return bool(bar and type(bar[4]) in (int, float) and math.isfinite(bar[4]) and bar[4] > 0)


def opening_volume(bars, step):
    rows = [bars.get(t) for t in range(0, 30, step)]
    return sum(r[4] for r in rows) if all(map(usable, rows)) else None


@dataclass(frozen=True)
class Rank:
    value: float
    eligible: bool
    positive: bool
    vix: float
    low: float


@dataclass(frozen=True)
class Lot:
    symbol: str
    at: int
    paid: float
    stop: float
    target: float
    low: float

    def advance(self, t, bars, step):
        """Carry protection forward only after a bar finishes."""
        row = bars[t]
        if t > self.at and (bars[t - step][3] < self.low * 0.998 or t - self.at >= 240):
            return min(row[0], self.target)
        hit = orb.execution(row, self.stop, self.target)
        if hit:
            return hit[0]
        c = row[3]
        stop = max(self.stop, c * 0.988)
        if c >= self.paid * 1.002:
            stop = max(stop, self.paid)
        if c >= self.paid * 1.01:
            stop = max(stop, c * 0.995)
        return replace(self, stop=stop)


class Session:
    def __init__(self, day, data, history, vix, step, bps):
        if (
            type(step) is not int
            or step not in (1, 5)
            or type(bps) not in (int, float)
            or not 0 <= bps <= 100
        ):
            raise ValueError("Invalid replay assumptions")
        self.bars, self.vix, self.step = data[day], vix, step
        self.bps, self.cost = bps, bps / 20000
        self.end = (210 if day == "2026-11-27" else 390) - 15
        self.features = {}
        prior = sorted(d for d in history.get("SPY", {}) if d < day)[-52:]
        observed = sorted(d for d in data if d < day)[-10:]
        for s, bars in self.bars.items():
            # Correlate exactly aligned prior returns. No current daily data.
            daily = history.get(s, {})
            if (
                len(prior) != 52
                or observed != prior[-10:]
                or sorted(d for d in daily if d < day)[-52:] != prior
                or any(not usable(daily[d]) for d in prior)
            ):
                continue
            trend = orb.trend(daily, day)
            opening = opening_volume(bars, step)
            base = [opening_volume(data.get(d, {}).get(s, {}), step) for d in prior[-10:]]
            if trend and opening and all(base):
                self.features[s] = trend, opening / st.median(base)
        self.ranks = lru_cache(None)(self._ranks)

    def window(self, t):
        # Leave time for the entire longest label and a delayed switch.
        return 45 <= t and t + max(HORIZONS) <= self.end and not 150 <= t < 240

    def _ranks(self, t):
        step = self.step
        vix = self.vix.get(t // 5 * 5)
        if not self.window(t) or not vix or not math.isfinite(vix) or vix < 10:
            return {}
        power = {
            s: orb.strength(self.bars[s], t, step)
            for s in self.features
            if all(usable(self.bars[s].get(i)) for i in range(t - 30, t, step))
        }
        if not power.get("SPY") or not power.get("QQQ"):
            return {}
        benchmark = (power["SPY"][0] + power["QQQ"][0]) / 2
        result = {}
        for s, (momentum, efficiency) in power.items():
            bars = self.bars[s]
            opening = [bars[i] for i in range(0, 30, step)]
            (floor, volume, _), rvol = self.features[s]
            c = bars[t - step][3]
            eligible = volume and c >= floor and c > 1.002 * max(r[1] for r in opening)
            risk = math.sqrt(
                sum((bars[i][3] / bars[i][0] - 1) ** 2 for i in range(t - 30, t, step))
            )
            value = score(momentum, benchmark, efficiency, rvol, risk, self.bps)
            result[s] = Rank(
                value, eligible, momentum > max(0, benchmark), vix, min(r[2] for r in opening)
            )
        return result

    def choice(self, s, t):
        ranks = self.ranks(t)
        if s not in ranks:
            return None, "missing_context"
        comparisons = []
        for other, rank in ranks.items():
            if other == s or not rank.eligible or not rank.positive:
                continue
            try:
                corr = st.correlation(self.features[s][0][2], self.features[other][0][2])
            except st.StatisticsError:
                continue
            if not math.isfinite(corr):
                continue
            if corr >= 0.60:
                reason = "correlated"
            elif rank.value <= max(0, ranks[s].value):
                reason = "weak_net_edge"
            else:
                reason = "eligible"
            comparisons.append((reason == "eligible", rank.value, other, reason))
        if not comparisons:
            return None, "no_comparable_leader"
        _, _, pick, reason = max(comparisons)
        return pick, reason

    def enter(self, s, t):
        rank = self.ranks(t)[s]
        o = self.bars[s][t][0]
        return Lot(
            s,
            t,
            o,
            o * (1 - min(1, max(0.5, rank.vix * 0.065)) / 100),
            o * (1 + min(1.5, max(0.6, rank.vix * 0.075)) / 100),
            rank.low,
        )

    def cases(self, counts):
        """Independent first morning ORB per symbol, at most one decision per lot."""
        step = self.step
        for s in sorted(self.features):
            bars = self.bars[s]
            at = next(
                (
                    t
                    for t in range(45, 120, step)
                    if s in self.ranks(t) and self.ranks(t)[s].eligible
                ),
                None,
            )
            if at is None:
                continue
            counts["signals"] += 1
            if not usable(bars.get(at)):
                counts["missing_entry"] += 1
                continue
            lot = self.enter(s, at)
            for t in range(at, self.end - max(HORIZONS) + 1, step):
                if t > at and (bars[t - step][3] < lot.low * 0.998 or t - at >= 240):
                    break
                if t - at >= 60 and self.window(t) and self.window(t + step):
                    close = bars[t - step][3]
                    if close < lot.paid * 1.004:
                        candidate, reason = self.choice(s, t)
                        counts[reason] += 1
                        if candidate:
                            yield lot, t, candidate, reason, (
                                "loss" if close <= lot.paid * 0.998 else "stalled"
                            )
                        break
                if not usable(bars.get(t)):
                    counts["missing_bar"] += 1
                    break
                lot = lot.advance(t, bars, step)
                if not isinstance(lot, Lot):
                    break

    def liquidate(self, lot, t, end):
        """Forward labels only. Never used to select a signal."""
        bars = self.bars[lot.symbol]
        for i in range(t, end, self.step):
            if not usable(bars.get(i)):
                return None
            lot = lot.advance(i, bars, self.step)
            if not isinstance(lot, Lot):
                return lot * (1 - self.cost)
        return bars[end - self.step][3] * (1 - self.cost)

    def outcomes(self, lot, t, other, horizon, eligible):
        """One marked sleeve plus one equal cash sleeve. All legs fully funded."""
        step, end = self.step, t + horizon
        if (
            horizon not in HORIZONS
            or end > self.end
            or not all(self.window(i) for i in (t, t + step))
        ):
            raise ValueError("Outside study window")
        bars = self.bars[lot.symbol]
        selected, reason = self.choice(lot.symbol, t)
        if selected != other or eligible != (reason == "eligible"):
            raise ValueError("Mismatched comparison")
        if not usable(bars.get(t)) or not usable(self.bars[other].get(t)):
            return None, "missing_fill"
        if not lot.stop < bars[t][0] < lot.target:
            return None, "protective_gap"
        mark = bars[t - step][3]
        hold = self.liquidate(lot, t, end)
        added = self.enter(other, t)
        cash_add = self.liquidate(added, t, end)
        if hold is None or cash_add is None:
            return None, "missing_label"
        sale = bars[t][0] * (1 - self.cost) / mark
        switch = sale
        status = "exit_to_cash"
        if eligible and self.choice(lot.symbol, t + step) == (other, "eligible"):
            if not usable(self.bars[other].get(t + step)):
                return None, "missing_fill"
            delayed = self.enter(other, t + step)
            value = self.liquidate(delayed, t + step, end)
            if value is None:
                return None, "missing_label"
            switch *= value / (delayed.paid * (1 + self.cost))
            status = "revalidated"
        hold /= mark
        cash_add /= added.paid * (1 + self.cost)
        nav = dict(hold=hold + 1, cash_add=hold + cash_add, exit_only=sale + 1, switch=switch + 1)
        return {k: (v / 2 - 1) * 10000 for k, v in nav.items()}, status


def summary(samples):
    # Give equal weight to each session. Cases within a session can overlap.
    daily = defaultdict(list)
    for day, result in samples:
        daily[day].append(result)
    result = dict(cases=len(samples), sessions=len(daily))
    for arm in ARMS:
        outcomes = [st.mean(r[arm] for r in rows) for rows in daily.values()]
        delta = [r[arm] - r["hold"] for _, r in samples]
        result[arm] = dict(
            mean_bps=round(st.mean(outcomes), 3),
            worst_day_bps=round(min(outcomes), 3),
            better_than_hold=sum(x > 1e-7 for x in delta),
            worse_than_hold=sum(x < -1e-7 for x in delta),
        )
    return result


def study(folder, step=5, bps=10):
    data, history, vix, digest = orb.load(folder, step)
    counts, labels, missed = Counter(), defaultdict(list), defaultdict(Counter)
    for day in sorted(data):
        if day in orb.BLACKOUT:
            continue
        session = Session(day, data, history, vix[day], step, bps)
        split = "early" if day < orb.SPLIT else "late"
        counts["days"] += 1
        counts[split + "_days"] += 1
        counts["symbols_without_history_or_opening"] += len(orb.SYMBOLS) - len(session.features)
        for lot, t, other, reason, kind in session.cases(counts):
            eligible = reason == "eligible"
            for h in HORIZONS:
                result, status = session.outcomes(lot, t, other, h, eligible)
                if not result:
                    counts[f"{status}_{h}m"] += 1
                elif eligible:
                    counts[f"{status}_{h}m"] += 1
                    labels[f"{split}_{kind}_{h}m"].append((day, result))
                    labels[f"{split}_all_{h}m"].append((day, result))
                else:
                    # Label only the best rejected comparison, never switch into it.
                    delta = result["cash_add"] - result["hold"]
                    label = (
                        "missed_positive"
                        if delta > 1e-7
                        else "avoided_negative" if delta < -1e-7 else "flat"
                    )
                    missed[f"{split}_{reason}_{h}m"][label] += 1
    for split in ("early", "late"):
        counts[split + "_paired_sessions_60m"] = len(
            {day for day, _ in labels.get(f"{split}_all_60m", [])}
        )
    return dict(
        tape_sha256=digest,
        step=step,
        round_trip_bps=bps,
        coverage=counts,
        eligible={k: summary(v) for k, v in labels.items()},
        rejected_cash_add=missed,
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--step", type=int, choices=(1, 5), default=5)
    parser.add_argument("--bps", type=int, default=10)
    args = parser.parse_args()
    print(json.dumps(study(args.folder, args.step, args.bps), sort_keys=True))
