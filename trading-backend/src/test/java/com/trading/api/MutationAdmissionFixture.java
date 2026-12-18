package com.trading.api;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Test-only access to the inactive process-local mutation barrier. */
public final class MutationAdmissionFixture {
    private MutationAdmissionFixture() {}

    public static AutoCloseable freeze() throws InterruptedException {
        return AlpacaClient.MUTATIONS.tryFreeze(Duration.ZERO).orElseThrow();
    }

    public static void assertCurrentThreadAdmitted() throws InterruptedException {
        var lease = AlpacaClient.MUTATIONS.tryFreeze(Duration.ZERO);
        try {
            assertTrue(lease.isEmpty(), "worker's local mutation escaped its scope");
            assertFalse(AlpacaClient.MUTATIONS.admissionClosed());
        } finally {
            lease.ifPresent(BrokerMutationBarrier.Lease::close);
        }
    }
}
