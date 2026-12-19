# Capital-allocation comparison (offline only)

This is a deterministic, long-only, **allocation-isolation** harness. It requires only Python 3.10+ (standard library). It has no broker, account, database, network, order-submission, or production configuration interfaces. Use a locally authorized input tape. Do not publish private input tapes, identifiers, resulting financial statistics or secrets in public repositories.

```bash
# from repository root; existing Python discovery also finds this test
python -m unittest discover -s ops/github-runner-probe -p 'test_capital_allocation_replay.py' -v
python ops/capital_replay/capital_allocation_replay.py ops/capital_replay/synthetic.json
```

## Question being tested

How does an effective static allocation cap versus a configured cap change hypothetical gross capital usage for the **same chronological candidate decisions**, after applying identical cash, risk, gross exposure, position count, lot size, cost and gate constraints? Both variants size against total marked equity; neither is allowed to turn a minimum into a floor that violates the caps. The candidate arm can restore unused allocation capacity, not exceed configured risk limits or force entry. For the `FIXED` sizing case this can approximate replacing an unintentional additional cap with the configured cap. It does not reproduce the old live sizing function or the final Java implementation byte-for-byte; full replay and observed before/after sizing traces are required for those assertions. In particular, an upstream `requested_equity_fraction` must include any already-authorized sizing reduction (ML confidence, adverse regime, afternoon haircut, etc.); it is not overwritten by this harness.

The supplied values and event tape are intentionally invented and **not tuned for live trading**. They do not represent production holdings/account, settings, actual Alpaca fills, or recommendations for capital deployment. Increased deployment does not imply increased return: the fixture illustrates larger exposure and worse returns/drawdown with the configured-cap arm. Reproducible synthetic output (rounded):

| Metric | Static cap | Configured cap |
|---|---:|---:|
| Time-weighted gross exposure | 22.63% | 43.95% |
| Peak admitted modeled stop risk | 1.71% | 2.17% |
| Net modeled return | −0.785% | −1.113% |
| Max observed drawdown | 0.785% | 1.113% |
| Simulated entry / exit fills | 4 / 5 | 4 / 5 |

This deliberately adverse fixture demonstrates that the comparator does not presume increased deployment is profitable. It is **not** a prediction or recommendation for Alpaca Live.

## Input schema

JSON object:

- `source`: `synthetic` or `historical_candidate_replay`. Historical tapes must supply `provenance` describing privately held source and version/snapshot range. This field is a declaration, not automatic proof of data quality. A hash of the input file is emitted for reproducibility.
- `policy`: `initial_capital` (positive, model units), `configured_max`, `baseline_effective_max` (no greater than configured), `min_position`, `per_trade_risk`, `aggregate_risk`, `gross_limit`, `reserve` (all fractions 0–1), `spread_slippage_bps`, `fee_bps` (per side), `qty_step` (positive), `max_positions` (positive integer). Use the same policies for both arms, apart from the cap. For real evaluation use measured parameters from the exact candidate and baseline configuration as of each run; if they vary in time, split tests by unchanged policy regime or extend the tape/schema first.
- `timeline`: strictly ascending UTC timestamps `at` (`Z` or `+00:00`); contemporaneous `marks` keyed by instrument; absolute `pending_notional` and `pending_stop_risk` (must be available; do not assume zero in an incomplete private observation). Every held instrument and candidate must have a fresh mark at each step. Missing marks, timezone ambiguity, invalid/nonfinite prices and an unclosed final replay window are rejected. The caller must enforce data freshness, adjustment and exchange-session calendar; a timestamp alone does not authenticate a price.
- Optional `exits` array: id and `fraction` (0 < fraction ≤ 1) of remaining simulated quantity. Exit decisions are evaluated before entry decisions at each timestamp. Partial sales round down to the lot step; explicit final sale required to close the remaining modeled lot. The modeled exit uses a contemporaneous mark net of fees/slippage. No fill or actual order is implied.
- Optional `candidates` array: unique `id`, `symbol`, **strict boolean** `approved`, `stop` (positive and below entry mark) and `requested_equity_fraction` (0–1 before the effective-cap experiment). Preserve the actual decision order. Input approval must reflect eligibility before the tested allocation cap and must be known at that time; never reconstruct it from future returns. Ineligible candidates remain ineligible in both arms. Within each arm, duplicate holdings and excess position count are blocked. Model an independent position's exit even if a given arm had declined that entry.

