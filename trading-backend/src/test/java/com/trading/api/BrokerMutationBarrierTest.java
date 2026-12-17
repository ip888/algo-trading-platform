package com.trading.api;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class BrokerMutationBarrierTest {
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
        try (var pending = barrier.enterMutation()) {
            assertTrue(barrier.tryFreeze(Duration.ZERO).isEmpty());
            try (var next = barrier.enterMutation()) { assertNotNull(next); }
        }
        try (var lease = barrier.tryFreeze(Duration.ZERO).orElseThrow()) {
            assertThrows(BrokerMutationBarrier.MutationFrozen.class, barrier::enterMutation);
        }
    }

    @Test void freezeWaitsForAdmittedWriteAndRejectsLaterWrite() throws Exception {
        var barrier = new BrokerMutationBarrier();
        var pending = barrier.enterMutation();
        var entered = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var future = pool.submit(() -> {
                entered.countDown();
                return barrier.tryFreeze(Duration.ofSeconds(5));
            });
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            boolean rejected = false;
            while (System.nanoTime() < deadline) {
                try (var late = barrier.enterMutation()) { Thread.yield(); }
                catch (BrokerMutationBarrier.MutationFrozen expected) { rejected = true; break; }
            }
            assertTrue(rejected, "drain must close admission before waiting");
            assertFalse(future.isDone(), "existing write has not returned");
            pending.close();
            try (var lease = future.get(2, TimeUnit.SECONDS).orElseThrow()) {
                assertThrows(BrokerMutationBarrier.MutationFrozen.class, barrier::enterMutation);
            }
        } finally { pending.close(); }
    }

    @Test void permitDoubleCloseCannotFalselyDrainAnotherWrite() throws Exception {
        var barrier = new BrokerMutationBarrier();
        var first = barrier.enterMutation();
        try (var second = barrier.enterMutation()) {
            first.close();
            first.close();
            assertTrue(barrier.tryFreeze(Duration.ZERO).isEmpty());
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
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            boolean rejected = false;
            while (System.nanoTime() < deadline) {
                try (var late = barrier.enterMutation()) { Thread.yield(); }
                catch (BrokerMutationBarrier.MutationFrozen expected) { rejected = true; break; }
            }
            assertTrue(rejected);
            future.cancel(true);
            assertTrue(done.await(2, TimeUnit.SECONDS));
            try (var next = barrier.enterMutation()) { assertNotNull(next); }
        } finally { pending.close(); }
    }
}
