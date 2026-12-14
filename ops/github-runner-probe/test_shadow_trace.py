import datetime as dt
import unittest
import market_observation as m


class TraceTest(unittest.TestCase):
    def setUp(self):
        self.start = m.instant('2026-12-11T14:30:00Z')
        self.info = m.session([dict(date='2026-12-11',open='09:30',close='13:00')], self.start, 45)
        self.bars = {s:[dict(t=m.stamp(self.start+dt.timedelta(minutes=i*5)),
                             o=100,h=100,l=100,c=100,v=20) for i in range(11)]
                     for s in ('SPY','QQQ','ABC','XYZ')}
        self.bars['ABC'][8].update(h=101,c=101)
        self.bars['XYZ'][8].update(h=102,c=102)

    def trace(self, minutes=45):
        calls = []
        def fetch(url):
            calls.append(url)
            return dict(bars=self.bars)
        observation = m.shadow_universe(fetch, {'targetSymbols':'ABC,XYZ'}, self.info,
                                        self.start+dt.timedelta(minutes=minutes),'iex')
        self.assertEqual(1,len(calls))
        return observation['trace']

    def test_future_blind_and_explained(self):
        t = self.trace()
        self.assertEqual('XYZ',t['rank_leader'])
        self.assertFalse(t['actual_decision_linked'])
        self.assertEqual({'SPY':0,'QQQ':0},t['benchmark_returns_30m'])
        self.assertEqual(['lower_priority'],t['candidates'][1]['reasons'])
        self.bars['XYZ'][9].update(l=98,c=98)
        self.assertEqual(t,self.trace(49))
        self.assertEqual('returned_inside',self.trace(50)['candidates'][1]['orb_history'])

    def test_incomplete_is_not_abstention(self):
        self.assertEqual('no_positive_candidate',self.trace(50)['rank_outcome'])
        del self.bars['QQQ'][8]
        self.assertEqual('incomplete',self.trace()['status'])
        self.assertNotIn('rank_outcome',self.trace())

    def test_respects_session_boundaries(self):
        for minute in (40,210):
            self.assertEqual('outside_entry_window',self.trace(minute)['status'])
        self.info['entry_eligible_at']=m.stamp(self.start+dt.timedelta(minutes=60))
        self.assertEqual('outside_entry_window',self.trace()['status'])
