# Trading Engine 2.2 | Exit attribution and entry economics

Candidate on top of #98. No production workflow changes. No orders are submitted by these studies.

## What the replay can establish

The 2.1 fixed bracket lost money on both baskets. Of 42 losing trades, 21 had a previously completed five-minute close above the break-even price after modeled friction. This is evidence of reversals. It does not identify an executable peak or prove that the BUY was sound. Other losing trades never showed a positive net close before their exit bar. A different exit cannot repair every entry.

We replayed 54 entries on 27 active days in A (AAPL AMD META MSFT NVDA, 76 complete common sessions) and 13 on 11 active days in B (AVGO C INTC TSLA, 77 sessions). Both use 8 June through 25 September 2026, after 50 sessions of warmup. They share calendar risk. Both have already been inspected during 2.1 development. The date split on 1 August is descriptive. Neither basket is a new independent holdout.

* Matched lots keep symbol, entry time, fill, shares and the baseline forced liquidation deadline fixed. A repeat of the fixed bracket must reproduce every exit timestamp and net result. Alternate lots can overlap. Do not treat their sum as a portfolio return.
* Books replay the same signal tape with separate cash, sizes, occupied slots, reentries and daily loss halts for each policy. Each large book starts with USD 10,000, four slots, 25% per name, a 1.5% close-based session loss halt and 15:45 ET flatten. Small books use the configured tier and whole-share scan ceiling.
* Both buy at the next open. A resting stop wins ambiguous intrabar touches. A gap through the stop takes the opening price. Target fills are capped. Time decisions and trailing updates use completed bars and first affect the next bar. Friction of 10 or 20 basis points round trip is split equally between the actual entry and exit notionals.
* Peaks use previously completed closes only, excluding the entire exit bar. The follow-up field compares the opening mark 30 minutes later where available before or at the same deadline. It ignores intervening orders and is diagnostic only.

## Results

USD net change, rounded to cents. Matched columns use 10 bp. Saved and lost count sign changes versus the fixed exit across both baskets. The last four columns are independent books.

| Policy | Matched A | Matched B | Saved | Lost | A 10 bp | B 10 bp | A 20 bp | B 20 bp |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| FIXED | -145.06 | -134.57 | 0 | 0 | -145.06 | -134.57 | -261.05 | -164.46 |
| TIGHT_STOP | -192.27 | -163.95 | 0 | 5 | -171.69 | -223.22 | -294.18 | -262.40 |
| SHORT_TARGET | -80.53 | -120.62 | 4 | 0 | -94.03 | -120.62 | -233.05 | -150.52 |
| FLAT_HOUR | -138.91 | -91.26 | 7 | 9 | -196.88 | -77.17 | -333.20 | -118.30 |
| BREAK_EVEN | -200.07 | -127.85 | 0 | 16 | -225.16 | -169.75 | -361.29 | -211.02 |
| VIX12 | -199.28 | -122.00 | 7 | 14 | -209.77 | -175.75 | -371.28 | -221.73 |
| VIX20 | -210.11 | -89.92 | 4 | 14 | -185.88 | -110.49 | -329.63 | -154.07 |
| PROTECTED12 | -238.03 | -162.03 | 3 | 16 | -263.40 | -214.46 | -414.77 | -260.42 |
| PROTECTED20 | -201.34 | -127.85 | 0 | 15 | -230.20 | -174.51 | -358.96 | -215.77 |
| DELAYED20 | -30.10 | -161.05 | 0 | 4 | -81.04 | -183.80 | -211.60 | -222.89 |
| ADAPTIVE | -134.61 | -128.54 | 4 | 8 | -171.31 | -147.28 | -311.94 | -190.84 |

### Interpretation

* FIXED uses a 1% stop and 1.4% target. TIGHT_STOP changes just the stop to 0.75%. SHORT_TARGET changes just the target to 1%. The shorter target saved four losers, but its improvement depended on a small number of trades. In the earlier segment it lost an extra USD 8.42 on B. Its advantage also did not carry over to the smaller accounts.
* BREAK_EVEN moves the stop to the entry price after a close at least 0.20% higher. It turned 16 of the 25 baseline winners into net losses and rescued no losers. Some original losses got smaller. An exit at entry still pays friction. A blanket change to the trigger would be premature.
* FLAT_HOUR releases positions inside ±0.4% from minute 60 and non-winners at 240 minutes. It helped both sets of matched entries. Released cash made A worse. Of the 21 losing fixed exits with a positive earlier net close, 14 exited at end of day and seven hit the stop.
* VIX12 and VIX20 use fixed volatility scenarios with stops of 0.78% and 1%, targets of 0.90% and 1.50%, early break-even and the timed exit. PROTECTED12 and PROTECTED20 defer the one-hour release, keep the four-hour losing-position limit and hard target, and include 1.2% trailing tightened to 0.5% at +1%. DELAYED20 changes only the protected 20 trigger to +0.5%. It helped A and hurt B.
* ADAPTIVE uses up to six preceding high-low ranges divided by their closes. The stop distance is capped by the original risk budget and the target by the original target. Trailing starts after a close clears twice the mean range and at least 0.4%. Non-winners get 45 or 90 minutes according to volatility, with a 180-minute limit for gains below 0.2%. It reduced matched losses but worsened both large books at both friction levels. Keep this alternative in research and measure live marks. Do not relax protection based on a retrospective optimum.

