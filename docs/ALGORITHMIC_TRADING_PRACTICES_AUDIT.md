# Algorithmic trading practices audit

Research date: **2026-12-01**. Reviewed baseline: deployed main
`5c06c0d4f20b3f8a3615338f6aac0d58c853d211`, tree
`8171d5930da6ba6bd98c8764e5a168c990aa175a`.
Source inspection is not proof that every broker scenario has been exercised.
Later parallel changes need their own tests and observable acceptance evidence.

Scope: small-account, regular-session US equities, Java/Alpaca execution,
SQLite and GitHub/Fly. No credentials or private financial snapshots are included.

## Conclusion and evidence boundaries

The release has useful execution safeguards, but its source does not justify
continuous daily profitability or bounded realized losses in every market.
Trustworthy accounting, prices and order protection precede threshold optimization.

**Present** means visible in the inspected source; **partial** means a useful
control with an identified gap; **gap** means absent or defective in the reviewed
path; **unknown** requires external evidence. These labels do not certify legal
compliance. FINRA firm guidance [S2] is an engineering reference here, not a
finding that every member-firm obligation applies to this account.

| Practice | Baseline code evidence | Status / severity | Concrete acceptance |
| --- | --- | --- | --- |
| Mutation identity/reconciliation [S1] | `api/ResilientBrokerClient`, `persistence/TradeDatabase` entry/exit intents; order-ID checks in `api/AlpacaClient` | Present; live edge cases unknown | Timeout before/after acceptance, duplicate response and restart tests; no blind submission retry. |
| Native protection [S1] | `monitoring/PositionProtectionAuditor.hasSufficientBrokerStop`; whole-share clamp/bracket acknowledgement in `portfolio/ProfileManager` | Partial / HIGH | A bracket acknowledgement is not an active stop during partial parent fill. Track held/active legs and residual quantity; bound unresolved-parent handling. |
| Cancel/replace/sibling races [S1] | `portfolio/ExitEvaluator` terminal-zero-fill cancellation and PATCH tightening; live partial exits deferred | Partial / HIGH | Test partial TP, cancel/fill races, replaced IDs, rejected PATCH and sibling overfills; preserve protection during transitions. |
| Cash/fill/fee accounting | Actual fills in journals/close paths; `ops/FillReconciler`, `DailyCloseJob` | Partial / HIGH | Match exact intent/trade/cumulative quantity, handle corrections and reconcile broker equity. Unknown fees are not zero. |
| Backtest cash conservation | `backtest/BacktestEngine.run` subtracts purchase notional, then normal exit branches add only P&L | **Gap / HIGH** | Flat-price round trip restores initial cash minus explicit costs. Fix before optimizing this engine. It differs from `WalkForwardBacktestHarness`. |
| Complete order updates [S1,S5] | REST lifecycle polling; dashboard WebSocket is not broker trade updates | Gap / MEDIUM | Authenticated events, deduplication, reconnect acknowledgement and REST recovery; stream outage cannot disable reconciliation. |
| Fresh executable data [S3] | `AlpacaClient.getBars/getMarketHistory` use IEX, chronological ordering and strip forming daily bars | Partial / HIGH | Timestamp/session/feed provenance per decision. IEX is not consolidated NBBO. HTTP success does not establish freshness. |
| Spread/liquidity/cost budget | `execution/SmartOrderRouter` explicitly leaves quote API integration pending; selector has spread context | Gap / HIGH for short targets | Measure arrival spread, fill slippage and fees; no edge claim without conservative costs; reject stale/crossed/unknown quotes. Thresholds require observation. |
| Session calendar [S6] | `filters/MarketHoursFilter` hardcodes 2025–2027 holidays and 09:30–16:00 | Gap / HIGH | Actual calendar/clock, expiring cache, early closes; derive entry and flatten deadlines from actual close. |
| Concentration/correlation | Entry gate catches exceptions, but `CorrelationCalculator` skips failed symbols, pairs return list indices and treats unequal lengths/zero variance as zero; sizing fallback also zero | **Gap / HIGH** | Session-interval alignment, finite positive bars, adequate overlap and explicit unknown exposure. Keep concentration limits independent of noisy sample correlations. |
| Session loss/restart | `risk/CircuitBreakerState`, `RiskManager`, entry gates, persisted cooldowns | Partial / HIGH | Reconstruct baseline/trip state across restart, validate equity and include unrealized risk. Entry halt must not disable exits. |
| Earnings risk | Calendar path exists but `ProfileManager` warns feed can be inert; gap detector fallback | Partial / HIGH | Coverage/freshness per symbol; unknown is not “no earnings.” Gap detection cannot forecast an event. |
| Validation beyond paper [S7] | Safety/HTTP tests and replay with explicitly omitted live gates | Partial / HIGH | Deterministic faults, replay and ordinary authorized live observations; no special live trade to make acceptance green. |
| Overfit/selection [S8] | Walk-forward harness and before-time replay exist; not all live gates reproduced | Partial / HIGH | Log trials, predeclare chronology/benchmark/costs, avoid overlapping-label leakage, retain untouched test and perform ablations. Class name is not validation evidence. |
| Release governance [S2] | CI, maintenance/backup, immutable platform digest and stable cycle checks | Present; failure recovery still testable | Version/config attribution, segregated tests and limited exposure; no automatic risk increase. |
| Health versus correctness [S2] | Heartbeat, protection audit, blocked-entry recording and reconciliation | Partial / HIGH | Signal→gate→intent→order→fill→protection and equity/benchmark comparison. Heartbeat alone proves neither valid trading nor profitability. |

