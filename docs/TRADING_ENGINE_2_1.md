# Trading Engine 2.1 release candidate

Built from [2.0](https://github.com/ip888/algo-trading-platform/commit/ff0e2268834ab94bb0e2aa8da4a13af111ffa644). This candidate preserves the profile universe, whole-share protection, order sizing, risk caps, exit handling, SQLite schema and deployment workflow. It has not been deployed.

## Selection and execution

An ordinary long still needs an eligible base BUY, a completed matching intraday setup, the right direction of the benchmark and all execution checks. Existing exits, inverse hedges and dedicated scalps keep their routes. Ranking changes neither confidence nor size.

- In WEAK_BEAR require one of three confirmations. A VWAP reversal qualifies. A first opening range break qualifies with volume momentum. A trend continuation needs momentum and a rising benchmark. An isolated trend or spike cannot open a new ordinary long.
- In RANGE_BOUND prefer the same evidence when competing for capital. Other valid 2.0 confirmations remain eligible in a lower priority band. The original scores range from 0.60 to 1.00. Halving the lower band keeps it disjoint while preserving internal ordering. A hard veto removed profitable trades from the second basket without consistently improving smaller accounts.
- Keep held symbols first. Prefer current completed one-minute prices within the optimistic whole-share ceiling to unknown prices and prices above the ceiling. Actual affordability depends on funds, reserves, risk sizing, limit prices and broker checks at submission. No ticker or fractional capability is added.
- Use [Alpaca multi-symbol stock bars](https://docs.alpaca.markets/us/reference/stockbars) on the same IEX feed with raw adjustment. Stop before the current interval. Follow page tokens and reject an incomplete chain. Bound the request to one regular session. On unavailability keep the existing per-symbol reads. Request a deeper minute window only for sparse five-minute series. Repair a missing interval only from its five distinct, aligned, valid minutes. Keep every existing valid five-minute bar. Never fill forward. The minute used for a confirmation must reach at least its closing time.
- In a deterministic 14-symbol fixture a complete scan at a five-minute boundary takes two logical batch reads including SPY. The 2.0 cold-cache equivalent needs 14 minute tails plus 15 five-minute reads when SPY is separate. This comparison excludes all other strategy and broker reads, pagination, retry and fallback calls. It does not measure live latency.

## How to read session telemetry

Read `/api/diagnostics/session`. Counts can overlap. No symbol, account identifier or balance is included in the added fields.

| Group | Observation | Meaning |
|---|---|---|
| strategyGates | E2_WEAK_BEAR_QUALITY | An otherwise eligible ordinary BUY lacked weak-bear confirmation |
| strategyGates | E2_RANGE_DEFERRED | A continuation received lower range priority and remained eligible |
| scanInputs | WHOLE_POSSIBLE, ABOVE_CEILING, PRICE_UNKNOWN | Flat candidates assessed against the preliminary budget per scan |
| scanInputs | FIVE_REPAIRED | Symbol histories fully reconstructed for this scan, including SPY where applicable |
| scanInputs | BATCH_FAILED, SINGLE_READ | Failed batch operations and single-symbol minute reads during batch scans |
| scanInputs | LAGGED_MINUTE | Fresh minute price still predates the five-minute confirmation |

Continue to check completed cycles, entry bar events, E2_NO_DATA, BUY attempts and final rejections separately. Session totals may span releases. Compare changes over matched observation periods. More than 75 seconds between completed cycles can temporarily set the existing readiness check to BLOCKED. The candidate does not relax this check.

## Historical comparison

[Java 25 run](https://github.com/ip888/algo-trading-platform/actions/runs/53022281377/job/164178148285). The baseline reproduces the 2.0 confirmation rule on the same inputs and verifies the published original basket results. Both periods start after 50 warmup sessions and run from June 8 through September 25, 2026. The first basket contains AAPL, AMD, META, MSFT and NVDA on 76 common days. The second contains AVGO, C, INTC and TSLA on 77 common days. Excluded the entire AMZN and GOOG files after detecting 55 and 54 invalid bars including negative prices. No entries in the live universe changed.

Continuous net USD after 10 basis points round trip, with a 25% cap per position and four slots. Every account starts separately. Returns are simulated.

| Basket | Capital | 2.0 net | Candidate net | Trades 2.0 → candidate | Max drawdown 2.0 → candidate |
|---|---:|---:|---:|---:|---:|
| Original | 500 | 0 | 0 | 0 → 0 | 0 → 0 |
| Original | 1,000 | +0.22 | +0.22 | 9 → 9 | 0.310% → 0.310% |
| Original | 10,000 | −222.56 | −145.06 | 60 → 54 | 2.694% → 1.935% |
| Additional | 500 | −1.09 | −1.09 | 2 → 2 | 0.346% → 0.346% |
| Additional | 1,000 | −4.82 | −4.82 | 5 → 5 | 0.500% → 0.500% |
| Additional | 10,000 | −160.02 | −134.57 | 14 → 13 | 1.974% → 1.720% |

At 20 bp the two 10,000 models went from −342.35 to −261.05 and from −192.22 to −164.46. Both remain negative. At 10 bp, WEAK_BEAR went from −59.22 across eight trades to +16.27 across two in the original basket, and from −50.62 across two to −25.16 on one in the other. RANGE_BOUND was unchanged at −49.04 over four trades and +4.64 over three. There is no demonstrated gain in sideways trading. Fewer entries explain much of the difference.

The repository config.properties sets 25% fixed sizing, a 25% maximum and a 1% reserve. The pricing study and profile use the same WholeShareBudget.scanCeiling function. The configured model assumes all funds initially available, no leverage, the initial capital tier throughout, the same slot fraction on marked equity and no additional risk haircut. Environment overrides, existing commitments, actual stop risk and final checks may reduce the live amount.

For the configured 24.75% case, three slots provide initial ceilings of $123.75 and $247.50. At 10 bp the small-account trade counts and net results matched the corresponding 25% rows in both baskets. There is no evidence of better net returns at either small balance.

In the separate daily ETF check, SPY, XLF and XLE were the three names common to the configured main bullish list and the daily files. From January 2024 through April 23, 2025 there were 80 WEAK_BEAR and 55 RANGE_BOUND observations. XLF and XLE fit both initial ceilings on every one of those days using the recorded open plus 10 bp. SPY never fit. Historical prices may be adjusted. This does not establish tradable quotes, strategy eligibility or returns. No live symbols were added.

With three slots and a 19.4% cap (20% of equity after a 3% reserve), the 500 model made no trades on either basket. The 1,000 model made none on the original basket and five for −3.73 on the second at 10 bp. This sensitivity case approximates position limits only. It does not reproduce current account settings. The limited five-minute universe cannot establish actual live availability.

The same periods informed policy choice. This is not independent validation. Each basket acts as its own equal-weight market proxy. Session labels are scenarios, not historical SPY readings. Common exit assumptions and next-open fills are described in [2.0](TRADING_ENGINE_2.md). Neither historical test models actual IEX gaps, live slot timing, quotes, partial fills or every production exit. The additional daily ETF test estimates price coverage only.

## Reproduction

Run in `trading-backend` with JDK 25. The first command uses local fixtures. The second also needs access to the pinned CSV files.

```sh
mvn -B -ntp -Dtest=AlpacaBarBatchTest,SessionBarsTest,SessionDiagnosticsTest,RankedUniverseTest test
mvn -B -ntp -Dengine.audit=true -Drouting.audit=true -Dtest=HistoricalEngineAuditTest,DailyRoutingReplayTest test
```

The configured and smallerSlots runs separate the repository assumptions from the 19.4% sensitivity. Both are whole-share simulations.

Read ENGINE_20 as the baseline and COMBINED as the candidate. The older INCUMBENT and INTRADAY arms remain for research. Each continuous scenario is a separate run, so adding early and late results is incorrect.
