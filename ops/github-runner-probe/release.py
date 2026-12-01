"""Release operations: guarded backup and read-only verification. Never place orders."""
import json
import os
from pathlib import Path
import re
import sys
import time
import probe

STATE = Path(os.environ.get("RUNNER_TEMP", "/tmp")) / "trading-release-state.json"


class ReleaseGateError(RuntimeError):
    """Only constant, non-sensitive operational messages belong in this type."""


def fail(reason):
    raise ReleaseGateError(reason)


def select_machine(machines):
    if not isinstance(machines, list):
        fail("Machine inventory unavailable")
    active = [m for m in machines if m.get("state") not in ("destroyed", "destroying")]
    if len(active) != 1 or active[0].get("state") != "started":
        fail("Release requires exactly one existing started Machine")
    machine = active[0]
    mounts = machine.get("config", {}).get("mounts", [])
    volumes = [m.get("volume") for m in mounts if m.get("path") == "/data" and m.get("volume")]
    if len(volumes) != 1:
        fail("Persistent /data volume not verified")
    return machine, volumes[0]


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
        fail("Machine diagnostic did not complete successfully")
    try:
        result = json.loads(execution.get("stdout", ""))
    except (ValueError, TypeError):
        fail("Machine diagnostic returned no valid completion marker")
    if not isinstance(result, dict) or result.get("completed") is not True:
        fail("Machine diagnostic completion is unknown")
    return result


def require_health(result, flat=False):
    required = ["db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
                "alpaca_live_read_access", "positions_response_valid", "orders_response_complete",
                "bot_health_endpoint_ok"]
    if flat:
        required.append("account_flat")
    if not all(result.get(key) is True for key in required):
        fail("Release health gate failed" + ("; pre-deploy account must be flat with no open orders" if flat else ""))


def prepare():
    sha = os.environ.get("GITHUB_SHA", "")
    if not re.fullmatch(r"[0-9a-f]{40}", sha):
        fail("Exact release SHA is required")
    token, machines = credentials()
    machine, volume = select_machine(machines)
    source = Path(__file__).with_name("production_readonly.py").read_text()
    # With no broker mutations, a flat account is the containment gate for the first release.
    require_health(execute(token, machine, source), flat=True)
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
'''.replace("RELEASE", sha)
    if execute(token, machine, backup_source).get("backup_ok") is not True:
        fail("SQLite backup was not verified")
    STATE.write_text(json.dumps({"sha": sha, "machine": machine["id"], "volume": volume}))
    STATE.chmod(0o600)
    # GitHub masks these pre-existing secret values; write them only to the runner's env file.
    with open(os.environ["GITHUB_ENV"], "a") as file:
        file.write("FLY_API_TOKEN=" + token + "\nFLY_ACCESS_TOKEN=" + token + "\n")
    print(json.dumps({"release_preflight_passed": True, "sqlite_backup_verified": True}))


def verify():
    state = json.loads(STATE.read_text())
    expected = os.environ.get("EXPECTED_IMAGE", "")
    if "@sha256:" not in expected or state["sha"] != os.environ.get("GITHUB_SHA"):
        fail("Release image digest or release SHA missing")
    digest = expected.rsplit("@", 1)[1]
    source = Path(__file__).with_name("production_readonly.py").read_text()
    consecutive = 0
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
            require_health(execute(token, machine, source))
            consecutive += 1
            if consecutive >= 3:
                print(json.dumps({"release_verified": True, "stable_health_samples": 3,
                                  "image_digest_verified": True, "persistent_volume_verified": True}))
                return
        except RuntimeError:
            consecutive = 0
        if attempt < 11:
            time.sleep(15)
    fail("Post-deployment verification did not obtain three consecutive healthy samples")


if __name__ == "__main__":
    try:
        if len(sys.argv) != 2 or sys.argv[1] not in ("prepare", "verify"):
            fail("Use prepare or verify")
        {"prepare": prepare, "verify": verify}[sys.argv[1]]()
    except ReleaseGateError as error:
        print(json.dumps({"release_failed": True, "gate": str(error)}))
        raise SystemExit(1)
    except Exception as error:
        # Exception text from network/SQLite APIs can contain private data; do not print it.
        print(json.dumps({"release_failed": True, "error_type": type(error).__name__}))
        raise SystemExit(1)
