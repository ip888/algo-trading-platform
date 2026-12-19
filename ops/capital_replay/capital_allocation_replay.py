#!/usr/bin/env python3
"""Offline, deterministic sizing-policy comparator. Never connects to a broker.

This isolates allocation only; it is not a strategy, liquidity or execution backtest.
Feed identical point-in-time approved/rejected candidates to both policy arms.
See README for schema and limitations.
"""
from dataclasses import dataclass, field
from datetime import datetime, timezone
from decimal import Decimal as D, ROUND_FLOOR
import argparse
import hashlib
import json
from pathlib import Path

ZERO, ONE, BPS = D(0), D(1), D(10000)


def number(value, name, lower=ZERO, upper=None, *, strict=False):
    if isinstance(value, bool):
        raise ValueError(f"invalid {name}")
    try:
        n = D(str(value))
    except Exception:
        raise ValueError(f"invalid {name}") from None
    if not n.is_finite() or n < lower or (strict and n == lower) or (upper is not None and n > upper):
        raise ValueError(f"invalid {name}")
    return n


def timestamp(value):
    try:
        t = datetime.fromisoformat(value.replace('Z', '+00:00'))
    except (ValueError, AttributeError):
        raise ValueError('invalid timestamp') from None
    if t.tzinfo is None or t.utcoffset() != timezone.utc.utcoffset(t):
        raise ValueError('timestamp must be UTC')
    return t


def floor_step(value, step):
    return (max(ZERO, value) / step).to_integral_value(rounding=ROUND_FLOOR) * step


@dataclass(frozen=True)
class Policy:
    initial_capital: D
    configured_max: D
    baseline_effective_max: D
    min_position: D
    per_trade_risk: D
    aggregate_risk: D
    gross_limit: D
    reserve: D
    spread_slippage_bps: D
    fee_bps: D
    qty_step: D
    max_positions: int

    @classmethod
    def parse(cls, config):
        fractions = ['configured_max', 'baseline_effective_max', 'min_position', 'per_trade_risk',
                     'aggregate_risk', 'gross_limit', 'reserve']
        if type(config['max_positions']) is not int or config['max_positions'] < 1:
            raise ValueError('invalid max_positions')
        kw = {k: number(config[k], k, ZERO, ONE) for k in fractions}
        if kw['baseline_effective_max'] > kw['configured_max']:
            raise ValueError('baseline effective cap exceeds hard cap')
        if kw['per_trade_risk'] > kw['aggregate_risk']:
            raise ValueError('per-trade risk exceeds aggregate cap')
        if kw['min_position'] > kw['configured_max']:
            raise ValueError('min position exceeds configured cap')
        if kw['configured_max'] <= ZERO or kw['gross_limit'] <= ZERO or kw['reserve'] >= ONE:
            raise ValueError('invalid exposure/reserve caps')
        return cls(initial_capital=number(config['initial_capital'], 'initial_capital', strict=True),
                   spread_slippage_bps=number(config['spread_slippage_bps'], 'spread_slippage_bps', upper=D(9999)),
                   fee_bps=number(config['fee_bps'], 'fee_bps', upper=D(9999)),
                   qty_step=number(config['qty_step'], 'qty_step', strict=True),
                   max_positions=config['max_positions'], **kw)

    def buy_cost(self, mark):
        return mark * (ONE + self.spread_slippage_bps/BPS) * (ONE + self.fee_bps/BPS)

    def sell_net(self, mark):
        return mark * (ONE - self.spread_slippage_bps/BPS) * (ONE - self.fee_bps/BPS)


@dataclass
class Position:
    symbol: str
    qty: D
    entry_cost: D
    stop: D
    accumulated_pnl: D = ZERO


