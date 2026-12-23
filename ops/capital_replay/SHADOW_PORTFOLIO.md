# Offline ORB opportunity study

Run from the repository root with an existing local directory of public chart data.

```sh
python3 ops/capital_replay/shadow_portfolio.py /path/to/tapes --step 5 --bps 10
python3 ops/capital_replay/shadow_portfolio.py /path/to/tapes --step 5 --bps 5
python3 ops/capital_replay/shadow_portfolio.py /path/to/tapes --step 1 --bps 10
python3 -m unittest discover -s ops/github-runner-probe -p 'test_shadow_portfolio.py'
```

The script reads the same Yahoo chart JSON files as `orb_portfolio.load`. It needs daily and requested intraday bars for every symbol in `orb_portfolio.SYMBOLS` plus the five-minute VIX file. It inherits the 2026-09-30 through 2026-12-21 intraday bounds, blackout dates and December 1 split. A missing file fails the batch. Output is aggregate JSON with a digest of the inputs. No network, account access, order submission, model updates or production configuration are involved.

## Study design

* Each symbol's first qualifying morning opening-range breakout (ORB) starts an independent hypothetical holding, using the prior-day trend and volume checks and VIX floor from the existing replay. Overlapping holdings are separate cases. This experiment cannot establish achievable portfolio returns.
* The decision is the first permitted point after at least 60 minutes with gross appreciation below 0.4%. A decline of 0.2% or more forms the loss cohort. Lunch, blackout dates, insufficient remaining time, stale context and protective exits prevent discretionary comparisons. The normal close and the 2026-11-27 early close both reserve the final 15 minutes.
* For both holdings and alternatives, `score` divides the cost-adjusted, volume-weighted relative move by a risk estimate. The 52 prior daily bars must align with SPY and have finite positive volume. Their last ten dates must match the ten most recent prior intraday dates. A session absent from both inputs cannot be detected through cross-checking. The relative move subtracts the mean SPY and QQQ 30-minute return from the symbol's 30-minute return, then multiplies by absolute net movement divided by path length. Relative volume divides first-half-hour volume by the median at that same time over the ten preceding sessions, capped at two. Subtract assumed round-trip costs and divide by the root sum of squared open-to-close bar returns over 30 minutes, floored at 0.001. This is an experimental rank, with no calibrated probability or profit forecast.
* A challenger must also pass the ORB filters, exceed both zero and the benchmark on raw returns, outrank both zero and the holding, and have correlation below 0.60 over 20 aligned prior daily returns. The best comparable rejected challenger is labeled separately only when none qualifies. The missed-positive and avoided-negative counters compare a hypothetical cash addition against holding. They do not count missing observations as opportunities.
* Features use only completed bars. At the next open each arm starts with a marked holding and an equal cash balance. Hold keeps the cash idle. Cash addition spends it while retaining the holding. Exit-only sells the holding. Switch sells and waits a full bar before investing only the net proceeds, provided the same alternative qualifies again. Otherwise it stays in cash. A gap triggering protective execution at the decision open is counted separately. Both purchases and sales incur half the specified round-trip cost. The holding's original entry cost is sunk across all arms.
* Each 15, 30 and 60 minute label uses the same candidate. Missing required future bars invalidate that horizon across all arms. Existing stop/target gap and same-bar precedence are preserved. Close-based tightening takes effect on the following bar. Positions remaining at the horizon are valued at the closing price less exit cost. Equal-weight daily means account for overlap within a day. Better/worse counts refer to individual cases. The worst daily mean is not a drawdown.
* Fractional model sizing, instantaneous open fills and assumed costs omit actual account eligibility, quotes, queueing, latency, settlement, partial fills and broker constraints. Incomplete bars and the short fixed universe can bias coverage. Neither the ranking nor rejected-case labels authorize any live action.

## Evidence from the local public tapes

The five-minute study had 40 early and 15 late sessions after blackouts. Of 23 modeled morning signals, only two comparisons qualified on one early day. There were no late-period comparisons. Under both five and ten basis points of round-trip cost, switch ranked first at 15 and 30 minutes and exit-only at 60 minutes. Adding from cash lagged holding at 60 minutes. The one-minute check covered 19 sessions and yielded no eligible pair. This sample offers no independent evidence for promoting any policy or changing capital limits. Additional disjoint sessions and execution-quality data are needed for validation.

## Encrypted observation companion

The runner adds a private `opportunities` section before encryption. It consumes only the existing shadow universe. It leaves public status, the observer request list, the bot, and order logic untouched. The section is optional and missing information is incomplete. Only snapshots collected before the next 5-minute boundary are eligible.

The observed model is deliberately simpler than the fixed-tape study. Each eligible snapshot records the first two positive candidates from the existing ranking, relative performance vs the mean SPY/QQQ return, 30-minute momentum, path efficiency, and a rejection reason for each candidate. A fixed 10 bp round-trip sensitivity is subtracted from the relative score. This is an assumed cost, not a quote. The observation has no multi-day history for relative volume or correlation. Do not mix the two evidence sets.

* For a single envelope, `retrospective_current_universe` reconstructs three distinct earlier choices from bar prefixes **conditional on the current target list**. Changing the universe during the session can bias these descriptive comparisons. They are not forward decisions.
* For forward verification in an authorized private environment, call `shadow_followup.compare_horizons(first, later)` on two already-decrypted snapshots. It verifies the original choice against its contemporaneous inputs, holds both names fixed and measures 15, 30 and 60 minutes from the next 5-minute open, deducting the assumed cost once. The later snapshot must be from the same session and feed. Missing, duplicate, invalid, unfinished or out-of-session endpoint bars cannot create a successful label. The proxy uses endpoints only and does not model the intraperiod path or prove a fill.
* This produces research observations only. It makes no orders, changes no risk limit, and supplies no signal to the live trading loop. No automatic decryption or transfer of owner keys is needed.
