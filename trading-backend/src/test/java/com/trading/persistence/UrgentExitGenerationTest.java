package com.trading.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import static org.junit.jupiter.api.Assertions.*;

class UrgentExitGenerationTest {
    @Test void staleObservationCannotDismissRenewedOrRecreatedIncident(@TempDir Path dir) throws Exception {
        var file = dir.resolve("risk.db").toString();
        // A pre-generation row from a previous deployed schema must remain protected.
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file);
             var stmt = db.createStatement()) {
            stmt.execute("CREATE TABLE urgent_exit_incidents (broker TEXT,symbol TEXT,first_failed_ms INTEGER,reason TEXT,PRIMARY KEY(broker,symbol))");
            stmt.execute("INSERT INTO urgent_exit_incidents VALUES ('ALPACA','SPY',100,'exit')");
        }
        try (var observer = new TradeDatabase(file); var writer = new TradeDatabase(file)) {
            var original = observer.unresolvedUrgentExits("ALPACA").getFirst();
            writer.rememberUrgentExit("ALPACA", "SPY", 100, "exit");
            assertFalse(observer.resolveUrgentExit(original));
            assertFalse(observer.claimBrokerEntryIntent("alpaca", "QQQ", "blocked"));

            var renewed = observer.unresolvedUrgentExits("ALPACA").getFirst();
            assertTrue(writer.resolveUrgentExit(renewed));
            writer.rememberUrgentExit("ALPACA", "SPY", 100, "exit");
            assertFalse(observer.resolveUrgentExit(renewed));
            assertFalse(observer.claimBrokerEntryIntent("alpaca", "QQQ", "still-blocked"));

            assertTrue(observer.resolveUrgentExit(observer.unresolvedUrgentExits("ALPACA").getFirst()));
            assertTrue(observer.claimBrokerEntryIntent("alpaca", "QQQ", "allowed"));
        }
    }
}
