package com.trading.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class RejectedExitAmendmentCasTest {
    @TempDir Path dir;

    @Test void failedReasonedCloseCannotDeadlockOrDiscardOpenLot() throws Exception {
        Path file = dir.resolve("close-failure.db");
        try (var db = new TradeDatabase(file.toString())) {
            db.recordTradeWithContext("SPY", "buy", "MAIN", "alpaca", Instant.now().minusSeconds(30),
                    100, 2, 99, 102, "UNKNOWN", 10, 50, "entry");
            try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file);
                 var stmt = conn.createStatement()) {
                stmt.execute("CREATE TRIGGER fail_close BEFORE UPDATE OF status ON trades "
                        + "WHEN NEW.status='CLOSED' BEGIN SELECT RAISE(ABORT,'test close failure'); END");
            }
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(3), () ->
                    assertThrows(IllegalStateException.class, () ->
                            db.closeTrade("SPY", Instant.now(), 101, 2, "alpaca", "eod_cleanup")));
            assertEquals(1, db.openReconciliationLots("alpaca").size());
        }
    }

    private static void caseVariantSellIntent(Path file, long lotId) throws Exception {
        // Simulate ambiguous pre-existing journal identity; only this temporary test DB is mutated.
        try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file);
             var stmt = conn.prepareStatement("INSERT INTO broker_exit_intents"
                     + "(broker,symbol,client_order_id,quantity,state,trade_id) VALUES(?,?,?,?,?,?)")) {
            stmt.setString(1, "ALPACA");
            stmt.setString(2, "spy");
            stmt.setString(3, "case-conflict");
            stmt.setDouble(4, 2);
            stmt.setString(5, "SUBMITTING");
            stmt.setLong(6, lotId);
            assertEquals(1, stmt.executeUpdate());
        }
    }

    @Test void caseVariantSellIntentBlocksProtectedClaim() throws Exception {
        Path file = dir.resolve("claim-conflict.db");
        try (var db = new TradeDatabase(file.toString())) {
            db.recordTradeWithContext("SPY", "buy", "MAIN", "alpaca", Instant.now().minusSeconds(30),
                    100, 2, 99, 102, "UNKNOWN", 10, 50, "entry");
            var lot = db.openReconciliationLots("alpaca").getFirst();
            caseVariantSellIntent(file, lot.id());
            var proposal = new TradeDatabase.ExitAmendment(lot.id(), "parent", "tp", "stop",
                    "proposal", null, "101", "tp");
            assertFalse(db.claimProtectedExitForLot(proposal, lot, "alpaca", true));
            assertFalse(db.claimProtectedExitForLot(proposal, lot, "alpaca", false));
            assertNull(db.getExitAmendment(lot.id()));
        }
    }

    @Test void caseVariantSellIntentBlocksAdvanceAndReleaseOfExistingClaim() throws Exception {
        Path file = dir.resolve("advance-conflict.db");
        try (var db = new TradeDatabase(file.toString())) {
            db.recordTradeWithContext("SPY", "buy", "MAIN", "alpaca", Instant.now().minusSeconds(30),
                    100, 2, 99, 102, "UNKNOWN", 10, 50, "entry");
            var lot = db.openReconciliationLots("alpaca").getFirst();
            var old = new TradeDatabase.ExitAmendment(lot.id(), "parent", "tp", "stop",
                    "old", null, "101", "tp");
            var next = new TradeDatabase.ExitAmendment(lot.id(), "parent", "tp", "stop",
                    "next", null, "100", "tp");
            assertTrue(db.claimProtectedExitForLot(old, lot, "alpaca", false));
            assertTrue(db.hasPendingExitAmendment("ALPACA", "spy"));
            db.rememberUrgentExit("alpaca", "SPY", System.currentTimeMillis(), "urgent");
            caseVariantSellIntent(file, lot.id());
            assertFalse(db.advanceRejectedExitAmendment(old, next, lot, "alpaca", "SPY"));
            assertFalse(db.releaseKnownUnsubmittedAmendment(old, lot, "alpaca", "SPY"));
            assertEquals(old, db.getExitAmendment(lot.id()));
            db.acknowledgeExitAmendment(lot.id(), "old", "successor");
            var acknowledged = db.getExitAmendment(lot.id());
            var after = new TradeDatabase.ExitAmendment(lot.id(), "parent", "successor", "stop",
                    "after", null, "100", "tp");
            assertFalse(db.advanceExitAmendment(acknowledged, after, lot, "alpaca", "SPY"));
            assertFalse(db.releaseTerminalNoFillAmendment(acknowledged, lot, "alpaca", "SPY"));
            assertEquals(acknowledged, db.getExitAmendment(lot.id()));
        }
    }

    @Test void rejectedRetryRetainsExclusiveClaimAndRequiresUrgentIncident() {
        try (var db = new TradeDatabase(dir.resolve("test.db").toString())) {
            db.recordTradeWithContext("SPY", "buy", "MAIN", "alpaca", Instant.now().minusSeconds(30),
                    100, 2, 99, 102, "UNKNOWN", 10, 50, "entry");
            var lot = db.openReconciliationLots("alpaca").getFirst();
            var old = new TradeDatabase.ExitAmendment(lot.id(), "parent", "tp", "stop", "old-client",
                    null, "101", "tp");
            var next = new TradeDatabase.ExitAmendment(lot.id(), "parent", "tp", "stop", "next-client",
                    null, "100", "tp");
            assertTrue(db.claimProtectedExitForLot(old, lot, "alpaca", false));
            assertFalse(db.advanceRejectedExitAmendment(old, next, lot, "alpaca", "SPY"));
            assertEquals(old, db.getExitAmendment(lot.id()));
            db.rememberUrgentExit("alpaca", "SPY", System.currentTimeMillis(), "urgent");
            assertTrue(db.advanceRejectedExitAmendment(old, next, lot, "alpaca", "SPY"));
            assertFalse(db.advanceRejectedExitAmendment(old, next, lot, "alpaca", "SPY"));
            assertFalse(db.claimBrokerExitIntent("alpaca", "SPY", "parallel", 2));
            assertEquals(next, db.getExitAmendment(lot.id()));
            // This is the storage portion of typed local no-send recovery;
            // caller proof is exercised at its protected amendment gateway.
            assertTrue(db.restoreKnownUnsubmittedAmendment(next, old, lot, "alpaca", "SPY"));
            assertEquals(old, db.getExitAmendment(lot.id()));
            assertFalse(db.restoreKnownUnsubmittedAmendment(next, old, lot, "alpaca", "SPY"));
            assertFalse(db.unresolvedUrgentExits("alpaca").isEmpty());
        }
    }
}
