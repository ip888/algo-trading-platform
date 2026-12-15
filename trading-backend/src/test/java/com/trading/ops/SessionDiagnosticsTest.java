package com.trading.ops;

import com.trading.persistence.TradeDatabase;
import com.trading.persistence.TradeDatabase.ScanDetail;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SessionDiagnosticsTest {
    @TempDir Path dir;
    final Instant open = Instant.parse("2026-12-15T14:30:00Z");
    final Instant close = open.plusSeconds(23400);

    @Test void restartRetainsCoverageAndExcludesUnrelatedRows() {
        String file = dir.resolve("bot.db").toString();
        var db = new TradeDatabase(file);
        try {
            db.recordEvaluationCycle("alpaca","ALPACA", open, true, 2,2,0,1,0);
            for (var time : new Instant[]{open.minusSeconds(1),open.plusSeconds(60),close}) {
                db.recordEvaluationCycle("alpaca","ALPACA", time,true,3,1,1,0,0,
                    new ScanDetail(time,1,1,0,"SCANNED","ENTRY_FILTER"));
            }
            db.recordEvaluationCycle("alpaca","other",open,true,20,20,0,0,0);
        } finally { db.close(); }
        db = new TradeDatabase(file);
        try {
            var data = SessionDiagnostics.read(db,"alpaca",open,close,open.plusSeconds(90));
            assertEquals("PARTIAL",data.get("status"));
            assertEquals(5,data.get("evaluated"));
            assertEquals(3,data.get("hold"));
            assertEquals(1,data.get("buy"));
            assertEquals(1,data.get("sell"));
            assertEquals(1,data.get("staleOrInvalid"));
            assertEquals(Map.of("ENTRY_FILTER",1),data.get("rejections"));
            assertEquals("DELAYED",SessionDiagnostics.read(db,"alpaca",open,close,close).get("status"));
        } finally { db.close(); }
    }

    @Test void distinguishesMissingDataFromEarlyStopAndFailedCycle() {
        var db = new TradeDatabase(dir.resolve("bot.db").toString());
        try {
            assertEquals("NO_DATA",SessionDiagnostics.read(db,"alpaca",open,close,open).get("status"));
            db.recordEvaluationCycle("alpaca","alpaca",open,true,0,0,0,0,0,
                new ScanDetail(open,0,0,0,"PAUSED",""));
            db.recordEvaluationCycle("alpaca","alpaca",open.plusSeconds(5),false,0,0,0,0,0,
                new ScanDetail(open.plusSeconds(5),0,0,0,"CYCLE_ERROR",""));
            var data = SessionDiagnostics.read(db,"alpaca",open,close,open.plusSeconds(10));
            assertEquals(Map.of("PAUSED",1,"CYCLE_ERROR",1),data.get("cycleStops"));
            assertEquals(0,data.get("evaluated"));
            assertEquals(1,data.get("failed"));
            assertEquals("CYCLE_ERROR",data.get("lastOutcome"));
        } finally { db.close(); }
    }

    @Test @org.junit.jupiter.api.Timeout(20)
    void concurrentCycleWritesNeverSplitSessionCounts() throws Exception {
        var db = new TradeDatabase(dir.resolve("concurrent.db").toString());
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var start = new java.util.concurrent.CyclicBarrier(2);
            var writer = pool.submit(() -> {
                start.await();
                for (int i = 0; i < 100; i++) {
                    var time = open.plusSeconds(i);
                    db.recordEvaluationCycle("alpaca", "ALPACA", time, true, 1, 0, 0, 0, 0,
                        new ScanDetail(time, 1, 0, 1, "SCANNED", ""));
                }
                return null;
            });
            start.await();
            for (int i = 0; i < 100; i++) {
                var data = SessionDiagnostics.read(db, "alpaca", open, close, open.plusSeconds(100));
                assertEquals(false, data.get("partial"));
                assertEquals(data.get("completed"), data.get("detailedCycles"));
                if (data.get("buy") != null) assertEquals(data.get("evaluated"), data.get("buy"));
            }
            writer.get();
            assertEquals(100, SessionDiagnostics.read(db, "alpaca", open, close, open.plusSeconds(100)).get("buyAttempts"));
        } finally { db.close(); }
    }
}
