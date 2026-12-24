# Release ABC · Capital allocation

## Trading path

The single live Alpaca main profile starts an independent IEX pricing reader with the verified session calendar. The B rank uses the same six completed five-minute bars for every target and both benchmarks. Existing holdings retain exit priority. Missing rank data preserves normal profile processing. The separate scan-cache observer below reports coverage only.

C trains the existing daily-weighted 30-minute estimator on prior IEX sessions with verified calendar endpoints. It reads at most 5,000 bars per instrument and uses at most 90 calendar days. The 20-date minimum applies independently to each forecast group. The model is rebuilt after restart. It does not import development tapes or private account snapshots. Ranking needs complete windows, including the benchmarks. A missing forecast prevents discretionary rotation. Only regular strategy BUY signals enter the alternative set. Scalp and protective decisions retain their own paths.

The profile checks the book during the first minute after a completed interval, uses two consecutive observations, and applies the configured entry cutoff, liquidation deadline, minimum hold and existing risk controls. Live comparisons use the doubled development cost assumption of 10 basis points per side and a correlation deduction of at most one such cost. The projected sizing pass estimates capacity after one sale. Only the regular entry evaluator and fresh cash sizing can authorize an actual bracket order. A selected purchase has a hard share ceiling and a limit price. No margin expansion or risk cap increase.

The profile atomically claims a monotonic observation window in the existing SQLite bot_state table before a discretionary action. A protected exit requests an amendment of the original target with its stop retained. Replacement requires the full matching amended target execution, zero execution of the stop, successful ledger close and the next refreshed frame. An acknowledgment alone never funds a purchase. Losing an in-memory ticket on restart abandons that substitution. Existing order journals still require reconciliation. A claim can be consumed without a fill. Logs distinguish a decision and amendment status from a confirmed execution.

## Evidence boundary

The earlier studies below concern the offline policy. The live adapter, timing, market depth, fills and combined portfolio performance have no prospective validation yet. The 60-session and 100 independent decisions per hypothesis research requirements remain outstanding. CI is a software check. Operational release checks remain separate.

## Session observer

The single Alpaca orchestrator starts a separate virtual thread after the profile launches. It reads the existing cached session and scan data every ten seconds. The profile exposes its immutable calendar snapshot through a read-only accessor. No additional calendar or market request runs. A missing calendar or a closed session yields no sample. The observer has no order, funding or position interface.

Each five-minute boundary gets at most one aggregate starting 45 seconds later. Require 30 consecutive completed minutes for each signal and both benchmarks. Compare six five-minute closes with the start of the path. Count coverage, positive excess with positive momentum, estimates, matured and missing outcomes, conflicts and forecasts with lower absolute error than zero. Empty coverage is neither HOLD nor evidence that trading is unavailable. Unobserved symbols and sparse scans may prevent calibration altogether.

Keep the cache feed separate from IEX, SIP and development tapes. Freeze 15, 30 and 60 minute estimates before outcomes arrive. Require complete future bars through maturity. Retain in-process daily group means for up to 90 calendar days and exclude sessions with conflicting bars from future fits. Restart discards this state. Require at least 20 prior dates per group before scoring. These are proxy labels, with no execution evidence or independent trials. Only counts reach the logger. Review actual in-session coverage separately from deployment health.

## Decision contract

1. Feed CapitalRotation.select one account's complete pairs of previous/current snapshots after urgent exits, protection, EOD and reconciliation. Supply consecutive completed one- or five-minute samples on the same clock. Supply the actual session cutoff and exit deadline, including early closes. Missing safety approvals veto discretionary actions. HOLD never defers an existing protective exit.
2. Each forecast is gross forward return from today's mark in basis points, with a nonnegative uncertainty allowance and positive execution costs. The caller must calibrate these on the same horizon and data source. Past losses, uncalibrated ORB strength and a measured forward outcome are invalid inputs. Apply portfolio caps, existing entry, stop and correlation checks upstream. Approved quantities exclude cash and slot limits only. All unreserved cash, non-margin capacity and contemporaneous funds must already reflect outstanding commitments.
3. Prefer a persistent funded addition over a discretionary sale. The allocator uses CapitalAllocation's cash reserve, non-margin and buying-power constraints, whole shares and the upstream approved quantity. With no affordable addition, compare the upper estimate of holding to selling now and buying a stronger alternative, or selling to cash. Mark existing capital at the current price. A sale must actually be allowed, the holding must be at least an hour old and the advantage must persist for two windows. One portfolio call produces at most one proposal. Stable IDs support replay comparison only.
4. A pending switch requires a matching account, decision, lot, symbol, full quantity, zero residual, confirmed fill and matched journal. Unknown, partial and contradictory reports cannot create spendable proceeds. The next frame must have later observations than the fill and freshly reconciled available cash. Revalidate the winner and all gates. Cap the replacement by both original shares and original notional. Missed deadlines, a changed target or inadequate funds leave cash unallocated.
5. The selector itself is stateless. The profile and durable order journals enforce the execution rules described above. No cancellation of protective orders is authorized by a proposal.

