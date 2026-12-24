"""No broker clients or real account data."""
from collections import Counter
from datetime import timedelta
from pathlib import Path
import sys
import unittest
from test_shadow_portfolio import session, tape, bar, DAY

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
try:
    from capital_replay import rotation_evidence as c
finally:
    sys.path.pop(0)


class ReplayTest(unittest.TestCase):
    def setUp(self):
        self.s = session()
        self.pick, = c.decisions(self.s,Counter())

    def test_nominal_labels_agree_with_b(self):
        choice = self.pick
        for h in (15,30,60):
            expected, _ = self.s.outcomes(choice.held,choice.minute,choice.target,h,True)
            actual, _ = c.outcomes(self.s,choice,h,"normal")
            for a in c.b.ARMS:
                self.assertAlmostEqual(expected[a],actual[a])

    def test_two_holdings_one_target_same_budget_counted_once(self):
        cases = list(self.s.cases(Counter()))
        self.s.cases = lambda counts: iter(cases + cases)
        counts = Counter()
        self.assertEqual([self.pick],list(c.decisions(self.s,counts)))
        self.assertEqual(1,counts["same_interval"])

    def test_future_change_cannot_modify_choice(self):
        data,h,v = tape()
        data[DAY]['B'][110] = bar(50)
        changed = session((data,h,v))
        self.assertEqual([self.pick],list(c.decisions(changed,Counter())))
        result, status = c.outcomes(changed,self.pick,30,"double_cost_delayed")
        self.assertEqual("remain_in_cash", status)
        self.assertEqual(result['switch'],result['exit_only'])

    def test_high_vol_or_unconfirmed_prior_bar(self):
        for bad in (26, float("nan"), None):
            data,h,v = tape()
            v[100] = bad
            self.assertEqual([], list(c.decisions(session((data,h,v)),Counter())))

    def test_stop_during_latency_preempts_optional_sale(self):
        self.s.bars['A'][105] = bar(80)
        result,status = c.outcomes(self.s,self.pick,30,"double_cost_delayed")
        self.assertEqual("protective_exit_first",status)
        self.assertEqual(1,len(set(result.values())))

    def test_missing_forward_bar_is_not_a_win(self):
        del self.s.bars['B'][115]
        self.assertIsNone(c.outcomes(self.s,self.pick,30,'double_cost_delayed')[0])

    def test_stress_cost_is_charged_once(self):
        outcome,_ = c.outcomes(self.s,self.pick,30,"double_cost")
        self.assertAlmostEqual(-5,outcome['hold'])
        self.assertAlmostEqual(-5,outcome['exit_only'])
        self.assertAlmostEqual(5000*(.999**2/1.001-1),outcome['switch'])


def example_rows():
    day = c.FROZEN_THROUGH
    rows = []
    while len(rows)<100:
        day += timedelta(days=1)
        if day.weekday()>=5:
            continue
        idx = len(rows) % 2
        r = dict(day=day.isoformat(),minute=75,deadline=195,horizon=30,held=('A','C')[idx],
                 target=('B','D')[idx],forward=True,complete=True,
                 risk_within_limits=True,execution_verified=True,calendar_verified=True,
                 held_out=True,policy_version='test')
        for k in c.SCENARIOS:
            r[k] = dict(hold=0, cash_add=1, switch=2, exit_only=-2)
        rows.append(r)
    return rows


def synthetic_roster(rows, hypothesis='switch', horizon=30):
    # Test fixtures only. Real rosters must come from the pre-outcome record.
    return dict(schema='rotation_roster_v1', policy_version='test', hypothesis=hypothesis,
                horizon=horizon, decisions=[{k: r[k] for k in ('day','minute','deadline','held','target')}
                                             for r in rows])


def screen(rows,hypothesis,horizon):
    return c.screen(rows,hypothesis,horizon,before=c.date(2027,12,31),
                    roster=synthetic_roster(rows,hypothesis,horizon))


