# Read-only market observation and decision provenance

Run `python3 ops/github-runner-probe/private_market_observation.py` on a trusted runner
with the existing protected Fly credential. It reads the existing Machine using
the fixed exec endpoint and performs GET/SELECT only. No production history,
report, cache, pause or order is written.

Set `MONITOR_ENCRYPTED_OUTPUT` to a new runner-local artifact path. Only the
RSA-OAEP/AES-GCM envelope is saved; stdout then contains allowlisted status
booleans only. Without a path, the legacy encrypted-envelope log convention is
used. Encryption failures never fall back to plaintext. Artifacts remain
sensitive ciphertext; their private key must stay outside the public repository.

`MONITOR_ONLY_SESSION=true` skips holidays and times more than 30 minutes before
the broker calendar open or after its close. The post-close window includes the
existing 16:10 ET reconciliation. Calendar boundaries use America/New_York,
including DST and early closes. Unknown calendar data is not a known holiday.

## Evidence and limits

The private payload includes account equity, positions, open nested orders,
bounded account activities/fills, broker portfolio history, health, pause state,
behavior and active-Alpaca SQLite trades/intents/current-session blocked entries.
Legacy TRADIER rows are not repaired or included. A 500-order or 100-activity
response is explicitly incomplete, not zero exposure. Full pagination and
cross-run event continuity remain additional work for high-volume sessions.

SPY and QQQ are predeclared price benchmarks. Five-minute bars are bounded to
the same ET regular session. Forming bars, missing opening baselines, gaps,
stale/missing data and pagination are explicit. Default IEX is one exchange, not
consolidated NBBO; there is no silent paid-SIP fallback. The selected feed is
recorded. Returns exclude dividends. No execution slippage is inferred from a
five-minute benchmark: that requires the independent decision-time quote.

The portfolio series is actual marked broker equity rather than cumulative
closed-trade P&L. Raw observed drawdown is labeled unadjusted. Cash transfers
must be classified before calling it strategy drawdown or excess return.
Fees, slippage and adjusted performance return remain unknown when absent.
Raw account activities are retained encrypted for later reconciliation; their
broker date filter must be checked against ET timestamps before attribution.

Working stops are checked against observed positions using remaining quantities,
nested-order deduplication and order identity consistency. Held and
pending-cancel/pending-replace orders are not certified. An observed stop is not
an execution guarantee. Missing or conflicting fields produce unknown states.

The observer does not promise profitable trades/days or establish causal signal
correctness from a short observation. Current status field
`full_signal_order_correlation_available` remains false: existing blocked entries,
broker intents/CIDs and fills provide only partial provenance.

## Concrete full-decision journal follow-up

An append-only decision_events table needs the following fields:

| Fields | Purpose |
|---|---|
| event_id, decision_id, parent_event_id | Unique event and stable causal chain |
| observed_at_utc, market_event_at_utc | Separate decision/receive time from source event time |
| broker, profile, symbol, strategy_id, strategy_version | Execution identity and reproducible signal implementation |
| release_sha, config_hash, risk_policy_version | Evaluated code/configuration provenance |
| feed, reference_kind, bid, ask, quote_at_utc | Explicit source, reference price and age |
| bar_end_utc, feature_asof_utc, feature_hash | Prevent dependence on future bars/revised history |
| event_type, reason_code, reason_detail | SIGNAL, GATE_BLOCK, INTENT_RESERVED, SUBMIT_RESULT, FILL, PROTECTION, CLOSE |
| requested_qty, accepted_qty, filled_qty, remaining_qty | Quantity-aware partial execution |
| client_order_id, broker_order_id, broker_group_id | Durable linkage to acknowledgement and protective legs |
| status, uncertainty_code | Definitive vs pending, ambiguous, rejected and unavailable |

StrategyManager emits evaluated signals. EntryEvaluator emits gate decisions
against the decision_id. ProfileManager passes it to the durable gateway.
The gateway appends intent/acknowledgement/fill/protection events; ExitEvaluator
and DB lot closes reference the same chain. This requires coordinated runtime
changes in shared files; it is not falsely represented as implemented here.

