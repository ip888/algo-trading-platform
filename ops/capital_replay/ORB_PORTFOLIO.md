# Offline ORB portfolio comparison

This experiment isolates capital use and structural exits. It never opens accounts, calls a broker, reads production storage or changes runtime settings. The short names below label simulations only.

## Reproduction

From the repository root with Python 3.11+ and an authorized local archive of public Yahoo Finance Chart responses, run

```sh
python -m unittest discover -s ops/github-runner-probe -p test_orb_portfolio.py
python ops/capital_replay/orb_portfolio.py "$TAPES"
python ops/capital_replay/orb_portfolio.py "$TAPES" --exclude OIH XOP URA
python ops/capital_replay/orb_portfolio.py "$TAPES" --step 1 --exclude OIH XOP URA
python ops/capital_replay/orb_portfolio.py "$TAPES" --units 1000
```

Use SYMBOL-1d.json for at least 52 prior sessions, SYMBOL-5m.json for intraday observations and %5EVIX-5m.json for the volatility index. For one-minute runs use SYMBOL-1m*.json. Each file contains one series in chart.result. Conflicting intraday duplicates abort the run. Keep source tapes out of Git. The script emits a SHA-256 digest of input bytes and lists sessions excluded across all scenarios. The 12-name panel omits three instruments with missing one-minute prices. Missing volume in the opening range invalidates a signal. A missing OHLC bar through the scheduled exit excludes the entire session in that panel, potentially favoring more liquid periods.

## Assumptions and limits

- September 30 through December 21, 2026, New York time. Exclude configured economic blackout days. November 27 closes at 13:00. Report December separately as a chronological check. The minute and five-minute samples overlap.
- Use only completed bars. The opening range spans 30 minutes. Entry decisions begin at 10:15 and stop before 11:30. The day rotation exception ends 45 minutes before scheduled liquidation and excludes lunch. Use a completed five-minute VIX observation for bracket distances. Daily gates use prior closes and prior completed volume. Morning direction groups use SPY and QQQ through 10:15 only.
- Simulate the next open, charge 5 or 10 basis points per round trip split equally between entry and exit. Also test an extra bar of latency with revalidation and a separate run without breakeven. Stop gaps use the worse opening price. If both levels are touched inside a bar, the stop takes priority. Breakeven and trailing adjustments only apply to later bars. Assume valid, working stop and target coverage throughout.
- Use four slots, at most 25% per new position, 95% of remaining cash, no leverage, a modeled daily loss halt for new entries, at least 90 seconds between entries and no same-day re-entry in a symbol. The default normalized model allows divisible notional. The optional whole-share panel resets its artificial size each session. In both panels only modeled daily percentage returns compound.
- Stop, target, ORB breakdown, four-hour time exit or liquidation 15 minutes before close. This isolates the ORB component. It omits other live strategies, account-specific restrictions, exact sizing, intrabar execution, incomplete orders, live reconciliation, broker failures and the full queue of strategy and portfolio gates. Yahoo bars may differ from IEX. No claim of deployability or realized returns follows from this experiment.

## Scenarios

The prior arm uses the original fast path. The pr arm introduces the directional veto. Both block new buys if a holding is down at least 0.20%. Leader requires positive relative strength on every entry. Rotation permits an exception only for a positive 30-minute leader beating the SPY and QQQ mean with trailing 20-day correlation below 0.60 to every holding. Rank by excess return times path efficiency. Day rotation extends that exception beyond the morning window while requiring a breakout. Prior day rotation omits the PR trend filter. Early exits after two closes below the original high. Combined pairs early exit and morning rotation. Unrestricted removes the held-loss gate only in simulation. Reserve is a no-trade control.

Each result includes net compounded return and peak-to-trough drawdown on bar marks in percent, average intraday exposure through liquidation, modeled fills, exits by reason and entries during a drawdown. Extra basis points sum normalized P&L of those entries alone. Compare portfolio returns to capture displaced opportunities.

## Decision

The dated comparison found a smaller maximum drawdown with the directional veto in both sampling intervals. Net performance was negative in both. Adding independent leaders had very few qualifying entries and no evidence of a repeatable advantage in the December slice. Early exits were sensitive to bar size and lot rounding. Keep the live held-loss restriction and allocation limits. Separate protection fixes from return claims. Require independent sessions and broker-specific execution validation before promoting a new allocation rule.
