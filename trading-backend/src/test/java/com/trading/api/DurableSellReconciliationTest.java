package com.trading.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.persistence.TradeDatabase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DurableSellReconciliationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static void recordOpenLot(TradeDatabase db) {
        db.recordTrade("SPY", "buy", "MAIN", "alpaca", java.time.Instant.parse("2026-12-04T16:00:00Z"),
                490, 2, 485, 500);
    }

    @Test
    void missingOpenLotBlocksSellBeforeBrokerSubmission(@TempDir Path dir) throws Exception {
        try (var db = new TradeDatabase(dir.resolve("no-open-lot.db").toString())) {
            BrokerClient broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            when(broker.getPositions()).thenReturn(java.util.List.of(
                    new com.trading.api.model.Position("SPY", 2.0, 980.0, 490.0, 0.0)));
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");

            assertThrows(IllegalStateException.class,
                    () -> client.placeOrderDirect("SPY", 2, "sell", "market", "day", null));
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
            verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
        }
    }

    @Test
    void excessFillCannotBeConsumedOrBookedAndNeverResubmits(@TempDir Path dir) throws Exception {
        try (var db = new TradeDatabase(dir.resolve("excess-fill.db").toString())) {
            recordOpenLot(db);
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "atp_sell_excess", 2.0));
            BrokerClient broker = mock(BrokerClient.class,
                withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            when(broker.getOrderByClientOrderId("atp_sell_excess"))
                .thenReturn(JSON.readTree("""
                    {"status":"filled","filled_qty":"3","filled_avg_price":"490.00"}
                    """));
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            for (int attempt = 0; attempt < 2; attempt++) {
                assertThrows(IllegalStateException.class, () ->
                    client.placeOrder("SPY", 2.0, "sell", "market", "day", null));
                assertThrows(IllegalStateException.class, () -> client.getConfirmedSellFillPrice("SPY"));
                assertNotEquals("CONSUMED", db.getBrokerExitIntent("alpaca", "SPY").state());
            }
            verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(),
                anyString(), anyString(), any(), anyString());
        }
    }

    @Test
    void ambiguousTimeoutNeverSubmitsSecondSellAcrossRestart(@TempDir Path dir) throws Exception {
        String dbPath = dir.resolve("sell.db").toString();
        BrokerClient broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(broker.getPositions()).thenReturn(java.util.List.of(
            new com.trading.api.model.Position("SPY", 2.0, 980.0, 490.0, 0.0)));
        doThrow(new IllegalStateException("response lost after acceptance"))
            .when(broker).placeOrderTracked(eq("SPY"), eq(2.0), eq("sell"),
                eq("market"), eq("day"), isNull(), anyString());

        try (var db = new TradeDatabase(dbPath)) {
            recordOpenLot(db);
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            assertThrows(RuntimeException.class,
                () -> client.placeOrder("SPY", 2.0, "sell", "market", "day", null));
            assertNotNull(db.getBrokerExitIntent("alpaca", "SPY"));
        }

        // Restart. Broker may have accepted the original POST despite the timeout.
        try (var db = new TradeDatabase(dbPath)) {
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            when(broker.getOrderByClientOrderId(anyString())).thenReturn(JSON.readTree("""
                {"status":"new","filled_qty":"0"}
                """));
            assertThrows(IllegalStateException.class,
                () -> client.placeOrder("SPY", 2.0, "sell", "market", "day", null));

            when(broker.getOrderByClientOrderId(anyString())).thenReturn(JSON.readTree("""
                {"status":"filled","filled_qty":"2","filled_avg_price":"490.00"}
                """));
            assertDoesNotThrow(() ->
                client.placeOrder("SPY", 2.0, "sell", "market", "day", null));
            assertEquals(490.00, client.getConfirmedSellFillPrice("SPY"), 0.001);
            // Full fill must NOT unlock immediately: other exit code may still
            // hold a stale in-memory position and attempt a second SELL.
            assertEquals("CONSUMED", db.getBrokerExitIntent("alpaca", "SPY").state());
            assertThrows(IllegalStateException.class, () ->
                client.placeOrder("SPY", 2.0, "sell", "market", "day", null));
        }
        verify(broker, times(1)).placeOrderTracked(eq("SPY"), eq(2.0), eq("sell"),
            eq("market"), eq("day"), isNull(), anyString());
    }

    @Test
    void partialPositionExitIsBlockedBeforeSubmitting(@TempDir Path dir) throws Exception {
        try (var db = new TradeDatabase(dir.resolve("partial-position.db").toString())) {
            BrokerClient broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            when(broker.getPositions()).thenReturn(java.util.List.of(
                new com.trading.api.model.Position("SPY", 10.0, 5000.0, 500.0, 0.0)));
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            assertThrows(IllegalStateException.class, () ->
                client.placeOrder("SPY", 5.0, "sell", "market", "day", null));
            verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(),
                anyString(), anyString(), any(), anyString());
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
        }
    }

    @Test
    void filledSellMissingAveragePriceCannotBeBooked(@TempDir Path dir) throws Exception {
        try (var db = new TradeDatabase(dir.resolve("missingprice.db").toString())) {
            recordOpenLot(db);
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "atp_sell_no_price", 2.0));
            BrokerClient broker = mock(BrokerClient.class,
                withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            when(broker.getOrderByClientOrderId("atp_sell_no_price"))
                .thenReturn(JSON.readTree("""
                    {"status":"filled","filled_qty":"2","filled_avg_price":null}
                    """));
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            assertThrows(IllegalStateException.class, () -> client.getConfirmedSellFillPrice("SPY"));
            assertThrows(IllegalStateException.class, () ->
                client.placeOrder("SPY",2.0,"sell","market","day",null));
            assertNotEquals("CONSUMED",db.getBrokerExitIntent("alpaca","SPY").state());
        }
    }

    @Test
    void productionExitCannotLeaveAnUnprotectedRestingLimit(@TempDir Path dir) throws Exception {
        try(var db=new TradeDatabase(dir.resolve("market-exit.db").toString())) {
            recordOpenLot(db);
            BrokerClient broker=mock(BrokerClient.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            when(broker.getPositions()).thenReturn(java.util.List.of(
                new com.trading.api.model.Position("SPY",2.0,980.0,490.0,0.0)));
            when(broker.getOrderByClientOrderId(anyString())).thenReturn(JSON.readTree("""
                {"status":"filled","filled_qty":"2","filled_avg_price":"490.00"}
                """));
            var client=new ResilientBrokerClient(broker,new SimpleMeterRegistry());
            client.enableDurableSellSafety(db,"alpaca");
            client.placeOrder("SPY",2.0,"sell","limit","gtc",500.0);
            verify(broker).placeOrderTracked(eq("SPY"),eq(2.0),eq("sell"),eq("market"),eq("day"),isNull(),anyString());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,false", "false,false", "false,true"})
    void partiallyFilledSellRetainsOrderLockAcrossRestart(
            boolean priceAvailable, boolean priceRecovered, @TempDir Path dir) throws Exception {
        String path = dir.resolve("partial.db").toString();
        BrokerClient broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(broker.getPositions()).thenReturn(java.util.List.of(
            new com.trading.api.model.Position("SPY", 2.0, 980.0, 490.0, 0.0)));
        when(broker.getOrderByClientOrderId(anyString())).thenReturn(JSON.readTree("""
            {"status":"partially_filled","filled_qty":"1","filled_avg_price":%s}
            """.formatted(priceAvailable ? "489.50" : "null")));
        String clientOrderId;
        try (var db = new TradeDatabase(path)) {
            recordOpenLot(db);
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            assertThrows(IllegalStateException.class,
                () -> client.placeOrderDirect("SPY", 2, "sell", "market", "day", null));
            clientOrderId = db.getBrokerExitIntent("alpaca", "SPY").clientOrderId();
        }

        when(broker.getPositions()).thenReturn(java.util.List.of(
            new com.trading.api.model.Position("SPY", 1.0, 490.0, 490.0, 0.0)));
        try (var db = new TradeDatabase(path)) {
            var restarted = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            restarted.enableDurableSellSafety(db, "alpaca");
            assertThrows(IllegalStateException.class,
                () -> restarted.placeOrderDirect("SPY", 1, "sell", "market", "day", null));
            if (priceRecovered) {
                when(broker.getOrderByClientOrderId(clientOrderId)).thenReturn(JSON.readTree("""
                    {"status":"partially_filled","filled_qty":"1","filled_avg_price":"489.50"}
                    """));
                assertThrows(IllegalStateException.class,
                    () -> restarted.placeOrderDirect("SPY", 1, "sell", "market", "day", null));
            }
            when(broker.getOrderByClientOrderId(clientOrderId)).thenReturn(JSON.readTree("""
                {"status":"canceled","filled_qty":"0"}
                """));
            assertThrows(IllegalStateException.class,
                () -> restarted.placeOrderDirect("SPY", 1, "sell", "market", "day", null));
            assertEquals(clientOrderId, db.getBrokerExitIntent("alpaca", "SPY").clientOrderId());
        }
        try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path);
             var stmt = conn.prepareStatement("""
                 SELECT observed_fill_qty, observed_fill_avg_price
                   FROM broker_exit_intents WHERE client_order_id=?
                 """)) {
            stmt.setString(1, clientOrderId);
            try (var rows = stmt.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(1.0, rows.getDouble(1));
                if (priceAvailable || priceRecovered) {
                    assertEquals(489.50, rows.getDouble(2));
                } else {
                    assertNull(rows.getObject(2));
                }
            }
        }
        verify(broker, times(priceRecovered ? 4 : 3)).getOrderByClientOrderId(clientOrderId);
        verify(broker, times(1)).placeOrderTracked(anyString(), anyDouble(), eq("sell"),
            eq("market"), eq("day"), isNull(), eq(clientOrderId));
        verify(broker, times(1)).placeOrderTracked(anyString(), anyDouble(), anyString(),
            anyString(), anyString(), isNull(), anyString());
    }
}
