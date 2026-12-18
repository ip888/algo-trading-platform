package com.trading.portfolio;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.trading.api.BrokerClient;
import com.trading.api.ResilientBrokerClient;
import com.trading.api.model.Position;
import com.trading.persistence.TradeDatabase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProtectedExitAmendmentTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ResilientBrokerClient broker = mock(ResilientBrokerClient.class,
            withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    @TempDir Path dir;

    private ObjectNode leg(String id, String type) {
        return json.createObjectNode().put("id", id).put("symbol", "SPY").put("side", "sell")
                .put("type", type).put("status", "new").put("qty", "2").put("filled_qty", "0");
    }

    private ArrayNode setup(TradeDatabase db) {
        db.recordTradeWithContext("SPY", "buy", "MAIN", "alpaca", Instant.now().minusSeconds(30),
                100, 2, 99, 102, "UNKNOWN", 10, 50, "entry");
        var parent = json.createObjectNode().put("id", "parent").put("client_order_id", "entry")
                .put("side", "buy").put("symbol", "SPY").put("order_class", "bracket")
                .put("status", "filled").put("qty", "2").put("filled_qty", "2");
        var legs = parent.putArray("legs");
        legs.add(leg("tp", "limit").put("limit_price", "102"));
        legs.add(leg("sl", "stop").put("stop_price", "99"));
        when(broker.getOrderByClientOrderId("entry")).thenReturn(parent);
        when(broker.getOrderById("parent")).thenReturn(parent);
        when(broker.getPositions()).thenReturn(List.of(new Position("SPY", 2, 200, 100, 0)));
        when(broker.latestExitQuote("SPY")).thenAnswer(ignored -> {
            var quote = json.createObjectNode().put("symbol", "SPY");
            quote.putObject("quote").put("bp", "100").put("ap", "100.01").put("bs", 1).put("as", 1)
                    .put("t", Instant.now().toString());
            return quote;
        });
        return legs.deepCopy();
    }

    @Test void deniedAdmissionMustNotClaimOrPatch() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            when(broker.beginMutationScope()).thenThrow(new IllegalStateException("admission denied"));
            assertThrows(IllegalStateException.class,
                    () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders));
            assertFalse(db.hasPendingExitAmendment("alpaca", "SPY"));
            verify(broker, never()).amendExitLimitBefore(anyString(), anyString(), any(), any());
        }
    }

    @Test void requestHoldsAdmissionThroughPatchAndJournalAcknowledgement() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            var open = new java.util.concurrent.atomic.AtomicBoolean(false);
            var closed = new java.util.concurrent.atomic.AtomicBoolean(false);
            when(broker.beginMutationScope()).thenAnswer(call -> {
                assertTrue(open.compareAndSet(false, true));
                return (ResilientBrokerClient.MutationScope) () -> {
                    assertTrue(open.compareAndSet(true, false));
                    var lot = db.openReconciliationLots("alpaca").getFirst();
                    assertEquals("replacement", db.getExitAmendment(lot.id()).replacementId());
                    closed.set(true);
                };
            });
            when(broker.amendExitLimitBefore(eq("tp"), anyString(), eq(new BigDecimal("100.00")), any(Instant.class)))
                    .thenAnswer(call -> {
                        assertTrue(open.get());
                        assertTrue(db.hasPendingExitAmendment("alpaca", "SPY"));
                        return leg("replacement", "limit").put("replaces", "tp")
                                .put("client_order_id", call.<String>getArgument(1)).put("limit_price", "100");
                    });
            ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders);
            assertTrue(closed.get());
            assertFalse(open.get());
        }
    }

    @Test void deniedAdmissionMustNotClearRecoveryJournal() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            terminalFixture(db, false);
            when(broker.beginMutationScope()).thenThrow(new IllegalStateException("admission denied"));
            assertFalse(ProtectedExitAmendment.recoverTerminalNoFill(broker, db, "alpaca", "SPY", 2));
            assertTrue(db.hasPendingExitAmendment("alpaca", "SPY"));
        }
    }

    @Test void softwareTargetAmendmentNeverCancelsStopOrReportsFill() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            Instant deadline = Instant.now().plusSeconds(60);
            when(broker.amendExitLimitBefore(eq("tp"), anyString(), eq(new BigDecimal("100.00")), any(Instant.class)))
                    .thenAnswer(call -> leg("replacement", "limit").put("replaces", "tp")
                            .put("client_order_id", call.<String>getArgument(1)).put("limit_price", "100"));
            assertEquals(ProtectedExitAmendment.ProfitTargetOutcome.AMENDMENT_ACKNOWLEDGED,
                    ProtectedExitAmendment.requestProfitTarget(broker, db, "alpaca", "SPY", 2, orders, deadline, new BigDecimal("100")));
            assertEquals(ProtectedExitAmendment.ProfitTargetOutcome.AMENDMENT_PENDING,
                    ProtectedExitAmendment.requestProfitTarget(broker, db, "alpaca", "SPY", 2, orders, deadline, new BigDecimal("100")));
            verify(broker, times(1)).amendExitLimitBefore(eq("tp"), anyString(), eq(new BigDecimal("100.00")), any(Instant.class));
            verify(broker, never()).cancelOrder(anyString());
            assertEquals(1, db.openReconciliationLots("alpaca").size());
        }
    }

    @Test void caseVariantDuplicatePositionBlocksBothProfitAndUrgentAmendments() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            when(broker.getPositions()).thenReturn(List.of(
                    new Position("SPY", 2, 200, 100, 0),
                    new Position("spy", 1, 100, 100, 0)));
            Instant deadline = Instant.now().plusSeconds(60);
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.requestProfitTarget(
                    broker, db, "alpaca", "SPY", 2, orders, deadline, new BigDecimal("100")));
            assertThrows(IllegalStateException.class,
                    () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders, deadline));
            assertFalse(db.hasPendingExitAmendment("alpaca", "SPY"));
            verify(broker, never()).amendExitLimitBefore(anyString(), anyString(), any(), any());
            verify(broker, never()).cancelOrder(anyString());
        }
    }

    @Test void differentlyCasedUrgentIncidentAtomicallyBlocksProfitClaim() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            db.rememberUrgentExit("ALPACA", "spy", System.currentTimeMillis(), "urgent");
            assertTrue(db.hasUrgentExitIncidentForSymbol("alpaca", "SPY"));
            assertFalse(db.hasUrgentExitIncidentForSymbol("alpaca", "QQQ"));
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.requestProfitTarget(
                    broker, db, "alpaca", "SPY", 2, orders, Instant.now().plusSeconds(30), new BigDecimal("100")));
            assertFalse(db.hasPendingExitAmendment("alpaca", "SPY"));
            verify(broker, never()).amendExitLimitBefore(anyString(), anyString(), any(), any());
        }
    }

    @Test void softwareTargetNeverCrossesMinimumOrDuplicatesNativeLimit() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            Instant deadline = Instant.now().plusSeconds(60);
            assertEquals(ProtectedExitAmendment.ProfitTargetOutcome.WAITING_FOR_EXECUTABLE_PRICE,
                    ProtectedExitAmendment.requestProfitTarget(broker, db, "alpaca", "SPY", 2, orders, deadline, new BigDecimal("100.01")));
            assertEquals(ProtectedExitAmendment.ProfitTargetOutcome.NATIVE_TARGET_WORKING,
                    ProtectedExitAmendment.requestProfitTarget(broker, db, "alpaca", "SPY", 2, orders, deadline, new BigDecimal("102")));
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.requestProfitTarget(
                    broker, db, "alpaca", "SPY", 2, orders, Instant.now().minusSeconds(5), BigDecimal.ONE));
            assertFalse(db.hasPendingExitAmendment("alpaca", "SPY"));
            verify(broker, never()).amendExitLimitBefore(anyString(), anyString(), any(), any());
        }
    }

    @Test void nativeObservationDistinguishesHigherTargetFromPartialOrUnknown() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            assertEquals(ProtectedExitAmendment.NativeTargetObservation.TARGET_ABOVE_STRATEGY,
                    ProtectedExitAmendment.observeProfitTarget(orders, "SPY", 2, new BigDecimal("100")));
            assertEquals(ProtectedExitAmendment.NativeTargetObservation.TARGET_AT_OR_BELOW_STRATEGY,
                    ProtectedExitAmendment.observeProfitTarget(orders, "SPY", 2, new BigDecimal("102")));
            ((ObjectNode) orders.get(0)).put("status", "partially_filled").put("filled_qty", "1");
            assertEquals(ProtectedExitAmendment.NativeTargetObservation.UNKNOWN_OR_PARTIAL,
                    ProtectedExitAmendment.observeProfitTarget(orders, "SPY", 2, new BigDecimal("102")));
            assertEquals(ProtectedExitAmendment.NativeTargetObservation.UNKNOWN_OR_PARTIAL,
                    ProtectedExitAmendment.observeProfitTarget(null, "SPY", 2, new BigDecimal("102")));
            verify(broker, never()).cancelOrder(anyString());
        }
    }

    @Test void linkedLimitAmendedOnceStopUntouchedAndLotStillOpen() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            when(broker.amendExitLimitBefore(eq("tp"), anyString(), eq(new BigDecimal("100.00")), any(Instant.class)))
                    .thenAnswer(call -> leg("replacement", "limit").put("replaces", "tp")
                            .put("client_order_id", call.<String>getArgument(1)).put("limit_price", "100"));
            ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders);
            var lot = db.openReconciliationLots("alpaca").getFirst();
            assertEquals("replacement", db.getExitAmendment(lot.id()).replacementId());
            assertTrue(db.getExitAmendment(lot.id()).clientId().matches("atp_am_v1_1_[0-9a-f]{32}"));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "other", 2));
            verify(broker).amendExitLimitBefore(eq("tp"), anyString(), eq(new BigDecimal("100.00")), any(Instant.class));
        }
    }

    @Test void lostAcknowledgementSurvivesRestartAndBlocksOtherSales() {
        String path = dir.resolve("test.db").toString();
        ArrayNode orders;
        try (var db = new TradeDatabase(path)) {
            orders = setup(db);
            when(broker.amendExitLimitBefore(anyString(), anyString(), any(), any(Instant.class))).thenThrow(new IllegalStateException("timeout"));
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders));
        }
        try (var db = new TradeDatabase(path)) {
            assertTrue(db.hasPendingExitAmendment("alpaca", "SPY"));
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "duplicate", 2));
            verify(broker, times(1)).amendExitLimitBefore(anyString(), anyString(), any(), any(Instant.class));
        }
    }

    @Test void unrelatedOrNonWorkingLegPreventsAmendment() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            var target = (ObjectNode) orders.get(0);
            target.put("id", "unrelated");
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders));
            target.put("id", "tp").put("status","pending_replace");
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders));
            assertFalse(db.hasPendingExitAmendment("alpaca", "SPY"));
            verify(broker, never()).amendExitLimitBefore(anyString(), anyString(), any(), any(Instant.class));
        }
    }

    private record WorkingAmendment(TradeDatabase.ExitAmendment snapshot, ObjectNode original,
                                    ObjectNode target, ObjectNode stop, ArrayNode orders) {}

    private WorkingAmendment workingAmendment(TradeDatabase db) {
        var orders = setup(db);
        Instant deadline = Instant.now().plusSeconds(60);
        when(broker.amendExitLimitBefore(eq("tp"), anyString(), eq(new BigDecimal("100.00")), any(Instant.class)))
                .thenAnswer(call -> leg("first", "limit").put("replaces", "tp")
                        .put("client_order_id", call.<String>getArgument(1)).put("limit_price", "100.00"));
        assertEquals(ProtectedExitAmendment.ProfitTargetOutcome.AMENDMENT_ACKNOWLEDGED,
                ProtectedExitAmendment.requestProfitTarget(broker, db, "alpaca", "SPY", 2, orders, deadline, new BigDecimal("100")));
        var lot = db.openReconciliationLots("alpaca").getFirst();
        var snapshot = db.getExitAmendment(lot.id());
        var original = leg("tp", "limit").put("status", "replaced").put("replaced_by", "first");
        var target = leg("first", "limit").put("replaces", "tp")
                .put("client_order_id", snapshot.clientId()).put("limit_price", "100.00");
        var stop = leg("sl", "stop").put("stop_price", "99");
        when(broker.getOrderById("tp")).thenReturn(original);
        when(broker.getOrderById("first")).thenReturn(target);
        when(broker.getOrderById("sl")).thenReturn(stop);
        when(broker.getOrderByClientOrderId(snapshot.clientId())).thenReturn(target);
        when(broker.latestExitQuote("SPY")).thenAnswer(ignored -> {
            var quote = json.createObjectNode().put("symbol", "SPY");
            quote.putObject("quote").put("bp", "99.50").put("ap", "99.51")
                    .put("bs", 1).put("as", 1).put("t", Instant.now().toString());
            return quote;
        });
        return new WorkingAmendment(snapshot, original, target, stop, json.createArrayNode().add(target).add(stop));
    }

    @Test void urgentRepriceAdvancesExistingZeroFillClaimAndReconcilesPartialExactlyOnce() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var f = workingAmendment(db);
            var lot = db.openReconciliationLots("alpaca").getFirst();
            db.rememberUrgentExit("alpaca", "SPY", System.currentTimeMillis(), "EOD");
            Instant deadline = Instant.now().plusSeconds(60);
            when(broker.amendExitLimitBefore(eq("first"), anyString(), eq(new BigDecimal("99.50")), any(Instant.class)))
                    .thenAnswer(call -> {
                        assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "parallel", 2));
                        return leg("second", "limit").put("replaces", "first")
                                .put("client_order_id", call.<String>getArgument(1)).put("limit_price", "99.50");
                    });
            assertEquals(ProtectedExitAmendment.ProfitTargetOutcome.AMENDMENT_ACKNOWLEDGED,
                    ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, f.orders(), deadline));
            var current = db.getExitAmendment(lot.id());
            assertEquals("tp", current.rootTakeProfitId());
            assertEquals("first", current.takeProfitId());
            assertEquals("second", current.replacementId());
            assertFalse(db.releaseTerminalNoFillAmendment(f.snapshot(), lot, "alpaca", "SPY"));
            f.target().put("status", "replaced").put("replaced_by", "second");
            var second = leg("second", "limit").put("replaces", "first").put("client_order_id", current.clientId())
                    .put("limit_price", "99.50").put("status", "partially_filled").put("filled_qty", "1")
                    .put("filled_avg_price", "99.75");
            f.stop().put("qty", "1");
            when(broker.getOrderById("second")).thenReturn(second);
            when(broker.getOrderByClientOrderId(current.clientId())).thenReturn(second);
            when(broker.getOpenOrders("SPY")).thenReturn(json.createArrayNode());
            var unverified = FlatExitReconciliation.amendedPartialTakeProfit(broker, lot, 1, current).orElseThrow();
            assertFalse(unverified.stopConfirmed());
            assertEquals(1d, unverified.quantity());
            var partialOpenBook = json.createArrayNode().add(second.deepCopy()).add(f.stop().deepCopy());
            when(broker.getOpenOrders("SPY")).thenReturn(partialOpenBook);
            var evidence = FlatExitReconciliation.amendedPartialTakeProfit(broker, lot, 1, current).orElseThrow();
            assertTrue(evidence.stopConfirmed());
            assertEquals("second", evidence.orderId());
            assertEquals(1d, evidence.quantity());
            assertFalse(db.checkpointAmendedPartialTakeProfit("alpaca", lot, f.snapshot(), "second", 1, 99.75));
            assertTrue(db.checkpointAmendedPartialTakeProfit("alpaca", lot, current, "second", 1, 99.75));
            lot = db.openReconciliationLots("alpaca").getFirst();
            assertEquals(1d, lot.observedTargetQty());
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "residual", 1));
            assertTrue(FlatExitReconciliation.amendedFill(broker, lot, Instant.now(), current).isEmpty());
            Instant terminal = Instant.now().minusMillis(1);
            second.put("status", "canceled").put("canceled_at", terminal.toString());
            when(broker.getOpenOrders("SPY")).thenReturn(json.createArrayNode().add(f.stop().deepCopy()));
            assertTrue(FlatExitReconciliation.amendedPartialTakeProfit(broker, lot, 1, current)
                    .orElseThrow().stopConfirmed());
            when(broker.getOpenOrders("SPY")).thenReturn(json.createArrayNode());
            assertFalse(FlatExitReconciliation.amendedPartialTakeProfit(broker, lot, 1, current)
                    .orElseThrow().stopConfirmed());
            f.stop().put("status", "filled").put("filled_qty", "1").put("filled_avg_price", "99")
                    .put("filled_at", terminal.toString());
            var fill = FlatExitReconciliation.amendedFill(broker, lot, Instant.now(), current).orElseThrow();
            assertEquals(99.375, fill.price());
            assertFalse(db.closeReconciledAmendedLot("alpaca", lot, f.snapshot(), fill.time(), fill.price()));
            assertTrue(db.closeReconciledAmendedLot("alpaca", lot, current, fill.time(), fill.price()));
            assertFalse(db.closeReconciledAmendedLot("alpaca", lot, current, fill.time(), fill.price()));
            assertTrue(db.openReconciliationLots("alpaca").isEmpty());
            verify(broker, never()).cancelOrder(anyString());
        }
    }

    @Test void urgentIncidentPreventsNewProfitClaimAndMutations() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            db.rememberUrgentExit("alpaca", "SPY", System.currentTimeMillis(), "EOD");
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.requestProfitTarget(
                    broker, db, "alpaca", "SPY", 2, orders, Instant.now().plusSeconds(30), new BigDecimal("100")));
            assertFalse(db.hasPendingExitAmendment("alpaca", "SPY"));
            verify(broker, never()).amendExitLimitBefore(anyString(), anyString(), any(), any());
        }
    }

    @Test void previousStopReplacementOrPartialPredecessorPreventsUrgentReprice() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var f = workingAmendment(db);
            f.stop().put("replaces", "older-stop");
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, f.orders()));
            f.stop().remove("replaces");
            f.original().put("filled_qty", "1");
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, f.orders()));
            f.original().put("filled_qty", "0");
            f.target().put("status", "partially_filled").put("filled_qty", "1");
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, f.orders()));
            assertEquals(f.snapshot(), db.getExitAmendment(f.snapshot().lotId()));
            verify(broker, never()).amendExitLimitBefore(eq("first"), anyString(), any(), any(Instant.class));
        }
    }

    @Test void typedPreDelegateDeadlineRestoresPriorClaimWithoutUnlocking() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var f = workingAmendment(db);
            var registry = new SimpleMeterRegistry();
            var delegate = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            Instant deadline = Instant.now().plusSeconds(60);
            var gateway = new ResilientBrokerClient(delegate, registry,
                    Clock.fixed(deadline.plusMillis(1), ZoneOffset.UTC)) {};
            when(broker.amendExitLimitBefore(eq("first"), anyString(), any(), any(Instant.class))).thenAnswer(call -> {
                assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "parallel", 2));
                return gateway.amendExitLimitBefore(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3));
            });
            assertThrows(ResilientBrokerClient.MutationDeadlineElapsed.class, () ->
                    ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, f.orders(), deadline));
            assertEquals(f.snapshot(), db.getExitAmendment(f.snapshot().lotId()));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "parallel", 2));
            verify(delegate, never()).amendExitLimit(anyString(), anyString(), any());
        }
    }

    @Test void unknownRepeatAcknowledgementRetainsExclusiveJournal() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var f = workingAmendment(db);
            Instant deadline = Instant.now().plusSeconds(60);
            when(broker.amendExitLimitBefore(eq("first"), anyString(), any(), any(Instant.class)))
                    .thenThrow(new IllegalStateException("unknown result"));
            assertThrows(IllegalStateException.class, () ->
                    ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, f.orders(), deadline));
            var pending = db.getExitAmendment(f.snapshot().lotId());
            assertEquals("first", pending.takeProfitId());
            assertEquals("tp", pending.rootTakeProfitId());
            assertNull(pending.replacementId());
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "parallel", 2));
            assertThrows(IllegalStateException.class, () ->
                    ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, f.orders(), deadline));
            verify(broker, times(1)).amendExitLimitBefore(eq("first"), anyString(), any(), any(Instant.class));
        }
    }

    @Test void existingReplacedStopCannotBecomeUnreconcilableInitialClaim() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            ((ObjectNode) orders.get(1)).put("replaces", "previous-stop");
            assertThrows(IllegalStateException.class,
                    () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders));
            assertFalse(db.hasPendingExitAmendment("alpaca", "SPY"));
            verify(broker, never()).amendExitLimitBefore(anyString(), anyString(), any(), any(Instant.class));
        }
    }

    private record ReplacedStop(ArrayNode orders, ObjectNode predecessor, ObjectNode current) {}

    private ReplacedStop replacedStop(TradeDatabase db) {
        var orders = setup(db);
        var older = leg("sl", "stop").put("stop_price", "98")
                .put("status", "replaced").put("replaced_by", "raised-stop");
        var raised = leg("raised-stop", "stop").put("stop_price", "99").put("replaces", "sl");
        orders.set(1, raised);
        when(broker.getOrderById("sl")).thenReturn(older);
        when(broker.getOrderById("raised-stop")).thenReturn(raised);
        return new ReplacedStop(orders, older, raised);
    }

    @Test void provenRaisedStopRemainsExactOwnerAcrossTpAmendmentAndPartialFill() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var f = replacedStop(db);
            when(broker.amendExitLimitBefore(eq("tp"), anyString(), eq(new BigDecimal("100.00")), any(Instant.class)))
                    .thenAnswer(call -> leg("replacement", "limit").put("replaces", "tp")
                            .put("client_order_id", call.<String>getArgument(1)).put("limit_price", "100.00"));
            assertEquals(ProtectedExitAmendment.ProfitTargetOutcome.AMENDMENT_ACKNOWLEDGED,
                    ProtectedExitAmendment.requestProfitTarget(broker, db, "alpaca", "SPY", 2, f.orders(),
                            Instant.now().plusSeconds(60), new BigDecimal("100")));
            var lot = db.openReconciliationLots("alpaca").getFirst();
            var amendment = db.getExitAmendment(lot.id());
            assertEquals("raised-stop", amendment.stopId());
            var original = leg("tp", "limit").put("status", "replaced").put("replaced_by", "replacement");
            var target = leg("replacement", "limit").put("replaces", "tp")
                    .put("client_order_id", amendment.clientId()).put("limit_price", "100.00")
                    .put("status", "partially_filled").put("filled_qty", "1").put("filled_avg_price", "100.00");
            when(broker.getOrderById("tp")).thenReturn(original);
            when(broker.getOrderById("replacement")).thenReturn(target);
            when(broker.getOrderByClientOrderId(amendment.clientId())).thenReturn(target);
            f.current().put("qty", "1");
            var partialOpenBook = json.createArrayNode().add(target.deepCopy()).add(f.current().deepCopy());
            when(broker.getOpenOrders("SPY")).thenReturn(partialOpenBook);
            var partial = FlatExitReconciliation.amendedPartialTakeProfit(broker, lot, 1, amendment).orElseThrow();
            assertTrue(partial.stopConfirmed());
            ((ObjectNode)partialOpenBook.get(1)).put("replaces", "unrelated-stop");
            assertFalse(FlatExitReconciliation.amendedPartialTakeProfit(broker, lot, 1, amendment)
                    .orElseThrow().stopConfirmed());
            assertEquals(1d, partial.quantity());
            assertTrue(db.checkpointAmendedPartialTakeProfit("alpaca", lot, amendment,
                    partial.orderId(), partial.quantity(), partial.averagePrice()));
            verify(broker, never()).cancelOrder(anyString());

            // A later stop mutation is never followed silently; the durable
            // stop identity remains frozen even when the broker reports a successor.
            f.current().put("status", "replaced").put("replaced_by", "another-stop");
            final var checkpointed = db.openReconciliationLots("alpaca").getFirst();
            assertThrows(IllegalStateException.class,
                    () -> ProtectedExitAmendment.verifyAmendment(broker, checkpointed, amendment));
            assertEquals("raised-stop", db.getExitAmendment(lot.id()).stopId());
        }
    }

    @Test void unprovenRaisedStopCannotAuthorizeTp() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var f = replacedStop(db);
            Instant deadline = Instant.now().plusSeconds(60);
            f.predecessor().put("filled_qty", "1");
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(
                    broker, db, "alpaca", "SPY", 2, f.orders(), deadline));
            f.predecessor().put("filled_qty", "0").put("replaced_by", "other");
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(
                    broker, db, "alpaca", "SPY", 2, f.orders(), deadline));
            f.predecessor().put("replaced_by", "raised-stop").put("replaces", "raised-stop");
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(
                    broker, db, "alpaca", "SPY", 2, f.orders(), deadline));
            f.predecessor().remove("replaces");
            // A valid-looking standalone stop with no path to the parent is not protection evidence.
            f.current().remove("replaces");
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(
                    broker, db, "alpaca", "SPY", 2, f.orders(), deadline));
            assertFalse(db.hasPendingExitAmendment("alpaca", "SPY"));
            verify(broker, never()).amendExitLimitBefore(anyString(), anyString(), any(), any(Instant.class));
        }
    }

    @Test void nestedCurrentStopStillRequiresProvenBackwardLineage() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var f = replacedStop(db);
            var parent = (ObjectNode) broker.getOrderById("parent");
            ((ArrayNode) parent.path("legs")).set(1, f.current());
            when(broker.getOrderById("sl")).thenReturn(null);
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(
                    broker, db, "alpaca", "SPY", 2, f.orders(), Instant.now().plusSeconds(60)));
            when(broker.getOrderById("sl")).thenReturn(f.predecessor());
            when(broker.amendExitLimitBefore(eq("tp"), anyString(), eq(new BigDecimal("100.00")), any(Instant.class)))
                    .thenAnswer(call -> leg("replacement", "limit").put("replaces", "tp")
                            .put("client_order_id", call.<String>getArgument(1)).put("limit_price", "100.00"));
            assertEquals(ProtectedExitAmendment.ProfitTargetOutcome.AMENDMENT_ACKNOWLEDGED,
                    ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, f.orders(),
                            Instant.now().plusSeconds(60)));
            assertEquals("raised-stop", db.getExitAmendment(db.openReconciliationLots("alpaca").getFirst().id()).stopId());
        }
    }

    private record RecoveryFixture(TradeDatabase.ReconciliationLot lot, ObjectNode old,
                                   ObjectNode stop, ObjectNode replacement) {}

    private RecoveryFixture terminalFixture(TradeDatabase db, boolean acknowledged) {
        return terminalFixture(db, acknowledged, "attempt");
    }

    private static String attemptId(int attempt) {
        return "atp_am_v1_" + attempt + "_0123456789abcdef0123456789abcdef";
    }

    private RecoveryFixture terminalFixture(TradeDatabase db, boolean acknowledged, String clientId) {
        setup(db);
        var lot = db.openReconciliationLots("alpaca").getFirst();
        assertTrue(db.claimExitAmendment(new TradeDatabase.ExitAmendment(
                lot.id(), "parent", "tp", "sl", clientId, null), "alpaca", "SPY", "entry", "100.00"));
        if (acknowledged) db.acknowledgeExitAmendment(lot.id(), clientId, "replacement");
        db.rememberUrgentExit("alpaca", "SPY", System.currentTimeMillis(), "exit requested");
        var old = leg("tp", "limit").put("status", "replaced").put("replaced_by", "replacement");
        var stop = leg("sl", "stop").put("status", "expired");
        var replacement = leg("replacement", "limit").put("client_order_id", clientId)
                .put("replaces", "tp").put("limit_price", "100.00").put("status", "expired");
        when(broker.getOrderById("tp")).thenReturn(old);
        when(broker.getOrderById("sl")).thenReturn(stop);
        when(broker.getOrderById("replacement")).thenReturn(replacement);
        when(broker.getOrderByClientOrderId(clientId)).thenReturn(replacement);
        when(broker.getOpenOrders("SPY")).thenReturn(json.createArrayNode());
        return new RecoveryFixture(lot, old, stop, replacement);
    }

    @Test void terminalNoFillAmendmentCanUnlockHeldFullLotAfterRestart() {
        String path = dir.resolve("test.db").toString();
        try (var db = new TradeDatabase(path)) {
            terminalFixture(db, false); // PATCH acknowledgement lost, exact successor recovered by client id.
        }
        try (var db = new TradeDatabase(path)) {
            assertTrue(ProtectedExitAmendment.recoverTerminalNoFill(broker, db, "alpaca", "SPY", 2));
            assertFalse(db.hasPendingExitAmendment("alpaca", "SPY"));
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "tracked-sell", 2));
            assertEquals(1, db.unresolvedUrgentExits("alpaca").size());
            verify(broker, never()).amendExitLimitBefore(anyString(), anyString(), any(), any(Instant.class));
        }
    }

    @Test void caseMismatchCannotReleaseTerminalNoFillAmendment() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            terminalFixture(db, true);
            when(broker.getPositions()).thenReturn(List.of(new Position("spy", 2, 200, 100, 0)));
            assertFalse(ProtectedExitAmendment.recoverTerminalNoFill(broker, db, "alpaca", "SPY", 2));
            assertTrue(db.hasPendingExitAmendment("alpaca", "SPY"));
        }
    }

    @Test void workingPartialUnknownOrUnlinkedReplacementNeverUnlocks() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var f = terminalFixture(db, true);
            f.replacement().put("status", "new");
            assertFalse(ProtectedExitAmendment.recoverTerminalNoFill(broker, db, "alpaca", "SPY", 2));
            f.replacement().put("status", "canceled").put("filled_qty", "1");
            assertFalse(ProtectedExitAmendment.recoverTerminalNoFill(broker, db, "alpaca", "SPY", 2));
            f.replacement().put("filled_qty", "0").put("replaces", "other");
            assertFalse(ProtectedExitAmendment.recoverTerminalNoFill(broker, db, "alpaca", "SPY", 2));
            f.replacement().put("replaces", "tp");
            when(broker.getOrderByClientOrderId("attempt")).thenReturn(null);
            assertFalse(ProtectedExitAmendment.recoverTerminalNoFill(broker, db, "alpaca", "SPY", 2));
            assertTrue(db.hasPendingExitAmendment("alpaca", "SPY"));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "duplicate", 2));
        }
    }

    @Test void noRecoveryWhileStopWorkingOrInventoryChanges() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var f = terminalFixture(db, true);
            f.stop().put("status", "new");
            assertFalse(ProtectedExitAmendment.recoverTerminalNoFill(broker, db, "alpaca", "SPY", 2));
            f.stop().put("status", "expired");
            when(broker.getOpenOrders("SPY")).thenReturn(json.createArrayNode(), json.createArrayNode().add(f.stop()));
            assertFalse(ProtectedExitAmendment.recoverTerminalNoFill(broker, db, "alpaca", "SPY", 2));
            when(broker.getOpenOrders("SPY")).thenReturn(json.createArrayNode());
            when(broker.getPositions()).thenReturn(List.of(new Position("SPY", 2, 200, 100, 0)),
                    List.of(new Position("SPY", 1, 100, 100, 0)));
            assertFalse(ProtectedExitAmendment.recoverTerminalNoFill(broker, db, "alpaca", "SPY", 2));
            assertTrue(db.hasPendingExitAmendment("alpaca", "SPY"));
        }
    }

    @Test void rejectedPatchRequiresOriginalTargetAlsoTerminalAndNoRecordedSuccessor() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var f = terminalFixture(db, false);
            f.old().remove("replaced_by");
            f.old().put("status", "new");
            f.replacement().put("status", "rejected");
            assertFalse(ProtectedExitAmendment.recoverTerminalNoFill(broker, db, "alpaca", "SPY", 2));
            f.old().put("status", "expired");
            assertTrue(ProtectedExitAmendment.recoverTerminalNoFill(broker, db, "alpaca", "SPY", 2));
        }
    }

    @Test void provenRejectedAttemptCanRetrySameWorkingPredecessorOnlyWithUrgentIncident() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var f = terminalFixture(db, false, attemptId(1));
            f.old().remove("replaced_by");
            f.old().put("status", "new").put("limit_price", "102");
            f.stop().put("status", "new").put("stop_price", "99");
            f.replacement().put("status", "rejected");
            var orders = json.createArrayNode().add(f.old()).add(f.stop());
            when(broker.getOpenOrders("SPY")).thenReturn(orders);
            var previous = db.getExitAmendment(f.lot().id());
            when(broker.getOrderByClientOrderId(previous.clientId())).thenReturn(null);
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(
                    broker, db, "alpaca", "SPY", 2, orders, Instant.now().plusSeconds(60)));
            assertEquals(previous, db.getExitAmendment(f.lot().id()));
            when(broker.getOrderByClientOrderId(previous.clientId())).thenReturn(f.replacement());
            assertEquals(ProtectedExitAmendment.ProfitTargetOutcome.AMENDMENT_PENDING,
                    ProtectedExitAmendment.requestProfitTarget(broker, db, "alpaca", "SPY", 2,
                            orders, Instant.now().plusSeconds(60), new BigDecimal("100")));
            when(broker.amendExitLimitBefore(eq("tp"), anyString(), eq(new BigDecimal("100.00")), any(Instant.class)))
                    .thenAnswer(call -> {
                        var pending = db.getExitAmendment(f.lot().id());
                        assertNotEquals(previous.clientId(), pending.clientId());
                        assertEquals(previous.takeProfitId(), pending.takeProfitId());
                        assertEquals(previous.stopId(), pending.stopId());
                        assertNull(pending.replacementId());
                        assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "parallel", 2));
                        return leg("second", "limit").put("replaces", "tp")
                                .put("client_order_id", call.<String>getArgument(1)).put("limit_price", "100.00");
                    });
            assertEquals(ProtectedExitAmendment.ProfitTargetOutcome.AMENDMENT_ACKNOWLEDGED,
                    ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders, Instant.now().plusSeconds(60)));
            var current = db.getExitAmendment(f.lot().id());
            assertEquals("second", current.replacementId());
            assertTrue(current.clientId().matches("atp_am_v1_2_[0-9a-f]{32}"));
            assertEquals("tp", current.rootTakeProfitId());
            assertEquals("sl", current.stopId());
            assertEquals(1, db.unresolvedUrgentExits("alpaca").size());
            verify(broker, times(1)).amendExitLimitBefore(anyString(), anyString(), any(), any(Instant.class));
            verify(broker, never()).cancelOrder(anyString());
        }
    }

    @Test void knownPreDispatchAbortRestoresExactlyRejectedClaim() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var f = terminalFixture(db, false, attemptId(1));
            f.old().remove("replaced_by");
            f.old().put("status", "new").put("limit_price", "102");
            f.stop().put("status", "new").put("stop_price", "99");
            f.replacement().put("status", "rejected");
            var orders = json.createArrayNode().add(f.old()).add(f.stop());
            var previous = db.getExitAmendment(f.lot().id());
            var delegate = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            Instant deadline = Instant.now().plusSeconds(60);
            var gateway = new ResilientBrokerClient(delegate, new SimpleMeterRegistry(),
                    Clock.fixed(deadline.plusMillis(1), ZoneOffset.UTC)) {};
            when(broker.amendExitLimitBefore(eq("tp"), anyString(), any(), any(Instant.class))).thenAnswer(call -> {
                assertNotEquals(previous.clientId(), db.getExitAmendment(f.lot().id()).clientId());
                assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "parallel", 2));
                return gateway.amendExitLimitBefore(call.getArgument(0), call.getArgument(1),
                        call.getArgument(2), call.getArgument(3));
            });
            assertThrows(ResilientBrokerClient.MutationDeadlineElapsed.class,
                    () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders, deadline));
            assertEquals(previous, db.getExitAmendment(f.lot().id()));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "parallel", 2));
            assertEquals(1, db.unresolvedUrgentExits("alpaca").size());
            verify(delegate, never()).amendExitLimit(anyString(), anyString(), any());
        }
    }

    @Test void exhaustedRejectedAttemptBudgetSurvivesRestartAndPreservesProtection() {
        String path = dir.resolve("test.db").toString();
        ArrayNode orders;
        TradeDatabase.ExitAmendment lastAttempt;
        try (var db = new TradeDatabase(path)) {
            var f = terminalFixture(db, false, attemptId(14));
            f.old().remove("replaced_by");
            f.old().put("status", "new").put("limit_price", "102");
            f.stop().put("status", "new").put("stop_price", "99");
            f.replacement().put("status", "rejected");
            orders = json.createArrayNode().add(f.old()).add(f.stop());
            when(broker.getOpenOrders("SPY")).thenReturn(orders);
            when(broker.amendExitLimitBefore(eq("tp"), anyString(), eq(new BigDecimal("100.00")), any(Instant.class)))
                    .thenAnswer(call -> leg("last-rejection", "limit").put("replaces", "tp")
                            .put("client_order_id", call.<String>getArgument(1)).put("limit_price", "100.00")
                            .put("status", "rejected"));
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(
                    broker, db, "alpaca", "SPY", 2, orders, Instant.now().plusSeconds(60)));
            // The rejected PATCH has consumed the final slot, although its
            // predecessor is unchanged and the broker lineage has not grown.
            lastAttempt = db.getExitAmendment(f.lot().id());
            assertTrue(lastAttempt.clientId().matches("atp_am_v1_15_[0-9a-f]{32}"));
            assertNull(lastAttempt.replacementId());
            var rejection = leg("last-rejection", "limit").put("replaces", "tp")
                    .put("client_order_id", lastAttempt.clientId()).put("limit_price", "100.00")
                    .put("status", "rejected");
            when(broker.getOrderById("last-rejection")).thenReturn(rejection);
            when(broker.getOrderByClientOrderId(lastAttempt.clientId())).thenReturn(rejection);
        }
        try (var db = new TradeDatabase(path)) {
            assertEquals(lastAttempt, db.getExitAmendment(lastAttempt.lotId()));
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(
                    broker, db, "alpaca", "SPY", 2, orders, Instant.now().plusSeconds(60)),
                    "No further PATCH may leave this process after restart at the bound");
            assertEquals(lastAttempt, db.getExitAmendment(lastAttempt.lotId()));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "duplicate", 2));
            assertEquals(1, db.unresolvedUrgentExits("alpaca").size());
            assertFalse(ProtectedExitAmendment.recoverTerminalNoFill(broker, db, "alpaca", "SPY", 2));
        }
        verify(broker, times(1)).amendExitLimitBefore(anyString(), anyString(), any(), any(Instant.class));
        verify(broker, never()).cancelOrder(anyString());
    }

    @Test void unknownLegacyAttemptCountNeverAuthorizesNewPatchButCanReconcile() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var f = terminalFixture(db, false);
            f.old().remove("replaced_by");
            f.old().put("status", "new").put("limit_price", "102");
            f.stop().put("status", "new").put("stop_price", "99");
            f.replacement().put("status", "rejected");
            var orders = json.createArrayNode().add(f.old()).add(f.stop());
            var previous = db.getExitAmendment(f.lot().id());
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(
                    broker, db, "alpaca", "SPY", 2, orders, Instant.now().plusSeconds(60)));
            assertEquals(previous, db.getExitAmendment(f.lot().id()));
            verify(broker, never()).amendExitLimitBefore(anyString(), anyString(), any(), any(Instant.class));
            verify(broker, never()).cancelOrder(anyString());
            f.old().put("status", "expired");
            f.stop().put("status", "expired");
            assertTrue(ProtectedExitAmendment.recoverTerminalNoFill(broker, db, "alpaca", "SPY", 2));
            assertFalse(db.hasPendingExitAmendment("alpaca", "SPY"));
            assertEquals(1, db.unresolvedUrgentExits("alpaca").size());
        }
    }

    @Test void staleJournalSnapshotCannotReleaseAcknowledgedReplacement() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var f = terminalFixture(db, false);
            var snapshot = db.getExitAmendment(f.lot().id());
            db.acknowledgeExitAmendment(f.lot().id(), "attempt", "replacement");
            assertFalse(db.releaseTerminalNoFillAmendment(snapshot, f.lot(), "alpaca", "SPY"));
            assertTrue(db.hasPendingExitAmendment("alpaca", "SPY"));
        }
    }

    @Test void elapsedEodDeadlineNeverClaimsOrAmends() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(
                    broker, db, "alpaca", "SPY", 2, orders, Instant.now().minusSeconds(1)));
            assertFalse(db.hasPendingExitAmendment("alpaca", "SPY"));
            verify(broker, never()).amendExitLimitBefore(anyString(), anyString(), any(), any(Instant.class));
        }
    }

    @Test void localDeadlineAfterDurableClaimRemovesOnlyUnsubmittedAmendment() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var registry = new SimpleMeterRegistry();
            var orders = setup(db);
            db.rememberUrgentExit("alpaca", "SPY", System.currentTimeMillis(), "deadline");
            var delegate = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            Instant deadline = Instant.now().plusSeconds(60);
            // Deterministic deadline lapse at the real mutation gateway; no sleeping
            // or direct broker call. The request's earlier time check still passes.
            var gateway = new ResilientBrokerClient(delegate, registry,
                    Clock.fixed(deadline.plusMillis(1), ZoneOffset.UTC)) {};
            when(broker.amendExitLimitBefore(eq("tp"), anyString(), any(), any(Instant.class))).thenAnswer(call -> {
                assertTrue(db.hasPendingExitAmendment("alpaca", "SPY"));
                return gateway.amendExitLimitBefore(call.getArgument(0), call.getArgument(1),
                        call.getArgument(2), call.getArgument(3));
            });
            assertThrows(ResilientBrokerClient.MutationDeadlineElapsed.class,
                    () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders, deadline));
            assertFalse(db.hasPendingExitAmendment("alpaca", "SPY"));
            assertEquals(1, db.unresolvedUrgentExits("alpaca").size());
            verify(delegate, never()).amendExitLimit(anyString(), anyString(), any());
        }
    }

    @Test void ambiguousTransportTimeoutAfterClaimDoesNotReleaseAmendment() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var registry = new SimpleMeterRegistry();
            var orders = setup(db);
            db.rememberUrgentExit("alpaca", "SPY", System.currentTimeMillis(), "deadline");
            var delegate = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
            Instant deadline = Instant.now().plusSeconds(60);
            var gateway = new ResilientBrokerClient(delegate, registry,
                    Clock.fixed(Instant.now(), ZoneOffset.UTC)) {};
            when(delegate.amendExitLimit(anyString(), anyString(), any()))
                    .thenThrow(new IllegalStateException("transport timeout"));
            when(broker.amendExitLimitBefore(eq("tp"), anyString(), any(), any(Instant.class))).thenAnswer(call ->
                    gateway.amendExitLimitBefore(call.getArgument(0), call.getArgument(1),
                            call.getArgument(2), call.getArgument(3)));
            var error = assertThrows(IllegalStateException.class,
                    () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders, deadline));
            assertFalse(error instanceof ResilientBrokerClient.MutationDeadlineElapsed);
            assertTrue(db.hasPendingExitAmendment("alpaca", "SPY"));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "duplicate", 2));
            assertEquals(1, db.unresolvedUrgentExits("alpaca").size());
            verify(delegate, times(1)).amendExitLimit(anyString(), anyString(), any());
        }
    }

    @Test void localUnsubmittedSellReleaseRequiresExactIdSubmittingAndNoFill() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            setup(db);
            db.rememberUrgentExit("alpaca", "SPY", System.currentTimeMillis(), "deadline");
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "first", 2));
            assertFalse(db.releaseLocallyUnsubmittedBrokerExitIntent("alpaca", "SPY", "other"));
            assertTrue(db.releaseLocallyUnsubmittedBrokerExitIntent("alpaca", "SPY", "first"));
            assertFalse(db.releaseLocallyUnsubmittedBrokerExitIntent("alpaca", "SPY", "first"));
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "second", 2));
            db.checkpointPartialSell("alpaca", "SPY", "second", 1, 100);
            assertFalse(db.releaseLocallyUnsubmittedBrokerExitIntent("alpaca", "SPY", "second"));
            assertTrue(db.consumeBrokerExitFill("alpaca", "SPY", "second"));
            assertFalse(db.releaseLocallyUnsubmittedBrokerExitIntent("alpaca", "SPY", "second"));
            assertEquals(1, db.unresolvedUrgentExits("alpaca").size());
        }
    }

    @Test void latestScanDetailUsesSessionBoundsPrimaryProfileAndNewestTie() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            Instant from = Instant.parse("2026-12-16T14:30:00Z");
            Instant same = from.plusSeconds(60);
            Instant until = from.plusSeconds(120);
            for (var entry : List.of(
                    new TradeDatabase.ScanDetail(from.minusSeconds(1), 0, 0, 0, "TOO_OLD", "{}"),
                    new TradeDatabase.ScanDetail(from, 0, 0, 0, "FIRST", "{}"),
                    new TradeDatabase.ScanDetail(same, 0, 0, 0, "TIE_OLD", "{}"),
                    new TradeDatabase.ScanDetail(same, 0, 0, 0, "TIE_NEW", "{}"),
                    new TradeDatabase.ScanDetail(until, 0, 0, 0, "TOO_NEW", "{}"))) {
                db.recordEvaluationCycle("Alpaca", "ALPACA", entry.end(), true, 0, 0, 0, 0, 0, entry);
            }
            var other = new TradeDatabase.ScanDetail(until.minusSeconds(1), 0, 0, 0, "OTHER", "{}");
            db.recordEvaluationCycle("alpaca", "experimental", other.end(), true, 0, 0, 0, 0, 0, other);
            db.recordEvaluationCycle("other", "other", other.end(), true, 0, 0, 0, 0, 0, other);
            assertEquals("TIE_NEW", db.latestScanDetail("alpaca", from, until).orElseThrow().outcome());
            assertTrue(db.latestScanDetail("alpaca", until.plusSeconds(1), until.plusSeconds(2)).isEmpty());
        }
    }

    @Test void eodRequiresAcknowledgedEntryToBeLinkedToClosedLot() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            assertFalse(db.hasUnresolvedBrokerIntents("alpaca"));
            assertTrue(db.claimBrokerEntryIntent("alpaca", "SPY", "entry", 2, 99, 102));
            assertTrue(db.hasUnresolvedBrokerIntents("alpaca"));
            db.updateBrokerEntryIntent("alpaca", "SPY", "entry", "ACKNOWLEDGED");
            assertTrue(db.hasUnresolvedBrokerIntents("alpaca"));
            setup(db);
            assertTrue(db.hasUnresolvedBrokerIntents("alpaca"));
            var lot = db.openReconciliationLots("alpaca").getFirst();
            assertTrue(db.closeReconciledLot("alpaca", lot, Instant.now(), 100));
            assertFalse(db.hasUnresolvedBrokerIntents("alpaca"));
            db.rememberUrgentExit("alpaca", "SPY", System.currentTimeMillis(), "incomplete verification");
            assertTrue(db.hasUnresolvedBrokerIntents("alpaca"));
        }
    }
}
