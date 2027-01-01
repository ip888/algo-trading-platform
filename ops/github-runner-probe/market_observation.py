"""Private read-only observation. The runner must encrypt stdout before publication."""
import datetime as dt
from decimal import Decimal, InvalidOperation
import json
import math
import os
from pathlib import Path
import sqlite3
import time
import urllib.error
import urllib.parse
import urllib.request
from zoneinfo import ZoneInfo

UTC=dt.timezone.utc
ET=ZoneInfo('America/New_York')
TRADING='https://api.alpaca.markets'
DATA='https://data.alpaca.markets'
BENCHMARKS=('SPY','QQQ')
ONLY_SESSION=False


def instant(value):
    if not isinstance(value,str):raise ValueError('Timestamp required')
    parsed=dt.datetime.fromisoformat(value.replace('Z','+00:00'))
    if parsed.tzinfo is None:raise ValueError('Timestamp offset required')
    return parsed.astimezone(UTC)


def number(value):
    if isinstance(value,bool):raise ValueError('Numeric value required')
    value=float(value)
    if not math.isfinite(value):raise ValueError('Finite value required')
    return value


def stamp(value):return value.astimezone(UTC).isoformat().replace('+00:00','Z')


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args):raise ValueError('Redirect refused')


class Reader:
    """GET only. Credentials cannot leave the two fixed Alpaca origins."""
    def __init__(self,headers,deadline_seconds=42,*,dashboard_token=None):
        self.dashboard_token=dashboard_token
        self.headers=headers
        self.deadline=time.monotonic()+deadline_seconds
        self.opener=urllib.request.build_opener(NoRedirect())
    def __call__(self,url):
        parsed=urllib.parse.urlsplit(url)
        origin=f'{parsed.scheme}://{parsed.netloc}'
        if origin not in (TRADING,DATA,'http://127.0.0.1:8080') or parsed.fragment or parsed.username:
            raise ValueError('Read destination not permitted')
        remaining=self.deadline-time.monotonic()
        if remaining<=0:raise TimeoutError('Observation budget exceeded')
        if origin in (TRADING,DATA):
            headers=self.headers
        else:
            if parsed.path not in ('/api/health','/api/heartbeat','/api/trading/paused','/api/bot/behavior'):
                raise ValueError('Unknown dashboard observation')
            headers={'Authorization':'Bearer '+self.dashboard_token} if self.dashboard_token else {}
        request=urllib.request.Request(url,headers=headers,method='GET')
        with self.opener.open(request,timeout=min(6,remaining)) as response:
            raw=response.read(1_000_001)
            if len(raw)>1_000_000:raise ValueError('Response bound exceeded')
            return json.loads(raw)


def attempt(fetch,url):
    try:return {'status':'ok','value':fetch(url)}
    except urllib.error.HTTPError as error:return {'status':'unavailable','http_status':error.code}
    except Exception as error:return {'status':'unavailable','error_type':type(error).__name__}


def value(observation,key,expected):
    result=observation.get(key,{})
    data=result.get('value') if result.get('status')=='ok' else None
    return data if isinstance(data,expected) else None


def account_activity_pages(fetch, day):
    """Enumerate the broker date filter. Late bookings can change later observations."""
    rows = []
    seen = set()
    query = {'date': day, 'direction': 'asc', 'page_size': 100}
    for _ in range(5):
        page = attempt(fetch, TRADING + '/v2/account/activities?' + urllib.parse.urlencode(query))
        if page['status'] != 'ok':
            return {**page, 'value': rows}
        records = page['value']
        if not isinstance(records, list) or len(records) > query['page_size']:
            return {'status': 'invalid_page', 'value': rows}
        for record in records:
            activity_id = record.get('id') if isinstance(record, dict) else None
            if not isinstance(activity_id, str) or not activity_id.strip() or activity_id in seen:
                return {'status': 'invalid_activity_identity', 'value': rows}
            seen.add(activity_id)
            rows.append(record)
        if len(records) < query['page_size']:
            return {'status': 'ok', 'value': rows}
        query['page_token'] = records[-1]['id']
    return {'status': 'page_limit', 'value': rows}


def cash_flow_evidence(activities, day):
    """Summarize signed cash postings, without assuming session attribution."""
    evidence = {
        'status': 'unknown_or_truncated',
        'net_external_cash_flow': None,
        'posting_finality': 'unknown',
        'scope': 'broker_date_filter_verify_ET_attribution_from_timestamps',
    }
    if activities.get('status') != 'ok':
        return evidence
    deposits = Decimal(0)
    withdrawals = Decimal(0)
    count = 0
    for row in activities['value']:
        kind = row.get('activity_type')
        if kind not in ('CSD', 'CSW'):
            continue
        try:
            amount = Decimal(str(row.get('net_amount')))
            if (row.get('date') != day or not math.isfinite(float(amount))
                    or (kind == 'CSD' and amount <= 0)
                    or (kind == 'CSW' and amount >= 0)):
                raise ValueError('Unverified cash posting')
        except (InvalidOperation, ValueError):
            evidence['status'] = 'unknown_cash_posting_fields'
            return evidence
        if kind == 'CSD':
            deposits += amount
        else:
            withdrawals += amount
        count += 1
    evidence.update({
        'status': 'cash_postings_observed' if count else 'no_CSD_or_CSW_observed',
        'broker_date_cash_postings': {
            'date': day,
            'count': count,
            'deposits': str(deposits),
            'withdrawals': str(withdrawals),
            'signed_subtotal': str(deposits + withdrawals),
        },
    })
    return evidence


