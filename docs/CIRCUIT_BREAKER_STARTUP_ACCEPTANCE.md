# Circuit-breaker startup and equity availability

Scope: fix same-day startup arming and unavailable-equity handling. Existing production loss limits remain unchanged.

## Failure and resulting behavior

The constructor used today's New York date with a zero equity baseline. The production cycle calls `rolloverIfNewDay(equity)` followed by `updateEquity(equity)`; a same-day restart therefore never armed drawdown until the next date.

The first finite positive equity observation now initializes the baseline on the same date. Repeated same-day observations retain that baseline and loss streak. Missing, zero, negative or non-finite equity halts new entries with `EQUITY_UNAVAILABLE`; a later valid observation restores availability without rebasing or clearing an actual loss/drawdown trip. An invalid explicit reset cannot erase an existing trip. A new New York date clears the old session and requires a valid baseline.

Availability is distinct from a realized risk-limit trip. Dashboard activity identifies waiting for equity rather than promising a next-session-only reset. Protective exits remain in the existing earlier stage of the production cycle.

## Verification

Twelve deterministic JUnit regressions cover the production call sequence, direct initialization, invalid input/recovery, preserving trips and streaks, repeated observations, New York versus UTC midnight and finite configuration. The existing six circuit-breaker tests remain unchanged. Full exact-head CI is required before integration.

The current local environment contains a Java runtime but no javac/Maven; no local Java test pass is claimed. GitHub Actions uses the repository's Java25 build.

## Explicit remaining boundaries

This is in-memory state. It does **not** reconstruct an opening/day equity baseline, prior trades, loss streak, or a latched trip from before a process restart. Such restoration needs authoritative broker/SQLite reconciliation and versioned persisted state. A startup baseline is the first valid observation, not proven opening equity.

External cash flows and broker equity corrections are not normalized here. Feed freshness, current account constraints and partial-exit acceptance remain separate controls. Do not label the entire risk plan complete or raise limits because these regressions pass. No broker order, production pause, deployment or main merge is part of this change.
