# P0 continuation — November 30, 2026 (America/New_York)

## New defect and containment

SELL reconciliation accepted `filled_qty >= intended_qty`. A broker response
reporting 3 filled shares for a durable 2-share exit could consume the intent,
permit fill-price accounting, and release the exit during flat reconciliation.
The three gates now require matching positive finite quantities (absolute
tolerance 0.0000001 shares). Excess or incomplete fills retain the protective
lock for investigation. They do not authorize a new SELL.

Regression: a pre-existing 2-share SQLite intent with a 3-share broker fill
must reject both execution consumption and price accounting on repeated calls,
retain the unconsumed intent, and never submit a broker mutation. The test
failed before the fix. Entry reconciliation also tests excess quantities.

## Verified source and checks

- Resumed existing Draft PR #4, head `267628fd1bad089558eb72dfd460dc43d9a3a854`.
- Reconstructed its patch over main `2776a69ce2a4559f3a2410f235f8d6a3313776d4`;
  local tree exactly matched GitHub tree `fbcb7d72ff0e85329b857d9f0a8566a8219329fb`.
- Existing GitHub Actions run 45268049676 passed Java verify and dashboard checks
  on that prior head; this is historical evidence, not validation of the new fix.
- Local dashboard: lint passed, 45 tests passed, production build passed.
  Dependencies were copied from the existing checkout; npm ci was not rerun.
- Local Java 25 offline clean verify: 650 tests, 0 assertion failures, 9 errors.
  All 9 errors came from the sandbox denying loopback socket creation in
  AlpacaHttpSafetyIntegrationTest and AlpacaTrackedOrderWireTest. The complete
  suite must pass in CI on the updated PR head.
- Rerun excluding only those two socket-dependent classes: 641 tests passed,
  0 failures/errors/skips; offline Maven verify and shaded JAR packaging passed.
- Tests used dummy Alpaca credentials and an invalid loopback broker endpoint.
  Mockito was supplied as a startup Java agent to avoid sandbox-blocked attachment.

## Read-only production diagnosis: blocked, not verified

Fly CLI status could not reach api.fly.io (DNS lookup failure). Direct Alpaca
GET connectivity also failed resolving api.alpaca.markets. Consequently no
current machine state, deployed SHA/image, runtime logs, /data/trades.db,
Alpaca account, positions, orders, fills or stop coverage was inspected.
Local database files are not evidence of current production state.

Production, broker orders, deployments and merges were not changed. Keep this
PR Draft. P0 is not complete: current production/account reconciliation,
external broker lifecycle validation, release review and explicit operator
approval remain outstanding. Restore permitted read-only network access to
Fly.io/Alpaca to complete the blocked diagnosis; do not place credentials in PRs.
