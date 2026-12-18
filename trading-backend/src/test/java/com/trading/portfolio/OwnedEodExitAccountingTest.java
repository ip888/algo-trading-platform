package com.trading.portfolio;

import com.trading.api.BrokerClient;
import com.trading.api.ResilientBrokerClient;
import com.trading.persistence.TradeDatabase;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OwnedEodExitAccountingTest extends ProfileManagerTestBase {
    @TempDir Path dir;

    private static void record(TradeDatabase db, String entryId) {
        db.recordTradeWithContext("SPY", "buy", "MAIN", "alpaca", Instant.now().minusSeconds(60),
                100, 2, 99, 102, "UNKNOWN", 10, 50, entryId);
    }

    private static BrokerClient broker() {
        return mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    }

    private void filled(BrokerClient broker, Instant fillTime) throws Exception {
        when(broker.getPositions()).thenReturn(List.of(brokerPos("SPY", 2, 100, 100)));
        when(broker.getOrderByClientOrderId(anyString())).thenAnswer(i ->
                MAPPER.createObjectNode().put("id", "filled-order").put("client_order_id", i.<String>getArgument(0))
                        .put("side", "sell").put("symbol", "SPY").put("status", "filled").put("qty", "2")
                        .put("filled_qty", "2").put("filled_avg_price", "101")
                        .put("filled_at", fillTime.toString()));
    }

    @Test void directEodReturnsOneExactFillAndBooksItsTimePriceAndReason() throws Exception {
        var path = dir.resolve("owned-eod.db");
        try (var db = new TradeDatabase(path.toString())) {
            record(db, "original-entry");
            var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            assertNotNull(owner);
            var broker = broker();
            var fillTime = Instant.now().minusSeconds(1);
            filled(broker, fillTime);
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            var execution = client.placeOwnedEodSellBefore("SPY", 2, Instant.now().plusSeconds(60), owner);
            assertEquals(fillTime, execution.filledAt());
            assertEquals(101.0, execution.price());
            assertEquals("CONSUMED", db.getBrokerExitIntent("alpaca", "SPY").state());
            assertTrue(db.closeOwnedEodExit("alpaca", "SPY", execution.clientOrderId(), owner, fillTime, 101));
            assertFalse(db.closeOwnedEodExit("alpaca", "SPY", execution.clientOrderId(), owner, fillTime, 101));
            assertFalse(db.hasOpenTrade("SPY", "alpaca"));
            try (var c = DriverManager.getConnection("jdbc:sqlite:" + path);
                    var q = c.createStatement();
                    var row = q.executeQuery("SELECT status, exit_reason, exit_time, exit_price, pnl FROM trades")) {
                assertTrue(row.next());
                assertEquals("CLOSED", row.getString("status"));
                assertEquals("eod_cleanup", row.getString("exit_reason"));
                assertEquals(fillTime, Instant.parse(row.getString("exit_time")));
                assertEquals(101.0, row.getDouble("exit_price"));
                assertEquals(2.0, row.getDouble("pnl"));
                assertFalse(row.next());
            }
            verify(broker, times(1)).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
            verify(broker, times(1)).getOrderByClientOrderId(execution.clientOrderId());
            verify(broker, never()).cancelOrder(anyString());
        }
    }

    @Test void consumedEodFillCannotCloseReplacementLot() throws Exception {
        try (var db = new TradeDatabase(dir.resolve("eod-replacement.db").toString())) {
            record(db, "original-entry");
            var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            assertNotNull(owner);
            var broker = broker();
            filled(broker, Instant.now().minusSeconds(1));
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            var execution = client.placeOwnedEodSellBefore("SPY", 2, Instant.now().plusSeconds(60), owner);
            db.closeTrade("SPY", Instant.now(), 101, 2, "alpaca", "fixture");
            record(db, "replacement-entry");
            var replacement = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            assertNotNull(replacement);
            assertNotEquals(owner, replacement);
            assertFalse(db.closeOwnedEodExit("alpaca", "SPY", execution.clientOrderId(), owner,
                    execution.filledAt(), execution.price()));
            assertTrue(db.hasOpenUrgentRetryOwner("alpaca", "SPY", replacement));
            verify(broker, times(1)).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
        }
    }

    @Test void caseVariantExitIntentBlocksOwnerClaimConsumeAndBooking() throws Exception {
        var path = dir.resolve("eod-variant.db");
        try (var db = new TradeDatabase(path.toString())) {
            record(db, "original-entry");
            var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            assertNotNull(owner);
            try (var c = DriverManager.getConnection("jdbc:sqlite:" + path);
                    var q = c.createStatement()) {
                q.executeUpdate("INSERT INTO broker_exit_intents(broker,symbol,client_order_id,quantity,state,trade_id)"
                        + " VALUES('ALPACA','spy','conflicting',2,'SUBMITTING'," + owner.lotId() + ")");
                assertFalse(db.hasOpenUrgentRetryOwner("alpaca", "SPY", owner));
                assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "sell", 2, owner));
                q.executeUpdate("DELETE FROM broker_exit_intents WHERE client_order_id='conflicting'");
                assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "sell", 2, owner));
                assertTrue(db.matchesUrgentExitIntent("alpaca", "SPY", "sell", owner));
                q.executeUpdate("INSERT INTO broker_exit_intents(broker,symbol,client_order_id,quantity,state,trade_id)"
                        + " VALUES('ALPACA','spy','conflicting',2,'SUBMITTING'," + owner.lotId() + ")");
                assertFalse(db.matchesUrgentExitIntent("alpaca", "SPY", "sell", owner));
                assertFalse(db.consumeBrokerExitFill("alpaca", "SPY", "sell", owner));
                q.executeUpdate("DELETE FROM broker_exit_intents WHERE client_order_id='conflicting'");
                assertTrue(db.consumeBrokerExitFill("alpaca", "SPY", "sell", owner));
                q.executeUpdate("INSERT INTO broker_exit_intents(broker,symbol,client_order_id,quantity,state,trade_id)"
                        + " VALUES('ALPACA','spy','conflicting',2,'SUBMITTING'," + owner.lotId() + ")");
                assertFalse(db.closeOwnedEodExit("alpaca", "SPY", "sell", owner, Instant.now(), 101));
                q.executeUpdate("DELETE FROM broker_exit_intents WHERE client_order_id='conflicting'");
                assertTrue(db.closeOwnedEodExit("alpaca", "SPY", "sell", owner, Instant.now(), 101));
            }
        }
    }

    @Test void eodDoesNotBypassCircuitBreakerEvenWithFullLotOwnership() throws Exception {
        try (var db = new TradeDatabase(dir.resolve("eod-circuit.db").toString())) {
            record(db, "original-entry");
            var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            assertNotNull(owner);
            var broker = broker();
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            when(broker.getPositions()).thenReturn(List.of(brokerPos("SPY", 2, 100, 100)));
            var field = ResilientBrokerClient.class.getDeclaredField("circuitBreaker");
            field.setAccessible(true);
            ((CircuitBreaker) field.get(client)).transitionToOpenState();
            assertThrows(RuntimeException.class, () ->
                    client.placeOwnedEodSellBefore("SPY", 2, Instant.now().plusSeconds(60), owner));
            verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
            verify(broker, never()).cancelOrder(anyString());
        }
    }
}
