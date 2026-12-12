"""Offline paired diagnostic, never an execution or strategy backtest.
One slot, 5m delay, 30m hold, no overlap. Input is private session data.
Freeze the symbol list before replay. Do not infer eligibility from later fills.
"""
from datetime import timedelta
from market_observation import instant, number, rank_candidates


def paired_windows(bars, symbols, session, roundtrip_bps):
    cost = number(roundtrip_bps)/10000
    if cost < 0 or not symbols:
        raise ValueError("Require a fixed universe and nonnegative costs")
    start, end = instant(session['open']), instant(session['close'])
    step = timedelta(minutes=5)
    at = start + 9*step
    def quote(symbol, when):
        prices = [number(b['o']) for b in bars[symbol] if instant(b['t']) == when and number(b['v'])>0]
        if len(prices)!=1 or prices[0]<=0:
            raise ValueError("Missing or ambiguous execution proxy")
        return prices[0]
    while at+7*step < end:
        ranking = rank_candidates(bars,symbols,start,at)
        result = {'at':at,'status':'incomplete'}
        if ranking['status']=='observed':
            leader = ranking['leader']
            try:
                returns = {s:quote(s,at+7*step)/quote(s,at+step)-1-cost for s in symbols}
                result.update(status='paired',first=returns[symbols[0]],leader=leader,
                              ranked=returns[leader] if leader else 0.0)
            except (TypeError,ValueError,KeyError):
                pass
        yield result
        at += 7*step
