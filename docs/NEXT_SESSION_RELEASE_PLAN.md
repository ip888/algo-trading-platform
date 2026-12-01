# Bot improvement plan — next-session release, November 30, 2026

The operator authorized implementation, tests, merge, deployment, restart and
production verification before the December 1 session. No manual broker order
or test trade is part of release verification. The ordinary bot resumes only
after health and persistence checks pass. Do not equate a healthy process with
verified future profitability or every real broker execution edge case.

## Immediate release

| Item | Implementation / acceptance |
| --- | --- |
| Durable broker intents | SQLite journal before submissions; no blind POST retry; restart reconciliation |
| Whole-share broker protection | Round the sized quantity down, never up; skip below one share; require native bracket acknowledgement |
| Confirmed accounting | Require filled status, matching SELL quantity and positive fill price before consuming; use actual fills in session P&L and records |
| Stop modification | PATCH the working stop; retain its OCO take-profit sibling; confirm the new price; never cancel protection just to tighten it |
| Partial exits | Live partial/runner proposals are deferred BEFORE canceling stops until durable partial execution is independently implemented |
| Cancellation races | Full TP/EOD paths require terminal zero-fill cancellation; broker quantity lookup failure preserves protective orders |
| Cooldown persistence | Forced exits persist post-loss state; profitable exits clear the persisted cooldown |
| Maintenance drain | Inspect actual deployed bytecode for heartbeat-after-cycle semantics; pause entries; await fresh profile-cycle completion; retain owner-bound /data marker across restart |
| Secrets | Known exposed legacy Fly bundle revoked; Actions credential remains usable; stage a random dashboard admin secret when absent |
| Autonomous release | Full CI, exact image artifact/digest, singleton update, consistent SQLite backup, persistent volume, always-on restart, three health samples, restore prior operator pause state |
| Public log privacy | Private financial snapshots and deployment-error excerpts are encrypted to the operator's public key |

Initial diagnosis verified an active, flat Alpaca account, no open orders,
SQLite integrity, working heartbeat and one existing Fly Machine. An old open
TRADIER record is inactive historical data; do not delete it or fabricate a
broker close/P&L. Current trading and reconciliation are Alpaca-only.

## Existing profitability plan: factual status

| Original item | Current state / next action |
| --- | --- |
| 1.1 Post-loss cooldown | Implemented; forced-exit persistence corrected in this release |
| 1.2 ATR-scaled stops | Implemented and tested, explicitly disabled by existing configuration after earlier overly wide-stop findings; retain that choice pending comparative evidence |
| 1.3 ATR-aware sizing | ATR mode is disabled; existing stop-distance risk-parity sizing is enabled; whole-share clamp now preserves the resulting budget |
| 2.4 Correlation cap | Implemented; unavailable exposure data blocks new entries |
| 2.5 Earnings blackout | Calendar gate exists but the configured Alpha Vantage feed is disabled; event-gap gate is active. A complete future-earnings calendar remains outstanding; do not label it fully operational |
| 2.6 Scale-out at 1R | Strategy calculation exists; live partial execution deferred to retain stop coverage. Needs a separate quantity-aware durable lifecycle and broker validation |
| 2.7 Time stop | Implemented; full exits remain supported |
| 3.8 Regime routing | Implemented; retain current thresholds for this safety release |
| 3.9 Open window | Enabled; current configuration is 45 minutes, so regular new entries cannot begin before 10:15 ET |
| 3.10 Circuit breaker | Implemented with daily-loss/portfolio protections; execution-based session accounting corrected |
| Evaluation and attribution | Requires actual observations, fees/slippage and sufficient samples; cannot be completed before the next opening or inferred from green CI |

The legacy multi-profile ProfileRebalancer placeholder is not on the current
single-Alpaca production path. Multi-broker stubs and capital redistribution are
not first-session release requirements. Changing strategy filters/position risk
without an evaluation would confound this safety release; evaluate those changes
separately using the existing profitability plan.

## Verification and remaining boundaries

Require exact-head CI (including HTTP wire tests and image build), private
production reconciliation, paused/flat maintenance preflight, verified backup,
deployed digest and original volume, healthy SQLite/Alpaca/heartbeat, then release
the maintenance marker and confirm the prior pause state. Do not issue a trade
just to make the deployment check green.

Native bracket legs activate after the parent fills; partial parent-fill gaps,
broker outages, halt/slippage scenarios and complete real-broker lifecycle
acceptance are not proven by simulated tests. All unverified conditions remain
explicit follow-up work. The first session must be observed through the bot's
existing safeguards and operational checks, without raising risk limits.
