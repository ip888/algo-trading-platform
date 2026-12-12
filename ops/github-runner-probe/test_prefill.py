import datetime as dt
import unittest
import market_observation as m


class PrefillTest(unittest.TestCase):
    def setUp(self):
        self.info = dict(open='2026-12-11T14:30:00Z',close='2026-12-11T21:00:00Z')
        self.at = m.instant('2026-12-11T15:01:58Z')
        self.fill = dict(side='buy',symbol='ABC',transaction_time=m.stamp(self.at))
        self.data = {'bars':{s:[dict(t=m.stamp(m.instant(self.info['open'])+dt.timedelta(minutes=i)),
                o=100,h=101 if i<30 else 500,c=101 if i<31 else 500)
                for i in range(32)] for s in ('ABC','SPY','QQQ')}}

    def run_probe(self):
        return m.prefill_context(lambda url:self.data,[self.fill],self.info,self.at,'iex')

    def test_excludes_fill_minute_and_late_high(self):
        result = self.run_probe()
        self.assertFalse(result['decision_time_verified'])
        row = result['rows'][0]
        self.assertEqual(101,row['opening_30m_high'])
        self.assertAlmostEqual(.01,row['open_to_last_completed_return']['ABC'])

    def test_gap_duplicate_and_truncation(self):
        bars = self.data['bars']['QQQ']
        bars.pop(2)
        self.assertEqual('incomplete',self.run_probe()['status'])
        bars.append(bars[0])
        self.assertEqual('incomplete',self.run_probe()['status'])
        self.data['next_page_token']='next'
        self.assertEqual('unknown_or_truncated',self.run_probe()['status'])

    def test_open_orders_explicit_flat_view(self):
        calls=[]
        def fetch(url):
            calls.append(url)
            return []
        m.collect(fetch,{},self.at,db_path='/no-such-database')
        self.assertTrue(any('status=open&nested=false' in url for url in calls))
