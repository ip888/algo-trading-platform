# Entry decisions on closed bars

Live execution keeps the existing broker, strategy set, sizing and risk controls. It polls on the existing profile schedule. A poll may deliver zero or more new instrument events. This is an adaptation of published patterns, not a claim of identical engine behavior or expected returns.

## Order of operations

1. Reconcile broker state and run urgent and protective work. Position management, maintenance, and the session clock keep using current state. An unavailable entry signal must not disable exits.
2. Resolve the configured risk regime. WAIT_DATA means the inputs are unknown. EXIT_ONLY means the regime rules prohibit increasing exposure. Neither state evaluates flat symbols as range-bound opportunities. READY means entry analysis may run. It does not mean a trade is permitted.
3. At the scan boundary freeze a UTC time frontier for new entries. Process held symbols first. For each flat target read the short minute history, choose the latest eligible completed bar from the current regular session, and enforce existing live freshness. Skip repeated or older events for that symbol. Late revisions cannot trigger another entry on the same bar. A profile restart ignores bars closed before startup. Durable intents remain the authority for ambiguous submissions.
4. Scope indicator history to the frontier only while computing the entry signal. Minute and hourly bars end after their interval. Daily inputs use the preceding completed local trading dates. Keep MTF caches separate from unscoped exit calls. Existing position exits keep live prices. A possible add also requires an eligible new bar.
5. Keep the original sizing, loss protection, session, funds, intent and broker checks. Do not carry an old BUY forward after recovery. An attempt is not a fill.

## Evidence and boundaries

Session diagnostics group phases, data events and BUY signals by recorded cycle. Pre-upgrade cycles have no phase. Source counts describe observations, not broker activity. A partial session cannot establish total counts. A stale, malformed or missing input remains unavailable. No forward-filled value is used as an execution quote.

Replay uses the same interval ends, readiness and indicator cutoff. The walk-forward scheduler retains its 15-minute grid. Synthetic event tests include polling, restarts, late updates and a simulated opening breakout reaching a mock protected order path. They do not measure feed availability or actual broker fills.

## Technical references

- [LEAN time slices and time frontier](https://www.quantconnect.com/docs/v2/writing-algorithms/key-concepts/time-modeling/timeslices)
- [Freqtrade live loop](https://www.freqtrade.io/en/stable/bot-basics/#bot-execution-logic)
- [Alpaca bar construction](https://docs.alpaca.markets/us/docs/market-data-faq)
- [Alpaca minute bars and late revisions](https://docs.alpaca.markets/us/docs/real-time-stock-data-v3)
