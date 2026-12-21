"""Release operations: guarded backup and read-only verification. Never place orders."""
import json
import os
from pathlib import Path
import re
import sys
import time
import secrets
import subprocess
import math
import probe

STATE = Path(os.environ.get("RUNNER_TEMP", "/tmp")) / "trading-release-state.json"


class ReleaseGateError(RuntimeError):
    """Only constant, non-sensitive operational messages belong in this type."""


def fail(reason):
    raise ReleaseGateError(reason)


def private_diagnostic(value):
    if os.environ.get('GITHUB_JOB') != 'production-deploy':
        return
    encrypted=subprocess.run(['node',str(Path(__file__).with_name('encrypt_inventory.cjs'))],
        input=json.dumps(value).encode()[:18000],stdout=subprocess.PIPE,stderr=subprocess.PIPE)
    if encrypted.returncode==0 and encrypted.stdout.startswith(b'ENCRYPTED_INVENTORY='):
        print(encrypted.stdout.decode(),end='')


def _single_machine(machines):
    if not isinstance(machines, list):
        fail("Machine inventory unavailable")
    active = [m for m in machines if m.get("state") not in ("destroyed", "destroying")]
    if len(active) != 1 or not active[0].get("id"):
        fail("Release requires exactly one existing started Machine")
    machine = active[0]
    mounts = machine.get("config", {}).get("mounts", [])
    volumes = [m.get("volume") for m in mounts if m.get("path") == "/data" and m.get("volume")]
    if len(volumes) != 1:
        fail("Persistent /data volume not verified")
    return machine, volumes[0]


def select_machine(machines):
    machine, volume = _single_machine(machines)
    if machine.get("state") != "started":
        fail("Release requires exactly one existing started Machine")
    return machine, volume


def credentials():
    for name in probe.TOKEN_NAMES:
        token = os.environ.get(name, "").strip()
        if not token or "\n" in token or "\r" in token:
            continue
        code, machines = probe.http(probe.MACHINES, token)
        if code == 200 and isinstance(machines, list):
            return token, machines
    fail("Missing or unusable protected Fly secret; set FLY_API_TOKEN")


def execute(token, machine, source):
    code, execution = probe.http(probe.MACHINES + "/" + machine["id"] + "/exec", token,
                                 {"cmd": "python3 -", "stdin": source, "timeout": 60})
    if code != 200 or not isinstance(execution, dict) or execution.get("exit_code", 0) or execution.get("exit_signal", 0):
        private_diagnostic({'http_status':code,'execution':execution})
        fail("Machine diagnostic did not complete successfully")
    try:
        result = json.loads(execution.get("stdout", ""))
    except (ValueError, TypeError):
        private_diagnostic({'execution':execution})
        fail("Machine diagnostic returned no valid completion marker")
    if not isinstance(result, dict) or result.get("completed") is not True:
        fail("Machine diagnostic completion is unknown")
    return result


def require_health(result, flat=False):
    checks = (
        ("db_readonly_opened", "sqlite_read"),
        ("db_integrity_ok", "sqlite_integrity"),
        ("db_trade_table_present", "sqlite_schema"),
        ("bot_health_endpoint_ok", "application_health"),
        ("alpaca_live_read_access", "live_read"),
        ("positions_response_valid", "positions_response"),
        ("orders_response_complete", "orders_response"),
    )
    if flat:
        checks += (("account_flat", "flat_precondition"),)
    # Never include response values, identifiers or exception text.
    for key, label in checks:
        if result.get(key) is not True:
            fail("Release health gate failed: " + label)



def require_no_exit_obligations(result):
    if result.get("db_exit_obligations_clear") is not True:
        fail("Release requires verified reconciled urgent exits and protected amendments")


def require_release_state(result):
    require_health(result, flat=True)
    if result.get("db_broker_intents_clear") is not True:
        reason = "nonempty" if result.get("db_broker_intents_clear") is False else "unknown"
        fail("Release requires verified empty SQLite broker intent journals: " + reason)
    require_no_exit_obligations(result)
    if result.get("db_open_trades_clear") is not True:
        fail("Release requires no unreconciled or unknown SQLite trade status")


