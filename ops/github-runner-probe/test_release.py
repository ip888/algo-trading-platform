import unittest
from unittest.mock import patch
import probe
import release


class ReleaseGatesTest(unittest.TestCase):
    def test_oci_index_resolves_only_the_tested_linux_amd64_image(self):
        index='registry.fly.io/'+probe.APP+'@sha256:'+'a'*64
        actual='sha256:'+'b'*64
        manifest={'schemaVersion':2,'mediaType':'application/vnd.oci.image.index.v1+json','manifests':[
            {'platform':{'os':'linux','architecture':'amd64'},'digest':actual},
            {'platform':{'os':'unknown','architecture':'unknown'},'digest':'sha256:'+'c'*64}]}
        self.assertEqual(actual,release.resolve_image_digest(index,manifest))
        manifest['manifests'][0]['platform']['architecture']='arm64'
        with self.assertRaises(RuntimeError):release.resolve_image_digest(index,manifest)

    def test_duplicate_platform_and_malformed_digest_are_rejected(self):
        ref='registry.fly.io/'+probe.APP+'@sha256:'+'a'*64
        entry={'platform':{'os':'linux','architecture':'amd64'},'digest':'sha256:'+'b'*64}
        for entries in ([entry,entry],[dict(entry,digest='not-a-digest')]):
            with self.subTest(entries=entries),self.assertRaises(RuntimeError):
                release.resolve_image_digest(ref,{'schemaVersion':2,
                    'mediaType':'application/vnd.oci.image.index.v1+json','manifests':entries})

    def test_single_platform_manifest_keeps_its_original_digest(self):
        ref='registry.fly.io/'+probe.APP+'@sha256:'+'a'*64
        self.assertEqual('sha256:'+'a'*64,release.resolve_image_digest(ref,{
            'schemaVersion':2,'mediaType':'application/vnd.oci.image.manifest.v1+json'}))

    def test_other_registries_and_unknown_manifest_formats_are_rejected(self):
        for ref,manifest in (('docker.io/library/test@sha256:'+'a'*64,{}),
                            ('registry.fly.io/'+probe.APP+'@sha256:'+'a'*64,{'schemaVersion':2,'mediaType':'unknown'})):
            with self.subTest(ref=ref),self.assertRaises(RuntimeError):release.resolve_image_digest(ref,manifest)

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

    @patch.dict("os.environ", {"GITHUB_SHA": "a" * 40})
    def test_exposure_or_unavailable_broker_blocks_maintenance(self):
        healthy = dict.fromkeys(("db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
                                 "alpaca_live_read_access", "positions_response_valid",
                                 "orders_response_complete", "bot_health_endpoint_ok", "account_flat"), True)
        for field in ("account_flat", "alpaca_live_read_access", "orders_response_complete"):
            with self.subTest(field=field), patch.object(release, "credentials", return_value=("test", [self.machine()])), \
                    patch.object(release, "execute", return_value={**healthy, field: False}) as execute, \
                    patch.object(release, "maintenance_source") as maintenance:
                with self.assertRaisesRegex(RuntimeError, "Release health gate failed"):
                    release.prepare()
                execute.assert_called_once()
                maintenance.assert_not_called()

    @patch.dict("os.environ", {"GITHUB_SHA": "a" * 40})
    def test_open_or_unknown_alpaca_session_blocks_before_maintenance(self):
        healthy = dict.fromkeys(("db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
                                 "alpaca_live_read_access", "positions_response_valid",
                                 "orders_response_complete", "bot_health_endpoint_ok", "account_flat"), True)
        for market_open in (True, None, "false", 0):
            with self.subTest(market_open=market_open), \
                    patch.object(release, "credentials", return_value=("test", [self.machine()])), \
                    patch.object(release, "execute", return_value={**healthy, "alpaca_market_open": market_open}) as execute, \
                    patch.object(release, "maintenance_source") as maintenance:
                with self.assertRaisesRegex(RuntimeError, "regular stock session is closed"):
                    release.prepare()
                execute.assert_called_once()
                maintenance.assert_not_called()

    @patch.dict("os.environ", {"GITHUB_SHA": "a" * 40})
    def test_exposure_during_drain_blocks_backup(self):
        healthy = dict.fromkeys(("db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
                                 "alpaca_live_read_access", "positions_response_valid",
                                 "orders_response_complete", "bot_health_endpoint_ok", "account_flat"), True)
        healthy["alpaca_market_open"] = False
        drained = {"entries_drained": True, "maintenance_id": "a" * 40 + "-" + "b" * 16}
        with patch.object(release, "credentials", return_value=("test", [self.machine()])), \
                patch.object(release, "execute", side_effect=[healthy, drained, {**healthy, "account_flat": False}]) as execute:
            with self.assertRaisesRegex(RuntimeError, "Release health gate failed"):
                release.prepare()
            self.assertEqual(3, execute.call_count)
            first, maintenance, second = [call.args[2] for call in execute.call_args_list]
            self.assertEqual(first, second)
            self.assertNotEqual(first, maintenance)

    def test_verify_requires_three_distinct_completed_cycles_before_unlock(self):
        sha = "a" * 40
        digest = "sha256:" + "b" * 64
        machine = self.machine()
        machine["image_ref"] = {"digest": digest}
        machine["config"]["restart"] = {"policy": "always"}
        state = {"machine": machine["id"], "volume": "test-volume", "sha": sha,
                 "deployment_id": sha + "-" + "0" * 16}
        healthy = dict.fromkeys(("db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
                                 "alpaca_live_read_access", "positions_response_valid",
                                 "orders_response_complete", "bot_health_endpoint_ok", "account_flat",
                                 "admin_token_configured", "maintenance_active"), True)
        clock = [0]
        completed_at = [0, 10, 10, 10, 50, 65]
        sampled = []
        def read_probe(token, current_machine, source):
            if source == "unlock":
                self.assertEqual(len(completed_at), len(sampled))
                return {"maintenance_released": True}
            heartbeat = completed_at[len(sampled)]
            sampled.append(heartbeat)
            return {**healthy, "profile_cycle_age_seconds": clock[0] - heartbeat}
        def sleep(seconds):
            clock[0] += seconds
        with patch.object(release, "STATE") as saved, \
                patch.dict("os.environ", {"GITHUB_SHA": sha, "EXPECTED_IMAGE": "test@" + digest,
                                          "EXPECTED_MACHINE_DIGEST": digest}), \
                patch.object(release, "credentials", return_value=("test", [machine])), \
                patch.object(release, "execute", side_effect=read_probe), \
                patch.object(release, "maintenance_source", return_value="unlock") as unlock, \
                patch.object(release.time, "monotonic", side_effect=lambda: clock[0]), \
                patch.object(release.time, "sleep", side_effect=sleep):
            saved.read_text.return_value = release.json.dumps(state)
            release.verify()
            unlock.assert_called_once_with("complete", state["deployment_id"])

    def test_missing_completion_nonzero_exit_and_signal_are_rejected(self):
        for reply in ({"stdout": "{}"}, {"stdout": '{"completed":true}', "exit_code": 1},
                      {"stdout": '{"completed":true}', "exit_signal": 9}, {"stdout": "not json"}):
            with self.subTest(reply=reply), patch.object(probe, "http", return_value=(200, reply)), self.assertRaises(RuntimeError):
                release.execute("dummy-token", self.machine(), "print('test')")
