package com.trading.persistence;

import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ReconciliationBrokerIdentityTest {
    private static void recordOpenLot(TradeDatabase db, String broker, String symbol) {
        db.recordTrade(symbol, "test", "MAIN", broker, Instant.parse("2026-12-04T16:00:00Z"),
                100, 2, 95, 105);
    }

    @Test
    void exactBrokerLotsRemainReadableAndOtherBrokersAreNotMerged(@TempDir Path dir) throws Exception {
        try (var db = new TradeDatabase(dir.resolve("exact.db").toString())) {
            recordOpenLot(db, "alpaca", "ABC");
            recordOpenLot(db, "other", "ABC");
            var lots = db.openReconciliationLots("alpaca");
            assertEquals(1, lots.size());
            assertEquals("ABC", lots.getFirst().symbol());
        }
    }

    @Test
    void ambiguousOpenBrokerIdentityCannotAppearFlatOrEnableRecovery(@TempDir Path dir) throws Exception {
        String[] owners = {"ALPACA", " alpaca ", "", " ", null};
        for (int i = 0; i < owners.length; i++) {
            try (var db = new TradeDatabase(dir.resolve("ambiguous-" + i + ".db").toString())) {
                recordOpenLot(db, owners[i], "ABC");
                assertThrows(IllegalStateException.class, () -> db.openReconciliationLots("alpaca"));
                // Exact broker row lookup deliberately does not identify the ambiguous row.
                // The identity scan must throw before the recovery path can use that absence.
                assertFalse(db.hasOpenTrade("ABC", "alpaca"));
            }
        }
    }

    @Test
    void exactAndCaseVariantOpenLotsNeverAuthorizeRecoveryOrOwnedExit(@TempDir Path dir) throws Exception {
        try (var db = new TradeDatabase(dir.resolve("duplicate.db").toString())) {
            recordOpenLot(db, "alpaca", "ABC");
            recordOpenLot(db, "ALPACA", "ABC");
            assertThrows(IllegalStateException.class, () -> db.openReconciliationLots("alpaca"));
            assertNull(db.captureUrgentRetryOwner("alpaca", "ABC", 2));
        }
    }

    @Test
    void caseVariantSellIntentIsNotHiddenByExactLotJoin(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("sell-alias.db");
        try (var db = new TradeDatabase(path.toString())) {
            recordOpenLot(db, "alpaca", "ABC");
            long lotId = db.openReconciliationLots("alpaca").getFirst().id();
            try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path);
                 var stmt = connection.prepareStatement("""
                     INSERT INTO broker_exit_intents (broker,symbol,client_order_id,quantity,state,trade_id)
                     VALUES ('ALPACA','abc','alias',2,'SUBMITTING',?)
                     """)) {
                stmt.setLong(1, lotId);
                stmt.executeUpdate();
            }
            assertThrows(IllegalStateException.class, () -> db.openReconciliationLots("alpaca"));
            assertNull(db.captureUrgentRetryOwner("alpaca", "ABC", 2));
        }
    }
}