def release_requested(prefix):
    """Only opt in for the specific push carrying this release request."""
    if (os.getenv("GITHUB_EVENT_NAME") != "push" or os.getenv("GITHUB_REF") != "refs/heads/main"
            or os.getenv("GITHUB_JOB") != "production-deploy"):
        return False
    sha = os.getenv("GITHUB_SHA", "")
    if not re.fullmatch(r"[0-9a-f]{40}", sha):
        return False
    try:
        event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())
        head = event["head_commit"]
        return (event["ref"] == "refs/heads/main" and event["after"] == sha == head["id"]
                and head["message"].startswith(prefix))
    except (OSError, KeyError, TypeError, AttributeError, ValueError):
        return False


def intraday_hotfix(*, recovery=False):
    return release_requested("[intraday-hotfix] " + ("[sqlite-recovery] " if recovery else ""))


def closed_market_recovery():
    # A distinct explicit mode for retaining verified terminal journals without
    # enabling an intraday release or reducing the normal stability samples.
    return release_requested("[closed-market-recovery] ")


def require_prepare_state(result, *, handoff=False):
    closed_recovery = closed_market_recovery()
    if intraday_hotfix(recovery=True) or closed_recovery:
        require_health(result, flat=True)
        # The three original EXISTS queries establish readable journals and lots.
        # The additional recovery query validates row contents and joins against
        # the target schema. Closed-market recovery requires that before and
        # after restart; intraday recovery may establish it during paused startup.
        for key in ("db_broker_intents_clear", "db_open_trades_clear", "db_exit_obligations_clear"):
            if type(result.get(key)) is not bool:
                fail("SQLite recovery query unavailable: " + key)
        if not handoff or closed_recovery:
            # Closed-market recovery requires terminal linkage both before and
            # after deployment. Intraday recovery permits paused reconciliation.
            # A paused startup may reconcile the journal. Only verified terminal
            # rows may remain before we hand control back to the operator.
            require_no_exit_obligations(result)
            if result["db_open_trades_clear"] is not True and result.get("db_only_retired_open_rows") is not True:
                if result.get("db_alpaca_lot_pending") is True:
                    fail("SQLite recovery awaits Alpaca lot reconciliation")
                if result.get("db_only_retired_open_rows") is None and "db_recovery_readable" in result and result.get("db_recovery_readable") is None:
                    fail("SQLite recovery scope query unavailable")
                fail("SQLite recovery still has open lots with unresolved broker, status or linkage")
            if result.get("db_recovery_readable") is None:
                fail("SQLite recovery linkage query unavailable")
            if result.get("db_recovery_readable") is not True:
                fail("SQLite recovery awaits valid broker and lot identities")
            if result.get("db_intents_terminal") is not True:
                fail("SQLite recovery awaits terminal intent linkage")
    else:
        require_release_state(result)
    market = result.get("alpaca_market_open")
    if market is not False and not (market is True and intraday_hotfix()):
        fail("Release requires Alpaca to confirm that the regular stock session is closed")
    if result.get("alpaca_clock_fresh") is not True:
        fail("Release requires a fresh timezone-aware Alpaca clock sample")
    if result.get("admin_token_configured") is not True:
        fail("Release requires the existing protected dashboard admin credential")


def owned_probe_source(source, ownership):
    if not isinstance(ownership, str) or not re.fullmatch(r"[0-9a-f]{40}-[0-9a-f]{16}", ownership):
        fail("Prepared maintenance ownership not verified")
    marker = "expected_maintenance_id = None"
    if source.count(marker) != 1:
        fail("Unexpected maintenance probe format")
    return source.replace(marker, f"expected_maintenance_id = {ownership!r}", 1)


def require_maintenance_hold(checked):
    if checked.get("maintenance_owner_verified") is not True:
        fail("Persistent maintenance ownership lost")
    if checked.get("entries_paused") is not True:
        fail("Release requires entry pause immediately before deploy or maintenance completion")
    if checked.get("maintenance_active") is not True:
        fail("Persistent maintenance is not active")


def maintenance_source(mode, deployment_id):
    if mode not in ('prepare','complete') or not re.fullmatch(r'[0-9a-f-]{40,100}',deployment_id):
        fail('Invalid maintenance operation')
    return Path(__file__).with_name('maintenance.py').read_text().replace('__MODE__',mode).replace('__DEPLOYMENT_ID__',deployment_id)


def require_cycle_progress(result, elapsed):
    age=result.get('profile_cycle_age_seconds')
    if type(age) not in (int,float) or not math.isfinite(age) or age<0 or age+2>=elapsed:
        fail('No completed profile cycle observed after release verification started')


