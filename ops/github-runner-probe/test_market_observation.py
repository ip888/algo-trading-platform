import contextlib
import io
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import tempfile
import unittest
import urllib.parse
from unittest.mock import patch
import market_observation as market
import private_market_observation as runner


class SessionObservationTest(unittest.TestCase):
    def test_early_close_and_opening_window_are_calendar_driven(self):
        cal=[{'date':'2026-11-27','open':'09:30','close':'13:00'}]
        state=market.session(cal,market.instant('2026-11-27T15:00:00Z'),45)
        self.assertEqual('opening_window',state['status'])
        self.assertTrue(state['no_entry_expected'])
        self.assertEqual('2026-11-27T15:15:00Z',state['entry_eligible_at'])
        self.assertEqual('2026-11-27T18:00:00Z',state['close'])
        self.assertEqual('after_close',market.session(cal,market.instant('2026-11-27T18:01:00Z'),45)['status'])

    def test_holidays_unknown_calendars_and_naive_timestamps(self):
        now=market.instant('2026-11-26T15:00:00Z')
        self.assertEqual('no_regular_session',market.session([],now,45)['status'])
        self.assertEqual('unknown_calendar',market.session(None,now,45)['status'])
        with self.assertRaises(ValueError):market.instant('2026-11-26T15:00:00')

    def test_summer_uses_daylight_savings_time(self):
        cal=[{'date':'2026-07-01','open':'09:30','close':'16:00'}]
        self.assertEqual('2026-07-01T13:30:00Z',market.session(cal,market.instant('2026-07-01T15:00:00Z'),45)['open'])

    def test_session_mode_skips_holidays_without_account_or_database_access(self):
        calls=[]
        def fetch(url):
            calls.append(url)
            return [] if '/calendar?' in url else {'is_open':False}
        result=market.collect(fetch,{},market.instant('2026-11-26T15:00:00Z'),only_session=True)
        self.assertTrue(result['status']['observation_skipped'])
        self.assertEqual(2,len(calls))

    def test_after_close_capture_includes_eod_reconciliation(self):
        def fetch(url):
            if '/calendar?' in url:return [{'date':'2026-12-01','open':'09:30','close':'16:00'}]
            if url.endswith('/positions') or '/orders?' in url or '/activities?' in url:return []
            return {}
        result=market.collect(fetch,{},market.instant('2026-12-01T21:15:00Z'),db_path='/no-such-database',only_session=True)
        self.assertNotIn('observation_skipped',result['status'])
        self.assertEqual('after_close',result['session']['status'])

    def test_truncated_activities_and_orders_are_unknown(self):
        def fetch(url):
            if '/calendar?' in url:return [{'date':'2026-12-01','open':'09:30','close':'16:00'}]
            if '/orders?' in url:return [{}]*500
            if '/activities?' in url:return [{}]*100
            return {}
        result=market.collect(fetch,{},market.instant('2026-12-01T15:30:00Z'),db_path='/no-such-database')
        self.assertFalse(result['orders_complete'])
        self.assertFalse(result['activities_complete'])
        self.assertEqual('unknown_order_or_position_coverage',result['protection']['status'])
        self.assertIsNone(result['cash_flow_evidence']['net_external_cash_flow'])