## Reproduction

Run from the repo root using existing chart tapes in the format documented in SHADOW_PORTFOLIO.md.

```sh
python3 ops/capital_replay/rotation_evidence.py /path/to/tapes --step 5 --bps 10
python3 ops/capital_replay/rotation_evidence.py /path/to/tapes --step 1 --bps 10
python3 -m unittest discover -s ops/github-runner-probe -p 'test_rotation_evidence.py'
(cd trading-backend && mvn -B -ntp -Dtest=CapitalRotationTest test)
```

The fixed historical study uses release B's equal marked and cash sleeves and B's experimental rank. It tests action hypotheses separately from the Java proposal engine. It cannot validate Java allocation sizes, fills or a deployed portfolio. The candidate must persist across two intervals and pass the volatility screen. Concurrent candidates compete on their rank difference, with a stable tie break. Deduplicate targets within a session and leave a 60-minute gap between selected decisions. Keep the horizon fixed under a one-bar delay. If protection fires during the delay it takes priority. Recheck before replacing, apply transaction costs once per leg and withhold a horizon across scenarios when a required label is missing.

The 55 five-minute development sessions produced two qualifying comparisons at the same time for one target, hence one account decision. The 19 one-minute sessions produced no qualifying decisions. The two resolutions overlap. Do not sum them or treat them as forward samples. The table reports the highest net arm among the four modeled actions for the sole five-minute case. A relative winner can still lose money.

| Horizon | 10 bp round trip | 20 bp | 20 bp + one bar delay |
|---|---|---|---|
| 15 min | Switch | Switch | Exit only |
| 30 min | Switch | Switch | Exit only |
| 60 min | Exit only | Exit only | Exit only |

## Forward screening

Run privately with `python3 ops/capital_replay/rotation_evidence.py --forward study.json --roster roster.json`. Use one frozen policy version (a nonblank string), one hypothesis (cash_add, exit_only or switch), and one integer horizon (15, 30 or 60). The document has schema rotation_forward_v1, complete_export true, policy_version, hypothesis, horizon and rows. See test_rotation_evidence.py for synthetic inputs. Each row must have the same policy_version and horizon, a completed ISO session day, minute and deadline in minutes from the open, held and target symbols, and true flags for forward, held_out, calendar_verified, complete, execution_verified and risk_within_limits. Each of normal, double_cost and double_cost_delayed must contain finite net basis-point results for hold, cash_add, exit_only and switch.

Freeze each opportunity before outcomes are known. Supply the independent roster privately, including opportunities that never produced usable labels. Never reconstruct it from completed outcomes. Its exact fields are `schema` (rotation_roster_v1), `policy_version`, `hypothesis`, `horizon` and `decisions`. Each decision contains only `day`, `minute`, `deadline`, `held` and `target`. Use one verified deadline per session, including early closes. Keep both inputs outside the repository.

The complete-export flag alone previously allowed a missing outcome to disappear from a study that retained enough other decisions. Without a roster the screen reports counts and a blocker. Mismatched membership, duplicate entries and conflicting deadlines block statistics and review. Row order is immaterial. The report exposes aggregate counts only for membership. A match checks consistency between the two files. It cannot detect omissions common to both, authenticate the source, establish independence or prove when the roster was frozen. No live producer is added here.

The study producer must verify completeness, calendar, disjoint training/label intervals, exposure limits, forecast provenance and execution evidence independently. Encrypted B snapshots alone lack this full contract. They must never be automatically relabeled as verified trials. The screen excludes development dates through December 23, 2026 and incomplete days. Require 60 distinct eligible sessions and 100 distinct decisions for that hypothesis. Reject repeated symbols or overlapping labels, compare with hold and cash, split chronologically into thirds, stress costs and delay, remove the best day and each symbol, and estimate lower bounds with five-session resampling and a nine-comparison adjustment. Daily cumulative score drawdown is a diagnostic rather than realized intraday account drawdown. Further parameter trials would require separate multiplicity controls. A favorable screen qualifies for review only. It always returns activation false.

