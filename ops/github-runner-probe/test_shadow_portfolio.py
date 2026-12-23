"""Synthetic cases for shadow-only comparison."""

from datetime import date, timedelta
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
try:
    from capital_replay import shadow_portfolio as shadow
finally:
    sys.path.pop(0)


def bar(price, volume=100):
    return (price, price + 0.01, price - 0.01, price, volume)


DAY = "2026-12-14"
SYMBOLS = ("SPY", "QQQ", "A", "B")


def tape(day=DAY):
    past = [(date.fromisoformat(day) - timedelta(days=i)).isoformat() for i in range(52, 0, -1)]
    history = {
        s: {d: bar(90 + (i % 3) * (-1 if s == "B" else 1)) for i, d in enumerate(past)}
        for s in SYMBOLS
    }
    data = {d: {s: {i: bar(90) for i in range(0, 30, 5)} for s in SYMBOLS} for d in past[-10:]}
    data[day] = {s: {i: bar(100) for i in range(0, 270, 5)} for s in SYMBOLS}
    for i in range(40, 270, 5):
        data[day]["A"][i] = bar(101)
    for i in range(80, 270, 5):
        data[day]["B"][i] = bar(100 + min(1, (i - 75) / 30))
    return data, history, {i: 15 for i in range(45, 270, 5)}


def session(t=None, day=DAY, bps=10):
    return shadow.Session(day, *(t or tape(day)), 5, bps)


def first(sim):
    return next(sim.cases(shadow.Counter()))


