package com.trading.portfolio;

import com.trading.analysis.CorrelationCalculator.PortfolioCorrelation;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class CorrelationEntryGateCoverageTest {
    private PortfolioCorrelation analysis(Map<String, Double> row) {
        return new PortfolioCorrelation(Map.of("SPY", row), List.of(), 0, 1);
    }

    @Test void configuredThresholdBelowTheLegacySummaryThresholdStillCounts() {
        assertEquals(1, EntryEvaluator.countRelatedExposures(analysis(Map.of("QQQ", 0.6)), "SPY", List.of("QQQ"), 0.5));
        assertEquals(0, EntryEvaluator.countRelatedExposures(analysis(Map.of("QQQ", 0.6)), "SPY", List.of("QQQ"), 0.7));
    }

    @Test void inverseExposureRetainsExistingAbsoluteCorrelationSemantics() {
        assertEquals(1, EntryEvaluator.countRelatedExposures(analysis(Map.of("SH", -0.9)), "SPY", List.of("SH"), 0.7));
    }

    @Test void missingNonfiniteAndOutOfRangeExposureAreUnknown() {
        for (var row : List.of(Map.<String, Double>of(), Map.of("QQQ", Double.NaN), Map.of("QQQ", 1.1))) {
            assertThrows(IllegalStateException.class, () ->
                EntryEvaluator.countRelatedExposures(analysis(row), "SPY", List.of("QQQ"), 0.7));
        }
    }

    @Test void duplicateHeldSymbolsAndCandidateSelfDoNotInflateTheCount() {
        assertEquals(1, EntryEvaluator.countRelatedExposures(
            analysis(Map.of("QQQ", 0.9, "SPY", 1.0)), "spy", List.of("qqq", "QQQ", "SPY"), 0.7));
    }

    @Test void invalidThresholdOrMissingCandidateCoverageIsUnknown() {
        assertThrows(IllegalStateException.class, () -> EntryEvaluator.countRelatedExposures(analysis(Map.of()), "SPY", List.of("QQQ"), Double.NaN));
        assertThrows(IllegalStateException.class, () -> EntryEvaluator.countRelatedExposures(analysis(Map.of()), "SPY", List.of("QQQ"), 0));
        assertThrows(IllegalStateException.class, () -> EntryEvaluator.countRelatedExposures(
            new PortfolioCorrelation(Map.of(), List.of(), 0, 1), "SPY", List.of("QQQ"), 0.7));
    }
}
