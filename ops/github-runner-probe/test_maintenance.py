import contextlib
import io
import json
import os
from pathlib import Path
import tempfile
import subprocess
import unittest
from unittest.mock import patch
import urllib.request


class MaintenanceReleaseTest(unittest.TestCase):
    def exercise(self, directory, state, mode, owner='a'*40+'-0123456789abcdef', stale=False,contract=True):
        source=Path(__file__).with_name('maintenance.py').read_text()
        marker=Path(directory)/'maintenance.json'
        source=source.replace("'/data/deployment-maintenance.json'",repr(str(marker)))
        source=source.replace('__MODE__',mode).replace('__DEPLOYMENT_ID__',owner)
        clock=[0.0]
        calls=[]
        def request(req,timeout):
            path=req.full_url.removeprefix('http://127.0.0.1:8080')
            calls.append((req.get_method(),path))
            if path=='/api/trading/pause':state['paused']=True
            elif path=='/api/trading/resume':state['paused']=False
            if path=='/api/heartbeat':
                age=1000+clock[0] if stale or clock[0]<6 else clock[0]-6
                body={'components':{'Profile-ALPACA':age,'Main Loop':0}}
            elif path=='/api/health':
                body={'status':'healthy','releaseEntryState':state.get('ready','NEXT_SESSION_PENDING')
                      if marker.exists() else state.get('resumed','NOT_TESTED')}
            else:body={'paused':state['paused'],'maintenance':marker.exists()}
            return io.BytesIO(json.dumps(body).encode())
        output=io.StringIO()
        bytecode=b'public void run();\n runTradingCycle:()V\n TradingBot.beat:(String)V' if contract else b'public void run();\n TradingBot.beat:(String)V\n runTradingCycle:()V'
        with patch.dict(os.environ,{},clear=True), patch.object(Path,'read_bytes',return_value=b''), \
             patch('subprocess.run',return_value=subprocess.CompletedProcess([],0,bytecode,b'')), \
             patch.object(urllib.request,'urlopen',side_effect=request), \
             patch('time.monotonic',side_effect=lambda:clock[0]), \
             patch('time.sleep',side_effect=lambda seconds:clock.__setitem__(0,clock[0]+seconds)), \
             contextlib.redirect_stdout(output):
            exec(compile(source,'maintenance-test','exec'),{})
        return marker,json.loads(output.getvalue()),calls,clock[0]

    def test_waits_for_a_completed_profile_cycle_and_restores_running_state(self):
        with tempfile.TemporaryDirectory() as directory:
            state={'paused':False}
            marker,result,calls,elapsed=self.exercise(directory,state,'prepare')
            self.assertTrue(result['entries_drained'])
            self.assertGreaterEqual(elapsed,6)
            self.assertTrue(marker.exists())
            self.assertTrue(state['paused'])
            _,finished,calls,_=self.exercise(directory,state,'complete')
            self.assertTrue(finished['maintenance_released'])
            self.assertFalse(marker.exists())
            self.assertFalse(state['paused'])
            self.assertTrue(all(path.startswith('/api/trading/') or path in ('/api/health','/api/heartbeat') for _,path in calls))

    def test_health_alone_cannot_unlock_maintenance(self):
        with tempfile.TemporaryDirectory() as directory:
            state={'paused':False,'ready':'BLOCKED'}
            marker,_,_,_=self.exercise(directory,state,'prepare')
            with self.assertRaisesRegex(ValueError, 'readiness'):
                self.exercise(directory,state,'complete')
            self.assertTrue(marker.exists())
            self.assertTrue(state['paused'])

    def test_live_unlock_requires_strategy_evaluation(self):
        for resumed in ('EVALUATING','NOT_TESTED','BLOCKED',None):
            with tempfile.TemporaryDirectory() as directory:
                state={'paused':False,'ready':'OPEN_READY','resumed':resumed}
                self.exercise(directory,state,'prepare')
                _,result,_,_=self.exercise(directory,state,'complete')
                self.assertEqual(resumed=='EVALUATING',result['evaluation_confirmed'])

    def test_preserves_an_operator_pause(self):
        with tempfile.TemporaryDirectory() as directory:
            state={'paused':True}
            self.exercise(directory,state,'prepare')
            _,result,calls,_=self.exercise(directory,state,'complete')
            self.assertTrue(state['paused'])
            self.assertNotIn(('POST','/api/trading/resume'),calls)

    def test_failed_release_retry_retains_owner_and_original_unpaused_state(self):
        with tempfile.TemporaryDirectory() as directory:
            state={'paused':False}
            marker,first,_,_=self.exercise(directory,state,'prepare')
            original=marker.read_text()
            _,retry,_,_=self.exercise(directory,state,'prepare',owner='b'*40+'-0123456789abcdef')
            self.assertEqual(original,marker.read_text())
            self.assertEqual(first['maintenance_id'],retry['maintenance_id'])
            self.exercise(directory,state,'complete',owner=retry['maintenance_id'])
            self.assertFalse(state['paused'])

    def test_malformed_or_unpaused_existing_maintenance_is_never_adopted(self):
        for body,paused in (({'was_paused':False},True),
                            ({'deployment_id':'a'*40+'-0123456789abcdef','was_paused':False},False)):
            with self.subTest(body=body,paused=paused),tempfile.TemporaryDirectory() as directory:
                marker=Path(directory)/'maintenance.json'
                marker.write_text(json.dumps(body))
                with self.assertRaises(ValueError):
                    self.exercise(directory,{'paused':paused},'prepare')
                self.assertEqual(body,json.loads(marker.read_text()))

    def test_cannot_release_someone_elses_maintenance(self):
        with tempfile.TemporaryDirectory() as directory:
            state={'paused':False}
            marker,_,_,_=self.exercise(directory,state,'prepare')
            with self.assertRaises(ValueError):
                self.exercise(directory,state,'complete',owner='b'*40+'-0123456789abcdef')
            self.assertTrue(marker.exists())
            self.assertTrue(state['paused'])

    def test_stale_profile_heartbeat_fails_closed_with_pause_retained(self):
        with tempfile.TemporaryDirectory() as directory:
            state={'paused':False}
            with self.assertRaises(TimeoutError):
                self.exercise(directory,state,'prepare',stale=True)
            self.assertTrue((Path(directory)/'maintenance.json').exists())
            self.assertTrue(state['paused'])

    def test_unverified_legacy_heartbeat_contract_prevents_any_pause_or_marker(self):
        with tempfile.TemporaryDirectory() as directory:
            state={'paused':False}
            with self.assertRaises(ValueError):
                self.exercise(directory,state,'prepare',contract=False)
            self.assertFalse(state['paused'])
            self.assertFalse((Path(directory)/'maintenance.json').exists())