class ShadowStudy(unittest.TestCase):
    def test_score_cost_risk_and_volume_cap(self):
        self.assertAlmostEqual(shadow.score(0.01, 0.005, 0.5, 2, 0.01, 10), 0.4)
        self.assertAlmostEqual(shadow.score(0.01, 0.005, 0.5, 20, 0.02, 10), 0.2)
        for bad in (float("nan"), float("inf"), -1, True):
            with self.assertRaises(ValueError):
                shadow.score(0.01, 0.005, 0.5, 1, bad, 10)

    def test_next_bar_and_daily_close_cannot_steer_choice(self):
        data, h, v = tape()
        baseline = first(session())
        lot, t, pick, reason, kind = baseline
        self.assertEqual(
            (lot.symbol, t, pick, reason, kind), ("A", 105, "B", "eligible", "stalled")
        )
        for s in SYMBOLS:
            h[s][DAY] = bar(500)
            for i in range(t, 270, 5):
                data[DAY][s][i] = bar(50)
        self.assertEqual(first(session((data, h, v))), baseline)

    def test_missing_volume_or_benchmark_or_volatility_blocks_ranking(self):
        for s in SYMBOLS:
            data, h, v = tape()
            del data[DAY][s][100]
            self.assertIsNone(session((data, h, v)).choice("A", 105)[0])
        data, h, v = tape()
        del v[105]
        self.assertIsNone(session((data, h, v)).choice("A", 105)[0])

    def test_stale_daily_window_shared_across_symbols_is_rejected(self):
        data, h, v = tape()
        days = sorted(h["SPY"])
        data[days[-11]] = data[days[-10]]
        for s in SYMBOLS:
            del h[s][days[-1]]
            h[s]["2026-01-02"] = bar(90)
        self.assertEqual(session((data, h, v)).features, {})

    def test_each_daily_volume_must_be_finite_and_positive(self):
        for index in (0, 25, 51):
            for invalid in (float("inf"), float("nan"), 0, -1, True, None):
                data, h, v = tape()
                h["B"][sorted(h["B"])[index]] = bar(90, invalid)
                self.assertNotIn("B", session((data, h, v)).features)

    def test_loss_boundary_is_inclusive_in_price_space(self):
        data, h, v = tape()
        for t in range(45, 100, 5):
            data[DAY]["A"][t] = bar(100.5)
        data[DAY]["A"][100] = bar(100.5 * 0.998)
        self.assertEqual(first(session((data, h, v)))[-1], "loss")

    def test_stall_boundary_is_exclusive_in_price_space(self):
        data, h, v = tape()
        data[DAY]["A"][100] = bar(101 * 1.004)
        cases = session((data, h, v)).cases(shadow.Counter())
        self.assertFalse(any(lot.symbol == "A" and t == 105 for lot, t, *_ in cases))

    def test_incomplete_opening_history_excludes_candidate(self):
        data, h, v = tape()
        del data[sorted(data)[0]]["B"][0]
        self.assertNotIn("B", session((data, h, v)).features)

    def test_rejected_correlated_alternative_is_not_switched(self):
        data, h, v = tape()
        h["B"] = h["A"]
        sim = session((data, h, v))
        lot, t, pick, reason, _ = first(sim)
        self.assertEqual(reason, "correlated")
        result, status = sim.outcomes(lot, t, pick, 15, False)
        self.assertEqual(result["exit_only"], result["switch"])

    def test_switch_requires_second_signal(self):
        data, h, v = tape()
        data[DAY]["B"][105] = bar(100)
        sim = session((data, h, v))
        lot, t, pick, _, _ = first(sim)
        result, status = sim.outcomes(lot, t, pick, 15, True)
        self.assertEqual(status, "exit_to_cash")
        self.assertEqual(result["exit_only"], result["switch"])
        self.assertNotEqual(result["cash_add"], result["hold"])

    def test_two_sleeves_cost_and_delayed_switch(self):
        sim = session()
        lot, t, pick, _, _ = first(sim)
        result, status = sim.outcomes(lot, t, pick, 15, True)
        self.assertEqual(status, "revalidated")
        self.assertAlmostEqual(result["hold"], -2.5)
        self.assertAlmostEqual(result["exit_only"], result["hold"])
        self.assertAlmostEqual(result["cash_add"], result["hold"] + 5000 * (0.9995 / 1.0005 - 1))
        self.assertAlmostEqual(result["switch"], 5000 * (0.9995**2 / 1.0005 - 1))

    def test_missing_future_labels_never_turn_into_wins(self):
        sim = session()
        lot, t, pick, _, _ = first(sim)
        del sim.bars[pick][t + 20]
        self.assertIsNotNone(sim.outcomes(lot, t, pick, 15, True)[0])
        self.assertEqual(sim.outcomes(lot, t, pick, 30, True), (None, "missing_label"))

    def test_protection_preempts_switch(self):
        sim = session()
        lot, t, pick, _, _ = first(sim)
        sim.bars[lot.symbol][t] = bar(90)
        self.assertEqual(sim.outcomes(lot, t, pick, 15, True), (None, "protective_gap"))

    def test_stop_precedes_target_and_tightening(self):
        lot = shadow.Lot("A", 45, 100, 99, 101, 98)
        self.assertEqual(lot.advance(45, {45: (100, 102, 98, 100, 1)}, 5), 99)
        updated = lot.advance(45, {45: (100, 100.5, 99.9, 100.3, 1)}, 5)
        self.assertEqual(updated.stop, 100)

    def test_lunch_and_short_session_cutoffs(self):
        sim = session(day="2026-11-27")
        self.assertTrue(sim.window(135))
        self.assertFalse(sim.window(140))
        self.assertFalse(session().window(150))
        self.assertFalse(session().window(320))

    def test_session_weighting(self):
        a, b = ({arm: v for arm in shadow.ARMS} for v in (1, -1))
        result = shadow.summary([("day1", a), ("day1", a), ("day2", b)])
        self.assertEqual(result["hold"]["mean_bps"], 0)

    def test_rejected_pair_cannot_be_relabelled_as_eligible(self):
        data, h, v = tape()
        h["B"] = h["A"]
        sim = session((data, h, v))
        lot, t, pick, _, _ = first(sim)
        with self.assertRaises(ValueError):
            sim.outcomes(lot, t, pick, 15, True)

    def test_distinct_loss_cohort(self):
        data, h, v = tape()
        data[DAY]["A"][100] = bar(100.7)
        self.assertEqual(first(session((data, h, v)))[-1], "loss")

    def test_revalidation_stale_is_exit_only(self):
        data, h, v = tape()
        del v[110]
        sim = session((data, h, v))
        lot, t, pick, _, _ = first(sim)
        result, status = sim.outcomes(lot, t, pick, 15, True)
        self.assertEqual(status, "exit_to_cash")
        self.assertEqual(result["exit_only"], result["switch"])

    def test_batch_split_rejected_and_missing_counts(self):
        from unittest.mock import patch

        data, h, v = tape()
        day_data = {DAY: data[DAY]}
        with patch.object(shadow.orb, "load", return_value=(day_data, h, {DAY: v}, "synthetic")):
            # Missing prior intraday tapes must not imply zero relative volume.
            result = shadow.study(Path("."), 5, 10)
            self.assertEqual(result["coverage"]["late_paired_sessions_60m"], 0)
            self.assertEqual(result["eligible"], {})
        with patch.object(
            shadow.orb, "load", return_value=(data, h, {d: v for d in data}, "synthetic")
        ):
            result = shadow.study(Path("."), 5, 10)
            self.assertEqual(result["coverage"]["late_paired_sessions_60m"], 1)
            self.assertEqual(result["eligible"]["late_all_30m"]["cases"], 1)


if __name__ == "__main__":
    unittest.main()
