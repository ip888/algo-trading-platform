package com.trading.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.trading.api.BrokerClient;
import com.trading.api.ResilientBrokerClient;
import com.trading.persistence.TradeDatabase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UrgentExitRestartSafetyTest extends ProfileManagerTestBase {

    @Test void queuedFailureIsDurableBeforeFirstDrainWithoutAuthorizingRestartSell(@TempDir Path directory) throws Exception {
        var broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        String path = directory.resolve("before-drain.db").toString();
        var failed = new RiskGate.UrgentExit("alpaca", "SPY", 2, "fresh urgent exit", System.currentTimeMillis());
        try (var db = new TradeDatabase(path)) {
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            var gate = new RiskGate();
            var evaluator = new ExitEvaluator(mainProfile(), "alpaca", null, db, client, null, gate,
                    null, null, null, null, null, null, null, 1000, null, null, null, null);
            evaluator.queueUrgentExit(failed);
            assertEquals(failed, gate.urgentExitQueue().get("alpaca:SPY"));
            assertEquals(List.of("SPY"), db.unresolvedUrgentExits("alpaca").stream()
                    .map(TradeDatabase.UrgentExitIncident::symbol).toList());
            assertFalse(db.claimBrokerEntryIntent("alpaca", "QQQ", "new-buy", 1, 99, 101));
            // Process loss now, before the in-memory queue has ever been drained.
        }
        try (var db = new TradeDatabase(path)) {
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            var gate = new RiskGate();
            var evaluator = new ExitEvaluator(mainProfile(), "alpaca", null, db, client, null, gate,
                    null, null, null, null, null, null, null, 1000, null, null, null, null);
            evaluator.reportOutstandingUrgentExits("[MAIN]");
            assertEquals(List.of("SPY"), db.unresolvedUrgentExits("alpaca").stream()
                    .map(TradeDatabase.UrgentExitIncident::symbol).toList());
            assertTrue(gate.urgentExitQueue().isEmpty(), "A durable incident is visibility, not restart SELL authorization");
        }
        verifyNoInteractions(broker);
    }

    @Test void failedUrgentJournalWriteRetainsRetryAndBlocksEntriesEvenThoughReadsWork(@TempDir Path directory) throws Exception {
        var broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        String path = directory.resolve("cannot-journal.db").toString();
        try (var db = new TradeDatabase(path)) {
            try (var other = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path);
                 var stmt = other.createStatement()) {
                stmt.execute("""
                        CREATE TRIGGER reject_urgent_journal BEFORE INSERT ON urgent_exit_incidents
                        BEGIN SELECT RAISE(ABORT, 'simulated journal failure'); END
                        """);
            }
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            var gate = new RiskGate();
            var evaluator = new ExitEvaluator(mainProfile(), "alpaca", null, db, client, null, gate,
                    null, null, null, null, null, null, null, 1000, null, null, null, null);
            var failed = new RiskGate.UrgentExit("alpaca", "SPY", 2, "failed urgent exit", System.currentTimeMillis());
            assertThrows(IllegalStateException.class, () -> evaluator.queueUrgentExit(failed));
            assertEquals(failed, gate.urgentExitQueue().get("alpaca:SPY"));
            assertTrue(db.unresolvedUrgentExits("alpaca").isEmpty(), "Journal read succeeds despite rejected write");
            assertTrue(evaluator.urgentIncidentBlocksEntries("[MAIN]"));
            assertEquals("URGENT_STATE_UNKNOWN", evaluator.urgentIncidentReason());
        }
        verifyNoInteractions(broker);
    }

    @Test void nonDurableMockQueueRemainsInMemory(@TempDir Path directory) throws Exception {
        var broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        try (var db = new TradeDatabase(directory.resolve("simulation-queue.db").toString())) {
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            var gate = new RiskGate();
            var evaluator = new ExitEvaluator(mainProfile(), "alpaca", null, db, client, null, gate,
                    null, null, null, null, null, null, null, 1000, null, null, null, null);
            var failed = new RiskGate.UrgentExit("alpaca", "SPY", 2, "failed urgent exit", System.currentTimeMillis());
            evaluator.queueUrgentExit(failed);
            assertEquals(failed, gate.urgentExitQueue().get("alpaca:SPY"));
            assertTrue(db.unresolvedUrgentExits("alpaca").isEmpty());
            assertFalse(evaluator.urgentIncidentBlocksEntries("[MAIN]"));
        }
        verifyNoInteractions(broker);
    }
    @Test void brokerFlatDoesNotResolveUrgentIncidentWithUnreconciledLocalLot(@TempDir Path directory) throws Exception {
        var broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(broker.getPositions()).thenReturn(List.of());
        when(broker.getOpenOrders("SPY")).thenReturn(MAPPER.createArrayNode());
        try (var db = new TradeDatabase(directory.resolve("local-open.db").toString())) {
            db.recordTrade("SPY", "buy", "MAIN", "alpaca", java.time.Instant.parse("2026-12-04T16:00:00Z"),
                    100, 2, 99, 102);
            db.rememberUrgentExit("alpaca", "SPY", System.currentTimeMillis(), "urgent full exit");
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            var evaluator = new ExitEvaluator(mainProfile(), "alpaca", null, db, client, null, new RiskGate(),
                    null, null, null, null, null, null, null, 1000, null, null, null, null);
            assertTrue(evaluator.urgentIncidentBlocksEntries("[MAIN]"));
            assertEquals(1, db.unresolvedUrgentExits("alpaca").size());
            assertEquals("URGENT_LOCAL_HISTORY_UNRESOLVED", evaluator.urgentIncidentReason());
            assertTrue(db.hasOpenTrade("SPY", "alpaca"), "The gate must not close or archive the lot");
            assertFalse(db.claimBrokerEntryIntent("alpaca", "QQQ", "new-buy", 1, 99, 101));
        }
        verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(), anyString(), anyString(), any(), anyString());
    }

    @Test void urgentResolutionCasRequiresKnownTerminalLocalHistory(@TempDir Path directory) throws Exception {
        String path = directory.resolve("local-history.db").toString();
        try (var db = new TradeDatabase(path)) {
            db.recordTrade("SPY", "buy", "MAIN", "alpaca", java.time.Instant.parse("2026-12-04T16:00:00Z"),
                    100, 2, 99, 102);
            db.rememberUrgentExit("alpaca", "SPY", java.time.Instant.parse("2026-12-17T16:00:00Z").toEpochMilli(), "urgent full exit");
            var incident = db.unresolvedUrgentExits("alpaca").getFirst();
            assertFalse(db.resolveUrgentExit(incident));
            try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path);
                 var stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE trades SET status='UNKNOWN' WHERE symbol='SPY'");
                assertFalse(db.resolveUrgentExit(incident));
                stmt.executeUpdate("UPDATE trades SET status='CANCELLED',exit_time='invalid' WHERE symbol='SPY'");
                assertFalse(db.resolveUrgentExit(incident));
                stmt.executeUpdate("UPDATE trades SET exit_time='2026-12-16T16:00:00' WHERE symbol='SPY'");
                assertFalse(db.resolveUrgentExit(incident), "Timezone-less cancellation is not proven historical");
                stmt.executeUpdate("UPDATE trades SET exit_time='2026-12-17T16:01:00Z' WHERE symbol='SPY'");
                assertFalse(db.resolveUrgentExit(incident), "Cancellation after trigger is not historical evidence");
                stmt.executeUpdate("UPDATE trades SET exit_time='2026-12-16T16:00:00Z',entry_client_order_id='older-buy' WHERE symbol='SPY'");
                assertFalse(db.resolveUrgentExit(incident), "Cancellation linked to broker entry needs reconciliation");
                stmt.executeUpdate("UPDATE trades SET entry_client_order_id=NULL WHERE symbol='SPY'");
                assertTrue(db.resolveUrgentExit(incident), "Only a valid older, unlinked, non-executed audit row is ignored");
            }
            assertTrue(db.unresolvedUrgentExits("alpaca").isEmpty());
        }
    }

    @Test void unknownOrExpiredUrgentDeadlineDoesNotSubmitOrClearQueue(@TempDir Path directory) throws Exception {
        var broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        try (var db = new TradeDatabase(directory.resolve("deadline.db").toString())) {
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            var gate = new RiskGate();
            gate.urgentExitQueue().put("alpaca:SPY", new RiskGate.UrgentExit("alpaca", "SPY", 2,
                    "urgent full exit", System.currentTimeMillis()));
            var evaluator = new ExitEvaluator(mainProfile(), "alpaca", null, db, client, null, gate,
                    null, null, null, null, null, null, null, 1000, null, null, null, null);
            evaluator.drainUrgentExitQueue("[MAIN]", null);
            evaluator.drainUrgentExitQueue("[MAIN]", java.time.Instant.now().minusSeconds(1));
            assertNotNull(gate.urgentExitQueue().get("alpaca:SPY"));
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
            verifyNoInteractions(broker);
        }
    }

    @Test void urgentRetryMustNotStrandLongAcrossRestart(@TempDir Path directory) throws Exception {
        var broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        var stopWorking = new AtomicBoolean(true);
        JsonNode stop = MAPPER.readTree("""
            [{"id":"stop-1","symbol":"SPY","side":"sell","qty":"2","filled_qty":"0",
              "type":"stop","status":"new","stop_price":"99"}]
            """);
        when(broker.getPositions()).thenReturn(List.of(brokerPos("SPY", 2, 100, 100)));
        when(broker.getOpenOrders("SPY")).thenAnswer(i -> stopWorking.get() ? stop : MAPPER.createArrayNode());
        doAnswer(i -> { stopWorking.set(false); return null; }).when(broker).cancelOrder("stop-1");
        when(broker.getOrderById("stop-1")).thenReturn(MAPPER.readTree("""
            {"id":"stop-1","status":"canceled","filled_qty":"0"}
            """));
        // The POST never reached the broker. From the caller's perspective this
        // timeout is indistinguishable from an accepted order with a lost response.
        doThrow(new IllegalStateException("transport timeout"))
            .when(broker).placeOrderTracked(eq("SPY"), eq(2d), eq("sell"), eq("market"), eq("day"), isNull(), anyString());
        when(broker.getOrderByClientOrderId(anyString())).thenReturn(MAPPER.createObjectNode());
        doAnswer(i -> { stopWorking.set(true); return null; }).when(broker).placeNativeStopOrder(eq("SPY"), eq(2d), anyDouble());

        String dbPath = directory.resolve("restart.db").toString();
        for (int process = 0; process < 2; process++) {
            try (var db = new TradeDatabase(dbPath)) {
                var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
                client.enableDurableSellSafety(db, "alpaca");
                var gate = new RiskGate();
                // Queue again explicitly to exercise even the best case after process loss.
                gate.urgentExitQueue().put("alpaca:SPY", new RiskGate.UrgentExit("alpaca", "SPY", 2,
                        "urgent full exit", System.currentTimeMillis()));
                var evaluator = new ExitEvaluator(mainProfile(), "alpaca", null, db, client, null, gate,
                        null, null, null, null, null, null, null, 1000, null, null, null, null);
                evaluator.drainUrgentExitQueue("[MAIN]", java.time.Instant.now().plusSeconds(60));
                assertEquals(List.of("SPY"), db.unresolvedUrgentExits("alpaca").stream().map(TradeDatabase.UrgentExitIncident::symbol).toList());
                assertNotNull(gate.urgentExitQueue().get("alpaca:SPY"));
                assertTrue(evaluator.urgentIncidentBlocksEntries("[MAIN]"));
                assertEquals("URGENT_ORDERS_UNRESOLVED", evaluator.urgentIncidentReason());
                if (process == 1) {
                    when(broker.getPositions()).thenReturn(List.of());
                    when(broker.getOpenOrders("SPY")).thenReturn(MAPPER.createArrayNode());
                    assertFalse(evaluator.urgentIncidentBlocksEntries("[MAIN]"));
                    assertTrue(db.unresolvedUrgentExits("alpaca").isEmpty());
                }
            }
        }
        verify(broker, never()).cancelOrder(anyString());
        verify(broker, never()).placeOrderTracked(eq("SPY"), eq(2d), eq("sell"), eq("market"), eq("day"), isNull(), anyString());
        assertTrue(stopWorking.get(), "Broker still holds 2 shares with no active protective stop after restart");
    }

    @Test void lostSellWithoutPriorStopLeavesDurableIncidentAndOneSubmission(@TempDir Path directory) throws Exception {
        var broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(broker.getPositions()).thenReturn(List.of(brokerPos("SPY", 2, 100, 100)));
        when(broker.getOpenOrders("SPY")).thenReturn(MAPPER.createArrayNode());
        doThrow(new IllegalStateException("lost response"))
                .when(broker).placeOrderTracked(eq("SPY"), eq(2d), eq("sell"), eq("market"), eq("day"), isNull(), anyString());
        when(broker.getOrderByClientOrderId(anyString())).thenReturn(MAPPER.createObjectNode());
        String path = directory.resolve("unprotected.db").toString();
        for (int process = 0; process < 2; process++) {
            try (var db = new TradeDatabase(path)) {
                if (process == 0) {
                    db.recordTradeWithContext("SPY", "buy", "MAIN", "alpaca", java.time.Instant.parse("2026-12-04T16:00:00Z"),
                            100, 2, 99, 102, "UNKNOWN", 10, 50, "fresh-urgent-entry");
                }
                var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
                client.enableDurableSellSafety(db, "alpaca");
                var gate = new RiskGate();
                var evaluator = new ExitEvaluator(mainProfile(), "alpaca", null, db, client, null, gate,
                        null, null, null, null, null, null, null, 1000, null, null, null, null);
                if (process == 1) {
                    assertEquals(List.of("SPY"), db.unresolvedUrgentExits("alpaca").stream().map(TradeDatabase.UrgentExitIncident::symbol).toList());
                    evaluator.reportOutstandingUrgentExits("[MAIN]");
                    assertTrue(gate.urgentExitQueue().isEmpty(), "Historical incident cannot authorize a new SELL");
                }
                var owner = db.captureUrgentRetryOwner("alpaca", "SPY", 2);
                assertNotNull(owner, "An explicitly fresh trigger must know the original lot");
                evaluator.queueUrgentExit(new RiskGate.UrgentExit("alpaca", "SPY", 2,
                        "fresh urgent exit", System.currentTimeMillis(), null, owner));
                evaluator.drainUrgentExitQueue("[MAIN]", java.time.Instant.now().plusSeconds(60));
                assertNotNull(db.getBrokerExitIntent("alpaca", "SPY"));
                if (process == 1) {
                    when(broker.getPositions()).thenReturn(List.of());
                    assertTrue(evaluator.urgentIncidentBlocksEntries("[MAIN]"), "Flat alone cannot resolve an unknown SELL");
                }
            }
        }
        verify(broker).placeOrderTracked(eq("SPY"), eq(2d), eq("sell"), eq("market"), eq("day"), isNull(), anyString());
        verify(broker, never()).cancelOrder(anyString());
        verify(broker, never()).placeNativeStopOrder(anyString(), anyDouble(), anyDouble());
    }

    @Test void urgentExitRetainsStopAndBlocksEntriesAcrossRestart(@TempDir Path directory) throws Exception {
        var broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        JsonNode stop = MAPPER.readTree("""
            [{"id":"native-stop","symbol":"SPY","side":"sell","qty":"2","filled_qty":"0",
              "type":"stop","status":"new","stop_price":"99"}]
            """);
        when(broker.getPositions()).thenReturn(List.of(brokerPos("SPY", 2, 100, 100)));
        when(broker.getOpenOrders("SPY")).thenReturn(stop);
        doAnswer(i -> {
            when(broker.getOpenOrders("SPY")).thenReturn(MAPPER.createArrayNode());
            throw new SimulatedProcessLoss();
        }).when(broker).cancelOrder("native-stop");
        String path = directory.resolve("pre-sell.db").toString();
        try (var db = new TradeDatabase(path)) {
            assertTrue(db.claimBrokerEntryIntent("alpaca", "SPY", "prior-buy", 2, 99, 101));
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            var evaluator = new ExitEvaluator(mainProfile(), "alpaca", null, db, client, null, new RiskGate(),
                    null, null, null, null, null, null, null, 1000, null, null, null, null);
            assertThrows(IllegalStateException.class, () -> evaluator.requireUrgentExitReady("[MAIN]", "SPY", 2, java.time.Instant.now().plusSeconds(60)));
            verify(broker, never()).cancelOrder(anyString());
        }

        try (var db = new TradeDatabase(path)) {
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            var evaluator = new ExitEvaluator(mainProfile(), "alpaca", null, db, client, null, new RiskGate(),
                    null, null, null, null, null, null, null, 1000, null, null, null, null);
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
            assertEquals(List.of("SPY"), db.unresolvedUrgentExits("alpaca").stream().map(TradeDatabase.UrgentExitIncident::symbol).toList());
            assertTrue(evaluator.urgentIncidentBlocksEntries("[MAIN]"));
            when(broker.getPositions()).thenReturn(List.of());
            when(broker.getOpenOrders("SPY")).thenReturn(MAPPER.createArrayNode());
            when(broker.getOrderByClientOrderId("prior-buy")).thenReturn(MAPPER.createObjectNode());
            assertTrue(evaluator.urgentIncidentBlocksEntries("[MAIN]"));
            when(broker.getOrderByClientOrderId("prior-buy")).thenReturn(MAPPER.readTree("""
                {"symbol":"SPY","side":"buy","client_order_id":"prior-buy","status":"filled","filled_qty":"2"}
                """));
            assertFalse(evaluator.urgentIncidentBlocksEntries("[MAIN]"));
        }
        verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(), anyString(),
                anyString(), any(), anyString());
    }

    @Test void expiredEodGatewayCannotClaimOrSubmit(@TempDir Path directory) throws Exception {
        var broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        try (var db = new TradeDatabase(directory.resolve("expired-eod.db").toString())) {
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry());
            client.enableDurableSellSafety(db, "alpaca");
            var earlier = java.time.Instant.now().minusSeconds(1);
            assertThrows(IllegalStateException.class, () -> client.placeEodSellBefore("SPY", 2, earlier));
            assertThrows(IllegalStateException.class, () -> client.amendExitLimitBefore(
                    "target", "replacement", new java.math.BigDecimal("100.00"), earlier));
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
            verifyNoInteractions(broker);
        }
    }

    @Test void deadlineAfterClaimBeforeDelegateReleasesOnlyUnsentSell(@TempDir Path directory) throws Exception {
        var broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(broker.getPositions()).thenReturn(List.of(brokerPos("SPY", 2, 100, 100)));
        var cutoff = java.time.Instant.parse("2026-12-16T21:00:00Z");
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        var clock = new java.time.Clock() {
            @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            @Override public java.time.Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public java.time.Instant instant() {
                return checks.incrementAndGet() <= 2 ? cutoff.minusSeconds(1) : cutoff;
            }
        };
        try (var db = new TradeDatabase(directory.resolve("known-unsent-eod.db").toString())) {
            db.recordTrade("SPY", "buy", "MAIN", "alpaca", cutoff.minusSeconds(3600), 100, 2, 99, 102);
            db.rememberUrgentExit("alpaca", "SPY", cutoff.toEpochMilli(), "urgent full exit");
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry(), clock) {};
            client.enableDurableSellSafety(db, "alpaca");
            assertThrows(ResilientBrokerClient.MutationDeadlineElapsed.class,
                    () -> client.placeEodSellBefore("SPY", 2, cutoff));
            assertTrue(checks.get() >= 3, "deadline was checked inside the claimed mutation");
            assertNull(db.getBrokerExitIntent("alpaca", "SPY"));
            assertEquals(1, db.unresolvedUrgentExits("alpaca").size());
            verify(broker).getPositions();
            verify(broker, never()).placeOrderTracked(anyString(), anyDouble(), anyString(), anyString(),
                    anyString(), any(), anyString());
        }
    }

    @Test void eodTransportFailureRetainsSubmittedIntent(@TempDir Path directory) throws Exception {
        var broker = mock(BrokerClient.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(broker.getPositions()).thenReturn(List.of(brokerPos("SPY", 2, 100, 100)));
        doThrow(new IllegalStateException("lost response"))
                .when(broker).placeOrderTracked(eq("SPY"), eq(2d), eq("sell"), eq("market"), eq("day"), isNull(), anyString());
        var cutoff = java.time.Instant.parse("2026-12-16T21:00:00Z");
        try (var db = new TradeDatabase(directory.resolve("ambiguous-eod.db").toString())) {
            db.recordTrade("SPY", "buy", "MAIN", "alpaca", cutoff.minusSeconds(3600), 100, 2, 99, 102);
            db.rememberUrgentExit("alpaca", "SPY", cutoff.toEpochMilli(), "urgent full exit");
            var clock = java.time.Clock.fixed(cutoff.minusSeconds(1), java.time.ZoneOffset.UTC);
            var client = new ResilientBrokerClient(broker, new SimpleMeterRegistry(), clock) {};
            client.enableDurableSellSafety(db, "alpaca");
            assertThrows(IllegalStateException.class, () -> client.placeEodSellBefore("SPY", 2, cutoff));
            assertNotNull(db.getBrokerExitIntent("alpaca", "SPY"));
            assertEquals(1, db.unresolvedUrgentExits("alpaca").size());
            verify(broker).placeOrderTracked(eq("SPY"), eq(2d), eq("sell"), eq("market"), eq("day"), isNull(), anyString());
        }
    }

    private static final class SimulatedProcessLoss extends Error {}
}