### Robustness against both benchmarks

The original screen could accept an alternative that beat HOLD while losing to cash in one third or after one instrument was removed. For every scenario, require strictly positive daily means against both cash and HOLD in each chronological third, after removing the best day for each comparison, and after excluding each instrument from both sides of every pair. Recompute equal-weight daily means over surviving pairs. No surviving days fails the screen. Parse dates before sorting to keep equivalent ISO spellings in chronological order. Reject nonfinite summary statistics.

The original relative fields remain available. The cash comparisons add `minimum_net_period`, `without_best_net_day` and `worst_net_symbol_removal`. The two best days may differ. Local synthetic checks used a separate exact-fraction calculation across all three horizons, hypotheses and scenarios. All 162 comparisons matched within numerical tolerance. These are arithmetic checks only. They add zero forward decisions and do not verify the producer or the completeness of any export.

## Forecast calibration v1

Run from the repository root on a JDK 21+ and Python 3.11+ host. The offline adapter compiles the same Java estimator used in the proposal tests. The source tapes and the private archive stay outside this repository.

```sh
python3 ops/capital_replay/calibration_samples.py --tapes /path/to/tapes
python3 -m unittest discover -s ops/github-runner-probe -p 'test_calibration_samples.py'
(cd trading-backend && mvn -B -ntp -Dtest=CapitalRotationTest,RotationCalibrationTest test)
```

For a private cumulative report use the existing frozen B observations and later snapshots in an authorized, isolated owner environment. Pass the complete set of already available owner-only input files to `--owner-files` instead of `--tapes`. The optional `--archive` takes a dedicated existing private directory outside the checkout. Each content-addressed aggregate report is stored once, mode 0600. Rebuild from the full input history as more observations mature. Reports overlap and must never be added together. No keys, raw observations, symbols, account fields or identifiers are persisted by this adapter. Keep the aggregate private too. No observation job is scheduled or changed here. No private dataset was used to generate the development results below.

* Use six completed five-minute bars for B's return, excess over the mean of SPY and QQQ, and path efficiency. For owner observations require contemporaneous B choices reproduced from the same prefix. Exclude reconstructed choices. Match later evidence by session and feed. Conflicting revisions fail the run.
* Label the next five-minute open through the open 15, 30 or 60 minutes later. Require the entire path and the final completed bar. These gross proxies cannot establish execution quality. The prototype omits the price change between a mark and the hypothetical next open. A live adapter must also model that exposure and contemporaneous spreads.
* For each ET date, train only on earlier sessions with outcomes already available before that date. Keep development, IEX and SIP separate. Within each horizon group by minutes from the open (before 120, 120 to 239, 240 onward), benchmark sign and confirmation (positive momentum and excess with efficiency at least 0.5). Use one mean per day in each group. After 20 distinct days, shrink the mean toward zero with weight n/(n+20). Use the standard error of daily means as an uncertainty penalty. This is a heuristic, not a predictive confidence bound.
* The Java snapshot adapter requires the same feed, decision time, horizon and closing time for all instruments. If the incumbent or any alternative lacks a valid estimate, abstain from the whole comparison. Gross forecasts enter the cost-aware selector once. Its synthetic tests cover cash, risk veto and missing histories. This remains separate from live decisions.
* Compare day-weighted absolute errors against a zero-return forecast on identical eligible rows. A research diagnostic also counts forecasts above 10 bp after uncertainty. No activation path is present. An empty or inferior sample cannot qualify a model.

### Coverage of owner-supplied calibration inputs

For each distinct frozen feed and time, enumerate every feature and horizon that can mature by the session close. Count each such label once. The aggregate satisfies `expected_pairs = rows + incomplete_pairs + unobserved_pairs`.

* `unobserved_pairs` have no qualifying follow-up through maturity in the supplied files. This includes pending horizons and cannot establish that the archive is complete.
* `incomplete_pairs` have a qualifying follow-up but lack a complete path in any single snapshot. Two partial paths cannot be combined. A later complete path resolves the gap at its actual availability time. The earliest valid complete observation wins.
* `not_frozen` counts distinct rejected capture times by feed, including follow-up-only snapshots. It is separate from label coverage. Duplicate files no longer inflate the counters. Conflicting valid OHLCV values for a required bar on the same feed and instrument abort the study, including changes after a gap. Reject duplicate JSON keys at ingestion.

