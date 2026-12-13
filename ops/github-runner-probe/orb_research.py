"""Offline diagnostic. No account, order routing or production settings.
Input: Yahoo chart responses <symbol>-5m.json in a private local folder.
Run python3 orb_research.py FOLDER. Results are basis points per fixed notional.
"""
import datetime as dt
import json
import math
import sys
from pathlib import Path
from market_observation import ET, instant, rank_candidates, stamp

SYMBOLS = 'SPY QQQ NVDA AAPL META MSFT ORCL AMD GLD XLF XLE XOP OIH URA XLP'.split()
STEP = dt.timedelta(minutes=5)
BLACKOUT = {'2026-10-29','2026-11-04','2026-11-05'}
RULES = ('first','rank','confirm','bull','reversal','30m','120m')


def load(folder, symbols=SYMBOLS, interval='5m'):
    days = {}
    for symbol in symbols:
        raw = json.loads((Path(folder)/f'{symbol}-{interval}.json').read_text())
        data, = raw['chart']['result']
        if data['meta']['symbol'] != symbol or data['meta']['dataGranularity'] != interval:
            raise ValueError('Wrong symbol or interval')
        quotes, = data['indicators']['quote']
        for i, epoch in enumerate(data['timestamp']):
            t = dt.datetime.fromtimestamp(epoch,ET)
            day = t.date().isoformat()
            opened = t.replace(hour=9,minute=30,second=0,microsecond=0)
            end = 13 if day=='2026-11-27' else 16
            if not opened<=t<opened.replace(hour=end,minute=0):
                continue
            k, rem = divmod(t-opened,dt.timedelta(minutes=int(interval[:-1])))
            by_symbol = days.setdefault(day,{}).setdefault(symbol,{})
            if rem or k in by_symbol:
                raise ValueError('Misaligned or duplicate bar')
            by_symbol[k] = dict(t=stamp(t), **{name[0]:quotes[name][i] for name in
                                             ('open','high','low','close','volume')})
    return days


def valid(b):
    return b and all(isinstance(b[k],(float,int)) and math.isfinite(b[k]) and b[k]>0
                     for k in 'ohlcv') and b['l']<=min(b['o'],b['c'])<=max(b['o'],b['c'])<=b['h']


def choose(series, i, symbols=SYMBOLS):
    """i is the first unseen bar. Never read it to select or filter candidates."""
    if any(not valid(series.get(s,{}).get(j)) for s in symbols
           for j in [*range(6),*range(i-6,i)]):
        return None
    opened = instant(series['SPY'][0]['t'])
    data = {s:[series[s][j] for j in range(i-6,i)] for s in symbols}
    rank = rank_candidates(data,symbols,opened,opened+i*STEP)
    if rank['status']!='observed':
        return None
    levels = {s:max(series[s][j]['h'] for j in range(6))*1.002 for s in symbols}
    buys = [s for s in symbols if series[s][i-1]['c']>levels[s]]
    leaders = [r['symbol'] for r in rank['ranking'] if r['positive'] and r['symbol'] in buys]
    confirmed = [s for s in leaders if series[s][i-2]['c']>levels[s]]
    bull = all(series[s][i-1]['c']>series[s][0]['o'] for s in ('SPY','QQQ'))
    pick = confirmed[0] if confirmed else None
    return dict(first=buys[0] if buys else None,rank=leaders[0] if leaders else None,
                confirm=pick,bull=pick if bull else None, reversal=pick,**{'30m':pick,'120m':pick})


def outcome(bars, i, rule, cost=5, delay=1):
    # Wait an entire extra bar after signal. Gap through stop fills at worse open.
    if delay not in (1,2):
        raise ValueError("Expected one or two bars of latency")
    start = i+delay
    limit = start+{'30m':6,'120m':24}.get(rule,12)
    high = max(bars[k]['h'] for k in range(6))
    if not valid(bars.get(start)):
        return None
    entry = bars[start]['o']
    sl,tp = entry*.99,entry*1.014
    reversal_at = None
    for k in range(start,limit+1):
        b = bars.get(k)
        if k==limit or k==reversal_at:
            price = b.get('o') if b else None
            if not isinstance(price,(float,int)) or not math.isfinite(price) or price<=0:
                return None
            break
        if not valid(b):
            return None
        if b['l']<=sl:
            price = min(b['o'],sl)
            break
        if b['h']>=tp:
            price = tp
            break
        if rule in ('reversal','slow') and b['c']<high and reversal_at is None:
            reversal_at = k+(2 if rule=='slow' else 1)
    return (price/entry-1)*10000-cost


