package com.trading.strategy;

import com.trading.api.BrokerClient;
import com.trading.backtest.HistoricalReplayBrokerClient;
import com.trading.api.model.Bar;
import java.time.*;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


class OpeningRangeBreakoutStrategyTest {
    private static final ZonedDateTime OPEN = ZonedDateTime.of(
            2026, 12, 11, 9, 30, 0, 0, ZoneId.of("America/New_York"));

    private List<Bar> bars(int count) {
        var bars = new ArrayList<Bar>();
        for (int i = 0; i < count; i++) {
            bars.add(new Bar(OPEN.plusMinutes(i).toInstant(), 100, i == 0 ? 105 : 101, 99, 100, 20));
        }
        return bars;
    }

    private BrokerClient feed(List<Bar> data, int minute) {
        var client = new HistoricalReplayBrokerClient(OPEN.plusMinutes(minute).toInstant());
        client.loadBars("ABC", "1Min", data);
        return client;
    }

    @Test void lateStartUsesOpeningHighAndIgnoresPostRangeHigh() {
        for (int minute : new int[]{61, 119}) {
            var strategy = new OpeningRangeBreakoutStrategy();
            strategy.setNowSupplier(() -> OPEN.plusMinutes(minute).withZoneSameInstant(ZoneOffset.UTC));
            var data = bars(minute + 1);
            data.set(30, new Bar(OPEN.plusMinutes(30).toInstant(), 100, 110, 99, 100, 20));
            var client = feed(data, minute);
            assertInstanceOf(TradingSignal.Hold.class, strategy.evaluate("ABC", 103, 0, client));
            assertTrue(strategy.hasLevel("ABC"));
            assertInstanceOf(TradingSignal.Buy.class, strategy.evaluate("ABC", 106, 0, client));
            assertInstanceOf(TradingSignal.Sell.class, strategy.evaluate("ABC", 98, 1, client));
        }
    }

    @Test void coldLongCanExitOnFirstScanEvenAfterMorningButCannotReopen() {
        for (int minute : new int[]{45, 120, 275, 389}) {
            var orb = new OpeningRangeBreakoutStrategy();
            orb.setNowSupplier(() -> OPEN.plusMinutes(minute));
            var feed = feed(bars(minute + 1), minute);
            assertInstanceOf(TradingSignal.Sell.class, orb.evaluate("ABC",98,1,feed));
            if (minute >= 120) assertInstanceOf(TradingSignal.Hold.class, orb.evaluate("ABC",106,0,feed));
        }
    }

    @Test void incompleteOpeningRangeCannotInventAfternoonExit() {
        var orb = new OpeningRangeBreakoutStrategy();
        orb.setNowSupplier(() -> OPEN.plusMinutes(275));
        var data = bars(275);
        data.removeFirst();
        assertInstanceOf(TradingSignal.Hold.class,orb.evaluate("ABC",98,1,feed(data,275)));
        assertFalse(orb.hasLevel("ABC"));
    }

    @Test void rangeBoundBreakoutNeedsDirectionalEvidenceButExitsDoNot() {
        var feed = new HistoricalReplayBrokerClient(OPEN.plusMinutes(45).toInstant());
        feed.loadBars("ABC","1Min",bars(45));
        var manager = new StrategyManager(feed);
        manager.setNowSupplier(() -> OPEN.plusMinutes(45));
        var regime = com.trading.analysis.MarketRegimeDetector.MarketRegime.RANGE_BOUND;
        assertInstanceOf(TradingSignal.Hold.class,manager.evaluate("ABC",106,0,regime));
        assertInstanceOf(TradingSignal.Sell.class,manager.evaluate("ABC",98,1,regime));
        for (var scenario : List.of("falling","low-volume","down-day","confirmed")) {
            var history = new ArrayList<Bar>();
            for (int i=0; i<60; i++) {
                double px = scenario.equals("falling") ? 125 - i * 0.3 :
                        (i==59 && scenario.equals("down-day") ? 107 : 100);
                long volume = i==59 && scenario.equals("low-volume") ? 2 : 100;
                history.add(new Bar(OPEN.minusDays(65-i).toInstant(),px,px,px,px,volume));
            }
            feed.loadBars("ABC","1Day",history);
            var signal = manager.evaluate("ABC",106,0,regime);
            if (scenario.equals("confirmed")) assertInstanceOf(TradingSignal.Buy.class,signal);
            else assertInstanceOf(TradingSignal.Hold.class,signal,scenario);
        }
    }

    @Test void gapsDuplicatesAndMalformedBarsDoNotPoisonCache() {
        var strategy = new OpeningRangeBreakoutStrategy();
        strategy.setNowSupplier(() -> OPEN.plusMinutes(45));
        var data = bars(30);
        var client = feed(data, 45);
        var first = data.removeFirst();
        assertInstanceOf(TradingSignal.Hold.class, strategy.evaluate("ABC", 106, 0, client));
        assertFalse(strategy.hasLevel("ABC"));
        for (var invalid : List.of(data.getFirst(),
                new Bar(first.timestamp(), 100, 99, 98, 100, 20),
                new Bar(first.timestamp(), 100, 101, Double.NaN, 100, 20))) {
            data.addFirst(invalid);
            assertInstanceOf(TradingSignal.Hold.class, strategy.evaluate("ABC", 106, 0, client));
            assertFalse(strategy.hasLevel("ABC"));
            data.removeFirst();
        }
        data.addFirst(first);
        assertInstanceOf(TradingSignal.Buy.class, strategy.evaluate("ABC", 106, 0, client));
        assertInstanceOf(TradingSignal.Hold.class, strategy.evaluate("ABC", 0, 2, client));
        assertInstanceOf(TradingSignal.Sell.class, strategy.evaluate("ABC", 98, 2, client));
    }
}
