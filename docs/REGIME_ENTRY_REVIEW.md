# Entry decisions across market regimes

[Control](https://github.com/ip888/algo-trading-platform/actions/runs/53007680369) and [corrected logic](https://github.com/ip888/algo-trading-platform/actions/runs/53008128077) use the [same dates, symbols, cost assumptions and replay instructions](DAILY_SIGNAL_AUDIT.md). Both historical suites are opt-in. The regular build replays a deterministic fixture and checks the strategy boundaries without network access.

## Execution

* Apply strict weak-bear eligibility to breakout, scalp and direct signals too. Preserve the explicit inverse exception. Strong bear blocks ordinary long entries. No new inverse signal is enabled. High volatility prohibits every new entry. Unknown scans wait. Exit and stop checks remain independent.
* Keep the weak-bull and strong-bull strategy ordering. The scalp overlay applies only to HOLD. It cannot replace a qualified daily BUY with a different stop and target.
* Use ten price changes in each MTF momentum measurement. Require valid prices and positive evidence for volume confirmation. Use a complete 50-bar average as soon as it exists. Reject stale daily cache across a New York date change. Count bearish persistence inside the current session and reset on unknown observations.
* The simple mode now selects the list for the resolved regime and uses the same persistence clock. The dashboard reports the strategy regime separately from the portfolio trend. The VIX index can remain unavailable while the volatility proxy is usable.

## Historical comparison

The daily route produced 1,030 signals on both runs across 12,006 symbol-days. Intraday evaluation reuses 4,992 observations per scenario. The original four regimes use identical tapes in both runs. The corrected run also checks that no new ordinary long is emitted across 4,992 strong-bear and 4,992 high-volatility observations. These are forced scenarios on five stocks. They do not test inverse ETF returns or broker fills. An independent opening breakout test exercises all six regimes and verifies a held breakdown can still exit.

The first daily signal count by stock stayed at 25 in range, 34 in weak bear, 5 in weak bull and 93 in strong bull. In strong bull the early mean after 10 bp declined from 22.67 to 17.42 bp with the corrected lookback. The late mean stayed at −10.43 bp. No performance improvement is claimed.

## Experimental entries

Use the prior closed 15-minute bar, the most recent completed hour and prior settled days. The alignedLive screen requires price above the 15-minute SMA20 with less than 3% extension and an hourly close at or above the hourly SMA20. Independent candidates additionally require the daily trend, volume, intraday loss and weak-bear eligibility checks implemented in MtfReplayTest.

* scaled requires a positive rising daily MACD histogram above 0.1% of close and RSI between 35 and 65.
* recovery requires crossing back above the 15-minute SMA20 and the previous high with RSI between 35 and 65.
* retest requires two positive daily histogram readings and a bullish 15-minute bar touching its SMA20.

First signal per symbol and date, next open to 60-minute close. Early ends July 31. Net and worst are basis points after the indicated round-trip cost. Tick volume is a proxy. Repeated observations and overlapping scenarios cannot be added as independent trades.

| Regime | Period | Screen | First signals | Mean 10 | Mean 20 | Worst 10 |
|---|---|---|---:|---:|---:|---:|
| RANGE_BOUND | early | alignedLive | 8 | -18.57 | -28.57 | -92.91 |
| RANGE_BOUND | early | live | 8 | 0.50 | -9.50 | -42.07 |
| RANGE_BOUND | early | recovery | 3 | -36.32 | -46.32 | -57.81 |
| RANGE_BOUND | early | retest | 9 | 14.54 | 4.54 | -125.72 |
| RANGE_BOUND | early | scaled | 10 | -13.44 | -23.44 | -92.91 |
| RANGE_BOUND | late | alignedLive | 17 | -24.89 | -34.89 | -97.75 |
| RANGE_BOUND | late | live | 17 | -17.39 | -27.39 | -97.75 |
| RANGE_BOUND | late | recovery | 9 | -21.31 | -31.31 | -62.29 |
| RANGE_BOUND | late | retest | 25 | -33.85 | -43.85 | -214.87 |
| RANGE_BOUND | late | scaled | 18 | -26.96 | -36.96 | -97.75 |
| WEAK_BEAR | early | alignedLive | 8 | 17.07 | 7.07 | -92.91 |
| WEAK_BEAR | early | live | 8 | 34.59 | 24.59 | -42.07 |
| WEAK_BEAR | early | recovery | 1 | 0.98 | -9.02 | 0.98 |
| WEAK_BEAR | early | retest | 4 | 37.15 | 27.15 | -125.72 |
| WEAK_BEAR | early | scaled | 8 | -11.08 | -21.08 | -92.91 |
| WEAK_BEAR | late | alignedLive | 26 | -34.14 | -44.14 | -107.06 |
| WEAK_BEAR | late | live | 26 | -24.58 | -34.58 | -107.06 |
| WEAK_BEAR | late | recovery | 7 | -26.67 | -36.67 | -62.29 |
| WEAK_BEAR | late | retest | 21 | -38.70 | -48.70 | -214.87 |
| WEAK_BEAR | late | scaled | 12 | -34.06 | -44.06 | -97.75 |

None of these alternatives outperformed the incumbent in the later sample in either priority regime. The incumbent also lost money in this study after assumed costs. No alternative is used by the order path.

## Operational evidence

Use regimeRouting for the raw detector to effective strategy mapping, including any fallback into range. decisionsByRegime groups final DEC decisions, RULE component checks and isolated PROBE checks. The latter two can contain multiple observations per decision. MACD_BUY describes the component. MACD_RSI_HIGH, MACD_RSI_LOW, MACD_RSI_FADING, TREND_SMA20_DOWN, TREND_BELOW_SMA50, VOLUME_LOW, VOLUME_INVALID and INTRADAY_DOWN identify later vetoes. DAILY_CONFIRMED is still subject to further checks. The older samples have no new veto or raw-regime codes. Never count missing historic codes as evidence of approval.
