"""Release C: paired, order-free stress tests of B's hypotheses, never live authorization."""

import argparse
from collections import Counter, defaultdict
from dataclasses import dataclass
from datetime import date, datetime
from zoneinfo import ZoneInfo
from itertools import groupby
import json
import math
from pathlib import Path
import random
import statistics as st

if __package__:
    from . import shadow_portfolio as b
else:
    import shadow_portfolio as b

SCENARIOS = {"normal": (1, 0), "double_cost": (2, 0), "double_cost_delayed": (2, 1)}
HYPOTHESES = ("cash_add", "exit_only", "switch")
# Do not convert development observations into new forward sessions.
FROZEN_THROUGH = date(2026, 12, 23)


@dataclass(frozen=True)
class Choice:
    minute: int
    held: b.Lot
    target: str
    edge: float


def allowed(session, t):
    index = session.vix.get(t // 5 * 5)
    return session.window(t) and index is not None and math.isfinite(index) and 10 <= index <= 25


def decisions(session, counts):
    # B emits one case per lot. A single account cannot spend the same cash twice.
    options = []
    for lot, minute, other, reason, _ in session.cases(counts):
        if reason != "eligible":
            continue
        before = minute - session.step
        if not all(allowed(session, t) for t in (before, minute)):
            counts["regime_or_window"] += 1
            continue
        if session.choice(lot.symbol, before) != (other, "eligible"):
            counts["not_persistent"] += 1
            continue
        ranks = session.ranks(minute)
        options.append(Choice(minute, lot, other, ranks[other].value - ranks[lot.symbol].value))
    reserved_until, seen = -1, set()
    for t, group in groupby(sorted(options, key=lambda x: x.minute), lambda x: x.minute):
        batch = list(group)
        if t < reserved_until:
            counts["overlap"] += len(batch)
            continue
        fresh = [x for x in batch if x.target not in seen]
        counts["repeated_target"] += len(batch) - len(fresh)
        if not fresh:
            continue
        counts["same_interval"] += len(fresh) - 1
        selected = min(fresh, key=lambda x: (-x.edge, x.target, x.held.symbol))
        seen.add(selected.target)
        reserved_until = t + max(b.HORIZONS)
        yield selected


def outcomes(session, choice, horizon, scenario):
    """Freeze selection and horizon. Only forward labels below may read future bars."""
    multiple, delay = SCENARIOS[scenario]
    t, lot, candidate = choice.minute, choice.held, choice.target
    step, cost = session.step, session.cost * multiple
    execute, end = t + delay * step, t + horizon
    if horizon not in b.HORIZONS or end > session.end or execute + step >= end:
        return None, "outside_window"
    bars = session.bars[lot.symbol]
    other = session.bars[candidate]
    mark = bars[t - step][3]

    def liquidation(position, start):
        # B's helper already subtracts the regular terminal fee, replace it once.
        value = session.liquidate(position, start, end)
        return None if value is None else value * (1 - cost) / (1 - session.cost)

    def unchanged(reason):
        return dict.fromkeys(b.ARMS, hold), reason

    hold_net = liquidation(lot, t)
    if hold_net is None:
        return None, "missing_held_path"
    hold = (hold_net / mark - 1) * 5000
    if delay:
        lot = lot.advance(t, bars, step)
        if not isinstance(lot, b.Lot):
            return unchanged("protective_exit_first")
        if not allowed(session, execute) or session.choice(lot.symbol, execute) != (candidate, "eligible"):
            return unchanged("withdrawn_before_sale")
    if not b.usable(bars.get(execute)):
        return None, "missing_sale_price"
    if (not lot.stop < bars[execute][0] < lot.target
            or bars[execute-step][3] < lot.low * .998 or execute-lot.at >= 240):
        return unchanged("protection_preempts")
    if not b.usable(other.get(execute)):
        return None, "missing_add_price"
    sale = bars[execute][0] * (1 - cost) / mark
    add = session.enter(candidate, execute)
    value = liquidation(add, execute)
    if value is None:
        return None, "missing_add_path"
    add_delta = value / (add.paid * (1 + cost)) - 1
    # A successful simulated exit frees only its net proceeds, one interval later.
    switch, reason = sale, "remain_in_cash"
    retry = execute + step
    if allowed(session, retry) and session.choice(lot.symbol, retry) == (candidate, "eligible"):
        if not b.usable(other.get(retry)):
            return None, "missing_replacement_price"
        replacement = session.enter(candidate, retry)
        value = liquidation(replacement, retry)
        if value is None:
            return None, "missing_replacement_path"
        switch *= value / (replacement.paid * (1 + cost))
        reason = "revalidated"
    return dict(hold=hold, cash_add=hold + 5000*add_delta,
                exit_only=5000*(sale-1), switch=5000*(switch-1)), reason


def study(folder, step=5, bps=10):
    if type(bps) not in (int, float) or not 0 < bps <= 50:
        raise ValueError("Invalid round-trip stress assumption")
    data, history, vix, digest = b.orb.load(folder, step)
    counts, labels, reasons = Counter(), defaultdict(list), Counter()
    for day in sorted(data):
        if day in b.orb.BLACKOUT:
            continue
        counts["sessions"] += 1
        sim = b.Session(day, data, history, vix[day], step, bps)
        for choice in decisions(sim, counts):
            counts["decisions"] += 1
            for horizon in b.HORIZONS:
                trials = {k: outcomes(sim, choice, horizon, k) for k in SCENARIOS}
                for k, (_, reason) in trials.items():
                    reasons[f"{horizon}m_{k}_{reason}"] += 1
                if any(value is None for value, _ in trials.values()):
                    counts[f"incomplete_{horizon}m"] += 1
                    continue
                for k, (value, _) in trials.items():
                    labels[f"{horizon}m_{k}"].append((day, value))
    return dict(tape_sha256=digest, step=step, assumed_bps=bps, coverage=counts,
                outcomes=reasons, labels={k:b.summary(v) for k,v in labels.items()},
                evidence="development_only", activation=False)


def drawdown(daily):
    """Drawdown of the cumulative paired daily score in bps, not account drawdown."""
    peak = value = worst = 0
    for x in daily:
        value += x
        peak = max(peak, value)
        worst = max(worst, peak-value)
    return worst


def lower_bound(daily):
    """Circular moving-block bootstrap, five trading days, family of three policies × three horizons."""
    rng = random.Random(23)
    n = len(daily)
    blocks = [sum(daily[(i+j) % n] for j in range(5)) for i in range(n)]
    means = []
    for _ in range(4000):
        total = sum(rng.choice(blocks) for _ in range(n//5))
        start = rng.randrange(n)
        total += sum(daily[(start+j) % n] for j in range(n % 5))
        means.append(total/n)
    return sorted(means)[int(len(means)*.05/(len(HYPOTHESES)*len(b.HORIZONS)))]


def weakest_third(series):
    n = len(series)
    return min(st.mean(series[i*n//3:(i+1)*n//3]) for i in range(3))


def symbol_stress(sessions, scenario, hypothesis):
    """Drop the whole pair on either side, then reweight the surviving sessions equally."""
    symbols = {s for batch in sessions.values() for x in batch for s in (x['held'], x['target'])}
    net, advantage = [], []
    for symbol in symbols:
        days, differences = [], []
        for batch in sessions.values():
            subset = [x[scenario] for x in batch if symbol not in (x['held'], x['target'])]
            if subset:
                days.append(st.mean(pair[hypothesis] for pair in subset))
                differences.append(st.mean(pair[hypothesis] - pair['hold'] for pair in subset))
        if not days:
            # No surviving comparison is insufficient evidence on both axes.
            net.append(0)
            advantage.append(0)
        else:
            net.append(st.mean(days))
            advantage.append(st.mean(differences))
    return min(net), min(advantage)


def decision_key(row):
    return (date.fromisoformat(row['day']), row['minute'], row['deadline'], row['held'], row['target'])


def expected_decisions(roster, hypothesis, horizon, rows):
    """Check scope and index the independent, outcome-free opportunity list."""
    version = roster.get('policy_version')
    if (set(roster) != {'schema','policy_version','hypothesis','horizon','decisions'}
            or roster['schema'] != 'rotation_roster_v1' or roster['hypothesis'] != hypothesis
            or type(roster['horizon']) is not int or roster['horizon'] != horizon
            or not isinstance(version,str) or not version.strip()
            or any(row.get('policy_version') != version for row in rows)
            or not isinstance(roster['decisions'],list)):
        raise ValueError("Invalid roster scope")
    expected = Counter()
    for item in roster['decisions']:
        if (set(item) != {'day','minute','deadline','held','target'}
                or type(item['minute']) is not int or type(item['deadline']) is not int
                or not isinstance(item['held'],str) or not isinstance(item['target'],str)):
            raise ValueError("Invalid roster entry")
        expected[decision_key(item)] += 1
    return expected


def screen(rows, hypothesis, horizon, *, before, roster=None):
    """Screen one preregistered forward study. No connection to live authorization.

    Each row is one non-overlapping, fully observed opportunity with all arms
    and scenarios in net basis points. Missing or invalid rows block review.
    A trusted caller must supply the complete set and verify source provenance.
    """
    if hypothesis not in HYPOTHESES or type(horizon) is not int or horizon not in b.HORIZONS:
        raise ValueError("Unknown hypothesis")
    vetoes = set()
    rows = list(rows)
    expected = None
    if roster is None:
        vetoes.add("missing_roster")
    else:
        expected = expected_decisions(roster, hypothesis, horizon, rows)
        if any(n != 1 for n in expected.values()) or expected != Counter(map(decision_key, rows)):
            vetoes.add("roster_mismatch")
    sessions = defaultdict(list)
    seen = set()
    until = {}
    deadlines = {}
    dated = ((date.fromisoformat(row['day']), row) for row in rows)
    for day, r in sorted(dated, key=lambda x: (x[0], x[1]['minute'])):
        t, target, held = r["minute"], r["target"], r["held"]
        if (day <= FROZEN_THROUGH or day >= before or day.weekday() >= 5 or type(t) is not int
                or type(r['deadline']) is not int or not 0 < r['deadline'] <= 390
                or t < 0 or t + horizon > r['deadline']
                or any(type(s) is not str or not s.isascii() or not s.isalpha() or not s.isupper()
                       for s in (held,target)) or held == target
                or r.get('forward') is not True or r.get('complete') is not True
                or type(r.get('horizon')) is not int or r['horizon'] != horizon
                or r.get('risk_within_limits') is not True
                or r.get('held_out') is not True or r.get('calendar_verified') is not True
                or r.get('execution_verified') is not True):
            vetoes.add("unverified_input")
            continue
        if deadlines.setdefault(day,r['deadline']) != r['deadline']:
            vetoes.add("inconsistent_deadline")
            continue
        if (day,target) in seen or (day,held) in seen or t < until.get(day,0):
            vetoes.add("repeated_or_overlapping")
            continue
        if any(type(r[k].get(a)) not in (float,int) or not math.isfinite(r[k][a])
               for k in SCENARIOS for a in b.ARMS):
            vetoes.add("incomplete_pair")
            continue
        seen.update(((day,target),(day,held)))
        until[day] = t + horizon
        sessions[day].append(r)
    n = sum(map(len,sessions.values()))
    if n < 100:
        vetoes.add("under_100_decisions")
    if len(sessions) < 60:
        vetoes.add("under_60_sessions")
    report = dict(hypothesis=hypothesis, horizon=horizon, sessions=len(sessions), decisions=n,
                  expected_decisions=None if expected is None else len(expected),
                  activation=False, scenarios={})
    if not vetoes:
        for k in SCENARIOS:
            def daily(arm):
                return [st.mean(x[k][arm] for x in batch) for batch in sessions.values()]
            scores = daily(hypothesis)
            baseline = daily('hold')
            delta = [a-b for a,b in zip(scores, baseline)]
            worst_net, worst_advantage = symbol_stress(sessions, k, hypothesis)
            # The best day or symbol can differ between the cash and HOLD comparisons.
            summary = dict(mean_net=st.mean(scores), mean_advantage=st.mean(delta),
                           lower_advantage=lower_bound(delta), lower_net=lower_bound(scores),
                           minimum_period=weakest_third(delta), minimum_net_period=weakest_third(scores),
                           without_best_day=st.mean(sorted(delta)[:-1]),
                           without_best_net_day=st.mean(sorted(scores)[:-1]),
                           worst_symbol_removal=worst_advantage, worst_net_symbol_removal=worst_net,
                           drawdown=drawdown(scores),
                           baseline_drawdown=drawdown(baseline))
            if not all(math.isfinite(value) for value in summary.values()):
                raise ValueError("Nonfinite study statistic")
            if any(summary[field] <= 0 for field in (
                    'lower_net', 'lower_advantage', 'minimum_period', 'minimum_net_period',
                    'without_best_day', 'without_best_net_day', 'worst_symbol_removal',
                    'worst_net_symbol_removal')):
                vetoes.add(k + "_insufficient_edge")
            if min(scores) < min(baseline) or summary['drawdown'] > summary['baseline_drawdown']:
                vetoes.add(k + "_tail_risk")
            report['scenarios'][k] = summary
    report.update(blockers=sorted(vetoes), eligible_for_review=not vetoes)
    return report


def review_document(document, before, *, roster=None):
    # This is an offline trust boundary. A user-supplied flag cannot authorize production.
    if (document.get("schema") != "rotation_forward_v1" or document.get("complete_export") is not True
            or not isinstance(document.get("rows"),list)
            or not isinstance(document.get("policy_version"),str) or not document["policy_version"].strip()
            or any(row.get("policy_version") != document["policy_version"] for row in document["rows"])):
        raise ValueError("invalid study provenance")
    return screen(document["rows"], document["hypothesis"], document["horizon"], before=before,
                  roster=roster)


def unique_keys(items):
    if len(dict(items)) != len(items):
        raise ValueError("duplicate evidence key")
    return dict(items)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("folder", type=Path, nargs="?")
    source.add_argument("--forward", type=Path)
    parser.add_argument("--roster", type=Path, help="Separate pre-outcome decision list for --forward")
    parser.add_argument("--step", type=int, choices=(1,5), default=5)
    parser.add_argument("--bps", type=int, default=10)
    args = parser.parse_args()
    if args.roster and not args.forward:
        parser.error("--roster requires --forward")
    try:
        if args.forward:
            doc = json.loads(args.forward.read_text(), object_pairs_hook=unique_keys)
            roster = json.loads(args.roster.read_text(), object_pairs_hook=unique_keys) if args.roster else None
            result = review_document(doc,datetime.now(ZoneInfo("America/New_York")).date(),roster=roster)
        else:
            result = study(args.folder,args.step,args.bps)
        print(json.dumps(result, sort_keys=True, allow_nan=False))
    except (ValueError, TypeError, KeyError, AttributeError, OSError, OverflowError, IndexError):
        parser.exit(2, "Incomplete or invalid evidence. No decision.\n")
