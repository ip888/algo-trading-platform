package com.trading.strategy;

import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import com.trading.api.model.Bar;
import com.trading.strategy.IntradayEngine.Proposal;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;
import com.trading.analysis.DecisionCycle;
import com.trading.backtest.HistoricalReplayBrokerClient;


import static com.trading.analysis.MarketRegimeDetector.MarketRegime.*;
import static org.junit.jupiter.api.Assertions.*;

class RankedUniverseTest {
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


    static final Instant CUT = OPEN.plusSeconds(7*300);
    private static final DecisionCycle CYCLE = new DecisionCycle(CUT,DecisionCycle.Phase.READY);

    @Test void incompleteAndMisalignedDataAreUnavailable() {
        var gap = breakout(7);
        gap.remove(2);
        assertNull(RankedUniverse.pick("A",gap,flat(7),RANGE_BOUND,false,CUT));
        assertNull(RankedUniverse.pick("A",breakout(7),flat(6),RANGE_BOUND,false,CUT));
        var forming = breakout(8);
        assertTrue(RankedUniverse.pick("A",forming,flat(7),RANGE_BOUND,false,CUT).best().isEmpty());
    }

    @Test void benchmarkReadOnceExitsFirstNoReuseOrCrossRegime() {
        var rank = new RankedUniverse();
        var calls = new HashMap<String,Integer>();
        java.util.function.Function<String,List<Bar>> feed = s -> {
            calls.merge(s,1,Integer::sum);
            return "A".equals(s) ? breakout(7) : flat(7);
        };
        var input = List.of("B","A","HELD");
        var held = Set.of("HELD");
        var snap = rank.scan(CYCLE,input,held,Set.of(),RANGE_BOUND,feed);
        assertEquals(List.of("HELD","A","B"), List.copyOf(snap.order(input,held)));
        rank.scan(CYCLE,input,held,Set.of(),RANGE_BOUND,feed);
        assertEquals(Map.of("A",1,"B",1,"SPY",1),calls);
        assertNull(rank.take(snap,"A",WEAK_BEAR,CUT));
        assertNull(rank.take(snap,"A",RANGE_BOUND,CUT.plusSeconds(120)));
        assertNotNull(rank.take(snap,"A",RANGE_BOUND,CUT));
        assertNull(rank.take(snap,"A",RANGE_BOUND,CUT.plusSeconds(60)));
    }

    @Test void outageAndExitOnlyDoNotInventCandidates() {
        var rank = new RankedUniverse();
        var snap = rank.scan(CYCLE,List.of("A"),Set.of(),Set.of(),WEAK_BEAR,
                s -> { throw new IllegalArgumentException(); });
        assertTrue(snap.picks().isEmpty());
        assertEquals(1,snap.missing());
        var blocked = new DecisionCycle(CUT,DecisionCycle.Phase.EXIT_ONLY);
        assertTrue(rank.scan(blocked,List.of("A"),Set.of(),Set.of(),STRONG_BEAR,
                s -> fail("read despite exit-only")).picks().isEmpty());
    }

    @Test void realOpeningRangeUsesOnlyCompletedSixBarsInHistoricalMode() {
        var broker = new HistoricalReplayBrokerClient(CUT);
        broker.loadBars("A","5Min",breakout(7));
        var strategy = new OpeningRangeBreakoutStrategy();
        strategy.setNowSupplier(() -> CUT.atZone(java.time.ZoneId.of("America/New_York")));
        assertInstanceOf(TradingSignal.Hold.class, strategy.evaluate("A",100.8,0,broker));
        broker.useFiveMinuteOpening(true);
        assertInstanceOf(TradingSignal.Buy.class, strategy.evaluate("A",100.8,0,broker));
        assertInstanceOf(TradingSignal.Sell.class, strategy.evaluate("A",99,1,broker));
    }
}
