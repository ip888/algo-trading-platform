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

    @Test void softwareTargetAmendmentNeverCancelsStopOrReportsFill() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            var orders = setup(db);
            Instant deadline = Instant.now().plusSeconds(60);
            when(broker.amendExitLimitBefore(eq("tp"), anyString(), eq(new BigDecimal("100.00")), eq(deadline)))
                    .thenAnswer(call -> leg("replacement", "limit").put("replaces", "tp")
                            .put("client_order_id", call.<String>getArgument(1)).put("limit_price", "100"));
            assertEquals(ProtectedExitAmendment.ProfitTargetOutcome.AMENDMENT_ACKNOWLEDGED,
                    ProtectedExitAmendment.requestProfitTarget(broker, db, "alpaca", "SPY", 2, orders, deadline, new BigDecimal("100")));
            assertEquals(ProtectedExitAmendment.ProfitTargetOutcome.AMENDMENT_PENDING,
                    ProtectedExitAmendment.requestProfitTarget(broker, db, "alpaca", "SPY", 2, orders, deadline, new BigDecimal("100")));
            verify(broker, times(1)).amendExitLimitBefore(eq("tp"), anyString(), eq(new BigDecimal("100.00")), eq(deadline));
            verify(broker, never()).cancelOrder(anyString());
            assertEquals(1, db.openReconciliationLots("alpaca").size());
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
            when(broker.amendExitLimit(eq("tp"), anyString(), eq(new BigDecimal("100.00"))))
                    .thenAnswer(call -> leg("replacement", "limit").put("replaces", "tp")
                            .put("client_order_id", call.<String>getArgument(1)).put("limit_price", "100"));
            ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders);
            var lot = db.openReconciliationLots("alpaca").getFirst();
            assertEquals("replacement", db.getExitAmendment(lot.id()).replacementId());
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "other", 2));
            verify(broker).amendExitLimit(eq("tp"), anyString(), eq(new BigDecimal("100.00")));
        }
    }

    @Test void lostAcknowledgementSurvivesRestartAndBlocksOtherSales() {
        String path = dir.resolve("test.db").toString();
        ArrayNode orders;
        try (var db = new TradeDatabase(path)) {
            orders = setup(db);
            when(broker.amendExitLimit(anyString(), anyString(), any())).thenThrow(new IllegalStateException("timeout"));
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders));
        }
        try (var db = new TradeDatabase(path)) {
            assertTrue(db.hasPendingExitAmendment("alpaca", "SPY"));
            assertThrows(IllegalStateException.class, () -> ProtectedExitAmendment.request(broker, db, "alpaca", "SPY", 2, orders));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "duplicate", 2));
            verify(broker, times(1)).amendExitLimit(anyString(), anyString(), any());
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
            verify(broker, never()).amendExitLimit(anyString(), anyString(), any());
        }
    }

    private record RecoveryFixture(TradeDatabase.ReconciliationLot lot, ObjectNode old,
                                   ObjectNode stop, ObjectNode replacement) {}

    private RecoveryFixture terminalFixture(TradeDatabase db, boolean acknowledged) {
        setup(db);
        var lot = db.openReconciliationLots("alpaca").getFirst();
        assertTrue(db.claimExitAmendment(new TradeDatabase.ExitAmendment(
                lot.id(), "parent", "tp", "sl", "attempt", null), "alpaca", "SPY", "entry", "100.00"));
        if (acknowledged) db.acknowledgeExitAmendment(lot.id(), "attempt", "replacement");
        db.rememberUrgentExit("alpaca", "SPY", System.currentTimeMillis(), "exit requested");
        var old = leg("tp", "limit").put("status", "replaced").put("replaced_by", "replacement");
        var stop = leg("sl", "stop").put("status", "expired");
        var replacement = leg("replacement", "limit").put("client_order_id", "attempt")
                .put("replaces", "tp").put("limit_price", "100.00").put("status", "expired");
        when(broker.getOrderById("tp")).thenReturn(old);
        when(broker.getOrderById("sl")).thenReturn(stop);
        when(broker.getOrderById("replacement")).thenReturn(replacement);
        when(broker.getOrderByClientOrderId("attempt")).thenReturn(replacement);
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
            verify(broker, never()).amendExitLimit(anyString(), anyString(), any());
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
            verify(broker, never()).amendExitLimit(anyString(), anyString(), any());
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
            when(broker.amendExitLimitBefore(eq("tp"), anyString(), any(), eq(deadline))).thenAnswer(call -> {
                assertTrue(db.hasPendingExitAmendment("alpaca", "SPY"));
                return gateway.amendExitLimitBefore(call.getArgument(0), call.getArgument(1),
                        call.getArgument(2), deadline);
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
                    Clock.fixed(deadline.minusSeconds(1), ZoneOffset.UTC)) {};
            when(delegate.amendExitLimit(anyString(), anyString(), any()))
                    .thenThrow(new IllegalStateException("transport timeout"));
            when(broker.amendExitLimitBefore(eq("tp"), anyString(), any(), eq(deadline))).thenAnswer(call ->
                    gateway.amendExitLimitBefore(call.getArgument(0), call.getArgument(1),
                            call.getArgument(2), deadline));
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


