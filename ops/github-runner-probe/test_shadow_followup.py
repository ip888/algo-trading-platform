import unittest
from shadow_followup import compare_snapshots


def t(minute):
    return f'2026-12-11T15:{minute:02d}:00Z'


class FollowupTest(unittest.TestCase):
    def setUp(self):
        session = dict(open='2026-12-11T14:30:00Z',close='2026-12-11T21:00:00Z',
                       entry_eligible_at=t(15))
        trace = dict(status='observed', version=1, shadow_only=True, as_of=t(15),
                     rank_leader='ABC', candidates=[dict(symbol='ABC',rank=1)])
        self.a = dict(completed=True, session=session, observed_at=t(15),capture_finished_at=t(16),
                      shadow_universe=dict(feed='iex',trace=trace))
        bars = {s:[dict(t=t(20),o=100),dict(t=t(50),o=101)] for s in ('ABC','SPY','QQQ')}
        self.order = dict(id='o',client_order_id='c',side='buy',symbol='ABC',
                          submitted_at=t(17),filled_qty='2')
        fill = dict(order_id='o',symbol='ABC',side='buy',transaction_time=t(18),qty='1')
        self.b = dict(completed=True, session=session, observed_at=t(55),
                      shadow_universe=dict(feed='iex',bars=bars),
                      database=dict(status='ok',broker_entry_intents=[
                          dict(client_order_id='c',symbol='ABC',broker='alpaca')]),
                      session_orders=dict(status='ok',value=[self.order]),
                      activities_complete=True, fills=[dict(fill,id='1',price=99),
                      dict(fill,id='1',price=99),dict(fill,id='2',price=101)])

    def compare(self):
        return compare_snapshots(self.a,self.b,5)

    def test_broken_order_preserves_frozen_result(self):
        self.b['session_orders']['value'].append({})
        result = self.compare()
        self.assertEqual('unknown', result['orders_status'])
        self.assertEqual('ABC', result['leader'])
        self.assertAlmostEqual(95, result['leader_net_bps'])
        self.assertNotIn('linked_orders', result)

    def test_matched_partial_fills_once(self):
        r = self.compare()
        self.assertAlmostEqual(95,r['leader_net_bps'])
        self.assertFalse(r['signal_link_verified'])
        self.assertEqual(dict(status='matched',count=2,average_price=100),r['linked_orders'][0]['fills'])

    def test_stale_or_cross_feed(self):
        self.a['capture_finished_at']=t(20)
        self.assertEqual('incomplete',self.compare()['status'])
        self.a['capture_finished_at']=t(16)
        self.b['shadow_universe']['feed']='sip'
        self.assertEqual('incomplete',self.compare()['status'])

    def test_time_alone_never_matches(self):
        self.order['submitted_at']=t(16)
        self.assertFalse(self.compare()['linked_orders'])
        self.order.update(submitted_at=t(17),client_order_id='other')
        self.assertFalse(self.compare()['linked_orders'])

    def test_missing_or_conflicting_fills(self):
        self.b['fills'][1]['price']=95
        self.assertEqual('unknown',self.compare()['linked_orders'][0]['fills']['status'])
        self.b['fills']=[]
        self.assertEqual('unknown',self.compare()['linked_orders'][0]['fills']['status'])

    def test_incomplete_outcomes_preserve_frozen_choice(self):
        self.b['observed_at']=t(51)
        self.assertEqual('pending',self.compare()['proxy_status'])
        self.b['observed_at']=t(55)
        del self.b['shadow_universe']['bars']['QQQ']
        r=self.compare()
        self.assertEqual('partial',r['proxy_status'])
        self.assertEqual('ABC',r['leader'])
        self.assertIsNone(r['proxy_net_bps']['QQQ'])

    def test_missing_intents_preserve_proxy(self):
        del self.b['database']['broker_entry_intents']
        r = self.compare()
        self.assertEqual('observed', r['status'])
        self.assertEqual('unknown', r['orders_status'])
        self.assertNotIn('linked_orders', r)
        self.assertAlmostEqual(95, r['leader_net_bps'])

    def test_bad_fill_preserves_order_and_proxy(self):
        original = self.b['fills'][0]
        for field in ('qty', 'price'):
            with self.subTest(field=field):
                self.b['fills'][0] = dict(original, **{field: 'NaN'})
                r = self.compare()
                self.assertEqual('observed', r['status'])
                self.assertAlmostEqual(95, r['leader_net_bps'])
                self.assertEqual('o', r['linked_orders'][0]['order_id'])
                self.assertEqual({'status': 'unknown'}, r['linked_orders'][0]['fills'])