class TradingCycleEvidenceTest(unittest.TestCase):
    def test_durable_intent_evidence_requires_exact_broker_identity(self):
        database = {'status': 'ok', 'broker_exit_intents': [],
                    'broker_entry_intents': [{'client_order_id':'ref +1', 'symbol':'SPY', 'state':'ACKNOWLEDGED'}]}
        def fetch(url):
            parsed = urllib.parse.urlsplit(url)
            self.assertEqual('/v2/orders:by_client_order_id', parsed.path)
            self.assertEqual({'client_order_id':['ref +1']}, urllib.parse.parse_qs(parsed.query))
            return {'client_order_id':'ref +1', 'symbol':'SPY', 'side':'buy', 'status':'filled', 'filled_qty':'2'}
        result = market.durable_intent_orders(fetch, database)
        self.assertEqual('observed', result['status'])
        self.assertEqual('filled', result['orders'][0]['broker_status'])
        for lookup in (lambda _: {}, lambda _: [], lambda _: dict(fetch(_), side='sell')):
            self.assertEqual('incomplete', market.durable_intent_orders(lookup, database)['status'])
        self.assertEqual('unknown_database', market.durable_intent_orders(fetch, {'status':'ok'})['status'])

    def test_completed_cycle_selects_alpaca_profile_and_uses_completion_timestamp(self):
        with sqlite3.connect(':memory:') as db:
            db.execute('CREATE TABLE evaluation_buckets (broker, profile, bucket_start, last_completed_ms)')
            db.executemany('INSERT INTO evaluation_buckets VALUES(?,?,?,?)', [
                ('alpaca', 'ALPACA', 1, 1000), ('alpaca', 'ALPACA', 2, None),
                ('tradier', 'ALPACA', 2, 2000), ('alpaca', 'OTHER', 3, 3000),
            ])
            self.assertEqual(2, market.cycle_observation(db, market.instant('1970-01-01T00:00:03Z'))['age_seconds'])
            self.assertEqual('future_timestamp',
                             market.cycle_observation(db, market.instant('1970-01-01T00:00:00Z'))['status'])

    def test_checkpointed_take_profit_reduces_open_lot_once(self):
        positions = [{'symbol': 'SPY', 'qty': '2'}]
        lot = {'symbol': 'SPY', 'quantity': 3, 'observed_take_profit_qty': 1}

        def status(**updates):
            db = {'status': 'ok', 'open_trades': [dict(lot, **updates)]}
            return market.position_reconciliation(positions, db)['status']

        self.assertEqual('matched', status())
        self.assertEqual('invalid_database_trade', status(partial_qty_sold=1))
        self.assertEqual('invalid_database_trade', status(observed_take_profit_qty=4))
        self.assertEqual('invalid_database_trade', status(observed_take_profit_qty=-1))

    def test_position_comparison_uses_residual_db_quantities_and_refuses_incomplete_data(self):
        positions = [{'symbol': 'SPY', 'qty': '2'}]
        db = {'status': 'ok', 'open_trades': [{'symbol': 'SPY', 'quantity': 1, 'partial_qty_sold': 0.5},
                                               {'symbol': 'SPY', 'quantity': 1.5, 'partial_qty_sold': None},
                                               {'symbol': 'QQQ', 'quantity': 1, 'partial_qty_sold': 1}]}
        self.assertEqual('matched', market.position_reconciliation(positions, db)['status'])
        self.assertEqual('difference_observed', market.position_reconciliation([], db)['status'])
        invalid = dict(db, open_trades=[{'symbol':'SPY','quantity':1,'partial_qty_sold':2}])
        self.assertEqual('invalid_database_trade', market.position_reconciliation(positions, invalid)['status'])
        self.assertEqual('unknown', market.position_reconciliation(None, db)['status'])
        self.assertEqual('unknown', market.position_reconciliation(positions, dict(db, open_trades=[{}]*101))['status'])

    def test_session_orders_include_terminal_status_and_treat_response_cap_as_incomplete(self):
        now = market.instant('2026-12-01T16:00:00Z')
        session = market.session([{'date':'2026-12-01','open':'09:30','close':'16:00'}], now, 45)
        def order(n):
            return {'id': str(n), 'status': 'canceled', 'submitted_at': session['open']}
        def fetch(url):
            query = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
            self.assertEqual(['all'], query['status'])
            self.assertLess(market.instant(query['after'][0]), market.instant(session['open']))
            return [order(1)]
        self.assertEqual({'status': 'ok', 'value': [order(1)]}, market.session_orders(fetch, session, now))
        self.assertEqual('truncated', market.session_orders(lambda _: [order(i) for i in range(500)], session, now)['status'])
        self.assertEqual('invalid_order_identity', market.session_orders(lambda _: [order(1), order(1)], session, now)['status'])