@dataclass
class Replay:
    policy: Policy
    active_cap: D
    cash: D = field(init=False)
    positions: dict = field(default_factory=dict)
    marks: dict = field(default_factory=dict)
    blocks: dict = field(default_factory=dict)
    entry_fills: int = 0
    exit_fills: int = 0
    closed_pnl: list = field(default_factory=list)
    realized_pnl: D = ZERO
    peak: D = field(init=False)
    max_drawdown: D = ZERO
    peak_gross: D = ZERO
    peak_admitted_stop_risk: D = ZERO
    weighted_gross: D = ZERO
    seconds: D = ZERO

    def __post_init__(self):
        self.cash = self.peak = self.policy.initial_capital

    def gross(self):
        return sum((pos.qty*self.marks[pos.symbol] for pos in self.positions.values()), ZERO)

    def equity(self):
        return self.cash + self.gross()

    def open_risk(self):
        # Risk to the stop measured conservatively at max(book unit cost, marked value).
        # Gap risk remains unbounded by this estimate; it is not a guaranteed loss limit.
        return sum((pos.qty * max(ZERO, max(pos.entry_cost, self.marks[pos.symbol])
                                 - self.policy.sell_net(pos.stop))
                    for pos in self.positions.values()), ZERO)

    def observe(self):
        eq = self.equity()
        if eq <= ZERO:
            raise ValueError('nonpositive replay equity')
        self.peak = max(self.peak, eq)
        self.max_drawdown = max(self.max_drawdown, (self.peak - eq)/self.peak)
        self.peak_gross = max(self.peak_gross, self.gross()/eq)

    def accrue(self, seconds):
        self.weighted_gross += self.gross()/self.equity()*seconds
        self.seconds += seconds

    def block(self, reason):
        self.blocks[reason] = self.blocks.get(reason, 0)+1

    def enter(self, candidate, pending_notional, pending_stop_risk):
        p = self.policy
        if not candidate['approved']:
            return self.block('pre_sizing_gate')
        symbol = candidate['symbol']
        if len(self.positions) >= p.max_positions:
            return self.block('position_count')
        if any(pos.symbol == symbol for pos in self.positions.values()):
            return self.block('existing_symbol')
        mark = self.marks[symbol]
        stop = candidate['stop']
        if stop <= ZERO or stop >= mark:
            return self.block('invalid_stop')
        eq = self.equity()
        unit_cost = p.buy_cost(mark)
        unit_risk = unit_cost - p.sell_net(stop)
        # All limits cap shares in their own units; never enlarge risk to meet a minimum.
        available_cash = max(ZERO, self.cash - eq*p.reserve - pending_notional)
        gross_room = max(ZERO, eq*p.gross_limit - self.gross() - pending_notional)
        risk_room = max(ZERO, eq*p.aggregate_risk - self.open_risk() - pending_stop_risk)
        # Account for the immediate mark-to-market drag of buying at costs; denominators
        # keep percentage caps true even against equity after the modeled transaction.
        drag = unit_cost - mark
        caps = {
            'requested_size': eq*candidate['requested_equity_fraction']/unit_cost,
            'policy_cap': eq*self.active_cap/(unit_cost + self.active_cap*drag),
            'available_cash': available_cash/(unit_cost - p.reserve*drag),
            'gross_exposure': gross_room/(mark + p.gross_limit*drag),
            'per_trade_risk': eq*p.per_trade_risk/(unit_risk + p.per_trade_risk*drag),
            'aggregate_risk': risk_room/(unit_risk + p.aggregate_risk*drag),
        }
        reason = min(caps, key=caps.get)
        qty = floor_step(caps[reason], p.qty_step)
        if qty == ZERO or qty*unit_cost < eq*p.min_position:
            return self.block('below_minimum:' + reason)
        self.cash -= qty*unit_cost
        self.positions[candidate['id']] = Position(symbol, qty, unit_cost, stop)
        self.entry_fills += 1
        eq = self.equity()
        # Existing holdings may drift past caps while marked; do not admit more exposure then.
        tol = D('0.000000000001')
        if (self.cash + tol < eq*p.reserve+pending_notional
                or self.gross()+pending_notional > eq*p.gross_limit+tol
                or self.open_risk()+pending_stop_risk > eq*p.aggregate_risk+tol
                or qty*unit_risk > eq*p.per_trade_risk+tol
                or qty*unit_cost > eq*self.active_cap+tol):
            raise AssertionError('allocation violated hard constraint')
        self.peak_admitted_stop_risk = max(self.peak_admitted_stop_risk,
                                            (self.open_risk()+pending_stop_risk)/eq)
        self.observe()

    def exit(self, cid, fraction):
        if cid not in self.positions:
            return  # This replay arm did not admit the counterfactual candidate.
        p = self.policy
        pos = self.positions[cid]
        qty = pos.qty if fraction == ONE else floor_step(pos.qty*fraction, p.qty_step)
        if qty == ZERO:
            return
        net = p.sell_net(self.marks[pos.symbol])
        pnl = qty*(net-pos.entry_cost)
        pos.accumulated_pnl += pnl
        self.realized_pnl += pnl
        self.cash += qty*net
        pos.qty -= qty
        self.exit_fills += 1
        if pos.qty == ZERO:
            self.closed_pnl.append(pos.accumulated_pnl)
            del self.positions[cid]
        self.observe()

    def report(self):
        # Aggregate only. No identifiers, event rows, account information or raw logs.
        wins = sum((p for p in self.closed_pnl if p > ZERO), ZERO)
        losses = -sum((p for p in self.closed_pnl if p < ZERO), ZERO)
        return dict(entry_simulated_fills=self.entry_fills, exit_simulated_fills=self.exit_fills,
                    closed_positions=len(self.closed_pnl), remaining_positions=len(self.positions),
                    skip_reasons=self.blocks, return_pct=100*(self.equity()/self.policy.initial_capital-ONE),
                    realized_return_pct=100*self.realized_pnl/self.policy.initial_capital,
                    max_observed_drawdown_pct=100*self.max_drawdown, peak_gross_pct=100*self.peak_gross,
                    time_weighted_gross_pct=(100*self.weighted_gross/self.seconds if self.seconds else None),
                    peak_admitted_modeled_stop_risk_pct=100*self.peak_admitted_stop_risk,
                    closed_position_profit_factor=(wins/losses if losses else None))


