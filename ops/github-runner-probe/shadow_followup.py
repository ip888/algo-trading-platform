"""Private, offline comparison of two decrypted observations. Never prints or submits."""
from datetime import timedelta
from market_observation import instant, number, stamp, BENCHMARKS


def _proxy(bars, symbol, entry, exit_at, cost):
    def price(at):
        matches = [b for b in bars[symbol] if instant(b['t']) == at]
        bar, = matches
        value = number(bar['o'])
        if value <= 0:
            raise ValueError()
        return value
    try:
        return (price(exit_at) / price(entry) - 1) * 10000 - cost
    except (KeyError, TypeError, ValueError, OverflowError):
        return None


def _fill_summary(snapshot, order, cutoff):
    unknown = {'status':'unknown'}
    if snapshot.get('activities_complete') is not True:
        return unknown
    fills = {}
    for f in snapshot['fills']:
        if f['order_id'] != order['id']:
            continue
        if (not f['id'] or f['symbol'] != order['symbol'] or f['side'] != 'buy'
                or not instant(order['submitted_at']) <= instant(f['transaction_time']) <= cutoff):
            return unknown
        pair = number(f['qty']), number(f['price'])
        if min(pair) <= 0 or fills.setdefault(f['id'], pair) != pair:
            return unknown
    qty = sum(q for q,p in fills.values())
    if abs(number(order['filled_qty']) - qty) > 1e-9:
        return unknown
    return dict(status='matched' if qty else 'no_fill_observed', count=len(fills),
                average_price=sum(q*p for q,p in fills.values())/qty if qty else None)


def compare_snapshots(first, later, roundtrip_bps):
    """One fixed shadow choice. Subsequent orders are temporal associations only."""
    unknown = dict(status='incomplete', shadow_only=True, signal_link_verified=False)
    try:
        cost = number(roundtrip_bps)
        a,b = first['shadow_universe'], later['shadow_universe']
        trace = a['trace']
        at = instant(trace['as_of'])
        finished = instant(first['capture_finished_at'])
        cutoff = instant(later['observed_at'])
        session = first['session']
        entry = at + timedelta(minutes=5)
        end = entry + timedelta(minutes=30)
        if (cost < 0 or any(s.get('completed') is not True for s in (first,later))
                or any(session[k] != later['session'][k] for k in ('open','close'))
                or not a['feed'] or a['feed'] != b['feed'] or trace['status'] != 'observed'
                or trace['version'] != 1 or trace['shadow_only'] is not True
                or not instant(session['entry_eligible_at']) <= at <= instant(first['observed_at'])
                <= finished < entry <= cutoff or end >= instant(session['close'])):
            return unknown
        leader = trace['rank_leader']
        ranks = {r['symbol']:r['rank'] for r in trace['candidates']}
        if not ranks or (leader is not None and ranks.get(leader) != 1):
            return unknown
        result = dict(unknown, status='observed', as_of=stamp(at), leader=leader,
                      entry=stamp(entry), exit=stamp(end), cost_bps=cost,
                      orders_status='unknown', proxy_status='pending')
        if cutoff >= end + timedelta(minutes=5):
            symbols = dict.fromkeys([*BENCHMARKS,*ranks])
            returns = {s:_proxy(b.get('bars',{}),s,entry,end,cost) for s in symbols}
            result.update(proxy_net_bps=returns, leader_net_bps=returns[leader] if leader else 0,
                          proxy_status='partial' if None in returns.values() else 'complete')
    except (KeyError, ValueError, TypeError, AttributeError, OverflowError):
        return unknown
    # Execution evidence is optional and independent of the frozen comparison.
    try:
        orders = later.get('session_orders',{})
        db = later.get('database',{})
        if (orders.get('status') != 'ok' or db.get('status') != 'ok'
                or not isinstance(db.get('broker_entry_intents'), list)):
            return result
        linked = []
        for order in orders['value']:
            if order['side'] != 'buy' or not finished < instant(order['submitted_at']) < entry:
                continue
            symbol = order['symbol']
            cid = order.get('client_order_id')
            if not cid or not order['id']:
                continue
            matches = [r for r in db['broker_entry_intents'] if r['client_order_id']==cid]
            if len(matches)!=1 or matches[0]['symbol']!=symbol or matches[0]['broker']!='alpaca':
                continue
            # Malformed execution evidence cannot invalidate an independent frozen choice.
            try:
                summary = _fill_summary(later, order, cutoff)
            except (KeyError, ValueError, TypeError, AttributeError, OverflowError):
                summary = {'status': 'unknown'}
            linked.append(dict(order_id=order['id'],symbol=symbol,rank=ranks.get(symbol),
                               fills=summary))
        result.update(orders_status='retained_intents_only', linked_orders=linked)
        return result
    except (KeyError, ValueError, TypeError, AttributeError, OverflowError):
        return result


# Fixed sensitivity assumption, never an execution quote or an order instruction.
SHADOW_COST_BPS = 10
STEP = timedelta(minutes=5)


