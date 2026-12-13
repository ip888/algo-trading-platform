"""Fixed-rule chronological ORB proxy. No broker access, tuning or live changes."""
from orb_research import BLACKOUT, SYMBOLS, choose, load, outcome, valid
import statistics
import sys


def signals(series,i):
    picks=choose(series,i)
    if picks is None:
        return None
    above=[]
    for s in SYMBOLS:
        b=series[s]
        if b[i-1]['c']>1.002*max(b[j]['h'] for j in range(6)):
            above.append(s)
    volume=vwap=None
    for s in above:
        b=series[s]
        if volume is None and b[i-1]['v']>statistics.median(b[j]['v'] for j in range(i-7,i-1)):
            volume=s
        if vwap is None:
            if not all(valid(b.get(j)) for j in range(i)):
                return None
            # Typical price approximation, not trade-level VWAP.
            pv=sum((b[j]['h']+b[j]['l']+b[j]['c'])*b[j]['v']/3 for j in range(i))
            if b[i-1]['c']>pv/sum(b[j]['v'] for j in range(i)):
                vwap=s
    rising=all(series[s][i-1]['c']>series[s][0]['o'] for s in ('SPY','QQQ'))
    return dict(A=picks['first'],B=volume,C=vwap,D=picks['first'],E=picks['rank'],
                F=picks['first'] if rising else None)


def compare(series,cost,delay,keys=None):
    # Match at the first opportunity. A veto stays in cash for this day.
    for i in range(9,24):
        if any(not valid(series.get(s,{}).get(i-7)) for s in SYMBOLS):
            return None
        choices=signals(series,i)
        if choices is None:
            return None
        if choices['A'] is None:
            continue
        choices.update(SPY='SPY',QQQ='QQQ')
        row={}
        for key,s in choices.items():
            if keys is not None and key not in keys:
                continue
            if s:
                value=outcome(series[s],i,'reversal' if key=='D' else 'first',cost,delay)
                if value is None:
                    return None
                row[key]=value
        return row
    return {}


def metrics(rows,key):
    # Daily close drawdown on a constant notional, no compounding.
    pnl=peak=dd=losses=worst=0
    trades=[]
    for row in rows:
        if key not in row:
            continue
        value=row[key]
        trades.append(value)
        pnl+=value
        peak=max(peak,pnl)
        dd=max(dd,peak-pnl)
        losses=losses+1 if value<0 else 0
        worst=max(worst,losses)
    win=[v for v in trades if v>0]
    loss=[v for v in trades if v<0]
    mean=lambda a:round(statistics.mean(a),2) if a else None
    return dict(n=len(trades),wins=len(win),losses=len(loss),cash=len(rows)-len(trades),
                avg_win=mean(win),avg_loss=mean(loss),streak=worst,
                net=round(pnl,2) if rows else None,expectancy=mean(trades),
                per_session=round(pnl/len(rows),2) if rows else None,
                worst_leave_one_out=round(pnl-max(trades),2) if len(trades)>1 else None,
                pf_without_best=round((sum(win)-max(win))/-sum(loss),2) if win and loss else None,
                pf=round(sum(win)/-sum(loss),2) if loss else None,dd=round(dd,2))


def paired_advantage(rows,key,control='A'):
    """Fixed notional, cash earns zero. Missing days must be excluded upstream."""
    delta=[r.get(key,0)-r.get(control,0) for r in rows]
    if not delta:
        return None
    return dict(net=round(sum(delta),2),changed=sum(d!=0 for d in delta),
                worst_leave_one_day_out=round(sum(delta)-max(delta),2) if len(delta)>1 else None)


if __name__=='__main__':
    days=load(sys.argv[1])
    dates=sorted(days)
    if len(dates)!=60 or dates[-1]!='2026-12-11':
        raise ValueError('Frozen research window required')
    for cost,delay in [(5,1),(10,2)]:
        for start,end in [(0,30),(30,40),(40,50),(50,60),(30,60)]:
            rows=[compare(days[d],cost,delay) for d in dates[start:end]
                  if d not in BLACKOUT and d!='2026-11-27']
            alternate=[compare(days[d],15-cost,3-delay) for d in dates[start:end] if d not in BLACKOUT and d!="2026-11-27"]
            paired=[r for r,a in zip(rows,alternate) if r is not None and a is not None]
            # Sensitivity only. Preserve the full pre-entry data requirement.
            # Missing exits of unrelated alternatives must not decide the A/F comparison.
            eligible=[days[d] for d in dates[start:end] if d not in BLACKOUT and d!='2026-11-27']
            af=[compare(day,cost,delay,keys=('A','F')) for day in eligible
                if compare(day,15-cost,3-delay,keys=('A','F')) is not None]
            af=[row for row in af if row is not None]
            print('AF sensitivity',cost,start,end,len(af),len(rows),metrics(af,'A'),
                  metrics(af,'F'),paired_advantage(af,'F'))
            for key in [*'ABCDEF','SPY','QQQ']:
                print(cost,start,end,len(paired),len(rows),key,metrics(paired,key),
                      paired_advantage(paired,key))
