package com.trading.portfolio;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.trading.analysis.EntryRegimePolicy;
import com.trading.analysis.MarketRegimeDetector;
import com.trading.analysis.MarketRegimeDetector.MarketRegime;
import static com.trading.portfolio.EntryRegimePolicyTest.reading;
import com.trading.risk.AdvancedPositionSizer;
import com.trading.risk.RiskManager;
import com.trading.scoring.MLEntryScorer;
import com.trading.sizing.AdaptivePositionSizer;
import org.junit.jupiter.api.Test;
import org.mockito.MockMakers;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EntryAffordabilityTest extends ProfileManagerTestBase {
    private static ObjectNode account(double equity, double cash, double buyingPower, double nonMarginBuyingPower) {
        return MAPPER.createObjectNode()
            .put("id", "fixture-account")
            .put("equity", Double.toString(equity))
            .put("cash", Double.toString(cash))
            .put("buying_power", Double.toString(buyingPower))
            .put("non_marginable_buying_power", Double.toString(nonMarginBuyingPower));
    }

    private static double affordable(double requested, double reference, Double limit, double sizingEquity,
            ObjectNode funds, double reserve) {
        return ProfileManager.finalAffordableWholeShares(requested, requested, reference, limit,
            reference * .98, reference * 1.03, sizingEquity, funds, reserve);
    }

    @Test void notionalCapUsesSharesAndDollarsInTheirOwnUnits() {
        assertEquals(4.75, PositionSizer.capQuantityToNotional(100, 500 * .95, 100), 1e-9);
        // A cheap stock can have more shares than available dollars; that is not a violation.
        assertEquals(20, PositionSizer.capQuantityToNotional(20, 10 * .95, 0.10), 1e-9);
        assertEquals(0, PositionSizer.capQuantityToNotional(Double.NaN, 100, 10));
        assertEquals(0, PositionSizer.capQuantityToNotional(10, Double.POSITIVE_INFINITY, 10));
        assertEquals(0, PositionSizer.capQuantityToNotional(10, 100, 0));
        assertEquals(0, PositionSizer.capQuantityToNotional(10, -100, 10));
    }

    private PositionSizer sizer() throws Exception {
        setUpCommon();
        var advanced = mock(AdvancedPositionSizer.class, withSettings().mockMaker(MockMakers.SUBCLASS));
        when(advanced.calculatePositionSize(anyString(), anyDouble(), anyDouble(), anyDouble(), anyDouble(),
            anyString())).thenReturn(100.0);
        var risk = new RiskManager(10_000, advanced);
        var adaptive = mock(AdaptivePositionSizer.class, withSettings().mockMaker(MockMakers.SUBCLASS));
        when(adaptive.calculateSize(anyDouble(), anyDouble(), anyDouble())).thenReturn(200.0);
        when(adaptive.adjustForCorrelation(anyDouble(), anyDouble())).thenReturn(200.0);
        var ml = mock(MLEntryScorer.class, withSettings().mockMaker(MockMakers.SUBCLASS));
        when(ml.scoreEntry(anyString(), anyDouble(), anyList())).thenReturn(75.0);
        when(mockClient.getBars(anyString(), anyString(), anyInt())).thenReturn(java.util.List.of());
        when(mockConfig.getVixScaledStopLoss(anyDouble())).thenReturn(1.0);
        when(mockConfig.getVixScaledTakeProfit(anyDouble())).thenReturn(2.0);
        return new PositionSizer(mockConfig, mockDatabase, mockClient, risk, ml, adaptive,
            null, null, null, null, portfolio, (RiskGate) getField("riskGate"), mainProfile(), symbol -> 0.0);
    }

    @Test void sizingPipelineUsesBufferedBuyingPowerAsNotional() throws Exception {
        var sizer = sizer();
        var result = sizer.evaluate("SPY", 100, 10_000, 500, 15,
            MarketRegime.WEAK_BULL, null, "[TEST]");
        assertInstanceOf(PositionSizer.Sized.class, result);
        assertEquals(4.75, ((PositionSizer.Sized) result).quantity(), 1e-9);
    }

    @Test void adaptiveSizingDollarsAreConvertedToShares() throws Exception {
        var sizer = sizer();
        when(mockConfig.isAdaptiveSizingEnabled()).thenReturn(true);
        var result = sizer.evaluate("SPY", 100, 10_000, 10_000, 15,
            MarketRegime.WEAK_BULL, null, "[TEST]");
        assertInstanceOf(PositionSizer.Sized.class, result);
        assertEquals(2.0, ((PositionSizer.Sized) result).quantity(), 1e-9);
    }

    @Test void finalCapUsesCashReserveAndNonMarginBuyingPower() {
        var funds = account(10_000, 1_000, 40_000, 10_000);
        assertEquals(9, affordable(100, 100, null, 10_000, funds, .01));
        funds.put("non_marginable_buying_power", "300");
        assertEquals(2, affordable(100, 100, null, 10_000, funds, .01));
        // Never grow an already risk-sized quantity even if funds permit more.
        assertEquals(1, affordable(1, 100, null, 10_000, funds, .01));
    }

    @Test void finalCapUsesWireLimitAndDoesNotRoundSharesUp() {
        var funds = account(10_000, 500, 1_000, 1_000);
        assertEquals(5, affordable(10, 100, 100.004, 10_000, funds, 0));
        assertEquals(4, affordable(10, 100, 100.006, 10_000, funds, 0));
        assertEquals(0, affordable(0.99, 100, null, 10_000, funds, 0));
    }

    @Test void finalLimitDoesNotExpandApprovedNotionalOrStopRisk() {
        var funds = account(10_000, 4_000, 4_000, 4_000);
        // Approved share count 8, reference $100 and stop $99 => $8 approved stop risk.
        // At the $101 wire entry, each share would risk $2 => no more than 4 shares.
        assertEquals(4, ProfileManager.finalAffordableWholeShares(8, 8, 100, 101.0,
            99, 104, 10_000, funds, 0));
        // Limit wire price must be between the bracket trigger levels.
        assertEquals(0, ProfileManager.finalAffordableWholeShares(8, 8, 100, 104.0,
            99, 104, 10_000, funds, 0));
        // A fraction of a cent at the stop is rounded down on the wire; don't inflate approved risk.
        assertEquals(7, ProfileManager.finalAffordableWholeShares(8, 8, 100, null,
            99.004, 104, 10_000, funds, 0));
    }

    @Test void finalCapScalesDownApprovedBudgetsWhenFreshEquityDrops() {
        var funds = account(5_000, 4_000, 4_000, 4_000);
        assertEquals(4, ProfileManager.finalAffordableWholeShares(8, 8, 100, null,
            99, 104, 10_000, funds, 0));
        funds.put("equity", "20000");
        assertEquals(8, ProfileManager.finalAffordableWholeShares(8, 8, 100, null,
            99, 104, 10_000, funds, 0));
    }

    @Test void finalCapRejectsUnavailableOrMalformedFunds() {
        var funds = account(10_000, 500, 1_000, 1_000);
        funds.remove("non_marginable_buying_power");
        assertEquals(0, affordable(10, 100, null, 10_000, funds, 0));
        funds.put("non_marginable_buying_power", "NaN");
        assertEquals(0, affordable(10, 100, null, 10_000, funds, 0));
        funds.put("non_marginable_buying_power", "0");
        assertEquals(0, affordable(10, 100, null, 10_000, funds, 0));
        assertEquals(0, affordable(10, 100, Double.NaN, 10_000, funds, 0));
    }

    @Test void refreshedFundsAreDistinctFromValidButInsufficientFunds() throws Exception {
        setUpCommon();
        setField("sessionRiskAccountId", "fixture-account");
        var funds = account(10_000, 500, 1_000, 1_000);
        when(mockClient.getAccount()).thenReturn(funds);
        assertEquals(5, profileManager.refreshFinalBuyQuantity(10, 10, 100, null, 98, 103, 10_000));
        funds.put("non_marginable_buying_power", "0");
        assertEquals(0, profileManager.refreshFinalBuyQuantity(10, 10, 100, null, 98, 103, 10_000));
        funds.remove("non_marginable_buying_power");
        assertTrue(Double.isNaN(profileManager.refreshFinalBuyQuantity(10, 10, 100, null, 98, 103, 10_000)));
        funds.put("non_marginable_buying_power", "1000");
        funds.put("id", "contradictory-account");
        assertTrue(Double.isNaN(profileManager.refreshFinalBuyQuantity(10, 10, 100, null, 98, 103, 10_000)));
        when(mockClient.getAccount()).thenThrow(new IllegalStateException("fixture network failure"));
        assertTrue(Double.isNaN(profileManager.refreshFinalBuyQuantity(10, 10, 100, null, 98, 103, 10_000)));
        verify(mockClient, times(5)).getAccount();
        verify(mockClient, never()).placeBracketOrderTracked(anyString(), anyDouble(), anyString(),
            anyDouble(), anyDouble(), nullable(Double.class), nullable(Double.class), anyString());
    }

    private MarketRegimeDetector prepareBuyCandidate(ObjectNode funds) throws Exception {
        var sizer = sizer();
        setField("positionSizer", sizer);
        setField("sessionRiskAccountId", "fixture-account");
        when(mockConfig.getEffectiveMaxPositions(anyDouble())).thenReturn(5);
        when(mockConfig.getMaxPositionsAtOnce()).thenReturn(5);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getAccount()).thenReturn(funds);
        when(mockDatabase.claimBrokerEntryIntent(anyString(), anyString(), anyString(),
            anyDouble(), anyDouble(), anyDouble())).thenReturn(true);
        var detector = mock(MarketRegimeDetector.class, withSettings().mockMaker(MockMakers.SUBCLASS));
        setField("regimeDetector", detector);
        setField("scanSource", MarketRegimeDetector.VolatilitySource.VIX);
        when(mockConfig.isRegimeDetectionEnabled()).thenReturn(true);
        when(mockConfig.getMinRegimeConfidence()).thenReturn(.6);
        when(detector.getCurrentRegime()).thenReturn(reading(MarketRegime.WEAK_BULL, .8, 15));
        return detector;
    }

    @Test void spikeBeforeClaimLeavesNoNewIntent() throws Exception {
        var detector = prepareBuyCandidate(account(10_000, 500, 1_000, 300));
        when(detector.getCurrentRegime()).thenReturn(reading(MarketRegime.HIGH_VOLATILITY, .1, 30));
        invokeRealBuyCandidate();
        verify(detector).getCurrentRegime();
        verify(mockDatabase, never()).claimBrokerEntryIntent(anyString(), anyString(), anyString(),
            anyDouble(), anyDouble(), anyDouble());
        verify(mockClient, never()).placeBracketOrderTracked(anyString(), anyDouble(), anyString(),
            anyDouble(), anyDouble(), nullable(Double.class), nullable(Double.class), anyString());
    }

    @Test void sameRegimeLowerIndexAfterClaimReleasesOnlyUnsubmittedIntent() throws Exception {
        var detector = prepareBuyCandidate(account(10_000, 500, 1_000, 300));
        when(detector.getCurrentRegime()).thenReturn(reading(MarketRegime.WEAK_BULL, .8, 15),
            reading(MarketRegime.WEAK_BULL, .8, 9));
        invokeRealBuyCandidate();
        var id = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mockDatabase).claimBrokerEntryIntent(eq("alpaca"), eq("SPY"), id.capture(),
            anyDouble(), anyDouble(), anyDouble());
        verify(mockDatabase).releaseBrokerEntryIntent("alpaca", "SPY", id.getValue());
        verify(mockClient, never()).placeBracketOrderTracked(anyString(), anyDouble(), anyString(),
            anyDouble(), anyDouble(), nullable(Double.class), nullable(Double.class), anyString());
    }

    private void invokeRealBuyCandidate() throws Exception {
        invokeRealBuyCandidate(15);
    }

    private void invokeRealBuyCandidate(double vix) throws Exception {
        var buy = ProfileManager.class.getDeclaredMethod("handleBuy", String.class,
            com.trading.api.model.Bar.class, double.class, double.class, double.class,
            MarketRegime.class, String.class);
        buy.setAccessible(true);
        buy.invoke(profileManager, "SPY", freshBar(100), 10_000.0, 5_000.0, vix,
            MarketRegime.WEAK_BULL, "[TEST]");
    }

    @Test void actualBuyPathClaimsAndAttemptsOnlyFreshlyAffordableQuantity() throws Exception {
        prepareBuyCandidate(account(10_000, 500, 1_000, 300));
        invokeRealBuyCandidate();
        // Mock broker acknowledgement deliberately remains null. This proves the actual
        // order-attempt path is reached while leaving the durable intent unresolved.
        verify(mockDatabase).claimBrokerEntryIntent(eq("alpaca"), eq("SPY"), anyString(),
            eq(2.0), eq(99.0), eq(102.0));
        verify(mockClient).placeBracketOrderTracked(eq("SPY"), eq(2.0), eq("buy"),
            eq(102.0), eq(99.0), nullable(Double.class), nullable(Double.class), anyString());
    }

    @Test void actualBuyPathCannotClaimOrSubmitWithoutNonMarginFunds() throws Exception {
        var funds = account(10_000, 500, 1_000, 300);
        funds.remove("non_marginable_buying_power");
        prepareBuyCandidate(funds);
        invokeRealBuyCandidate();
        // Assert the final check was reached, eliminating a vacuous early-filter pass.
        verify(mockClient).getAccount();
        verify(mockDatabase, never()).claimBrokerEntryIntent(anyString(), anyString(), anyString(),
            anyDouble(), anyDouble(), anyDouble());
        verify(mockClient, never()).placeBracketOrderTracked(anyString(), anyDouble(), anyString(),
            anyDouble(), anyDouble(), nullable(Double.class), nullable(Double.class), anyString());
    }

    @Test void stableRankingKeepsHeldFirstAndRetainsUnknownAndDeferredCandidates() {
        var now = java.time.Instant.now();
        var held = java.util.List.of("HELD", "OFF_LIST");
        var targets = java.util.List.of("HIGH", "HELD", "STALE", "RISK", "OK1", "UNKNOWN", "OK2", "OK1");
        var input = ProfileManager.exitFirstOrder(targets, held);
        var prices = java.util.Map.of("HIGH", freshBar(101), "HELD", freshBar(500),
            "STALE", new com.trading.api.model.Bar(now.minusSeconds(301), 1, 1, 1, 1, 1),
            "RISK", freshBar(60), "OK1", freshBar(100), "OK2", freshBar(50));
        now = java.time.Instant.now();
        var blocked = java.util.Map.of("RISK", now.minusSeconds(20), "OK1", now.minusSeconds(61));
        var result = ProfileManager.wholeShareOrder(input, held, prices, blocked, 100, now);
        assertEquals(java.util.List.of("HELD", "OFF_LIST", "OK1", "OK2", "STALE", "UNKNOWN", "HIGH", "RISK"),
            java.util.List.copyOf(result));
        assertEquals(input, result);
        assertSame(input, ProfileManager.wholeShareOrder(input, held, prices, blocked, Double.NaN, now));
        assertEquals("RISK", java.util.List.copyOf(ProfileManager.wholeShareOrder(
            input, held, prices, blocked, 100, now.plusSeconds(41))).get(2));
    }

    @Test void rankingChecksConfiguredReserveAndNonMarginCashWithoutBrokerRequests() throws Exception {
        setUpCommon();
        when(mockConfig.getSmartCapitalReservePercent()).thenReturn(.01);
        when(mockConfig.getPositionSizingMethod()).thenReturn("FIXED");
        when(mockConfig.getPositionSizingFixedPercent()).thenReturn(.05);
        when(mockConfig.getPositionSizingMaxPercent()).thenReturn(.10);
        clearInvocations(mockClient);
        assertEquals(495, profileManager.scanCeiling(account(10000, 10000, 10000, 10000), 10000, 10000), 1e-8);
        assertEquals(50, profileManager.scanCeiling(account(10000, 10000, 10000, 150), 10000, 10000), 1e-8);
        assertEquals(0, profileManager.scanCeiling(account(10000, 80, 10000, 500), 10000, 10000));
        verifyNoInteractions(mockClient);
    }

    @Test void firstFractionalLimitNeverRoundsUpAndIsReportedOnce() throws Exception {
        var sizer = sizer();
        var result = assertInstanceOf(PositionSizer.Sized.class, sizer.evaluate("SPY", 100, 10000, 100,
            15, MarketRegime.WEAK_BULL, null, "[TEST]"));
        assertEquals(.95, result.quantity(), 1e-9);
        assertEquals(PositionSizer.Limit.BUYING_POWER, result.limit());
        assertEquals(0.0, ProfileManager.wholeShareQuantity(result.quantity()));
        when(mockConfig.isAdaptiveSizingEnabled()).thenReturn(true);
        var reduced = assertInstanceOf(PositionSizer.Sized.class, sizer.evaluate("SPY", 250, 10000, 100,
            15, MarketRegime.WEAK_BULL, null, "[TEST]"));
        assertEquals(.38, reduced.quantity(), 1e-9);
        assertEquals(PositionSizer.Limit.ADAPTIVE, reduced.limit());
    }

    @Test void subShareBuyHasNoIntentAndNoOrder() throws Exception {
        prepareBuyCandidate(account(10000, 10000, 100, 100));
        var buy = ProfileManager.class.getDeclaredMethod("handleBuy", String.class,
            com.trading.api.model.Bar.class, double.class, double.class, double.class,
            MarketRegime.class, String.class);
        buy.setAccessible(true);
        buy.invoke(profileManager, "SPY", freshBar(100), 10000.0, 100.0, 15.0,
            MarketRegime.WEAK_BULL, "[TEST]");
        assertEquals(java.util.List.of("FRACTIONAL", "SIZE_BUYING_POWER"), getField("reasons"));
        verify(mockDatabase, never()).claimBrokerEntryIntent(anyString(), anyString(), anyString(),
            anyDouble(), anyDouble(), anyDouble());
        verify(mockClient, never()).placeBracketOrderTracked(anyString(), anyDouble(), anyString(),
            anyDouble(), anyDouble(), nullable(Double.class), nullable(Double.class), anyString());
    }

    private MarketRegimeDetector.MarketRegimeAnalysis spyReading() throws Exception {
        var a = reading(MarketRegime.WEAK_BULL, .8, 20);
        var source = MarketRegimeDetector.VolatilitySource.SPY_REALIZED;
        setField("scanSource", source);
        return new MarketRegimeDetector.MarketRegimeAnalysis(a.regime(), a.confidence(), a.trend(),
            a.volume(), a.breadth(), a.vix(), a.timestamp(), source);
    }

    @Test void realizedCapsProtectedEntryWithoutChangingStops() throws Exception {
        var detector = prepareBuyCandidate(account(10_000, 500, 1_000, 300));
        var spy = spyReading();
        when(detector.getCurrentRegime()).thenReturn(spy);
        invokeRealBuyCandidate(20);
        verify(mockDatabase).claimBrokerEntryIntent(eq("alpaca"), eq("SPY"), anyString(),
            eq(1.0), eq(99.0), eq(102.0));
        verify(mockClient).placeBracketOrderTracked(eq("SPY"), eq(1.0), eq("buy"),
            eq(102.0), eq(99.0), nullable(Double.class), nullable(Double.class), anyString());
    }

    @Test void sourceChangeAfterClaimReleasesUnsubmittedRealizedEntry() throws Exception {
        var detector = prepareBuyCandidate(account(10_000, 500, 1_000, 300));
        var spy = spyReading();
        when(detector.getCurrentRegime()).thenReturn(spy, reading(MarketRegime.WEAK_BULL, .8, 20));
        invokeRealBuyCandidate(20);
        var id = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mockDatabase).claimBrokerEntryIntent(eq("alpaca"), eq("SPY"), id.capture(),
            eq(1.0), anyDouble(), anyDouble());
        verify(mockDatabase).releaseBrokerEntryIntent("alpaca", "SPY", id.getValue());
        verify(mockClient, never()).placeBracketOrderTracked(anyString(), anyDouble(), anyString(),
            anyDouble(), anyDouble(), nullable(Double.class), nullable(Double.class), anyString());
    }

    @Test void lowConfidenceCannotNormalizeBearishRealizedScanIntoLongAdmission() throws Exception {
        var a = reading(MarketRegime.WEAK_BEAR, .4, 20);
        var spy = new MarketRegimeDetector.MarketRegimeAnalysis(a.regime(), a.confidence(), a.trend(),
            a.volume(), a.breadth(), a.vix(), a.timestamp(), MarketRegimeDetector.VolatilitySource.SPY_REALIZED);
        var decision = EntryRegimePolicy.resolve(spy, .6);
        assertEquals(MarketRegime.WEAK_BEAR, decision.regime());
        assertFalse(decision.admits(MarketRegime.RANGE_BOUND));
        assertEquals(MarketRegime.RANGE_BOUND, EntryRegimePolicy.resolve(a, .6).regime());
    }

    @Test void realizedCannotScaleUpAverageDownScalpOrBuyInverse() {
        var longs = java.util.List.of("SPY", "SH");
        var inverse = java.util.List.of("SH");
        assertFalse(EntryRegimePolicy.conservativeLong("SH", longs, inverse, false, false, MarketRegime.WEAK_BULL));
        assertFalse(EntryRegimePolicy.conservativeLong("SPY", longs, inverse, true, false, MarketRegime.WEAK_BULL));
        assertFalse(EntryRegimePolicy.conservativeLong("SPY", longs, inverse, false, true, MarketRegime.WEAK_BULL));
        assertFalse(EntryRegimePolicy.conservativeLong("SPY", longs, inverse, false, false, MarketRegime.STRONG_BEAR));
        assertEquals(0.0, EntryRegimePolicy.conservativeShares(.999));
        assertEquals(0.0, EntryRegimePolicy.conservativeShares(Double.POSITIVE_INFINITY));
    }
}
