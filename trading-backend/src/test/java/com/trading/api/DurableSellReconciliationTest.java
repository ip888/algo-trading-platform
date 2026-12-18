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

    /** Mock a full broker order identity; no live transport calls are made. */
    private static com.fasterxml.jackson.databind.node.ObjectNode trackedOrder(String clientOrderId, String fields)
            throws Exception {
        return ((com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(fields))
                .put("id", "broker-" + clientOrderId)
                .put("client_order_id", clientOrderId)
                .put("symbol", "SPY")
                .put("side", "sell")
                .put("qty", "2");
    }

    private static void recordOpenLot(TradeDatabase db) {
        db.recordTrade("SPY", "buy", "MAIN", "alpaca", java.time.Instant.parse("2026-12-04T16:00:00Z"),
                490, 2, 485, 500);
    }

    @Test
    void frozenAdmissionRejectsSellBeforeDurableClaim(@TempDir Path dir) throws Exception {
        try (var db = new TradeDatabase(dir.resolve("frozen.db").toString());
             var lease = AlpacaClient.MUTATIONS.tryFreeze(java.time.Duration.ZERO).orElseThrow()) {
            recordOpenLot(db);
            BrokerClient broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            assertThrows(BrokerMutationBarrier.MutationFrozen.class,
                    () -> client.placeOrder("SPY", 2, "sell", "market", "day", null));
            assertThrows(BrokerMutationBarrier.MutationFrozen.class,
                    () -> client.placeOrderDirect("SPY", 2, "sell", "market", "day", null));
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
            verifyNoInteractions(broker);
        }
    }

    @Test
    void freezeWaitsUntilAdmittedSellJournalIsAcknowledged(@TempDir Path dir) throws Exception {
        try (var db = new TradeDatabase(dir.resolve("drain-ack.db").toString());
             var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            recordOpenLot(db);
            BrokerClient broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            var freeze = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<
                    java.util.Optional<BrokerMutationBarrier.Lease>>>();
            when(broker.getPositions()).thenAnswer(invocation -> {
                freeze.set(pool.submit(() -> AlpacaClient.MUTATIONS.tryFreeze(java.time.Duration.ofSeconds(5))));
                BrokerMutationBarrierTest.awaitClosed(AlpacaClient.MUTATIONS);
                return java.util.List.of(new com.trading.api.model.Position("SPY", 2.0, 980.0, 490.0, 0.0));
            });
            doAnswer(invocation -> {
                var intent = db.getBrokerExitIntent("alpaca", "SPY");
                assertNotNull(intent);
                assertEquals(intent.clientOrderId(), invocation.getArgument(6));
                assertFalse(freeze.get().isDone(), "drain cannot finish before journal acknowledgement");
                // Mock the actual Alpaca transport's nested permit; no HTTP or live broker.
                try (var transport = AlpacaClient.MUTATIONS.enterMutation()) {
                    assertFalse(freeze.get().isDone());
                }
                return null;
            }).when(broker).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
            when(broker.getOrderByClientOrderId(anyString())).thenAnswer(invocation -> {
                assertFalse(freeze.get().isDone());
                return trackedOrder(invocation.getArgument(0), """
                    {"status":"filled","filled_qty":"2","filled_avg_price":"490.00"}
                    """);
            });
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            try {
                client.placeOrder("SPY", 2, "sell", "market", "day", null);
                assertEquals("CONSUMED", db.getBrokerExitIntent("alpaca", "SPY").state());
                verify(broker, times(1)).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
            } finally {
                var awaiting = freeze.get();
                if (awaiting != null) {
                    try (var lease = awaiting.get(6, java.util.concurrent.TimeUnit.SECONDS).orElseThrow()) {
                        assertThrows(BrokerMutationBarrier.MutationFrozen.class, AlpacaClient.MUTATIONS::enterMutation);
                    }
                }
            }
        }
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
                .thenReturn(trackedOrder("atp_sell_excess", """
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
            assertTrue(db.consumeBrokerExitFill("alpaca", "SPY", "atp_sell_excess"));
            assertThrows(IllegalStateException.class, () -> client.getConfirmedSellFillPrice("SPY"));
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
            when(broker.getOrderByClientOrderId(anyString())).thenAnswer(invocation -> trackedOrder(invocation.getArgument(0), """
                {"status":"new","filled_qty":"0"}
                """));
            assertThrows(IllegalStateException.class,
                () -> client.placeOrder("SPY", 2.0, "sell", "market", "day", null));

            when(broker.getOrderByClientOrderId(anyString())).thenAnswer(invocation -> trackedOrder(invocation.getArgument(0), """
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
    void singleCaseVariantPositionDoesNotPermitNewSell(@TempDir Path dir) throws Exception {
        try (var db = new TradeDatabase(dir.resolve("case-position.db").toString())) {
            recordOpenLot(db);
            BrokerClient broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            when(broker.getPositions()).thenReturn(java.util.List.of(
                    new com.trading.api.model.Position("spy", 2, 980, 490, 0)));
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            assertThrows(IllegalStateException.class,
                    () -> client.placeOrderDirect("SPY", 2, "sell", "market", "day", null));
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
            verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "symbol,SPY-other", "symbol,spy", "client_order_id,other", "side,buy", "qty,3", "id,''"
    })
    void wrongOrMissingSellIdentityCannotConsumeOrSupplyFillPrice(String field, String value, @TempDir Path dir)
            throws Exception {
        try (var db = new TradeDatabase(dir.resolve("mismatched-order.db").toString())) {
            recordOpenLot(db);
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "tracked", 2));
            BrokerClient broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            var response = trackedOrder("tracked", """
                    {"status":"filled","filled_qty":"2","filled_avg_price":"490.00"}
                    """).put(field, value);
            when(broker.getOrderByClientOrderId("tracked")).thenReturn(response);
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            assertThrows(IllegalStateException.class,
                    () -> client.placeOrderDirect("SPY", 2, "sell", "market", "day", null));
            assertEquals("SUBMITTING", db.getBrokerExitIntent("alpaca", "SPY").state());
            // Simulate a previously consumed journal to exercise the price
            // helper's independent broker identity check.
            assertTrue(db.consumeBrokerExitFill("alpaca", "SPY", "tracked"));
            assertThrows(IllegalStateException.class, () -> client.getConfirmedSellFillPrice("SPY"));
            verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"canceled,0", "partially_filled,1"})
    void mismatchedTerminalOrPartialEvidenceCannotModifyIntent(String status, String filled, @TempDir Path dir)
            throws Exception {
        Path file = dir.resolve("wrong-execution.db");
        try (var db = new TradeDatabase(file.toString())) {
            recordOpenLot(db);
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "tracked", 2));
            BrokerClient broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            when(broker.getOrderByClientOrderId("tracked")).thenReturn(trackedOrder("wrong", """
                    {"status":"%s","filled_qty":"%s","filled_avg_price":"490.00"}
                    """.formatted(status, filled)));
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            assertThrows(IllegalStateException.class,
                    () -> client.placeOrderDirect("SPY", 2, "sell", "market", "day", null));
            assertEquals("tracked", db.getBrokerExitIntent("alpaca", "SPY").clientOrderId());
            try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file);
                 var stmt = conn.prepareStatement("SELECT observed_fill_qty FROM broker_exit_intents WHERE client_order_id='tracked'");
                 var rows = stmt.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(0.0, rows.getDouble(1));
            }
            verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
        }
    }

    @Test
    void residualCallerCannotConsumeDifferentHistoricalFullFill(@TempDir Path dir) throws Exception {
        try (var db = new TradeDatabase(dir.resolve("historical-fill.db").toString())) {
            recordOpenLot(db);
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "tracked", 2));
            BrokerClient broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            when(broker.getOrderByClientOrderId("tracked")).thenReturn(trackedOrder("tracked", """
                    {"status":"filled","filled_qty":"2","filled_avg_price":"490.00"}
                    """));
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            assertThrows(IllegalStateException.class,
                    () -> client.placeOrderDirect("SPY", 1, "sell", "market", "day", null));
            assertEquals("SUBMITTING", db.getBrokerExitIntent("alpaca", "SPY").state());
            assertThrows(IllegalStateException.class, () -> client.getConfirmedSellFillPrice("SPY"));
            assertDoesNotThrow(() -> client.placeOrderDirect("SPY", 2, "sell", "market", "day", null));
            assertEquals(490.0, client.getConfirmedSellFillPrice("SPY"));
            verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
        }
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
                .thenReturn(trackedOrder("atp_sell_no_price", """
                    {"status":"filled","filled_qty":"2","filled_avg_price":null}
                    """));
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            assertThrows(IllegalStateException.class, () -> client.getConfirmedSellFillPrice("SPY"));
            assertThrows(IllegalStateException.class, () ->
                client.placeOrder("SPY",2.0,"sell","market","day",null));
            assertNotEquals("CONSUMED",db.getBrokerExitIntent("alpaca","SPY").state());
            assertTrue(db.consumeBrokerExitFill("alpaca", "SPY", "atp_sell_no_price"));
            assertThrows(IllegalStateException.class, () -> client.getConfirmedSellFillPrice("SPY"));
        }
    }

    @Test
    void productionExitCannotLeaveAnUnprotectedRestingLimit(@TempDir Path dir) throws Exception {
        try(var db=new TradeDatabase(dir.resolve("market-exit.db").toString())) {
            recordOpenLot(db);
            BrokerClient broker=mock(BrokerClient.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            when(broker.getPositions()).thenReturn(java.util.List.of(
                new com.trading.api.model.Position("SPY",2.0,980.0,490.0,0.0)));
            when(broker.getOrderByClientOrderId(anyString())).thenAnswer(invocation -> trackedOrder(invocation.getArgument(0), """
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
        when(broker.getOrderByClientOrderId(anyString())).thenAnswer(invocation -> trackedOrder(invocation.getArgument(0), """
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
                when(broker.getOrderByClientOrderId(clientOrderId)).thenReturn(trackedOrder(clientOrderId, """
                    {"status":"partially_filled","filled_qty":"1","filled_avg_price":"489.50"}
                    """));
                assertThrows(IllegalStateException.class,
                    () -> restarted.placeOrderDirect("SPY", 1, "sell", "market", "day", null));
            }
            when(broker.getOrderByClientOrderId(clientOrderId)).thenReturn(trackedOrder(clientOrderId, """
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

