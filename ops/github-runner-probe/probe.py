"""Read-only access probe. Never print credentials, raw API bodies or trading data."""
import json
import os
from pathlib import Path
import urllib.error
import urllib.request

APP = "trading-bot-igor-waw"
MACHINES = f"https://api.machines.dev/v1/apps/{APP}/machines"
TOKEN_NAMES = ("FLY_API_TOKEN", "FLY_ACCESS_TOKEN", "FLY_DEPLOY_TOKEN", "FLY_TOKEN")


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(req.full_url, code, "redirect refused", headers, fp)


def http(url, token=None, payload=None):
    """Only authenticated GETs and this app's fixed read-only exec are permitted."""
    if token and not (url == MACHINES or url.startswith(MACHINES + "/")):
        raise ValueError("Authenticated destination not permitted")
    if payload is not None and not (url.startswith(MACHINES + "/") and url.endswith("/exec")):
        raise ValueError("Mutation endpoint not permitted")
    headers = {"User-Agent": "algo-trading-readonly-probe"}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = None if payload is None else json.dumps(payload).encode()
    if data is not None:
        headers["Content-Type"] = "application/json"
    request = urllib.request.Request(url, headers=headers, data=data,
                                     method="GET" if data is None else "POST")
    try:
        with urllib.request.build_opener(NoRedirect()).open(request, timeout=75) as response:
            body = response.read(1_000_000)
            try:
                parsed = json.loads(body)
            except (ValueError, UnicodeError):
                parsed = None
            return response.status, parsed
    except urllib.error.HTTPError as error:
        return error.code, None
    except (OSError, ValueError):
        return None, None


def main():
    report = {"mode": "read_only", "app": APP}
    for name, url in (
        ("github", "https://api.github.com"),
        ("fly", MACHINES),
        ("alpaca", "https://api.alpaca.markets/v2/account"),
    ):
        code, _ = http(url)
        report[name + "_network_reachable"] = code is not None
    present = [name for name in TOKEN_NAMES if os.environ.get(name, "").strip()]
    report["fly_secret_names_present"] = present
    if not present:
        report["blocker"] = "missing_repository_secret_FLY_API_TOKEN"
        print(json.dumps(report, sort_keys=True))
        return 2
    # Test each known alias; never publish its value or any raw response body.
    machines = None
    selected = None
    for name in present:
        token = os.environ[name].strip()
        code, body = http(MACHINES, token)
        if code == 200 and isinstance(body, list):
            machines, selected = body, token
            break
    report["fly_machines_read_access"] = machines is not None
    if machines is None:
        report["blocker"] = "fly_token_invalid_insufficient_scope_or_service_unreachable"
        print(json.dumps(report, sort_keys=True))
        return 3
    active = [m for m in machines if m.get("state") not in ("destroyed", "destroying")]
    report["single_machine"] = len(active) == 1
    started = [m for m in active if m.get("state") == "started"]
    report["single_started_machine"] = len(started) == 1
    if len(active) != 1 or len(started) != 1:
        report["blocker"] = "expected_exactly_one_started_production_machine"
        print(json.dumps(report, sort_keys=True))
        return 4
    machine = started[0]
    mount = machine.get("config", {}).get("mounts", [])
    report["persistent_data_mount"] = any(m.get("path") == "/data" and m.get("volume") for m in mount)
    source = Path(__file__).with_name("production_readonly.py").read_text()
    code, execution = http(MACHINES + "/" + machine["id"] + "/exec", selected,
                           {"cmd": "python3 -", "stdin": source, "timeout": 60})
    checked = None
    if code == 200 and isinstance(execution, dict) and not execution.get("exit_code", 0):
        try:
            checked = json.loads(execution.get("stdout", ""))
        except (ValueError, TypeError):
            pass
    # Strict allowlist protects the public Actions log even if exec returns extra fields.
    allowed = ("db_readonly_opened", "db_integrity_ok", "db_trade_table_present",
               "alpaca_live_read_access", "positions_response_valid", "orders_response_complete",
               "bot_health_endpoint_ok", "completed")
    for key in allowed:
        report[key] = isinstance(checked, dict) and checked.get(key) is True
    success = report["persistent_data_mount"] and all(report[k] for k in allowed)
    if not success:
        report["blocker"] = "production_read_checks_incomplete_or_unhealthy"
    print(json.dumps(report, sort_keys=True))
    return 0 if success else 5


if __name__ == "__main__":
    raise SystemExit(main())
