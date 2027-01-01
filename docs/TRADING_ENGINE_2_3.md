# Trading Engine 2.3 | Small-account entry and exit study

## Release decision

This is one candidate over main containing the 2.1 and 2.2 changes in order. Use the combined PR once. The component PRs do not need additional merges. There are no changes to production credentials or the deployment workflow. No experiment places orders.

The joint comparison rejected the independent mean-reversion entry with the adaptive exit. It triggered more trades, lost money before the additional friction on the final window and underperformed the baseline at both account sizes. The baseline itself had few observations and lost money in January and February 2025. Its positive March–May outcome does not establish persistent profitability.

### First experiment

Each cell below is net USD for a separate portfolio reset to the stated starting cash at the beginning of its time window. The additional cost model charges half on entry and half on exit. Fills and net refer to 10 bp round trip. Stress refers to 20 bp. The books size independently. Numbers of trades can differ at the margin.

#### October–December 2024 · 54 sessions

| Entry and exit | $500 fills | $500 net | $500 stress | $1,000 fills | $1,000 net | $1,000 stress |
|---|---:|---:|---:|---:|---:|---:|
| ROUTED/PROTECTED20 | 14 | 1.65 | 0.30 | 20 | 1.68 | -2.00 |
| ROUTED/ADAPTIVE | 14 | -1.29 | -2.64 | 20 | -4.97 | -8.65 |
| RECOVERY/PROTECTED20 | 23 | -1.81 | -4.29 | 32 | -3.95 | -10.34 |
| RECOVERY/ADAPTIVE | 24 | -0.50 | -3.10 | 33 | -0.68 | -7.30 |

#### January–February 2025 · 38 sessions

| Entry and exit | $500 fills | $500 net | $500 stress | $1,000 fills | $1,000 net | $1,000 stress |
|---|---:|---:|---:|---:|---:|---:|
| ROUTED/PROTECTED20 | 4 | -2.27 | -2.67 | 11 | -8.31 | -10.08 |
| ROUTED/ADAPTIVE | 4 | -1.87 | -2.27 | 11 | -8.23 | -9.99 |
| RECOVERY/PROTECTED20 | 29 | -7.04 | -10.07 | 45 | -23.14 | -31.78 |
| RECOVERY/ADAPTIVE | 30 | -5.72 | -8.85 | 46 | -19.20 | -28.09 |

#### March–May 2025 · 63 sessions

| Entry and exit | $500 fills | $500 net | $500 stress | $1,000 fills | $1,000 net | $1,000 stress |
|---|---:|---:|---:|---:|---:|---:|
| ROUTED/PROTECTED20 | 10 | 2.90 | 1.84 | 12 | 5.91 | 3.41 |
| ROUTED/ADAPTIVE | 11 | 1.81 | 0.64 | 13 | 4.52 | 1.79 |
| RECOVERY/PROTECTED20 | 84 | -10.00 | -17.38 | 102 | -26.55 | -47.66 |
| RECOVERY/ADAPTIVE | 81 | -8.74 | -17.71 | 100 | -22.34 | -44.55 |

The two crossed controls were added after the first comparison, for diagnosis only. All 96 original book summaries reproduced exactly. On the final window at USD 500, keeping the routed entries and changing only the exit reduced the result by USD 1.09. Changing just the entry reduced it by USD 12.89. At USD 1,000 those deltas were −1.39 and −32.46 respectively. The extra entries were the larger problem. For recovery entries, switching from the protected exit to adaptive reduced losses by USD 1.25 and USD 4.21. It did not make the combination profitable.

In March–May at 10 bp, the independent recovery entry with the adaptive exit lost USD 10.72 across 56 WEAK_BEAR trades at USD 500 and USD 24.21 across 64 at USD 1,000. RANGE_BOUND contributed positive USD 1.16 and USD 4.65 on only eight and nine trades. In January–February RANGE_BOUND lost USD 0.58 and USD 1.12. The sign is unstable. All regime labels refer to the entry instant.

On the final 63 sessions, recovery with adaptive exits paid USD 7.98 and USD 20.72 in modeled costs respectively. Adding those costs back to the same fills still leaves losses of about USD 0.77 and USD 1.62. A frictionless rerun could have different fills. Baseline outcomes were concentrated in URA, which alone contributed USD 3.83 and USD 7.89. Excluding those fills arithmetically would turn both totals negative.

