import unittest
from unittest.mock import patch
import probe
import release


class ReleaseGatesTest(unittest.TestCase):
    def test_initial_healthy_registration_is_not_a_completed_trading_cycle(self):
        for age in (None,40,-1,float('nan'),'0'):
            with self.subTest(age=age), self.assertRaises(RuntimeError):
                release.require_cycle_progress({'profile_cycle_age_seconds':age},40)
        release.require_cycle_progress({'profile_cycle_age_seconds':3},40)

    def machine(self):
        return {"id": "test-machine", "state": "started", "config": {
            "mounts": [{"path": "/data", "volume": "test-volume"}]}}

    def test_no_second_machine_or_ephemeral_database_is_permitted(self):
        machine = self.machine()
        self.assertEqual("test-volume", release.select_machine([machine])[1])
        for inventory in ([], None, [machine, machine], [{"id": "stopped", "state": "stopped"}],
                          [{"id": "ephemeral", "state": "started", "config": {}}]):
            with self.subTest(inventory=inventory), self.assertRaises(RuntimeError):
                release.select_machine(inventory)

    def test_live_exposure_blocks_predeploy_without_any_order_request(self):
        result = dict.fromkeys(["db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
            "alpaca_live_read_access", "positions_response_valid", "orders_response_complete",
            "bot_health_endpoint_ok"], True)
        with self.assertRaises(RuntimeError):
            release.require_health(result, flat=True)
        result["account_flat"] = True
        release.require_health(result, flat=True)
        result["db_integrity_ok"] = False
        with self.assertRaises(RuntimeError):
            release.require_health(result, flat=True)

    def test_missing_completion_nonzero_exit_and_signal_are_rejected(self):
        for reply in ({"stdout": "{}"}, {"stdout": '{"completed":true}', "exit_code": 1},
                      {"stdout": '{"completed":true}', "exit_signal": 9}, {"stdout": "not json"}):
            with self.subTest(reply=reply), patch.object(probe, "http", return_value=(200, reply)), self.assertRaises(RuntimeError):
                release.execute("dummy-token", self.machine(), "print('test')")
