package com.trading.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class EvaluationBucketTest {
    @TempDir Path directory;

    @Test
    void countersSurviveRestartAndKeepFailureSeparateFromCompletion() {
        String path = directory.resolve("counts.db").toString();
        Instant start = Instant.parse("2026-12-01T15:15:00Z");
        try (var db = new TradeDatabase(path)) {
            db.recordEvaluationCycle("alpaca", "MAIN", start.plusSeconds(5), true, 3, 2, 1, 1, 0);
            db.recordEvaluationCycle("alpaca", "MAIN", start.plusSeconds(8), false, 1, 1, 0, 0, 1);
        }
        try (var db = new TradeDatabase(path)) {
            db.recordEvaluationCycle("alpaca", "MAIN", start.plusSeconds(300), true, 1, 0, 0, 0, 0);
            db.recordEvaluationCycle("alpaca", "SECOND", start.plusSeconds(11), false, 0, 0, 0, 0, 0);
            var rows = db.loadEvaluationBuckets(start, start.plusSeconds(300));
            assertEquals(2, rows.size());
            assertEquals(new TradeDatabase.EvaluationBucket(start, "alpaca", "MAIN", 1, 1,
                    4, 3, 1, 1, 1, start.plusSeconds(5)), rows.get(0));
            assertNull(rows.get(1).lastCompleted());
            assertEquals(1, db.loadEvaluationBuckets(start.plusSeconds(300), start.plusSeconds(600)).size());
            assertTrue(db.loadEvaluationBuckets(start.minusSeconds(300), start).isEmpty());
        }
    }
}
