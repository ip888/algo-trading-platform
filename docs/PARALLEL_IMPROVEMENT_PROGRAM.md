The operator requested parallel implementation of the complete improvement plan, an evidence-based audit of algorithmic-trading practices, and ongoing monitoring against market conditions. Production baseline is main 5c06c0d; preserve its normal operation while development proceeds in isolated branches.

## Parallel workstreams
- [ ] Execution: quantity-aware durable partial-fill/partial-exit accounting, restart recovery, protective-order lifecycle and early-close EOD integration. Atomic protection constraints remain explicit; disabled-by-default work is not live acceptance.
- [ ] Earnings: validated calendar ingestion, freshness/coverage, provider backoff and explicit unknown state. No invented provider access or subscription.
- [ ] Evaluation: actual account-equity/cash-flow/cost-aware metrics, benchmark comparison, uncertainty, temporal validation, backtest accounting fixes.
- [ ] Observation: read-only broker/SQLite/market snapshots, stale-data and reconciliation checks, encrypted financial reports, scheduled GitHub observation and operator watch.
- [ ] Practices audit: primary-source findings mapped to actual code, severity and acceptance; correlation alignment/unknown-data fixes.
- [ ] Risk review: circuit-breaker initialization, sizing caps, post-loss cooldown, ATR modes, concentration, time stop, regime routing, opening window and session calendar.

## Full original plan mapping
| Item | Owner | Acceptance |
|---|---|---|
| 1.1 post-loss cooldown | Risk | persistence/date/confirmed-fill tests |
| 1.2 ATR stops | Risk + Evaluation | budget invariants; existing disabled default retained until comparative evidence |
| 1.3 ATR sizing | Risk + Evaluation | no minimum floor above risk/cash caps; unknowns cannot bypass cap |
| 2.4 correlation cap | Practices + Risk | timestamp-aligned series; unknown never masquerades as diversification |
| 2.5 earnings blackout | Earnings | actual coverage/freshness/provider status; missing feed explicit |
| 2.6 scale-out | Execution | durable cumulative accounting and broker protection acceptance; no cancel/rearm gap |
| 2.7 time stop | Risk + Execution | confirmed full-exit accounting; exchange-session/EOD boundaries |
| 3.8 regime routing | Risk + Evaluation | deterministic gates + out-of-sample evaluation |
| 3.9 opening window | Risk + Observation | actual ET session calendar; preserve current45-minute window |
| 3.10 circuit breaker | Risk | same-day startup baseline, finite-equity guards, persisted-state review |

## Release gates
- Integrate completed agent commits; review cross-module behavior and migration compatibility.
- Pass Java, dashboard, operations and image checks on the exact candidate head.
- Keep unresolved broker/provider/data limitations visible; never mark empirical validation complete merely because code exists.
- Update Production only through the guarded existing pipeline when the release scope meets acceptance. Account must be flat; no cancel/forced liquidation to satisfy deployment gates.
- Verify exact platform image, original Machine/volume, consistent SQLite backup, broker reads and healthy completed cycles before restoring the prior pause.
- No manual broker test orders, no increased risk limits, no guaranteed daily-profit claims.

## Monitoring
Hourly weekday operator watch was created, with one post-session results report. Broker clock/calendar determines holidays and early closes. GitHub observation is being implemented independently of the open chat. Financial account data must stay private/encrypted; public logs expose only allowlisted status fields.

Current blocker classes: sufficient future live observations; complete trustworthy earnings source access; real-broker lifecycle evidence for partial fills/protective orders. Quantify and report these rather than fabricate completion.