def replay(series, cost=5):
    # One slot per day per variant. A missing decision cannot roll to a later win.
    results = {}
    for i in range(9,24):
        picks = choose(series,i)
        if picks is None:
            return None
        for rule,s in picks.items():
            if s and rule not in results:
                value = outcome(series[s],i,rule,cost)
                if value is None:
                    return None
                results[rule] = value
        if len(results)==len(RULES):
            break
    return results


def breakouts(bars, cost=5):
    """First eligible close per instrument per session. Labels never feed selection."""
    if any(not valid(bars.get(j)) for j in range(6)):
        return None
    high = max(bars[k]['h'] for k in range(6))
    for i in range(9,24):
        if not valid(bars.get(i-1)):
            return None
        if bars[i-1]['c'] <= high*1.002:
            continue
        if any(not valid(bars.get(j)) for j in range(i,i+6)):
            return None
        exits = [outcome(bars,i,r,cost) for r in ('first','slow','reversal')]
        if None in exits:
            return None
        return dict(index=i, context=context(bars,i), failed=any(bars[j]['c']<high for j in range(i,i+6)),
                    regained=bars[i+5]['c']>high*1.002,
                    delayed_below=bars[i+1]['o']<=high*1.002,
                    base=exits[0], slow=exits[1], reversal=exits[2])
    return {}


def context(bars,i):
    """Six completed bars. Simple ATR in bp and mean dollar turnover, not spread."""
    if any(not valid(bars.get(j)) for j in range(i-7,i)):
        return None
    tr = turnover = 0
    for j in range(i-6,i):
        prev = bars[j-1]['c']
        b = bars[j]
        tr += max(b['h'],prev)-min(b['l'],prev)
        turnover += b['v']*b['c']
    return tr*10000/(6*bars[i-1]['c']), turnover/6


def breakout_report(days, dates):
    observations = [breakouts(days[d].get(s,{})) for d in dates for s in SYMBOLS]
    signals = [x for x in observations if x]
    print('missing',observations.count(None),'signals',len(signals))
    # Descriptive strata only. Symbol-days are correlated, not independent trades.
    known = [x for x in signals if x['context'] is not None]
    print('unknown context',len(signals)-len(known))
    for name,feature,threshold in [('decision_index_18_is_11_ET',lambda x:x['index'],18),
                                   ('atr6_bp',lambda x:x['context'][0],25),
                                   ('turnover_usd',lambda x:x['context'][1],10_000_000)]:
        for lower in (True,False):
            group = [x for x in known if (feature(x)<threshold)==lower]
            print(name,'<' if lower else '>=',threshold,len(group),
                  'failed',sum(x['failed'] for x in group),
                  'mean_delta_bp',{k:round(sum(x[k]-x['base'] for x in group)/len(group),2)
                                   for k in ('reversal','slow')} if group else None)
    for label,rows in [('all',signals),('back_inside_30m',[x for x in signals if x['failed']]),
                       ('delayed_below',[x for x in signals if x['delayed_below']])]:
        if rows:
            print(label,len(rows),'above_at_30m',sum(x['regained'] for x in rows),
                  'mean_bps', {k:round(sum(x[k] for x in rows)/len(rows),2) for k in ('base','reversal','slow')})


def report(days):
    dates = sorted(days)
    if len(dates)!=60:
        raise ValueError('Expected 60 sessions for fixed split')
    breakout_report(days,[d for d in dates[30:] if d not in BLACKOUT and d!='2026-11-27'])
    for cost in (0,5,10):
        results = {d:replay(days[d],cost) for d in dates if d not in BLACKOUT and d!='2026-11-27'}
        for lo,hi in [(0,30),(30,40),(40,50),(50,60),(30,60)]:
            rows = [results[d] for d in dates[lo:hi] if results.get(d) is not None]
            print(cost,dates[lo],dates[hi-1],len(rows),{
                r:(sum(r in x for x in rows),round(sum(x.get(r,0) for x in rows),1))
                for r in RULES})


if __name__=='__main__':
    report(load(sys.argv[1]))

