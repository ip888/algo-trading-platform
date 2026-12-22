package com.trading.portfolio;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.trading.portfolio.ProfileManager.StopCheck.*;

class LocalStopWatchTest extends ProfileManagerTestBase {
    private static final String STOP = """
        {"id":"s1","symbol":"SPY","side":"sell","qty":"2","type":"stop","status":"new","stop_price":"99"}
        """;

    @BeforeEach void init() throws Exception {
        setUpCommon();
        when(mockClient.hasDurableSellSafety()).thenReturn(true);
    }

    @Test void emptyUnknownAndTruncatedAreNotPositiveEvidence() {
        var positions = List.of(brokerPos("SPY",2,100,99));
        assertEquals(UNKNOWN, ProfileManager.inspectStops(positions, () -> { throw new IllegalStateException(); }));
        assertEquals(UNKNOWN, ProfileManager.inspectStops(positions, () -> null));
        assertEquals(UNKNOWN, ProfileManager.inspectStops(null, () -> fail("no order read")));
        var page = MAPPER.createArrayNode();
        assertEquals(UNVERIFIED, ProfileManager.inspectStops(positions, () -> page));
        for (int i=0; i<500; i++) page.addObject();
        assertEquals(UNKNOWN, ProfileManager.inspectStops(positions, () -> page));
    }

