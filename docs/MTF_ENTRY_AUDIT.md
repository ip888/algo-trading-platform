# MTF entry audit

## Decision

Keep the current execution rules while collecting paired, non-executing measurements. The alternative cannot place an order, add to a position, or affect exits. Do not infer a missed trade from an MTF return alone.

## Mechanism

With a one-chart quorum the primary always matches itself. The confidence formula starts at 0.50, adds 0.20 for alignment and up to 0.30 for absolute distance from moving averages, including opposing moves. With nonzero deviation, a recommendation usually crosses the configured 0.70 threshold. A HOLD or SELL can therefore return before the independent regime strategy runs. Conversely, the strong bullish shortcuts can override a weak entry chart. These are different failure modes.

The candidate uses complete 15-minute, hourly and daily evidence. A bearish chart vetoes a new long. An extended 15-minute chart also vetoes it. A bullish entry requires another bullish signal. A neutral entry requires recovery to the 20-bar mean, less than 3% extension, a supporting longer chart and no extended bullish longer chart. Neither path may trigger a direct buy or a relaxed MACD threshold. Both require the existing independent regime strategy and its applicable trend, volume, intraday and RSI checks.

## Protocol

The replay reads pinned public 5-minute OHLCV samples from [getdata-finance on GitHub](https://github.com/getdata-finance/msft-5m-ohlcv-stocks-historical-data/tree/44fd54ed2e95a257a251337fe711f0940202223b) for AAPL, AMD, META, MSFT and NVDA. Each pin is in MtfReplayTest. Volumes are rounded tick counts. They do not measure shares traded. Discard incomplete regular sessions, including one MSFT day. Aggregate to 15-minute, clock-hour and daily bars. Use at least 50 prior complete sessions. This includes the initial ramp to longer indicator windows. No current daily close is visible.

For each of four fixed regimes, evaluate the same 4,992 symbol-times, 13 checks per ticker-day between 11:45 and 14:45 ET from June 8 through September 25, 2026. Use the actual StrategyManager, DecisionCycle and replay broker. Baseline and no-MTF reference have independent strategy state. Check the alternative's pre-veto BUY against the independent reference at every step. Exclude ORB by time. The four scenarios reuse observations. They cannot be added together.

For each arm take the first qualifying observation per ticker-day. Measure the next five-minute bar's open through the close of the twelfth bar, 60 minutes later, with assumed round-trip costs of 10 and 20 basis points. No portfolio constraints, execution model, intrabar stops, regime reconstruction or broker submissions. The August split is a chronological sensitivity check. Both portions were inspected during development, so neither is an untouched validation set.

## Findings

[Scenario run](https://github.com/ip888/algo-trading-platform/actions/runs/52879749902) on commit 87f70cf0. The incumbent issued an early MTF HOLD 1,925 times and SELL 1,064 times per scenario. The no-MTF control returned BUY on only 178 of these events in range, 215 in strong bull, 121 in weak bear and 17 in weak bull. No-MTF also loses entries because the incumbent uses high confirmation to relax some thresholds. Removing MTF is not a one-way change.

The first version required both longer charts on a neutral recovery and retained the incumbent's strong-confirmation option. It added zero BUY observations. The revised version added 28, 57, 42 and 10 per respective scenario, while removing other entries. In the later slice, its mean after 10 bp was negative in three regimes. Weak bull had only three first signals. No change demonstrated a stable advantage.

In the table, live means the incumbent algorithm on historical input, free is the no-MTF control, candidate is the alternative and added is the first candidate-only signal per ticker-day. Added may overlap ticker-days already counted by the incumbent at a different time. No additions occurred in late weak bull. Gross, net and worst are in basis points. Early ends July 31. Wins use the 10 bp assumption.

| Scenario | Period | Arm | Signals | First | Wins | Mean gross | Mean net 10 | Mean net 20 | Worst net 10 |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|
| RANGE_BOUND | early | added | 23 | 4 | 3 | 15.27 | 5.27 | -4.73 | -53.37 |
| RANGE_BOUND | early | candidate | 73 | 8 | 4 | 5.89 | -4.11 | -14.11 | -53.37 |
| RANGE_BOUND | early | free | 194 | 16 | 8 | 2.74 | -7.26 | -17.26 | -172.04 |
| RANGE_BOUND | early | live | 95 | 9 | 5 | 12.15 | 2.15 | -7.85 | -42.07 |
| RANGE_BOUND | late | added | 5 | 2 | 1 | 46.50 | 36.50 | 26.50 | -19.69 |
| RANGE_BOUND | late | candidate | 91 | 11 | 3 | -4.11 | -14.11 | -24.11 | -70.94 |
| RANGE_BOUND | late | free | 209 | 17 | 7 | 8.67 | -1.33 | -11.33 | -70.94 |
| RANGE_BOUND | late | live | 130 | 14 | 3 | -5.92 | -15.92 | -25.92 | -70.94 |
| STRONG_BULL | early | added | 35 | 5 | 3 | 16.00 | 6.00 | -4.00 | -53.37 |
| STRONG_BULL | early | candidate | 94 | 10 | 6 | 20.28 | 10.28 | 0.28 | -53.37 |
| STRONG_BULL | early | free | 184 | 15 | 10 | 34.16 | 24.16 | 14.16 | -42.07 |
| STRONG_BULL | early | live | 288 | 30 | 18 | 32.67 | 22.67 | 12.67 | -163.23 |
| STRONG_BULL | late | added | 22 | 7 | 1 | -12.90 | -22.90 | -32.90 | -66.99 |
| STRONG_BULL | late | candidate | 227 | 31 | 7 | -11.89 | -21.89 | -31.89 | -110.58 |
| STRONG_BULL | late | free | 485 | 41 | 14 | 5.77 | -4.23 | -14.23 | -97.75 |
| STRONG_BULL | late | live | 609 | 62 | 22 | 1.42 | -8.58 | -18.58 | -107.06 |
| WEAK_BEAR | early | added | 28 | 4 | 3 | 19.51 | 9.51 | -0.49 | -53.37 |
| WEAK_BEAR | early | candidate | 60 | 6 | 5 | 22.90 | 12.90 | 2.90 | -53.37 |
| WEAK_BEAR | early | free | 125 | 10 | 7 | 41.61 | 31.61 | 21.61 | -42.07 |
| WEAK_BEAR | early | live | 83 | 9 | 7 | 45.80 | 35.80 | 25.80 | -42.07 |
| WEAK_BEAR | late | added | 14 | 5 | 1 | -9.12 | -19.12 | -29.12 | -66.99 |
| WEAK_BEAR | late | candidate | 136 | 22 | 4 | -25.24 | -35.24 | -45.24 | -110.58 |
| WEAK_BEAR | late | free | 331 | 28 | 9 | -6.91 | -16.91 | -26.91 | -97.75 |
| WEAK_BEAR | late | live | 252 | 25 | 6 | -21.20 | -31.20 | -41.20 | -107.06 |
| WEAK_BULL | early | added | 10 | 1 | 1 | 10.98 | 0.98 | -9.02 | 0.98 |
| WEAK_BULL | early | candidate | 11 | 1 | 1 | 15.51 | 5.51 | -4.49 | 5.51 |
| WEAK_BULL | early | free | 25 | 2 | 0 | -7.07 | -17.07 | -27.07 | -21.14 |
| WEAK_BULL | early | live | 13 | 2 | 1 | 2.18 | -7.82 | -17.82 | -21.14 |
| WEAK_BULL | late | candidate | 34 | 3 | 1 | 14.56 | 4.56 | -5.44 | -46.06 |
| WEAK_BULL | late | free | 39 | 3 | 1 | 14.56 | 4.56 | -5.44 | -46.06 |
| WEAK_BULL | late | live | 34 | 3 | 1 | 14.56 | 4.56 | -5.44 | -46.06 |

## Reproduction and live interpretation

From trading-backend with Java 25 and the usual test credentials, run `mvn -B -ntp -Dtest=MtfReplayTest -Dmtf.audit=true test`. To supply five local CSVs instead, pass `-Dmtf.csv=/path/to/tapes` using the same SYMBOL_5m.csv names and UTC datetime,open,high,low,close,volume format. The ordinary test suite needs no external prices.

In the session diagnostic, `mtfShadow` is separate from actual decisions, attempts and rejections. Keys use route, outcome and incumbent result. For example, `RECOVERY_BUY_LIVE_OTHER` means a new candidate signal, while `BEARISH_FILTERED_BUY_LIVE_OTHER` means an independent regime BUY vetoed by the alternative. HOLD includes any non-BUY regime output. An empty map means no observations. These are per-evaluation counts, not unique ticker-days or realized returns. Only flat closed-bar long candidates reaching MTF are covered. No additional broker reads. Shadow logs carry the MTF_SHADOW_ONLY marker. Inverse ETFs, strong bear, high volatility and held positions are outside scope.

Re-evaluate on fresh sessions with actual regime labels, share volume and executable price data before considering any change to live routing. Confirm the direction of results under both cost assumptions and inspect missing-data rates and downside tails.
