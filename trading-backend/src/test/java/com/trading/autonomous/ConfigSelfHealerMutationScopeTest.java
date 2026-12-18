package com.trading.autonomous;

import com.trading.api.MutationAdmissionFixture;
import com.trading.api.ResilientBrokerClient;
import com.trading.config.Config;
import com.trading.persistence.TradeDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Uses only synthetic temp files and mocked DB/sandbox; never launches a bot process. */
class ConfigSelfHealerMutationScopeTest {
    private static final String ORIGINAL = "synthetic.feature=true\n";
    private static final String PRIOR_BACKUP = "untouched previous backup\n";
    private static final ErrorDetector.ErrorAnalysis ANALYSIS = new ErrorDetector.ErrorAnalysis(
            "SyntheticError", "synthetic failure",
            new ErrorDetector.ErrorPattern("SYNTHETIC", "synthetic", ErrorDetector.Severity.MEDIUM,
                    "test toggle", Map.of("synthetic.feature", "false")),
            ErrorDetector.Severity.MEDIUM, 5, true, "test");

    @TempDir Path temp;
    private final Config config = mock(Config.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    private final ErrorDetector detector = mock(ErrorDetector.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    private final TradeDatabase db = mock(TradeDatabase.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
    private final OfflineSandboxTestCapability sandbox = mock(OfflineSandboxTestCapability.class, withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));

    private ConfigSelfHealer create(ExecutorService worker) throws Exception {
        Files.writeString(temp.resolve("test.properties"), ORIGINAL);
        Files.writeString(temp.resolve("backup.properties"), PRIOR_BACKUP);
        return new ConfigSelfHealer(config, detector, db, temp.resolve("test.properties"),
                temp.resolve("backup.properties"), sandbox, worker, () -> null);
    }

    @Test void queuedHealDefersOnWorkerBeforeAnyFileOrDatabaseMutation() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        var healer = create(worker);
        var blockerStarted = new CountDownLatch(1);
        var releaseBlocker = new CountDownLatch(1);
        try {
            worker.submit(() -> {
                blockerStarted.countDown();
                try {
                    releaseBlocker.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(blockerStarted.await(5, TimeUnit.SECONDS));
            // Submit while admission is open, then freeze before the task can
            // start. Merely checking admission at submission is insufficient.
            var future = healer.heal(ANALYSIS);
            try (var lease = MutationAdmissionFixture.freeze()) {
                releaseBlocker.countDown();
                var result = future.get(5, TimeUnit.SECONDS);
                assertFalse(result.success());
                assertEquals(ResilientBrokerClient.BACKGROUND_MUTATION_DEFERRED, result.message());
                assertNull(result.appliedAdjustments());
                assertEquals(ORIGINAL, Files.readString(temp.resolve("test.properties")));
                assertEquals(PRIOR_BACKUP, Files.readString(temp.resolve("backup.properties")));
                verifyNoInteractions(db, detector, sandbox, config);
                assertEquals(0, healer.getStatistics().get("totalHeals"));
            }
        } finally {
            releaseBlocker.countDown();
            healer.shutdown();
            worker.shutdownNow();
        }
    }

    @Test void unverifiedRealSandboxDefersBeforeAnyFileOrDatabaseMutation() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        var realSandbox = new SandboxTester(temp.resolve("never-launch.jar"));
        Files.writeString(temp.resolve("test.properties"), ORIGINAL);
        Files.writeString(temp.resolve("backup.properties"), PRIOR_BACKUP);
        var healer = new ConfigSelfHealer(config, detector, db, temp.resolve("test.properties"),
                temp.resolve("backup.properties"), realSandbox, worker, () -> null);
        try {
            var result = healer.heal(ANALYSIS).get(5, TimeUnit.SECONDS);
            assertFalse(result.success());
            assertEquals(SandboxTester.OFFLINE_SANDBOX_UNVERIFIED, result.message());
            assertNull(result.appliedAdjustments());
            assertEquals(ORIGINAL, Files.readString(temp.resolve("test.properties")));
            assertEquals(PRIOR_BACKUP, Files.readString(temp.resolve("backup.properties")));
            assertEquals(0, healer.getStatistics().get("totalHeals"));
            assertEquals(false, healer.getStatistics().get("offlineSandboxVerified"));
            assertEquals(false, healer.getStatistics().get("canHeal"));
            verifyNoInteractions(db, detector, config);
            try (var lease = MutationAdmissionFixture.freeze()) {
                assertNotNull(lease);
            }
        } finally {
            healer.shutdown();
            worker.shutdownNow();
        }
    }

    @Test void rollbackAndAuditRemainInWorkerScopeAfterSandboxFailure() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        var healer = create(worker);
        try {
            // Test-only fake capability; the real implementation never authorizes this path.
            when(sandbox.isOfflineExecutionVerified()).thenReturn(true);
            when(sandbox.testConfigChange(anyMap(), eq("SYNTHETIC"))).thenAnswer(call -> {
                MutationAdmissionFixture.assertCurrentThreadAdmitted();
                assertTrue(Files.readString(temp.resolve("test.properties")).contains("synthetic.feature=false"));
                assertEquals(ORIGINAL, Files.readString(temp.resolve("backup.properties")));
                return java.util.concurrent.CompletableFuture.completedFuture(
                        new SandboxTester.TestResult(false, "mock failure", null));
            });
            doAnswer(call -> {
                MutationAdmissionFixture.assertCurrentThreadAdmitted();
                assertEquals(ORIGINAL, Files.readString(temp.resolve("test.properties")));
                return null;
            }).when(db).saveBotState(startsWith("config_heal:"), anyString());

            var result = healer.heal(ANALYSIS).get(5, TimeUnit.SECONDS);
            assertFalse(result.success());
            assertNull(result.appliedAdjustments());
            assertEquals(ORIGINAL, Files.readString(temp.resolve("test.properties")));
            verify(db).saveBotState(startsWith("config_heal:"), contains("\"success\":false"));
            verify(detector, never()).resetCounts(anyString());
            // Scope is released before the future completes.
            try (var lease = MutationAdmissionFixture.freeze()) {
                assertNotNull(lease);
            }
        } finally {
            healer.shutdown();
            worker.shutdownNow();
        }
    }

    @Test void successAuditAndErrorResetRemainInScope() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        var healer = create(worker);
        try {
            // Test-only fake capability; the real implementation never authorizes this path.
            when(sandbox.isOfflineExecutionVerified()).thenReturn(true);
            when(sandbox.testConfigChange(anyMap(), eq("SYNTHETIC"))).thenAnswer(call -> {
                MutationAdmissionFixture.assertCurrentThreadAdmitted();
                return java.util.concurrent.CompletableFuture.completedFuture(
                        new SandboxTester.TestResult(true, "mock pass", new SandboxTester.TestMetrics()));
            });
            doAnswer(call -> { MutationAdmissionFixture.assertCurrentThreadAdmitted(); return null; })
                    .when(detector).resetCounts("SYNTHETIC");
            doAnswer(call -> { MutationAdmissionFixture.assertCurrentThreadAdmitted(); return null; })
                    .when(db).saveBotState(startsWith("config_heal:"), anyString());

            var result = healer.heal(ANALYSIS).get(5, TimeUnit.SECONDS);
            assertTrue(result.success());
            assertEquals(ANALYSIS.pattern().configAdjustments(), result.appliedAdjustments());
            assertTrue(Files.readString(temp.resolve("test.properties")).contains("synthetic.feature=false"));
            verify(detector).resetCounts("SYNTHETIC");
            verify(db).saveBotState(startsWith("config_heal:"), contains("\"success\":true"));
            try (var lease = MutationAdmissionFixture.freeze()) {
                assertNotNull(lease);
            }
        } finally {
            healer.shutdown();
            worker.shutdownNow();
        }
    }
}
