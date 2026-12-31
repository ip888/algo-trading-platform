package com.trading.strategy;

import com.trading.api.model.Bar;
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

    private static StrategyManager fixture() {
        var broker = new HistoricalReplayBrokerClient(CUT);
        broker.useFiveMinuteOpening(true);
        broker.loadBars("A","5Min",breakout(7));
        var days = new ArrayList<Bar>();
        for (int i=60;i>0;i--)
            days.add(new Bar(OPEN.minusSeconds(86400L*i),99,100,98,99,1000));
        broker.loadBars("A","1Day",days);
        var manager = new StrategyManager(broker);
        manager.setNowSupplier(() -> CUT.atZone(java.time.ZoneId.of("America/New_York")));
        return manager;
    }

    @Test void matchingBreakoutCanEnterWithoutChangingSizing() {
        for (var mode : List.of(RANGE_BOUND,WEAK_BEAR,STRONG_BULL)) {
            var manager = fixture();
            var pick = RankedUniverse.pick("A",breakout(7),flat(7),mode,false,CUT);
            var signal = CYCLE.signal(() -> {
                var base = manager.evaluate("A",100.8,0,mode);
                return manager.routeRanked("A",100.8,mode,base,pick);
            });
            assertInstanceOf(TradingSignal.Buy.class,signal);
            assertEquals("E2_ORB / ORB",manager.getActiveStrategy());
            assertEquals(.5,manager.getLastSignalConfidence());
            assertTrue(manager.entryGates().contains(StrategyGate.E2_SELECTED));
        }
    }

    @Test void vetoAndExitSurvivePositiveIntradayScores() {
        var manager = fixture();
        var pick = RankedUniverse.pick("A",breakout(7),flat(7),RANGE_BOUND,false,CUT);
        for (TradingSignal original : List.of(new TradingSignal.Sell("risk"),new TradingSignal.Hold("veto"))) {
            var signal = CYCLE.signal(() -> {
                manager.evaluate("A",100.8,0,RANGE_BOUND);
                return manager.routeRanked("A",100.8,RANGE_BOUND,original,pick);
            });
            assertSame(original,signal);
        }
        var bear = CYCLE.signal(() -> {
            var base = manager.evaluate("A",100.8,0,STRONG_BEAR);
            return manager.routeRanked("A",100.8,STRONG_BEAR,base,pick);
        });
        assertInstanceOf(TradingSignal.Hold.class,bear);
    }

    @Test void incompleteOrDivergentDataCannotAuthorizeBreakout() {
        var manager = fixture();
        var pick = RankedUniverse.pick("A",breakout(7),flat(7),RANGE_BOUND,false,CUT);
        var none = RankedUniverse.pick("A",flat(7),flat(7),RANGE_BOUND,false,CUT);
        for (var candidate : Arrays.asList(null,none,pick)) {
            var signal = CYCLE.signal(() -> {
                var base = manager.evaluate("A",101.5,0,RANGE_BOUND);
                assertInstanceOf(TradingSignal.Buy.class,base);
                return manager.routeRanked("A",101.5,RANGE_BOUND,base,candidate);
            });
            assertInstanceOf(TradingSignal.Hold.class,signal);
        }
    }

    private static RankedUniverse.Pick candidate(com.trading.analysis.MarketRegimeDetector.MarketRegime mode, String market, String... sources) {
        return new RankedUniverse.Pick("A",mode,CUT,100,market,Arrays.stream(sources)
                .map(s -> new IntradayEngine.Proposal(s,.9,true,"test")).toList(),10000,.002);
    }

    @Test void confirmationUsesIndependentEvidenceInWeakBear() {
        assertFalse(candidate(WEAK_BEAR,"RANGE","TREND","TREND").qualityConfirmed());
        assertFalse(candidate(WEAK_BEAR,"RANGE","TREND","MOMENTUM").qualityConfirmed());
        assertTrue(candidate(WEAK_BEAR,"UP","TREND","MOMENTUM").qualityConfirmed());
        assertTrue(candidate(WEAK_BEAR,"RANGE","MEAN_REVERSION").qualityConfirmed());
        assertTrue(candidate(WEAK_BEAR,"RANGE","ORB","MOMENTUM").qualityConfirmed());
        assertEquals(.9,candidate(WEAK_BEAR,"DOWN","TREND").score());
        assertEquals(.9,candidate(WEAK_BULL,"UP","TREND").score());
    }

    @Test void rangeRanksContinuationBelowReversalWithoutIncreasingSize() {
        var preferred = candidate(RANGE_BOUND,"RANGE","MEAN_REVERSION");
        var isolated = candidate(RANGE_BOUND,"RANGE","MOMENTUM");
        assertTrue(isolated.score()>0 && isolated.score()<preferred.score());
        var manager = new StrategyManager(new HistoricalReplayBrokerClient(CUT));
        var buy = new TradingSignal.Buy("eligible base");
        for (var mode : List.of(WEAK_BEAR,RANGE_BOUND,WEAK_BULL)) {
            var routed = CYCLE.signal(() -> {
                manager.evaluate("A",100,0,mode);
                return manager.routeRanked("A",100,mode,buy,candidate(mode,"RANGE","MOMENTUM"));
            });
            if (mode==WEAK_BEAR) {
                assertInstanceOf(TradingSignal.Hold.class,routed);
                assertTrue(manager.entryGates().contains(StrategyGate.E2_WEAK_BEAR_QUALITY));
            } else {
                assertSame(buy,routed);
                assertEquals(mode==RANGE_BOUND,manager.entryGates().contains(StrategyGate.E2_RANGE_DEFERRED));
                assertEquals(mode==RANGE_BOUND ? .45 : .9,manager.rankedScore());
                assertEquals(.5,manager.getLastSignalConfidence());
            }
        }
    }

    @Test void participationAndAvailableSharesOnlyReorderCurrentAffordableCandidates() {
        var proposals = List.of(new IntradayEngine.Proposal("MEAN_REVERSION",.9,true,"test"));
        var thin = new RankedUniverse.Pick("A",RANGE_BOUND,CUT,100,"RANGE",proposals,5000,.0003);
        var liquid = new RankedUniverse.Pick("B",RANGE_BOUND,CUT,100,"RANGE",proposals,2e6,.002);
        var snapshot = new RankedUniverse.Snapshot(Map.of("A",thin,"B",liquid),"RANGE",0,CUT);
        var prices = Map.of("A",bar(0,100,100,1000),"B",bar(0,100,100,1000));
        var names = new ArrayList<>(List.of("A","B","Z"));
        snapshot.prioritize(names,prices,250,10,RANGE_BOUND,CUT.plusSeconds(120));
        assertEquals(List.of("A","B","Z"),names);
        snapshot.prioritize(names,prices,250,10,WEAK_BEAR,CUT);
        assertEquals(List.of("A","B","Z"),names);
        snapshot.prioritize(names,prices,250,10,RANGE_BOUND,CUT);
        assertEquals(List.of("B","A","Z"),names);
        assertEquals(0,liquid.capitalPriority(251,250,10));
        assertEquals(0,liquid.capitalPriority(100,Double.NaN,10));
        assertTrue(liquid.capitalPriority(125,250,10)>liquid.capitalPriority(126,250,10));
        assertTrue(liquid.capitalPriority(125,250,10)<=liquid.score());
    }
}