These are counterfactual policies. The baseline belongs to the 2.1 simulator. A basket proxy supplies the benchmark and entry regimes. Actual SPY, VIX, spreads, partial fills, broker order linkage, signal SELL, changing regimes after entry, real latency and intra-bar sequencing were unavailable or omitted. The protected variants approximate a subset of production behavior. Only three fixed trades were labeled WEAK_BEAR and seven RANGE_BOUND. No robust regime-specific threshold follows from this sample.

## Capital and strategy diagnostics

USD book change at 10 bp. RANKED keeps the fixed exits and applies the capital priority to the existing decision tape. It uses the prior closed five-minute price and a start-of-session ceiling as proxies for the current minute and buying power.

| Variant | A 500 | B 500 | A 1,000 | B 1,000 | A 10,000 | B 10,000 |
|---|---:|---:|---:|---:|---:|---:|
| FIXED | 0.00 | -1.09 | 0.22 | -4.82 | -145.06 | -134.57 |
| SHORT_TARGET | 0.00 | -1.09 | -1.19 | -4.82 | -94.03 | -120.62 |
| ADAPTIVE | 0.00 | -0.88 | -3.26 | -3.87 | -171.31 | -147.28 |
| RANKED | 0.00 | -1.09 | 0.22 | -4.82 | -145.06 | -134.57 |

The ranking did not change the result on these tapes. On A the USD 500 model had no fills. A separate daily routing check on the 2024–25 subset had 328 openings. Of the three configured bullish symbols with overlapping data, XLE and XLF fit both small budgets on every observed opening. SPY fit neither. Those historical prices may be split adjusted. This is an affordability check only.

The production code in this candidate keeps held positions first, uses only configured names and reorders fresh, affordable candidates by setup quality, whole-share fit, recent dollar turnover and range relative to friction. Above 0.1% participation in mean five-minute dollar turnover, priority decreases. Unknown prices and recent fractional rejects keep their existing treatment. Existing sizing, cash refresh, risk and order authorization remain authoritative.

Expected value uses the prior 90 days of closed fills for the broker before the current five-minute bucket, grouped by actual signal family, underlying route and entry regime. The structured regime takes precedence over legacy reason text. Missing attribution never inherits the profile default. Each observation contributes fill P&L divided by entry notional in basis points. The incremental cost stress is half the configured round-trip basis points on each leg, scaled by that leg's notional. Actual fill slippage is already in fill P&L. ENGINE_FRICTION_BPS defaults to 10 for additional stress and ranking. It is a modeling assumption. Per-candidate dollars use final proposed notional. No history means no estimate.

The walk-forward check fits each basket separately on prior sessions only. Across 67 proposals with historical fills, 20 had no matching history and 47 had sparse history. None met the descriptive minimum of 20 fills across 10 exit dates. This minimum is a coverage flag, not statistical significance. EV does not veto an order or increase size. Daily digests include byStrategyRegime, fill counts, wins, losses, realized P&L and 10/20 bp sensitivity. Session diagnostics aggregate EV coverage separately from rejections.

## Runtime and validation

* The losing or flat hold check now fires at the configured duration, eliminating whole-hour truncation followed by strict greater-than. A newly raised bearish floor cannot exceed its triggering price. An unresolved durable timed sale stops further discretionary attempts for the symbol in that pass.
* ENTRY_EV and EXIT_COMPARISON report proposed economics and an alternative bracket when eligible. EXIT_PATH records sampled gross excursions and drawdown from observed peaks on matched broker marks. The series resets on changed entry, quantity, clear or process restart. Urgent exits take precedence. These marks are neither continuous extrema nor confirmed exit fills.
* No change to the default live target, break-even trigger or stop distance. Before revisiting them, compare entry-linked fills with the sampled paths, actual costs and a separate time period, especially small-account ETFs in both underrepresented regimes.

Run in trading-backend with Java 25, dummy broker credentials and the broker base URL pointed at an unreachable local endpoint. The research tests read pinned public historical CSVs. Ordinary CI keeps them opt-in.

```sh
mvn -B -ntp clean verify -Dengine.audit=true -Drouting.audit=true
```

HistoricalEngineAuditTest emits EXIT22, BOOK22 and EV22. DailyRoutingReplayTest emits ETF_FIT. The simulator assertions verify exact fixed-lot reproduction and unchanged fixed portfolio cash. The pinned inputs and validation filters live alongside those tests.

[Full research run](https://github.com/ip888/algo-trading-platform/actions/runs/53037665442/job/164229156210) on 8f751d3 enabled both opt-in suites. All 1,230 Java tests passed with zero skips. The final source restores the network-dependent opt-ins.