Paired 95% descriptive intervals for the difference in net dollars at 10 bp were [−27.08, +1.96] and [−70.52, +7.87]. At 20 bp both intervals lay below zero. These are 2,000 circular resamples of five-session blocks on aligned daily P&L. They do not account for the search across policies. No claim of statistical significance is made.

## Method

* [Initial grid and chronological selection](https://github.com/ip888/algo-trading-platform/actions/runs/53039603602/job/164235543901) used public minute observations from [ggaddam/OHLCV-1m](https://huggingface.co/datasets/ggaddam/OHLCV-1m/tree/ef1551b11d8ee3e35c7521cf36deee155b43e77d/data), November 2023 through May 2025. Months before October 2024 warm up the moving averages. The in-repository minute reader uses US Eastern regular hours, UTC minute starts, actual SPY and sector history, and the existing regime detector with available VIXY observations. A proxy quote is never treated as the VIX index. The existing fallback level is 20. Scans without a known tradable proxy regime are excluded.
* The configured main long universe overlaps SPY, QQQ, GLD, XLF, XLE, XLP, XOP, URA and OIH. The other funds provide regime inputs only. Each complete symbol-session requires 78 consecutive five-minute windows. Within each window only observed minutes contribute. A missing full window removes that symbol-day. A missing SPY day removes the session. This full-day quality rule can select for liquidity with hindsight. OIH passed only 135 of 395 available days, including warmup. Results cannot be generalized to sparse tapes or treated as a live order history.
* The test uses completed bars, the normal multi-timeframe strategy manager on flat scans and its ranked routing for main BUYs. All entries fill at the next five-minute opening price. Current whole-share fit uses the opening account value and the last completed price. Actual sizing caps against both the signal close and opening fill, marked equity, free cash, the configured 1% reserve, per-position ceiling, three slots, and a USD 10 minimum. No margin or fractional orders. No new entries from 15:00 ET. Flatten at 15:45. A close-based 1.5% daily loss breach forces liquidation at the next open. Pause that symbol for two hours after a loss and 15 minutes after a win, measured from the end of its fill bar.
* Cash is reused only after the modeled sale. Stops win ambiguous intrabar touches, opening gaps can exceed the stop and resting targets are capped. The source tape is common to all alternatives. Changing the exit can change later entries and position sizes. This is a portfolio comparison. The matched-lot analysis is in [2.2](TRADING_ENGINE_2_2.md).
* Exclusions include short sessions, inverse and scalp orders, live news, full broker admission, changes to open orders, partial fills, actual spreads, taxes, variable slippage, settlement and some production sizing and signal exits. Vendor prices and corporate-action adjustments were not independently reconciled to broker executions. Use these results to reject weak hypotheses. Do not extrapolate daily income.

### Grid and selection

ROUTED uses a normal long BUY with an eligible ranked pick. QUALITY additionally requires regime-specific confirmation and recent range at least as large as the configured friction. CONFIRMATION uses eligible intraday evidence independently. RECOVERY requires the intraday mean-reversion proposal. The last two are research-only hypotheses that cannot override a live HOLD or SELL.

Five exits were crossed with those four entries. PROTECTED20 approximates a 1% stop, 1.5% target, +0.2% move to entry, trailing and four-hour losing-position timeout. DELAYED20 delays that move to +0.5%. SHORT_TARGET is a fixed 1% stop and 1% target. FLAT_HOUR uses a 1% stop, 1.4% target and a stalled-position timeout. ADAPTIVE scales the bracket and holding period using ranges observed before entry.

The fit window ranks only pairs with at least 20 fills on 10 active sessions in all four books. The score equally averages return less half the peak-to-trough drawdown fraction. Sparse routed pairs were ineligible even when their point estimates were better. The highest eligible score was negative. The selected pair was frozen before January 2025. Screening requires the same support, positive net dollars, improvement over the baseline and drawdown no greater than 3% in every book and period. The two later windows remained diagnostic even after the first failure. No replacement based on later performance was allowed.

## Forward extension

Before seeing the following ten months, the second comparison fixed QUALITY/PROTECTED_SHORT as the candidate. The entry requires the routed main BUY plus the existing quality test and range screen. The exit caps the profit objective at 1% while keeping the 1% initial stop, +0.2% move to entry, trailing and the losing-position time limit. Controls vary one leg at a time. The fixed bracket without trailing remains a sensitivity case only.

[Later minute files](https://huggingface.co/datasets/Ashutosh53/OHLCV-1m/tree/c3caa828b462249015462ef9a13f20271fe1b873/data) cover June 2025 through March 2026. July 2024 through May 2025 supply only prior indicator history for this extension. The later files have a different publication revision. No new optimization was run on them. The recorded FIT, VALIDATE and TEST labels in the forward rows mean consecutive reporting periods only.

### 208 subsequent sessions

Sums of three windows with cash reset at each boundary. Results are not compounded. Net, friction, pre-cost P&L and mean P&L per trade use the 10 bp books. Stress uses independent 20 bp books. All values in USD.

| Entry and exit | Account | Trades | Net | Friction | Before friction | Mean net per trade | Stress net |
|---|---:|---:|---:|---:|---:|---:|---:|
| ROUTED/PROTECTED20 | 500 | 42 | -1.46 | 4.14 | 2.68 | -0.0348 | -5.60 |
| ROUTED/PROTECTED20 | 1000 | 74 | -12.01 | 13.37 | 1.36 | -0.1623 | -25.37 |
| QUALITY/PROTECTED_SHORT | 500 | 35 | -0.68 | 3.50 | 2.82 | -0.0195 | -4.19 |
| QUALITY/PROTECTED_SHORT | 1000 | 63 | -8.86 | 11.43 | 2.57 | -0.1406 | -20.29 |
| QUALITY/PROTECTED20 | 500 | 35 | -0.59 | 3.50 | 2.91 | -0.0168 | -4.09 |
| QUALITY/PROTECTED20 | 1000 | 63 | -7.83 | 11.43 | 3.60 | -0.1243 | -19.26 |

The proposed combination reduced aggregate losses but failed the profitability screen. It underperformed the existing protected model for both account sizes in January–March 2026. The QUALITY-only control lost slightly less in aggregate than the paired change. With USD 500 the proposed model earned roughly USD 2.82 before USD 3.50 of modeled costs. At USD 1,000 it earned USD 2.57 before USD 11.43 of costs. In this sample, the gross advantage would cover only about 8.1 bp and 2.3 bp respectively at unchanged fills and position sizes. These break-even values are estimates, not measured execution charges.

In the last quarter at USD 1,000 the candidate produced −7.05 in WEAK_BEAR from 11 entries and +3.76 in RANGE_BOUND from two entries. Reducing the target did not solve the weak-bear losses. Keep the entry confirmation and existing production risk settings. Compare the model against entry-linked actual fills and spreads before considering any threshold change.

#### June–September 2025 · 84 sessions

| Entry and exit | $500 fills | $500 net | $500 stress | $1,000 fills | $1,000 net | $1,000 stress |
|---|---:|---:|---:|---:|---:|---:|
| ROUTED/PROTECTED20 | 27 | -2.64 | -5.31 | 39 | -7.49 | -14.73 |
| ROUTED/PROTECTED_SHORT | 27 | -2.70 | -5.37 | 39 | -6.91 | -14.16 |
| ROUTED/SHORT_TARGET | 25 | -6.10 | -8.03 | 37 | -9.91 | -16.66 |
| QUALITY/PROTECTED20 | 22 | -1.27 | -3.49 | 33 | -4.14 | -10.31 |
| QUALITY/PROTECTED_SHORT | 22 | -1.33 | -3.55 | 33 | -3.57 | -9.73 |
| QUALITY/SHORT_TARGET | 20 | -4.78 | -6.75 | 31 | -5.62 | -11.29 |

#### October–December 2025 · 63 sessions

| Entry and exit | $500 fills | $500 net | $500 stress | $1,000 fills | $1,000 net | $1,000 stress |
|---|---:|---:|---:|---:|---:|---:|
| ROUTED/PROTECTED20 | 6 | -1.33 | -1.88 | 12 | -4.16 | -6.16 |
| ROUTED/PROTECTED_SHORT | 6 | -1.33 | -1.88 | 12 | -4.81 | -6.80 |
| ROUTED/SHORT_TARGET | 6 | -1.20 | -1.75 | 12 | -7.27 | -9.26 |
| QUALITY/PROTECTED20 | 6 | -1.33 | -1.88 | 11 | -2.69 | -4.55 |
| QUALITY/PROTECTED_SHORT | 6 | -1.33 | -1.88 | 11 | -3.34 | -5.20 |
| QUALITY/SHORT_TARGET | 6 | -1.20 | -1.75 | 11 | -5.80 | -7.66 |

#### January–March 2026 · 61 sessions

| Entry and exit | $500 fills | $500 net | $500 stress | $1,000 fills | $1,000 net | $1,000 stress |
|---|---:|---:|---:|---:|---:|---:|
| ROUTED/PROTECTED20 | 9 | 2.51 | 1.59 | 23 | -0.35 | -4.49 |
| ROUTED/PROTECTED_SHORT | 9 | 1.78 | 0.87 | 23 | -2.69 | -6.82 |
| ROUTED/SHORT_TARGET | 9 | 0.95 | 0.03 | 21 | -10.02 | -13.85 |
| QUALITY/PROTECTED20 | 7 | 2.01 | 1.28 | 19 | -1.00 | -4.40 |
| QUALITY/PROTECTED_SHORT | 7 | 1.98 | 1.25 | 19 | -1.95 | -5.35 |
| QUALITY/SHORT_TARGET | 7 | 2.20 | 1.47 | 18 | -6.00 | -9.24 |

## Combined release contents

* 2.1 covers entry quality, whole-share scanning and data availability. 2.2 adds [exit attribution and strategy/regime diagnostics](TRADING_ENGINE_2_2.md) and corrects exit timing and local stop handling.
* 2.3 adds per-order dollar risk, target proceeds net of modeled friction and the two-outcome break-even win rate using wire-rounded levels. The two-outcome calculation assumes fills at those levels. Early exits, gaps and slippage can change actual results.
* BRACKET_EV uses previously closed fills from the same strategy family, underlying route, entry regime and initial stop/target distances, rounded to the nearest 10 bp. Groups may contain different symbols. The comparison uses original entry-reason levels, never the current trailing stop. Missing or malformed levels cannot supply matching history. The daily digest exposes openingBracketBps separately inside byStrategyRegime. Missing and sparse history are diagnostic states. Overlapping diagnostic counters must not be added as trades.
* No automatic order promotion, target override, extra production strategy or position-size increase in 2.3. Live entry and exit decisions retain the reviewed 2.1 and 2.2 changes. No new public service or database migration is needed. Preserve the current infrastructure, account checks, durable intents, broker protection and EOD liquidation.

## Reproduction

The complete [CSV](../trading-backend/research/etf_results.csv) includes all 112 original and crossed books plus 72 forward books. Each is one simulation, not a separate dataset. Monetary figures in the CSV use up to four decimal places. The tests read the CSV **after** completing all decisions, verify the exact key set, counts, net results, modeled friction and drawdowns, and fail on drift. The first grid and the follow-up controls are reported separately to avoid presenting an exploratory comparison as an independent optimization.

From trading-backend, use Java 25, Maven, Python 3.11 or newer, curl and the dummy broker environment in CI. Use an isolated temporary directory. The archive fetch is opt-in and downloads 29 months of public Parquet files. Each file is checked against the recorded SHA-256 before reading. Only a limited set of numeric rows is retained locally. Do not commit raw market files.

```bash
set -eu
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
python3 -m venv "$work/venv"
"$work/venv/bin/pip" install --only-binary=:all: --no-deps duckdb==1.4.4
"$work/venv/bin/python" research/etf_minutes.py "$work/bars" --forward
export APCA_API_KEY_ID=ci-dummy-key-not-valid
export APCA_API_SECRET_KEY=ci-dummy-secret-not-valid
export APCA_API_BASE_URL=https://127.0.0.1:1
mvn -B -ntp clean verify -Dengine.audit=true -Drouting.audit=true -Detf.forward=true -Detf.csv="$work/bars" -DargLine="-Xmx3500m"
```

Routine CI does not download historical archives. The research suite exercises a historical broker with no trading credentials. All 1,239 Java tests passed with no skips in the research run. The [full historical run](https://github.com/ip888/algo-trading-platform/actions/runs/53040617307/job/164238872709) records the inputs, measured output and test status.
