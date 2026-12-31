# Trading Engine 2.0

## Live entry contract

The existing profile, Alpaca adapter, SQLite ledger and Fly Machine stay in place. The engine submits no orders directly. The profile still checks positions, protected exits, risk and trading hours independently. Held symbols go first, then the existing stable whole-share affordability buckets. Inside each bucket fresh candidates rank by score, then recent dollar volume and relative bar range.

- A flat long needs the existing strategy BUY and a fresh intraday confirmation on the same decision frontier. An ORB entry specifically needs the confirmed ORB proposal. Momentum, VWAP recovery and trend with 3/6/3 MACD are evaluated independently on closed five-minute candles. The largest qualifying score is evidence for selection only. It never increases size.
- The daily regime determines exposure eligibility. SPY supplies an intraday direction and shock filter. Ordinary longs need UP or RANGE. WEAK_BEAR retains strict asset routing where configured. STRONG_BEAR blocks ordinary longs. The hedge, dedicated scalp and held-position paths retain their separate rules.
- Require all aligned regular-session bars from 09:30 ET and positive volume. Six intervals establish the opening range. The earliest independent confirmation is 10:05 ET. A slot may be used once per symbol per process in the first two decision minutes, with at most 0.2% divergence from the closed reference. Broker freshness, final price checks and durable order intents still apply. Missing data on one symbol never authorizes a substitute trade.
- Read `/api/diagnostics/session` for completed cycles and `strategyGates`. E2_WAIT_SLOT and E2_REPEATED identify timing. E2_NO_DATA identifies unavailable evidence. E2_NO_SETUP and E2_PRICE identify missing confirmation or price drift. E2_VETO identifies a proposal without an eligible ordinary BUY. E2_SELECTED is a signal before capital, execution and risk checks. Counts overlap. Compare attempts, broker fills, protection and closed trades separately.
- Read `/api/digest/history?days=30` for ledger projections. UPDATED_FROM_DB keeps originalTradeSummary and preserves close-time broker evidence. LEDGER_UNAVAILABLE leaves the stored figures visible with a warning. Ambiguous fills are excluded from corrections. A projected summary alone cannot verify broker fills or net returns after fees.

## Reproducing the historical checks

Run from `trading-backend` with JDK 25. The two comparison tests read pinned public numeric datasets. Regular CI runs offline fixtures without fetching the series.

```sh
mvn -B -ntp -Dtest=SessionSimulatorTest,IntradayEngineTest,RankedUniverseTest,DigestLedgerTest,FillReconcilerTest,DailyCloseJobTest test
mvn -B -ntp -Dengine.audit=true -Drouting.audit=true -Dtest=HistoricalEngineAuditTest,DailyRoutingReplayTest test
```

The session test also accepts `-Dengine.csv=/path/to/data` with one SYMBOL_5m.csv per instrument. Use chronological ISO UTC timestamps, open, high, low, close, volume and a header row. Only synchronized 78-bar sessions qualify. The separate daily test exercises the daily classifier with a controlled VIXY proxy and does not measure intraday execution.

## Session study

[Java 25 audit log](https://github.com/ip888/algo-trading-platform/actions/runs/53016019072/job/164157277740) covers 76 common sessions from June 8 to September 25, 2026 after 50 warmup days. AAPL, AMD, META, MSFT and NVDA form the test universe. Equal-weight basket movement defines scenario labels and supplies a proxy for SPY. The live daily classifier and live SPY are not reproduced here. Six complete five-minute intervals supply the historical opening extrema. Live ORB retains thirty one-minute bars.

All arms use the next open, four whole-share slots at up to 25% of marked equity each, 1% stop, 1.4% target, 1.5% daily loss circuit and 15:45 ET liquidation. Stops win ambiguous bars. Costs are split across both sides. These are simulation assumptions only. Continuous net amounts in USD include modeled costs.

| Initial | Round trip | Prior | Intraday alone | Combined | Combined trades | Combined max drawdown |
|---:|---:|---:|---:|---:|---:|---:|
| 1,000 | 10 bp | -15.96 | -23.54 | +0.22 | 9 | 0.310% |
| 1,000 | 20 bp | -20.97 | -42.23 | -1.73 | 9 | 0.372% |
| 10,000 | 10 bp | -382.09 | -634.31 | -222.56 | 60 | 2.694% |
| 10,000 | 20 bp | -685.29 | -1,412.86 | -342.35 | 60 | 3.788% |

At 10 bp the small model traded only NVDA on eight days. It rejected 138 signals for purchasing capacity and six while already holding the symbol. At 10,000 the combined arm recorded eight WEAK_BEAR trades for -59.22 and four RANGE_BOUND trades for -49.04. The larger portfolio lost money in both 38-day windows. Combined results reduced full-period drawdown in this comparison. A repeatable positive edge remains unproven.

The same periods informed design selection. They cannot serve as an untouched validation sample. The model does not reproduce actual quotes, IEX gaps, broker restrictions, fill cooldowns, production position exits, latency, news, inverse instruments or the live strategy universe. A no-trade session can be valid. Verify observed cycles, coverage, rejection reasons and broker protection before attributing inactivity to the strategy.

## Daily classifier check

The separate ETF study covered 1,334 dates using a controlled proxy. It recorded 359 WEAK_BEAR, 207 RANGE_BOUND, 698 WEAK_BULL and 70 STRONG_BULL classifications. STRONG_BEAR and HIGH_VOLATILITY were absent from this daily sample. The 2024–25 partition produced 21 routed WEAK_BEAR buys and 17 RANGE_BOUND buys. Average open-to-close returns after 10 bp were -3.54 bp and -32.30 bp respectively. This is evidence against relaxing the existing daily veto indiscriminately. It is a daily signal study without the intraday confirmation, portfolio accounting or broker integration.
