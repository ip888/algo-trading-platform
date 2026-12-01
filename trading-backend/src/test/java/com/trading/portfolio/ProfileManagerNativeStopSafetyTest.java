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
            [{"id":"stop-1","side":"sell","type":"stop","status":"new","stop_price":"99"},
             {"id":"tp-1","side":"sell","type":"limit","status":"new","limit_price":"104"}]
            """);
        var after=MAPPER.readTree("""
            [{"id":"stop-2","side":"sell","type":"stop","status":"new","stop_price":"100"},
             {"id":"tp-1","side":"sell","type":"limit","status":"new","limit_price":"104"}]
            """);
        when(mockClient.getOpenOrders("SPY")).thenReturn(before,after);
        ((ExitEvaluator)getField("exitEvaluator")).raiseBrokerStop("SPY",100.0);
        verify(mockClient).replaceOrder(eq("stop-1"),isNull(),isNull(),eq(100.0));
        verify(mockClient,never()).cancelOrder(anyString());
        verify(mockClient,never()).placeNativeStopOrder(anyString(),anyDouble(),anyDouble());
    }

    @Test void failedReplacementNeverRemovesTheOldProtection() throws Exception {
        when(mockClient.getOpenOrders("SPY")).thenReturn(MAPPER.readTree("""
            [{"id":"stop-1","side":"sell","type":"stop","status":"new","stop_price":"99"}]
            """));
        doThrow(new IllegalStateException("timeout")).when(mockClient)
            .replaceOrder(anyString(),any(),any(),any());
        assertThrows(IllegalStateException.class,()->((ExitEvaluator)getField("exitEvaluator")).raiseBrokerStop("SPY",100));
        verify(mockClient,never()).cancelOrder(anyString());
        verify(mockClient,never()).placeNativeStopOrder(anyString(),anyDouble(),anyDouble());
    }

    @Test void unknownBrokerQuantityPreventsCancellationOfStops() throws Exception {
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenThrow(new IllegalStateException("broker offline"));
        assertThrows(IllegalStateException.class,()->((ExitEvaluator)getField("exitEvaluator")).cancelExistingOrders("[MAIN]","SPY"));
        verify(mockClient,never()).cancelOrder(anyString());
    }
}