    @Test void eachLongRequiresItsOwnWorkingStopWithExactRemainder() throws Exception {
        var pos = brokerPos("SPY",2,100,99);
        var ok = MAPPER.readTree("[" + STOP + "]");
        assertEquals(OBSERVED, ProfileManager.inspectStops(List.of(pos), () -> ok));
        assertEquals(UNVERIFIED, ProfileManager.inspectStops(List.of(pos,brokerPos("QQQ",2,100,99)), () -> ok));
        assertEquals(UNKNOWN, ProfileManager.inspectStops(List.of(pos,pos), () -> ok));
        for (var row : List.of(STOP.replace("SPY","QQQ"),STOP.replace("new","held"), STOP + "," + STOP,
                STOP.replace("new","partially_filled"), STOP.replace("99","0"))) {
            var bad = MAPPER.readTree("[" + row + "]");
            assertEquals(UNVERIFIED, ProfileManager.inspectStops(List.of(pos), () -> bad));
        }
        var partial = ok.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) partial.get(0)).put("status","partially_filled")
                .put("qty","3").put("filled_qty","1");
        assertEquals(OBSERVED, ProfileManager.inspectStops(List.of(pos), () -> partial));
    }

    @Test void auditRunsWithoutAnEntrySignalAndDoesNotMutateOrders() throws Exception {
        setField("reconciledInventory",List.of(brokerPos("SPY",2,100,99)));
        when(mockClient.getOpenOrders(null)).thenReturn(MAPPER.createArrayNode());
        profileManager.checkLocalProtection("[MAIN]", () -> false);
        profileManager.noteCoverage(OBSERVED);
        profileManager.noteCoverage(UNKNOWN);
        assertEquals(Boolean.TRUE,getField("coverUnknown"));
        assertEquals(List.of("STOP_AUDIT_UNVERIFIED"),getField("reasons"));
        verify(mockClient).getOpenOrders(null);
        verify(mockClient,never()).cancelOrder(anyString());
        verify(mockClient,never()).placeNativeStopOrder(anyString(),anyDouble(),anyDouble());
        verify(mockClient,never()).placeOrderDirect(anyString(),anyDouble(),anyString(),anyString(),anyString(),any());
    }

    private static final String PARENT = """
        {"id":"p","client_order_id":"client1","symbol":"SPY","order_class":"bracket",
         "side":"buy","status":"filled","qty":"2","filled_qty":"2","filled_avg_price":"100",
         "legs":[{"id":"s","symbol":"SPY","side":"sell","qty":"2","filled_qty":"0",
                  "type":"stop","stop_price":"99.00","status":"held"},
                 {"id":"t","symbol":"SPY","side":"sell","qty":"2","filled_qty":"0",
                  "type":"limit","limit_price":"110","status":"new"}]}
        """;

    private void setupBracket() throws Exception {
        var time = Instant.now();
        portfolio.setPosition("SPY",java.util.Optional.of(
                new com.trading.risk.TradePosition("SPY",100,2,99,110,time)));
        setField("auditInventory",List.of(brokerPos("SPY",2,100,101)));
        setField("eodClockClose",time.plusSeconds(3600));
        setField("eodClockValidUntil",time.plusSeconds(20));
        profileManager.noteCoverage(UNVERIFIED);
        var lot = new com.trading.persistence.TradeDatabase.ReconciliationLot(
                1,"SPY",time,100,2,0,"client1",null);
        when(mockDatabase.openReconciliationLots("alpaca")).thenReturn(List.of(lot));
        when(mockClient.getOrderByClientOrderId("client1")).thenReturn(MAPPER.readTree(PARENT));
        when(mockClient.getOrderById("p")).thenReturn(MAPPER.readTree(PARENT));
    }

    @Test void linkedHeldStopIsAdditionalEvidenceAndNeverPermissionToTrade() throws Exception {
        setupBracket();
        profileManager.describeHeldStop();
        profileManager.describeHeldStop();
        assertEquals(List.of("STOP_AUDIT_UNVERIFIED","STOP_AUDIT_HELD_LINKED"),getField("reasons"));
        assertEquals(Boolean.TRUE,getField("coverUnknown"));
        verify(mockClient).getOrderById("p");
        verify(mockClient,never()).cancelOrder(anyString());
        verify(mockClient,never()).placeNativeStopOrder(anyString(),anyDouble(),anyDouble());
    }

    @Test void wrongParentStaleLegPartialWeakPriceAndUnavailableLookupRemainUnknown() throws Exception {
        setupBracket();
        for (var bad : List.of(PARENT.replace("client1","alien"),PARENT.replace("99.00","98.99"),
                PARENT.replace("held","replaced"),PARENT.replace("SPY","QQQ"),
                PARENT.replace("\"filled_qty\":\"0\"","\"filled_qty\":\"1\""),
                PARENT.replace("\"id\":\"t\"","\"id\":\"s\""))) {
            setField("nextBracketAudit",null);
            when(mockClient.getOrderById("p")).thenReturn(MAPPER.readTree(bad));
            profileManager.describeHeldStop();
        }
        setField("nextBracketAudit",null);
        when(mockClient.getOrderById("p")).thenThrow(new IllegalStateException());
        profileManager.describeHeldStop();
        assertEquals(List.of("STOP_AUDIT_UNVERIFIED"),getField("reasons"));
    }

    @Test void avoidOptionalBrokerReadsNearClose() throws Exception {
        setupBracket();
        setField("eodClockClose",Instant.now().plusSeconds(300));
        profileManager.describeHeldStop();
        verify(mockClient,never()).getOrderByClientOrderId(anyString());
    }

    @Test void localStopRechecksSizeDeadlineAndWorkingOrders() throws Exception {
        var exits = (ExitEvaluator) getField("exitEvaluator");
        when(mockClient.getPositions()).thenReturn(List.of(brokerPos("SPY",2,100,98)));
        assertThrows(IllegalStateException.class, () -> exits.prepareLocalStop("[MAIN]","SPY",3,99d,null));
        assertThrows(IllegalStateException.class, () -> exits.prepareLocalStop("[MAIN]","SPY",2,99d,Instant.EPOCH));
        assertTrue(exits.prepareLocalStop("[MAIN]","SPY",2,99d,null));
        when(mockClient.getOpenOrders("SPY")).thenReturn(MAPPER.readTree("[" + STOP + "]"));
        assertFalse(exits.prepareLocalStop("[MAIN]","SPY",2,99d,null));
        verify(mockClient,never()).cancelOrder(anyString());
    }
}
