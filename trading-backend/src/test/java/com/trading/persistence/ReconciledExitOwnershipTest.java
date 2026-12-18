package com.trading.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class ReconciledExitOwnershipTest {
    @TempDir Path dir;
    private final Instant opened = Instant.parse("2026-12-16T14:45:00Z");
    private final Instant sold = opened.plusSeconds(30);

    private static void update(Path path, String sql) throws Exception {
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + path);
             var stmt = conn.createStatement()) {
            assertEquals(1, stmt.executeUpdate(sql));
        }
    }

    private void record(TradeDatabase db, String symbol, String broker, String entryId) {
        db.recordTradeWithContext(symbol, "buy", "MAIN", broker, opened,
                100, 2, 99, 102, "UNKNOWN", 10, 50, entryId);
    }

    @Test void staleEntrySnapshotCannotCheckpointOrCloseChangedLot() throws Exception {
        Path path = dir.resolve("identity.db");
        try (var db = new TradeDatabase(path.toString())) {
            record(db, "SPY", "alpaca", "entry");
            var stale = db.openReconciliationLots("alpaca").getFirst();

            update(path, "UPDATE trades SET entry_time='2026-12-16T14:45:01Z'");
            assertFalse(db.checkpointPartialTakeProfit("alpaca", stale, "target", 1, 105));
            assertFalse(db.closeReconciledLot("alpaca", stale, sold, 104));

            update(path, "UPDATE trades SET entry_time='2026-12-16T14:45:00Z', entry_price=101");
            assertFalse(db.checkpointPartialTakeProfit("alpaca", stale, "target", 1, 105));
            assertFalse(db.closeReconciledLot("alpaca", stale, sold, 104));

            update(path, "UPDATE trades SET entry_price=100, entry_client_order_id='different-entry'");
            assertFalse(db.closeReconciledLot("alpaca", stale, sold, 104));
            assertFalse(db.checkpointPartialTakeProfit("alpaca", stale, "target", 1, 105));
            assertEquals(0, db.openReconciliationLots("alpaca").getFirst().observedTargetQty());
        }
    }

    @Test void changedOrNewDirectSellIntentCannotBeClosedByStaleProof() throws Exception {
        Path path = dir.resolve("exit-identity.db");
        try (var db = new TradeDatabase(path.toString())) {
            record(db, "SPY", "alpaca", "entry");
            var original = db.openReconciliationLots("alpaca").getFirst();
            assertTrue(db.claimBrokerExitIntent("alpaca", "SPY", "exit-a", 2));
            assertFalse(db.closeReconciledLot("alpaca", original, sold, 104));
            var withExit = db.openReconciliationLots("alpaca").getFirst();
            assertEquals("exit-a", withExit.exitClientId());
            update(path, "UPDATE broker_exit_intents SET client_order_id='exit-b'");
            assertFalse(db.closeReconciledLot("alpaca", withExit, sold, 104));
            var next = db.openReconciliationLots("alpaca").getFirst();
            assertEquals("exit-b", next.exitClientId());
            update(path, "UPDATE broker_exit_intents SET quantity=1");
            assertFalse(db.closeReconciledLot("alpaca", next, sold, 104));
            update(path, "UPDATE broker_exit_intents SET quantity=2");
            assertTrue(db.closeReconciledLot("alpaca", next, sold, 104));
            assertFalse(db.closeReconciledLot("alpaca", next, sold, 104));
        }
    }

    @Test void newlyObservedEntryIntentBlocksUnlinkedHistoryClose() throws Exception {
        Path path = dir.resolve("legacy-race.db");
        try (var db = new TradeDatabase(path.toString())) {
            record(db, "SPY", "alpaca", null);
            var lot = db.openReconciliationLots("alpaca").getFirst();
            // The current admission gate refuses a second entry over this open lot.
            // Inject the pre-upgrade/residual journal after the snapshot to preserve
            // the separate CAS regression for stale unlinked exit evidence.
            assertFalse(db.claimBrokerEntryIntent("alpaca", "SPY", "legacy-entry", 2, 99, 102));
            update(path, """
                    INSERT INTO broker_entry_intents
                      (broker,symbol,client_order_id,state,intended_qty,intended_stop,intended_take_profit)
                    VALUES ('alpaca','SPY','legacy-entry','SUBMITTING',2,99,102)
                    """);
            assertFalse(db.closeReconciledLot("alpaca", lot, sold, 104));
            db.updateBrokerEntryIntent("alpaca", "SPY", "legacy-entry", "ACKNOWLEDGED");
            // Explicit linked legacy proof remains eligible.
            assertTrue(db.closeReconciledLot("alpaca", lot, sold, 104, "legacy-entry"));
        }
    }

    @Test void caseVariantDuplicateOpenLotCannotAuthorizeCheckpointOrClose() {
        Path path = dir.resolve("duplicate.db");
        try (var db = new TradeDatabase(path.toString())) {
            record(db, "SPY", "alpaca", "entry");
            var lot = db.openReconciliationLots("alpaca").getFirst();
            record(db, "spy", "ALPACA", "other-entry");
            assertFalse(db.checkpointPartialTakeProfit("alpaca", lot, "target", 1, 105));
            assertFalse(db.closeReconciledLot("alpaca", lot, sold, 104));
        }
    }

    @Test void halfPresentOrDisappearingCheckpointCannotBecomeFreshEvidence() throws Exception {
        Path path = dir.resolve("malformed.db");
        try (var db = new TradeDatabase(path.toString())) {
            record(db, "SPY", "alpaca", "entry");
            var original = db.openReconciliationLots("alpaca").getFirst();
            update(path, "UPDATE trades SET observed_take_profit_id='target'");
            assertFalse(db.checkpointPartialTakeProfit("alpaca", original, "target", 1, 105));
            update(path, "UPDATE trades SET observed_take_profit_id=NULL,observed_take_profit_avg_price=105");
            assertFalse(db.checkpointPartialTakeProfit("alpaca", original, "target", 1, 105));
            update(path, "UPDATE trades SET observed_take_profit_avg_price=NULL");
            assertTrue(db.checkpointPartialTakeProfit("alpaca", original, "target", 1, 105));
            var checkpoint = db.openReconciliationLots("alpaca").getFirst();
            // A stale earlier, but valid snapshot can still observe the same cumulative fill.
            assertTrue(db.checkpointPartialTakeProfit("alpaca", original, "target", 1, 105));
            update(path, "UPDATE trades SET observed_take_profit_id=NULL,observed_take_profit_qty=0,observed_take_profit_avg_price=NULL");
            assertFalse(db.checkpointPartialTakeProfit("alpaca", checkpoint, "target", 1.5, 105));
        }
    }

    @Test void protectedAmendmentCheckpointAndCloseStillRequireExactLotIdentity() throws Exception {
        Path path = dir.resolve("amended.db");
        try (var db = new TradeDatabase(path.toString())) {
            record(db, "SPY", "alpaca", "entry");
            var lot = db.openReconciliationLots("alpaca").getFirst();
            var amendment = new TradeDatabase.ExitAmendment(lot.id(), "parent", "target", "stop",
                    "amend", null, "101");
            assertTrue(db.claimProtectedExitForLot(amendment, lot, "alpaca", false));
            update(path, "UPDATE trades SET entry_time='2026-12-16T14:45:01Z'");
            assertFalse(db.checkpointAmendedPartialTakeProfit("alpaca", lot, amendment, "target", 1, 105));
            assertFalse(db.closeReconciledAmendedLot("alpaca", lot, amendment, sold, 104));
            update(path, "UPDATE trades SET entry_time='2026-12-16T14:45:00Z'");
            assertTrue(db.checkpointAmendedPartialTakeProfit("alpaca", lot, amendment, "target", 1, 105));
            var current = db.openReconciliationLots("alpaca").getFirst();
            assertTrue(db.closeReconciledAmendedLot("alpaca", current, amendment, sold, 104));
        }
    }
}
