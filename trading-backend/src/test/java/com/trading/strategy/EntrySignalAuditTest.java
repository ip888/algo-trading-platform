package com.trading.strategy;

import com.trading.analysis.*;
import com.trading.api.BrokerClient;
import com.trading.api.model.Bar;
import com.trading.config.Config;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.util.stream.IntStream;

import static com.trading.analysis.MarketRegimeDetector.MarketRegime.*;
import static com.trading.analysis.MultiTimeframeAnalyzer.SignalType.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EntrySignalAuditTest {
    private static final Instant CUT = Instant.parse("2026-12-30T18:00:00Z");
    private final BrokerClient broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    private final Config config = mock(Config.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    private final DecisionCycle ready = DecisionCycle.at(CUT, new EntryRegimePolicy.Decision(RANGE_BOUND, true));

    private static List<Bar> bars(int width, double slope) {
        return IntStream.range(0, 100).mapToObj(i -> {
            double v = 100 + slope * i;
            return new Bar(CUT.minusSeconds((100L - i) * width), v, v+.1, v-.1, v, 1000L);
        }).toList();
    }

    private MultiTimeframeAnalyzer analyzer(String entry) throws Exception {
        when(config.getMultiTimeframeTimeframes()).thenReturn(List.of("1D"," 15M","1H","1H"));
        when(config.getMultiTimeframeEntryTimeframe()).thenReturn(entry);
        when(config.getMultiTimeframePrimary()).thenReturn("1D");
        when(config.getMultiTimeframeMinAligned()).thenReturn(1);
        when(config.isMultiTimeframeRequireAlignment()).thenReturn(true);
        when(broker.getBars("ABC","15Min",100)).thenReturn(bars(900,-.03));
        when(broker.getBars("ABC","1Hour",100)).thenReturn(bars(3600,.03));
        when(broker.getBars("ABC","1Day",100)).thenReturn(bars(86400,0));
        return new MultiTimeframeAnalyzer(broker,config);
    }

    @Test void differentIntervalsDoNotSilentlySelectFirstChart() throws Exception {
        var hourly = analyzer("1H");
        var a = ready.signal(() -> hourly.analyze("ABC"));
        assertEquals(3,a.signals().size());
        assertEquals(BUY,a.recommendation());
        verify(broker,times(1)).getBars("ABC","1Hour",100);
        var quarter = analyzer("15M");
        assertEquals(SELL,ready.signal(() -> quarter.analyze("ABC")).recommendation());
    }

    @Test void flatMarketsAreNeitherBearishNorBullish() throws Exception {
        var a = analyzer("15M");
        when(broker.getBars("ABC","15Min",100)).thenReturn(bars(900,0));
        when(broker.getBars("ABC","1Hour",100)).thenReturn(bars(3600,0));
        var result = ready.signal(() -> a.analyze("ABC"));
        assertEquals(HOLD,result.recommendation());
        assertTrue(result.signals().stream().allMatch(s -> s.trend()==MultiTimeframeAnalyzer.TrendDirection.NEUTRAL));
    }

    @Test void incompleteEntryDataCannotPromoteAnotherTimeframe() throws Exception {
        var a = analyzer("15M");
        when(broker.getBars("ABC","15Min",100)).thenReturn(List.of());
        var result = ready.signal(() -> a.analyze("ABC"));
        assertEquals(HOLD,result.recommendation());
        assertFalse(result.aligned());
        when(broker.getMarketHistory("ABC",100)).thenReturn(bars(86400,.03));
        var manager = new StrategyManager(broker,a);
        manager.setNowSupplier(() -> CUT.atZone(ZoneId.of("America/New_York")));
        assertEquals("DEC_MTF_UNAVAILABLE",
            StrategyManager.decisionCode(ready.signal(() -> manager.evaluate("ABC",103,0,RANGE_BOUND))));
    }

    @Test void validClosedBuyAndBearishDecisionRemainReachable() throws Exception {
        var a = analyzer("15M");
        when(broker.getMarketHistory("ABC",100)).thenReturn(bars(86400,.03));
        when(broker.getBars("ABC","15Min",100)).thenReturn(bars(900,.03));
        when(broker.getBars("ABC","1Day",100)).thenReturn(bars(86400,.03));
        var m = new StrategyManager(broker,a);
        m.setNowSupplier(() -> CUT.atZone(ZoneId.of("America/New_York")));
        assertInstanceOf(TradingSignal.Buy.class,ready.signal(() -> m.evaluate("ABC",103,0,RANGE_BOUND)));
        assertInstanceOf(TradingSignal.Hold.class,ready.signal(() -> m.evaluate("ABC",103,0,HIGH_VOLATILITY)));
        var bearish = new StrategyManager(broker,analyzer("15M"));
        bearish.setNowSupplier(() -> CUT.atZone(ZoneId.of("America/New_York")));
        assertEquals("DEC_MTF_SELL",StrategyManager.decisionCode(ready.signal(() -> bearish.evaluate("ABC",98,0,RANGE_BOUND))));
    }

    @Test void shadowCannotAlterExitOrReuseItsResultForHeldStock() throws Exception {
        var mtf = analyzer("15M");
        when(broker.getMarketHistory("ABC",100)).thenReturn(bars(86400,.03));
        when(config.getMtfDirectBuyConfidenceThreshold()).thenReturn(.7);
        var manager = new StrategyManager(broker,mtf,config);
        manager.setNowSupplier(() -> CUT.atZone(ZoneId.of("America/New_York")));
        org.slf4j.MDC.put("decision","test-marker");
        try {
            var actual = ready.signal(() -> manager.evaluate("ABC",98,0,RANGE_BOUND));
            assertEquals("DEC_MTF_SELL",StrategyManager.decisionCode(actual));
            assertEquals("Multi-timeframe",manager.getActiveStrategy());
            assertEquals(.5,manager.getLastSignalConfidence());
            assertEquals(MtfEntryAudit.Route.BEARISH,manager.lastMtfAudit().route());
            assertNotEquals(MtfEntryAudit.Outcome.ERROR,manager.lastMtfAudit().outcome());
            assertEquals("test-marker",org.slf4j.MDC.get("decision"));
            verify(broker,times(1)).getMarketHistory("ABC",100);
            verify(broker,times(1)).getBars("ABC","15Min",100);
            assertInstanceOf(TradingSignal.Sell.class,manager.evaluate("ABC",98,1,RANGE_BOUND));
            assertNull(manager.lastMtfAudit());
        } finally {
            org.slf4j.MDC.remove("decision");
        }
    }

    @Test void twoCompletedSessionsNotTwoPollsAndNoAutomaticRearming() {
        var d = new StrategyManager.Deferral();
        for (int i=0; i<100; i++) assertEquals(0,d.advance(10));
        assertEquals(1,d.advance(13));
        assertEquals(1,d.advance(13));
        assertEquals(2,d.advance(14));
        assertEquals(2,d.advance(14));
        assertEquals(2,d.advance(15));
        assertEquals(0,d.advance(9));
    }

    @Test void missingAndStaleQuotesDoNotCreateSyntheticRankings() throws Exception {
        var now = Instant.now();
        when(broker.getLatestBar("VIX")).thenReturn(Optional.of(new Bar(now,20,20,20,20,100)));
        when(broker.getLatestBar("OIH")).thenReturn(Optional.empty());
        when(broker.getLatestBar("XOP")).thenReturn(Optional.of(new Bar(now.minusSeconds(360),20,20,20,20,100)));
        when(broker.getLatestBar("ABC")).thenReturn(Optional.of(new Bar(now,20,20,20,20,100)));
        var analysis = new MarketAnalyzer(broker).analyze(List.of("OIH","XOP","ABC"));
        assertEquals(Set.of("ABC"),analysis.assetScores().keySet());
        assertEquals("ABC",analysis.topAsset());
    }

    @Test void configuredBreakoutRequiresFreshClosedEventAndCannotReplay() throws Exception {
        var open = Instant.parse("2026-12-30T14:30:00Z");
        var at = open.plusSeconds(45*60);
        var scan = DecisionCycle.at(at, new EntryRegimePolicy.Decision(RANGE_BOUND,true));
        var cursor = new DecisionCycle.Cursor(open);
        var event = new Bar(at.minusSeconds(60),101,102,100,102,1000);
        var opening = IntStream.range(0,30).mapToObj(i ->
            new Bar(open.plusSeconds(i*60L),100,100.5,99.5,100,1000)).toList();
        when(broker.getBars(eq("ABC"), eq("1Min"), anyInt())).thenReturn(opening);
        when(broker.getMarketHistory("ABC",100)).thenReturn(bars(86400,.01));
        var live = new Config();
        var manager = new StrategyManager(broker,new MultiTimeframeAnalyzer(broker,live),live);
        manager.setNowSupplier(() -> at.atZone(ZoneId.of("America/New_York")));
        var first = scan.next("ABC",List.of(event),at,cursor);
        assertEquals(DecisionCycle.Outcome.NEW_BAR,first.outcome());
        assertInstanceOf(TradingSignal.Buy.class,
            scan.signal(() -> manager.evaluate("ABC",first.bar().close(),0,RANGE_BOUND)));
        assertEquals("ORB",manager.getActiveStrategy());
        assertEquals(DecisionCycle.Outcome.REPEATED,scan.next("ABC",List.of(event),at,cursor).outcome());
        var unavailable = DecisionCycle.at(at, new EntryRegimePolicy.Decision(RANGE_BOUND,false));
        assertFalse(unavailable.ready());
        assertEquals(DecisionCycle.Outcome.WAIT_BAR,unavailable.next("ABC",List.of(event),at,cursor).outcome());
    }
}