class CashFlowEvidenceTest(unittest.TestCase):
    day = '2026-12-02'

    def posting(self, kind, amount, **fields):
        return {'activity_type': kind, 'net_amount': amount, 'date': self.day, **fields}

    def test_cash_postings_are_signed_subtotal_only(self):
        result = market.cash_flow_evidence({'status': 'ok', 'value': [
            self.posting('CSD', '10.01'), self.posting('CSD', '0.02'),
            self.posting('CSW', '-0.03'), self.posting('DIV', '5'),
            self.posting('ACATC', '100'),
        ]}, self.day)
        self.assertEqual('cash_postings_observed', result['status'])
        self.assertEqual('10.00', result['broker_date_cash_postings']['signed_subtotal'])
        self.assertEqual(3, result['broker_date_cash_postings']['count'])
        self.assertIsNone(result['net_external_cash_flow'])
        self.assertEqual('unknown', result['posting_finality'])

    def test_bad_postings_or_incomplete_pages_do_not_produce_subtotals(self):
        bad = [self.posting('CSW', '10'), self.posting('CSD', 'NaN'),
               self.posting('CSD', '1') | {'date': '2026-12-03'},
               self.posting('CSD', None), self.posting('CSD', '1e1000000')]
        for row in bad:
            with self.subTest(row=row):
                result = market.cash_flow_evidence({'status': 'ok', 'value': [row]}, self.day)
                self.assertEqual('unknown_cash_posting_fields', result['status'])
                self.assertNotIn('broker_date_cash_postings', result)
        result = market.cash_flow_evidence({'status': 'page_limit', 'value': [
            self.posting('CSD', '10'),
        ]}, self.day)
        self.assertNotIn('broker_date_cash_postings', result)

    def test_no_postings_does_not_verify_zero_external_cash_flow(self):
        result = market.cash_flow_evidence({'status': 'ok', 'value': []}, self.day)
        self.assertEqual('no_CSD_or_CSW_observed', result['status'])
        self.assertIsNone(result['net_external_cash_flow'])


class ActivityPaginationTest(unittest.TestCase):
    def first_page(self):
        return [{'activity_type': 'FILL', 'id': f'activity::{index}'} for index in range(100)]

    def test_boundaries_and_encoded_cursor_preserve_date_filter(self):
        first = self.first_page()
        first[-1]['id'] = 'cursor::with+reserved&characters'
        for final in ([], [{'activity_type': 'JNLC', 'id': 'journal'}]):
            calls = []
            pages = iter([first, final])
            def fetch(url):
                calls.append(urllib.parse.parse_qs(urllib.parse.urlsplit(url).query))
                return next(pages)
            result = market.account_activity_pages(fetch, '2026-12-02')
            self.assertEqual({'status': 'ok', 'value': first + final}, result)
            self.assertEqual(dict(calls[0], page_token=[first[-1]['id']]), calls[1])

    def test_second_page_failure_retains_known_rows_and_marks_incomplete(self):
        first = self.first_page()
        for second in (None, {}, [first[0]], [{'id': ' '}], TimeoutError()):
            def fetch(url):
                if 'page_token' not in url:
                    return first
                if isinstance(second, Exception):
                    raise second
                return second
            result = market.account_activity_pages(fetch, '2026-12-02')
            self.assertNotEqual('ok', result['status'])
            self.assertEqual(first, result['value'])

    def test_page_limit_is_explicit(self):
        starts = iter(range(0, 500, 100))
        def fetch(url):
            start = next(starts)
            return [{'id': str(start + i)} for i in range(100)]
        result = market.account_activity_pages(fetch, '2026-12-02')
        self.assertEqual('page_limit', result['status'])
        self.assertEqual(500, len(result['value']))


