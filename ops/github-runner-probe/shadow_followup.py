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
