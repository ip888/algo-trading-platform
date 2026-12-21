"""Read-only acceptance of a resumed regular session. Never repeat a handoff or fetch broker data."""
from datetime import datetime, timezone
import json
import time
import urllib.request


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        raise ValueError("redirect")


def get(path):
    request = urllib.request.Request("https://trading-bot-igor-waw.fly.dev/api/" + path,
                                     headers={"Cache-Control": "no-cache"})
    with urllib.request.build_opener(NoRedirect()).open(request, timeout=5) as response:
        if response.status != 200:
            raise ValueError("status")
        return json.loads(response.read(65536))


def fresh(timestamp, since, now):
    at = datetime.fromisoformat(timestamp.replace("Z", "+00:00"))
    if at.tzinfo is None or at.utcoffset() is None:
        return False
    return at.timestamp() > since and -5 <= now - at.timestamp() <= 75


def observed(health, session, pause, since, now):
    return (health.get("status") == "healthy" and health.get("releaseEntryState") == "EVALUATING"
            and session.get("status") == "OBSERVED" and session.get("partial") is False
            and session.get("lastOutcome") == "SCANNED"
            and type(session.get("evaluated")) is int and session["evaluated"] > 0
            and pause.get("paused") is False and pause.get("maintenance") is False
            and fresh(health["timestamp"], since, now)
            and fresh(session["lastCompleted"], since, now))


def wait_for_evaluation(since, seconds=180):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        try:
            health = get("health")
            if health.get("releaseEntryState") == "EVALUATING" and observed(
                    health, get("diagnostics/session"), get("trading/paused"), since, time.time()):
                return True
        except (OSError, ValueError, KeyError, TypeError, AttributeError, OverflowError):
            pass
        time.sleep(min(6, max(0, deadline - time.monotonic())))
    return False


if __name__ == "__main__":
    if not wait_for_evaluation(time.time()):
        raise SystemExit("No fresh unpaused strategy evaluation confirmed")
    print(json.dumps({"running_production_evaluating": True, "maintenance_released": True,
                      "checked_at": datetime.now(timezone.utc).isoformat()}))