def resolve_image_digest(reference, manifest):
    """Fly records the selected platform manifest, not an OCI index digest."""
    prefix='registry.fly.io/'+probe.APP+'@'
    if not reference.startswith(prefix) or not re.fullmatch(r'sha256:[0-9a-f]{64}',reference[len(prefix):]):
        fail('Expected app registry image digest required')
    if not isinstance(manifest,dict) or manifest.get('schemaVersion')!=2:
        fail('Registry manifest schema not supported')
    media=manifest.get('mediaType')
    if media in ('application/vnd.oci.image.index.v1+json','application/vnd.docker.distribution.manifest.list.v2+json'):
        entries=manifest.get('manifests')
        if not isinstance(entries,list):fail('Registry platform manifests missing')
        selected=[m for m in entries if isinstance(m,dict) and isinstance(m.get('platform'),dict)
                  and m['platform'].get('os')=='linux' and m['platform'].get('architecture')=='amd64']
        if len(selected)!=1:fail('Exactly one tested linux/amd64 manifest required')
        digest=selected[0].get('digest','')
        if not isinstance(digest,str) or not re.fullmatch(r'sha256:[0-9a-f]{64}',digest):
            fail('Invalid platform image digest')
        return digest
    if media in ('application/vnd.oci.image.manifest.v1+json','application/vnd.docker.distribution.manifest.v2+json'):
        return reference[len(prefix):]
    fail('Registry image manifest media type not supported')


def archive_source(source, owner, backup_id):
    if owner is not None and not re.fullmatch(r"[0-9a-f]{40}-[0-9a-f]{16}", owner):
        fail("Invalid archive maintenance owner")
    code = Path(__file__).with_name("reviewed_archive.py").read_text()
    source = source.replace("expected_maintenance_id = None", f"expected_maintenance_id = {owner!r}")
    marker = "print(json.dumps(result, sort_keys=True))"
    if not source.rstrip().endswith(marker) or source.count(marker) != 1:
        fail("Unexpected probe format")
    source = source.rstrip().removesuffix(marker)
    return source + "\n" + code + f"""
if result.get("db_exit_obligations_clear") is not True:
    raise ValueError("Unresolved urgent exits or protected amendments")
archive_reviewed(result, get, {owner!r}, {backup_id!r})
print(json.dumps({{"completed":True,"archive_checked":True}}))
"""


def check_archive(token, machine, source, owner, backup_id):
    checked = execute(token, machine, archive_source(source, owner, backup_id))
    if checked.get("archive_checked") is not True:
        fail("Reviewed archive could not be verified")


def prepare_source(source):
    if intraday_hotfix():
        return source.replace("check_session_start = False", "check_session_start = True", 1)
    return source


def require_handoff(result):
    require_prepare_state(result, handoff=True)
    if result.get("alpaca_market_open") is True:
        if result.get("session_start_verified") is not True:
            fail("Intraday baseline cannot be established safely")
        require_prepare_state(result)


def await_preflight(token, machines, source):
    """Bounded read-only wait before maintenance. Never start a stopped bot."""
    first, volume = _single_machine(machines)
    identity = first["id"], volume
    deadline = time.monotonic() + 120
    for attempt in range(5):
        if attempt:
            if time.monotonic() + 15 >= deadline:
                fail("Preflight wait expired before maintenance")
            time.sleep(15)
            token, machines = credentials()
        machine, current_volume = _single_machine(machines)
        if (machine["id"], current_volume) != identity:
            fail("Machine or persistent volume changed while waiting")
        if time.monotonic() >= deadline:
            fail("Preflight wait expired before maintenance")
        if machine.get("state") in ("stopped", "starting"):
            if attempt == 4:
                fail("Machine did not return to started state before maintenance")
            print("release_phase=waiting_for_machine", flush=True)
            continue
        select_machine(machines)
        initial = execute(token, machine, source)
        if time.monotonic() >= deadline:
            fail("Preflight sample exceeded wait deadline")
        if (attempt < 4 and initial.get("db_broker_intents_clear") is False
                and not intraday_hotfix(recovery=True)
                and intraday_hotfix()):
            # Wait only while every other gate passes. Never mutate a journal.
            require_health(initial, flat=True)
            require_no_exit_obligations(initial)
            if (initial.get("db_open_trades_clear") is True
                    and type(initial.get("alpaca_market_open")) is bool
                    and initial.get("alpaca_clock_fresh") is True
                    and initial.get("admin_token_configured") is True):
                print("release_phase=waiting_for_reconciliation", flush=True)
                continue
        if (attempt < 4 and initial.get("account_flat") is False
                and initial.get("alpaca_market_open") is False
                and initial.get("alpaca_clock_fresh") is True
                and initial.get("admin_token_configured") is True):
            require_health(initial)
            print("release_phase=waiting_for_flat", flush=True)
            continue
        require_handoff(initial)
        return token, machine, volume
    fail("Preflight did not finish before maintenance")


