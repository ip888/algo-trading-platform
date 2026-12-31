# Daily indicator and routing audit

## Findings

The weak bear route uses MACD for momentum names and inverse ETFs. Strict mode skips other longs. A weak bull first checks Momentum for the whole long universe. Both optional weak bull fallback entries are disabled in the deployed configuration. A range normally tries two strategies and the order depends on the symbol. ORB has priority. A high-confidence MTF SELL or HOLD can return before daily evaluation. A missing index with a valid VIXY proxy supplies no evidence for the numeric low-VIX exceptions. The proxy price is never an index measurement. A daily MACD using settled closes can repeat the same answer until the next settled session.

- Use exactly ten changes for return and consistency. Use the same Momentum gates in diagnostics and decisions, including the extension check in deferral.
- Seed Wilder RSI and MACD once per input history. A flat RSI window is neutral. A 12/26/9 MACD needs 35 closes for two complete values. A rising positive histogram and an absolute threshold remain requirements on the strict path.
- A zero-width band cannot open a long. When the 50-session slope guard is applied, use two full windows. The standalone 20–49 bar band interface remains available. Live evaluation already requires at least 50 bars. A range MACD fallback now passes its directional and volume checks.
- Use a single completed SPY snapshot. Compare settled volume against its immediately preceding window. Use five complete changes over matching sector dates. Unchanged sectors contribute neutral weight. Preserve volatility freshness, unknown-data blocks and the high-volatility exit path.

## Reproduction

[Baseline run](https://github.com/ip888/algo-trading-platform/actions/runs/53000476313) and [corrected run](https://github.com/ip888/algo-trading-platform/actions/runs/53001133646). From trading-backend with the normal CI dummy environment and Java 25, use `mvn -B -ntp -Dtest=DailyRoutingReplayTest,MtfReplayTest -Drouting.audit=true -Dmtf.audit=true test`. Public data are pinned. No broker writes. No risk thresholds were fitted on the evaluation samples.

Daily rows use [SPY and eight sector ETFs](https://github.com/YidongEric/quant_strategy/tree/c8c8d173fea1fa1d238c8a9dbc0151d7d4c53e14/time-series-model/etf_data), January 2020 to April 23, 2025. The 1,334 sessions give 12,006 symbol-days. Use the prior close and at most 100 settled bars per strategy, the configured regime detector and a controlled fresh proxy to isolate the no-index path. Routed includes the daily guards without MTF. The separate strategy rows are independent screens. Study next regular open to close. The sample includes ETFs outside the current trade list.

Intraday rows use the [five-stock protocol](MTF_ENTRY_AUDIT.md) on June 8 to September 25, 2026, including MTF. Early ends July 31. Each fixed regime reuses 4,992 symbol-times. Count the first signal per stock-day. Measure next open to the close 60 minutes later. These scenarios use tick volume and omit the opening range window. Do not pool regimes or equate signals with orders.

## Results

Mean returns in basis points with assumed round-trip costs of 10 and 20 bp. These signal studies omit portfolio selection, broker fills and stop management. They show mixed results and no consistent positive edge after costs. The regime counts changed by one session from weak to strong bull. The 359 weak bear and 207 range sessions were unchanged in count. Keeping risk filters is warranted. Neither increased frequency nor improved averages establish profitability.

| Sample and path | Before count | After count | Before net 10 | After net 10 | After net 20 |
|---|---:|---:|---:|---:|---:|
| RANGE_BOUND early live | 9 | 8 | 2.15 | 0.50 | -9.50 |
| RANGE_BOUND late live | 14 | 17 | -15.92 | -17.39 | -27.39 |
| STRONG_BULL early live | 30 | 30 | 22.67 | 22.67 | 12.67 |
| STRONG_BULL late live | 62 | 63 | -8.58 | -10.43 | -20.43 |
| WEAK_BEAR early live | 9 | 8 | 35.80 | 34.59 | 24.59 |
| WEAK_BEAR late live | 25 | 26 | -31.20 | -24.58 | -34.58 |
| WEAK_BULL early live | 2 | 2 | -7.82 | -7.82 | -17.82 |
| WEAK_BULL late live | 3 | 3 | 4.56 | 4.56 | -5.44 |
| 2020-23 MACD20 | 1344 | 1346 | -10.86 | -10.71 | -20.71 |
| 2020-23 Mean | 224 | 224 | -17.67 | -17.67 | -27.67 |
| 2020-23 Momentum | 679 | 796 | -10.16 | -6.72 | -16.72 |
| 2020-23 Routed | 711 | 777 | -10.24 | -7.69 | -17.69 |
| 2020-23 Routed_RANGE_BOUND | 119 | 71 | -1.04 | -1.68 | -11.68 |
| 2020-23 Routed_STRONG_BULL | 69 | 76 | -1.57 | 3.33 | -6.67 |
| 2020-23 Routed_WEAK_BEAR | 41 | 41 | -46.73 | -55.46 | -65.46 |
| 2020-23 Routed_WEAK_BULL | 482 | 589 | -10.65 | -6.51 | -16.51 |
| 2020-23 WeakMomentum | 899 | 1080 | -9.69 | -6.41 | -16.41 |
| 2024-25 MACD20 | 371 | 388 | -13.49 | -14.14 | -24.14 |
| 2024-25 Mean | 77 | 77 | -14.91 | -14.91 | -24.91 |
| 2024-25 Momentum | 226 | 277 | -10.61 | -11.35 | -21.35 |
| 2024-25 Routed | 230 | 253 | -9.39 | -6.77 | -16.77 |
| 2024-25 Routed_RANGE_BOUND | 19 | 17 | -38.92 | -32.30 | -42.30 |
| 2024-25 Routed_STRONG_BULL | 26 | 38 | -16.05 | -27.82 | -37.82 |
| 2024-25 Routed_WEAK_BEAR | 19 | 21 | 0.42 | -3.54 | -13.54 |
| 2024-25 Routed_WEAK_BULL | 166 | 177 | -6.08 | -0.18 | -10.18 |
| 2024-25 WeakMomentum | 321 | 362 | -9.45 | -9.05 | -19.05 |

## Live interpretation

Session diagnostics expose strategyGates for evaluated flat entries and shadowStrategyGates for the independent long route. Counts describe individual component decisions before later vetoes. Fallback paths can record two components on the same evaluation. Read decisionReasons for final decisions and buyAttempts for submission attempts. Older rows contain no new counters. No raw ticker, account information or free-form reasons are added. Shadow observations cannot submit orders.
