package com.trading.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.trading.api.ResilientBrokerClient;
import com.trading.persistence.TradeDatabase.ReconciliationLot;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NativePartialExitReconciliationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-17T20:00:00Z");
    private static final Instant ENTRY = Instant.parse("2026-12-17T15:00:00Z");
    private static final Instant STOP_FILLED = Instant.parse("2026-12-17T19:01:00Z");

    private ObjectNode bracket() throws Exception {
        return (ObjectNode) MAPPER.readTree("""
                {"id":"parent","client_order_id":"entry","symbol":"TEST","side":"buy",
                 "order_class":"bracket","status":"filled","qty":"5","filled_qty":"5","legs":[
                   {"id":"stop","symbol":"TEST","side":"sell","type":"stop","status":"filled",
                    "qty":"3","filled_qty":"3","filled_avg_price":"98","filled_at":"2026-12-17T19:01:00Z"},
                   {"id":"target","symbol":"TEST","side":"sell","type":"limit","status":"canceled",
                    "qty":"5","filled_qty":"2","filled_avg_price":"105","canceled_at":"2026-12-17T19:01:01Z"}]}
                """);
    }

    private ReconciliationLot lot(String observedId, double observedQty, double observedPrice) {
        return new ReconciliationLot(1,"TEST",ENTRY,100,5,0,"entry",null,
                observedId,observedQty,observedPrice);
    }

    private ResilientBrokerClient broker(ObjectNode parent) {
        var broker = mock(ResilientBrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(broker.getOrderByClientOrderId("entry")).thenReturn(parent);
        when(broker.getOrderById("parent")).thenReturn(parent);
        return broker;
    }

    @Test void nativePartialTargetAndResidualStopAreReconciledOnceAtWeightedPrice() throws Exception {
        var fill = FlatExitReconciliation.linkedFill(broker(bracket()),lot("target",2,105),NOW).orElseThrow();
        assertEquals(STOP_FILLED,fill.time());
        assertEquals(100.8,fill.price(),0.00000001);
    }

    @Test void pairedSellFillsOfSameRoleCannotCloseLot() throws Exception {
        var parent = bracket();
        ((ObjectNode)parent.path("legs").get(0)).put("type","limit");
        assertTrue(FlatExitReconciliation.linkedFill(broker(parent),lot("target",2,105),NOW).isEmpty());
    }

    @Test void parentOrderIdCannotBeReusedAsExitLegIdentity() throws Exception {
        var parent = bracket();
        ((ObjectNode)parent.path("legs").get(0)).put("id","parent");
        assertTrue(FlatExitReconciliation.linkedFill(broker(parent),lot("target",2,105),NOW).isEmpty());
    }

    @Test void observedTakeProfitCheckpointCannotBeSatisfiedByStopLeg() throws Exception {
        assertTrue(FlatExitReconciliation.linkedFill(broker(bracket()),lot("stop",3,98),NOW).isEmpty());
    }

    @Test void noFlatReconciliationWhileResidualStopIsStillWorking() throws Exception {
        var parent = bracket();
        ((ObjectNode)parent.path("legs").get(0))
                .put("status","new").put("filled_qty","0");
        assertTrue(FlatExitReconciliation.linkedFill(broker(parent),lot("target",2,105),NOW).isEmpty());
    }
}

