package com.trading.backtest;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.api.model.Bar;
import com.trading.strategy.TradingSignal;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BacktestCashConservationTest {
    @ParameterizedTest
    @CsvSource({
        "END_OF_DATA, 100, 1000, 0",
        "SIGNAL_SELL, 100.5, 1002.5, 0",
        "TAKE_PROFIT, 102, 1010, 0",
        "STOP_LOSS, 98, 990, 1"
    })
    void everyExitReturnsSaleProceedsAndIncludesLastBarInDrawdown(
            String exitReason, double lastPrice, double expectedCapital, double expectedDrawdown) {
        var config = new BacktestEngine.BacktestConfig(
            "SPY", 1000, 1, 1, 1, 0.005, MarketRegime.RANGE_BOUND, 0);
        var bars = new ArrayList<Bar>();
        for (int i = 0; i < 10; i++) {
            double price = i == 9 ? lastPrice : 100;
            bars.add(new Bar(Instant.EPOCH.plusSeconds(60L * i), price, price, price, price, 100));
        }

        var result = BacktestEngine.run(config, bars, (symbol, price, quantity, history, regime) -> {
            if (history.size() == 1) return new TradingSignal.Buy("open five shares");
            if (history.size() == 10 && exitReason.equals("SIGNAL_SELL")) {
                return new TradingSignal.Sell("close at the last bar");
            }
            return new TradingSignal.Hold("hold");
        });

        assertEquals(1, result.totalTrades());
        assertEquals(exitReason, result.trades().getFirst().exitReason());
        assertEquals(5, result.trades().getFirst().quantity(), 1e-9);
        assertEquals(expectedCapital, result.finalCapital(), 1e-9);
        assertEquals(result.totalPnL(), result.finalCapital() - result.initialCapital(), 1e-9);
        assertEquals(expectedDrawdown, result.maxDrawdownPercent(), 1e-9);
    }
}
