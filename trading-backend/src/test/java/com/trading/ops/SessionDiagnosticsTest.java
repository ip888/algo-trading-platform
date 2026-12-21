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

    @Test void distinguishesLocalHistoryFromChangedJournalWithoutExposingUnknownReasons() {
        try (var db = new TradeDatabase(dir.resolve("urgent.db").toString())) {
            db.recordEvaluationCycle("alpaca","ALPACA",open,true,0,0,0,0,0,
                new ScanDetail(open,0,0,0,"URGENT_EXIT",
                    "URGENT_LOCAL_HISTORY_UNRESOLVED,URGENT_JOURNAL_CHANGED,URGENT_PRIVATE_DETAILS"));
            var data = SessionDiagnostics.read(db,"alpaca",open,close,open.plusSeconds(5));
            assertEquals(Map.of("URGENT_LOCAL_HISTORY_UNRESOLVED",1,"URGENT_JOURNAL_CHANGED",1,
                "UNCLASSIFIED",1), data.get("rejections"));
        }
    }

    @Test void scanTimingUsesObservedCompletionsAndSkipsOpeningWindow() {
        try (var db = new TradeDatabase(dir.resolve("timing.db").toString())) {
            var empty = SessionDiagnostics.read(db,"alpaca",open,close,open);
            assertNull(empty.get("scannedCycles"));
            int offset = 0;
            for (String outcome : new String[]{"ENTRY_WINDOW","SCANNED","SCANNED","ENTRY_WINDOW","ENTRY_WINDOW"}) {
                Instant time = open.plusSeconds(++offset * 60L);
                db.recordEvaluationCycle("alpaca","ALPACA",time,true,0,0,0,0,0,
                        new ScanDetail(time,0,0,0,outcome,""));
            }
            var data = SessionDiagnostics.read(db,"alpaca",open,close,open.plusSeconds(310));
            assertEquals(2, data.get("scannedCycles"));
            assertEquals(open.plusSeconds(120).toString(), data.get("firstScanCompleted"));
            assertEquals(open.plusSeconds(180).toString(), data.get("lastScanCompleted"));
            assertEquals(open.plusSeconds(240).toString(), data.get("firstEntryWindowStopAfterScan"));
            assertEquals(Map.of("ENTRY_WINDOW",3), data.get("cycleStops"));
        }
    }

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
            assertEquals("PARTIAL",data.get("entryObservation"));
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
            assertEquals("NO_EVALUATIONS",data.get("entryObservation"));
        } finally { db.close(); }
    }

    @Test void anonymousDiagnosticsNeverExposeFinancialValuesOrUnclassifiedCodes() {
        try (var db = new TradeDatabase(dir.resolve("public-privacy.db").toString())) {
            var at = open.plusSeconds(1);
            db.recordEvaluationCycle("alpaca", "ALPACA", at, true, 1, 0, 0, 0, 0,
                new ScanDetail(at, 1, 0, 0, "PRIVATE_ORDER_ID",
                    "FINAL_AFFORDABILITY,SECRET_FINANCIAL_TEXT,ENTRY_STALE"));
            var data = SessionDiagnostics.read(db, "alpaca", open, close, at);
            assertEquals(false, data.get("capitalUtilizationAvailable"));
            assertFalse(data.keySet().stream().anyMatch(key -> key.matches("(?i).*equity|.*balance|.*buyingpower|.*grossExposure|.*Band.*|.*cash")));
            assertEquals("BUY_WITHOUT_ATTEMPT_RECORDED", data.get("entryObservation"));
            assertEquals(Map.of("FINAL_AFFORDABILITY", 1, "ENTRY_STALE", 1, "UNCLASSIFIED", 1), data.get("rejections"));
            assertEquals("UNCLASSIFIED", data.get("lastOutcome"));
            assertFalse(data.toString().contains("SECRET_FINANCIAL_TEXT"));
            assertFalse(data.toString().contains("PRIVATE_ORDER_ID"));
            assertEquals("DELAYED", SessionDiagnostics.read(db, "alpaca", open, close,
                at.plusSeconds(301)).get("entryObservation"));
        }
    }

    @Test void attemptsAreNotConfirmedOrdersAndNoDetailsRemainUnknown() {
        try (var db = new TradeDatabase(dir.resolve("entry-observation.db").toString())) {
            assertEquals("NO_DATA", SessionDiagnostics.read(db, "alpaca", open, close, open).get("entryObservation"));
            var at = open.plusSeconds(1);
            db.recordEvaluationCycle("alpaca", "ALPACA", at, true, 1, 1, 0, 0, 0);
            assertEquals("UNKNOWN", SessionDiagnostics.read(db, "alpaca", open, close, at).get("entryObservation"));
        }
        try (var db = new TradeDatabase(dir.resolve("entry-attempt.db").toString())) {
            db.recordEvaluationCycle("alpaca", "ALPACA", open, true, 1, 0, 0, 0, 0,
                new ScanDetail(open, 1, 0, 1, "SCANNED", ""));
            var data = SessionDiagnostics.read(db, "alpaca", open, close, open);
            assertEquals("BUY_ATTEMPT_RECORDED", data.get("entryObservation"));
            assertTrue(data.get("explanation").toString().contains("attempted"));
            assertTrue(data.get("explanation").toString().contains("Check Alpaca"));
        }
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

    @Test void postCloseOutcomeDoesNotAlterRegularSessionCountsOrExposePrivateFields() {
        try (var db = new TradeDatabase(dir.resolve("post-close.db").toString())) {
            var scan = close.minusSeconds(1);
            db.recordEvaluationCycle("alpaca", "ALPACA", scan, true, 1, 0, 0, 0, 0,
                    new ScanDetail(scan, 1, 0, 0, "SCANNED", ""));
            assertFalse(SessionDiagnostics.read(db,"alpaca",open,close,scan).containsKey("postClose"));
            var missing = (Map<?,?>) SessionDiagnostics.read(db,"alpaca",open,close,close).get("postClose");
            assertEquals("NO_DATA", missing.get("status"));
            assertNull(missing.get("outcome"));
            var sample = close.plusSeconds(20);
            db.recordEvaluationCycle("alpaca", "ALPACA", sample, true, 0, 0, 0, 0, 0,
                    new ScanDetail(sample, 0, 0, 0, "EOD_MISSED_CLOSE", "not exposed"));
            var unrelated = sample.plusSeconds(1);
            db.recordEvaluationCycle("alpaca", "other", unrelated, true, 0, 0, 0, 0, 0,
                    new ScanDetail(unrelated, 0, 0, 0, "EOD_BROKER_FLAT", ""));
            var future = sample.plusSeconds(60);
            db.recordEvaluationCycle("alpaca", "ALPACA", future, true, 0, 0, 0, 0, 0,
                    new ScanDetail(future, 0, 0, 0, "EOD_BROKER_FLAT", ""));
            var data = SessionDiagnostics.read(db,"alpaca",open,close,sample.plusSeconds(2));
            assertEquals(1, data.get("completed"));
            assertEquals(Map.of(), data.get("cycleStops"));
            var post = (Map<?,?>) data.get("postClose");
            assertEquals(Map.of("status","OBSERVED","outcome","EOD_MISSED_CLOSE","observedAt",sample.toString()), post);
            assertFalse(data.toString().contains("not exposed"));
            var later = (Map<?,?>) SessionDiagnostics.read(db,"alpaca",open,close,future.plusSeconds(301)).get("postClose");
            assertEquals("DELAYED", later.get("status"));
        }
    }

    @Test void postCloseUnknownNeverBecomesSuccess() {
        try (var db = new TradeDatabase(dir.resolve("unknown-eod.db").toString())) {
            var at = close.plusSeconds(10);
            db.recordEvaluationCycle("alpaca", "ALPACA", at, true, 0, 0, 0, 0, 0,
                    new ScanDetail(at, 0, 0, 0, "EOD_FLAT_RECONCILIATION_UNKNOWN", ""));
            var first = (Map<?,?>) SessionDiagnostics.read(db,"alpaca",open,close,at).get("postClose");
            assertEquals("UNKNOWN", first.get("status"));
            var err = at.plusSeconds(1);
            db.recordEvaluationCycle("alpaca", "ALPACA", err, false, 0, 0, 0, 0, 0,
                    new ScanDetail(err, 0, 0, 0, "CYCLE_ERROR", "private reason"));
            var second = (Map<?,?>) SessionDiagnostics.read(db,"alpaca",open,close,err).get("postClose");
            assertEquals("UNKNOWN", second.get("status"));
            assertNull(second.get("outcome"));
            var nextDay = close.plusSeconds(9 * 3600);
            db.recordEvaluationCycle("alpaca", "ALPACA", nextDay, true, 0, 0, 0, 0, 0,
                    new ScanDetail(nextDay, 0, 0, 0, "EOD_BROKER_FLAT", ""));
            var historical = (Map<?,?>) SessionDiagnostics.read(db,"alpaca",open,close,nextDay).get("postClose");
            assertEquals("DELAYED", historical.get("status"));
            assertNull(historical.get("outcome"));
        }
    }
}
