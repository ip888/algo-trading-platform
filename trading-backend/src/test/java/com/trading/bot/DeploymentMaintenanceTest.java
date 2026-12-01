package com.trading.bot;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class DeploymentMaintenanceTest {
    @Test
    void markerSurvivesProcessReplacementAndOnlyItsRemovalAllowsEntries(@TempDir Path directory)
        throws Exception {
        Path marker = directory.resolve("deployment-maintenance.json");
        assertFalse(DeploymentMaintenance.isActive(marker));
        Files.writeString(marker, "{\"release\":\"test\"}");
        assertTrue(DeploymentMaintenance.isActive(marker));
        // Malformed content must never turn a protective lock into permission to trade.
        Files.writeString(marker, "incomplete");
        assertTrue(DeploymentMaintenance.isActive(marker));
        Files.delete(marker);
        assertFalse(DeploymentMaintenance.isActive(marker));
    }
}
