import contextlib
import io
import json
from pathlib import Path
import runpy
import sqlite3
import tempfile
import unittest
from unittest.mock import patch
import probe
import release


class ReleaseGatesTest(unittest.TestCase):
    def test_cycle_contract_supports_both_binaries_and_rejects_early_beat(self):
        import ast
        import re
        module = ast.parse(Path(release.__file__).with_name("maintenance.py").read_text())
        fn = next(node for node in module.body if isinstance(node, ast.FunctionDef)
                  and node.name == "heartbeat_after_cycle")
        ns = {"re": re}
        exec(compile(ast.Module(body=[fn], type_ignores=[]), "maintenance.py", "exec"), ns)
        check = ns["heartbeat_after_cycle"]
        direct = "public void run(); runTradingCycle: TradingBot.beat:"
        wrapped = ("public void run(); runObservedCycleWithMutationScope: TradingBot.beat:"
                   "\n  void runObservedCycleWithMutationScope(ObservedCycle);"
                   " beginMutationScope: ProfileManager$ObservedCycle.run: recordCycle:")
        self.assertTrue(check(direct))
        self.assertTrue(check(wrapped))
        for invalid in ("", "public void run(); TradingBot.beat: runTradingCycle:",
                        wrapped.replace("ObservedCycle.run:", ""), wrapped.replace("recordCycle:", ""),
                        wrapped.replace("TradingBot.beat:", ""), wrapped.replace("beginMutationScope:", "")):
            self.assertFalse(check(invalid))

    @patch("release.intraday_hotfix", return_value=True)
    def test_recovery_unlocks_on_first_fresh_reconciled_cycle(self, mode):
        self.check_verify_cycle_gate(recovery=True)
        self.check_verify_cycle_gate(recovery=True, intent_failure={"db_open_trades_clear": False},
                                     error="open lots")

    @patch("release.closed_market_recovery", return_value=True)
    def test_closed_market_recovery_requires_three_distinct_cycles(self, mode):
        self.check_verify_cycle_gate(closed_recovery=True)
        self.check_verify_cycle_gate(closed_recovery=True,
                                     intent_failure={"db_intents_terminal": False},
                                     error="terminal intent linkage")

    def test_retired_history_is_read_only_and_disjoint(self):
        source = Path(release.__file__).with_name("production_readonly.py").read_text()
        allowed = ("", "UPDATE trades SET id=8",
                   "INSERT INTO trades VALUES(8,' Tradier ','NEW','OPEN',NULL,NULL)")
        for edit in (*allowed, "UPDATE trades SET broker='alpaca'", "UPDATE trades SET broker=NULL",
                     "UPDATE trades SET broker='other'", "UPDATE trades SET broker=''",
                     "INSERT INTO trades VALUES(8,'alpaca','NEW','OPEN',NULL,NULL)",
                     "INSERT INTO trades VALUES(8,'alpaca','NEW',NULL,NULL,NULL)",
                     "UPDATE trades SET entry_client_order_id='match'; INSERT INTO broker_entry_intents(client_order_id) VALUES('match')",
                     "INSERT INTO broker_exit_intents(trade_id) VALUES(7)",
                     "INSERT INTO protected_exit_amendments VALUES(7)"):
            with self.subTest(edit=edit):
                db = sqlite3.connect(":memory:")
                db.executescript("""
                    CREATE TABLE trades(id,broker,symbol,status,entry_client_order_id,quantity);
                    CREATE TABLE broker_entry_intents(broker,symbol,state,client_order_id,intended_qty);
                    CREATE TABLE broker_exit_intents(broker,symbol,state,client_order_id,trade_id);
                    CREATE TABLE urgent_exit_incidents(broker,symbol);
                    CREATE TABLE protected_exit_amendments(lot_id);
                    INSERT INTO trades VALUES(7,'tradier','OLD','OPEN',NULL,NULL);
                """ + edit)
                output = io.StringIO()
                with patch.object(sqlite3, "connect", return_value=db), patch(
                        "urllib.request.urlopen", side_effect=OSError), patch.object(
                        Path, "read_bytes", side_effect=OSError), contextlib.redirect_stdout(output):
                    exec(source, {})
                data = json.loads(output.getvalue())
                self.assertIs(data["db_open_trades_clear"], False)
                self.assertIs(data["db_only_retired_open_rows"], edit in allowed)
                sample = self.wait_sample(**{k:v for k,v in data.items() if k.startswith("db_")})
                with patch.object(release, "intraday_hotfix", return_value=True):
                    if edit not in allowed:
                        with self.assertRaises(release.ReleaseGateError):
                            release.require_prepare_state(sample)
                    else:
                        release.require_prepare_state(sample)

    def test_recovery_keeps_pending_work_paused(self):
        sample = self.wait_sample(db_recovery_readable=True, db_intents_terminal=False,
                                  db_broker_intents_clear=False, alpaca_market_open=True)
        with patch.object(release, "intraday_hotfix", return_value=True):
            for field in ("db_open_trades_clear", "db_exit_obligations_clear", "db_intents_terminal"):
                pending = {**sample, "db_intents_terminal": True, field: False}
                release.require_prepare_state(pending, handoff=True)
                with self.assertRaises(release.ReleaseGateError):
                    release.require_prepare_state(pending)
            release.require_prepare_state({**sample, "db_intents_terminal": True})
            for value in (False, None, 1):
                incomplete = {**sample, "db_recovery_readable": value, "db_intents_terminal": True}
                release.require_prepare_state(incomplete, handoff=True)
                with self.assertRaisesRegex(release.ReleaseGateError, "linkage query|lot identities"):
                    release.require_prepare_state(incomplete)
            for field in ("account_flat", "db_integrity_ok", "alpaca_clock_fresh"):
                for bad in (None, False, 1):
                    with self.assertRaises(release.ReleaseGateError):
                        release.require_prepare_state({**sample, field: bad}, handoff=True)
            for key in ("db_broker_intents_clear", "db_exit_obligations_clear", "db_open_trades_clear"):
                with self.assertRaises(release.ReleaseGateError):
                    release.require_prepare_state({**sample, key: None}, handoff=True)
        with self.assertRaises(release.ReleaseGateError):
            release.require_prepare_state(sample, handoff=True)

    def test_sqlite_recovery_links_survive_restart(self):
        for edit, readable, terminal in (
                ("", True, True),
                ("UPDATE trades SET status='OPEN'", True, False),
                ("UPDATE trades SET entry_client_order_id='other'", True, False),
                ("UPDATE broker_exit_intents SET trade_id=2", True, False),
                ("UPDATE broker_entry_intents SET intended_qty=2", True, False),
                ("UPDATE broker_entry_intents SET broker='ALPACA'", True, False),
                ("UPDATE broker_entry_intents SET broker='other'", False, False),
                ("UPDATE trades SET broker='ALPACA'; UPDATE broker_entry_intents SET broker='ALPACA';"
                 "UPDATE broker_exit_intents SET broker='ALPACA'", True, True),
                ("INSERT INTO trades SELECT * FROM trades", True, False),
                ("UPDATE broker_entry_intents SET state='SUBMITTING'", True, False),
                ("UPDATE broker_exit_intents SET state='SUBMITTING'", True, False),
                ("UPDATE broker_entry_intents SET state=NULL", True, False),
                ("UPDATE broker_exit_intents SET state='UNKNOWN'", True, False),
                ("UPDATE broker_exit_intents SET client_order_id=''", False, False),
                ("UPDATE trades SET status=NULL", False, False),
                ("DROP TABLE broker_entry_intents", None, None)):
            with self.subTest(edit=edit):
                db = sqlite3.connect(":memory:")
                db.executescript("""
                    CREATE TABLE trades(id, broker, symbol, status, quantity, entry_client_order_id);
                    CREATE TABLE broker_entry_intents(broker,symbol,state,client_order_id,intended_qty);
                    CREATE TABLE broker_exit_intents(broker,symbol,state,client_order_id,trade_id);
                    CREATE TABLE urgent_exit_incidents(broker,symbol);
                    CREATE TABLE protected_exit_amendments(lot_id);
                    INSERT INTO trades VALUES(1,'alpaca','A','CLOSED',1,'e');
                    INSERT INTO broker_entry_intents VALUES('alpaca','A','ACKNOWLEDGED','e',1);
                    INSERT INTO broker_exit_intents VALUES('alpaca','A','CONSUMED','x',1);
                """ + edit)
                output = io.StringIO()
                with patch.object(sqlite3, "connect", return_value=db), patch(
                        "urllib.request.urlopen", side_effect=OSError), patch.object(
                        Path, "read_bytes", side_effect=OSError), contextlib.redirect_stdout(output):
                    runpy.run_path(str(Path(release.__file__).with_name("production_readonly.py")))
                result = json.loads(output.getvalue())
                self.assertIs(result["db_recovery_readable"], readable)
                self.assertIs(result["db_intents_terminal"], terminal)
                self.assertIsNot(result["db_broker_intents_clear"], True)

    def test_hotfix_is_bound_to_exact_main_push_and_only_relaxes_session(self):
        sha = "a" * 40
        ref = "refs/heads/main"
        event = dict(ref=ref, after=sha, head_commit=dict(id=sha, message="[intraday-hotfix] restore"))
        with tempfile.TemporaryDirectory() as root, patch.dict("os.environ", {
                "GITHUB_JOB": "production-deploy", "GITHUB_EVENT_NAME": "push",
                "GITHUB_SHA": sha, "GITHUB_REF": ref, "GITHUB_EVENT_PATH": root + "/event"}):
            path = Path(root) / "event"
            self.assertFalse(release.intraday_hotfix())
            for bad in ({}, {"after": "b"*40}, {"ref": "refs/heads/dev"},
                        {"head_commit": dict(id=sha, message="normal")}):
                path.write_text(json.dumps({**event, **bad} if bad else {}))
                self.assertFalse(release.intraday_hotfix())
            path.write_text(json.dumps(event))
            self.assertFalse(release.intraday_hotfix(recovery=True))
            event["head_commit"]["message"] = "[intraday-hotfix] [sqlite-recovery] recover"
            path.write_text(json.dumps(event))
            self.assertTrue(release.intraday_hotfix(recovery=True))
            path.write_text(json.dumps({**event, "head_commit": dict(id=sha, message="[intraday-hotfix] restore")}))
            good = self.wait_sample(alpaca_market_open=True)
            release.require_prepare_state(good)
            for key in good:
                for value in (None, 1, "true", False):
                    if key == "alpaca_market_open" and value is False:
                        continue
                    with self.subTest(key=key, value=value), self.assertRaises(release.ReleaseGateError):
                        release.require_prepare_state({**good, key: value})
            with patch.dict("os.environ", {"GITHUB_EVENT_NAME": "pull_request"}):
                self.assertFalse(release.intraday_hotfix())

    def test_closed_market_recovery_requires_terminal_state_and_closed_market_before_and_after(self):
        sha = "a" * 40
        ref = "refs/heads/main"
        event = dict(ref=ref, after=sha, head_commit=dict(
            id=sha, message="[closed-market-recovery] weekend rollout"))
        with tempfile.TemporaryDirectory() as root, patch.dict("os.environ", {
                "GITHUB_JOB": "production-deploy", "GITHUB_EVENT_NAME": "push",
                "GITHUB_SHA": sha, "GITHUB_REF": ref, "GITHUB_EVENT_PATH": root + "/event"}):
            path = Path(root) / "event"
            path.write_text(json.dumps(event))
            self.assertTrue(release.closed_market_recovery())
            self.assertFalse(release.intraday_hotfix())
            self.assertFalse(release.intraday_hotfix(recovery=True))
            good = self.wait_sample(db_broker_intents_clear=False,
                                    db_open_trades_clear=False,
                                    db_only_retired_open_rows=True,
                                    db_recovery_readable=True, db_intents_terminal=True)
            for handoff in (True, False):
                release.require_prepare_state(good, handoff=handoff)
                for key in ("db_only_retired_open_rows", "db_recovery_readable", "db_intents_terminal",
                            "db_exit_obligations_clear", "account_flat", "db_integrity_ok",
                            "alpaca_clock_fresh", "orders_response_complete"):
                    for bad in (None, False, 1):
                        with self.subTest(handoff=handoff, key=key, bad=bad):
                            with self.assertRaises(release.ReleaseGateError):
                                release.require_prepare_state({**good, key: bad}, handoff=handoff)
                for market in (None, True, 0, "false"):
                    with self.assertRaises(release.ReleaseGateError):
                        release.require_prepare_state({**good, "alpaca_market_open": market}, handoff=handoff)
            path.write_text(json.dumps({**event, "after": "b"*40}))
            self.assertFalse(release.closed_market_recovery())
            with self.assertRaises(release.ReleaseGateError):
                release.require_prepare_state(good, handoff=True)

    @patch("release.intraday_hotfix", side_effect=lambda recovery=False: not recovery)
    @patch("release.time.sleep")
    def test_hotfix_waits_only_for_known_transient_journal(self, sleep, mode):
        good = self.wait_sample(alpaca_market_open=True, session_start_verified=True)
        pending = {**good, "db_broker_intents_clear": False}
        with patch.object(release, "credentials", return_value=("t", [self.machine()])), patch.object(
                release, "execute", side_effect=[pending, good]) as run:
            release.await_preflight("t", [self.machine()], "readonly")
            self.assertEqual(run.call_count, 2)
        for value, count, label in ((None, 1, "unknown"), (False, 5, "nonempty")):
            with patch.object(release, "credentials", return_value=("t", [self.machine()])), patch.object(
                    release, "execute", return_value={**good, "db_broker_intents_clear": value}) as run:
                with self.assertRaisesRegex(release.ReleaseGateError, label):
                    release.await_preflight("t", [self.machine()], "readonly")
                self.assertEqual(run.call_count, count)

    @patch("release.time.sleep")
    def test_stopped_machine_is_never_started_by_preflight(self, sleep):
        machine = dict(self.machine(), state="stopped")
        with patch.object(release, "credentials", return_value=("t", [machine])), patch.object(release, "execute") as run:
            with self.assertRaisesRegex(release.ReleaseGateError, "did not return"):
                release.await_preflight("t", [machine], "readonly")
            run.assert_not_called()
            self.assertEqual(sleep.call_count, 4)

    def test_late_result_and_open_market_never_pass(self):
        with patch.object(release.time, "monotonic", side_effect=[0, 1, 121]), patch.object(
                release, "execute", return_value=self.wait_sample()):
            with self.assertRaisesRegex(release.ReleaseGateError, "deadline"):
                release.await_preflight("t", [self.machine()], "readonly")
        with patch.object(release.time, "sleep") as sleep, patch.object(
                release, "execute", return_value=self.wait_sample(alpaca_market_open=True, account_flat=False)):
            with self.assertRaises(release.ReleaseGateError):
                release.await_preflight("t", [self.machine()], "readonly")
            sleep.assert_not_called()

    def wait_sample(self, **changes):
        good = dict.fromkeys(("db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
                              "alpaca_live_read_access", "positions_response_valid", "orders_response_complete",
                              "bot_health_endpoint_ok", "account_flat", "db_exit_obligations_clear",
                              "db_broker_intents_clear", "db_open_trades_clear", "alpaca_clock_fresh",
                              "admin_token_configured"), True)
        return {**good, "alpaca_market_open": False, **changes}

    @patch("release.time.sleep")
    def test_wait_rechecks_fresh_state_before_acceptance(self, sleep):
        machine = self.machine()
        with patch.object(release, "credentials", return_value=("new", [machine])), patch.object(
                release, "execute", side_effect=[self.wait_sample(account_flat=False), self.wait_sample()]) as run:
            actual = release.await_preflight("old", [dict(machine, state="stopped")], "readonly")
            self.assertEqual(actual, ("new", machine, "test-volume"))
            self.assertEqual(run.call_count, 2)
            self.assertEqual(sleep.call_count, 2)
            for call in run.call_args_list:
                self.assertEqual(call.args, ("new", machine, "readonly"))

    @patch("release.time.sleep")
    def test_wait_cannot_bypass_preflight(self, sleep):
        machine = self.machine()
        for field in ("db_broker_intents_clear", "db_open_trades_clear", "db_exit_obligations_clear",
                      "alpaca_market_open", "alpaca_clock_fresh", "account_flat", "db_integrity_ok"):
            with self.subTest(field=field), patch.object(release, "credentials", return_value=("t", [machine])), patch.object(
                    release, "execute", side_effect=[self.wait_sample(account_flat=False), self.wait_sample(**{field:None})]):
                with self.assertRaises(release.ReleaseGateError):
                    release.await_preflight("t", [machine], "readonly")

    @patch("release.time.sleep")
    def test_wait_rejects_changed_identity_and_volume(self, sleep):
        machine = self.machine()
        for replacement in (dict(machine, id="other"), dict(machine, config={"mounts":[{"path":"/data","volume":"other"}]})):
            with patch.object(release, "credentials", return_value=("t", [replacement])), patch.object(release,"execute") as run:
                with self.assertRaisesRegex(release.ReleaseGateError, "changed"):
                    release.await_preflight("t", [dict(machine,state="starting")], "readonly")
                run.assert_not_called()

    @patch("release.time.sleep")
    def test_wait_is_bounded_and_never_enters_maintenance_on_exposure(self, sleep):
        machine = self.machine()
        with patch.dict("os.environ", {"GITHUB_SHA":"a"*40}), patch.object(release,"credentials",return_value=("t",[machine])), patch.object(
                release,"execute",return_value=self.wait_sample(account_flat=False)) as run, patch.object(release,"maintenance_source") as hold:
            with self.assertRaisesRegex(release.ReleaseGateError, "flat_precondition"):
                release.prepare()
            self.assertEqual(run.call_count,5)
            self.assertEqual(sleep.call_count,4)
            hold.assert_not_called()

    def test_health_gate_reports_only_fixed_labels_and_rejects_unknown(self):
        labels = dict(db_readonly_opened="sqlite_read", db_integrity_ok="sqlite_integrity",
                      db_trade_table_present="sqlite_schema", bot_health_endpoint_ok="application_health",
                      alpaca_live_read_access="live_read", positions_response_valid="positions_response",
                      orders_response_complete="orders_response", account_flat="flat_precondition")
        good = dict.fromkeys(labels, True)
        release.require_health(good, flat=True)
        for key, label in labels.items():
            for bad in (False, None, 1, "sensitive", [], {}):
                with self.subTest(key=key, bad=bad), self.assertRaises(release.ReleaseGateError) as caught:
                    release.require_health({**good, key: bad}, flat=True)
                self.assertEqual(str(caught.exception), "Release health gate failed: " + label)
            with self.assertRaises(release.ReleaseGateError):
                release.require_health({k:v for k,v in good.items() if k != key}, flat=True)
        release.require_health({**good, "account_flat": False}, flat=False)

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
                                 "orders_response_complete", "bot_health_endpoint_ok", "account_flat", "db_exit_obligations_clear", "db_broker_intents_clear", "db_open_trades_clear"), True)
        for field in ("account_flat", "alpaca_live_read_access", "orders_response_complete"):
            with self.subTest(field=field), patch.object(release, "credentials", return_value=("test", [self.machine()])), \
                    patch.object(release, "execute", return_value={**healthy, field: False}) as execute, \
                    patch.object(release, "maintenance_source") as maintenance:
                with self.assertRaisesRegex(RuntimeError, "Release health gate failed"):
                    release.prepare()
                execute.assert_called_once()
                maintenance.assert_not_called()

    @patch.dict("os.environ", {"GITHUB_SHA": "a" * 40, "GITHUB_JOB": "production-deploy",
                               "GITHUB_REF": "refs/heads/main", "GITHUB_EVENT_NAME": "push"})
    def test_unresolved_or_unknown_intent_state_blocks_maintenance_on_flat_account(self):
        healthy = dict.fromkeys(("db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
                                 "alpaca_live_read_access", "positions_response_valid",
                                 "orders_response_complete", "bot_health_endpoint_ok", "account_flat"), True)
        for intent_state in (False, None, "true"):
            with self.subTest(intent_state=intent_state), \
                    patch.object(release, "credentials", return_value=("test", [self.machine()])), \
                    patch.object(release, "execute", return_value={
                        **healthy, "alpaca_market_open": False, "db_broker_intents_clear": intent_state
                    }) as execute, patch.object(release, "maintenance_source") as maintenance, \
                    patch.object(release, "check_archive") as archive:
                with self.assertRaisesRegex(RuntimeError, "verified empty SQLite broker intent journals"):
                    release.prepare()
                execute.assert_called_once()
                maintenance.assert_not_called()
                archive.assert_not_called()

    def test_readonly_probe_checks_both_intent_journals_and_handles_older_schema(self):
        script = Path(release.__file__).with_name("production_readonly.py")
        for table_with_intent, expected in ((None, True), ("broker_entry_intents", False),
                                            ("broker_exit_intents", False), ("missing", None)):
            with self.subTest(table=table_with_intent):
                db = sqlite3.connect(":memory:")
                db.execute("CREATE TABLE trades (id INTEGER)")
                db.execute("CREATE TABLE broker_entry_intents (id INTEGER)")
                if table_with_intent != "missing":
                    db.execute("CREATE TABLE broker_exit_intents (id INTEGER)")
                if table_with_intent == "broker_entry_intents":
                    db.execute("INSERT INTO broker_entry_intents VALUES (1)")
                if table_with_intent == "broker_exit_intents":
                    db.execute("INSERT INTO broker_exit_intents VALUES (1)")
                db.commit()
                output = io.StringIO()
                with patch.object(sqlite3, "connect", return_value=db), \
                        patch("urllib.request.urlopen", side_effect=OSError), \
                        patch.object(Path, "read_bytes", side_effect=OSError), contextlib.redirect_stdout(output):
                    runpy.run_path(str(script))
                result = json.loads(output.getvalue())
                self.assertIs(result["db_broker_intents_clear"], expected)
                self.assertIs(result["db_integrity_ok"], True)

    @patch.dict("os.environ", {"GITHUB_SHA": "a" * 40, "GITHUB_JOB": "production-deploy",
                               "GITHUB_REF": "refs/heads/main", "GITHUB_EVENT_NAME": "push"})
    def test_exit_obligation_gate_blocks_maintenance_and_archive_even_if_flat(self):
        healthy = dict.fromkeys(("db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
                                 "alpaca_live_read_access", "positions_response_valid",
                                 "orders_response_complete", "bot_health_endpoint_ok", "account_flat"), True)
        for broker_intents_clear in (True, False):
            for exit_state in (False, None, 1, "true", "missing"):
                result = {**healthy, "alpaca_market_open": False,
                          "db_broker_intents_clear": broker_intents_clear}
                if exit_state != "missing":
                    result["db_exit_obligations_clear"] = exit_state
                with self.subTest(broker_intents_clear=broker_intents_clear, exit_state=exit_state), \
                        patch.object(release, "credentials", return_value=("test", [self.machine()])), \
                        patch.object(release, "execute", return_value=result) as execute, \
                        patch.object(release, "maintenance_source") as maintenance, \
                        patch.object(release, "check_archive") as archive:
                    error = ("reconciled urgent exits and protected amendments" if broker_intents_clear
                             else "verified empty SQLite broker intent journals")
                    with self.assertRaisesRegex(RuntimeError, error):
                        release.prepare()
                    execute.assert_called_once()
                    maintenance.assert_not_called()
                    archive.assert_not_called()

    def test_flat_broker_is_not_proof_of_reconciled_local_inventory(self):
        script = Path(release.__file__).with_name("production_readonly.py")
        for case, expected in (("empty", True), ("CLOSED", True), ("CANCELLED", True),
                               ("OPEN", False), ("UNKNOWN", False), ("null", False), ("missing", None)):
            with self.subTest(case=case):
                db = sqlite3.connect(":memory:")
                db.execute("CREATE TABLE trades (id INTEGER" + ("" if case == "missing" else ", status TEXT") + ")")
                if case not in ("empty", "missing"):
                    db.execute("INSERT INTO trades VALUES (1, ?)", (None if case == "null" else case,))
                db.commit()
                output = io.StringIO()
                with patch.object(sqlite3, "connect", return_value=db), \
                        patch("urllib.request.urlopen", side_effect=OSError), \
                        patch.object(Path, "read_bytes", side_effect=OSError), contextlib.redirect_stdout(output):
                    runpy.run_path(str(script))
                self.assertIs(json.loads(output.getvalue())["db_open_trades_clear"], expected)
        healthy = dict.fromkeys(("db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
                                 "alpaca_live_read_access", "positions_response_valid",
                                 "orders_response_complete", "bot_health_endpoint_ok", "account_flat",
                                 "db_broker_intents_clear", "db_exit_obligations_clear"), True)
        for value in (False, None, 1, "true"):
            with self.subTest(value=value), self.assertRaisesRegex(RuntimeError, "no unreconciled or unknown SQLite trade status"):
                release.require_release_state({**healthy, "db_open_trades_clear": value})
        release.require_release_state({**healthy, "db_open_trades_clear": True})

    def test_readonly_probe_exit_obligations_fail_closed(self):
        script = Path(release.__file__).with_name("production_readonly.py")
        for case, expected in (("empty", True), ("closed", True), ("urgent", False),
                               ("open", False), ("orphan", False), ("null", False),
                               ("cancelled", False), ("missing-urgent", None),
                               ("missing-amendments", None), ("missing-status", None)):
            with self.subTest(case=case):
                db = sqlite3.connect(":memory:")
                db.execute("CREATE TABLE trades (id INTEGER" + ("" if case == "missing-status" else ", status TEXT") + ")")
                db.execute("CREATE TABLE broker_entry_intents (id INTEGER)")
                db.execute("CREATE TABLE broker_exit_intents (id INTEGER)")
                if case != "missing-urgent":
                    db.execute("CREATE TABLE urgent_exit_incidents (id INTEGER)")
                if case != "missing-amendments":
                    db.execute("CREATE TABLE protected_exit_amendments (lot_id INTEGER)")
                if case == "urgent":
                    db.execute("INSERT INTO urgent_exit_incidents VALUES (1)")
                if case in ("closed", "open", "null", "cancelled"):
                    db.execute("INSERT INTO trades VALUES (?, ?)", (1, None if case == "null" else case.upper()))
                if case in ("closed", "open", "orphan", "null", "cancelled"):
                    db.execute("INSERT INTO protected_exit_amendments VALUES (1)")
                db.commit()
                output = io.StringIO()
                with patch.object(sqlite3, "connect", return_value=db), \
                        patch("urllib.request.urlopen", side_effect=OSError), \
                        patch.object(Path, "read_bytes", side_effect=OSError), contextlib.redirect_stdout(output):
                    runpy.run_path(str(script))
                result = json.loads(output.getvalue())
                self.assertIs(result["db_exit_obligations_clear"], expected)
                self.assertIs(result["db_broker_intents_clear"], True)

    def test_readonly_probe_cannot_combine_incompatible_database_snapshots(self):
        # Before the interleaving: an OPEN lot, no intent. After: a CLOSED
        # lot and a retained SELL intent. Neither state is clear for release.
        # WAL lets the writer commit without changing the reader's snapshot.
        script = Path(release.__file__).with_name("production_readonly.py")
        with tempfile.TemporaryDirectory() as temp:
            database = Path(temp) / "synthetic.db"
            writer = sqlite3.connect(database)
            try:
                writer.execute("PRAGMA journal_mode=WAL")
                writer.executescript("""
                    CREATE TABLE trades (id INTEGER, status TEXT);
                    CREATE TABLE broker_entry_intents (id INTEGER);
                    CREATE TABLE broker_exit_intents (id INTEGER);
                    CREATE TABLE urgent_exit_incidents (id INTEGER);
                    CREATE TABLE protected_exit_amendments (lot_id INTEGER);
                    INSERT INTO trades VALUES (1, 'OPEN');
                """)
                writer.commit()
                interleaved = []

                class InterleavingReader(sqlite3.Connection):
                    def execute(self, sql, *args):
                        cursor = super().execute(sql, *args)
                        if "SELECT NOT EXISTS (SELECT 1 FROM broker_entry_intents)" in sql:
                            with writer:
                                writer.execute("UPDATE trades SET status='CLOSED'")
                                writer.execute("INSERT INTO broker_exit_intents VALUES (1)")
                            interleaved.append(True)
                        return cursor

                reader = sqlite3.connect(database.as_uri() + "?mode=ro", uri=True,
                                         factory=InterleavingReader)
                output = io.StringIO()
                with patch.object(sqlite3, "connect", return_value=reader), \
                        patch("urllib.request.urlopen", side_effect=OSError), \
                        patch.object(Path, "read_bytes", side_effect=OSError), contextlib.redirect_stdout(output):
                    runpy.run_path(str(script))
                result = json.loads(output.getvalue())
                self.assertEqual(interleaved, [True])
                self.assertIs(result["db_readonly_opened"], True)
                self.assertIs(result["db_broker_intents_clear"], True)
                self.assertIs(result["db_open_trades_clear"], False)
                self.assertEqual(writer.execute("SELECT status FROM trades").fetchone()[0], "CLOSED")
                self.assertEqual(writer.execute("SELECT COUNT(*) FROM broker_exit_intents").fetchone()[0], 1)
            finally:
                writer.close()

    @patch.dict("os.environ", {"GITHUB_SHA": "a" * 40})
    def test_open_or_unknown_alpaca_session_blocks_before_maintenance(self):
        healthy = dict.fromkeys(("db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
                                 "alpaca_live_read_access", "positions_response_valid",
                                 "orders_response_complete", "bot_health_endpoint_ok", "account_flat", "db_exit_obligations_clear", "db_broker_intents_clear", "db_open_trades_clear"), True)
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
    def test_unsafe_state_after_drain_blocks_backup(self):
        healthy = dict.fromkeys(("db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
                                 "alpaca_live_read_access", "positions_response_valid",
                                 "orders_response_complete", "bot_health_endpoint_ok", "account_flat", "db_exit_obligations_clear", "db_broker_intents_clear", "db_open_trades_clear"), True)
        healthy["alpaca_market_open"] = False
        healthy["alpaca_clock_fresh"] = True
        healthy["admin_token_configured"] = True
        drained = {"entries_drained": True, "maintenance_id": "a" * 40 + "-" + "b" * 16,
                   "admin_token_configured": True}
        for after_drain, error in (
                ({"account_flat": False}, "Release health gate failed"),
                ({"db_broker_intents_clear": False}, "verified empty SQLite broker intent journals"),
                ({"db_broker_intents_clear": None}, "verified empty SQLite broker intent journals"),
                ({"db_exit_obligations_clear": False}, "reconciled urgent exits and protected amendments"),
                ({"db_exit_obligations_clear": None}, "reconciled urgent exits and protected amendments"),
                ({"db_open_trades_clear": False}, "no unreconciled or unknown SQLite trade status"),
                ({"db_open_trades_clear": None}, "no unreconciled or unknown SQLite trade status"),
                ({"alpaca_market_open": True}, "regular stock session is closed"),
                ({"alpaca_market_open": None}, "regular stock session is closed"),
                ({"admin_token_configured": False}, "existing protected dashboard admin credential"),
                ({"admin_token_configured": None}, "existing protected dashboard admin credential"),
                ({"maintenance_owner_verified": False}, "Persistent maintenance ownership lost"),
                ({"maintenance_owner_verified": None}, "Persistent maintenance ownership lost"),
                ({"entries_paused": False}, "Release requires entry pause"),
                ({"entries_paused": None}, "Release requires entry pause"),
                ({"maintenance_active": False}, "Persistent maintenance is not active"),
                ({"maintenance_active": None}, "Persistent maintenance is not active")):
            with self.subTest(after_drain=after_drain), \
                    patch.object(release, "credentials", return_value=("test", [self.machine()])), \
                    patch.object(release, "execute", side_effect=[healthy, drained, {**healthy,
                        "maintenance_owner_verified": True, "entries_paused": True,
                        "maintenance_active": True, **after_drain}]) as execute:
                with self.assertRaisesRegex(RuntimeError, error):
                    release.prepare()
                self.assertEqual(3, execute.call_count)
                first, maintenance, second = [call.args[2] for call in execute.call_args_list]
                self.assertEqual(first.replace("expected_maintenance_id = None",
                    f"expected_maintenance_id = {drained['maintenance_id']!r}", 1), second)
                self.assertNotEqual(first, maintenance)

    @patch.dict("os.environ", {"GITHUB_SHA": "a" * 40, "GITHUB_JOB": "production-deploy",
                               "GITHUB_REF": "refs/heads/main", "GITHUB_EVENT_NAME": "push"})
    def test_production_release_never_stages_admin_credential_or_treats_unknown_as_configured(self):
        healthy = dict.fromkeys(("db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
                                 "alpaca_live_read_access", "positions_response_valid", "orders_response_complete",
                                 "bot_health_endpoint_ok", "account_flat", "db_exit_obligations_clear",
                                 "db_broker_intents_clear", "db_open_trades_clear", "admin_token_configured"), True)
        healthy["alpaca_market_open"] = False
        healthy["alpaca_clock_fresh"] = True
        for credential_state in (False, None, 1, "true"):
            for after_drain in (False, True):
                state = {**healthy, "admin_token_configured": credential_state}
                drained = {"entries_drained": True, "maintenance_id": "a" * 40 + "-" + "b" * 16,
                           "admin_token_configured": credential_state}
                replies = [healthy, drained] if after_drain else [state]
                with self.subTest(credential_state=credential_state, after_drain=after_drain), \
                        patch.object(release, "credentials", return_value=("test", [self.machine()])), \
                        patch.object(release, "execute", side_effect=replies) as execute, \
                        patch.object(release, "maintenance_source") as maintenance, \
                        patch.object(release, "STATE") as saved, \
                        patch.object(release, "check_archive") as archive, \
                        patch.object(release.subprocess, "run") as process:
                    with self.assertRaisesRegex(RuntimeError, "existing protected dashboard admin credential"):
                        release.prepare()
                    self.assertEqual(2 if after_drain else 1, execute.call_count)
                    if not after_drain:
                        maintenance.assert_not_called()
                    archive.assert_not_called()
                    process.assert_not_called()
                    saved.write_text.assert_not_called()

    def test_readonly_probe_verifies_persistent_maintenance_owner(self):
        owner = "a" * 40 + "-" + "b" * 16
        script = Path(release.__file__).with_name("production_readonly.py").read_text()
        script = script.replace("expected_maintenance_id = None", f"expected_maintenance_id = {owner!r}", 1)
        correct = json.dumps({"deployment_id": owner, "was_paused": False})
        cases = (
            (correct, False, True),
            (correct, True, False),
            (correct.replace("b", "c"), False, False),
            (json.dumps({"deployment_id": owner}), False, False),
            ("{", False, False),
            (FileNotFoundError(), False, False),
        )
        for payload, symlink, expected in cases:
            with self.subTest(symlink=symlink, payload=payload):
                output = io.StringIO()
                with patch.object(sqlite3, "connect", side_effect=OSError), \
                        patch("urllib.request.urlopen", side_effect=OSError), \
                        patch.object(Path, "read_bytes", side_effect=OSError), \
                        patch.object(Path, "is_symlink", return_value=symlink), \
                        patch.object(Path, "read_text") as read_marker, contextlib.redirect_stdout(output):
                    if isinstance(payload, Exception):
                        read_marker.side_effect = payload
                    else:
                        read_marker.return_value = payload
                    exec(script, {})
                self.assertIs(json.loads(output.getvalue())["maintenance_owner_verified"], expected)
                self.assertNotIn(owner, output.getvalue())

    @patch.dict("os.environ", {"GITHUB_SHA": "a" * 40})
    def test_predeploy_rechecks_after_image_staging(self):
        machine = self.machine()
        healthy = dict.fromkeys(("db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
                                 "alpaca_live_read_access", "positions_response_valid",
                                 "orders_response_complete", "bot_health_endpoint_ok", "account_flat",
                                 "db_broker_intents_clear", "db_exit_obligations_clear", "db_open_trades_clear", "entries_paused", "maintenance_owner_verified", "maintenance_active"), True)
        healthy["alpaca_market_open"] = False
        healthy["alpaca_clock_fresh"] = True
        healthy["admin_token_configured"] = True
        state = {"sha": "a" * 40, "machine": machine["id"], "volume": "test-volume",
                 "deployment_id": "a" * 40 + "-" + "b" * 16}
        with patch.object(release, "STATE") as saved, \
                patch.object(release, "credentials", return_value=("test", [machine])), \
                patch.object(release, "execute", return_value=healthy) as execute:
            saved.read_text.return_value = release.json.dumps(state)
            release.predeploy()
            execute.assert_called_once()
            self.assertIn(f"expected_maintenance_id = {state['deployment_id']!r}", execute.call_args.args[2])
            for override, error in (
                    ({"alpaca_market_open": True}, "regular stock session is closed"),
                    ({"alpaca_market_open": None}, "regular stock session is closed"),
                    ({"account_flat": False}, "Release health gate failed"),
                    ({"db_broker_intents_clear": False}, "verified empty SQLite broker intent journals"),
                    ({"db_exit_obligations_clear": False}, "reconciled urgent exits and protected amendments"),
                    ({"db_exit_obligations_clear": None}, "reconciled urgent exits and protected amendments"),
                    ({"db_open_trades_clear": False}, "no unreconciled or unknown SQLite trade status"),
                    ({"db_open_trades_clear": None}, "no unreconciled or unknown SQLite trade status"),
                    ({"admin_token_configured": False}, "existing protected dashboard admin credential"),
                    ({"admin_token_configured": None}, "existing protected dashboard admin credential"),
                    ({"maintenance_owner_verified": False}, "Persistent maintenance ownership lost"),
                    ({"entries_paused": False}, "entry pause immediately before deploy"),
                    ({"maintenance_active": False}, "Persistent maintenance is not active"),
                    ({"maintenance_active": None}, "Persistent maintenance is not active")):
                with self.subTest(override=override):
                    execute.return_value = {**healthy, **override}
                    with self.assertRaisesRegex(RuntimeError, error):
                        release.predeploy()
            for override, error in (
                    ({"sha": "b" * 40}, "Prepared release SHA does not match"),
                    ({"volume": "different"}, "Machine or persistent volume changed"),
                    ({"deployment_id": None}, "Prepared maintenance ownership not verified")):
                with self.subTest(override=override):
                    saved.read_text.return_value = release.json.dumps({**state, **override})
                    execute.reset_mock()
                    with self.assertRaisesRegex(RuntimeError, error):
                        release.predeploy()
                    execute.assert_not_called()

    def test_broker_clock_requires_recent_explicit_timezone(self):
        import ast
        from datetime import datetime, timezone
        path = Path(__file__).with_name("production_readonly.py")
        module = ast.parse(path.read_text())
        fn = next(node for node in module.body if isinstance(node, ast.FunctionDef) and node.name == "broker_clock_fresh")
        ns = {"datetime": datetime, "timezone": timezone}
        exec(compile(ast.Module(body=[fn], type_ignores=[]), str(path), "exec"), ns)
        now = datetime.fromisoformat("2026-12-17T21:01:00+00:00")
        check = ns["broker_clock_fresh"]
        self.assertTrue(check({"is_open": False, "timestamp": "2026-12-17T16:00:45-05:00"}, now))
        for stamp in ("2026-12-17T21:00:00Z", "2026-12-17T21:01:00", "not-a-time", None):
            self.assertFalse(check({"is_open": False, "timestamp": stamp}, now))
        self.assertFalse(check({"is_open": "false", "timestamp": "2026-12-17T21:01:00Z"}, now))

    def test_market_open_or_stale_clock_during_verify_keeps_maintenance(self):
        self.check_verify_cycle_gate(intent_failure={"alpaca_market_open": True}, error="regular stock session is closed")
        self.check_verify_cycle_gate(intent_failure={"alpaca_clock_fresh": False}, error="fresh timezone-aware")
        self.check_verify_cycle_gate(intent_failure={"alpaca_clock_fresh": None}, error="fresh timezone-aware")

    def test_maintenance_hold_must_be_owned_and_paused_until_verification_completes(self):
        for field, error in (
                ("maintenance_owner_verified", "Persistent maintenance ownership lost"),
                ("entries_paused", "Release requires entry pause"),
                ("maintenance_active", "Persistent maintenance is not active")):
            for value in (False, None, 1, "true"):
                with self.subTest(field=field, value=value):
                    self.check_verify_cycle_gate(intent_failure={field: value}, error=error)

    def test_local_inventory_disagreement_during_verify_keeps_maintenance(self):
        for value in (False, None, 1, "true"):
            self.check_verify_cycle_gate(intent_failure={"db_open_trades_clear": value},
                                         error="no unreconciled or unknown SQLite trade status")

    def test_intraday_requires_empty_history_or_matching_checkpoint(self):
        import ast
        from datetime import datetime, timezone
        source = Path(release.__file__).with_name("production_readonly.py").read_text()
        fn = next(node for node in ast.parse(source).body if isinstance(node, ast.FunctionDef)
                  and node.name == "assess_session_start")
        ns = {"datetime": datetime, "timezone": timezone}
        exec(compile(ast.Module(body=[fn], type_ignores=[]), "risk-preflight", "exec"), ns)
        check = ns["assess_session_start"]
        a = dict(id="demo", status="ACTIVE", trading_blocked=False, account_blocked=False,
                 last_equity="100", cash="100.00", equity="100")
        clock = {"timestamp":"2026-12-21T14:30:00-05:00"}
        with sqlite3.connect(":memory:") as db:
            db.executescript("CREATE TABLE trades(broker,status,entry_time,exit_time);"
                             "CREATE TABLE broker_entry_intents(broker,updated_at);"
                             "CREATE TABLE broker_exit_intents(broker,created_at);"
                             "CREATE TABLE session_risk_checkpoints(broker,account,day);"
                             "CREATE TABLE session_risk_trips(broker,trading_date);")
            def empty(path):
                self.assertIn("after=2026-12-21T04:59:59Z", path)
                return []
            self.assertTrue(check(empty, a, clock, db))
            self.assertFalse(check(empty, dict(a, cash="99"), clock, db))
            db.execute("INSERT INTO trades VALUES ('alpaca','CLOSED','2026-12-18T15:30:00Z','2026-12-18T17:00:00Z')")
            self.assertTrue(check(empty, a, clock, db))
            db.execute("INSERT INTO broker_entry_intents VALUES ('alpaca','2026-12-21T05:00:00Z')")
            self.assertFalse(check(empty, a, clock, db))
            for evidence in (None, {}, [1]):
                for endpoint in ("orders", "activities"):
                    self.assertFalse(check(lambda p: evidence if endpoint in p else [], a, clock, db))
            db.execute("INSERT INTO session_risk_checkpoints VALUES ('alpaca','demo','2026-12-21')")
            self.assertTrue(check(None, a, clock, db))
            self.assertFalse(check(None, dict(a, id="other"), clock, db))
            db.execute("INSERT INTO session_risk_trips VALUES ('alpaca','2026-12-21')")
            self.assertFalse(check(None, a, clock, db))

    def test_healthy_heartbeat_cannot_mask_an_entry_block(self):
        for state in (None, True, "BLOCKED", "OPEN_READY", "EVALUATING", "NOT_TESTED"):
            self.check_verify_cycle_gate(intent_failure={"entry_state": state}, error="Trading readiness")
        with patch("release.intraday_hotfix", return_value=True):
            for state in (None, "NEXT_SESSION_PENDING", "PREOPEN_ARMED", "BLOCKED"):
                self.check_verify_cycle_gate(recovery=True, intent_failure={"entry_state": state},
                                             error="Trading readiness")

    def test_verify_requires_three_distinct_completed_cycles_before_unlock(self):
        self.check_verify_cycle_gate()

    def test_unresolved_intents_during_verify_keep_maintenance_active(self):
        for journal_state in (False, None):
            with self.subTest(journal_state=journal_state):
                self.check_verify_cycle_gate(intent_failure={"db_broker_intents_clear": journal_state})

    def test_unresolved_exit_obligations_during_verify_keep_maintenance_active(self):
        for journal_state in (False, None):
            with self.subTest(journal_state=journal_state):
                self.check_verify_cycle_gate(
                    intent_failure={"db_exit_obligations_clear": journal_state},
                    error="reconciled urgent exits and protected amendments")

    def check_verify_cycle_gate(self, intent_failure=None,
                                error="verified empty SQLite broker intent journals", recovery=False,
                                closed_recovery=False):
        sha = "a" * 40
        digest = "sha256:" + "b" * 64
        machine = self.machine()
        machine["image_ref"] = {"digest": digest}
        machine["config"]["restart"] = {"policy": "always"}
        state = {"machine": machine["id"], "volume": "test-volume", "sha": sha,
                 "deployment_id": sha + "-" + "0" * 16}
        healthy = dict.fromkeys(("db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
                                 "alpaca_live_read_access", "positions_response_valid",
                                 "orders_response_complete", "bot_health_endpoint_ok", "account_flat", "db_exit_obligations_clear", "db_broker_intents_clear",
                                 "admin_token_configured", "maintenance_active", "entries_paused", "maintenance_owner_verified", "db_open_trades_clear"), True)
        healthy["alpaca_market_open"] = False
        healthy["alpaca_clock_fresh"] = True
        clock = [0]
        healthy["entry_state"] = "OPEN_READY" if recovery else "NEXT_SESSION_PENDING"
        completed_at = [0, 10, 10, 10, 50, 65]
        if closed_recovery:
            healthy.update(db_recovery_readable=True, db_intents_terminal=True,
                           db_broker_intents_clear=False, db_open_trades_clear=False,
                           db_only_retired_open_rows=True)
        if recovery:
            healthy.update(db_recovery_readable=True, db_intents_terminal=True,
                           db_broker_intents_clear=False, alpaca_market_open=True)
            completed_at = [0, 10]
        sampled = []
        def read_probe(token, current_machine, source):
            if source == "unlock":
                self.assertEqual(len(completed_at), len(sampled))
                return {"maintenance_released": True, "operator_pause_preserved": False,
                        "evaluation_confirmed": recovery}
            self.assertIn(f"expected_maintenance_id = {state['deployment_id']!r}", source)
            if intent_failure is not None:
                # The two healthy completed cycles at 15 and 30 seconds cannot
                # unlock maintenance when the third cycle reports unsafe state.
                sampled.append(clock[0])
                return {**healthy, "profile_cycle_age_seconds": 1,
                        **(intent_failure if recovery or len(sampled) >= 4 else {})}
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
            if intent_failure is None:
                release.verify()
                unlock.assert_called_once_with("complete", state["deployment_id"])
            else:
                with self.assertRaisesRegex(RuntimeError, error):
                    release.verify()
                self.assertEqual(12, len(sampled))
                unlock.assert_not_called()

    def test_missing_completion_nonzero_exit_and_signal_are_rejected(self):
        for reply in ({"stdout": "{}"}, {"stdout": '{"completed":true}', "exit_code": 1},
                      {"stdout": '{"completed":true}', "exit_signal": 9}, {"stdout": "not json"}):
            with self.subTest(reply=reply), patch.object(probe, "http", return_value=(200, reply)), self.assertRaises(RuntimeError):
                release.execute("dummy-token", self.machine(), "print('test')")