def prepare():
    sha = os.environ.get("GITHUB_SHA", "")
    if not re.fullmatch(r"[0-9a-f]{40}", sha):
        fail("Exact release SHA is required")
    token, machines = credentials()
    source = prepare_source(Path(__file__).with_name("production_readonly.py").read_text())
    deployment_id=sha+'-'+secrets.token_hex(8)
    # Release must never archive or reset journals to manufacture readiness.
    # Explicit recovery carries readable journals across the paused restart.
    print("release_phase=before_maintenance", flush=True)
    token, machine, volume = await_preflight(token, machines, source)
    print("release_phase=maintenance_requested", flush=True)
    # The previous version's pause API plus END-of-cycle heartbeats bridges the
    # first deployment. The persistent marker keeps the new process paused too.
    drained=execute(token,machine,maintenance_source('prepare',deployment_id))
    if drained.get('entries_drained') is not True:
        fail('Entry cycle drain not confirmed')
    maintenance_id=drained.get('maintenance_id','')
    if not isinstance(maintenance_id,str) or not re.fullmatch(r'[0-9a-f]{40}-[0-9a-f]{16}',maintenance_id):
        fail('Maintenance ownership not confirmed')
    if drained.get("admin_token_configured") is not True:
        fail("Release requires the existing protected dashboard admin credential")
    # Exposure and market status may change while completed cycles drain.
    checked = execute(token, machine, owned_probe_source(source, maintenance_id))
    print("release_phase=after_drain", flush=True)
    require_handoff(checked)
    require_maintenance_hold(checked)
    backup_source = '''import json,os,sqlite3,time
from pathlib import Path
os.umask(0o077)
directory=Path('/data/deploy-backups')
directory.mkdir(mode=0o700,exist_ok=True)
target=directory/'predeploy-RELEASE.db'
if target.exists():
    raise RuntimeError('Backup already exists; inspect it before retrying')
source=sqlite3.connect('file:/data/trades.db?mode=ro',uri=True,timeout=5)
source.execute('PRAGMA query_only=ON')
destination=sqlite3.connect(str(target),timeout=5)
deadline=time.monotonic()+30
def progress(status,remaining,total):
    if time.monotonic()>deadline: raise TimeoutError('Backup timed out')
source.backup(destination,pages=128,progress=progress,sleep=0.1)
ok=destination.execute('PRAGMA quick_check').fetchone()[0]=='ok'
destination.close()
source.close()
print(json.dumps({'completed':True,'backup_ok':ok}))
'''.replace("RELEASE", deployment_id)
    if execute(token, machine, backup_source).get("backup_ok") is not True:
        fail("SQLite backup was not verified")
    STATE.write_text(json.dumps({"sha": sha, "machine": machine["id"], "volume": volume,
                                "deployment_id":maintenance_id}))
    STATE.chmod(0o600)
    # GitHub masks these pre-existing secret values; write them only to the runner's env file.
    with open(os.environ["GITHUB_ENV"], "a") as file:
        file.write("FLY_API_TOKEN=" + token + "\nFLY_ACCESS_TOKEN=" + token + "\n")
    print(json.dumps({"release_preflight_passed": True, "sqlite_backup_verified": True}))


def predeploy():
    """Repeat the read-only preflight after pushing the image, before changing Fly."""
    state = json.loads(STATE.read_text())
    if state.get("sha") != os.environ.get("GITHUB_SHA"):
        fail("Prepared release SHA does not match current release")
    token, machines = credentials()
    machine, volume = select_machine(machines)
    if machine["id"] != state["machine"] or volume != state["volume"]:
        fail("Machine or persistent volume changed unexpectedly")
    source = Path(__file__).with_name("production_readonly.py").read_text()
    source = owned_probe_source(prepare_source(source), state.get("deployment_id"))
    checked = execute(token, machine, source)
    require_handoff(checked)
    require_maintenance_hold(checked)


def require_entry_readiness(result):
    state = result.get("entry_state")
    if result.get("alpaca_market_open") is True and state == "OPEN_READY":
        return
    if result.get("alpaca_market_open") is False and state in ("PREOPEN_ARMED", "NEXT_SESSION_PENDING"):
        return
    fail("Trading readiness missing or inconsistent with the broker clock")


