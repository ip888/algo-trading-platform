# Trading Engine 2.4 | Execution costs and ETF entry quality

## Decision

This release activates the combined ETF rules for live validation at the
owner's request. The historical result below remains negative after modeled
costs. Activation does not establish positive expectancy.

Only ordinary, first-position, routed Alpaca BUY signals in the main profile
for SPY, QQQ, XLF, XLE, XLP, XOP, URA, OIH and GLD are eligible. The configured
bullish list and inverse exclusions still apply. The historical EXPECTANCY
arm remains a research comparator with no veto. No forced order, higher size,
wider stop or relaxation of broker protection, loss limits or EOD exits is
authorized. Other strategies, adds and existing lots keep their own rules.

The live overlay uses the entry bands below, caps the existing target at
1% or 1.5% and tightens the initial stop to at most 1% from the reference.
Only an exact matching FAST lot defers the optional break-even move to +0.5%.
The rounded target must clear modeled costs using the higher of the reference
and rounded buy limit. This checks feasibility only. No forecast is inferred.
Session diagnostics distinguish candidate bands, stale data, bear, band and
target-cost rejections. Counters can overlap. Confirm an order with broker
evidence and reconcile its protection separately.

The exact ETF pick used to derive the entry assessment is checked again at the
last caller-owned step after durable-intent admission, regime and bar checks,
and preparation diagnostics, then inside the existing rate-limited broker
supplier before its delegate call. If the 120-second evidence interval expires,
only that never-submitted intent is released, using positive local veto evidence. No submission is inferred from
an intent, and ambiguous submitted orders retain their journal.

The intended ETF band is stored with the journal before submission. Recovery
requires matching client and broker order IDs, buy side, symbol, cumulative
quantity and average price against broker inventory; active partials retain a
provisional lot and do not receive finalized FAST classification. A subsequent
verified cumulative fill updates the same row without duplicating lots or
changing original protection levels; the guarded lot write and acknowledgement
of the exact intent commit in the same SQLite transaction. A verified canceled or expired
order with a positive partial fill records only the executed quantity. Unknown
or conflicting evidence remains unresolved and cannot create an anonymous lot
through the protective fallback. The local end-of-day audit accepts a smaller
closed lot only with its exact verified terminal entry identity; an active or
legacy partial remains unresolved, and the audit never releases the journal.
Broker protection and exit settlement are separate from entry reconciliation.
The existing urgent-exit settlement and native-parent proof still fail closed
for a terminal partial that lacks complete settlement identity. An exact BUY
fill that conflicts with the original risk levels remains held and generates
an explicit operator alert; automatic recovery/protection is not asserted.
No new target or anonymous ownership is invented. These cases require
operator reconciliation, not automatic journal release.
These checks are exercised using local
SQLite and synthetic broker observations, not live orders.

## Runtime calibration

Outside the regular session, a separate client reads at most 250 orders and
100 FILL activities, checks quantity and VWAP and requests up to 64 pre-order
IEX references. It rebuilds a rolling sample up to 90 days old after 16:15 ET
or on early startup before 09:00 ET. Each side requires five matches across
three sessions, at least 50% coverage and absolute weighted shortfall at most
100 bp. Market orders and limit buys are eligible. Resting sell orders remain
a separate benchmark. The round-trip rate is twice the larger of the configured
half-rate and either supported side's weighted shortfall. Missing references
cannot lower the configured baseline. A restart may reuse a valid snapshot for
up to five days. Raw evidence stays out of the repository.

Coverage is calculated within the strict common interior of the two bounded,
most-recent-first pages, with a common upper timestamp captured before either
read. Full pages may be truncated; their oldest timestamp and ties at that
boundary are excluded. Filled eligible orders without activities and unmatched
ETF activity groups count as unsupported candidates, on their respective sides.
Resting orders are kept out of the calibration when their type is known.
Coverage is limited to this bounded evidence, not a claim that all historical
executions were reconciled. Unmatched and rejected candidates cannot support an
estimate. The persisted coverage schema is version 2; restart will not reuse
legacy estimates calculated with the old denominator.

The health response reports the engine version, disabled strict expectancy
and calibration state. BOTH_SIDES, BUY_ONLY and SELL_ONLY identify supported
estimates. PENDING, NO_REFERENCE, INSUFFICIENT and STALE use the configured
rate. UNAVAILABLE can retain an unexpired estimate. Private aggregate costs
are stored under engine24:calibration. To roll back, revert the release via
the normal flat-account deployment procedure.

