package com.trading.portfolio;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProfileManagerNativeStopSafetyTest extends ProfileManagerTestBase {
    @BeforeEach void setup() throws Exception { setUpCommon(); }

    @Test void stopRaiseKeepsTheWorkingOrderAndItsTakeProfitSibling() throws Exception {
        var before=MAPPER.readTree("""
            [{"id":"stop-1","symbol":"SPY","qty":"1","side":"sell","type":"stop","status":"new","stop_price":"99"},
             {"id":"tp-1","side":"sell","type":"limit","status":"new","limit_price":"104"}]
            """);
        var after=MAPPER.readTree("""
            [{"id":"stop-2","symbol":"SPY","qty":"1","side":"sell","type":"stop","status":"new","stop_price":"100"},
             {"id":"tp-1","side":"sell","type":"limit","status":"new","limit_price":"104"}]
            """);
        when(mockClient.getOpenOrders("SPY")).thenReturn(before,after);
        ((ExitEvaluator)getField("exitEvaluator")).raiseBrokerStop("SPY",100.0,1);
        verify(mockClient).replaceOrder(eq("stop-1"),isNull(),isNull(),eq(100.0));
        verify(mockClient,never()).cancelOrder(anyString());
        verify(mockClient,never()).placeNativeStopOrder(anyString(),anyDouble(),anyDouble());
    }

    @Test void failedReplacementNeverRemovesTheOldProtection() throws Exception {
        when(mockClient.getOpenOrders("SPY")).thenReturn(MAPPER.readTree("""
            [{"id":"stop-1","symbol":"SPY","qty":"1","side":"sell","type":"stop","status":"new","stop_price":"99"}]
            """));
        doThrow(new IllegalStateException("timeout")).when(mockClient)
            .replaceOrder(anyString(),any(),any(),any());
        assertThrows(IllegalStateException.class,()->((ExitEvaluator)getField("exitEvaluator")).raiseBrokerStop("SPY",100,1));
        verify(mockClient,never()).cancelOrder(anyString());
        verify(mockClient,never()).placeNativeStopOrder(anyString(),anyDouble(),anyDouble());
    }

    @Test void highPriceOnUndersizedLegCannotConfirmRaisedStop() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(java.util.List.of(brokerPos("SPY", 2, 100, 100)));
        var before = MAPPER.readTree("""
            [{"symbol":"SPY","id":"original","side":"sell","type":"stop","status":"new","qty":"2","stop_price":"99"}]
            """);
        var after = MAPPER.readTree("""
            [{"symbol":"SPY","side":"sell","type":"stop","status":"partially_filled","qty":"2","filled_qty":"1","stop_price":"101"},
             {"symbol":"SPY","side":"sell","type":"stop","status":"new","qty":"2","stop_price":"99"},
             {"symbol":"QQQ","side":"sell","type":"stop","status":"new","qty":"2","stop_price":"101"}]
            """);
        when(mockClient.getOpenOrders("SPY")).thenReturn(before, after);
        var evaluator = (ExitEvaluator) getField("exitEvaluator");
        // The live position is larger than the stale tracked quantity.
        assertThrows(IllegalStateException.class, () -> evaluator.raiseBrokerStop("SPY", 100, 1));
        verify(mockClient).replaceOrder(eq("original"), isNull(), isNull(), eq(100.0));
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void unknownBrokerQuantityPreventsCancellationOfStops() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenThrow(new IllegalStateException("broker offline"));
        assertThrows(IllegalStateException.class,()->((ExitEvaluator)getField("exitEvaluator")).cancelExistingOrders("[MAIN]","SPY"));
        verify(mockClient,never()).cancelOrder(anyString());
    }

    @Test void orderAppearingAfterFirstEmptyBookBlocksUrgentStandaloneSell() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(java.util.List.of(brokerPos("SPY", 2, 100, 99)));
        when(mockClient.getOpenOrders("SPY")).thenReturn(MAPPER.createArrayNode(), MAPPER.readTree("[{}]"));
        var evaluator = (ExitEvaluator) getField("exitEvaluator");
        assertThrows(IllegalStateException.class, () -> evaluator.requireUrgentExitReady("[MAIN]", "SPY", 2));
        verify(mockClient, never()).cancelOrder(anyString());
        verify(mockClient, never()).placeOrderDirect(anyString(), anyDouble(), anyString(), anyString(), anyString(), any());
    }

    @Test void partiallyFilledProtectiveOrderIsNotCanceled() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(java.util.List.of(brokerPos("SPY",1,100,99)));
        when(mockClient.getOpenOrders("SPY")).thenReturn(MAPPER.readTree("""
            [{"id":"working-stop","type":"stop","side":"sell","filled_qty":"1","status":"partially_filled"}]
            """));
        assertThrows(IllegalStateException.class,()->((ExitEvaluator)getField("exitEvaluator")).cancelExistingOrders("[MAIN]","SPY"));
        verify(mockClient,never()).cancelOrder(anyString());
    }

    @Test void invalidSecondOrderPreservesFirstWorkingStop() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(java.util.List.of(brokerPos("SPY", 2, 100, 99)));
        var evaluator = (ExitEvaluator) getField("exitEvaluator");
        for (String second : java.util.List.of(
                "{\"id\":\"take-profit\",\"filled_qty\":\"1\"}",
                "{\"id\":\"take-profit\",\"filled_qty\":false}",
                "{\"id\":\"stop\",\"filled_qty\":0}",
                "{\"filled_qty\":0}")) {
            var orders = MAPPER.readTree("[{\"id\":\"stop\",\"filled_qty\":\"0\"}," + second + "]");
            when(mockClient.getOpenOrders("SPY")).thenReturn(orders);
            assertThrows(IllegalStateException.class, () -> evaluator.cancelExistingOrders("[MAIN]", "SPY"));
        }
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void strategyStopKeepsMatchingBrokerOrderAcrossReadFailureAndRetry() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(java.util.List.of(brokerPos("SPY", 2, 100, 98)));
        var active = MAPPER.readTree("""
            [{"id":"stop","symbol":"SPY","type":"stop","side":"sell","qty":"3","filled_qty":"1",
              "status":"partially_filled","stop_price":"99"}]
            """);
        when(mockClient.getOpenOrders("SPY")).thenThrow(new IllegalStateException("timeout")).thenReturn(active);
        var evaluator = (ExitEvaluator) getField("exitEvaluator");
        assertThrows(IllegalStateException.class, () -> evaluator.prepareReplacementExit("[MAIN]", "SPY", 99.0));
        assertFalse(evaluator.prepareReplacementExit("[MAIN]", "SPY", 99.0));
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void timedExitPreservesAnExistingOrNewlyObservedBracket() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(java.util.List.of(brokerPos("SPY", 2, 100, 99)));
        var bracket = MAPPER.readTree("""
            [{"id":"working-stop","symbol":"SPY","side":"sell","type":"stop","qty":"2","filled_qty":"0",
              "status":"new","stop_price":"99","order_class":"bracket"}]
            """);
        var empty = MAPPER.createArrayNode();
        when(mockClient.getOpenOrders("SPY")).thenReturn(bracket, bracket, empty, bracket, empty, empty);
        var evaluator = (ExitEvaluator) getField("exitEvaluator");
        assertFalse(evaluator.prepareTimeDecayExit("[MAIN]", "SPY", 2, 99.0));
        assertFalse(evaluator.prepareTimeDecayExit("[MAIN]", "SPY", 2, 99.0));
        assertTrue(evaluator.prepareTimeDecayExit("[MAIN]", "SPY", 2, 99.0));
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void limitOrderAloneCannotBeReportedAsTimedExitProtection() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(java.util.List.of(brokerPos("SPY", 2, 100, 99)));
        when(mockClient.getOpenOrders("SPY")).thenReturn(MAPPER.readTree("""
            [{"id":"tp","symbol":"SPY","side":"sell","type":"limit","qty":"2","limit_price":"105","status":"new"}]
            """));
        var evaluator = (ExitEvaluator) getField("exitEvaluator");
        assertThrows(IllegalStateException.class, () -> evaluator.prepareTimeDecayExit("[MAIN]", "SPY", 2, 99.0));
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void timedExitReadFailureCannotCancelAWorkingOrder() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getOpenOrders("SPY")).thenThrow(new IllegalStateException("unavailable"));
        var evaluator = (ExitEvaluator) getField("exitEvaluator");
        assertThrows(IllegalStateException.class, () -> evaluator.prepareTimeDecayExit("[MAIN]", "SPY", 2, 99.0));
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void deferredTimeDecayStillEvaluatesCatastrophicExit() throws Exception {
        when(mockConfig.isTimeDecayExits()).thenReturn(true);
        when(mockConfig.getFlatPositionThreshold()).thenReturn(3.0);
        when(mockConfig.isCatastrophicLossExitEnabled()).thenReturn(true);
        when(mockConfig.getCatastrophicLossPercent()).thenReturn(1.0);
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(java.util.List.of(brokerPos("SPY", 2, 100, 98)));
        portfolio.setPosition("SPY", java.util.Optional.of(new com.trading.risk.TradePosition(
            "SPY", 100, 2, 97, 104, java.time.Instant.now().minusSeconds(7200))));
        var stop = MAPPER.readTree("""
            [{"id":"stop","symbol":"SPY","side":"sell","type":"stop","qty":"2","filled_qty":"0",
              "status":"new","stop_price":"97"}]
            """);
        var empty = MAPPER.createArrayNode();
        when(mockClient.getOpenOrders("SPY")).thenReturn(stop, stop, empty, empty);
        var deadline = java.time.Instant.now().plusSeconds(300);
        ((ExitEvaluator)getField("exitEvaluator")).checkAllPositionsForRiskExits("[MAIN]", deadline);
        verify(mockConfig).isCatastrophicLossExitEnabled();
        verify(mockClient).placeUrgentSellBefore("SPY", 2, deadline);
        verify(mockClient, never()).placeOrderDirect(anyString(), anyDouble(), anyString(), anyString(), anyString(), any());
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void fullPositionExitUsesLiveQuantityAndUnknownStateDoesNotFallBack() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(java.util.List.of(brokerPos("SPY",2,100,99)));
        var evaluator=(ExitEvaluator)getField("exitEvaluator");
        assertEquals(2,evaluator.sellableQuantity("SPY",1));
        when(mockClient.getPositions()).thenThrow(new IllegalStateException("offline"));
        assertThrows(IllegalStateException.class,()->evaluator.sellableQuantity("SPY",1));
        verify(mockClient,never()).cancelOrder(anyString());
    }
}