class ExportTest(unittest.TestCase):
    def setUp(self):
        self.before = c.date(2027,12,31)
        self.rows = example_rows()
        self.doc = dict(schema='rotation_forward_v1',policy_version='test',complete_export=True,
                        rows=self.rows,hypothesis='switch',horizon=30)
        self.roster = synthetic_roster(self.rows)

    def test_complete_flag_alone_cannot_qualify(self):
        result = c.review_document(self.doc,self.before)
        self.assertFalse(result['eligible_for_review'])
        self.assertIn('missing_roster',result['blockers'])
        self.assertFalse(result['activation'])

    def test_omission_insertion_substitution_and_repeat_block_review(self):
        extra = dict(self.rows[0],minute=105,held='E',target='F')
        full = synthetic_roster(self.rows + [extra])
        changed = [dict(self.rows[0],target='E')] + self.rows[1:]
        repeated = dict(self.roster,decisions=self.roster['decisions']*2)
        for rows, roster in [(self.rows,full), (self.rows+[extra],self.roster),
                             (changed,self.roster), (self.rows,repeated),
                             (self.rows+[self.rows[0]],self.roster)]:
            result = c.review_document(dict(self.doc,rows=rows),self.before,roster=roster)
            self.assertIn('roster_mismatch',result['blockers'])
            self.assertFalse(result['eligible_for_review'])
            self.assertFalse(result['scenarios'])

    def test_matched_export_is_order_independent_and_does_not_echo_roster(self):
        self.rows.reverse()
        result = c.review_document(self.doc,self.before,roster=self.roster)
        self.assertTrue(result['eligible_for_review'])
        self.assertEqual(100,result['expected_decisions'])
        self.assertFalse(result['activation'])
        self.assertNotIn("'held'",str(result))
        self.assertNotIn("'target'",str(result))

    def test_policy_version_is_a_nonempty_string(self):
        for top,row in [(1,True), (' ', ' '), (True,1)]:
            with self.assertRaises(ValueError):
                c.review_document(dict(self.doc,policy_version=top,
                                       rows=[dict(r,policy_version=row) for r in self.rows]),self.before)

    def test_contradictory_deadlines_fail_even_with_matching_roster(self):
        self.rows.append(dict(self.rows[0],minute=105,held='E',target='F',deadline=390))
        result = c.review_document(self.doc,self.before,roster=synthetic_roster(self.rows))
        self.assertIn('inconsistent_deadline',result['blockers'])
        self.assertFalse(result['eligible_for_review'])

    def test_invalid_scope_or_outcomes_in_roster_rejected(self):
        for change in (dict(schema='other'),dict(hypothesis='exit_only'),dict(horizon=15),
                       dict(horizon=30.0),dict(policy_version='changed'),dict(decisions=self.rows)):
            with self.assertRaises(ValueError):
                c.review_document(self.doc,self.before,roster=dict(self.roster,**change))


