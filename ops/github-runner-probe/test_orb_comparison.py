import unittest
from orb_research import SYMBOLS, STEP, instant, stamp, outcome
from orb_comparison import compare, metrics


class ComparisonTest(unittest.TestCase):
    def setUp(self):
        opened=instant('2026-12-11T14:30:00Z')
        self.data={s:{j:dict(t=stamp(opened+j*STEP),o=100,h=100,l=100,c=100,v=50)
                      for j in range(40)} for s in SYMBOLS}
        self.data['NVDA'][8].update(h=102,c=102)

    def test_exit_open_ignores_later_data(self):
        b=self.data['NVDA']
        b[22]={'o':100}
        self.assertEqual(-5,outcome(b,9,'first'))
        b[22]={'o':float('nan')}
        self.assertIsNone(outcome(b,9,'first'))

    def test_unseen_volume_cannot_enable_entry(self):
        self.data['NVDA'][9]['v']=10000
        row=compare(self.data,5,1)
        self.assertIn('A',row)
        self.assertNotIn('B',row)
        self.assertNotIn('F',row)
        self.data['NVDA'][8]['v']=51
        self.assertIn('B',compare(self.data,5,1))

    def test_late_gap_after_closed_positions(self):
        del self.data['QQQ'][23]
        self.assertIsNotNone(compare(self.data,5,1))
        del self.data['QQQ'][11]
        self.assertIsNone(compare(self.data,5,1))

    def test_metrics(self):
        x=metrics([{'A':10},{'A':-2},{},{'A':-3}],'A')
        self.assertEqual((2,5,2,1),(x['pf'],x['dd'],x['streak'],x['cash']))

    def test_paired_exit_uses_open_only(self):
        from rank_replay import paired_windows
        bars={s:list(self.data[s].values()) for s in SYMBOLS}
        bars['SPY'][16]['v']=0
        session={'open':bars['SPY'][0]['t'],'close':bars['SPY'][20]['t']}
        row,=paired_windows(bars,['SPY','QQQ'],session,5)
        self.assertEqual('paired',row['status'])
