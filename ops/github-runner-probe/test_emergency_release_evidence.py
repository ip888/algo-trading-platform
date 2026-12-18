import copy
import datetime as dt
import unittest

from emergency_release_evidence import assess

NOW = dt.datetime(2026, 12, 17, 15, 0, tzinfo=dt.timezone.utc)


def sample():
    return {
        "schema_version": 1, "broker": "alpaca", "mode": "read_only", "completed": True,
        "observed_at": "2026-12-17T14:59:30Z", "capture_finished_at": "2026-12-17T14:59:55Z",
        "clock": {"status": "ok", "value": {"is_open": True, "timestamp": "2026-12-17T09:59:31-05:00"}},
        "session": {"open": "2026-12-17T14:30:00Z", "close": "2026-12-17T21:00:00Z"},
        "status": {k: True for k in ("clock_consistent", "app_healthy", "account_active",
                  "maintenance_active", "entries_paused", "orders_complete", "activities_complete",
                  "protection_observed")},
        "positions": {"status": "ok", "value": [{"symbol": "PRIVATE", "qty": "2"}]},
        "orders": {"status": "ok", "value": [{"id": "PRIVATE", "side": "sell"}]},
        "position_reconciliation": {"status": "matched"},
        "database": {"status": "ok", "integrity_ok": True,
                     "broker_entry_intents": [], "broker_exit_intents": []},
    }


class EmergencyEvidenceTest(unittest.TestCase):
    def test_favorable_public_status_never_authorizes_restart(self):
        result = assess(sample(), NOW)
        self.assertTrue(result["snapshot_fresh"])
        self.assertTrue(result["clock_consistent"])
        self.assertTrue(result["market_open"])
        self.assertFalse(result["positions_clear"])
        self.assertFalse(result["orders_clear"])
        self.assertTrue(result["protection_observed"])
        for key in ("linked_broker_protection_verified", "old_process_write_barrier_verified",
                    "urgent_incidents_clear", "protected_amendments_clear", "restart_risk_recovery_verified"):
            self.assertIsNone(result[key])
        self.assertFalse(result["release_authorized"])
        self.assertNotIn("PRIVATE", str(result))
        self.assertTrue(all(type(v) is bool or v is None for v in result.values()))

    def test_stale_future_naive_and_long_capture_rejected(self):
        for start, end in [
            ("2026-12-17T14:55:00Z", "2026-12-17T14:55:30Z"),
            ("2026-12-17T15:00:01Z", "2026-12-17T15:00:04Z"),
            ("2026-12-17T14:59:30", "2026-12-17T14:59:55Z"),
            ("2026-12-17T14:58:30Z", "2026-12-17T14:59:59Z"),
            ("2026-12-17T14:59:50Z", "2026-12-17T14:59:40Z"),
        ]:
            with self.subTest(start=start, end=end):
                data = sample()
                data.update(observed_at=start, capture_finished_at=end)
                result = assess(data, NOW)
                self.assertFalse(result["snapshot_fresh"])
                self.assertFalse(result["release_authorized"])

    def test_truncated_orders_and_missing_journals_unknown(self):
        data = sample()
        data["status"]["orders_complete"] = False
        del data["database"]["broker_exit_intents"]
        data["database"]["broker_entry_intents"] = [{"state": "ACKNOWLEDGED"}]
        result = assess(data, NOW)
        self.assertIsNone(result["orders_clear"])
        self.assertIsNone(result["exit_journal_empty"])
        self.assertFalse(result["entry_journal_empty"])
        self.assertFalse(result["release_authorized"])

    def test_strict_bool_and_clock_boundary(self):
        data = sample()
        data["status"]["protection_observed"] = "true"
        data["clock"]["value"]["is_open"] = False
        result = assess(data, NOW)
        self.assertIsNone(result["protection_observed"])
        self.assertFalse(result["clock_consistent"])
        self.assertIsNone(result["market_open"])
        self.assertFalse(result["release_authorized"])

    def test_forged_extra_attestations_do_not_enable_release(self):
        data = sample()
        data.update(old_process_write_barrier_verified=True, linked_broker_protection_verified=True,
                    urgent_incidents_clear=True, protected_amendments_clear=True,
                    restart_risk_recovery_verified=True)
        result = assess(data, NOW)
        self.assertIsNone(result["old_process_write_barrier_verified"])
        self.assertFalse(result["release_authorized"])

    def test_flat_still_not_deployment_authorization(self):
        data = sample()
        data["positions"]["value"] = []
        data["orders"]["value"] = []
        result = assess(data, NOW)
        self.assertTrue(result["positions_clear"])
        self.assertTrue(result["orders_clear"])
        self.assertFalse(result["release_authorized"])


if __name__ == "__main__":
    unittest.main()
