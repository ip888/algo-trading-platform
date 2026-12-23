package com.trading.analysis;

import com.trading.api.BrokerClient;
import com.trading.api.model.Bar;
import com.trading.config.Config;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static com.trading.analysis.MarketRegimeDetector.MarketRegime.HIGH_VOLATILITY;
import static com.trading.analysis.MarketRegimeDetector.VolatilitySource.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MarketRegimeDetectorFreshnessTest {
    private final BrokerClient client = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    private final RegimeClassifierClient sidecar = mock(RegimeClassifierClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    private Instant now = Instant.parse("2021-01-11T15:30:00Z");
    private MarketRegimeDetector detector;

    private Bar bar(double price, long age) {
        return new Bar(now.minusSeconds(age), price, price, price, price, 100);
    }

    @BeforeEach
    void setup() throws Exception {
        Config config = mock(Config.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(config.getRegimeMAShort()).thenReturn(2);
        when(config.getRegimeMALong()).thenReturn(4);
        when(config.getRegimeVolumePeriod()).thenReturn(3);
        when(config.getRegimeUpdateIntervalMinutes()).thenReturn(15);
        when(client.getMarketHistory(anyString(), anyInt())).thenReturn(
            List.of(bar(10, 500), bar(11, 400), bar(12, 300), bar(13, 200), bar(14, 100)));
        detector = new MarketRegimeDetector(client, config, null, sidecar);
        detector.setNowSupplier(() -> now);
    }

    @Test
    void replayUsesSimulatedTimeAndRefreshesSpikeWithoutReloadingDailyFactors() throws Exception {
        when(client.getLatestBar("VIX")).thenReturn(Optional.of(bar(16, 10)));
        var first = detector.getCurrentRegime();
        assertEquals(VIX, first.volatilitySource());
        assertEquals(now, first.timestamp());
        assertTrue(first.dataAvailable());
        now = now.plusSeconds(59);
        assertSame(first, detector.getCurrentRegime());
        now = now.plusSeconds(1);
        when(client.getLatestBar("VIX")).thenReturn(Optional.of(bar(34, 0)));
        var spike = detector.getCurrentRegime();
        assertEquals(HIGH_VOLATILITY, spike.regime());
        assertEquals(34.0, spike.vix());
        verify(client, times(1)).getMarketHistory("SPY", 14);
        verify(client, times(2)).getLatestBar("VIX");
        verify(client, never()).getLatestBar("VIXY");
        now = now.minusSeconds(90);
        assertFalse(detector.getCurrentRegime().dataAvailable());
    }

    @Test
    void rejectsFutureIndexAndNeverConvertsEtfPriceToIndexPoints() {
        when(client.getLatestBar("VIX")).thenReturn(Optional.of(bar(38, -1)));
        when(client.getLatestBar("VIXY")).thenReturn(Optional.of(bar(200, 300)));
        var proxy = detector.getCurrentRegime();
        assertEquals(VIXY_PROXY, proxy.volatilitySource());
        assertTrue(proxy.dataAvailable());
        assertEquals(20.0, proxy.vix());
        assertNotEquals(HIGH_VOLATILITY, proxy.regime());
        verifyNoInteractions(sidecar);
    }

    @Test
    void cachedQuoteExpiresAtBarBoundaryEvenIfNotYetOneMinuteOld() {
        when(client.getLatestBar("VIX")).thenReturn(Optional.of(bar(32, 300)));
        assertEquals(HIGH_VOLATILITY, detector.getCurrentRegime().regime());
        now = now.plusSeconds(1);
        var missing = detector.getCurrentRegime();
        assertEquals(UNAVAILABLE, missing.volatilitySource());
        assertFalse(missing.dataAvailable());
        assertNotEquals(HIGH_VOLATILITY, missing.regime());
        now = now.plusSeconds(60);
        when(client.getLatestBar("VIXY")).thenReturn(Optional.of(bar(12, 0)));
        assertTrue(detector.getCurrentRegime().dataAvailable());
    }

    @Test
    void missingDailyFactorsRetryWithoutWaitingForDailyCacheExpiry() throws Exception {
        when(client.getLatestBar("VIX")).thenReturn(Optional.of(bar(14, 0)));
        when(client.getMarketHistory("SPY", 14)).thenReturn(List.of());
        assertFalse(detector.getCurrentRegime().dataAvailable());
        now = now.plusSeconds(60);
        when(client.getMarketHistory("SPY", 14)).thenReturn(
            List.of(bar(10, 500), bar(11, 400), bar(12, 300), bar(13, 200), bar(14, 100)));
        assertTrue(detector.getCurrentRegime().dataAvailable());
    }
}