These counters describe supplied calibration inputs only. They add no independent decisions. Rebuild cumulative coverage from source instead of combining earlier archives. The development checkpoint includes the adapter source digest. Use a fresh, separate study directory for this version and retain prior checkpoints.

### Development results

Input digest `89482fb1cc7c1a80ee9ee628600bc2891274df0dc500a02d47059ac332d5430a`. September 30 through December 21, 2026. The 55 sessions yielded 118 usable ranking windows at offsets 45, 120 and 240 minutes. Missing data excluded 46 windows and 165 individual labels. 5,145 usable labels span 52 dates. The same underlying movement can contribute several outcomes. These labels provide zero new forward trials.

| Minutes | Scored rows | Test days | MAE bp | Zero MAE bp | Above cost |
|---|---|---|---|---|---|
| 15 | 129 | 7 | 22.06 | 21.79 | 0 |
| 30 | 127 | 7 | 31.18 | 29.71 | 0 |
| 60 | 124 | 7 | 47.89 | 46.57 | 0 |

A separate sensitivity check freezes B's top positive rank before measuring future returns. Compare an equal-weight basket of the same 15 instruments on matching complete paths. Keep holding time fixed when delaying both legs by five minutes. Excess assumes identical round-trip costs for the two alternatives. Require paired coverage for both scenarios. 136 horizon comparisons lacked coverage and nine had no positive leader. Average windows within each day first. This measures relative ranking on the development universe. It omits held-lot selection, actual fills, capacity and portfolio sizing.

| Minutes | Windows / days | Leader net 10 bp | Excess bp | Delayed net 20 bp | Delayed excess bp | Delayed net ex best day bp |
|---|---|---|---|---|---|---|
| 15 | 81 / 47 | -3.98 | +4.16 | -22.67 | -5.28 | -24.17 |
| 30 | 72 / 46 | -11.85 | -0.93 | -27.69 | -9.71 | -30.60 |
| 60 | 56 / 40 | -13.70 | -0.89 | -27.31 | -7.24 | -32.19 |

**Decision** — retain v1 for measurement only. Forecast errors exceed the zero baseline at every horizon. Gross relative strength on its own does not justify reallocating capital here. New hypotheses require a new frozen version, separate validation and corrections for repeated comparisons. The three time horizons do not count as three independent opportunities.

### Method references

