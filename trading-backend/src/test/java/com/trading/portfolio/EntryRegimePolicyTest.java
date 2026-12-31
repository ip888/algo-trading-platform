package com.trading.portfolio;

import com.trading.analysis.EntryRegimePolicy;
import com.trading.analysis.MarketRegimeDetector;
import com.trading.analysis.MarketRegimeDetector.*;
import com.trading.api.BrokerClient;
import com.trading.api.model.Bar;
import com.trading.filters.VolatilityFilter.Observation;
import com.trading.strategy.StrategyManager;
import com.trading.strategy.TradingSignal;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.time.ZoneId;
import java.util.stream.IntStream;

import static com.trading.analysis.MarketRegimeDetector.MarketRegime.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EntryRegimePolicyTest extends ProfileManagerTestBase {
    private static final Instant OPEN = Instant.parse("2026-12-22T14:30:00Z");

    static MarketRegimeAnalysis reading(MarketRegime regime, double confidence, double vix) {
        return new MarketRegimeAnalysis(regime, confidence,
            new TrendAnalysis(TrendDirection.NEUTRAL, .6, 100, 100, 100, false, false),
            new VolumeAnalysis(VolumeTrend.STABLE, 100, 100, 1),
            new BreadthAnalysis(.5, 4, 4, 1), vix, OPEN);
    }

    @Test void everyBuyTypeIsFilteredButExitsSurviveAcrossAllRegimes() {
        for (var regime : MarketRegime.values()) {
            var sell = new TradingSignal.Sell("exit");
            assertSame(sell, EntryRegimePolicy.filter(sell, regime));
            for (TradingSignal signal : java.util.List.<TradingSignal>of(
                    new TradingSignal.Buy("test"), new TradingSignal.ScalpBuy("test", 1, 2))) {
                var actual = EntryRegimePolicy.filter(signal, regime);
                if (regime == HIGH_VOLATILITY) assertInstanceOf(TradingSignal.Hold.class, actual);
                else assertSame(signal, actual);
                assertInstanceOf(TradingSignal.Hold.class, EntryRegimePolicy.filter(signal, null));
            }
        }
    }

    @Test void actualBreakoutCannotBypassExitOnlyAndBreakdownStillSells() throws Exception {
        var client = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        var strategy = new StrategyManager(client);
        strategy.setNowSupplier(() -> OPEN.plusSeconds(2700).atZone(ZoneId.of("America/New_York")));
        when(client.getBars(eq("ABC"), eq("1Min"), anyInt())).thenReturn(
            IntStream.range(0, 30).mapToObj(i -> new Bar(OPEN.plusSeconds(60L*i), 100, 100.5, 99.5, 100, 1000L)).toList());
        when(client.getMarketHistory("ABC", 100)).thenReturn(
            IntStream.range(0,100).mapToObj(i -> new Bar(OPEN.minusSeconds(86400L*(100-i)),
                98, 101, 97, 98 + i*.02, 1000L)).toList());
        assertInstanceOf(TradingSignal.Buy.class, strategy.evaluate("ABC", 102, 0, RANGE_BOUND));
        assertEquals("ORB", strategy.getActiveStrategy());
        var strict = new StrategyManager(client,null,new com.trading.config.Config());
        strict.setNowSupplier(() -> OPEN.plusSeconds(2700).atZone(ZoneId.of("America/New_York")));
        for (var regime : MarketRegime.values()) {
            var result = strict.evaluate("ABC",102,0,regime);
            if (regime == STRONG_BEAR || regime == WEAK_BEAR || regime == HIGH_VOLATILITY)
                assertInstanceOf(TradingSignal.Hold.class,result,regime.name());
            else assertInstanceOf(TradingSignal.Buy.class,result,regime.name());
            assertInstanceOf(TradingSignal.Sell.class,strict.evaluate("ABC",98,1,regime),regime.name());
        }
        assertInstanceOf(TradingSignal.Hold.class, strategy.evaluate("ABC", 102, 0, HIGH_VOLATILITY));
        assertInstanceOf(TradingSignal.Sell.class, strategy.evaluate("ABC", 98, 1, HIGH_VOLATILITY));
    }

    @Test void lowConfidenceNeverDowngradesHighVolatilityAndUnknownCannotAuthorizeRange() {
        assertFalse(EntryRegimePolicy.resolve(reading(HIGH_VOLATILITY, .1, 24), .6).admits(RANGE_BOUND));
        assertFalse(EntryRegimePolicy.resolve(reading(STRONG_BULL, .1, 27), .6).admits(RANGE_BOUND));
        assertFalse(EntryRegimePolicy.resolve(reading(RANGE_BOUND, .9, Double.NaN), .6).known());
        assertTrue(EntryRegimePolicy.resolve(reading(WEAK_BULL, .4, 19), .6).admits(RANGE_BOUND));
        assertFalse(EntryRegimePolicy.simple(new Observation(VolatilitySource.UNAVAILABLE, Double.NaN)).known());
        assertFalse(EntryRegimePolicy.simple(new Observation(VolatilitySource.VIXY_PROXY, Double.NaN)).admits(STRONG_BEAR));
    }

    @Test void bearishPersistenceCannotAccumulateOvernightOrThroughUnknownData() {
        var now = OPEN.plusSeconds(600);
        assertEquals(OPEN, ProfileManager.bearishStart(OPEN,now,STRONG_BEAR,true,true));
        assertEquals(now, ProfileManager.bearishStart(OPEN.minusSeconds(86400),now,WEAK_BEAR,true,true));
        assertEquals(now, ProfileManager.bearishStart(now.plusSeconds(5),now,WEAK_BEAR,true,true));
        assertNull(ProfileManager.bearishStart(OPEN,now,WEAK_BEAR,false,true));
        assertNull(ProfileManager.bearishStart(OPEN,now,WEAK_BEAR,true,false));
        assertNull(ProfileManager.bearishStart(OPEN,now,RANGE_BOUND,true,true));
    }

    @Test void regimeChangeAfterSizingOrAdmissionInvalidatesDecision() throws Exception {
        setUpCommon();
        var detector = mock(MarketRegimeDetector.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        setField("regimeDetector", detector);
        setField("scanSource", VolatilitySource.VIX);
        when(mockConfig.isRegimeDetectionEnabled()).thenReturn(true);
        when(mockConfig.getMinRegimeConfidence()).thenReturn(.6);
        when(detector.getCurrentRegime()).thenReturn(reading(WEAK_BULL,.7,16),
                reading(STRONG_BULL,.8,17), reading(HIGH_VOLATILITY,.9,30))
                .thenThrow(new IllegalStateException());
        assertTrue(profileManager.entryRegimeStillValid(WEAK_BULL,16));
        assertFalse(profileManager.entryRegimeStillValid(WEAK_BULL,16));
        assertFalse(profileManager.entryRegimeStillValid(STRONG_BULL,17));
        assertFalse(profileManager.entryRegimeStillValid(STRONG_BULL,17));
    }

    @Test void unknownScanDoesNotTurnIntoAnOrderOrReuseAnOldBuy() throws Exception {
        setUpCommon();
        setField("entryRegimeUnknown", true);
        var method = ProfileManager.class.getDeclaredMethod("handleBuy", String.class, Bar.class,
            double.class, double.class, double.class, MarketRegime.class, String.class);
        method.setAccessible(true);
        clearInvocations(mockClient);
        method.invoke(profileManager, "ABC", new Bar(Instant.now(), 10, 10, 10, 10, 100),
            1000.0, 1000.0, 20.0, RANGE_BOUND, "[TEST]");
        assertEquals(java.util.List.of("BUY_REGIME_UNKNOWN"), getField("reasons"));
        verifyNoInteractions(mockClient);
    }
}
