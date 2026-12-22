package com.trading.portfolio;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StopInventorySafetyTest extends ProfileManagerTestBase {
    private ExitEvaluator exits;
    private static final String STOP = """
        {"id":"s1","symbol":"SPY","side":"sell","qty":"2","type":"stop","status":"new","stop_price":"99"}
        """;

    @BeforeEach void init() throws Exception {
        setUpCommon();
        exits = (ExitEvaluator) getField("exitEvaluator");
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("SPY",2,100,100)));
    }

    @Test void noPatchOrSecondStopOnAmbiguousBook() throws Exception {
        for (String row : List.of(STOP + "," + STOP.replace("s1","s2"), STOP.replace("\"2\"", "\"1\""),
                STOP.replace("99","bad"), STOP.replace("sell","buy"), STOP.replace("new","held"),
                STOP.replace("SPY","QQQ"), STOP.replace("new","partially_filled"))) {
            when(mockClient.getOpenOrders("SPY")).thenReturn(MAPPER.readTree("[" + row + "]"));
            assertThrows(IllegalStateException.class, () -> exits.raiseBrokerStop("SPY",100,2));
            assertThrows(IllegalStateException.class, () -> exits.verifyOrRecoverOrphanStop("SPY",2,99));
        }
        verify(mockClient, never()).replaceOrder(anyString(),any(),any(),any());
        verify(mockClient, never()).placeNativeStopOrder(anyString(),anyDouble(),anyDouble());
        verify(mockClient, never()).cancelOrder(anyString());
    }

    @Test void failedReadIsNotAnEmptyBook() {
        when(mockClient.getOpenOrders("SPY")).thenThrow(new IllegalStateException("timeout"));
        assertThrows(IllegalStateException.class, () -> exits.verifyOrRecoverOrphanStop("SPY",2,99));
        verify(mockClient, never()).placeNativeStopOrder(anyString(),anyDouble(),anyDouble());
    }

    @Test void changedQuantityPreventsSubmission() {
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("SPY",1,100,100)));
        assertThrows(IllegalStateException.class, () -> exits.verifyOrRecoverOrphanStop("SPY",2,99));
        verify(mockClient, never()).placeNativeStopOrder(anyString(),anyDouble(),anyDouble());
    }

    @Test void workingStopAppearingAfterFirstReadIsPreserved() throws Exception {
        when(mockClient.getOpenOrders("SPY")).thenReturn(MAPPER.createArrayNode(), MAPPER.readTree("["+STOP+"]"));
        exits.verifyOrRecoverOrphanStop("SPY",2,99);
        verify(mockClient, never()).placeNativeStopOrder(anyString(),anyDouble(),anyDouble());
    }

    @Test void acknowledgementDoesNotCertifyCoverage() {
        assertThrows(IllegalStateException.class, () -> exits.verifyOrRecoverOrphanStop("SPY",2,99));
        verify(mockClient, times(1)).placeNativeStopOrder("SPY",2,99);
    }

    @Test void confirmedEmptyBookAndStableQuantityAllowOneVerifiedSubmission() throws Exception {
        var empty = MAPPER.createArrayNode();
        when(mockClient.getOpenOrders("SPY")).thenReturn(empty,empty,MAPPER.readTree("["+STOP+"]"));
        exits.verifyOrRecoverOrphanStop("SPY",2,99);
        verify(mockClient, times(1)).placeNativeStopOrder("SPY",2,99);
        verify(mockClient, times(3)).getOpenOrders("SPY");
    }
}
