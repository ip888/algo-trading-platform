import unittest
from urllib.parse import urlsplit, parse_qs

import market_observation as market


class ExecutionCostsTest(unittest.TestCase):
    def setUp(self):
        self.order = dict(id="o", symbol="XLE", side="buy", type="market", filled_qty="3",
                          filled_avg_price="100.06", submitted_at="2026-01-05T15:10:20Z")
        self.fills = [dict(id=str(i), order_id="o", symbol="XLE", side="buy", activity_type="FILL",
                           qty=q, price=p, transaction_time="2026-01-05T15:10:21Z")
                      for i, (q, p) in enumerate([("1", "100.02"), ("2", "100.08")])]
        self.data = dict(session_orders=dict(status="ok", value=[self.order]),
                         activities_complete=True, fills=self.fills)
        self.quote = dict(t="2026-01-05T15:10:19.99Z", bp=99.98, ap=100.02)

    def fetch(self, url):
        self.assertTrue(url.startswith(market.DATA + "/v2/stocks/quotes?"))
        q = parse_qs(urlsplit(url).query)
        self.assertEqual(["desc"], q["sort"])
        self.assertEqual(["XLE"], q["symbols"])
        self.assertLess(market.instant(q["end"][0]), market.instant(self.order["submitted_at"]))
        return {"quotes": {"XLE": [self.quote]}}

    def measure(self):
        return market.execution_costs(self.fetch, self.data, "iex", "10")

    def test_partial_fills_use_vwap_and_half_round_trip_without_double_charging_spread(self):
        r = self.measure()
        self.assertEqual("complete", r["status"])
        self.assertEqual(2, r["fill_count"])
        row, = r["orders"]
        self.assertAlmostEqual(4, row["spread_bps"])
        self.assertAlmostEqual(100.06, row["fill_vwap"])
        self.assertAlmostEqual(.18, row["price_cost_usd"])
        self.assertAlmostEqual(.15, row["model_usd"])
        self.assertAlmostEqual(.03, row["excess_usd"])
        self.assertAlmostEqual(1, r["by_reference"]["buy/market/pre_submission_midpoint"]["excess_bps"])

    def test_sell_improvement_is_negative(self):
        for item in [self.order, *self.fills]:
            item["side"] = "sell"
        self.assertAlmostEqual(-6, self.measure()["by_reference"]["sell/market/pre_submission_midpoint"]["weighted_bps"])

    def test_missing_stale_crossed_and_future_quotes_never_imply_zero_cost(self):
        for quote in [{}, dict(self.quote, bp=101), dict(self.quote, t="2026-01-05T15:10:14Z"),
                      dict(self.quote, t=self.order["submitted_at"]), dict(self.quote, ap="NaN")]:
            self.quote = quote
            self.assertEqual("unavailable", self.measure()["status"])
            self.assertFalse(self.measure()["by_reference"])

    def test_incomplete_order_and_fill_sources(self):
        self.data["activities_complete"] = False
        self.assertEqual("incomplete_sources", self.measure()["status"])
        self.data["activities_complete"] = True
        self.data["session_orders"]["status"] = "truncated"
        self.assertEqual("incomplete_sources", self.measure()["status"])

    def test_mismatch_duplicates_and_resting_orders(self):
        for k, v in [("filled_qty", "4"), ("filled_avg_price", "100"), ("symbol", "SPY"),
                     ("type", "stop"), ("id", "other"), ("side", "sell")]:
            original = self.order[k]
            self.order[k] = v
            self.assertEqual("unavailable", self.measure()["status"])
            self.order[k] = original
        self.fills.append(self.fills[0])
        self.assertEqual("invalid_fill_identity", self.measure()["status"])

    def test_limit_entry_and_resting_exit_benchmarks_are_separate(self):
        self.order["type"] = "limit"
        self.assertIn("buy/limit/pre_submission_midpoint", self.measure()["by_reference"])
        for item in [self.order, *self.fills]:
            item["side"] = "sell"
        for kind, price in [("limit", 100), ("stop", 101)]:
            self.order.update(type=kind)
            self.order[kind + "_price"] = price
            r = market.execution_costs(None, self.data, "iex", 10)
            self.assertEqual("complete", r["status"])
            self.assertIn(f"sell/{kind}/{kind}_price", r["by_reference"])
            self.assertAlmostEqual(3*(price-100.06), r["orders"][0]["price_cost_usd"])

    def test_missing_activity_is_distinct_from_an_empty_session(self):
        self.fills.clear()
        self.assertEqual("unavailable", self.measure()["status"])
        self.order["filled_qty"] = "0"
        self.assertEqual("no_fills", self.measure()["status"])

    def test_no_quote_or_failure_does_not_invent_a_cost(self):
        def unavailable(url):
            raise TimeoutError()
        self.assertEqual("unavailable", market.execution_costs(unavailable, self.data, "sip", 10)["status"])
        self.assertEqual("invalid_model", market.execution_costs(self.fetch, self.data, "iex", "NaN")["status"])

    def test_weighting_and_incomplete_coverage(self):
        other = dict(self.order, id="second", filled_qty="1", filled_avg_price="99.98")
        self.data["session_orders"]["value"].append(other)
        self.assertEqual("partial", self.measure()["status"])
        self.fills.append(dict(self.fills[0], id="three", order_id="second", price="99.98"))
        result = self.measure()
        self.assertEqual("complete", result["status"])
        self.assertAlmostEqual(4, result["by_reference"]["buy/market/pre_submission_midpoint"]["weighted_bps"])
