# Release C · Capital rotation research

## Delivery boundary

This branch contains a pure Java proposal engine, an offline stress study of the four B actions and a forward evidence screen. There is no registration in ProfileManager, workflow change, broker adapter, credential access, new database table or order submission. No production flag can enable trading from this branch. The previous weekly drift report remains separate.

## Decision contract

1. Feed CapitalRotation.select one account's complete pairs of previous/current snapshots after urgent exits, protection, EOD and reconciliation. Supply consecutive completed one- or five-minute samples on the same clock. Supply the actual session cutoff and exit deadline, including early closes. Missing safety approvals veto discretionary actions. HOLD never defers an existing protective exit.
2. Each forecast is gross forward return from today's mark in basis points, with a nonnegative uncertainty allowance and positive execution costs. The caller must calibrate these on the same horizon and data source. Past losses, uncalibrated ORB strength and a measured forward outcome are invalid inputs. Apply portfolio caps, existing entry, stop and correlation checks upstream. Approved quantities exclude cash and slot limits only. All unreserved cash, non-margin capacity and contemporaneous funds must already reflect outstanding commitments.
3. Prefer a persistent funded addition over a discretionary sale. The allocator uses CapitalAllocation's cash reserve, non-margin and buying-power constraints, whole shares and the upstream approved quantity. With no affordable addition, compare the upper estimate of holding to selling now and buying a stronger alternative, or selling to cash. Mark existing capital at the current price. A sale must actually be allowed, the holding must be at least an hour old and the advantage must persist for two windows. One portfolio call produces at most one proposal. Stable IDs support replay comparison only.
4. A pending switch requires a matching account, decision, lot, symbol, full quantity, zero residual, confirmed fill and matched journal. Unknown, partial and contradictory reports cannot create spendable proceeds. The next frame must have later observations than the fill and freshly reconciled available cash. Revalidate the winner and all gates. Cap the replacement by both original shares and original notional. Missed deadlines, a changed target or inadequate funds leave cash unallocated.
5. This is a stateless calculation. Before any eventual live adapter, require durable atomic reservation, idempotent replay across restarts, terminal rejection/cancel reconciliation, broker identity checks, residual protection, refreshed portfolio limits and the existing confirmed-exit path. No cancellation of protective orders is authorized by a proposal.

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

Run privately with `python3 ops/capital_replay/rotation_evidence.py --forward study.json`. Use one frozen policy version, one hypothesis (cash_add, exit_only or switch), and one horizon (15, 30 or 60). The document has schema rotation_forward_v1, complete_export true, policy_version, hypothesis, horizon and rows. See test_rotation_evidence.py for synthetic inputs. Each row must have the same policy_version and horizon, a completed ISO session day, minute and deadline in minutes from the open, held and target symbols, and true flags for forward, held_out, calendar_verified, complete, execution_verified and risk_within_limits. Each of normal, double_cost and double_cost_delayed must contain finite net basis-point results for hold, cash_add, exit_only and switch.

The study producer must verify completeness, calendar, disjoint training/label intervals, exposure limits, forecast provenance and execution evidence independently. Encrypted B snapshots alone lack this full contract. They must never be automatically relabeled as verified trials. The screen excludes development dates through December 23, 2026 and incomplete days. Require 60 distinct eligible sessions and 100 distinct decisions for that hypothesis. Reject repeated symbols or overlapping labels, compare with hold and cash, split chronologically into thirds, stress costs and delay, remove the best day and each symbol, and estimate lower bounds with five-session resampling and a nine-comparison adjustment. Daily cumulative score drawdown is a diagnostic rather than realized intraday account drawdown. Further parameter trials would require separate multiplicity controls. A favorable screen qualifies for review only. It always returns activation false.