def session(calendar,now,window_minutes):
    if not isinstance(calendar,list):return {'status':'unknown_calendar'}
    day=now.astimezone(ET).date().isoformat()
    entries=[c for c in calendar if isinstance(c,dict) and c.get('date')==day]
    if not entries:return {'status':'no_regular_session','date':day,'timezone':'America/New_York'}
    if len(entries)!=1:return {'status':'unknown_calendar'}
    try:
        entry=entries[0]
        opened=dt.datetime.fromisoformat(day+'T'+entry['open']).replace(tzinfo=ET).astimezone(UTC)
        closed=dt.datetime.fromisoformat(day+'T'+entry['close']).replace(tzinfo=ET).astimezone(UTC)
        if closed<=opened or not (0<=window_minutes<=390):raise ValueError('Invalid session')
        eligible=min(opened+dt.timedelta(minutes=window_minutes),closed)
        phase='premarket' if now<opened else 'opening_window' if now<eligible else 'regular_session' if now<closed else 'after_close'
        return {'status':phase,'date':day,'timezone':'America/New_York','open':stamp(opened),
                'close':stamp(closed),'entry_eligible_at':stamp(eligible),
                'no_entry_expected':phase!='regular_session'}
    except (ValueError,TypeError,KeyError):return {'status':'unknown_calendar'}


def flatten_orders(orders):
    unique={}
    valid=True
    fields=('symbol','side','type','status','qty','filled_qty','stop_price','trail_price','trail_percent')
    pending=list(orders)
    for order in pending:
        if not isinstance(order,dict) or not isinstance(order.get('id'),str) or not order['id'].strip():
            valid=False;continue
        legs=order.get('legs')
        if legs is not None:
            if not isinstance(legs,list):valid=False;continue
            pending.extend(legs)
        if order['id'] in unique and any(unique[order['id']].get(k)!=order.get(k) for k in fields):
            valid=False
        unique[order['id']]=order
    return list(unique.values()),valid


def protection(positions,orders,complete):
    if not isinstance(positions,list) or not isinstance(orders,list) or complete is not True:
        return {'status':'unknown_order_or_position_coverage','reason':'snapshot_coverage_unavailable'}
    flattened,valid=flatten_orders(orders)
    if not valid:return {'status':'unknown_order_identity','reason':'invalid_or_conflicting_order_identity'}
    findings=[]
    seen_symbols=set()
    for pos in positions:
        try:
            symbol=pos['symbol']
            if not isinstance(symbol,str) or not symbol.strip() or symbol.upper() in seen_symbols:
                return {'status':'unknown_position_or_order_fields','reason':'invalid_or_duplicate_position_identity'}
            seen_symbols.add(symbol.upper())
            quantity=number(pos['qty'])
            precise_quantity=Decimal(str(pos['qty']))
            if precise_quantity==0:continue
            side='sell' if precise_quantity>0 else 'buy'
            required=abs(quantity)
            stops=[]
            for order in flattened:
                if order.get('symbol')!=symbol or order.get('side')!=side:continue
                if order.get('type') not in ('stop','stop_limit','trailing_stop'):continue
                if order.get('status') not in ('new','partially_filled'):continue
                partial = order['status']=='partially_filled'
                qty = Decimal(str(order.get('qty')))
                filled = Decimal(str(order.get('filled_qty',None if partial else 0)))
                price = Decimal(str(order.get('stop_price')))
                if not all(v.is_finite() for v in (qty,filled,price)):
                    raise ValueError()
                if filled<0 or filled>=qty or (filled>0)!=partial or price<=0:
                    return {'status':'attention_required','reason':'inconsistent_active_stop_fields'}
                stops.append({'id':order['id'],'remaining':qty-filled,'type':order['type']})
            coverage=sum((o['remaining'] for o in stops),Decimal(0))
            needed=abs(precise_quantity)
            status='observed' if len(stops)==1 and coverage==needed else 'insufficient' if coverage<needed else 'excess_or_ambiguous'
            for stop in stops:stop['remaining']=float(stop['remaining'])
            coverage=float(coverage)
            findings.append({'symbol':symbol,'position_quantity':required,'stop_quantity':coverage,
                             'status':status,'orders':stops})
        except (KeyError,ValueError,TypeError,InvalidOperation):
            return {'status':'unknown_position_or_order_fields','reason':'invalid_position_or_order_numeric_fields'}
    return {'status':'observed' if all(p['status']=='observed' for p in findings) else 'attention_required',
            'positions':findings,'execution_guaranteed':False,
            'snapshot_atomic':False}



def market_summary(bars,session_info,now,feed):
    summary={'feed':feed,'coverage':'single_exchange' if feed=='iex' else 'delayed_consolidated' if feed=='delayed_sip' else 'consolidated',
             'consolidated_execution_quality_reference':feed=='sip','symbols':{}}
    if not isinstance(bars,dict) or bars.get('next_page_token'):
        summary['status']='unknown_or_truncated';return summary
    data=bars.get('bars')
    if not isinstance(data,dict):summary['status']='unknown_bars';return summary
    try:opened=instant(session_info['open']);closed=instant(session_info['close'])
    except (KeyError,ValueError,TypeError):summary['status']='unknown_session';return summary
    cutoff=min(now,closed)
    for symbol in BENCHMARKS:
        try:
            series=data.get(symbol)
            if not isinstance(series,list) or not series:raise ValueError('Missing bars')
            rows=sorted([(instant(b['t']),number(b['o']),number(b['c'])) for b in series],key=lambda r:r[0])
            rows=[r for r in rows if opened<=r[0] and r[0]+dt.timedelta(minutes=5)<=cutoff]
            if not rows or len({r[0] for r in rows})!=len(rows):raise ValueError('No completed unique bars')
            if rows[0][0]!=opened or any(r[1]<=0 or r[2]<=0 for r in rows):raise ValueError('Opening baseline missing')
            last=rows[-1]
            age=(cutoff-(last[0]+dt.timedelta(minutes=5))).total_seconds()
            gaps=sum(1 for i in range(len(rows)-1) if rows[i+1][0]-rows[i][0]!=dt.timedelta(minutes=5))
            summary['symbols'][symbol]={'status':'gapped' if gaps else 'fresh' if 0<=age<=600 else 'stale',
                'start':stamp(opened),'end':stamp(last[0]+dt.timedelta(minutes=5)),
                'last_completed_close':last[2],'open_to_observed_return':last[2]/rows[0][1]-1,
                'age_seconds':age,'sample_count':len(rows),'gap_count':gaps,'return_kind':'price_return_excludes_dividends'}
        except (ValueError,TypeError,KeyError):summary['symbols'][symbol]={'status':'unknown_or_incomplete'}
    summary['status']='available' if all(s['status']=='fresh' for s in summary['symbols'].values()) else 'incomplete'
    return summary