class ScreenTest(unittest.TestCase):
    def test_forward_clock_and_study_provenance(self):
        doc=dict(schema="rotation_forward_v1",policy_version="test",complete_export=True,
                 rows=example_rows(),hypothesis="switch",horizon=30)
        report=c.review_document(doc,c.date(2026,12,24))
        self.assertEqual(0,report['decisions'])
        self.assertFalse(report['eligible_for_review'])
        doc['rows'][0]['policy_version']="mixed"
        with self.assertRaises(ValueError):
            c.review_document(doc,c.date(2027,12,31))
        with self.assertRaises(ValueError):
            c.unique_keys([('day','d1'),('day','d2')])


    def test_sufficient_clean_fixture_only_qualifies_for_review(self):
        report=screen(example_rows(),'switch',30)
        self.assertTrue(report['eligible_for_review'])
        self.assertFalse(report['activation'])

    def test_count_is_not_proof_of_profit(self):
        rows=example_rows()
        for r in rows:
            r['double_cost_delayed']['switch'] = -2
        result=screen(rows,'switch',30)
        self.assertIn('double_cost_delayed_insufficient_edge',result['blockers'])
        self.assertIn('double_cost_delayed_tail_risk',result['blockers'])

    def test_no_hindsight_or_repeat_counting(self):
        rows=example_rows()
        for key,value in [('forward',False),('complete',None),('day','2026-12-22'),
                          ('execution_verified',1),('risk_within_limits',False),('minute',170)]:
            result=screen([dict(rows[0],**{key:value})]+rows[1:],'cash_add',30)
            self.assertIn('unverified_input',result['blockers'])
            self.assertEqual(99,result['decisions'])
        rows[0]['normal']['hold']=float('inf')
        self.assertIn('incomplete_pair', screen(rows,'switch',30)['blockers'])
        repeated=screen([rows[1]]*100,'cash_add',30)
        self.assertEqual(1,repeated['decisions'])
        self.assertIn('under_60_sessions',repeated['blockers'])

    def test_single_instrument_dominance_fails(self):
        rows=example_rows()
        for r in rows:
            r['target']='ONLY'
        self.assertIn('normal_insufficient_edge', screen(rows,'switch',30)['blockers'])

    def test_symbol_removal_must_beat_cash_even_when_hold_is_worse(self):
        for scenario in c.SCENARIOS:
            with self.subTest(scenario=scenario):
                rows = example_rows()
                for i, row in enumerate(rows):
                    # Only A links the winning pairs. It occurs on both sides.
                    if i % 4 == 2:
                        row.update(held='E', target='A')
                    row[scenario].update(hold=-2, switch=10 if i % 2 == 0 else -1)
                result = screen(rows, 'switch', 30)
                self.assertEqual([scenario + '_insufficient_edge'], result['blockers'])
                stats = result['scenarios'][scenario]
                self.assertGreater(stats['worst_symbol_removal'], 0)
                self.assertEqual(-1, stats['worst_net_symbol_removal'])

    def test_one_losing_third_cannot_hide_behind_a_worse_hold(self):
        rows = example_rows()
        for i, row in enumerate(rows):
            row['normal'].update(hold=-2, switch=-1 if 33 <= i < 66 else 10)
        result = screen(rows, 'switch', 30)
        self.assertEqual(['normal_insufficient_edge'], result['blockers'])
        stats = result['scenarios']['normal']
        self.assertGreater(stats['minimum_period'], 0)
        self.assertEqual(-1, stats['minimum_net_period'])

    def test_finite_inputs_cannot_pass_with_an_overflowed_bootstrap(self):
        rows = example_rows()
        for row in rows:
            row['double_cost']['switch'] = 1e307
        with self.assertRaisesRegex(ValueError, 'Nonfinite study statistic'):
            screen(rows, 'switch', 30)

    def test_iso_spelling_cannot_reorder_a_losing_third(self):
        rows = example_rows()
        for i, row in enumerate(rows):
            row['normal'].update(hold=2 if i else 0, switch=1 if 33 <= i < 66 else 10)
        canonical = screen(rows, 'switch', 30)
        self.assertEqual(['normal_insufficient_edge'], canonical['blockers'])
        for row in rows[::2]:
            row['day'] = row['day'].replace('-', '')
        try:
            c.date.fromisoformat(rows[0]['day'])
        except ValueError:  # Older interpreters reject compact dates entirely.
            with self.assertRaises(ValueError):
                screen(rows, 'switch', 30)
        else:
            self.assertEqual(canonical, screen(rows[::-1], 'switch', 30))

    def test_exclusions_keep_equal_day_weights_and_separate_best_days(self):
        rows = example_rows()
        rows[0]['normal'].update(hold=10, switch=12)
        rows[1]['normal'].update(hold=-10, switch=4)
        extra = dict(rows[0], minute=105, held='E', target='F',
                     normal=dict(rows[0]['normal'], hold=0, switch=4))
        result = screen(rows + [extra], 'switch', 30)
        self.assertEqual((100, 101), (result['sessions'], result['decisions']))
        stats = result['scenarios']['normal']
        # First day wins on net, second on advantage. Remove each independently.
        self.assertAlmostEqual((4 + 98*2)/99, stats['without_best_net_day'])
        self.assertAlmostEqual((3 + 98*2)/99, stats['without_best_day'])
        # Dropping A leaves the extra pair on day one and 50 odd days.
        self.assertAlmostEqual((4 + 4 + 49*2)/51, stats['worst_net_symbol_removal'])