def verify():
    state = json.loads(STATE.read_text())
    expected = os.environ.get("EXPECTED_IMAGE", "")
    if "@sha256:" not in expected or state["sha"] != os.environ.get("GITHUB_SHA"):
        fail("Release image digest or release SHA missing")
    digest = os.environ.get('EXPECTED_MACHINE_DIGEST','')
    if not re.fullmatch(r'sha256:[0-9a-f]{64}',digest):
        fail('Resolved linux/amd64 image digest missing')
    source = owned_probe_source(Path(__file__).with_name("production_readonly.py").read_text(),
                                state.get("deployment_id"))
    consecutive = 0
    required_cycles = 1 if intraday_hotfix(recovery=True) else 3
    last_gate='No stable production sample'
    verifying_since=time.monotonic()
    for attempt in range(12):
        try:
            token, machines = credentials()
            machine, volume = select_machine(machines)
            if machine["id"] != state["machine"] or volume != state["volume"]:
                fail("Machine or persistent volume changed unexpectedly")
            observed = machine.get("image_ref", {}).get("digest", "")
            if observed.removeprefix("sha256:") != digest.removeprefix("sha256:"):
                fail("Deployed image does not match the tested image digest")
            if machine.get("config", {}).get("restart", {}).get("policy") != "always":
                fail("Always-on restart policy not applied")
            # Bound the heartbeat observation using the start of the remote read.
            sampled_after = time.monotonic()
            checked=execute(token,machine,source)
            require_prepare_state(checked)
            require_maintenance_hold(checked)
            require_entry_readiness(checked)
            # Count each completed heartbeat at most once, even if a healthy
            # endpoint returns the same cycle throughout several polls.
            try:
                require_cycle_progress(checked, sampled_after - verifying_since)
            except ReleaseGateError as error:
                last_gate = str(error)
            else:
                consecutive += 1
                verifying_since = time.monotonic()
            if consecutive >= required_cycles:
                handoff_started = time.time()
                finished=execute(token,machine,maintenance_source('complete',state['deployment_id']))
                if finished.get('maintenance_released') is not True:
                    fail('Maintenance completion was not confirmed')
                if finished.get("operator_pause_preserved") is not False:
                    fail("Operator pause preserved or unknown, trading activation not confirmed")
                if checked["entry_state"] == "OPEN_READY" and finished.get("evaluation_confirmed") is not True:
                    # The machine exec is bounded to 60s. Keep waiting outside that mutation,
                    # using only the public diagnostics of this specific service.
                    from verify_resume import wait_for_evaluation
                    if not wait_for_evaluation(handoff_started):
                        fail("Maintenance released but no fresh strategy evaluation was observed")
                    finished["evaluation_confirmed"] = True
                print(json.dumps({"release_verified": True, "stable_health_samples": consecutive,
                                  "entry_state": checked["entry_state"],
                                  "evaluation_confirmed": finished.get("evaluation_confirmed") is True,
                                  "maintenance_released": True,
                                  "operator_pause_preserved": finished.get("operator_pause_preserved"),
                                  "image_digest_verified": True, "persistent_volume_verified": True}))
                return
        except ReleaseGateError as error:
            if consecutive >= required_cycles:
                raise  # Never retry maintenance completion after a possibly successful handoff.
            last_gate=str(error)
            consecutive = 0
            verifying_since = time.monotonic()
        except RuntimeError:
            if consecutive >= required_cycles:
                raise
            last_gate='Production verification request did not complete'
            consecutive = 0
            verifying_since = time.monotonic()
        if attempt < 11:
            time.sleep(15)
    fail("Post-deployment verification missing healthy cycles: "+last_gate)


if __name__ == "__main__":
    try:
        if len(sys.argv)==4 and sys.argv[1]=='resolve-image':
            print(resolve_image_digest(sys.argv[2],json.loads(Path(sys.argv[3]).read_text())))
            raise SystemExit(0)
        commands = {"prepare": prepare, "predeploy": predeploy, "verify": verify}
        if len(sys.argv) != 2 or sys.argv[1] not in commands:
            fail("Use prepare, predeploy or verify")
        commands[sys.argv[1]]()
    except ReleaseGateError as error:
        print(json.dumps({"release_failed": True, "gate": str(error)}))
        raise SystemExit(1)
    except Exception as error:
        # Exception text from network/SQLite APIs can contain private data; do not print it.
        print(json.dumps({"release_failed": True, "error_type": type(error).__name__}))
        raise SystemExit(1)


