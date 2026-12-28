"""No real credentials, network, persistent production state or broker access."""
import contextlib
import copy
import datetime as dt
import io
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import market_observation as market
import private_market_observation as runner


COMPLETE = 'post_close_check_complete'
PASSED = 'post_close_check_passed'
NOW = market.instant('2026-12-22T21:15:00Z')


class PostCloseObservationTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name) / 'synthetic.db'
        self.conn = sqlite3.connect(self.path)
        self.addCleanup(self.conn.close)
        self.conn.executescript("""
            CREATE TABLE trades(id INTEGER PRIMARY KEY, broker TEXT, status TEXT);
            CREATE TABLE broker_entry_intents(broker TEXT);
            CREATE TABLE broker_exit_intents(broker TEXT);
            CREATE TABLE urgent_exit_incidents(broker TEXT);
            CREATE TABLE protected_exit_amendments(lot_id INTEGER);
        """)
        self.calls = []

    def fetch(self, url):
        self.calls.append(url)
        if '/calendar?' in url:
            return [dict(date='2026-12-22',open='09:30',close='16:00')]
        if url.endswith('/clock'):
            return dict(timestamp=market.stamp(NOW), is_open=False)
        if url.endswith('/account'):
            return dict(status='ACTIVE')
        if url.endswith('/health'):
            return dict(status='healthy',releaseEntryState='NEXT_SESSION_PENDING')
        if url.endswith('/heartbeat'):
            return dict(status='ok',newEntriesSoftPaused=False)
        if url.endswith('/paused'):
            return dict(paused=False,maintenance=False)
        if url.endswith('/positions') or '/orders?' in url or '/activities?' in url:
            return []
        return {}

    def snapshot(self):
        return market.collect(self.fetch, {}, NOW, db_path=self.path, only_session=True)

    def test_same_transaction_no_extra_requests_or_writes(self):
        before = self.path.read_bytes()
        data = self.snapshot()
        requests = list(self.calls)
        runner.assess(data,NOW)
        self.assertIs(data['status'][COMPLETE],True)
        self.assertIs(data['status'][PASSED],True)
        self.assertEqual(requests,self.calls)
        self.assertEqual(before,self.path.read_bytes())
        self.assertNotIn('post_close_checks',runner.PUBLIC_STATUS)

    def test_idle_is_routine_only_for_the_scheduled_close_window(self):
        data=self.snapshot()
        data['health']['value']['releaseEntryState']='NOT_TESTED'
        runner.assess(data,NOW,scheduled=True)
        self.assertIs(data['status'][COMPLETE],True)
        self.assertIs(data['status'][PASSED],True)
        runner.assess(data,NOW)
        self.assertIs(data['status'][PASSED],False)
        data['session']['close']=market.stamp(NOW-dt.timedelta(minutes=31))
        runner.assess(data,NOW,scheduled=True)
        self.assertIs(data['status'][PASSED],False)

    def test_scheduled_idle_cannot_mask_other_failures_or_missing_evidence(self):
        original=self.snapshot()
        original['health']['value']['releaseEntryState']='NOT_TESTED'
        for path,value in (
            ('health.value.releaseEntryState','UNKNOWN'),('health.value.releaseEntryState','BLOCKED'),
            ('health.value.releaseEntryState','EVALUATING'),('health.value.releaseEntryState',None),
            ('health.value.status','degraded'),('heartbeat.value.status','stale'),
            ('heartbeat.value.newEntriesSoftPaused',True),('paused.value.maintenance',True),
            ('paused.value.paused',True),('paused.value.maintenance','false'),
            ('clock.value.is_open',True),('orders.value',[{}]),('positions.value',[{}]),
            ('durable_intent_orders.orders',[{}]),('database.post_close.urgent_clear',False),
            ('database.post_close.amendments_clear',False),('database.integrity_ok',False),
            ('position_reconciliation.status','difference_observed'),('orders_complete',False)):
            with self.subTest(path=path,value=value):
                data=copy.deepcopy(original)
                parts=path.split('.')
                target=data
                for part in parts[:-1]:
                    target=target[part]
                target[parts[-1]]=value
                runner.assess(data,NOW,scheduled=True)
                self.assertIsNot(data['status'].get(PASSED),True)
        del original['health']['value']['releaseEntryState']
        runner.assess(original,NOW,scheduled=True)
        self.assertIs(original['status'][COMPLETE],False)
        self.assertNotIn(PASSED,original['status'])

    def test_database_matches_normal_release_scope(self):
        for row in ("trades VALUES (1,'other','OPEN')", "trades VALUES (1,'other',NULL)",
                    "broker_entry_intents VALUES ('other')","broker_exit_intents VALUES ('other')",
                    "urgent_exit_incidents VALUES ('alpaca')","protected_exit_amendments VALUES (99)"):
            with self.subTest(row=row):
                self.conn.execute('INSERT INTO '+row)
                self.conn.commit()
                data = self.snapshot()
                runner.assess(data,NOW)
                self.assertIs(data['status'][PASSED],False)
                self.conn.execute('DELETE FROM '+row.split()[0])
                self.conn.commit()
        self.conn.executescript("INSERT INTO trades VALUES(1,'alpaca','CLOSED');"
                                "INSERT INTO protected_exit_amendments VALUES(1);")
        data = self.snapshot()
        runner.assess(data,NOW)
        self.assertIs(data['status'][PASSED],True)

    def test_missing_schema_is_unknown(self):
        self.conn.execute('DROP TABLE urgent_exit_incidents')
        data = self.snapshot()
        runner.assess(data,NOW)
        self.assertIs(data['status'][COMPLETE],False)
        self.assertNotIn(PASSED,data['status'])

    def test_private_evidence_not_favorable_public_flags(self):
        original = self.snapshot()
        for path, value in (
            ('orders.value',[{'status':'held'}]), ('positions.value',[{}]),
            ('orders.value',[{}]*500), ('orders.status','unavailable'),
            ('session_orders.status','truncated'), ('activities_complete',False),
            ('account.value.status','BLOCKED'), ('paused.value.maintenance',True),
            ('paused.value.paused','false'), ('heartbeat.value.newEntriesSoftPaused',True),
            ('health.value.releaseEntryState','BLOCKED'), ('clock.value.is_open',True),
            ('clock.value.timestamp','2026-12-22T21:10:00Z'), ('database.integrity_ok',1),
            ('database.post_close.entries_clear',None), ('database.post_close.urgent_clear',False),
            ('database.post_close.amendments_clear',False),
            ('position_reconciliation.status','difference_observed'),
            ('durable_intent_orders.status','bounded_sample')):
            with self.subTest(path=path):
                data = copy.deepcopy(original)
                data['status'].update({PASSED:True,COMPLETE:True,'protection_observed':True})
                target = data
                parts = path.split('.')
                for part in parts[:-1]:
                    target = target[part]
                target[parts[-1]] = value
                runner.assess(data,NOW)
                self.assertIsNot(data['status'].get(PASSED),True)
        runner.assess(original,NOW+dt.timedelta(minutes=10))
        self.assertIs(original['status'][COMPLETE],False)
        self.assertNotIn(PASSED,original['status'])

    def test_skip_and_intraday_do_not_generate_a_verdict(self):
        for data in (dict(status={'observation_skipped':True,PASSED:True}),
                     dict(session={'status':'regular_session'},status={PASSED:True})):
            runner.assess(data,NOW)
            self.assertNotIn(PASSED,data['status'])
            self.assertNotIn(COMPLETE,data['status'])

    def test_only_summary_booleans_public_and_only_after_encryption(self):
        real_assess=runner.assess
        data=self.snapshot()
        data['health']['value']['releaseEntryState']='NOT_TESTED'
        data['account']['value']['id']='PRIVATE_SENTINEL'
        data['status']['private']='PRIVATE_SENTINEL'
        machine=dict(id='one',state='started',config=dict(mounts=[dict(path='/data',volume='disk')]))
        def http(url,token,payload=None):
            if payload is None:return 200,[machine]
            return 200,dict(exit_code=0,stdout=json.dumps(data))
        def encrypt(args,**kw):
            payload=json.loads(kw['input'])
            self.assertIn('post_close_checks',payload)
            envelope=dict(version=1,nonce='n',key='k',ciphertext='c',tag='t')
            return subprocess.CompletedProcess([],0,('ENCRYPTED_INVENTORY='+json.dumps(envelope)).encode())
        summary=self.path.parent/'summary'
        env={'FLY_API_TOKEN':'fake','GITHUB_STEP_SUMMARY':str(summary),
             'GITHUB_EVENT_NAME':'schedule','MONITOR_ONLY_SESSION':'true',
             'MONITOR_ENCRYPTED_OUTPUT':str(self.path.parent/'encrypted')}
        output=io.StringIO()
        with patch.dict(os.environ,env,clear=True), patch.object(runner.probe,'http',side_effect=http), \
             patch.object(runner.subprocess,'run',side_effect=encrypt), \
             patch.object(runner,'assess',side_effect=lambda data,now,**kw: real_assess(data,NOW,**kw)), \
             contextlib.redirect_stdout(output):
            runner.main()
        public=json.loads(output.getvalue())['status']
        self.assertIs(public[PASSED],True)
        self.assertTrue(all(type(v) is bool for v in public.values()))
        self.assertIn('PASS',summary.read_text())
        for private in ('PRIVATE_SENTINEL','positions_clear','urgent_clear','post_close_checks'):
            self.assertNotIn(private,summary.read_text()+output.getvalue())

        for event,only in (('workflow_dispatch','true'),('schedule','false')):
            with self.subTest(event=event,only=only):
                env.update(GITHUB_EVENT_NAME=event,MONITOR_ONLY_SESSION=only,
                           MONITOR_ENCRYPTED_OUTPUT=str(self.path.parent/event))
                output=io.StringIO()
                with patch.dict(os.environ,env,clear=True), patch.object(runner.probe,'http',side_effect=http), \
                     patch.object(runner.subprocess,'run',side_effect=encrypt), \
                     patch.object(runner,'assess',side_effect=lambda data,now,**kw: real_assess(data,NOW,**kw)), \
                     contextlib.redirect_stdout(output):
                    runner.main()
                self.assertIs(json.loads(output.getvalue())['status'][PASSED],False)
