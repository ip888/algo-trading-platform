package com.trading.api;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class BrokerMutationBarrierTest {
    static void awaitClosed(BrokerMutationBarrier barrier) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!barrier.admissionClosed() && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertTrue(barrier.admissionClosed(), "drain must close admission before waiting");
    }

    @Test void frozenRejectsNewWritesAndOnlyOwnerCanReopen() throws Exception {
        var barrier = new BrokerMutationBarrier();
        var first = barrier.tryFreeze(Duration.ZERO).orElseThrow();
        assertThrows(BrokerMutationBarrier.MutationFrozen.class, barrier::enterMutation);
        assertTrue(barrier.tryFreeze(Duration.ZERO).isEmpty());
        first.close();
        var second = barrier.tryFreeze(Duration.ZERO).orElseThrow();
        first.close();
        assertThrows(BrokerMutationBarrier.MutationFrozen.class, barrier::enterMutation);
        second.close();
        try (var admitted = barrier.enterMutation()) { assertNotNull(admitted); }
    }

    @Test void timeoutDoesNotClaimDrainAndReopensAdmission() throws Exception {
        var barrier = new BrokerMutationBarrier();
        try (var pending = barrier.enterMutation(); var pool = Executors.newSingleThreadExecutor()) {
            assertTrue(pool.submit(() -> barrier.tryFreeze(Duration.ZERO)).get(2, TimeUnit.SECONDS).isEmpty());
            pool.submit(() -> {
                try (var next = barrier.enterMutation()) { assertNotNull(next); }
            }).get(2, TimeUnit.SECONDS);
        }
        try (var lease = barrier.tryFreeze(Duration.ZERO).orElseThrow()) {
            assertThrows(BrokerMutationBarrier.MutationFrozen.class, barrier::enterMutation);
        }
    }

    @Test void freezeAllowsAdmittedNestedWriteButRejectsNewThreadAndWaitsForOuterScope() throws Exception {
        var barrier = new BrokerMutationBarrier();
        var pending = barrier.enterMutation();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var future = pool.submit(() -> barrier.tryFreeze(Duration.ofSeconds(5)));
            awaitClosed(barrier);
            pool.submit(() -> assertThrows(BrokerMutationBarrier.MutationFrozen.class,
                barrier::enterMutation)).get(2, TimeUnit.SECONDS);
            assertFalse(future.isDone(), "outer operation has not returned");
            // A previously admitted operation must be able to complete its
            // nested HTTP send even if freeze started after its durable claim.
            try (var transport = barrier.enterMutation()) {
                assertFalse(future.isDone());
            }
            assertFalse(future.isDone(), "transport ended but durable acknowledgement may remain");
            pending.close();
            try (var lease = future.get(2, TimeUnit.SECONDS).orElseThrow()) {
                assertThrows(BrokerMutationBarrier.MutationFrozen.class, barrier::enterMutation);
            }
        } finally { pending.close(); }
    }

    @Test void permitDoubleCloseCannotFalselyDrainAnotherWrite() throws Exception {
        var barrier = new BrokerMutationBarrier();
        var first = barrier.enterMutation();
        try (var second = barrier.enterMutation(); var pool = Executors.newSingleThreadExecutor()) {
            first.close();
            first.close();
            assertTrue(pool.submit(() -> barrier.tryFreeze(Duration.ZERO)).get(2, TimeUnit.SECONDS).isEmpty());
        }
        try (var lease = barrier.tryFreeze(Duration.ZERO).orElseThrow()) {
            assertThrows(BrokerMutationBarrier.MutationFrozen.class, barrier::enterMutation);
        }
    }

    @Test void interruptedDrainReopensAdmission() throws Exception {
        var barrier = new BrokerMutationBarrier();
        var pending = barrier.enterMutation();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var done = new CountDownLatch(1);
            var future = pool.submit(() -> {
                try { barrier.tryFreeze(Duration.ofSeconds(5)); }
                catch (InterruptedException expected) { Thread.currentThread().interrupt(); }
                finally { done.countDown(); }
            });
            awaitClosed(barrier);
            future.cancel(true);
            assertTrue(done.await(2, TimeUnit.SECONDS));
            pool.submit(() -> {
                try (var next = barrier.enterMutation()) { assertNotNull(next); }
            }).get(2, TimeUnit.SECONDS);
        } finally { pending.close(); }
    }

    @Test void otherThreadCannotClosePermitAndFalselyClaimDrain() throws Exception {
        var barrier = new BrokerMutationBarrier();
        try (var pending = barrier.enterMutation(); var pool = Executors.newSingleThreadExecutor()) {
            pool.submit(() -> assertThrows(IllegalStateException.class, pending::close)).get(2, TimeUnit.SECONDS);
            assertTrue(pool.submit(() -> barrier.tryFreeze(Duration.ZERO)).get(2, TimeUnit.SECONDS).isEmpty());
        }
        barrier.tryFreeze(Duration.ZERO).orElseThrow().close();
    }

    @Test void admissionOwnerCannotWaitForItsOwnScope() throws Exception {
        var barrier = new BrokerMutationBarrier();
        try (var pending = barrier.enterMutation()) {
            assertTrue(barrier.tryFreeze(Duration.ofSeconds(1)).isEmpty());
            assertFalse(barrier.admissionClosed());
        }
    }
}
