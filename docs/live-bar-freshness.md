# Live bar freshness — implementation and release plan

Base revision 22606ae. Applies to live latest-bar reads. Keep daily indicator history, opening range history and multi-minute windows on their own timeframes.

## Decision rule

Allow a finite positive close with an observation timestamp in the inclusive interval [now − 300 seconds, now]. Compare instants in UTC. The five-minute limit matches the existing production counter. Reject absent bars, absent timestamps, future timestamps, stale timestamps and invalid closes. Do not substitute the last known close.

1. Validate before evaluating each regular or scalp candidate. Skip only the affected symbol and retry on the next scan. Do not count a skip as HOLD. Filter VIX, VIXY and ranking inputs before use. Existing volatility fallback logic still applies.
2. Carry the original immutable bar into every purchase, including additions. Recheck at entry, after sizing and after durable admission. Never reuse a signal with a different price. If the original bar expires during admission, release only the matching never-submitted intent. Keep ambiguous submissions for normal reconciliation.
3. Block new purchases for a profile when the loss check cannot price an existing tracked holding. Log the held symbol and cause. Do not use a stale close to infer profit or loss.
4. Keep broker-side stops, independent position risk checks, urgent exits and end-of-day processing separate. Per-symbol exits that depend on the rejected bar wait for a valid price. No orders are cancelled by this filter.

## Verification and rollout

- Run Java 25 Maven clean verify and PR CI. Check boundary, null, future, invalid close, both scanners, recovery, held risk and expiration during admission. Require all checks before release.
- Review the decision logs by symbol, stage, reason, bar_time and checked_at. Missing reads count as missingBars. Other rejected candidate bars count as staleBars. Held-position blocks use the entry block journal. A late rejection may follow a strategy decision but must never produce a submission for that decision ID.
- After separately authorized deployment, verify current broker protection independently, confirm that valid symbols continue, compare coverage with the prior sessions and inspect any concentration of rejected timestamps by symbol. Do not treat zero trades as proof of correct filtering.
- If fresh observations are rejected or exit supervision deteriorates, pause new entries, preserve protective orders, reconcile the broker and review rollback before resuming. No automatic threshold relaxation.
