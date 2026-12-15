import unittest
import orb_research as o


class OrbResearchTest(unittest.TestCase):
    def setUp(self):
        t=o.instant('2026-12-11T14:30:00Z')
        self.bars={i:dict(t=o.stamp(t+i*o.STEP),o=100,h=100,l=100,c=100,v=10) for i in range(50)}
        self.bars[8].update(h=101,c=101)
        self.syms=['SPY','QQQ','ABC']
        self.series={s:{i:b.copy() for i,b in self.bars.items()} for s in self.syms}
        self.series['ABC'][8].update(h=102,c=102)

    def test_future_does_not_change_choice(self):
        decision=o.choose(self.series,9,self.syms)
        self.assertEqual('SPY',decision['first'])
        self.assertEqual('ABC',decision['rank'])
        self.assertIsNone(decision['confirm'])
        del self.series['ABC'][9]
        self.assertEqual(decision,o.choose(self.series,9,self.syms))
        self.series['ABC'][5]['v']=0
        self.assertIsNone(o.choose(self.series,9,self.syms))

    def test_gap_and_stop_first(self):
        self.bars[11].update(h=103,l=97)
        self.assertAlmostEqual(-105,o.outcome(self.bars,9,'first'))
        self.bars[11].update(o=98)
        self.assertAlmostEqual(-205,o.outcome(self.bars,9,'first'))

    def test_failed_breakout_exits_next_open(self):
        self.bars[11].update(l=99.3,c=99.5)
        self.bars[12].update(o=99.4,l=99.4)
        result=o.breakouts(self.bars)
        self.assertTrue(result['failed'])
        self.assertAlmostEqual(-65,result['reversal'])
        self.assertAlmostEqual(-5,result['base'])

    def test_missing_execution_cannot_be_counted_as_cash(self):
        del self.bars[10]
        self.assertIsNone(o.breakouts(self.bars))
        self.assertIsNone(o.outcome(self.bars,9,'first'))

    def test_unused_post_stop_volume_does_not_drop_breakout(self):
        self.bars[10].update(l=98)
        del self.bars[16]
        self.assertAlmostEqual(-105,o.breakouts(self.bars)['base'])
        del self.bars[14]
        self.assertIsNone(o.breakouts(self.bars))

    def test_atr_and_turnover_are_pre_decision_only(self):
        before=o.context(self.bars,9)
        self.bars[9].update(h=130,v=999)
        self.assertEqual(before,o.context(self.bars,9))
        self.assertAlmostEqual(10000/606,before[0])
        del self.bars[7]
        self.assertIsNone(o.context(self.bars,9))