* [Dynamic trading with predictable returns and transaction costs](https://www.nber.org/papers/w15205) motivates comparing the value of holding with the cost of adjustment.
* [Market intraday momentum](https://www.sciencedirect.com/science/article/pii/S0304405X18301351) studies a specific index and window. It cannot validate a cross-sectional ETF and equity rotation rule.
* [Time-ordered validation and gaps](https://scikit-learn.org/stable/modules/generated/sklearn.model_selection.TimeSeriesSplit.html) informs the chronological split. The implementation here groups by ET day and checks actual outcome availability.

## Selector continuity and development replay

Run `python3 ops/capital_replay/calibration_samples.py --tapes /path/to/tapes --selector` from the repository root. Only development data are accepted for this integration exercise. The existing calibration labels and parameters are unchanged.

* Form pairs at the same three offsets with a second ranking five minutes earlier. Freeze each choice using only its own prefix, even if future prices are missing. The development fixture holds SPY from the open and considers the top positive non-SPY rank. An empty positive set still permits comparing the incumbent with cash.
* Apply the same prior-day fit to both sides and both observations. Use normalized synthetic lots, funding with and without a free slot, 5 bp per leg, a 5 bp correlation allowance and synthetic clear safety inputs. Entry and exit deadlines are 60 and 15 minutes before the bell. The fixtures test wiring only. They omit real exposures, actual sizing, execution, risk checks and portfolio returns.
* Of 164 scheduled pairs, 51 had incomplete input rankings. On **each** horizon and funding scenario, 111 of the remaining 113 lacked a complete calibration and two returned HOLD. No independent forward evidence was added. Preserve this weak coverage as a result and keep thresholds frozen.
* Calibrated forecasts now carry the signal and horizon. Reject changes in feed or session close across lots, consecutive windows and the post-sale refresh. Check the spacing of observations independently of polling jitter. Require the original symbol, time and horizon of each forecast. Synthetic untagged forecasts can only be used together in research fixtures.
* Synthetic tests drive all four decisions through calibration. They cover unequal polling delays, stale forecasts, mixed sources, partial fills and deterministic reconstruction from the same observations. The switch identifier includes its target. Discard any older in-memory pending proposal when upgrading. Reconstruction provides repeatable research output only. Durable restart protection and atomic reservation remain outstanding.

## Multi-lot checks and restart simulation

* Compare repeated candidate records across the whole account within each window. Conflicting observations or risk approvals invalidate the decision. Exclude every held name before ranking either window, including holdings owned by a sibling lot. Keep the matching filtered snapshot for the pending switch. Prior inventory is an exclusion list only. Any future execution adapter must still refresh all holdings and risk limits.
* Recompute the funded advantage of the frozen target **after** its original quantity and notional limits. A stronger competing proposal can veto the replacement. It cannot redirect the original switch. A failed check leaves the proceeds in cash.
* The base proposal identity binds the account, lot, completed interval, horizon, feed, session limits, action and sizing authorization. The same observed bar with different polling jitter keeps its identity. Switch version 3 also binds the sorted set of held symbols after the portfolio tie break. A reconstructed switch with different exclusions must wait for reconciliation. Previously a newly excluded competitor could turn a cash veto into a replacement using the old confirmation. Discard pending identities from earlier versions.
* A replacement keeps one decision ID per exit. Its plan ID distinguishes quantity, minimum, approved maximum, limit price and modeled entry cost. Compare plans under the same decision. A changed plan requires reconciliation and never authorizes an additional purchase. Other proposals use the decision ID as their plan ID. Neither ID proves execution.
* Two synthetic JVMs exercised 336 combinations of original and reconstructed exclusions, sale phases and confirmation times around the next observation. A fill must precede the observation strictly. An additional 432 sizing and price variants checked that terms remain distinguishable under one decision per exit.
* The offline restart probe transferred only a synthetic decision identity between two JVMs. The second process reconstructed the inputs and tested a repeated full match, a partial fill and expanded sizing. Deterministic proposal replay does not record a consumed event. Persistent reservations, atomic deduplication and real order recovery remain outside this experiment. These tests add no forward observations.

## Restart-safe accounting for development windows

The selector previously counted a duplicate pair twice, including when the second copy named a different candidate. The Java study and Python adapter now collapse identical pairs and reject revisions at the same completed instant. A valid window generates six related outputs across three horizons and two funding fixtures. These are diagnostics for one window. They add zero independent forward trials.

To retain a cumulative checkpoint, use a dedicated existing empty owner-only directory outside the checkout on a local Linux filesystem supporting directory locks, atomic replacement and directory sync. Keep aggregate archives separate. The first invocation initializes the study. Replays use the same directory without the initialization option.

```sh
python3 ops/capital_replay/calibration_samples.py --tapes /path/to/tapes --selector --replay-dir /private/study --init-replay
python3 ops/capital_replay/calibration_samples.py --tapes /path/to/tapes --selector --replay-dir /private/study
python3 -m unittest discover -s ops/github-runner-probe -p 'test_selector_replay.py'
```

* Always supply the complete development history. The checkpoint holds a format version, total window count and a digest of the chronological prefix. It binds implementation sources, eligible prior-day training labels, paired observations and six outcomes per window. A changed prefix, missing prior checkpoint, shorter replay or conflicting pair fails closed. Use a distinct study directory for a new implementation or revised history.
* The selector counts are cumulative. Never add reports together. The replay section reports new windows relative to the last durable checkpoint. Concurrent writers serialize on the directory. The writer syncs the temporary file, replaces the checkpoint atomically and syncs the directory. An interrupted caller must re-read the complete replay. If the checkpoint was published before interruption, the same windows will count as already recorded.
* Three synthetic process runs produced one new window, one additional window, then zero on retry. Tests cover conflicting inputs, corruption, missing state, concurrent writers, interruption before and after publication, and the compiled Java selector. The checkpoint detects accidental divergence. It cannot authenticate the input provider or prevent intentional rollback.
* This is offline study accounting only. It has no owner observation mode, broker client, real order deduplication, production persistence, or effect on the strategy. The previous stateless proposal and simulated sale replay constraints still apply.