def rank_candidates(bars, targets, opened, at):
    """Shadow only. Compare six consecutive completed 5m bars on a common clock."""
    step = dt.timedelta(minutes=5)
    if at < opened + 6*step or (at-opened)%step:
        return {'status':'outside_window'}
    windows, missing = {}, []
    for symbol in dict.fromkeys([*BENCHMARKS, *targets]):
        try:
            window = {}
            for bar in bars[symbol]:
                t = instant(bar['t'])
                if not at-6*step <= t < at:
                    continue
                if t in window or (t-opened)%step or number(bar['v'])<=0:
                    raise ValueError()
                o,h,l,c = [number(bar[k]) for k in 'ohlc']
                if not 0 < l <= min(o,c) <= max(o,c) <= h:
                    raise ValueError()
                window[t] = (o,c)
            start = window[at-6*step][0]
            closes = [window[at-i*step][1] for i in range(6,0,-1)]
            path = sum(abs(b-a) for a,b in zip([start]+closes,closes))
            windows[symbol] = (closes[-1]/start-1, abs(closes[-1]-start)/path if path else 0)
        except (TypeError,KeyError,ValueError,OverflowError):
            missing.append(symbol)
    if missing or not targets:
        return {'status':'incomplete','missing':missing,'ranking':[]}
    benchmark = sum(windows[s][0] for s in BENCHMARKS)/len(BENCHMARKS)
    ranking = []
    for s in dict.fromkeys(targets):
        change, efficiency = windows[s]
        excess = change-benchmark
        ranking.append(dict(symbol=s,return_30m=change,excess=excess,efficiency=efficiency,
                            score=excess*efficiency,positive=change>0 and excess>0))
    ranking.sort(key=lambda row:(not row['positive'],-row['score'],row['symbol']))
    return {'status':'observed','as_of':stamp(at),'ranking':ranking,
            'leader':ranking[0]['symbol'] if ranking[0]['positive'] else None}


def shadow_breakout(bars, opened, at):
    """Five-minute close proxy, never an instruction to trade or proof of a fill."""
    step = dt.timedelta(minutes=5)
    try:
        series = {}
        for bar in bars:
            t = instant(bar['t'])
            if not opened <= t < at:
                continue
            if (t-opened)%step or t in series or number(bar['v'])<=0:
                raise ValueError()
            o,h,l,c = [number(bar[k]) for k in 'ohlc']
            if not 0 < l <= min(o,c) <= max(o,c) <= h:
                raise ValueError()
            series[t] = h,c
        if len(series)*step != at-opened:
            raise ValueError()
        high = max(series[opened+i*step][0] for i in range(6))
        closes = [(t+step,series[t][1]) for t in sorted(series)]
        first = next((t for t,c in closes if 9*step<=t-opened<24*step and c>high*1.002),None)
        back = next((t for t,c in closes if first and t>first and c<high),None)
        return dict(status='observed',opening_high=high,first_break=stamp(first) if first else None,
                    first_return_inside=stamp(back) if back else None,
                    followup_30m_complete=bool(first and at-first>=6*step))
    except (TypeError,KeyError,ValueError,OverflowError):
        return {'status':'incomplete'}


def shadow_trace(bars, targets, opened, at, info, ranking, breakouts):
    """Explain one completed-bar observation. Never infer bot decisions or fills."""
    trace = dict(version=1, as_of=stamp(at), shadow_only=True,
                 signal_eligibility_verified=False, actual_decision_linked=False)
    if 'entry_eligible_at' not in info:
        return dict(trace, status='unknown_window')
    if not instant(info['entry_eligible_at']) <= at < instant(info['close']):
        return dict(trace, status='outside_entry_window')
    if ranking.get('status') != 'observed' or ranking.get('as_of') != stamp(at):
        return dict(trace, status='incomplete')
    benchmark = rank_candidates(bars, BENCHMARKS, opened, at)
    if benchmark.get('status') != 'observed':
        return dict(trace, status='incomplete')
    returns = {r['symbol']: r['return_30m'] for r in benchmark['ranking']}
    rows = []
    for rank, row in enumerate(ranking['ranking'], 1):
        symbol = row['symbol']
        orb = breakouts.get(symbol, {})
        if orb.get('status') != 'observed':
            state = 'unknown'
        elif orb.get('first_return_inside'):
            state = 'returned_inside'
        elif orb.get('first_break'):
            state = 'break_observed'
        else:
            state = 'no_break_observed'
        reasons = []
        if row['return_30m'] <= 0:
            reasons.append('nonpositive_return')
        if row['excess'] <= 0:
            reasons.append('not_above_benchmark_mean')
        if not reasons and symbol != ranking['leader']:
            reasons.append('lower_priority')
        rows.append(dict(symbol=symbol, rank=rank, reasons=reasons, orb_history=state))
    if {r['symbol'] for r in rows} != set(targets):
        return dict(trace, status='incomplete')
    return dict(trace, status='observed', benchmark_returns_30m=returns,
                rank_leader=ranking['leader'], candidates=rows,
                rank_outcome='leader' if ranking['leader'] else 'no_positive_candidate')


