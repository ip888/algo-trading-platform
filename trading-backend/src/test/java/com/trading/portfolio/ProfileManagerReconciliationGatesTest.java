package com.trading.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.api.BrokerClient;
import com.trading.persistence.TradeDatabase;
import com.trading.risk.TradePosition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * BUG FIX (2026-09-28): a native stop/TP fill discovered via reconciliation (the broker filled it
 * between polling cycles) used to close the DB row and nothing else — unlike every other exit path,
 * it never armed the price-improvement gate, the consecutive-loss counter, or the circuit breaker.
 * Confirmed live: an AAPL reconciliation stop-out let the bot re-buy AAPL 2h17m later just 0.18% below
 * the exit, which the 1% price-improvement gate would have blocked had it been armed.
 */
@DisplayName("ProfileManager — reconciliation-discovered exits arm the same post-loss gates as any other exit")
class ProfileManagerReconciliationGatesTest extends ProfileManagerTestBase {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        setUpCommon();
    }

    private boolean invokeReconcile() throws Exception {
        Method m = ProfileManager.class.getDeclaredMethod("reconcilePortfolioWithBroker", String.class);
        m.setAccessible(true);
        return (boolean) m.invoke(profileManager, "[MAIN]");
    }

    @Test void duplicateBrokerPositionRowsNeverRestoreOrCloseAnyLocalLot() throws Exception {
        var lot = new TradeDatabase.ReconciliationLot(1, "AAPL", Instant.EPOCH, 100, 2, 0, "entry", null);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));
        var position = new com.trading.api.model.Position("AAPL", 2, 200, 100, 0);
        var variant = new com.trading.api.model.Position("aapl", 2, 200, 100, 0);
        for (var positions : List.of(List.of(position, position), List.of(position, variant))) {
            when(mockClient.getPositions()).thenReturn(positions);
            assertFalse(invokeReconcile());
        }
        verify(mockDatabase, never()).getExitAmendment(anyLong());
        verify(mockDatabase, never()).hasOpenTrade(anyString(), anyString());
        verify(mockDatabase, never()).closeReconciledLot(anyString(), any(), any(), anyDouble());
        verify(mockClient, never()).getOpenOrders(anyString());
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void caseMismatchCannotTreatHeldLocalLotAsFlat() throws Exception {
        setUpOrphan("AAPL", 100, 2);
        var lot = new TradeDatabase.ReconciliationLot(1, "AAPL", Instant.EPOCH, 100, 2, 0, "entry", null);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));
        when(mockClient.getPositions()).thenReturn(List.of(
                new com.trading.api.model.Position("aapl", 2, 200, 100, 0)));
        assertFalse(invokeReconcile());
        assertTrue(portfolio.getPosition("AAPL").isPresent());
        verify(mockClient, never()).getOpenOrders(anyString());
        verify(mockClient, never()).getOrderByClientOrderId(anyString());
        verify(mockDatabase, never()).closeReconciledLot(anyString(), any(), any(), anyDouble());
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void duplicateLocalHeldLotsNeverReportReconciled() throws Exception {
        var first = new TradeDatabase.ReconciliationLot(1, "AAPL", Instant.EPOCH, 100, 2, 0, "entry", null);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(List.of(
                new com.trading.api.model.Position("AAPL", 2, 200, 100, 0)));
        for (String symbol : List.of("AAPL", "aapl")) {
            var second = new TradeDatabase.ReconciliationLot(2, symbol, Instant.EPOCH, 100, 2, 0, "other", null);
            when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(first, second));
            assertFalse(invokeReconcile());
        }
        verify(mockDatabase, never()).getExitAmendment(anyLong());
        verify(mockDatabase, never()).hasOpenTrade(anyString(), anyString());
        verify(mockClient, never()).getOpenOrders(anyString());
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void failedDurableRecoveryCannotReportReconciliationReady() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(List.of(
                new com.trading.api.model.Position("ABC", 2, 200, 100, 0)));
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of());
        when(mockDatabase.hasOpenTrade("ABC", "alpaca")).thenReturn(false);
        doThrow(new IllegalStateException("fixture recovery failure")).when(mockDatabase).recordTrade(
                eq("ABC"), eq("recovered"), anyString(), eq("alpaca"), any(Instant.class),
                anyDouble(), anyDouble(), anyDouble(), anyDouble());

        assertFalse(invokeReconcile());
        verify(mockDatabase).recordTrade(eq("ABC"), eq("recovered"), anyString(),
                eq("alpaca"), any(Instant.class), anyDouble(), anyDouble(), anyDouble(), anyDouble());
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void validatedHeldLotCannotBeRecoveredAgainAfterFalseExistenceRead() throws Exception {
        var lot = new TradeDatabase.ReconciliationLot(1, "ABC", Instant.EPOCH, 100, 2, 0, "entry", null);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(List.of(
                new com.trading.api.model.Position("ABC", 2, 200, 100, 0)));
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));

        assertTrue(invokeReconcile());
        verify(mockDatabase, never()).hasOpenTrade("ABC", "alpaca");
        verify(mockDatabase, never()).recordTrade(anyString(), anyString(), anyString(), anyString(),
                any(Instant.class), anyDouble(), anyDouble(), anyDouble(), anyDouble());
    }

    @Test void brokerHoldingLargerThanLocalLotCannotReportReconciled() throws Exception {
        var lot = new TradeDatabase.ReconciliationLot(1, "ABC", Instant.EPOCH, 100, 2, 0, "entry", null);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(List.of(
                new com.trading.api.model.Position("ABC", 3, 300, 100, 0)));
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));

        assertFalse(invokeReconcile());
        verify(mockDatabase, never()).recordTrade(anyString(), anyString(), anyString(), anyString(),
                any(Instant.class), anyDouble(), anyDouble(), anyDouble(), anyDouble());
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void checkpointsPartialTargetWhileResidualStopIsUnverified() throws Exception {
        var lot = new TradeDatabase.ReconciliationLot(1, "AAPL", Instant.EPOCH, 100, 2, 0, "entry", null);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(List.of(
                new com.trading.api.model.Position("AAPL", 1, 100, 100, 0)));
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));
        var bracket = (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree("""
                {"id":"parent","client_order_id":"entry","side":"buy","symbol":"AAPL",
                 "order_class":"bracket","status":"filled","qty":"2","filled_qty":"2","legs":[
                  {"id":"target","symbol":"AAPL","side":"sell","type":"limit","status":"partially_filled",
                   "qty":"2","filled_qty":"1","filled_avg_price":"105"},
                  {"id":"stop","symbol":"AAPL","side":"sell","type":"stop","status":"pending_replace",
                   "qty":"1","filled_qty":"0","stop_price":"98"}]}
                """);
        when(mockClient.getOrderByClientOrderId("entry")).thenReturn(bracket);
        when(mockClient.getOrderById("parent")).thenReturn(bracket);
        when(mockDatabase.checkpointPartialTakeProfit("alpaca", lot, "target", 1, 105)).thenReturn(true);

        assertFalse(invokeReconcile());
        verify(mockDatabase).checkpointPartialTakeProfit("alpaca", lot, "target", 1, 105);
        verify(mockClient, never()).cancelOrder(anyString());

        ((com.fasterxml.jackson.databind.node.ObjectNode) bracket.path("legs").get(1)).put("status", "new");
        // A nested parent reports a working stop, but stale/missing open book
        // is not evidence of current protection. The fill must still be saved.
        doThrow(new IllegalStateException("open book unavailable")).when(mockClient).getOpenOrders("AAPL");
        assertFalse(invokeReconcile());
        verify(mockDatabase, times(2)).checkpointPartialTakeProfit("alpaca", lot, "target", 1, 105);
        doReturn(MAPPER.createArrayNode()).when(mockClient).getOpenOrders("AAPL");
        assertFalse(invokeReconcile());

        var openBook = (com.fasterxml.jackson.databind.node.ArrayNode) bracket.path("legs").deepCopy();
        var stopInOpenBook = (com.fasterxml.jackson.databind.node.ObjectNode) openBook.get(1);
        stopInOpenBook.put("qty", "2");
        doReturn(openBook).when(mockClient).getOpenOrders("AAPL");
        assertFalse(invokeReconcile());

        stopInOpenBook.put("qty", "1");
        assertTrue(invokeReconcile());
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void observedPartialFillCannotDisappearOrPermitImpossibleLargerHolding() throws Exception {
        var lot = new TradeDatabase.ReconciliationLot(1, "AAPL", Instant.EPOCH, 100, 4, 0,
                "entry", null, "target", 2, 105);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));
        // A cumulative fill of two shares rules out a remaining quantity >2.
        // In particular, returning all four shares must not skip the gate.
        for (double impossible : new double[]{3, 4, 5}) {
            when(mockClient.getPositions()).thenReturn(List.of(
                    new com.trading.api.model.Position("AAPL", impossible, impossible * 100, 100, 0)));
            assertFalse(invokeReconcile());
        }
        verify(mockClient, never()).getOrderByClientOrderId("entry");
        verify(mockDatabase, never()).checkpointPartialTakeProfit(anyString(), any(), anyString(), anyDouble(), anyDouble());
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void protectedProfitTargetRequiresDeadlineAndNeverSupersedesPendingAmendment() throws Exception {
        var exits = (ExitEvaluator) getField("exitEvaluator");
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        assertTrue(exits.handleProtectedProfitTarget("[MAIN]", "SPY", 2, 100, 1, null));
        assertTrue(exits.handleProtectedProfitTarget("[MAIN]", "SPY", 2, 100, 1, Instant.now().minusSeconds(1)));
        when(mockDatabase.hasPendingExitAmendment("alpaca", "SPY")).thenReturn(true);
        assertTrue(exits.handleProtectedProfitTarget("[MAIN]", "SPY", 2, 100, 1, Instant.now().plusSeconds(60)));
        assertThrows(IllegalStateException.class, () -> exits.raiseBrokerStop("SPY", 100, 2));
        verify(mockClient, never()).getOpenOrders("SPY");
        verify(mockClient, never()).amendExitLimitBefore(anyString(), anyString(), any(), any());
        verify(mockClient, never()).replaceOrder(anyString(), any(), any(), any());
    }

    @Test void currentNativeProfitTargetOrPartialNeverCreatesAnotherSell() throws Exception {
        var exits = (ExitEvaluator) getField("exitEvaluator");
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        var orders = MAPPER.readTree("""
                [{"id":"target","symbol":"SPY","side":"sell","type":"limit","status":"new",
                  "qty":"2","filled_qty":"0","limit_price":"101"},
                 {"id":"stop","symbol":"SPY","side":"sell","type":"stop","status":"new",
                  "qty":"2","filled_qty":"0","stop_price":"99"}]
                """);
        when(mockClient.getOpenOrders("SPY")).thenReturn(orders);
        assertTrue(exits.handleProtectedProfitTarget("[MAIN]", "SPY", 2, 100, 1, Instant.now().plusSeconds(60)));
        ((com.fasterxml.jackson.databind.node.ObjectNode) orders.get(0))
                .put("status", "partially_filled").put("filled_qty", "1");
        assertTrue(exits.handleProtectedProfitTarget("[MAIN]", "SPY", 2, 100, 1, Instant.now().plusSeconds(60)));
        when(mockClient.getOpenOrders("SPY")).thenReturn(MAPPER.createArrayNode());
        assertTrue(exits.handleProtectedProfitTarget("[MAIN]", "SPY", 2, 100, 1, Instant.now().plusSeconds(60)));
        verify(mockClient, never()).amendExitLimitBefore(anyString(), anyString(), any(), any());
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void heldAmendmentNeverFallsBackToOriginalBracketOrUnlinkedHistory() throws Exception {
        var lot = new TradeDatabase.ReconciliationLot(1, "AAPL", Instant.EPOCH, 100, 2, 0, "entry", null);
        var amendment = new TradeDatabase.ExitAmendment(1, "parent", "target", "stop",
                "amend", "successor", "105", "target");
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(List.of(
                new com.trading.api.model.Position("AAPL", 2, 200, 100, 0)));
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));
        when(mockDatabase.getExitAmendment(1L)).thenReturn(amendment);
        assertFalse(invokeReconcile());
        verify(mockDatabase, never()).checkpointPartialTakeProfit(anyString(), any(), anyString(), anyDouble(), anyDouble());
        verify(mockClient, never()).cancelOrder(anyString());

        // A smaller held lot with an unverifiable successor also stays unresolved.
        when(mockClient.getPositions()).thenReturn(List.of(
                new com.trading.api.model.Position("AAPL", 1, 100, 100, 0)));
        assertFalse(invokeReconcile());
        verify(mockDatabase, never()).checkpointAmendedPartialTakeProfit(
                anyString(), any(), any(), anyString(), anyDouble(), anyDouble());

        // Flat inventory alone is not proof of the exit chain.
        when(mockClient.getPositions()).thenReturn(List.of());
        when(mockClient.getOpenOrders("AAPL")).thenReturn(MAPPER.createArrayNode());
        assertFalse(invokeReconcile());
        verify(mockDatabase, never()).closeReconciledLot(anyString(), any(), any(), anyDouble());
        verify(mockDatabase, never()).closeReconciledAmendedLot(anyString(), any(), any(), any(), anyDouble());
        verify(mockClient, never()).getOrderHistory(anyString(), anyInt());
    }

    @Test void durableFlatWithEmptyOrdersRequiresLinkedEvidenceAndNeverCancels() throws Exception {
        setUpOrphan("AAPL", 100, 1);
        var lot = new TradeDatabase.ReconciliationLot(1, "AAPL", Instant.EPOCH, 100, 1, 0, null, null);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getOpenOrders("AAPL")).thenReturn(MAPPER.createArrayNode());
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));
        assertFalse(invokeReconcile());
        verify(mockClient, never()).cancelOrder(anyString());
        verify(mockClient, never()).getDelegate();
        verify(mockDatabase, never()).closeReconciledLot(anyString(),any(),any(),anyDouble());
    }

    @Test void survivingOrderOrUnreadableInventoryHoldsEntriesAndPreservesLot() throws Exception {
        setUpOrphan("AAPL", 100, 1);
        var lot = new TradeDatabase.ReconciliationLot(2, "AAPL", Instant.EPOCH, 100, 1, 0, null, "tracked");
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));
        when(mockClient.getOpenOrders("AAPL")).thenReturn(MAPPER.readTree("[{}]")).thenThrow(new IllegalStateException());
        assertFalse(invokeReconcile());
        assertFalse(invokeReconcile());
        assertTrue(portfolio.getPosition("AAPL").isPresent());
        verify(mockClient, never()).cancelOrder(anyString());
        verify(mockClient, never()).getOrderByClientOrderId(anyString());
    }

    @Test void durableLinkedFillClearsTrackingAndAppliesPostLossGateOnce() throws Exception {
        setUpOrphan("AAPL", 100, 1);
        var lot = new TradeDatabase.ReconciliationLot(2, "AAPL", Instant.EPOCH, 100, 1, 0, null, "tracked");
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getOpenOrders("AAPL")).thenReturn(MAPPER.createArrayNode());
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));
        when(mockClient.getOrderByClientOrderId("tracked")).thenReturn(MAPPER.readTree("""
                {"id":"broker","client_order_id":"tracked","side":"sell","symbol":"AAPL","status":"filled",
                 "filled_at":"2026-01-01T15:00:00Z","qty":"1","filled_qty":"1","filled_avg_price":"99"}
                """));
        when(mockDatabase.closeReconciledLot(eq("alpaca"),eq(lot),any(),eq(99d))).thenReturn(true);
        assertTrue(invokeReconcile());
        verify(mockClient, never()).cancelOrder(anyString());
        assertTrue(portfolio.getPosition("AAPL").isEmpty());
        assertEquals(99.0, ((RiskGate)getField("riskGate")).lastExitPrices().get("AAPL"));
    }

    @Test void shortExposureBlocksEntriesWithoutLongRecoveryOrAutomaticExit() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        var exits = (ExitEvaluator) getField("exitEvaluator");
        for (String quantity : List.of("-1", "1")) {
            var shortPosition = MAPPER.readValue("""
                {"symbol":"SPY","qty":"%s","market_value":"-100","avg_entry_price":"100","side":"short"}
                """.formatted(quantity), com.trading.api.model.Position.class);
            when(mockClient.getPositions()).thenReturn(List.of(shortPosition));
            assertFalse(invokeReconcile());
            assertFalse(invokeReconcile());
            assertTrue(portfolio.getPosition("SPY").isEmpty());
            assertThrows(IllegalStateException.class, () -> exits.sellableQuantity("SPY", 1));
            assertThrows(IllegalStateException.class, () -> exits.raiseBrokerStop("SPY", 99, 1));
            exits.checkAllPositionsForRiskExits("[MAIN]");
            exits.checkAllPositionsForProfitTargets("[MAIN]");
        }
        verify(mockDatabase, never()).hasOpenTrade("SPY", "alpaca");
        verify(mockClient, never()).getOpenOrders("SPY");
        verify(mockClient, never()).placeOrder(eq("SPY"), anyDouble(), anyString(), anyString(), anyString(), any());
        verify(mockClient, never()).cancelOrder(anyString());
        when(mockClient.getPositions()).thenReturn(List.of());
        assertTrue(invokeReconcile());
    }

    /**
     * BUG FIX (2026-12-08): a lot with no entry_client_order_id (every row created before that
     * column was persisted) can never be resolved by FlatExitReconciliation.linkedFill — it bails
     * immediately at the null check. Left unresolved, it keeps reconcilePortfolioWithBroker()
     * returning false on every single cycle, forever (no NY-session rollover clears it), silently
     * halting ALL new entries. Confirmed live: trade id 655 (ORCL) stopped out at the broker on
     * 2026-12-03 but was never closed in the DB, and was still the sole blocker on 2026-12-08.
     * This fallback is scoped to entryClientId == null specifically so it can never relax
     * verification for a current or future trade, which always has that id populated.
     */
    @Test void legacyLotWithNoEntryClientIdIsResolvedFromOrderHistoryAndCleared() throws Exception {
        setUpOrphan("ORCL", 107.66, 2.0);
        var lot = new TradeDatabase.ReconciliationLot(655, "ORCL", Instant.EPOCH, 107.66, 2.0, 0, null, null);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getOpenOrders("ORCL")).thenReturn(MAPPER.createArrayNode());
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));
        when(mockClient.getOrderHistory("ORCL", 50)).thenReturn(MAPPER.readTree("""
                [{"symbol":"ORCL","side":"sell","status":"filled","filled_qty":"2",
                  "filled_avg_price":"106.825","filled_at":"2026-12-03T16:18:06.465Z"}]
                """));
        when(mockDatabase.closeReconciledLot(eq("alpaca"), eq(lot), any(), eq(106.825))).thenReturn(true);

        assertTrue(invokeReconcile());

        verify(mockClient, never()).cancelOrder(anyString());
        verify(mockDatabase).closeReconciledLot(eq("alpaca"), eq(lot), eq(Instant.parse("2026-12-03T16:18:06.465Z")), eq(106.825));
        var riskGate = (RiskGate) getField("riskGate");
        assertEquals(106.825, riskGate.lastExitPrices().get("ORCL"));
    }

    @Test void incompletePartialCheckpointCannotBypassLinkedProofThroughLegacyHistory() throws Exception {
        setUpOrphan("ORCL", 107.66, 2.0);
        var lot = new TradeDatabase.ReconciliationLot(655, "ORCL", Instant.EPOCH, 107.66, 2, 0,
                null, null, null, 1, 108);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getOpenOrders("ORCL")).thenReturn(MAPPER.createArrayNode());
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));
        when(mockClient.getOrderHistory("ORCL", 50)).thenReturn(MAPPER.readTree("""
                [{"id":"unrelated","symbol":"ORCL","side":"sell","status":"filled","filled_qty":"2",
                  "filled_avg_price":"106.825","filled_at":"2026-12-03T16:18:06.465Z"}]
                """));
        when(mockDatabase.closeReconciledLot(eq("alpaca"), eq(lot), any(), eq(106.825))).thenReturn(true);

        assertFalse(invokeReconcile());
        verify(mockClient, never()).getOrderHistory("ORCL", 50);
        verify(mockDatabase, never()).closeReconciledLot(anyString(), any(), any(), anyDouble());
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"entry", "exit", "unlinkedExit"})
    void retainedIntentCannotBeBypassedByEqualQuantityHistory(String kind) throws Exception {
        setUpOrphan("ORCL", 107.66, 2.0);
        var lot = new TradeDatabase.ReconciliationLot(655, "ORCL", Instant.EPOCH, 107.66, 2, 0,
                null, kind.equals("exit") ? "tracked" : null);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getOpenOrders("ORCL")).thenReturn(MAPPER.createArrayNode());
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));
        if (kind.equals("entry")) {
            // Retained bracket has a different intended quantity.
            when(mockDatabase.getBrokerEntryIntent("alpaca", "ORCL")).thenReturn(
                    new TradeDatabase.BrokerEntryIntent("alpaca", "ORCL", "atp_old", "ACKNOWLEDGED", 3, 105, 110));
        } else if (kind.equals("unlinkedExit")) {
            when(mockDatabase.getBrokerExitIntent("alpaca", "ORCL")).thenReturn(
                    new TradeDatabase.BrokerExitIntent("tracked", 2, "UNKNOWN"));
        }
        when(mockClient.getOrderHistory("ORCL", 50)).thenReturn(MAPPER.readTree("""
                [{"id":"unrelated","symbol":"ORCL","side":"sell","status":"filled","filled_qty":"2",
                  "filled_avg_price":"106.825","filled_at":"2026-12-03T16:18:06.465Z"}]
                """));
        when(mockDatabase.closeReconciledLot(eq("alpaca"), eq(lot), any(), eq(106.825))).thenReturn(true);

        assertFalse(invokeReconcile());
        verify(mockClient, never()).getOrderHistory("ORCL", 50);
        verify(mockDatabase, never()).closeReconciledLot(anyString(), any(), any(), anyDouble());
        verify(mockDatabase, never()).closeReconciledLot(anyString(), any(), any(), anyDouble(), any());
        assertFalse(((RiskGate) getField("riskGate")).lastExitPrices().containsKey("ORCL"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "foreign", "missing", "almost", "nan", "duplicate", "requested", "invalidPrice", "future",
            "canceledPartial", "fullPage"})
    void unsafeLegacyHistoryCannotCloseLotOrClearUrgentIncident(String kind) throws Exception {
        setUpOrphan("ORCL", 107.66, 2.0);
        var lot = new TradeDatabase.ReconciliationLot(655, "ORCL", Instant.EPOCH, 107.66, 2.0, 0, null, null);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getOpenOrders("ORCL")).thenReturn(MAPPER.createArrayNode());
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));
        var history = MAPPER.createArrayNode();
        var sell = history.addObject().put("symbol","ORCL").put("side","sell").put("status","filled")
                .put("filled_qty","2").put("filled_avg_price","106.825").put("filled_at","2026-01-01T15:00:00Z");
        switch (kind) {
            case "foreign" -> sell.put("symbol","OTHER");
            case "missing" -> sell.remove("symbol");
            case "almost" -> sell.put("filled_qty","1.9999999");
            case "nan" -> sell.put("filled_qty","NaN");
            case "duplicate" -> history.add(sell.deepCopy().put("id","another"));
            case "canceledPartial" -> history.add(sell.deepCopy().put("status","canceled")
                    .put("filled_qty","1").put("filled_at","2026-01-01T14:59:00Z"));
            case "fullPage" -> {
                for (int i = 1; i < 50; i++) history.addObject().put("symbol","ORCL").put("side","buy");
            }
            case "requested" -> sell.put("qty","3");
            case "invalidPrice" -> sell.put("filled_avg_price","NaN");
            case "future" -> sell.put("filled_at",Instant.now().plusSeconds(3600).toString());
            default -> fail(kind);
        }
        when(mockClient.getOrderHistory("ORCL", 50)).thenReturn(history);
        assertFalse(invokeReconcile());
        verify(mockClient).getOrderHistory("ORCL", 50);
        verify(mockDatabase, never()).closeReconciledLot(anyString(), any(), any(), anyDouble());
        verify(mockDatabase, never()).resolveUrgentExit(any());
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void legacyLotWithNoEntryClientIdStaysBlockedWithoutAMatchingHistoricalFill() throws Exception {
        setUpOrphan("ORCL", 107.66, 2.0);
        var lot = new TradeDatabase.ReconciliationLot(655, "ORCL", Instant.EPOCH, 107.66, 2.0, 0, null, null);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getOpenOrders("ORCL")).thenReturn(MAPPER.createArrayNode());
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));
        // Wrong filled quantity -> must not be treated as this lot's exit.
        when(mockClient.getOrderHistory("ORCL", 50)).thenReturn(MAPPER.readTree("""
                [{"symbol":"ORCL","side":"sell","status":"filled","filled_qty":"1",
                  "filled_avg_price":"106.825","filled_at":"2026-12-03T16:18:06.465Z"}]
                """));

        assertFalse(invokeReconcile());
        verify(mockDatabase, never()).closeReconciledLot(anyString(), any(), any(), anyDouble());
    }

    /** Broker no longer holds the symbol (stopped out); DB still has the OPEN row. */
    private void setUpOrphan(String symbol, double entryPrice, double qty) throws Exception {
        portfolio.setPosition(symbol, Optional.of(
            new TradePosition(symbol, entryPrice, qty, entryPrice * 0.99, entryPrice * 1.02, Instant.now())));
        when(mockClient.getPositions()).thenReturn(List.of()); // gone from the broker
        when(mockDatabase.hasOpenTrade(symbol, "alpaca")).thenReturn(true);
        when(mockDatabase.getOpenTradeRecords("alpaca")).thenReturn(List.of(
            new TradeDatabase.OpenTradeRecord(symbol, entryPrice, qty, entryPrice * 0.99, entryPrice * 1.02,
                Instant.now(), 0)));
    }

    private void stubOrderHistory(String symbol, double fillPrice) throws Exception {
        var rawClient = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(mockClient.getDelegate()).thenReturn(rawClient);
        var orders = MAPPER.readTree(String.format(
            "[{\"symbol\":\"%s\",\"side\":\"sell\",\"status\":\"filled\",\"filled_avg_price\":\"%s\",\"filled_at\":\"%s\"}]",
            symbol, fillPrice, Instant.now()));
        when(rawClient.getOrderHistory(null, 50)).thenReturn(orders);
    }

    @Test
    @DisplayName("a reconciliation LOSS arms the price-improvement gate (lastExitPrices) and the loss counter")
    void reconciliationLoss_armsPriceImprovementGate() throws Exception {
        setUpOrphan("AAPL", 100.0, 1.0);
        stubOrderHistory("AAPL", 99.0); // sold below entry -> loss

        invokeReconcile();

        var riskGate = (RiskGate) getField("riskGate");
        assertEquals(99.0, riskGate.lastExitPrices().get("AAPL"), 1e-9,
            "without this, a re-entry within 1% of the stop-out price is never blocked");
        assertTrue(riskGate.consecutiveStopLosses().getOrDefault("AAPL", 0) >= 1);
        verify(mockDatabase).closeTrade(eq("AAPL"), any(), eq(99.0), anyDouble(), eq("alpaca"), eq("reconciliation"));
    }

    @Test
    @DisplayName("a reconciliation WIN clears any prior loss gate instead of leaving it armed")
    void reconciliationWin_clearsGate() throws Exception {
        setUpOrphan("AAPL", 100.0, 1.0);
        var riskGate = (RiskGate) getField("riskGate");
        riskGate.lastExitPrices().put("AAPL", 95.0); // stale gate from an earlier loss
        riskGate.consecutiveStopLosses().put("AAPL", 2);
        stubOrderHistory("AAPL", 101.0); // sold above entry -> win

        invokeReconcile();

        assertNull(riskGate.lastExitPrices().get("AAPL"));
        assertNull(riskGate.consecutiveStopLosses().get("AAPL"));
    }

    @Test
    @DisplayName("no open DB record for the symbol -> no gate call, no exception (fails safe)")
    void noOpenRecord_doesNothing() throws Exception {
        portfolio.setPosition("AAPL", Optional.of(new TradePosition("AAPL", 100.0, 1.0, 99.0, 102.0, Instant.now())));
        when(mockClient.getPositions()).thenReturn(List.of());
        when(mockDatabase.hasOpenTrade("AAPL", "alpaca")).thenReturn(true);
        when(mockDatabase.getOpenTradeRecords("alpaca")).thenReturn(List.of()); // record vanished/never indexed
        stubOrderHistory("AAPL", 99.0);

        assertDoesNotThrow(this::invokeReconcile);
        var riskGate = (RiskGate) getField("riskGate");
        assertNull(riskGate.lastExitPrices().get("AAPL"));
    }
}
