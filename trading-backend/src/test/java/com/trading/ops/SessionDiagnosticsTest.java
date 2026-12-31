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
    @Test void protectionAlertsAreNotRejectedEntryAttempts() {
        try (var db = new TradeDatabase(dir.resolve("stop-audit.db").toString())) {
            db.recordEvaluationCycle("alpaca","ALPACA",open,true,0,0,0,0,0,
                    new ScanDetail(open,0,0,0,"SCANNED","STOP_AUDIT_UNKNOWN,STOP_AUDIT_UNVERIFIED,STOP_AUDIT_HELD_LINKED,ENTRY_STOP_UNVERIFIED"));
            var d = SessionDiagnostics.read(db,"alpaca",open,close,open.plusSeconds(5));
            assertEquals(Map.of("STOP_AUDIT_UNKNOWN",1,"STOP_AUDIT_UNVERIFIED",1,"STOP_AUDIT_HELD_LINKED",1),d.get("stopCoverageWarnings"));
            assertEquals(Map.of("ENTRY_STOP_UNVERIFIED",1),d.get("rejections"));
        }
    }

    @Test void scanInputsDoNotInflateEntryRejectionCounts() {
        try (var db = new TradeDatabase(dir.resolve("inputs.db").toString())) {
            db.recordEvaluationCycle("alpaca","ALPACA",open,true,0,0,0,0,0,
                    new ScanDetail(open,0,0,0,"SCANNED","SCAN_FIVE_REPAIRED,SCAN_SINGLE_READ,"
                            +"SCAN_WHOLE_POSSIBLE,SCAN_WHOLE_POSSIBLE,SCAN_PRICE_UNKNOWN,SCAN_ABOVE_CEILING,"
                            +"SCAN_BATCH_FAILED,SCAN_LAGGED_MINUTE,EV_SPARSE,EV_NO_HISTORY,EV_SPARSE,SCAN_PRIVATE_VALUE"));
            var d = SessionDiagnostics.read(db,"alpaca",open,close,open.plusSeconds(5));
            assertEquals(Map.of("SPARSE",2,"NO_HISTORY",1),d.get("entryExpectancy"));
            assertEquals(Map.of("FIVE_REPAIRED",1,"SINGLE_READ",1,"WHOLE_POSSIBLE",2,
                    "PRICE_UNKNOWN",1,"ABOVE_CEILING",1,"BATCH_FAILED",1,"LAGGED_MINUTE",1),d.get("scanInputs"));
            assertEquals(Map.of("UNCLASSIFIED",1),d.get("rejections"));
            assertFalse(d.toString().contains("PRIVATE_VALUE"));
        }
    }

    @TempDir Path dir;
    final Instant open = Instant.parse("2026-12-15T14:30:00Z");
    final Instant close = open.plusSeconds(23400);

    @Test void onlyEnumeratedEntryReasonsArePublicAndLegacyRowsRemainReadable() {
        try (var db = new TradeDatabase(dir.resolve("entry-reasons.db").toString())) {
            db.recordEvaluationCycle("alpaca","ALPACA",open,true,5,0,0,0,0,
                    new ScanDetail(open,5,0,0,"SCANNED",
                            "ENTRY_FILTER,ENTRY_HELD_LOSS,ENTRY_LUNCH,ENTRY_STOP_UNVERIFIED,ENTRY_PRIVATE_VALUE"));
            var summary = SessionDiagnostics.read(db,"alpaca",open,close,open.plusSeconds(5));
            assertEquals(Map.of("ENTRY_FILTER",1,"ENTRY_HELD_LOSS",1,"ENTRY_LUNCH",1,
                    "ENTRY_STOP_UNVERIFIED",1,"UNCLASSIFIED",1), summary.get("rejections"));
            assertFalse(summary.toString().contains("PRIVATE_VALUE"));
        }
    }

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

    @Test void staleScanSkipsAreNotBuyRejectionReasons() {
        try (var db = new TradeDatabase(dir.resolve("regime.db").toString())) {
            db.recordEvaluationCycle("alpaca", "ALPACA", open, true, 1, 0, 0, 2, 0,
                new ScanDetail(open, 1, 0, 0, "SCANNED",
                    "ANALYSIS_STALE,ANALYSIS_STALE,ENTRY_REGIME_UNKNOWN"));
            var legacy = SessionDiagnostics.read(db, "alpaca", open, close, open.plusSeconds(5));
            assertEquals(Map.of(), legacy.get("buyRegimeStops"));
            assertFalse(legacy.get("explanation").toString().contains("ANALYSIS_STALE"));
            var at = open.plusSeconds(20);
            db.recordEvaluationCycle("alpaca", "ALPACA", at, true, 2, 0, 0, 0, 0,
                new ScanDetail(at, 2, 0, 0, "SCANNED",
                    "REGIME_NO_VOLATILITY,BUY_REGIME_UNKNOWN,BUY_REGIME_UNKNOWN,BUY_REGIME_PRIVATE"));
            var data = SessionDiagnostics.read(db, "alpaca", open, close, at.plusSeconds(1));
            assertEquals("OBSERVED", data.get("status"));
            assertEquals(Map.of("REGIME_NO_VOLATILITY", 1), data.get("regimeScanWarnings"));
            assertEquals(Map.of("BUY_REGIME_UNKNOWN", 2), data.get("buyRegimeStops"));
            assertEquals(Map.of("ANALYSIS_STALE", 2, "ENTRY_REGIME_UNKNOWN", 1,
                    "UNCLASSIFIED", 1), data.get("rejections"));
            assertFalse(data.toString().contains("BUY_REGIME_PRIVATE"));
            assertTrue(data.get("explanation").toString().contains("regime checks: 2"));
        }
    }

    @Test void fractionalCauseAndRecoveredBarsAreNotAdditionalRejections() {
        try (var db = new TradeDatabase(dir.resolve("sizing.db").toString())) {
            db.recordEvaluationCycle("alpaca", "ALPACA", open, true, 1, 0, 0, 0, 0,
                new ScanDetail(open, 1, 0, 0, "SCANNED",
                    "FRACTIONAL,SIZE_PARITY,SCAN_MINUTE_RECOVERED,SIZE_PRIVATE"));
            var data = SessionDiagnostics.read(db, "alpaca", open, close, open.plusSeconds(5));
            assertEquals(Map.of("SIZE_PARITY", 1), data.get("fractionalLimits"));
            assertEquals(1, data.get("recoveredMinutes"));
            assertEquals(Map.of("FRACTIONAL", 1, "UNCLASSIFIED", 1), data.get("rejections"));
            assertFalse(data.toString().contains("SIZE_PRIVATE"));
        }
    }

    @Test void volatilityInputsAreNotRejectionsOrPrivateLabels() {
        try (var db = new TradeDatabase(dir.resolve("volatility.db").toString())) {
            db.recordEvaluationCycle("alpaca", "ALPACA", open, true, 1, 0, 0, 0, 0,
                new ScanDetail(open, 1, 0, 0, "SCANNED",
                    "SOURCE_SPY_REALIZED,BUY_REALIZED_RESTRICTED,SOURCE_PRIVATE"));
            var data = SessionDiagnostics.read(db, "alpaca", open, close, open.plusSeconds(5));
            assertEquals(Map.of("SPY_REALIZED", 1), data.get("volatilitySources"));
            assertEquals(Map.of("BUY_REALIZED_RESTRICTED", 1), data.get("buyRegimeStops"));
            assertEquals(Map.of("UNCLASSIFIED", 1), data.get("rejections"));
            assertFalse(data.toString().contains("SOURCE_PRIVATE"));
        }
    }

    @Test void correlatesBuyBlocksByCycleAcrossRestartWithoutGuessingTheSource() {
        String path = dir.resolve("scan-join.db").toString();
        try (var db = new TradeDatabase(path)) {
            db.recordEvaluationCycle("alpaca","ALPACA",open,true,2,0,0,0,0,
                new ScanDetail(open,2,0,0,"SCANNED",
                    "SOURCE_UNAVAILABLE,REGIME_NO_VOLATILITY,BUY_REGIME_UNKNOWN,BUY_REGIME_UNKNOWN"));
        }
        try (var db = new TradeDatabase(path)) {
            var boundary = open.plusSeconds(660);
            db.recordEvaluationCycle("alpaca","ALPACA",boundary,true,1,0,0,0,0,
                new ScanDetail(boundary,1,0,0,"SCANNED","SOURCE_UNAVAILABLE,BUY_REGIME_UNKNOWN,VOL_PRIVATE"));
            var later = boundary.plusSeconds(90);
            db.recordEvaluationCycle("alpaca","ALPACA",later,true,1,1,0,0,0,
                new ScanDetail(later,0,0,0,"SCANNED","SOURCE_SPY_REALIZED,VOL_WINDOW_RECOVERED,MODE_WEAK_BULL,PHASE_READY,EVENT_NEW_BAR,EVENT_REPEATED"));
            var d = SessionDiagnostics.read(db,"alpaca",open,close,later.plusSeconds(3));
            assertEquals(Map.of("UNAVAILABLE",3),d.get("buySignalsBySource"));
            assertEquals(2,d.get("unknownBuyCycles"));
            assertEquals(2,d.get("unknownBuyBlocksFirst11Minutes"));
            assertEquals(boundary.toString(),d.get("lastUnknownBuyCycle"));
            assertEquals("SPY_REALIZED",d.get("lastScanSource"));
            assertEquals(Map.of("WEAK_BULL",1),d.get("recordedRegimes"));
            assertEquals("READY",d.get("lastEntryPhase"));
            assertEquals(Map.of("NEW_BAR",1,"REPEATED",1),d.get("entryBarEvents"));
            assertEquals(Map.of("VOL_WINDOW_RECOVERED",1),d.get("volatilityDetails"));
            assertFalse(d.toString().contains("VOL_PRIVATE"));
        }
    }

    @Test void decisionsAreSeparateFromRejectionsAndNeverExposeRawReasons() {
        try (var db = new TradeDatabase(dir.resolve("decisions.db").toString())) {
            db.recordEvaluationCycle("alpaca","ALPACA",open,true,4,2,0,0,0,
                new ScanDetail(open,1,1,0,"SCANNED",
                    "DEC_MTF_HOLD,DEC_MTF_SELL,DEC_BUY,DEC_MTF_UNAVAILABLE,BUY_REGIME_UNKNOWN,DEC_PRIVATE_VALUE,RAW_WEAK_BEAR,MODE_RANGE_BOUND,SHADOW_MIXED_FILTERED_BUY_LIVE_OTHER,SHADOW_PRIVATE_VALUE,RULE_ORB_TREND,PROBE_MACD_NOT_GROWING,RULE_PRIVATE_VALUE"));
            var data = SessionDiagnostics.read(db,"alpaca",open,close,open.plusSeconds(10));
            assertEquals(Map.of("WEAK_BEAR_TO_RANGE_BOUND",1),data.get("regimeRouting"));
            assertEquals(Map.of("RANGE_BOUND", Map.of("DEC_MTF_HOLD",1,"DEC_MTF_SELL",1,"DEC_BUY",1,
                    "DEC_MTF_UNAVAILABLE",1,"RULE_ORB_TREND",1,"PROBE_MACD_NOT_GROWING",1)),data.get("decisionsByRegime"));
            assertEquals(Map.of("ORB_TREND",1),data.get("strategyGates"));
            assertEquals(Map.of("MACD_NOT_GROWING",1),data.get("shadowStrategyGates"));
            assertEquals(Map.of("MIXED_FILTERED_BUY_LIVE_OTHER",1),data.get("mtfShadow"));
            assertEquals(Map.of("MTF_HOLD",1,"MTF_SELL",1,"BUY",1,"MTF_UNAVAILABLE",1),data.get("decisionReasons"));
            assertEquals(Map.of("UNCLASSIFIED",1),data.get("rejections"));
            assertEquals(Map.of("BUY_REGIME_UNKNOWN",1),data.get("buyRegimeStops"));
            assertFalse(data.toString().contains("PRIVATE_VALUE"));
        }
    }
}
