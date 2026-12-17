package com.trading.portfolio;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.trading.api.BrokerClient;
import com.trading.api.ResilientBrokerClient;
import com.trading.api.model.Position;
import com.trading.persistence.TradeDatabase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UrgentRetryOwnershipTest extends ProfileManagerTestBase {
    @TempDir Path dir;

    private static void record(TradeDatabase db, String entryId) {
        db.recordTradeWithContext("SPY", "buy", "MAIN", "alpaca", Instant.now().minusSeconds(60),
                100, 2, 99, 102, "UNKNOWN", 10, 50, entryId);
    }

    private static void replaceLocalLot(TradeDatabase db) {
        db.closeTrade("SPY", Instant.now(), 101, 2, "alpaca", "fixture");
        record(db, "new-entry");
    }

    private ExitEvaluator evaluator(TradeDatabase db, ResilientBrokerClient client, RiskGate gate) {
        return new ExitEvaluator(mainProfile(), "alpaca", null, db, client, null, gate,
                null, null, null, null, null, null, null, 1000, null, null, null, null);
    }

    private static BrokerClient broker() {
        return mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    }

    @Test void symbolOnlyLegacyRetryCannotAuthorizeNewSell() throws Exception {
        try (var db = new TradeDatabase(dir.resolve("legacy-owner.db").toString())) {
            record(db, "new-entry");
            var broker = broker();
            when(broker.getPositions()).thenReturn(List.of(brokerPos("SPY", 2, 100, 100)));
            when(broker.getOpenOrders("SPY")).thenReturn(MAPPER.createArrayNode());
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            var gate = new RiskGate();
            var evaluator = evaluator(db, client, gate);
            evaluator.queueUrgentExit(new RiskGate.UrgentExit("alpaca", "SPY", 2,
                    "legacy retry", System.currentTimeMillis()));
            evaluator.drainUrgentExitQueue("[MAIN]", Instant.now().plusSeconds(60));
            assertNotNull(gate.urgentExitQueue().get("alpaca:SPY"));
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
            assertTrue(evaluator.urgentIncidentBlocksEntries("[MAIN]"));
            verify(broker, never()).cancelOrder(anyString());
            verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
        }
    }

    @Test void outstandingQueueRetainsOriginalOwnerAndRejectsSameSymbolReplacement() throws Exception {
        try (var db = new TradeDatabase(dir.resolve("queue-owner.db").toString())) {
            record(db, "original-entry");
            var original = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            assertNotNull(original);
            var broker = broker();
            when(broker.getPositions()).thenReturn(List.of(brokerPos("SPY", 2, 100, 100)));
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            var gate = new RiskGate();
            var evaluator = evaluator(db, client, gate);
            var first = new RiskGate.UrgentExit("alpaca", "SPY", 2, "original full exit",
                    System.currentTimeMillis(), null, original);
            evaluator.queueUrgentExit(first);
            replaceLocalLot(db);
            var replacement = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            assertNotNull(replacement);
            assertNotEquals(original, replacement);
            evaluator.queueUrgentExit(new RiskGate.UrgentExit("alpaca", "SPY", 2, "new trigger",
                    System.currentTimeMillis(), null, replacement));
            assertSame(first, gate.urgentExitQueue().get("alpaca:SPY"));
            evaluator.drainUrgentExitQueue("[MAIN]", Instant.now().plusSeconds(60));
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
            assertTrue(db.hasOpenUrgentRetryOwner("alpaca", "SPY", replacement));
            assertSame(first, gate.urgentExitQueue().get("alpaca:SPY"));
            verify(broker, never()).cancelOrder(anyString());
            verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
        }
    }

    @Test void deniedOuterAdmissionKeepsRetryWithoutJournalOrBrokerMutation() {
        try (var db = new TradeDatabase(dir.resolve("owned-admission.db").toString())) {
            record(db, "original-entry");
            var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            var client = mock(ResilientBrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            when(client.hasDurableSellSafety()).thenReturn(true);
            when(client.beginMutationScope()).thenThrow(new IllegalStateException("admission denied"));
            var gate = new RiskGate();
            var retry = new RiskGate.UrgentExit("alpaca", "SPY", 2, "urgent retry",
                    System.currentTimeMillis(), null, owner);
            gate.urgentExitQueue().put("alpaca:SPY", retry);
            evaluator(db, client, gate).drainUrgentExitQueue("[MAIN]", Instant.now().plusSeconds(60));
            assertSame(retry, gate.urgentExitQueue().get("alpaca:SPY"));
            assertTrue(db.unresolvedUrgentExits("alpaca").isEmpty());
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
            verify(client, never()).getPositions();
            verify(client, never()).placeOwnedUrgentSellBefore(anyString(), anyDouble(), any(), any());
        }
    }

    @Test void directSellAdmissionCannotClaimReplacementLotBetweenSnapshotAndClaim() throws Exception {
        try (var db = new TradeDatabase(dir.resolve("claim-race.db").toString())) {
            record(db, "original-entry");
            var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            assertNotNull(owner);
            var broker = broker();
            when(broker.getPositions()).thenAnswer(i -> {
                replaceLocalLot(db);
                return List.of(brokerPos("SPY", 2, 100, 100));
            });
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            assertThrows(IllegalStateException.class,
                    () -> client.placeOwnedUrgentSellBefore("SPY", 2, Instant.now().plusSeconds(60), owner));
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
            assertFalse(db.hasOpenUrgentRetryOwner("alpaca", "SPY", owner));
            assertNotNull(db.captureUrgentRetryOwner("alpaca", "SPY", 2));
            verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
        }
    }

    @Test void anotherLotsExistingIntentCannotBeConsumedByStaleRetry() {
        try (var db = new TradeDatabase(dir.resolve("intent-owner.db").toString())) {
            record(db, "original-entry");
            var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            replaceLocalLot(db);
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "replacement-sell", 2));
            var broker = broker();
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            assertThrows(IllegalStateException.class,
                    () -> client.placeOwnedUrgentSellBefore("SPY", 2, Instant.now().plusSeconds(60), owner));
            assertEquals("SUBMITTING", db.getBrokerExitIntent("alpaca", "SPY").state());
            verifyNoInteractions(broker);
        }
    }

    @Test void completeOwnedSellReturnsExactFillAndBooksOnlyOriginalLot() throws Exception {
        try (var db = new TradeDatabase(dir.resolve("owned-fill.db").toString())) {
            record(db, "original-entry");
            var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            var broker = broker();
            when(broker.getPositions()).thenReturn(List.of(brokerPos("SPY", 2, 100, 100)));
            when(broker.getOrderByClientOrderId(anyString())).thenAnswer(i ->
                    MAPPER.createObjectNode().put("id", "filled-order").put("client_order_id", i.<String>getArgument(0))
                            .put("side", "sell").put("symbol", "SPY").put("status", "filled").put("qty", "2")
                            .put("filled_qty", "2").put("filled_avg_price", "101")
                            .put("filled_at", Instant.now().minusSeconds(1).toString()));
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            var fill = client.placeOwnedUrgentSellBefore("SPY", 2, Instant.now().plusSeconds(60), owner);
            assertEquals(101.0, fill.price());
            assertEquals(db.getBrokerExitIntent("alpaca", "SPY").clientOrderId(), fill.clientOrderId());
            assertEquals("CONSUMED", db.getBrokerExitIntent("alpaca", "SPY").state());
            assertTrue(db.closeOwnedUrgentExit("alpaca", "SPY", fill.clientOrderId(), owner, fill.filledAt(), fill.price()));
            assertFalse(db.closeOwnedUrgentExit("alpaca", "SPY", fill.clientOrderId(), owner, fill.filledAt(), fill.price()));
            assertFalse(db.hasOpenTrade("SPY", "alpaca"));
            verify(broker, times(1)).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
        }
    }

    @Test void ownedSellRejectsMalformedIdentityQuantityAndPreEntryFillWithoutConsuming() {
        try (var db = new TradeDatabase(dir.resolve("malformed-owned-fill.db").toString())) {
            record(db, "original-entry");
            var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "old-sell", 2, owner));
            var broker = broker();
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            ObjectNode order = MAPPER.createObjectNode().put("id", "broker-order").put("client_order_id", "old-sell")
                    .put("side", "sell").put("symbol", "SPY").put("status", "filled").put("qty", "2")
                    .put("filled_qty", "2").put("filled_avg_price", "101")
                    .put("filled_at", Instant.now().minusSeconds(1).toString());
            when(broker.getOrderByClientOrderId("old-sell")).thenReturn(order);

            order.remove("id");
            assertThrows(IllegalStateException.class, () ->
                    client.placeOwnedUrgentSellBefore("SPY", 2, Instant.now().plusSeconds(60), owner));
            order.put("id", 123);
            assertThrows(IllegalStateException.class, () ->
                    client.placeOwnedUrgentSellBefore("SPY", 2, Instant.now().plusSeconds(60), owner));
            order.put("id", "broker-order").put("client_order_id", 123);
            assertThrows(IllegalStateException.class, () ->
                    client.placeOwnedUrgentSellBefore("SPY", 2, Instant.now().plusSeconds(60), owner));
            order.put("client_order_id", "old-sell").put("qty", "2.00000001");
            assertThrows(IllegalStateException.class, () ->
                    client.placeOwnedUrgentSellBefore("SPY", 2, Instant.now().plusSeconds(60), owner));
            order.put("qty", "2").put("filled_qty", "1.99999999");
            assertThrows(IllegalStateException.class, () ->
                    client.placeOwnedUrgentSellBefore("SPY", 2, Instant.now().plusSeconds(60), owner));
            order.put("filled_qty", "2").put("filled_at", owner.entryTime().minusNanos(1).toString());
            assertThrows(IllegalStateException.class, () ->
                    client.placeOwnedUrgentSellBefore("SPY", 2, Instant.now().plusSeconds(60), owner));
            assertEquals("SUBMITTING", db.getBrokerExitIntent("alpaca", "SPY").state());
            assertTrue(db.hasOpenTrade("SPY", "alpaca"));
            verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(),
                    anyString(), anyString(), any(), anyString());
        }
    }

    @Test void afterConsumedFillBookingCannotCloseReplacementLot() {
        try (var db = new TradeDatabase(dir.resolve("booking-race.db").toString())) {
            record(db, "original-entry");
            var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "old-sell", 2, owner));
            assertTrue(db.consumeBrokerExitFill("alpaca", "SPY", "old-sell", owner));
            replaceLocalLot(db);
            assertFalse(db.closeOwnedUrgentExit("alpaca", "SPY", "old-sell", owner, Instant.now(), 101));
            assertTrue(db.hasOpenTrade("SPY", "alpaca"));
            assertEquals("new-entry", db.openReconciliationLots("alpaca").getFirst().entryClientId());
        }
    }

    @Test void caseVariantOpenLotMakesUrgentOwnershipAmbiguous() {
        try (var db = new TradeDatabase(dir.resolve("case-variant-owner.db").toString())) {
            record(db, "original-entry");
            var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            assertNotNull(owner);
            db.recordTradeWithContext("spy", "buy", "MAIN", "ALPACA", Instant.now().minusSeconds(20),
                    100, 2, 99, 102, "UNKNOWN", 10, 50, "case-variant");
            assertNull(db.captureUrgentRetryOwner("alpaca", "SPY", 2));
            assertFalse(db.hasOpenUrgentRetryOwner("alpaca", "SPY", owner));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "unsafe", 2, owner));
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
        }
    }

    @Test void malformedTargetCheckpointBlocksDirectClaimEvenWhenFilledQuantityZero() throws Exception {
        Path path = dir.resolve("malformed-checkpoint.db");
        try (var db = new TradeDatabase(path.toString())) {
            record(db, "original-entry");
            var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path);
                 var stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE trades SET observed_take_profit_id='stranded-target'");
                assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "unsafe-1", 2));
                assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "unsafe-2", 2, owner));
                stmt.executeUpdate("UPDATE trades SET observed_take_profit_id=NULL,observed_take_profit_avg_price=101");
                assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "unsafe-3", 2));
                assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "unsafe-4", 2, owner));
            }
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
        }
    }

    private ObjectNode leg(String id, String type) {
        return MAPPER.createObjectNode().put("id", id).put("symbol", "SPY").put("side", "sell")
                .put("type", type).put("status", "new").put("qty", "2").put("filled_qty", "0");
    }

    @Test void protectedOwnedAmendmentKeepsStopAndOriginalLot() {
        try (var db = new TradeDatabase(dir.resolve("protected-owner.db").toString())) {
            record(db, "original-entry");
            var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            var broker = mock(ResilientBrokerClient.class,
                    withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            var parent = MAPPER.createObjectNode().put("id", "parent").put("client_order_id", "original-entry")
                    .put("side", "buy").put("symbol", "SPY").put("order_class", "bracket")
                    .put("status", "filled").put("qty", "2").put("filled_qty", "2");
            var legs = parent.putArray("legs");
            legs.add(leg("tp", "limit").put("limit_price", "102"));
            legs.add(leg("sl", "stop").put("stop_price", "99"));
            when(broker.getOrderByClientOrderId("original-entry")).thenReturn(parent);
            when(broker.getOrderById("parent")).thenReturn(parent);
            when(broker.getPositions()).thenReturn(List.of(new Position("SPY", 2, 200, 100, 0)));
            when(broker.latestExitQuote("SPY")).thenAnswer(i -> {
                var quote = MAPPER.createObjectNode().put("symbol", "SPY");
                quote.putObject("quote").put("bp", "100").put("ap", "100.01")
                        .put("bs", 1).put("as", 1).put("t", Instant.now().toString());
                return quote;
            });
            when(broker.amendExitLimitBefore(eq("tp"), anyString(), any(), any())).thenAnswer(i ->
                    leg("replacement", "limit").put("client_order_id", i.<String>getArgument(1))
                            .put("replaces", "tp").put("limit_price", "100"));
            assertEquals(ProtectedExitAmendment.ProfitTargetOutcome.AMENDMENT_ACKNOWLEDGED,
                    ProtectedExitAmendment.requestOwnedUrgent(broker, db, "alpaca", "SPY", 2,
                            legs.deepCopy(), Instant.now().plusSeconds(60), owner));
            assertTrue(db.hasOpenUrgentRetryOwner("alpaca", "SPY", owner));
            assertEquals("sl", db.getExitAmendment(owner.lotId()).stopId());
            verify(broker, never()).cancelOrder(anyString());
        }
    }

    @Test void protectedAmendmentCasRejectsLotReplacementDuringQuoteRead() {
        try (var db = new TradeDatabase(dir.resolve("amendment-owner-race.db").toString())) {
            record(db, "original-entry");
            var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
            var broker = mock(ResilientBrokerClient.class,
                    withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            var parent = MAPPER.createObjectNode().put("id", "parent").put("client_order_id", "original-entry")
                    .put("side", "buy").put("symbol", "SPY").put("order_class", "bracket")
                    .put("status", "filled").put("qty", "2").put("filled_qty", "2");
            var legs = parent.putArray("legs");
            legs.add(leg("tp", "limit").put("limit_price", "102"));
            legs.add(leg("sl", "stop").put("stop_price", "99"));
            when(broker.getOrderByClientOrderId("original-entry")).thenReturn(parent);
            when(broker.getOrderById("parent")).thenReturn(parent);
            when(broker.getPositions()).thenReturn(List.of(new Position("SPY", 2, 200, 100, 0)));
            when(broker.latestExitQuote("SPY")).thenAnswer(i -> {
                replaceLocalLot(db);
                var quote = MAPPER.createObjectNode().put("symbol", "SPY");
                quote.putObject("quote").put("bp", "100").put("ap", "100.01")
                        .put("bs", 1).put("as", 1).put("t", Instant.now().toString());
                return quote;
            });
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.requestOwnedUrgent(
                    broker, db, "alpaca", "SPY", 2, legs.deepCopy(), Instant.now().plusSeconds(60), owner));
            assertFalse(db.hasPendingExitAmendment("alpaca", "SPY"));
            assertEquals("new-entry", db.openReconciliationLots("alpaca").getFirst().entryClientId());
            verify(broker, never()).amendExitLimitBefore(anyString(), anyString(), any(), any());
            verify(broker, never()).cancelOrder(anyString());
        }
    }
}
