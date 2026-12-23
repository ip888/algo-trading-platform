import copy
import json
import unittest
from datetime import timedelta
from market_observation import instant, stamp
from private_market_observation import PUBLIC_STATUS
from shadow_followup import private_opportunities, compare_horizons


class PrivateOpportunitiesTest(unittest.TestCase):
    def setUp(self):
        self.opened = instant('2026-12-24T14:30:00Z')
        self.first = self.snapshot(45)
        self.later = self.snapshot(115)

    def t(self, minutes):
        return stamp(self.opened + timedelta(minutes=minutes))

    def snapshot(self, minute):
        bars = {}
        for s, step in [('SPY',0),('QQQ',0),('AAA',.20),('BBB',.1),('CCC',.001)]:
            bars[s] = [dict(t=self.t(5*i), o=100+i*step, h=110, l=99, c=100+(i+1)*step, v=1)
                       for i in range(minute//5)]
        snapshot = dict(completed=True, observed_at=self.t(minute), capture_finished_at=self.t(minute+1),
                        session=dict(open=self.t(0), entry_eligible_at=self.t(45), close=self.t(210)),
                        shadow_universe=dict(status='observed',feed='iex', shadow_only=True,
                                             bars=bars,targets=['AAA','BBB','CCC'],as_of=self.t(minute)))
        snapshot['opportunities'] = private_opportunities(snapshot)
        return snapshot

    def test_no_future_leak_or_public_fields(self):
        expected = copy.deepcopy(self.first['opportunities'])
        self.first['shadow_universe']['bars'] = self.later['shadow_universe']['bars']
        self.assertEqual(expected,private_opportunities(self.first))
        self.assertEqual(('AAA','BBB'),tuple(expected['frozen'][k] for k in ('selected','runner_up')))
        self.assertEqual('below_cost',expected['frozen']['features'][-1]['reason'])
        self.assertFalse(set(expected).intersection(PUBLIC_STATUS))
        json.dumps(expected, allow_nan=False)

    def test_same_frozen_choice_three_windows(self):
        result = compare_horizons(self.first,self.later)
        self.assertFalse(result['linked_to_order'])
        for h in (15,30,60):
            row = result['horizons'][str(h)]
            self.assertEqual('complete',row['status'])
            self.assertAlmostEqual(((102+.20*(h//5))/102-1)*10000-10,row['net_proxy_bps']['selected'])
        reconstructed = self.later['opportunities']['retrospective_current_universe']
        self.assertEqual([15,30,60],[r['minutes'] for r in reconstructed])
        self.assertEqual(reconstructed[-1]['choice'],result['choice'])

    def test_gap_or_duplicate_is_partial_without_substitution(self):
        bars = self.later['shadow_universe']['bars']['AAA']
        bars.append(bars[13])
        result = compare_horizons(self.first,self.later)['horizons']
        self.assertEqual('partial',result['15']['status'])
        self.assertIsNone(result['15']['net_proxy_bps']['selected'])
        self.assertEqual('complete',result['60']['status'])

    def test_early_close_and_pending(self):
        early = compare_horizons(self.snapshot(145),self.snapshot(185))
        self.assertEqual('outside_session',early['horizons']['60']['status'])
        self.assertEqual('complete',early['horizons']['30']['status'])
        self.assertEqual('pending',compare_horizons(self.first,self.snapshot(65))['horizons']['15']['status'])

    def test_cross_feed_tampering_and_late_capture(self):
        self.first['opportunities']['frozen']['selected'] = 'CCC'
        self.assertEqual('incomplete',compare_horizons(self.first,self.later)['status'])
        self.first = self.snapshot(45)
        self.later['shadow_universe']['feed'] = 'sip'
        self.assertEqual('incomplete',compare_horizons(self.first,self.later)['status'])
        self.first['capture_finished_at'] = self.t(50)
        self.assertEqual('incomplete',private_opportunities(self.first)['status'])

    def test_missing_data_does_not_count_as_no_opportunity(self):
        self.first['shadow_universe']['bars']['SPY'].pop()
        self.assertEqual('incomplete',private_opportunities(self.first)['status'])
        self.first = self.snapshot(45)
        self.first['shadow_universe']['targets'] = ['CCC']
        self.first['opportunities'] = private_opportunities(self.first)
        self.assertEqual('abstained',compare_horizons(self.first,self.later)['horizons']['15']['status'])

    def test_contradictory_or_truncated_later_observation_is_incomplete(self):
        for field, value in [('as_of',self.t(55)), ('as_of',self.t(116)), ('as_of',self.t(114)),
                             ('status','unknown_or_truncated'), ('capture_finished_at',self.t(50)),
                             ('capture_finished_at',self.t(120))]:
            with self.subTest(field=field,value=value):
                changed = copy.deepcopy(self.later)
                target = changed if field == 'capture_finished_at' else changed['shadow_universe']
                target[field] = value
                self.assertEqual('incomplete',compare_horizons(self.first,changed)['status'])

    def test_after_close_capture_cannot_extend_session(self):
        later = self.snapshot(210)
        later.update(observed_at=self.t(220),capture_finished_at=self.t(221))
        self.assertEqual('complete',compare_horizons(self.first,later)['horizons']['60']['status'])
        later['shadow_universe']['as_of'] = self.t(220)
        self.assertEqual('incomplete',compare_horizons(self.first,later)['status'])
