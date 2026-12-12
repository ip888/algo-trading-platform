import datetime as dt
import unittest
import market_observation as m


class RankingTest(unittest.TestCase):
    def setUp(self):
        self.start = m.instant('2026-12-11T14:30:00Z')
        self.at = self.start + dt.timedelta(minutes=30)
        self.targets = ['ABC','XYZ']
        self.bars = {s:[dict(t=m.stamp(self.start+dt.timedelta(minutes=i*5)),
                    o=100,h=110,l=90,c=100+i*speed,v=20) for i in range(7)]
                    for s,speed in [('SPY',0),('QQQ',.1),('ABC',.2),('XYZ',1)]}

    def rank(self):
        return m.rank_candidates(self.bars,self.targets,self.start,self.at)

    def test_order_independent_and_future_blind(self):
        original = self.rank()
        self.assertEqual('XYZ',original['leader'])
        self.targets.reverse()
        self.bars['XYZ'][6]['c']=1
        self.assertEqual(original,self.rank())

    def test_missing_duplicate_bad_volume_and_bad_price(self):
        for symbol in self.bars:
            bars = self.bars[symbol]
            first = bars.pop(0)
            self.assertEqual('incomplete',self.rank()['status'])
            for bad in [bars[0],dict(first,v=0),dict(first,c=float('nan'))]:
                bars.insert(0,bad)
                self.assertEqual([],self.rank()['ranking'])
                bars.pop(0)
            bars.insert(0,first)

    def test_abstain_in_decline(self):
        for symbol in self.bars:
            self.bars[symbol][5]['c']=95
        self.assertIsNone(self.rank()['leader'])

    def test_query_bounded_and_truncation_is_unknown(self):
        info = {'open':m.stamp(self.start),'close':'2026-12-11T21:00:00Z'}
        def fetch(url):
            self.assertIn('SPY%2CQQQ%2CABC%2CXYZ',url)
            return {'bars':self.bars,'next_page_token':'more'}
        result=m.shadow_universe(fetch,{'targetSymbols':'ABC,XYZ'},info,self.at,'iex')
        self.assertEqual('unknown_or_truncated',result['status'])

    def test_delayed_entry_and_fixed_round_trip_cost(self):
        from rank_replay import paired_windows
        for symbol, bars in self.bars.items():
            for i in range(7,18):
                price=105 if i==16 and symbol=='XYZ' else 100
                bars.append(dict(bars[-1],t=m.stamp(self.start+dt.timedelta(minutes=i*5)),o=price))
        session = dict(open=m.stamp(self.start),close=m.stamp(self.start+dt.timedelta(minutes=90)))
        row, = paired_windows(self.bars,self.targets,session,5)
        self.assertAlmostEqual(-.0005,row['first'])
        self.assertAlmostEqual(.0495,row['ranked'])
        self.bars['ABC'].pop(10)
        self.assertEqual('incomplete',next(paired_windows(self.bars,self.targets,session,5))['status'])

    def test_breakout_followup_is_not_inferred_before_close(self):
        bars=[dict(t=m.stamp(self.start+dt.timedelta(minutes=i*5)),o=100,l=99,h=101,
                   c=100,v=1) for i in range(16)]
        bars[8].update(h=102,c=102)
        before=m.shadow_breakout(bars,self.start,self.start+dt.timedelta(minutes=45))
        self.assertIsNone(before['first_return_inside'])
        self.assertFalse(before['followup_30m_complete'])
        after=m.shadow_breakout(bars,self.start,self.start+dt.timedelta(minutes=75))
        self.assertEqual('2026-12-11T15:15:00Z',after['first_break'])
        self.assertEqual('2026-12-11T15:20:00Z',after['first_return_inside'])
        self.assertTrue(after['followup_30m_complete'])
        self.assertEqual('incomplete',m.shadow_breakout(bars[1:],self.start,self.at)['status'])
