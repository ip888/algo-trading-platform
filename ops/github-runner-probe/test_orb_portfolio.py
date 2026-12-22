"""Deterministic offline portfolio tests, no external data or broker calls."""

import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location(
    "orb_portfolio", Path(__file__).resolve().parents[1] / "capital_replay" / "orb_portfolio.py"
)
orb = importlib.util.module_from_spec(spec)
spec.loader.exec_module(orb)


class ReplaySafety(unittest.TestCase):
    def test_trend_uses_declining_not_rising_sma_and_prior_days_only(self):
        h = {str(i): (100, 120, 80, 90 if i < 42 else 110, 100) for i in range(10, 62)}
        h["61"] = (100, 120, 80, 100, 100)
        rising = orb.trend(h, "62")[0]
        self.assertLess(rising, 105)
        h["41"] = (100, 120, 80, 115, 100)
        falling = orb.trend(h, "62")[0]
        self.assertGreater(falling, 105)
        h["62"] = (150, 150, 150, 150, 0)
        self.assertEqual(falling, orb.trend(h, "62")[0])

    def test_gap_and_conflicting_touches_prioritize_loss(self):
        self.assertEqual((90, "stop"), orb.execution((90, 100, 89, 99, 1), 95, 105))
        self.assertEqual((95, "stop"), orb.execution((100, 106, 94, 101, 1), 95, 105))
        self.assertEqual((105, "target"), orb.execution((106, 107, 93, 100, 1), 95, 105))

    def test_losing_position_requires_independent_positive_leader(self):
        held = {"X": dict(price=100)}
        marks = {"X": 99}
        opts = [("X", True, 1, 15), ("B", True, 0.01, 15), ("C", True, 0.02, 15)]
        cor = {("B", "X"): 0.59, ("C", "X"): 0.60}
        self.assertIsNone(orb.choose(opts, "pr", held, marks, {"X"}, cor))
        self.assertEqual(orb.choose(opts, "day_rotation", held, marks, {"X"}, cor)[0], "B")
        self.assertIsNone(orb.choose([("B", True, 0, 15)], "day_rotation", held, marks, {"X"}, cor))
        self.assertIsNone(
            orb.choose([("B", False, 0.01, 15)], "day_rotation", held, marks, {"X"}, cor)
        )

    def tape(self):
        bars = {i: (100, 100, 100, 100, 10) for i in range(0, 121, 5)}
        return {"A": bars}, {45: [("A", True, 0.01, 15)]}, {}, {"A": 99}, {"A": 98}, 120, "mixed"

    def test_fills_are_charged_and_cannot_reuse_unavailable_cash(self):
        normal = orb.replay(self.tape(), "pr", 5, 10, 0)
        self.assertAlmostEqual(normal["ret"], -0.00025)
        self.assertEqual(normal["fills"][0][1], "eod")
        self.assertEqual(orb.replay(self.tape(), "pr", 5, 10, 0, units=399)["fills"], [])
        self.assertEqual(orb.replay(self.tape(), "pr", 5, 10, 1)["fills"], [])
        self.assertEqual(orb.replay(self.tape(), "reserve", 5, 10, 0)["ret"], 0)

    def test_new_breakeven_stop_only_active_next_bar(self):
        tape = self.tape()
        tape[0]["A"][45] = (100, 100.4, 99.9, 100.3, 100)
        tape[0]["A"][50] = (99.7, 100, 99.6, 99.8, 100)
        trade = orb.replay(tape, "pr", 5, 0, 0)["fills"][0]
        self.assertEqual(trade[4], 5)
        self.assertAlmostEqual(trade[2], -0.00075)

    def test_failed_breakout_exit_waits_for_two_completed_bars(self):
        tape = self.tape()
        tape[3]["A"] = 100.1
        self.assertEqual(orb.replay(tape, "early", 5, 0, 0)["fills"][0][4], 10)
        self.assertEqual(orb.replay(tape, "pr", 5, 0, 0)["fills"][0][1], "eod")

    def test_session_gap_is_excluded(self):
        self.assertEqual(orb.make_day("2026-11-27", {"SPY": {}}, {}, {}, 5, ["SPY"]), "incomplete")