def _freeze(universe, opened, at, cost):
    from market_observation import rank_candidates
    targets = universe['targets']
    if (not isinstance(targets, list) or not 1 <= len(targets) <= 30
            or any(not isinstance(s, str) or not s.isascii() or not s.isalpha() or len(s) > 8
                   for s in targets) or len(set(targets)) != len(targets)):
        raise ValueError()
    ranked = rank_candidates(universe['bars'], targets, opened, at)
    if ranked['status'] != 'observed':
        raise ValueError()
    rows = []
    eligible = []
    for row in ranked['ranking']:
        edge = number(row['score'] * 10000 - cost)
        reason = ('nonpositive' if row['return_30m'] <= 0 else
                  'below_benchmark' if row['excess'] <= 0 else
                  'below_cost' if edge <= 0 else
                  'selected' if not eligible else 'runner_up' if len(eligible) == 1 else 'lower_rank')
        if reason in ('selected', 'runner_up'):
            eligible.append(row['symbol'])
        rows.append(dict(symbol=row['symbol'], reason=reason, relative_return=number(row['excess']),
                         momentum=number(row['return_30m']), efficiency=number(row['efficiency']),
                         score_after_cost_bps=edge))
    leader, second = (eligible + [None, None])[:2]
    return dict(as_of=stamp(at), selected=leader, runner_up=second, features=rows,
                roundtrip_assumption_bps=cost, model='relative_momentum_30m_v1')


def _labels(choice, bars, cutoff, close):
    """Never advance to a different candidate or a substitute price after the decision."""
    entry = instant(choice['as_of']) + STEP
    labels = {}
    for minutes in (15, 30, 60):
        end = entry + timedelta(minutes=minutes)
        if end >= close:
            label = dict(status='outside_session')
        elif cutoff < end + STEP:
            label = dict(status='pending')
        elif choice['selected'] is None:
            label = dict(status='abstained')
        else:
            values = {}
            for role in ('selected', 'runner_up'):
                symbol = choice[role]
                if not symbol:
                    continue
                try:
                    pair = []
                    for timestamp in (entry, end):
                        bar, = [b for b in bars[symbol] if instant(b['t']) == timestamp]
                        o,h,l,c,v = (number(bar[k]) for k in 'ohlcv')
                        if v <= 0 or not 0 < l <= min(o,c) <= max(o,c) <= h:
                            raise ValueError()
                        pair.append(o)
                    values[role] = number((pair[1]/pair[0]-1)*10000 - choice['roundtrip_assumption_bps'])
                except (KeyError, ValueError, TypeError, OverflowError):
                    values[role] = None
            label = dict(status='partial' if None in values.values() else 'complete', net_proxy_bps=values)
        labels[str(minutes)] = label
    return labels


def private_opportunities(snapshot):
    """Runner only. Reconstructed labels condition on today's current target list."""
    unknown = dict(status='incomplete', shadow_only=True, linked_to_order=False)
    try:
        u = snapshot['shadow_universe']
        session = snapshot['session']
        opened, close, eligible = (instant(session[k]) for k in ('open','close','entry_eligible_at'))
        now, finished = (instant(snapshot[k]) for k in ('observed_at','capture_finished_at'))
        at = instant(u['as_of'])
        if (snapshot['completed'] is not True or u['shadow_only'] is not True or not u['feed']
                or not opened <= eligible <= at <= now <= finished < at+STEP
                or finished >= close or (at-opened)%STEP or close-opened > timedelta(hours=7)
                or u['status'] != 'observed'):
            return unknown
        choice = _freeze(u, opened, at, SHADOW_COST_BPS)
        # Three separate earlier prefixes, not actual decisions or a frozen historical universe.
        reconstructed = []
        for horizon in (15, 30, 60):
            earlier = at - timedelta(minutes=horizon) - 2*STEP
            if earlier < eligible:
                continue
            try:
                prior = _freeze(u, opened, earlier, SHADOW_COST_BPS)
                label = _labels(prior, u['bars'], at, close)[str(horizon)]
                reconstructed.append(dict(minutes=horizon, choice=prior, outcome=label))
            except (KeyError, ValueError, TypeError, OverflowError):
                reconstructed.append(dict(minutes=horizon, outcome=dict(status='incomplete')))
        return dict(unknown, status='observed', frozen=choice, retrospective_current_universe=reconstructed)
    except (KeyError, ValueError, TypeError, AttributeError, OverflowError):
        return unknown


def compare_horizons(first, later):
    """Offline labels for the same decision across two private snapshots."""
    unknown = dict(status='incomplete', shadow_only=True, linked_to_order=False)
    try:
        frozen = first['opportunities']['frozen']
        b = later['shadow_universe']
        observed = instant(later['observed_at'])
        finished = instant(later['capture_finished_at'])
        opened = instant(first['session']['open'])
        close = instant(first['session']['close'])
        as_of = instant(b['as_of'])
        if (not frozen or private_opportunities(first).get('frozen') != frozen
                or later['completed'] is not True or b['status'] != 'observed'
                or (as_of - opened) % STEP or not opened <= as_of <= close
                or not as_of <= observed <= finished or finished - observed >= STEP
                or not as_of <= min(observed, close) < as_of + STEP
                or (as_of < close and finished >= as_of + STEP)
                or first['shadow_universe']['feed'] != later['shadow_universe']['feed']
                or later['shadow_universe']['shadow_only'] is not True
                or any(first['session'][k] != later['session'][k] for k in ('open','close'))
                or instant(first['capture_finished_at']) >= instant(later['observed_at'])):
            return unknown
        labels = _labels(frozen, b['bars'], as_of, close)
        return dict(unknown, status='observed', choice=frozen, horizons=labels)
    except (KeyError, ValueError, TypeError, AttributeError, OverflowError):
        return unknown