## Prioritized profitability experiments

1. Repair measurement before optimization: cash conservation, trade matching,
   fee coverage and time/version/market provenance. Distinguish no signal,
   intentionally blocked, rejected, pending and filled.
2. Quantify execution drag relative to the opportunity. Compare bounded entry
   limit/marketable-limit policies in replay/shadow observations. Urgent exit
   risk reduction has a different goal from entry price improvement.
3. Evaluate net expectancy, payoff, profit factor, drawdown/tail loss and exposure
   by regime/session/symbol, including no-trade days. Win rate alone is inadequate.
4. Measure whole-share feasibility and skipped opportunities without rounding up
   or raising risk. Partial scale-out and ATR sizing are hypotheses requiring
   holdout/ablation, not intrinsically profitable additions.
5. Use identical dates and declared costs for candidate/baseline; record failed
   trials, preserve an untouched final window and report sample uncertainty [S8].
6. Investigate deteriorating expectancy, drawdown, costs, feed coverage and
   reconciliation discrepancies. More trading or looser limits are not the
   default cure for underperformance.

No new alpha feature is asserted here to improve realized returns. Stops can
execute beyond trigger prices, while stop-limits can remain unexecuted [S4].
Halts, gaps and broker outages defeat a universal small-loss guarantee.
The objective is positive net expectancy with controlled exposure and explicit
failure responses, not a guaranteed profit every day.

## Primary sources opened on 2026-12-01

| ID | Original source | Relevant fact |
| --- | --- | --- |
| S1 | [Alpaca: Placing Orders](https://docs.alpaca.markets/us/docs/orders-at-alpaca) | Lifecycle states, bracket activation only after complete parent fill, sibling races, partial TP adjustments and PATCH support. |
| S2 | [FINRA Notice 15-09](https://www.finra.org/rules-guidance/notices/15-09), March 2015 | Controlled changes, independent tests, rapid disablement, limited pilots and monitoring/reconciliation. Used as engineering guidance, not legal advice. |
| S3 | [Alpaca: Market Data FAQ](https://docs.alpaca.markets/us/docs/market-data-faq) | Venue-specific IEX versus consolidated SIP; recent SIP access depends on entitlement. |
| S4 | [SEC: Stop, Stop-Limit and Trailing Stop Orders](https://www.investor.gov/introduction-investing/general-resources/news-alerts/alerts-bulletins/investor-bulletins-15), July 2017, updated August 18, 2026 | Stop trigger is not guaranteed execution price; stop-limit constraints may prevent execution. |
| S5 | [Alpaca: Websocket Streaming](https://docs.alpaca.markets/us/docs/websocket-streaming) | Trade/account/order events and subscription acknowledgement. |
| S6 | [Alpaca: US Market Calendar](https://docs.alpaca.markets/us/reference/legacycalendar) | Actual open/close times include early closures. |
| S7 | [Alpaca: Paper Trading](https://docs.alpaca.markets/us/v1.4.2/docs/paper-trading) | Simulation omits live queue position, latency slippage, impact and regulatory fees. |
| S8 | [Bailey/López de Prado: Deflated Sharpe Ratio](https://davidhbailey.com/dhbpapers/deflated-sharpe.pdf), author PDF July 31, 2014 | Trial selection and non-normality inflate naive performance evidence; trial count and uncertainty matter. |

## Follow-up correlation implementation in this branch

- Daily returns retain both NY session dates; only identical return intervals pair.
  Missing sessions cannot shift the arrays or match a multi-day move to one day.
- Missing/failed/invalid symbols, duplicate dates, non-finite values, zero
  variance and inadequate overlap raise an explicit unknown-exposure error.
- The coverage floor is ten common returns and at least 80% of the longer
  window. This is a conservative operational guard, **not** a statistical
  confidence claim. Historical-data freshness remains a separate requirement.
- The entry cap uses the configured threshold against a complete candidate row,
  rather than a summary list prefiltered at a hardcoded 0.7 threshold.
- Adaptive sizing no longer receives fabricated zero correlation from
  `ProfileManager.getMaxCorrelation`. Its caller must halt on unknown exposure.
- Inverse correlations retain the existing absolute-correlation policy.
- Market-order descriptions no longer promise full fills; no routing rule is
  otherwise changed.

Tests are deterministic source tests; the disconnected local host prevents local
execution after this edit. GitHub CI is the execution authority. A source change
is not accepted as operational until its complete integrated tests pass.
