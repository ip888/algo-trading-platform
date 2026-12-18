package com.trading.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.sql.DriverManager;
import static org.junit.jupiter.api.Assertions.*;

class ActiveTradeScopeTest {
    @Test void retiredAccountCannotChangeLiveCountsOrHistory(@TempDir Path dir) throws Exception {
        String path = dir.resolve("scope.db").toString();
        try (var db = new TradeDatabase(path);
             var writer = DriverManager.getConnection("jdbc:sqlite:" + path);
             var stmt = writer.createStatement()) {
            stmt.executeUpdate("""
                INSERT INTO trades(symbol,broker,entry_time,entry_price,quantity,pnl,status,exit_time)
                VALUES('ABC','alpaca','2026-01-02T13:00:00Z',1,1,2,'CLOSED','2026-01-02T14:00:00Z'),
                      ('ABC','Tradier','2026-01-02T13:00:00Z',1,1,5,'CLOSED','2026-01-02T14:00:00Z'),
                      ('ABC','tradier','2026-01-03T13:00:00Z',1,1,NULL,'OPEN',NULL)
                """);
            assertEquals(1, db.getTotalTrades());
            assertEquals(2.0, db.getTotalPnL());
            assertEquals(1, db.getRecentClosedTrades(10).size());
            assertEquals(1, db.getRecentTrades(10).size());
            assertFalse(db.hasBuyToday("ABC", java.time.LocalDate.of(2026,1,3)));
            assertTrue(db.exportTrades("OPEN").isEmpty());
            try (var rows = stmt.executeQuery("SELECT count(*) FROM trades")) {
                assertTrue(rows.next());
                assertEquals(3, rows.getInt(1));
            }
        }
        try (var reopened = new TradeDatabase(path)) {
            assertEquals(1, reopened.getTotalTrades());
        }
    }
}
