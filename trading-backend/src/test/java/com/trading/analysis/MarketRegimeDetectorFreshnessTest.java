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
            java.util.stream.IntStream.range(0, 8).mapToObj(i -> bar(7+i, (8-i)*86400L)).toList());
        detector = new MarketRegimeDetector(client, config, null, sidecar);
        detector.setNowSupplier(() -> now);
    }

    @Test void dailySnapshotExpiresAtNewYorkDateBoundary() throws Exception {
        now = Instant.parse("2021-01-12T04:59:45Z");
        when(client.getLatestBar("VIX")).thenAnswer(inv -> Optional.of(bar(16, 10)));
        var first = detector.getCurrentRegime();
        assertTrue(first.dataAvailable());
        now = now.plusSeconds(20);
        assertNotSame(first,detector.getCurrentRegime());
        verify(client,times(2)).getMarketHistory("SPY",14);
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
        when(client.getLatestBar("VIXY")).thenReturn(Optional.of(bar(12, 61)));
        assertTrue(detector.getCurrentRegime().dataAvailable());
    }

    @Test
    void missingDailyFactorsRetryWithoutWaitingForDailyCacheExpiry() throws Exception {
        when(client.getLatestBar("VIX")).thenReturn(Optional.of(bar(14, 0)));
        when(client.getMarketHistory("SPY", 14)).thenReturn(List.of());
        assertFalse(detector.getCurrentRegime().dataAvailable());
        now = now.plusSeconds(60);
        when(client.getMarketHistory("SPY", 14)).thenReturn(
            java.util.stream.IntStream.range(0, 8).mapToObj(i -> bar(7+i, (8-i)*86400L)).toList());
        assertTrue(detector.getCurrentRegime().dataAvailable());
    }

    @Test void unavailableInputDoesNotMaskRecoveryOnNextScan() throws Exception {
        var first = detector.getCurrentRegime();
        assertFalse(first.dataAvailable());
        assertEquals("REGIME_NO_VOLATILITY", first.missingInputCode());
        now = now.plusSeconds(5);
        assertSame(first, detector.getCurrentRegime());
        now = now.plusSeconds(15);
        when(client.getLatestBar("VIXY")).thenReturn(Optional.of(bar(31, 80)));
        var recovered = detector.getCurrentRegime();
        assertTrue(recovered.dataAvailable());
        assertEquals(VIXY_PROXY, recovered.volatilitySource());
        assertEquals(20.0, recovered.vix());
        verify(client, times(1)).getMarketHistory("SPY", 14);
        verify(client, times(1)).getBars("VIXY", "1Min", 2);
    }

    @Test void staleProxyCanRecoverOnlyFromACompletedMinuteOfTheSameProxy() throws Exception {
        when(client.getLatestBar("VIXY")).thenReturn(Optional.of(bar(22, 301)));
        when(client.getBars("VIXY", "1Min", 2)).thenReturn(List.of(bar(99, 120)));
        var reading = detector.getCurrentRegime();
        assertTrue(reading.dataAvailable());
        assertEquals(VIXY_PROXY, reading.volatilitySource());
        assertEquals(20.0, reading.vix());
        assertNotEquals(HIGH_VOLATILITY, reading.regime());
        verifyNoInteractions(sidecar);
        verify(client, times(1)).getBars("VIXY", "1Min", 2);
    }

    @Test void badHistoryNeverAuthorizesAnEntry() throws Exception {
        for (var bad : List.of(List.<Bar>of(), List.of(bar(21, 0)), List.of(bar(21, 59)),
                List.of(bar(21, 61)), List.of(bar(21, 360)), List.of(bar(21, -60)),
                List.of(bar(21, 60), bar(22, 120)), List.of(bar(Double.NaN, 60)),
                List.of(new Bar(now.minusSeconds(120), 10, 11, 9, 12, 10)),
                List.of(new Bar(now.minusSeconds(60), 10, 11, 9, 10, 0)))) {
            detector.setNowSupplier(() -> now);
            when(client.getBars("VIXY", "1Min", 2)).thenReturn(bad);
            assertFalse(EntryRegimePolicy.resolve(detector.getCurrentRegime(), .6).known());
        }
        detector.setNowSupplier(() -> now);
        when(client.getBars("VIXY", "1Min", 2)).thenThrow(new IllegalStateException());
        assertFalse(detector.getCurrentRegime().dataAvailable());
    }

    @Test void doNotHideFutureDataOrMissingFactors() throws Exception {
        when(client.getLatestBar("VIXY")).thenReturn(Optional.of(bar(20, -1)));
        assertFalse(detector.getCurrentRegime().dataAvailable());
        verify(client, never()).getBars(anyString(), anyString(), anyInt());
        now = now.plusSeconds(20);
        when(client.getLatestBar("VIX")).thenReturn(Optional.of(bar(33, 0)));
        assertEquals(HIGH_VOLATILITY, detector.getCurrentRegime().regime());
        detector.setNowSupplier(() -> now);
        when(client.getLatestBar("VIX")).thenReturn(Optional.empty());
        when(client.getLatestBar("VIXY")).thenReturn(Optional.of(bar(20, 80)));
        when(client.getMarketHistory("SPY", 14)).thenReturn(List.of());
        var absent = detector.getCurrentRegime();
        assertEquals("REGIME_NO_DAILY_FACTORS", absent.missingInputCode());
        assertFalse(EntryRegimePolicy.resolve(absent, .6).known());
    }

    private List<Bar> spyWindow() throws Exception {
        now = Instant.parse("2026-12-28T16:30:10Z");
        var days = new java.util.ArrayList<Bar>();
        for (int day : new int[]{4,7,8,9,10,11,14,15,16,17,18,21,22,23,24}) {
            double p = 100 + .03 * days.size();
            days.add(new Bar(java.time.LocalDate.of(2026, 12, day)
                .atStartOfDay(java.time.ZoneId.of("America/New_York")).toInstant(),
                p, p + .55, p - .55, p, 100));
        }
        var config = mock(Config.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(config.getRegimeMAShort()).thenReturn(2);
        when(config.getRegimeMALong()).thenReturn(14);
        when(config.getRegimeVolumePeriod()).thenReturn(3);
        when(config.getRegimeUpdateIntervalMinutes()).thenReturn(15);
        when(client.getMarketHistory(anyString(), eq(8))).thenReturn(days.subList(7,15));
        when(client.getMarketHistory("SPY", 24)).thenReturn(days);
        detector = new MarketRegimeDetector(client, config, null, sidecar);
        detector.setNowSupplier(() -> now);
        var minutes = new java.util.ArrayList<Bar>();
        for (int i = 0; i < 11; i++) {
            double p = 100.4 + i * .01;
            minutes.add(new Bar(now.minusSeconds(10 + (11 - i) * 60L), p, p + .02, p - .02, p, 100));
        }
        when(client.getBars("SPY", "1Min", 12)).thenReturn(minutes);
        return minutes;
    }

    @Test void realizedUsesCompletedBarsAcrossHolidayAndExpiresAtMinuteBoundary() throws Exception {
        var minutes = spyWindow();
        minutes.add(bar(120, 10)); // forming minute
        var result = detector.getCurrentRegime();
        assertEquals(SPY_REALIZED, result.volatilitySource());
        assertTrue(EntryRegimePolicy.resolve(result, .6).known());
        assertNotEquals(HIGH_VOLATILITY, result.regime());
        verifyNoInteractions(sidecar);
        now = now.plusSeconds(50);
        minutes.removeLast();
        assertFalse(detector.getCurrentRegime().dataAvailable());
        // The repeated, one-minute-late snapshot is retried exactly once.
        verify(client, times(3)).getBars("SPY", "1Min", 12);
    }

    @Test void realizedNeverReplacesFreshIndexOrProxy() throws Exception {
        spyWindow();
        when(client.getLatestBar("VIX")).thenReturn(Optional.of(bar(35, 60)), Optional.empty());
        when(client.getLatestBar("VIXY")).thenReturn(Optional.of(bar(12, 70)));
        assertEquals(HIGH_VOLATILITY, detector.getCurrentRegime().regime());
        now = now.plusSeconds(60);
        assertEquals(VIXY_PROXY, detector.getCurrentRegime().volatilitySource());
        verify(client, never()).getBars("SPY", "1Min", 12);
    }

    @Test void realizedRejectsGapsMissingVolumeAndFutureBars() throws Exception {
        var minutes = spyWindow();
        var days = client.getMarketHistory("SPY", 24);
        days.add(bar(120, 20));
        assertNotNull(SpyVolatility.assess(SpyVolatility.completedHistory(days, now), minutes, now));
        days.removeLast();
        var saved = days.set(5, days.get(4));
        assertNull(SpyVolatility.assess(days, minutes, now));
        days.set(5, saved);
        var m = minutes.set(5, minutes.get(4));
        assertNull(SpyVolatility.assess(days, minutes, now));
        minutes.set(5, new Bar(m.timestamp(), 100, 100, 100, 100, 0));
        assertNull(SpyVolatility.assess(days, minutes, now));
        minutes.set(5, m);
        minutes.add(bar(100, -50));
        assertFalse(detector.getCurrentRegime().dataAvailable());
    }

    @Test void realizedStressAlwaysVetoesBuys() throws Exception {
        var minutes = spyWindow();
        minutes.set(10, bar(103, 70));
        var result = detector.getCurrentRegime();
        assertEquals(SPY_REALIZED, result.volatilitySource());
        assertEquals(HIGH_VOLATILITY, EntryRegimePolicy.resolve(result, .99).regime());
    }

    @Test void formingProxyTailDoesNotHideCompletedMinute() throws Exception {
        when(client.getBars("VIXY", "1Min", 2)).thenReturn(List.of(bar(22, 60), bar(23, 0)));
        var a = detector.getCurrentRegime();
        assertEquals(VIXY_PROXY, a.volatilitySource());
        assertEquals("VOL_PROXY_RECOVERED", detector.volatilityDetail(a));
        assertTrue(EntryRegimePolicy.resolve(a, .6).known());
        verifyNoInteractions(sidecar);
    }

    @Test void invalidTailCannotBeSkippedEvenWithCompleteSpy() throws Exception {
        spyWindow();
        when(client.getBars("VIXY", "1Min", 2)).thenReturn(List.of(bar(22, 70), bar(23, -50)));
        var a = detector.getCurrentRegime();
        assertFalse(a.dataAvailable());
        assertEquals("VOL_INPUT_INVALID", detector.volatilityDetail(a));
        now = now.plusSeconds(12);
        assertSame(a, detector.beforeSelection(a));
        verify(client, never()).getBars("SPY", "1Min", 12);
    }

    @Test void loneFormingProxyCanUseIndependentValidatedWindow() throws Exception {
        spyWindow();
        when(client.getBars("VIXY", "1Min", 2)).thenReturn(List.of(bar(22, 10)));
        assertEquals(SPY_REALIZED, detector.getCurrentRegime().volatilitySource());
    }

    private List<Bar> lag(List<Bar> bars) {
        return bars.stream().map(b -> new Bar(b.timestamp().minusSeconds(60),
                b.open(), b.high(), b.low(), b.close(), b.volume())).toList();
    }

    @Test void fullWindowRetryAcceptsOnlyNewCompletedDataAndStillDetectsStress() throws Exception {
        var fresh = spyWindow();
        var delayed = lag(fresh);
        fresh.set(10, bar(103, 70));
        when(client.getBars("SPY", "1Min", 12)).thenReturn(delayed, fresh);
        var a = detector.getCurrentRegime();
        assertEquals(SPY_REALIZED, a.volatilitySource());
        assertEquals("VOL_WINDOW_RECOVERED", detector.volatilityDetail(a));
        assertEquals(HIGH_VOLATILITY, EntryRegimePolicy.resolve(a, .6).regime());
        verify(client, times(2)).getBars("SPY", "1Min", 12);
    }

    @Test void repeatedLagNeverBecomesCurrentAndDoesNotLoop() throws Exception {
        var delayed = lag(spyWindow());
        when(client.getBars("SPY", "1Min", 12)).thenReturn(delayed);
        var a = detector.getCurrentRegime();
        assertFalse(a.dataAvailable());
        assertEquals("VOL_WINDOW_INCOMPLETE", detector.volatilityDetail(a));
        assertSame(a, detector.beforeSelection(a));
        verify(client, times(2)).getBars("SPY", "1Min", 12);
    }

    @Test void crossingMinuteDuringDailyReadUsesReceiptClock() throws Exception {
        var fresh = spyWindow();
        now = now.minusSeconds(11);
        when(client.getBars("SPY", "1Min", 12)).thenAnswer(invocation -> {
            now = now.plusSeconds(11);
            return fresh;
        });
        assertEquals(SPY_REALIZED, detector.getCurrentRegime().volatilitySource());
        verify(client, times(1)).getBars("SPY", "1Min", 12);
    }

    @Test void retryAtOpeningBoundaryKeepsDailyFactorsAndReadsFreshBeforeSelection() throws Exception {
        var mins = spyWindow();
        now = Instant.parse("2026-12-28T14:40:59Z");
        var initial = detector.getCurrentRegime();
        assertFalse(initial.dataAvailable());
        assertEquals("VOL_OUTSIDE_WINDOW", detector.volatilityDetail(initial));
        verify(client, never()).getBars("SPY", "1Min", 12);
        now = now.plusSeconds(2);
        for (int i=0; i<11; i++) mins.set(i, bar(100.4 + i*.01, 1 + (11-i)*60));
        var recovered = detector.beforeSelection(initial);
        assertEquals(SPY_REALIZED, recovered.volatilitySource());
        assertEquals("VOL_SCAN_RECOVERED", detector.volatilityDetail(recovered));
        assertNull(detector.volatilityDetail(initial));
        assertTrue(EntryRegimePolicy.resolve(recovered, .6).known());
        verify(client, times(1)).getMarketHistory("SPY", 24);
    }

    @Test void freshProxyArrivingDuringAccountReadCanRecoverBeforeFirstSpyWindow() throws Exception {
        spyWindow();
        now = Instant.parse("2026-12-28T14:36:02Z");
        var initial = detector.getCurrentRegime();
        assertEquals("VOL_OUTSIDE_WINDOW", detector.volatilityDetail(initial));
        now = now.plusSeconds(2);
        when(client.getLatestBar("VIXY")).thenReturn(Optional.of(bar(21,64)));
        var recovered = detector.beforeSelection(initial);
        assertEquals(VIXY_PROXY, recovered.volatilitySource());
        assertEquals("VOL_SCAN_RECOVERED", detector.volatilityDetail(recovered));
        assertSame(recovered, detector.getCurrentRegime());
        verify(client, never()).getBars("SPY","1Min",12);
    }

    @Test void openingRetryIsBoundedAndCannotAuthorizeAnUnknownRegime() throws Exception {
        spyWindow();
        now = Instant.parse("2026-12-28T14:36:02Z");
        var initial = detector.getCurrentRegime();
        now = now.plusSeconds(2);
        var retry = detector.beforeSelection(initial);
        assertNotSame(initial,retry);
        now = now.plusSeconds(1);
        assertSame(retry, detector.beforeSelection(retry));
        assertFalse(EntryRegimePolicy.resolve(retry,.55).known());
        verify(client,times(2)).getLatestBar("VIXY");
    }

    @Test void settledVolumeUsesLastThreePrecedingSessionsAndBreadthUsesFiveChanges() throws Exception {
        var bars = new java.util.ArrayList<Bar>();
        long[] volumes = {900,900,900,1,100,100,100,150,99999};
        for (int i=0;i<volumes.length;i++) {
            double p = i == 8 ? 1 : 10+i;
            bars.add(new Bar(now.minusSeconds((8-i)*86400L+60),p,p,p,p,volumes[i]));
        }
        when(client.getMarketHistory(anyString(),anyInt())).thenReturn(bars);
        when(client.getLatestBar("VIXY")).thenReturn(Optional.of(bar(21,60)));
        var a = detector.getCurrentRegime();
        assertTrue(a.dataAvailable());
        assertEquals(17,a.trend().currentPrice());
        assertEquals(1.5,a.volume().volumeRatio(),1e-12);
        assertEquals(8,a.breadth().advancingStocks());
        assertEquals(MarketRegimeDetector.MarketRegime.STRONG_BULL,a.regime());
        verify(client,times(1)).getMarketHistory(eq("SPY"),anyInt());
    }

    @Test void shortSectorHistoryDoesNotSupplyFiveDayBreadth() throws Exception {
        when(client.getMarketHistory(anyString(),eq(8))).thenReturn(List.of(bar(2,172800),bar(3,86400)));
        when(client.getLatestBar("VIXY")).thenReturn(Optional.of(bar(21,60)));
        var a = detector.getCurrentRegime();
        assertFalse(a.dataAvailable());
        assertFalse(EntryRegimePolicy.resolve(a,.55).known());
    }
}
