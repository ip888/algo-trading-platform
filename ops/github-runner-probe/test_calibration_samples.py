import copy
import json
from pathlib import Path
import sys
import tempfile
import unittest
import test_private_opportunities as fixtures

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
try:
    from capital_replay import calibration_samples as c
finally:
    sys.path.pop(0)


class CalibrationTest(unittest.TestCase):
    def setUp(self):
        self.f = fixtures.PrivateOpportunitiesTest()
        self.f.setUp()
        self.a,self.b = self.f.first,self.f.later

    def test_reordered_repeated_and_overlapping_followups(self):
        follow = self.f.snapshot(120)
        follow.pop('opportunities')
        rows = c.observations([self.b,self.a,follow,self.a]).rows
        self.assertEqual(9,len(rows))
        value,available = rows['IEX','AAA',c.instant(self.f.t(45)),30]
        self.assertEqual(c.instant(self.f.t(116)),available)
        self.assertAlmostEqual((103.2/102-1)*10000,value[-1])

    def test_partial_path_is_not_imputed(self):
        for change in ('gap','duplicate','bad_price','volume'):
            b = copy.deepcopy(self.b)
            rows = b['shadow_universe']['bars']['AAA']
            if change == 'gap':
                rows.pop(11)
            elif change == 'duplicate':
                rows.append(rows[11])
            elif change == 'bad_price':
                rows[11]['o'] = float('nan')
            else:
                rows[11]['v'] = True
            self.assertEqual(6,len(c.observations([self.a,b]).rows),change)

    def test_coverage_counts_unique_labels_and_recovers_after_a_gap(self):
        gap = copy.deepcopy(self.b)
        gap.pop('opportunities')
        gap['shadow_universe']['bars']['AAA'].pop(11)
        complete = self.f.snapshot(120)
        complete.pop('opportunities')
        partial = c.observations([self.a, gap])
        repeated = c.observations([gap, self.a, self.a, gap])
        self.assertEqual(partial.coverage, repeated.coverage)
        self.assertEqual(3, partial.coverage['incomplete_pairs'])
        self.assertEqual(6, len(partial.rows))
        final = c.observations([gap, complete, self.a, gap])
        self.assertEqual(9, final.coverage['expected_pairs'])
        self.assertEqual(9, len(final.rows))
        self.assertEqual(0, final.coverage['incomplete_pairs'])
        self.assertEqual(0, final.coverage['unobserved_pairs'])
        self.assertEqual(self.f.t(121), c.stamp(final.rows['IEX','AAA',c.instant(self.f.t(45)),30][1]))
        self.assertEqual(self.f.t(116), c.stamp(final.rows['IEX','BBB',c.instant(self.f.t(45)),30][1]))

    def test_coverage_excludes_outside_session_and_tracks_missing_followup(self):
        first = self.f.snapshot(145)
        early = self.f.snapshot(170)
        early.pop('opportunities')
        absent = c.observations([first])
        self.assertEqual(6, absent.coverage['expected_pairs'])
        self.assertEqual(6, absent.coverage['unobserved_pairs'])
        partial = c.observations([first, early])
        self.assertEqual(3, len(partial.rows))
        self.assertEqual(3, partial.coverage['unobserved_pairs'])
        self.assertEqual(0, partial.coverage['incomplete_pairs'])

    def test_revised_intermediate_bar_is_a_conflict_even_with_identical_return(self):
        later = self.f.snapshot(120)
        later['shadow_universe']['bars']['AAA'][11]['v'] += 1
        with self.assertRaisesRegex(ValueError, 'Conflicting calibration bar'):
            c.observations([self.a, self.b, later])
        later['shadow_universe']['bars']['AAA'].pop(10)
        with self.assertRaisesRegex(ValueError, 'Conflicting calibration bar'):
            c.observations([self.a, self.b, later])
        later['shadow_universe']['feed'] = 'sip'
        self.assertEqual(9, len(c.observations([self.a, self.b, later]).rows))

    def test_complementary_partial_followups_do_not_form_one_path(self):
        later = self.f.snapshot(120)
        later.pop('opportunities')
        self.b.pop('opportunities')
        self.b['shadow_universe']['bars']['AAA'].pop(10)
        later['shadow_universe']['bars']['AAA'].pop(11)
        book = c.observations([later, self.a, self.b])
        self.assertEqual(6, len(book.rows))
        self.assertEqual(3, book.coverage['incomplete_pairs'])
        self.assertFalse(any(key[1] == 'AAA' for key in book.rows))

    def test_owner_file_rejects_ambiguous_nested_fields(self):
        with tempfile.TemporaryDirectory() as folder:
            file = Path(folder)/'fixture'
            file.write_text('{"session":{"open":"a","open":"b"}}')
            file.chmod(0o600)
            with self.assertRaises(ValueError):
                c.owner_file(file)

    def test_revised_history_is_a_conflict(self):
        second = self.f.snapshot(120)
        second['shadow_universe']['bars']['AAA'][13]['o'] += .01
        with self.assertRaises(ValueError):
            c.observations([self.a,self.b,second])
        changed = self.f.snapshot(45)
        changed['shadow_universe']['targets'] = ['AAA','BBB']
        changed['opportunities'] = c.private_opportunities(changed)
        with self.assertRaises(ValueError):
            c.observations([self.a,changed])

    def test_different_feed_late_record_or_unfrozen_signal(self):
        self.b['shadow_universe']['feed'] = 'sip'
        self.assertFalse(c.observations([self.a,self.b]).rows)
        self.a['opportunities'].pop('frozen')
        self.assertFalse(c.observations([self.a,self.f.snapshot(115)]).rows)
        late = self.f.snapshot(45)
        late['capture_finished_at'] = self.f.t(50)
        self.assertFalse(c.observations([late,self.f.snapshot(115)]).rows)

    def test_half_day_and_maturity(self):
        self.assertEqual(6,len(c.observations([self.f.snapshot(145),self.f.snapshot(210)]).rows))
        self.assertFalse(c.observations([self.a,self.f.snapshot(65)]).rows)

    def test_paired_stress_does_not_substitute_a_missing_name(self):
        book = c.Book()
        paths = {s:c.index_bars(rows) for s,rows in self.b['shadow_universe']['bars'].items()}
        at = c.instant(self.f.t(45))
        c.contrast(book,paths,at,30,'AAA',list(paths))
        result = c.comparisons(book)['30']
        self.assertGreater(result['excess_vs_basket'],0)
        self.assertIsNone(result['delayed_net_ex_best_day'])
        del paths['BBB'][c.instant(self.f.t(85))]
        book = c.Book()
        c.contrast(book,paths,at,30,'AAA',list(paths))
        self.assertFalse(c.comparisons(book))
        self.assertEqual(1,book.coverage['missing_comparisons'])

    def test_owner_file_rejects_links_and_public_modes(self):
        with tempfile.TemporaryDirectory() as folder:
            file = Path(folder)/'fixture'
            file.write_text(json.dumps(self.a))
            file.chmod(0o644)
            with self.assertRaises(ValueError):
                c.owner_file(file)
            file.chmod(0o600)
            self.assertEqual(self.a,c.owner_file(file))
            link = Path(folder)/'link'
            link.symlink_to(file)
            with self.assertRaises(OSError):
                c.owner_file(link)

    def test_archive_idempotent_private_and_never_replaces_conflicts(self):
        report = dict(rows=9,metrics={'IEX_15':{'tested':0}},activation=False)
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            c.archive(root,report)
            c.archive(root,report)
            entry, = root.iterdir()
            self.assertEqual(0o600,entry.stat().st_mode & 0o777)
            self.assertEqual(report,json.loads(entry.read_text()))
            entry.write_text('corrupt')
            with self.assertRaises(ValueError):
                c.archive(root,report)
            self.assertEqual('corrupt',entry.read_text())
            root.chmod(0o755)
            with self.assertRaises(ValueError):
                c.archive(root,dict(report,rows=10))

    def test_empty_archive_refused(self):
        with tempfile.TemporaryDirectory() as folder:
            with self.assertRaises(ValueError):
                c.archive(Path(folder),dict(rows=0,metrics={},activation=False))
            self.assertFalse(list(Path(folder).iterdir()))

    def test_selector_pair_is_frozen_before_label_coverage(self):
        from unittest.mock import patch
        bars = self.b['shadow_universe']['bars']
        at,opened,close = (c.instant(self.f.t(i)) for i in (45,0,210))
        with patch.object(c.orb,'SYMBOLS',tuple(bars)):
            def pair():
                current = c.rank_candidates(bars,c.orb.SYMBOLS,opened,at)
                return c.decision_inputs(bars,opened,close,at,current)
            before = pair()
            fields = before.strip().split('\t')
            self.assertEqual(20,len(fields))
            self.assertEqual(['SPY','AAA','SPY','AAA'],[fields[i] for i in (2,6,12,16)])
            del bars['AAA'][9:]
            self.assertEqual(before,pair())
            # One missing bar exclusive to the previous window invalidates the pair.
            del bars['AAA'][2]
            self.assertIsNone(pair())

    def test_selector_cannot_process_owner_rows(self):
        with self.assertRaises(ValueError):
            c.report(c.observations([self.a,self.b]),[])