class ProtectionObservationTest(unittest.TestCase):
    def stop(self,**changes):
        return dict({'id':'stop-1','symbol':'AAPL','side':'sell','type':'stop','status':'new','qty':'2',
                     'filled_qty':'0','stop_price':'100'},**changes)
    def positions(self):return [{'symbol':'AAPL','qty':'2'}]

    def test_nested_duplicate_stop_is_not_double_counted(self):
        stop=self.stop()
        parent={'id':'parent','symbol':'AAPL','side':'buy','type':'market','status':'filled','legs':[stop]}
        result=market.protection(self.positions(),[parent,dict(stop,legs=[])],True)
        self.assertEqual('observed',result['status'])
        self.assertFalse(result['execution_guaranteed'])

    def test_held_canceling_partial_and_excess_stops_are_not_certified(self):
        for order in (self.stop(status='held'),self.stop(status='pending_cancel'),self.stop(filled_qty='1'),self.stop(qty='3')):
            with self.subTest(order=order):
                self.assertEqual('attention_required',market.protection(self.positions(),[order],True)['status'])
        self.assertEqual('unknown_order_or_position_coverage',market.protection(self.positions(),[],False)['status'])

    def test_only_one_working_stop_for_exact_residual(self):
        for orders in ([self.stop(status='accepted')], [self.stop(qty='1'),self.stop(id='other',qty='1')],
                       [self.stop(qty='2.000000001')], [self.stop(qty='1',filled_qty='-1')]):
            self.assertNotEqual('observed',market.protection(self.positions(),orders,True)['status'])
        residual=self.stop(status='partially_filled',qty='3',filled_qty='1')
        self.assertEqual('observed',market.protection(self.positions(),[residual],True)['status'])

    def test_conflicting_identity_invalid_quantities_and_leg_schema_are_unknown(self):
        self.assertEqual('unknown_order_identity',market.protection(self.positions(),[self.stop(),self.stop(status='canceled')],True)['status'])
        self.assertEqual('unknown_position_or_order_fields',market.protection(self.positions(),[self.stop(qty='nan')],True)['status'])
        self.assertEqual('unknown_order_identity',market.protection(self.positions(),[dict(self.stop(),legs={1:2})],True)['status'])


    def test_falsey_malformed_nested_legs_are_not_flat_without_evidence(self):
        for malformed in ({}, '', 0, False):
            with self.subTest(malformed=malformed):
                result=market.protection(self.positions(),[dict(self.stop(),legs=malformed)],True)
                self.assertEqual('unknown_order_identity',result['status'])
                self.assertEqual('invalid_or_conflicting_order_identity',result['reason'])

    def test_nested_working_stops_are_not_ignored(self):
        extra=self.stop(id='extra')
        intermediate={'id':'intermediate','symbol':'AAPL','side':'buy','type':'market','status':'filled','legs':[extra]}
        parent={'id':'parent','symbol':'AAPL','side':'buy','type':'market','status':'filled','legs':[intermediate]}
        result=market.protection(self.positions(),[self.stop(),parent],True)
        self.assertEqual('attention_required',result['status'])
        self.assertEqual('excess_or_ambiguous',result['positions'][0]['status'])
        self.assertFalse(result['snapshot_atomic'])

    def test_duplicate_or_invalid_position_identity_is_unknown(self):
        for positions in (self.positions()+self.positions(), [{'symbol':'','qty':'0'}]):
            with self.subTest(positions=positions):
                result=market.protection(positions,[self.stop()],True)
                self.assertEqual('unknown_position_or_order_fields',result['status'])
                self.assertEqual('invalid_or_duplicate_position_identity',result['reason'])

    def test_unknown_is_not_coerced_to_success_and_reasons_stay_private(self):
        result=market.protection([],[],1)
        self.assertEqual('unknown_order_or_position_coverage',result['status'])
        self.assertEqual('snapshot_coverage_unavailable',result['reason'])
        result=market.protection(self.positions(),[self.stop(filled_qty='1')],True)
        self.assertEqual('attention_required',result['status'])
        self.assertEqual('inconsistent_active_stop_fields',result['reason'])
        self.assertNotIn('reason',runner.PUBLIC_STATUS)
        self.assertNotIn('snapshot_atomic',runner.PUBLIC_STATUS)


