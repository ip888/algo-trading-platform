package com.trading.api;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Process-local admission barrier for synchronous mutation scopes. The outer
 * scope must be acquired BEFORE a durable intent is claimed and held through
 * the operation's final local acknowledgement or failure. Nested transport
 * scopes on the same thread remain admitted during drain, so the barrier cannot
 * interrupt an already admitted logical operation between its journal write and
 * the broker request. This does not resolve ambiguous broker acknowledgements,
 * external executions, or unrelated database writers. No production activation.
 */
final class BrokerMutationBarrier {
    private final Map<Thread,Integer> scopes = new HashMap<>();
    private Lease owner;

    static final class MutationFrozen extends IllegalStateException {
        MutationFrozen() { super("Broker mutation admission is frozen"); }
    }

    synchronized Permit enterMutation() {
        Thread caller = Thread.currentThread();
        Integer depth = scopes.get(caller);
        if (owner != null && depth == null) throw new MutationFrozen();
        scopes.put(caller, depth == null ? 1 : Math.incrementExact(depth));
        return new Permit(caller);
    }

    /**
     * Closes admission to new threads before waiting for all admitted scopes
     * (including synchronous nested transport requests). A caller that itself
     * holds a scope cannot freeze and wait for itself. Timeout/interruption
     * reopens admission. One freeze owner at a time.
     */
    synchronized Optional<Lease> tryFreeze(Duration timeout) throws InterruptedException {
        if (timeout == null || timeout.isNegative() || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("Invalid drain timeout");
        }
        if (owner != null || scopes.containsKey(Thread.currentThread())) return Optional.empty();
        Lease candidate = new Lease();
        owner = candidate;
        long started = System.nanoTime();
        long budget = timeout.toNanos();
        boolean acquired = false;
        try {
            while (!scopes.isEmpty()) {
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

    // Diagnostic for tests/coordinator logic: closed admission alone says
    // nothing about active operation count or completion of durable writes.
    synchronized boolean admissionClosed() {
        return owner != null;
    }

    final class Permit implements AutoCloseable {
        private final Thread admittedThread;
        private boolean closed;
        private Permit(Thread admittedThread) { this.admittedThread = admittedThread; }
        @Override public void close() {
            synchronized (BrokerMutationBarrier.this) {
                if (Thread.currentThread() != admittedThread) {
                    throw new IllegalStateException("Mutation permit is thread-owned");
                }
                if (closed) return;
                closed = true;
                int depth = scopes.get(admittedThread);
                if (depth == 1) {
                    scopes.remove(admittedThread);
                } else {
                    scopes.put(admittedThread, depth - 1);
                }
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