def shadow_universe(fetch, behavior, info, now, feed):
    raw = behavior.get('targetSymbols')
    if not isinstance(raw,str) or not raw.strip() or 'open' not in info:
        return {'status':'unknown_universe'}
    targets = list(dict.fromkeys(s.strip() for s in raw.split(',')))
    symbols = list(dict.fromkeys([*BENCHMARKS,*targets]))
    if len(symbols)>30 or any(not s.isascii() or not s.isalpha() or len(s)>8 for s in symbols):
        return {'status':'unsupported_universe'}
    opened = instant(info['open'])
    step = dt.timedelta(minutes=5)
    at = opened + ((min(now,instant(info['close']))-opened)//step)*step
    if at < opened+6*step:
        return {'status':'warming_up'}
    query = urllib.parse.urlencode({'symbols':','.join(symbols),'start':stamp(opened),
        'end':stamp(at-dt.timedelta(seconds=1)),'timeframe':'5Min','feed':feed,
        'adjustment':'raw','sort':'asc','limit':2500})
    response = attempt(fetch,DATA+'/v2/stocks/bars?'+query)
    data = value({'data':response},'data',dict)
    if not data or data.get('next_page_token') or not isinstance(data.get('bars'),dict):
        return {'status':'unknown_or_truncated'}
    bars = data['bars']
    ranking = rank_candidates(bars,targets,opened,at)
    breakouts = {s:shadow_breakout(bars.get(s,[]),opened,at) for s in targets}
    trace = shadow_trace(bars, targets, opened, at, info, ranking, breakouts)
    return dict(ranking,feed=feed,targets=targets,breakouts=breakouts,trace=trace,
                bars=bars,signal_eligibility_verified=False,shadow_only=True)


def prefill_context(fetch, fills, info, now, feed):
    """Retrospective comparison only. A fill timestamp is not the signal timestamp."""
    if 'open' not in info or 'close' not in info:
        return {'status':'unknown_session'}
    opened, cutoff = instant(info['open']), min(now, instant(info['close']))
    entries = []
    invalid = False
    for fill in fills:
        if fill.get('side') != 'buy':
            continue
        try:
            at = instant(fill['transaction_time'])
            symbol = fill['symbol']
            if not isinstance(symbol,str) or not symbol.isascii() or not symbol.isalpha():
                raise ValueError()
            if opened <= at < instant(info['close']) and at <= cutoff:
                entries.append((at,symbol))
        except (ValueError,KeyError,TypeError):
            invalid = True
    if not entries:
        return {'status':'invalid_fill' if invalid else 'no_observed_regular_buys'}
    symbols = list(dict.fromkeys(BENCHMARKS + tuple(s for _,s in sorted(entries))))
    query = urllib.parse.urlencode({'symbols':','.join(symbols[:10]),'timeframe':'1Min',
        'start':info['open'],'end':stamp(max(t for t,_ in entries)), 'feed':feed,
        'adjustment':'raw','sort':'asc','limit':4000})
    response = attempt(fetch,DATA+'/v2/stocks/bars?'+query)
    payload = value({'data':response},'data',dict)
    if not payload or payload.get('next_page_token') or not isinstance(payload.get('bars'),dict):
        return {'status':'unknown_or_truncated'}
    rows = []
    minute = dt.timedelta(minutes=1)
    for at,symbol in sorted(entries)[:50]:
        end = at.replace(second=0,microsecond=0)
        row = {'symbol':symbol,'fill_time':stamp(at),'end_exclusive':stamp(end),'status':'incomplete'}
        rows.append(row)
        try:
            returns = {}
            for s in dict.fromkeys((symbol,)+BENCHMARKS):
                bars = sorted((instant(b['t']),b) for b in payload['bars'][s] if opened <= instant(b['t']) < end)
                if not bars or len(bars)*minute != end-opened or any(
                        t != opened+i*minute for i,(t,_) in enumerate(bars)):
                    raise ValueError()
                start, last = number(bars[0][1]['o']), number(bars[-1][1]['c'])
                if min(start,last)<=0:raise ValueError()
                returns[s] = last/start-1
                if s == symbol and len(bars)>=30:
                    highs = [number(b['h']) for _,b in bars[:30]]
                    if min(highs)<=0:raise ValueError()
                    row['opening_30m_high'] = max(highs)
            row.update(status='observed',open_to_last_completed_return=returns)
        except (ValueError,TypeError,KeyError,IndexError):
            continue
    complete = not invalid and len(entries)<=50 and len(symbols)<=10 and all(r['status']=='observed' for r in rows)
    return {'status':'observed' if complete else 'incomplete','feed':feed,'rows':rows,
            'decision_time_verified':False}


def equity_summary(history,session_info,now):
    result={'cash_flow_adjustment':'unknown','performance_return':None,'fees':'unknown','slippage':'unknown'}
    try:
        timestamps=history['timestamp'];equity=history['equity']
        if not isinstance(timestamps,list) or not isinstance(equity,list) or len(timestamps)!=len(equity):raise ValueError('Bad timeseries')
        opened=instant(session_info['open']);closed=min(now,instant(session_info['close']))
        points=[(dt.datetime.fromtimestamp(number(t),UTC),number(e)) for t,e in zip(timestamps,equity)]
        points=[p for p in points if opened<=p[0]<=closed]
        if len(points)<2 or any(e<=0 for _,e in points) or any(points[i][0]>=points[i+1][0] for i in range(len(points)-1)):
            raise ValueError('Insufficient ordered equity')
        peak=points[0][1];drawdown=0
        for _,e in points:
            peak=max(peak,e);drawdown=max(drawdown,(peak-e)/peak)
        age=(closed-points[-1][0]).total_seconds()
        baseline_lag=(points[0][0]-opened).total_seconds()
        expected_step=dt.timedelta(minutes=5)
        irregular_intervals=sum(right[0]-left[0]!=expected_step for left,right in zip(points,points[1:]))
        coverage_complete=baseline_lag==0 and age<expected_step.total_seconds() and irregular_intervals==0
        result.update({'status':'stale_unadjusted' if age>600 else
                       'observed_unadjusted' if coverage_complete else 'partial_unadjusted','age_seconds':age,
            'coverage':{'regular_session_to_cutoff_complete':coverage_complete,
                        'opening_baseline_lag_seconds':baseline_lag,
                        'irregular_interval_count':irregular_intervals},
            'first_timestamp':stamp(points[0][0]),'last_timestamp':stamp(points[-1][0]),
            'first_equity':points[0][1],'last_equity':points[-1][1],'sample_count':len(points),
            'observed_unadjusted_equity_change':points[-1][1]/points[0][1]-1,
            'observed_unadjusted_drawdown':drawdown,
            'interpretation':'Cash transfers can affect this raw equity series; not certified strategy drawdown.'})
    except (ValueError,TypeError,KeyError,OverflowError):result['status']='unknown_or_insufficient'
    return result


def session_orders(fetch, session_info, now):
    """Orders submitted in the observed regular-session interval, including terminal orders."""
    if 'open' not in session_info or now < instant(session_info['open']):
        return {'status': 'outside_observable_session'}
    start = instant(session_info['open'])
    end = min(now, instant(session_info['close']))
    limit = 500
    query = urllib.parse.urlencode({
        'status': 'all', 'limit': limit, 'direction': 'asc', 'nested': 'false',
        'after': stamp(start - dt.timedelta(milliseconds=1)),
        'until': stamp(end + dt.timedelta(milliseconds=1)),
    })
    response = attempt(fetch, TRADING + '/v2/orders?' + query)
    if response['status'] != 'ok':
        return response
    rows = response['value']
    if not isinstance(rows, list) or len(rows) > limit:
        return {'status': 'invalid_response'}
    seen = set()
    selected = []
    try:
        for row in rows:
            order_id = row['id']
            if not isinstance(order_id, str) or not order_id.strip() or order_id in seen:
                return {'status': 'invalid_order_identity'}
            seen.add(order_id)
            submitted = instant(row['submitted_at'])
            if start <= submitted <= end:
                selected.append(row)
    except (TypeError, KeyError, ValueError):
        return {'status': 'invalid_response'}
    return {'status': 'truncated' if len(rows) == limit else 'ok', 'value': selected}


def durable_intent_orders(fetch, database):
    """Read broker evidence for retained SQLite intents without changing either system."""
    keys = {'broker_entry_intents': 'buy', 'broker_exit_intents': 'sell'}
    journals = {key: database.get(key) for key in keys}
    if database.get('status') != 'ok' or any(not isinstance(rows, list) for rows in journals.values()):
        return {'status': 'unknown_database', 'orders': []}
    evidence = []
    for key, side in keys.items():
        for row in journals[key]:
            if len(evidence) == 20:
                return {'status': 'bounded_sample', 'orders': evidence}
            client_id = row.get('client_order_id')
            observed = {'client_order_id': client_id, 'side': side, 'sqlite_state': row.get('state')}
            evidence.append(observed)
            if not isinstance(client_id, str) or not client_id.strip():
                observed['lookup_status'] = 'invalid_identity'
                continue
            query = urllib.parse.urlencode({'client_order_id': client_id})
            response = attempt(fetch, TRADING + '/v2/orders:by_client_order_id?' + query)
            order = value({'order': response}, 'order', dict)
            if order is None:
                observed['lookup_status'] = 'unavailable'
                observed['http_status'] = response.get('http_status')
            elif (order.get('client_order_id') != client_id or order.get('symbol') != row.get('symbol')
                  or order.get('side') != side or not isinstance(order.get('status'), str)):
                observed['lookup_status'] = 'identity_or_status_unverified'
            else:
                observed['lookup_status'] = 'observed'
                observed['broker_status'] = order['status']
                observed['filled_qty'] = order.get('filled_qty')
                # Private evidence for offline lot matching. Never add to PUBLIC_STATUS.
                for field in ('symbol', 'qty', 'filled_at', 'filled_avg_price'):
                    observed[field] = order.get(field)
    status = 'observed' if all(row['lookup_status'] == 'observed' for row in evidence) else 'incomplete'
    return {'status': status, 'orders': evidence}


def position_reconciliation(positions, database):
    """Compare reported quantities from independently read broker and SQLite snapshots."""
    trades = database.get('open_trades')
    if positions is None or database.get('status') != 'ok' or trades is None or len(trades) >= 101:
        return {'status': 'unknown'}
    broker_quantities = {}
    database_quantities = {}
    try:
        for position in positions:
            symbol = position['symbol']
            qty = number(position['qty'])
            if not isinstance(symbol, str) or not symbol or symbol in broker_quantities or qty == 0:
                return {'status': 'invalid_broker_position'}
            broker_quantities[symbol] = qty
        for trade in trades:
            symbol = trade['symbol']
            qty = number(trade['quantity'])
            if not isinstance(symbol, str) or not symbol or qty <= 0:
                return {'status': 'invalid_database_trade'}
            sold_value = trade.get('partial_qty_sold')
            sold = 0 if sold_value is None else number(sold_value)
            checkpoint = number(trade.get('observed_take_profit_qty', 0))
            if sold < 0 or checkpoint < 0 or (sold > 0 and checkpoint > 0):
                return {'status': 'invalid_database_trade'}
            exited = sold + checkpoint
            if exited > qty + 1e-7:
                return {'status': 'invalid_database_trade'}
            remaining = max(0, qty - exited)
            database_quantities[symbol] = database_quantities.get(symbol, 0) + remaining
            if not math.isfinite(database_quantities[symbol]):
                return {'status': 'invalid_database_trade'}
    except (TypeError, KeyError, ValueError, OverflowError):
        return {'status': 'invalid_input'}
    differences = []
    for symbol in sorted(broker_quantities.keys() | database_quantities.keys()):
        broker_qty = broker_quantities.get(symbol, 0)
        database_qty = database_quantities.get(symbol, 0)
        if not math.isclose(broker_qty, database_qty, rel_tol=0, abs_tol=1e-7):
            differences.append({'symbol': symbol, 'broker_qty': broker_qty, 'database_qty': database_qty})
    return {'status': 'difference_observed' if differences else 'matched', 'differences': differences}


def cycle_observation(connection, now):
    row = connection.execute(
        "SELECT last_completed_ms FROM evaluation_buckets "
        "WHERE broker='alpaca' AND profile='ALPACA' AND last_completed_ms IS NOT NULL "
        "ORDER BY bucket_start DESC LIMIT 1"
    ).fetchone()
    if row is None:
        return {'status': 'no_completed_cycle'}
    if type(row[0]) is not int or row[0] <= 0:
        return {'status': 'invalid_timestamp'}
    age = now.timestamp() - row[0] / 1000
    if age < 0:
        return {'status': 'future_timestamp'}
    return {'status': 'observed', 'profile': 'ALPACA', 'last_completed_epoch_ms': row[0], 'age_seconds': age}


def sqlite_observation(path,session_info,now):
    output={'status':'unavailable','broker':'alpaca','full_signal_order_correlation':'not_available_without_persisted_correlation_ids'}
    connection=None
    try:
        connection=sqlite3.connect('file:'+str(path)+'?mode=ro',uri=True,timeout=2)
        connection.row_factory=sqlite3.Row;connection.execute('PRAGMA query_only=ON')
        connection.execute('BEGIN')
        output['integrity_ok']=connection.execute('PRAGMA quick_check').fetchone()[0]=='ok'
        tables={r[0] for r in connection.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        output['cycle'] = cycle_observation(connection, now) if 'evaluation_buckets' in tables else {'status': 'unavailable'}
        if session_info.get('status') == 'after_close':
            # Same read transaction as quick_check and the inventory. Avoid inferring
            # emptiness from the broker-filtered, bounded diagnostic samples below.
            try:
                flags=connection.execute("""
                    SELECT NOT EXISTS (SELECT 1 FROM trades
                              WHERE status IS NULL OR status NOT IN ('CLOSED','CANCELLED')),
                           NOT EXISTS (SELECT 1 FROM broker_entry_intents),
                           NOT EXISTS (SELECT 1 FROM broker_exit_intents),
                           NOT EXISTS (SELECT 1 FROM urgent_exit_incidents),
                           NOT EXISTS (SELECT 1 FROM protected_exit_amendments a
                              LEFT JOIN trades t ON t.id=a.lot_id
                              WHERE t.id IS NULL OR t.status IS NULL OR t.status<>'CLOSED')
                """).fetchone()
                output['post_close']=dict(zip(
                    ('trades_clear','entries_clear','exits_clear','urgent_clear','amendments_clear'),
                    (v == 1 for v in flags)))
            except sqlite3.Error:
                # Keep the rest of the private observation when a table is unavailable.
                output['post_close']={}
        if 'trades' in tables:
            output['open_trades']=[dict(r) for r in connection.execute("SELECT * FROM trades WHERE broker='alpaca' AND status='OPEN' LIMIT 101")]
            output['recent_trades']=[dict(r) for r in connection.execute("SELECT * FROM trades WHERE broker='alpaca' ORDER BY id DESC LIMIT 100")]
        for table in ('broker_entry_intents','broker_exit_intents'):
            if table in tables:
                output[table]=[dict(r) for r in connection.execute("SELECT * FROM "+table+" WHERE broker='alpaca' ORDER BY rowid DESC LIMIT 101")]
        if 'blocked_entries' in tables and 'open' in session_info:
            output['blocked_entries']=[dict(r) for r in connection.execute(
                "SELECT ts,symbol,profile,reason,price,regime,vix FROM blocked_entries "
                "WHERE upper(profile) LIKE '%ALPACA%' AND julianday(ts)>=julianday(?) "
                "AND julianday(ts)<=julianday(?) ORDER BY ts DESC LIMIT 501",(session_info['open'],session_info['close']))]
            output['blocked_entries_complete']=len(output['blocked_entries'])<501
        output['status']='ok' if output.get('integrity_ok') else 'integrity_failure'
    except Exception as error:output['error_type']=type(error).__name__
    finally:
        if connection is not None:connection.close()
    return output


def execution_costs(fetch, result, feed, configured_bps):
    """Private, order-linked price shortfall. Never add this to fill-based P&L."""
    orders = value(result, 'session_orders', list)
    if orders is None or not result.get('activities_complete'):
        return {'status': 'incomplete_sources'}
    if feed not in ('iex', 'sip'):
        return {'status': 'unsupported_feed'}
    try:
        bps = number(configured_bps)
        if not 0 <= bps < 10000:
            raise ValueError()
    except (ValueError, TypeError, OverflowError):
        return {'status': 'invalid_model'}
    grouped = {}
    seen = set()
    for fill in result['fills']:
        ident, key = fill.get('id'), fill.get('order_id')
        if (not isinstance(ident, str) or not ident.strip() or ident in seen
                or not isinstance(key, str) or not key.strip()):
            return {'status': 'invalid_fill_identity'}
        grouped.setdefault(key, []).append(fill)
        seen.add(ident)
    by_id = {o['id']: o for o in orders}
    if len(by_id) != len(orders):
        return {'status': 'invalid_order_identity'}
    report = {'status': 'no_fills', 'feed': feed,
              'model_round_trip_bps': bps, 'fees': 'not_reconciled', 'fill_count': len(seen),
              'orders': [], 'by_reference': {}}
    requests = 0
    for key, fills in grouped.items():
        row = {'order_id': key, 'fills': len(fills), 'status': 'unmatched_order'}
        report['orders'].append(row)
        order = by_id.get(key)
        if not order:
            continue
        kind = order.get('type')
        if kind not in ('market', 'limit', 'stop') or (kind == 'stop' and order.get('side') != 'sell'):
            row['status'] = 'unsupported_order'
            continue
        try:
            row['status'] = 'unverified_execution'
            symbol, side = order['symbol'], order['side']
            submitted = instant(order['submitted_at'])
            if (not isinstance(symbol, str) or not symbol.isascii() or not symbol.isalpha()
                    or not symbol.isupper() or side not in ('buy', 'sell')):
                continue
            qty = paid = Decimal(0)
            for f in fills:
                if (f.get('activity_type') != 'FILL' or f['side'] != side or f['symbol'] != symbol
                        or instant(f['transaction_time']) < submitted):
                    raise ValueError()
                q, p = Decimal(str(f['qty'])), Decimal(str(f['price']))
                if not (1e-12 <= q < 1e10 and .000001 <= p < 1e10):
                    raise ValueError()
                qty += q
                paid += p*q
            if (qty != Decimal(str(order['filled_qty'])) or
                    abs(number(order['filled_avg_price']) - float(paid/qty)) > .0001):
                continue
            row['status'] = 'missing_reference'
            if side == 'sell' and kind in ('limit', 'stop'):
                # Resting exits may be submitted hours before their trigger. Keep
                # gap/limit deviations separate from arrival-midpoint shortfall.
                benchmark = kind + '_price'
                reference = number(order[benchmark])
                if not .000001 <= reference < 1e10:
                    continue
            else:
                if requests >= 12:
                    row['status'] = 'sample_limit'
                    continue
                requests += 1
                benchmark = 'pre_submission_midpoint'
                query = urllib.parse.urlencode({
                    'symbols': symbol, 'feed': feed, 'sort': 'desc', 'limit': 1, 'asof': '-',
                    'start': stamp(submitted - dt.timedelta(seconds=5)),
                    'end': stamp(submitted - dt.timedelta(microseconds=1))})
                page = attempt(fetch, DATA + '/v2/stocks/quotes?' + query)
                if page['status'] != 'ok':
                    continue
                quote, = page['value']['quotes'][symbol]
                age = (submitted - instant(quote['t'])).total_seconds()
                bid, ask = number(quote['bp']), number(quote['ap'])
                if not (0 < age <= 5 and .000001 <= bid <= ask < 1e10):
                    continue
                reference = (bid+ask)/2
                row.update(quote_age_seconds=age, spread_bps=(ask-bid)/reference*10000)
            notional = reference * float(qty)
            signed = (1 if side == 'buy' else -1) * (float(paid)-notional)
            model = notional * bps / 20000
            row.update(status='matched', symbol=symbol, side=side, quantity=float(qty),
                       fill_vwap=float(paid/qty), benchmark=benchmark, reference=reference,
                       order_type=kind, price_cost_usd=signed,
                       model_usd=model, excess_usd=signed-model, price_cost_bps=signed/notional*10000)
            group = f'{side}/{kind}/{benchmark}'
            bucket = report['by_reference'].setdefault(group, dict(orders=0, notional=0, price_cost_usd=0, model_usd=0))
            bucket['orders'] += 1
            bucket['notional'] += notional
            bucket['price_cost_usd'] += signed
            bucket['model_usd'] += model
            bucket['weighted_bps'] = 10000 * bucket['price_cost_usd'] / bucket['notional']
            bucket['excess_bps'] = bucket['weighted_bps'] - bps/2
        except (KeyError, TypeError, ValueError, ArithmeticError):
            continue
    # The activities and orders queries are independent snapshots. A newly
    # reported execution may be missing on one side of the join.
    for key, order in by_id.items():
        if key not in grouped:
            try:
                if number(order['filled_qty']) == 0:
                    continue
            except (KeyError, TypeError, ValueError, OverflowError):
                pass
            report['orders'].append({'order_id': key, 'fills': 0, 'status': 'missing_fill_evidence'})
    matched = sum(b['orders'] for b in report['by_reference'].values())
    if report['orders']:
        report['status'] = ('complete' if matched == len(report['orders']) else 'partial' if matched else 'unavailable')
    return report


def collect(fetch,settings,now=None,db_path='/data/trades.db',only_session=False):
    clock_now = (lambda: dt.datetime.now(UTC)) if now is None else (lambda: now)
    now=clock_now().astimezone(UTC)
    day=now.astimezone(ET).date().isoformat()
    feed=settings.get('MONITOR_MARKET_FEED','iex') or 'iex'
    if feed not in ('iex','sip','delayed_sip'):raise ValueError('Unsupported observation feed')
    window=int(settings.get('NO_TRADE_OPEN_WINDOW_MINUTES','45') or '45')
    enabled=str(settings.get('NO_TRADE_OPEN_WINDOW_ENABLED','true')).lower()
    if enabled not in ('true','false'):raise ValueError('Opening-window configuration unknown')
    result={'schema_version':1,'observed_at':stamp(now),'broker':'alpaca','mode':'read_only',
            'benchmark_policy':{'symbols':BENCHMARKS,'feed':feed,'comparison':'same_ET_session_completed_5Min_bars',
                                'strategy_excess_return':'unknown_without_cash_flow_and_interval_alignment'},
            'costs':{'fees':'not_reconciled','slippage':'unknown_without_pretrade_reference_quote'},
            'full_signal_order_correlation':'unknown_without_persisted_correlation_ids'}
    for key,path in (('clock','/v2/clock'),('calendar','/v2/calendar?start='+day+'&end='+day)):
        result[key]=attempt(fetch,TRADING+path)
    result['session']=session(value(result,'calendar',list),now,window if enabled=='true' else 0)
    info=result['session']
    if only_session and (info.get('status')=='no_regular_session' or ('open' in info and
            (now<instant(info['open'])-dt.timedelta(minutes=30) or now>instant(info['close'])+dt.timedelta(minutes=30)))):
        result['status']={'observation_skipped':True,'market_session_active':False}
        result['completed']=True
        return result
    for key,path in (('account','/v2/account'),('positions','/v2/positions'),
                     ('orders','/v2/orders?status=open&nested=false&limit=500')):
        result[key]=attempt(fetch,TRADING+path)
    for key,path in (('health','/api/health'),('heartbeat','/api/heartbeat'),('paused','/api/trading/paused'),('behavior','/api/bot/behavior')):
        result[key]=attempt(fetch,'http://127.0.0.1:8080'+path)
    if 'open' in info and now>instant(info['open']):
        end=stamp(min(now,instant(info['close'])))
        query=urllib.parse.urlencode({'start':info['open'],'end':end,'timeframe':'5Min','intraday_reporting':'market_hours',
                                     'pnl_reset':'per_day','cashflow_types':'ALL'})
        result['portfolio_history']=attempt(fetch,TRADING+'/v2/account/portfolio/history?'+query)
        query=urllib.parse.urlencode({'symbols':','.join(BENCHMARKS),'start':info['open'],'end':end,
                                     'timeframe':'5Min','feed':feed,'adjustment':'raw','sort':'asc','limit':1000})
        result['market_bars']=attempt(fetch,DATA+'/v2/stocks/bars?'+query)
    else:
        result['portfolio_history']={'status':'not_requested_outside_observable_session'}
        result['market_bars']={'status':'not_requested_outside_observable_session'}
    orders=value(result,'orders',list);positions=value(result,'positions',list)
    result['orders_complete']=orders is not None and len(orders)<500
    result['session_orders'] = session_orders(fetch, info, now)
    result['activities'] = account_activity_pages(fetch, day)
    activities = result['activities']['value']
    result['activities_complete'] = result['activities']['status'] == 'ok'
    result['fills']=[a for a in activities or [] if isinstance(a,dict) and a.get('activity_type')=='FILL']
    result['cash_flow_evidence'] = cash_flow_evidence(result['activities'], day)
    result['protection']=protection(positions,orders,result['orders_complete'])
    result['market_summary']=market_summary(value(result,'market_bars',dict),info,now,feed)
    result['equity_summary']=equity_summary(value(result,'portfolio_history',dict) or {},info,now)
    result['database']=sqlite_observation(db_path,info,clock_now())
    result['position_reconciliation'] = position_reconciliation(positions, result['database'])
    result['durable_intent_orders'] = durable_intent_orders(fetch, result['database'])
    result['prefill_context'] = (prefill_context(fetch,result['fills'],info,now,feed)
        if result['activities_complete'] else {'status':'unknown_activities'})
    result['shadow_universe'] = shadow_universe(fetch,value(result,'behavior',dict) or {},info,now,feed)
    health=value(result,'health',dict) or {};pause=value(result,'paused',dict) or {}
    clock=value(result,'clock',dict) or {}
    regular=info.get('status') in ('opening_window','regular_session')
    result['status']={'app_healthy':health.get('status')=='healthy','maintenance_active':pause.get('maintenance') is True,
                      'entries_paused':pause.get('paused') is True,'account_active':(value(result,'account',dict) or {}).get('status')=='ACTIVE',
                      'orders_complete':result['orders_complete'],'activities_complete':result['activities_complete'],
                      'protection_observed':result['protection']['status']=='observed',
                      'market_comparison_available':result['market_summary'].get('status')=='available',
                      'db_integrity_ok':result['database'].get('integrity_ok') is True,
                      'clock_consistent':type(clock.get('is_open')) is bool and clock['is_open']==regular,
                      'full_signal_order_correlation_available':False}
    # Last, so quote failures cannot displace the health and protection checks.
    try:
        execution = execution_costs(fetch, result, feed, settings.get('ENGINE_FRICTION_BPS', 10))
        result['costs']['execution'] = execution
        if execution['status'] in ('complete', 'partial'):
            result['costs']['slippage'] = 'see_execution_by_reference_decision_price_unknown'
    except Exception:
        result['costs']['execution'] = {'status': 'incomplete'}
    result['capture_finished_at']=stamp(clock_now())
    result['completed']=True
    return result


def settings_from_process():
    settings={}
    for entry in Path('/proc/1/environ').read_bytes().split(b'\0'):
        if b'=' in entry:
            key,val=entry.split(b'=',1);settings[key.decode()]=val.decode()
    properties={}
    config=Path('/app/config.properties')
    if config.exists():
        for line in config.read_text().splitlines():
            if line.strip() and not line.lstrip().startswith(('#','!')) and '=' in line:
                key,val=line.split('=',1);properties[key.strip()]=val.strip()
    return {**properties,**os.environ,**settings}


def main():
    settings=settings_from_process()
    if settings.get('APCA_API_BASE_URL','').rstrip('/')!=TRADING:raise ValueError('Live endpoint not verified')
    headers={k:settings.get(v,'') for k,v in (('APCA-API-KEY-ID','APCA_API_KEY_ID'),('APCA-API-SECRET-KEY','APCA_API_SECRET_KEY'))}
    if not all(headers.values()):raise ValueError('Broker read credentials missing')
    print(json.dumps(collect(Reader(headers,dashboard_token=settings.get('TRADING_ADMIN_TOKEN')),settings,only_session=ONLY_SESSION),separators=(',',':'),allow_nan=False))


if __name__=='__main__':main()
