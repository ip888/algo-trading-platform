package com.trading.strategy;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.api.model.Bar;
import com.trading.strategy.IntradayEngine.Proposal;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static com.trading.analysis.MarketRegimeDetector.MarketRegime.*;
import static org.junit.jupiter.api.Assertions.*;

class IntradayEngineTest {
    private static final Instant OPEN = Instant.parse("2026-06-01T13:30:00Z");

    private static List<Bar> flat(int n) {
        List<Bar> bars = new ArrayList<>();
        for (int i = 0; i < n; i++) bars.add(bar(i, 100, 100, 1000));
        return bars;
    }

    private static Bar bar(int i, double open, double close, long volume) {
        return new Bar(OPEN.plusSeconds(i * 300L), open, Math.max(open, close) + 0.05,
                Math.min(open, close) - 0.05, close, volume);
    }

    private static List<Bar> breakout(int n) {
        var bars = flat(n);
        bars.set(n - 1, bar(n - 1, 100, 100.8, 2000));
        return bars;
    }

    private static Proposal proposal(List<Bar> bars, String source) {
        return IntradayEngine.evaluate(bars, flat(bars.size()), STRONG_BULL, false).stream()
                .filter(p -> source.equals(p.source())).findFirst().orElseThrow();
    }

    private static void blocked(List<Bar> bars, List<Bar> spy, MarketRegime regime, boolean inverse, String reason) {
        List<Proposal> results = IntradayEngine.evaluate(bars, spy, regime, inverse);
        assertEquals(List.of("ORB", "MOMENTUM", "MEAN_REVERSION", "TREND"),
                results.stream().map(Proposal::source).toList());
        for (Proposal p : results) {
            assertFalse(p.eligible());
            assertEquals(0.0, p.score());
            assertEquals(reason, p.reason());
        }
    }

    @Test void openingRangeIsFixedBufferedAndExpiresAfterThe1130Close() {
        blocked(flat(6), flat(6), STRONG_BULL, false, "WARMUP");
        assertTrue(proposal(breakout(7), "ORB").eligible());
        assertTrue(proposal(breakout(24), "ORB").eligible());
        assertFalse(proposal(breakout(25), "ORB").eligible());
        var bars = breakout(8);
        bars.set(7, bar(7, 100, 100.24, 2000));
        assertFalse(proposal(bars, "ORB").eligible());
        bars.set(6, bar(6, 100, 100.4, 1000));
        bars.set(7, bar(7, 100.4, 100.8, 2000));
        assertFalse(proposal(bars, "ORB").eligible());
    }

    @Test void momentumNeedsParticipationAndCanFireBelowOpeningHigh() {
        var bars = breakout(7);
        bars.set(1, bar(1, 101, 100, 1000));
        assertTrue(proposal(bars, "MOMENTUM").eligible());
        assertFalse(proposal(bars, "ORB").eligible());
        bars.set(6, bar(6, 100, 100.8, 1000));
        assertFalse(proposal(bars, "MOMENTUM").eligible());
    }

    @Test void recoveryRequiresAnExistingDipAndACloseThroughPriorHigh() {
        var bars = flat(7);
        bars.set(5, bar(5, 99.3, 99.2, 1000));
        bars.set(6, bar(6, 99.2, 99.85, 1000));
        assertTrue(proposal(bars, "MEAN_REVERSION").eligible());
        assertFalse(proposal(bars, "TREND").eligible());
        bars.set(5, bar(5, 100, 99.2, 1000));
        assertFalse(proposal(bars, "MEAN_REVERSION").eligible());
    }

    @Test void steadyTrendDoesNotRequireAbnormalVolume() {
        var bars = flat(10);
        for (int i = 0; i < bars.size(); i++) bars.set(i, bar(i, 100 + i * 0.12, 100.1 + i * 0.12, 1000));
        assertTrue(proposal(bars, "TREND").eligible());
        assertFalse(proposal(bars, "MOMENTUM").eligible());
        for (Proposal p : IntradayEngine.evaluate(bars, flat(10), WEAK_BULL, false)) {
            assertTrue(p.score() >= 0 && p.score() <= 1);
        }
    }

    @Test void spyDirectionFiltersInverseAndOrdinaryFundsIndependentlyOfDailyRegime() {
        var bars = breakout(7);
        var spy = flat(7);
        assertEquals("RANGE", IntradayEngine.market(spy));
        blocked(bars, spy, STRONG_BEAR, false, "DAILY_REGIME");
        blocked(bars, spy, HIGH_VOLATILITY, false, "DAILY_REGIME");
        blocked(bars, spy, HIGH_VOLATILITY, true, "DAILY_REGIME");
        blocked(bars, spy, RANGE_BOUND, true, "DAILY_REGIME");
        blocked(bars, spy, null, false, "UNKNOWN_REGIME");
        spy.set(6, bar(6, 100, 100.3, 1000));
        assertEquals("UP", IntradayEngine.market(spy));
        blocked(bars, spy, STRONG_BEAR, true, "SPY_REGIME");
        spy.set(6, bar(6, 100, 99.7, 1000));
        assertEquals("DOWN", IntradayEngine.market(spy));
        blocked(bars, spy, STRONG_BULL, false, "SPY_REGIME");
        assertTrue(IntradayEngine.evaluate(bars, spy, STRONG_BEAR, true).getFirst().eligible());
        spy.set(6, bar(6, 100, 98, 1000));
        assertEquals("HIGH_VOLATILITY", IntradayEngine.market(spy));
        blocked(bars, spy, STRONG_BEAR, true, "SPY_REGIME");
    }

    @Test void rejectsGapsDuplicatesBadOhlcvAndDifferentSessions() {
        var bars = breakout(7);
        blocked(bars, flat(8), RANGE_BOUND, false, "MISALIGNED");
        var winter = bars.stream().map(b -> new Bar(Instant.parse("2026-01-05T14:30:00Z")
                .plusSeconds(b.timestamp().getEpochSecond() - OPEN.getEpochSecond()),
                b.open(), b.high(), b.low(), b.close(), b.volume())).toList();
        assertEquals("UP", IntradayEngine.market(winter));
        blocked(bars, winter, RANGE_BOUND, false, "MISALIGNED");
        assertEquals("UNKNOWN", IntradayEngine.market(null));
        assertEquals("UNKNOWN", IntradayEngine.market(flat(79)));
        assertEquals("UNKNOWN", IntradayEngine.market(bars.subList(1, 7)));
        for (Bar bad : List.of(bars.get(1), bars.get(3), bar(2, 100, 100, 0),
                bar(2, 100, Double.NaN, 1000), new Bar(null, 100, 101, 99, 100, 1000),
                new Bar(bars.get(2).timestamp(), 100, 99, 98, 100, 1000))) {
            bars.set(2, bad);
            blocked(bars, flat(7), RANGE_BOUND, false, "INVALID_BARS");
            assertEquals("UNKNOWN", IntradayEngine.market(bars));
        }
    }
}