No extra broker mutation is needed for journaling. Missing recording marks
monitoring incomplete rather than fabricating success. Mandatory execution
intents retain fail-closed semantics. Never persist bearer tokens or entire
HTTP bodies. Validate finite numbers and offset-aware UTC timestamps.

For the 1 GB volume, use an explicit byte/event budget, compact old noncritical
per-symbol HOLD events, retain order/uncertainty transitions, export encrypted
daily batches off-volume, and enforce retention transactionally. Never prune
unresolved intents or recovery evidence. Acceptance includes restart/replay,
duplicate events, clock skew, partial fills, stale quotes, counterfactual
separation, disk-full behavior and deterministic event ordering.

## Primary sources checked

- https://docs.alpaca.markets/us/reference/getaccountportfoliohistory-1
- https://docs.alpaca.markets/us/reference/stockbars
- https://docs.alpaca.markets/us/reference/stocksnapshotsingle
- https://docs.alpaca.markets/us/docs/orders-at-alpaca

Portfolio-history documentation distinguishes intraday reporting, daily reset
and cash-flow inclusion. Stock-data documentation identifies feeds/pagination.
Order documentation states that bracket children activate after full parent
fill and may also appear independently of their nested representation.

The encrypted observation includes the timestamp and age of the last completed
`ALPACA` profile cycle persisted in SQLite. Missing or future-dated observations
carry an explicit status. The order sample includes orders submitted during
regular hours and requests all Alpaca order statuses. A response at the
500-order limit is marked truncated. The order history covers submitted orders
reported by Alpaca, so request failures that produced no order object still
require the bot logs for diagnosis.

The position check compares broker-reported quantities with the unsold shares across
open SQLite lots. A difference may occur during an in-flight fill or reconciliation.
The two reads have independent timestamps. Investigate persistent differences
using the order history and durable intents before interpreting them as a defect.

The observer looks up up to 20 retained entry and exit intents by their exact
Alpaca client order IDs. Identity mismatches, lookup failures and truncated
coverage are explicit. It reports order status and the observed filled quantity
privately and leaves intent resolution to the trading reconciliation logic.

## Automatic post-close reconciliation

The existing Production market observation job evaluates the current private
snapshot after the regular close, before encryption. It uses the existing reads
and the same read-only SQLite transaction. No decryption key or new access is
required. Scheduled skips keep their original meaning. For a later observation
the existing manual workflow on a trusted ref uses the same checks.

The Actions summary and two allowlisted boolean fields describe only the
snapshot. Read them on a successful observe job for the intended commit and
check the timestamp. Never reuse a previous verdict for a skipped or stale run.

| Summary | post_close_check_complete | post_close_check_passed |
| --- | --- | --- |
| PASS | true | true |
| BLOCKED | true | false |
| INCOMPLETE | false | absent |
| SKIPPED or NOT EVALUATED | absent | absent |

Detailed findings stay in the encrypted artifact. The check covers the closed
session and clock, health and pause state, account, order and activity coverage,
positions, open orders, local inventory, entry and exit journals, urgent exit
incidents and unresolved protected amendments. The diagnostic checks for empty journals across all rows, including records
outside the bounded samples. Historical amendments linked to closed lots are
allowed. Broker and SQLite reads are not atomic together.

## Releasing a fix or a regular version

Merge the tested change to main with an ordinary title. For application and
release changes covered by ci.yml, push CI stages the tested image and runs
release.py on the exact main commit. No manual observer run, artifact download,
owner key or special commit prefix is needed. A skipped observer conveys no
information about production readiness.

The production job reads current broker and SQLite state before maintenance,
after draining entries and immediately before changing the Machine. It requires
a flat account with no open orders, no unresolved exits or amendments, and
either empty journals or verified terminal links. Only isolated retired rows
can be excluded from open inventory. An open session also requires a verified
risk baseline. The release does not erase history or reset risk.

The job backs up SQLite before rollout. After rollout it checks the image,
persistent volume, health, entry readiness and three distinct completed cycles
before releasing its maintenance pause. During an open session it also checks
for resumed evaluation. Use the production job's release_verified result to
confirm deployment. A successful PR build or observation alone is insufficient.