At each entry, marks determine equity, and price plus modeled buy costs determines cost; each arm takes the smallest quantity from requested size, its cap, available nonleveraged cash less reserve and encumbrances, gross exposure cap, per-trade and remaining aggregate modeled stop risk. Risk includes modeled transaction-cost drag, and existing open risk uses the maximum of original unit cost and current mark against modeled net stop price. Candidate size is rounded down; if the result is below the minimum, skip. Checks use post-purchase equity to avoid cost-induced cap overruns. Market moves may cause outstanding positions to drift above the risk limit without new admission; the next entry cannot add risk past the limit. This is a *modeled stop risk*, not a maximum realized loss (gaps, outages and liquidity may cause much larger losses).

The output contains aggregate simulated-entry/exit counts, rejection reasons, marked gross exposure (time-weighted and peak), peak admitted modeled stop-risk fraction, modeled expense-adjusted returns, observed mark-to-mark drawdown, realized return and closed-position profit factor (null when no losses). It never outputs input trade rows or symbols. Use actual chronological marks dense enough to capture intraday drawdown; missing periods or retrospective exit choices bias the result.

## Required evidence for a release decision

1. Freeze exact baseline/candidate commit SHA and applicable private configs. Confirm the experimental cap change is the only changed parameter in an allocation-isolation comparison. Use authorized immutable replay tapes with rejected as well as accepted ex-ante candidates, decisions/prices/marks/stops, pending encumbrances, full exit/partial outcome sequence and UTC timestamps. Audit data provenance, chronological continuity, no lookahead, cash/buying-power units, rounding, holding/pending deduplication and split adjustments. Don't use an Alpaca live call to fill missing inputs; an owner-supplied authorized cache is acceptable.
2. Test several contiguous predeclared periods with a forward/held-out window; cover adverse trends, choppy/momentum conditions, spread/volatility variation, tradeable and untradeable candidates, partial fills/restarts, EOD and urgent exit. Stress fees/slippage and gap-through-stop exits. Compare the same risk budget and same ex-ante signal/cooldown criteria; report observation counts and missing data. No conclusion from a single synthetic tape or selected profitable session.
3. Verify hard constraints in the exact Java allocator and live-admission tests, including same-cycle cash/exposure reservation and fail-closed invalid/stale inputs. Run the full CI plus review. For strategy-level analysis, use the repository `WalkForwardBacktestHarness` with a verified local immutable cache and broker unreachable. Current `HistoricalBarCache.getOrFetch` may go to Alpaca if missing or unreadable; do **not** invoke until an offline-only read path is guaranteed. Also address known parity gaps: replay currently passes its cash variable to sizing/tier selection instead of total marked equity, and JavaDocs explicitly list missing sentiment/AI/correlation/PDT/inverse-ETF gates. The replay harness alone cannot prove production equivalence.
4. Compare utilization, opportunity admission, modeled returns net of costs, profit factor, expectancy, worst observed drawdown, stop-risk utilization, and distribution of rejection reasons, not just money deployed. Add same-risk baseline/candidate acceptance thresholds before looking at results; the project's `docs/PROFITABILITY_EVALUATION_PLAN.md` emphasizes improved profit factor with no worse drawdown. Insufficient or adverse evidence is not justification to increase risk/caps or activate a candidate. After simulator parity, use local mock/shadow decisions or other authorized nontrading validation before a live configuration change.
5. Model cannot verify execution protection, terminal/cancel states, server time, or deployment safety. Keep standard release gates and avoid live mutation; a green replay cannot substitute for fresh, authorized reconciliation or broker-side safety evidence.
