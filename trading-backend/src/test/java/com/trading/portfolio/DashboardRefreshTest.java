package com.trading.portfolio;

import com.trading.analysis.MarketAnalyzer.MarketAnalysis;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DashboardRefreshTest {
    @Test void noViewerDoesNotRequestOrPublishDashboardData() {
        ProfileManager.publishDashboard(0, () -> fail("unexpected read"), a -> fail("unexpected broadcast"));
    }

    @Test void oneSnapshotPerCycleRegardlessOfViewerCount() {
        var first = new MarketAnalysis(null, 20, 50, Map.of(), "first");
        var second = new MarketAnalysis(null, 20, 50, Map.of(), "second");
        var queue = new ArrayDeque<>(List.of(first, second));
        var observed = new ArrayList<MarketAnalysis>();
        ProfileManager.publishDashboard(3, queue::remove, observed::add);
        assertEquals(List.of(first), observed);
        assertEquals(1, queue.size());
        ProfileManager.publishDashboard(1, queue::remove, observed::add);
        assertEquals(List.of(first, second), observed);
    }
}