class MarketAndEquityObservationTest(unittest.TestCase):
    def info(self):return {'open':'2026-12-01T14:30:00Z','close':'2026-12-01T21:00:00Z'}
    def bars(self):
        return {'bars':{symbol:[{'t':'2026-12-01T14:30:00Z','o':100,'c':101},
            {'t':'2026-12-01T14:35:00Z','o':101,'c':102},
            {'t':'2026-12-01T14:40:00Z','o':102,'c':999}] for symbol in ('SPY','QQQ')},'next_page_token':None}

    def test_forming_bar_is_excluded_and_iex_is_explicit(self):
        summary=market.market_summary(self.bars(),self.info(),market.instant('2026-12-01T14:42:00Z'),'iex')
        self.assertEqual('available',summary['status'])
        self.assertEqual('single_exchange',summary['coverage'])
        self.assertFalse(summary['consolidated_execution_quality_reference'])
        self.assertAlmostEqual(.02,summary['symbols']['SPY']['open_to_observed_return'])
        self.assertEqual(102,summary['symbols']['SPY']['last_completed_close'])

    def test_truncation_missing_open_gaps_staleness_and_invalid_prices(self):
        bars=self.bars();bars['next_page_token']='more'
        self.assertEqual('unknown_or_truncated',market.market_summary(bars,self.info(),market.instant('2026-12-01T15:00:00Z'),'iex')['status'])
        for mutation in ('gap','missing_open','nan','stale'):
            bars=self.bars()
            for series in bars['bars'].values():
                if mutation=='gap':series[1]['t']='2026-12-01T14:45:00Z';series.pop()
                if mutation=='missing_open':series.pop(0)
                if mutation=='nan':series[0]['o']='NaN'
            summary=market.market_summary(bars,self.info(),market.instant('2026-12-01T16:00:00Z'),'iex')
            self.assertNotEqual('available',summary['status'])

    def test_equity_drawdown_is_observed_not_fictional_closed_trade_curve(self):
        history={'timestamp':[market.instant('2026-12-01T14:'+minute+':00Z').timestamp() for minute in ('30','35','40')],
                 'equity':[100,110,99]}
        result=market.equity_summary(history,self.info(),market.instant('2026-12-01T14:42:00Z'))
        self.assertAlmostEqual(.1,result['observed_unadjusted_drawdown'])
        self.assertAlmostEqual(-.01,result['observed_unadjusted_equity_change'])
        self.assertEqual('observed_unadjusted',result['status'])
        self.assertTrue(result['coverage']['regular_session_to_cutoff_complete'])
        self.assertIsNone(result['performance_return'])
        self.assertEqual('unknown',result['cash_flow_adjustment'])
        self.assertEqual('unknown',result['fees'])
        self.assertEqual('unknown_or_insufficient',market.equity_summary({},self.info(),market.instant('2026-12-01T14:42:00Z'))['status'])

    def test_fresh_equity_with_late_baseline_or_missing_sample_is_partial(self):
        cutoff=market.instant('2026-12-01T14:42:00Z')
        for minutes,lag,gaps in ((('35','40'),300,0),(('30','40'),0,1),(('30','35'),0,0)):
            with self.subTest(minutes=minutes):
                history={'timestamp':[market.instant('2026-12-01T14:'+minute+':00Z').timestamp() for minute in minutes],
                         'equity':[100,101]}
                result=market.equity_summary(history,self.info(),cutoff)
                self.assertEqual('partial_unadjusted',result['status'])
                self.assertEqual({'regular_session_to_cutoff_complete':False,'opening_baseline_lag_seconds':lag,
                                  'irregular_interval_count':gaps},result['coverage'])
                self.assertIsNone(result['performance_return'])

    def test_sqlite_reads_only_active_broker_without_writes(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/'trades.db'
            db=sqlite3.connect(path)
            db.execute('CREATE TABLE trades (id INTEGER,broker TEXT,status TEXT,pnl REAL)')
            db.executemany('INSERT INTO trades VALUES(?,?,?,?)',[(1,'tradier','OPEN',0),(2,'alpaca','OPEN',0)])
            db.commit();db.close()
            before=path.read_bytes()
            now=market.instant('2026-12-01T15:00:00Z')
            result=market.sqlite_observation(path,self.info(),now)
            self.assertEqual([2],[row['id'] for row in result['open_trades']])
            self.assertEqual(before,path.read_bytes())
            self.assertTrue(result['integrity_ok'])

    def test_reader_refuses_redirects_other_hosts_and_nonfinite_numbers(self):
        reader=market.Reader({'APCA-API-KEY-ID':'secret'})
        for url in ('https://api.alpaca.markets.evil.example/v2/account','https://data.alpaca.markets@evil.example/','https://example.com'):
            with self.assertRaises(ValueError):reader(url)
        with self.assertRaises(ValueError):market.NoRedirect().redirect_request(None)
        with self.assertRaises(ValueError):market.number(float('inf'))


class EncryptedRunnerTest(unittest.TestCase):
    def machine(self):return {'id':'one','state':'started','config':{'mounts':[{'path':'/data','volume':'volume'}]}}
    def exercise(self,encryption_ok=True):
        private='PRIVATE_ACCOUNT_EQUITY_AND_TOKEN_SENTINEL'
        result={'completed':True,'account':{'equity':private},'status':{'app_healthy':True,'leak':private}}
        envelope={'version':1,'key':'encoded-key','nonce':'encoded-nonce','tag':'encoded-tag','ciphertext':'encrypted-sentinel'}
        def http(url,token,payload=None):
            if payload is None:return 200,[self.machine()]
            self.assertEqual('python3 -',payload['cmd'])
            return 200,{'exit_code':0,'stdout':json.dumps(result)}
        with tempfile.TemporaryDirectory() as directory,patch.dict(os.environ,{'FLY_API_TOKEN':'fly-secret',
            'MONITOR_ENCRYPTED_OUTPUT':str(Path(directory)/'encrypted.json')},clear=True),\
            patch.object(runner.probe,'http',side_effect=http),\
            patch.object(runner.subprocess,'run',return_value=subprocess.CompletedProcess([],0 if encryption_ok else 1,
                ('ENCRYPTED_INVENTORY='+json.dumps(envelope)+'\n').encode(),b'private error')):
            output=io.StringIO()
            with contextlib.redirect_stdout(output):
                if encryption_ok:self.assertEqual(0,runner.main())
                else:
                    with self.assertRaises(RuntimeError):runner.main()
            self.assertNotIn(private,output.getvalue());self.assertNotIn('fly-secret',output.getvalue())
            self.assertNotIn('encrypted-sentinel',output.getvalue())
            target=Path(directory)/'encrypted.json'
            if encryption_ok:
                self.assertEqual(envelope,json.loads(target.read_text()))
                self.assertEqual({'app_healthy':True},json.loads(output.getvalue())['status'])
                self.assertEqual(0o600,target.stat().st_mode&0o777)
            else:self.assertFalse(target.exists())

    def test_ciphertext_artifact_boolean_only_public_status(self):self.exercise()
    def test_encryption_failure_has_no_plaintext_or_artifact(self):self.exercise(False)


if __name__=='__main__':unittest.main()

