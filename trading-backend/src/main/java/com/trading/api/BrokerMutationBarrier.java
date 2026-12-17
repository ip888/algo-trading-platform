package com.trading.api;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Process-local HTTP mutation admission barrier. Not a release authorization:
 * draining the transport cannot resolve an ambiguous broker acknowledgement,
 * a durable intent, or a broker-side execution. No production activation yet.
 */
final class BrokerMutationBarrier {
    private int active;
    private Lease owner;

    static final class MutationFrozen extends IllegalStateException {
        MutationFrozen() { super("Broker mutation admission is frozen"); }
    }

    synchronized Permit enterMutation() {
        if (owner != null) throw new MutationFrozen();
        active++;
        return new Permit();
    }

    /**
     * Closes admission before waiting. Returns a lease only after admitted HTTP
     * operations have returned. On timeout or interruption reopens admission.
     * One owner at a time; read-only requests are not admitted through this gate.
     */
    synchronized Optional<Lease> tryFreeze(Duration timeout) throws InterruptedException {
        if (timeout == null || timeout.isNegative() || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("Invalid drain timeout");
        }
        if (owner != null) return Optional.empty();
        Lease candidate = new Lease();
        owner = candidate;
        long started = System.nanoTime();
        long budget = timeout.toNanos();
        boolean acquired = false;
        try {
            while (active != 0) {
                long remaining = budget - (System.nanoTime() - started);
                if (remaining <= 0) return Optional.empty();
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
            acquired = true;
            return Optional.of(candidate);
        } finally {
            if (!acquired && owner == candidate) {
                owner = null;
                notifyAll();
            }
        }
    }

    final class Permit implements AutoCloseable {
        private boolean closed;
        @Override public void close() {
            synchronized (BrokerMutationBarrier.this) {
                if (closed) return;
                closed = true;
                active--;
                BrokerMutationBarrier.this.notifyAll();
            }
        }
    }

    final class Lease implements AutoCloseable {
        @Override public void close() {
            synchronized (BrokerMutationBarrier.this) {
                if (owner != this) return;
                owner = null;
                BrokerMutationBarrier.this.notifyAll();
            }
        }
    }
}