## Private execution evidence

The observation runner records `costs.execution` inside its encrypted payload.
It uses the existing read-only session orders and [Alpaca FILL activities](https://docs.alpaca.markets/us/docs/account-activities).
It groups executions by order ID, rejects duplicate activity IDs and checks
symbol, side, time, total executed quantity and volume-weighted price against
the order snapshot. A partial execution can be measured up to the reported
filled quantity. Repeated snapshots of the same order are cumulative. Use one
complete end-of-session snapshot per day, never sum the intraday snapshots.

| Execution | Benchmark | Interpretation |
|---|---|---|
| Market buy or sell, limit buy | Last bid/ask midpoint strictly before submission, at most five seconds old | Includes waiting and spread. Limit entry timing may bias this comparison. |
| Sell stop | Broker stop price | Includes gaps through the trigger. |
| Sell limit | Broker limit price | Improvement or shortfall versus the resting level. |

The monitor requests up to 12 [historical quotes](https://docs.alpaca.markets/us/reference/stockquotes-1)
per snapshot, after the existing checks, within the original read deadline.
IEX and SIP results must be considered separately. Missing, stale, crossed
or unsupported references leave explicit gaps. Only matched orders contribute
to the corresponding side, type and benchmark totals. The feed midpoint is a
proxy for the market at submission. The engine decision price may differ.
The account sample can include orders from other sources. No strategy or
round-trip attribution is inferred from the ticker alone.

For reference price R, quantity Q and execution VWAP F, adverse cost is
Q × (F − R) on buys and Q × (R − F) on sells. A negative cost means improvement.
The comparison charges R × Q × ENGINE_FRICTION_BPS / 20,000 on each leg.
Each group's weighted cost is 10,000 × total adverse dollars / total reference
notional. The reported spread is diagnostic. Adding it to midpoint shortfall
would count it twice. Realized fill P&L already includes execution prices.
Broker fees remain unreconciled.

The default 10 bp round trip and the 20 bp stress scenario remain assumptions.
This change includes synthetic execution tests and no private account data.
Calibration requires observed coverage and enough matched broker executions.

## Fixed hypotheses

All arms require the ordinary routed long BUY. An independent recovery signal
cannot turn HOLD or SELL into a new position. The benchmark and ETF use the
same completed five-minute intervals. The most recent six ETF high-low ranges
divided by their respective closing prices determine the band at entry.
These thresholds are experimental choices. A fund may change bands between
trades. An open trade keeps its original exit policy.

| Band | Mean range | Additional entry evidence | Exit policy |
|---|---|---|---|
| Quiet | Below 15 bp | Existing quality plus trend or confirmed momentum | 1% target, protect at +0.2% |
| Normal | 15 to below 40 bp | Existing quality | 1.5% target, protect at +0.2% |
| Fast | At least 40 bp | SPY up and confirmed momentum | 1.5% target, protect at +0.5% |

Confirmed momentum requires MOMENTUM and either TREND or an opening-range
breakout. The stricter WEAK_BEAR rule requires this confirmation and SPY up
in every band. All three exits use a 1% initial stop, trailing protection
and a four-hour timeout for flat or losing trades. Gaps can exceed the stop.

The model splits a round-trip cost of B basis points evenly between the two
notionals. At a gross return of G basis points, break-even requires
(1 + G / 10,000) × (1 − B / 20,000) = 1 + B / 20,000.
A positive net expectation therefore requires G strictly above B / (1 − B / 20,000).
The floors are 10.0050 bp and 20.0200 bp. A recent high-low range alone gives
no signed expected return.

* BASE keeps ROUTED/PROTECTED20. BEAR changes only weak-bear admission.
* ENTRY adds the band rules to BEAR. EXIT changes only the BASE exits.
* COMBINED applies both changes. EXPECTANCY additionally requires the historical
  mean signed gross return to clear the corresponding floor. It observes prior
  completed COMBINED trades by regime and band in the same account and cost
  scenario. A group needs 20 trades and 10 distinct sessions. History updates
  only after all arms finish the trading day and resets with each window.
  Sparse and below-cost counts refer to candidate scans before portfolio checks.
  A zero-trade book cannot demonstrate positive expectancy.

## Historical comparison

The combined changes reduced losses in aggregate but remained negative for
both account sizes at both cost assumptions. Keep the strict EXPECTANCY
filter out of live admission. It produced zero trades across all 16 books.
Most candidate scans lacked support. The few with enough history failed
the cost threshold. A wider research sample or a separately validated
estimate is needed before using this as a hard gate.

The 554 sessions include 121 in January–June 2020, 124 in January–June 2022,
248 in calendar 2025 and 61 in January–March 2026. The tables use sums of
the four independently reset windows in USD, without compounding.

| Arm | $500 trades at 10 bp | $500 net at 10 bp | $500 net at 20 bp | $1,000 trades at 10 bp | $1,000 net at 10 bp | $1,000 net at 20 bp |
|---|---:|---:|---:|---:|---:|---:|
| BASE | 106 | −9.52 | −19.97 | 175 | −46.94 | −80.68 |
| BEAR | 99 | −6.73 | −16.54 | 159 | −36.30 | −66.74 |
| ENTRY | 77 | −5.45 | −12.86 | 124 | −24.22 | −48.24 |
| EXIT | 106 | −8.07 | −18.52 | 174 | −45.59 | −80.00 |
| COMBINED | 77 | −4.44 | −11.85 | 124 | −22.19 | −46.58 |

### Weak-bear contribution and counterexample

At 10 bp, BEAR reduced WEAK_BEAR fills from 22 to 15 at $500 and from
42 to 26 at $1,000. P&L on those trades improved from −4.63 to −1.84 and
from −21.94 to −11.19. The 2020 window contributed no weak-bear trades in
either control, despite many weak-bear scans.

| Period | $500 BASE | $500 BEAR | $500 COMBINED | $1,000 BASE | $1,000 BEAR | $1,000 COMBINED |
|---|---:|---:|---:|---:|---:|---:|
| Jan–Jun 2020 | −5.08 | −5.08 | −2.70 | −15.13 | −15.13 | −8.48 |
| Jan–Jun 2022 | −3.60 | −1.73 | −1.00 | −17.52 | −10.96 | −6.32 |
| 2025 | −3.35 | −3.35 | −2.07 | −13.93 | −12.37 | −5.67 |
| Jan–Mar 2026 | +2.51 | +3.44 | +1.33 | −0.35 | +2.15 | −1.72 |

The second table is whole-portfolio net at 10 bp. In Q1 2026 BEAR alone
improved both books, while combining the changes underperformed BASE on
both. At $1,000 the BEAR improvement of 2.51 had a paired interval of
[−2.18, +8.31]. Under 20 bp that book lost 0.48. The evidence supports
continued observation of the weak-bear rule in isolation. It does not
justify promoting the full combination or assuming profitability.

The [CSV](../trading-backend/research/etf24_results.csv) contains all six arms
at both capital levels and both cost assumptions. Delta is relative to BASE.
The two bounds use 2,000 paired five-session circular block resamples of daily
dollar differences. These intervals are descriptive. The four windows are
independent account resets, and scenarios share market data. Calendar 2025
and Q1 2026 reuse periods seen in 2.3. The two earlier windows extend historical
coverage. No period is a live performance estimate.

The scan and cash rules follow 2.3, including whole shares, entry at the next
open, reserve, cooldowns and pessimistic stop ordering. The 11 preceding
months supply indicators for each window. The fixed present-day ETF list and
full-session data requirement can introduce selection bias. Missing SPY days
are excluded. Other ETFs require all 78 five-minute windows to participate.
VIXY serves only as the existing proxy. Sparse coverage, vendor adjustments,
unmodeled spreads and limited trade counts restrict interpretation.

## Reproduction

From trading-backend with Java 25, Maven, curl and Python 3.11 or newer,
use an isolated directory with enough bandwidth for 63 monthly Parquet inputs.
The adapter checks SHA-256 before extraction and retains only the selected
minute rows. Routine CI uses synthetic inputs and skips archive downloads.

```bash
set -eu
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
python3 -m venv "$work/env"
"$work/env/bin/pip" install --only-binary=:all: --no-deps duckdb==1.4.4
"$work/env/bin/python" research/etf_minutes.py "$work/bars" --cycles
export APCA_API_KEY_ID=ci-dummy-key-not-valid
export APCA_API_SECRET_KEY=ci-dummy-secret-not-valid
export APCA_API_BASE_URL=https://127.0.0.1:1
mvn -B -ntp clean verify -Dengine.audit=true -Drouting.audit=true \
  -Detf.forward=true -Detf.csv="$work/bars" -Detf.cycles="$work/bars" -DargLine=-Xmx3200m
python3 -m unittest discover -s ../ops/github-runner-probe
```