def replay(doc):
    if doc.get('source') not in ('synthetic', 'historical_candidate_replay'):
        raise ValueError('source must declare synthetic or historical_candidate_replay')
    if doc['source'] == 'historical_candidate_replay' and not doc.get('provenance'):
        raise ValueError('historical source requires provenance')
    p = Policy.parse(doc['policy'])
    arms = {'reference_static_cap': Replay(p, p.baseline_effective_max),
            'candidate_configured_cap': Replay(p, p.configured_max)}
    seen, finished = set(), set()
    previous = None
    for snap in doc['timeline']:
        now = timestamp(snap['at'])
        if previous is not None:
            if now <= previous:
                raise ValueError('timeline must be strictly increasing')
            seconds = D(str((now-previous).total_seconds()))
            for arm in arms.values():
                arm.accrue(seconds)
        previous = now
        marks = {symbol: number(mark, 'mark', strict=True) for symbol, mark in snap['marks'].items()}
        pending = number(snap['pending_notional'], 'pending_notional')
        pending_risk = number(snap['pending_stop_risk'], 'pending_stop_risk')
        for arm in arms.values():
            if not all(pos.symbol in marks for pos in arm.positions.values()):
                raise ValueError('missing current mark for open position')
            arm.marks = marks
            arm.observe()
        exit_ids = set()
        for ex in snap.get('exits', []):
            cid = ex['id']
            if cid in exit_ids or cid not in seen or cid in finished:
                raise ValueError('unknown, duplicate or completed exit id')
            exit_ids.add(cid)
            fraction = number(ex['fraction'], 'exit fraction', upper=ONE, strict=True)
            if fraction == ONE:
                finished.add(cid)
            for arm in arms.values():
                arm.exit(cid, fraction)
        for cand in snap.get('candidates', []):
            cid = cand['id']
            if not isinstance(cid, str) or not cid or cid in seen or type(cand['approved']) is not bool:
                raise ValueError('invalid candidate id or approval')
            if cand['symbol'] not in marks:
                raise ValueError('candidate has no contemporaneous mark')
            seen.add(cid)
            candidate = dict(cand, stop=number(cand['stop'], 'stop'),
                             requested_equity_fraction=number(cand['requested_equity_fraction'], 'requested_equity_fraction', upper=ONE))
            for arm in arms.values():
                arm.enter(candidate, pending, pending_risk)
    if previous is None or any(arm.seconds == 0 for arm in arms.values()):
        raise ValueError('replay requires at least two timestamps')
    if any(arm.positions for arm in arms.values()):
        raise ValueError('replay window must finish with explicit modeled exits')
    return dict(source=doc['source'], scope='allocation-only; modeled fills, not execution or profitability validation',
                input_candidates=len(seen), **{k: arm.report() for k, arm in arms.items()})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('input', type=Path)
    args = parser.parse_args()
    raw = args.input.read_bytes()
    report = replay(json.loads(raw, parse_float=D))
    report['input_sha256'] = hashlib.sha256(raw).hexdigest()
    print(json.dumps(report, indent=2, sort_keys=True, default=lambda x: round(float(x), 8)))


if __name__ == '__main__':
    main()
