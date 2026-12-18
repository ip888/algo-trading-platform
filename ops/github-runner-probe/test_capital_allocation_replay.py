import copy
from decimal import Decimal as D
import json
import importlib.util
import sys
from pathlib import Path
import unittest

REPLAY_DIR = Path(__file__).resolve().parents[1]/'capital_replay'
SPEC = importlib.util.spec_from_file_location('capital_allocation_replay', REPLAY_DIR/'capital_allocation_replay.py')
MODULE = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = MODULE
SPEC.loader.exec_module(MODULE)
replay, Policy, Replay = MODULE.replay, MODULE.Policy, MODULE.Replay
FIXTURE = json.loads((REPLAY_DIR/'synthetic.json').read_text(), parse_float=D)


class CapitalReplayTest(unittest.TestCase):
    def test_deterministic_cost_adjusted_replay(self):
        result = replay(FIXTURE)
        self.assertEqual(result, replay(FIXTURE))
        a, b = result['reference_static_cap'], result['candidate_configured_cap']
        self.assertGreater(b['time_weighted_gross_pct'], a['time_weighted_gross_pct'])
        for arm in (a,b):
            self.assertEqual(arm['remaining_positions'], 0)
            self.assertEqual(arm['entry_simulated_fills'], 4)
            self.assertEqual(arm['exit_simulated_fills'], 5)
            self.assertEqual(arm['skip_reasons']['pre_sizing_gate'], 1)
            self.assertLessEqual(arm['peak_admitted_modeled_stop_risk_pct'], D('2.5'))

    def test_same_caps_yield_identical_results(self):
        fixture = copy.deepcopy(FIXTURE)
        fixture['policy']['baseline_effective_max'] = fixture['policy']['configured_max']
        result = replay(fixture)
        self.assertEqual(result['reference_static_cap'], result['candidate_configured_cap'])

    def test_zero_desired_or_risk_never_forces_minimum(self):
        for reason in ('requested_size', 'aggregate_risk'):
            fixture = copy.deepcopy(FIXTURE)
            if reason == 'requested_size':
                for snap in fixture['timeline']:
                    for c in snap.get('candidates', []):
                        c['requested_equity_fraction'] = 0
            else:
                for snap in fixture['timeline']:
                    snap['pending_stop_risk'] = 10000
            result = replay(fixture)
            for arm in ('reference_static_cap', 'candidate_configured_cap'):
                self.assertEqual(result[arm]['entry_simulated_fills'], 0)
                self.assertEqual(result[arm]['skip_reasons']['below_minimum:'+reason], 4)

    def test_risk_and_cash_cap_on_wide_stop(self):
        policy = Policy.parse(FIXTURE['policy'])
        for cap in (policy.baseline_effective_max, policy.configured_max):
            arm = Replay(policy, cap)
            arm.marks = {'A':D('100')}
            arm.enter({'id':'new','symbol':'A','approved':True,'stop':D('90'),
                       'requested_equity_fraction':D('1')}, D('2000'), D('100'))
            pos = arm.positions['new']
            self.assertLessEqual(arm.open_risk(), arm.equity()*policy.per_trade_risk)
            self.assertGreaterEqual(arm.cash, arm.equity()*policy.reserve+D('2000'))
            self.assertLessEqual(pos.qty*pos.entry_cost, cap*arm.equity())

    def test_costs_are_charged(self):
        fixture = copy.deepcopy(FIXTURE)
        before = replay(fixture)
        fixture['policy']['spread_slippage_bps'] = 0
        fixture['policy']['fee_bps'] = 0
        after = replay(fixture)
        for key in ('reference_static_cap','candidate_configured_cap'):
            self.assertLess(before[key]['return_pct'], after[key]['return_pct'])

    def test_time_and_mark_and_approval_gates(self):
        for mutator in (
            lambda x: x['timeline'][1].update(at=x['timeline'][0]['at']),
            lambda x: x['timeline'][1]['marks'].pop('A'),
            lambda x: x['timeline'][0]['candidates'][0].update(approved='true'),
            lambda x: x['timeline'][3]['exits'].pop(),
            lambda x: x['timeline'][1].update(at='2026-01-05T10:00:00-05:00'),
            lambda x: x['timeline'][0]['candidates'][0].update(stop=float('nan')),
        ):
            fixture = copy.deepcopy(FIXTURE)
            mutator(fixture)
            with self.assertRaises(ValueError):
                replay(fixture)

    def test_non_synthetic_input_requires_provenance(self):
        fixture = copy.deepcopy(FIXTURE)
        fixture['source'] = 'historical_candidate_replay'
        fixture.pop('provenance')
        with self.assertRaises(ValueError):
            replay(fixture)


if __name__ == '__main__':
    unittest.main()
