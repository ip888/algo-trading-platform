package com.trading.autonomous;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;

// Package-private seam for an explicitly reviewed future offline implementation
// and isolated unit tests. Production constructs only the final refusing class.
interface OfflineSandboxTestCapability {
    boolean isOfflineExecutionVerified();
    CompletableFuture<SandboxTester.TestResult> testConfigChange(
        Map<String, String> configChanges, String testReason);
    void shutdown();
}

/**
 * Fail-closed placeholder for an offline configuration test capability.
 *
 * The former child-process implementation inherited the parent's environment
 * and copied config.properties. Paper/test flags did not isolate the broker
 * credentials, endpoint, or database. A process-local admission barrier cannot
 * certify a different JVM. Do not launch any bot until a genuinely isolated,
 * broker-free offline test implementation is reviewed and verified.
 */
public final class SandboxTester implements OfflineSandboxTestCapability {
    private static final Logger logger = LoggerFactory.getLogger(SandboxTester.class);
    static final String OFFLINE_SANDBOX_UNVERIFIED = "OFFLINE_SANDBOX_ISOLATION_UNVERIFIED";

    public SandboxTester(Path botJarPath) {
        // Retain the construction API without reading the path or preparing
        // a child process. No runtime option can enable the unsafe old path.
        logger.warn("Offline sandbox unavailable: isolation not verified");
    }

    /** Internal capability check, not a settings flag or operator override. */
    @Override
    public boolean isOfflineExecutionVerified() {
        return false;
    }

    /**
     * Direct calls are also refused; callers cannot bypass the self-healer's
     * admission check and accidentally launch a live-connected child.
     */
    @Override
    public CompletableFuture<TestResult> testConfigChange(
            Map<String, String> configChanges, String testReason) {
        return CompletableFuture.completedFuture(
            new TestResult(false, OFFLINE_SANDBOX_UNVERIFIED, null));
    }

    @Override
    public void shutdown() {
        // No executor or subprocess is created by this implementation.
    }

    public static class TestMetrics {
        private int cycleCount = 0;
        private int errorCount = 0;
        private int tradeCount = 0;
        private final List<String> errors = new ArrayList<>();
        private Duration duration;
        private String failureReason;
        
        void recordCycle() { cycleCount++; }
        void recordError(String error) { 
            errorCount++; 
            errors.add(error);
        }
        void recordTrade() { tradeCount++; }
        void finalize(Duration d) { this.duration = d; }
        void setFailureReason(String reason) { this.failureReason = reason; }
        
        int cycleCount() { return cycleCount; }
        int errorCount() { return errorCount; }
        int tradeCount() { return tradeCount; }
        Duration duration() { return duration; }
        String getFailureReason() { return failureReason; }
        
        boolean hasCriticalErrors() {
            return errors.stream().anyMatch(e -> 
                e.contains("OutOfMemory") || 
                e.contains("StackOverflow") ||
                e.contains("NullPointer"));
        }
    }
    
    public record TestResult(
        boolean passed,
        String message,
        TestMetrics metrics
    ) {}
}
