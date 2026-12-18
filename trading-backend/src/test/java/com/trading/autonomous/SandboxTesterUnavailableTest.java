package com.trading.autonomous;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Direct calls must not bypass the real offline sandbox capability gate. */
class SandboxTesterUnavailableTest {
    @TempDir Path temp;

    @Test void directRealSandboxRequestIsRefusedWithoutAnyProcessOrFileSetup() throws Exception {
        // Deliberately absent JAR: even a regression must not launch a process.
        var tester = new SandboxTester(temp.resolve("never-launch.jar"));
        try {
            assertFalse(tester.isOfflineExecutionVerified());
            var future = tester.testConfigChange(Map.of("synthetic.feature", "false"), "test");
            assertTrue(future.isDone());
            var result = future.get(1, TimeUnit.SECONDS);
            assertFalse(result.passed());
            assertEquals(SandboxTester.OFFLINE_SANDBOX_UNVERIFIED, result.message());
            assertNull(result.metrics());
            try (var files = Files.list(temp)) {
                assertEquals(List.of(), files.toList());
            }
        } finally {
            tester.shutdown();
        }
    }
}
