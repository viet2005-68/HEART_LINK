package com.example.heartlink.common.traffic;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounds admitted swipe requests before controller dispatch starts a database transaction. */
@Component
public class SwipeAdmissionGate {
    private final SwipeAdmissionProperties properties;
    private final Semaphore permits;
    private final Semaphore waitingSlots;
    private final long acquireTimeoutNanos;
    private final SwipeAdmissionMetrics metrics;

    public SwipeAdmissionGate(SwipeAdmissionProperties properties, SwipeAdmissionMetrics metrics) {
        if (properties.getMaximumInFlight() < 1) {
            throw new IllegalArgumentException("Swipe admission maximum-in-flight must be positive");
        }
        requireNonNegative(properties.getAcquireTimeout(), "acquire-timeout");
        requireNonNegative(properties.getRetryAfter(), "retry-after");
        try {
            this.acquireTimeoutNanos = properties.getAcquireTimeout().toNanos();
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException("Swipe admission acquire-timeout exceeds the supported range", exception);
        }
        this.properties = properties;
        this.permits = new Semaphore(properties.getMaximumInFlight(), true);
        this.waitingSlots = new Semaphore(properties.getMaximumInFlight());
        this.metrics = metrics;
    }

    /** Returns null when capacity is unavailable within the configured finite wait. */
    public Permit acquire() {
        if (!properties.isEnabled()) {
            return Permit.noop();
        }

        boolean acquired;
        try {
            acquired = tryAcquire();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            metrics.rejected();
            return null;
        }
        if (!acquired) {
            metrics.rejected();
            return null;
        }

        try {
            metrics.admitted();
        } catch (RuntimeException exception) {
            permits.release();
            throw exception;
        }
        return new Permit(permits, metrics);
    }

    private boolean tryAcquire() throws InterruptedException {
        // A timed zero-wait acquisition still honors the existing admission queue.
        if (permits.tryAcquire(0, TimeUnit.NANOSECONDS)) {
            return true;
        }
        if (acquireTimeoutNanos == 0 || !waitingSlots.tryAcquire()) {
            return false;
        }
        try {
            return permits.tryAcquire(acquireTimeoutNanos, TimeUnit.NANOSECONDS);
        } finally {
            waitingSlots.release();
        }
    }

    private static void requireNonNegative(Duration value, String name) {
        if (value == null || value.isNegative()) {
            throw new IllegalArgumentException("Swipe admission " + name + " must not be negative");
        }
    }

    public static final class Permit implements AutoCloseable {
        private final Semaphore semaphore;
        private final SwipeAdmissionMetrics metrics;
        private final AtomicBoolean closed = new AtomicBoolean();

        private Permit(Semaphore semaphore, SwipeAdmissionMetrics metrics) {
            this.semaphore = semaphore;
            this.metrics = metrics;
        }

        private static Permit noop() {
            return new Permit(null, null);
        }

        @Override
        public void close() {
            if (semaphore == null || !closed.compareAndSet(false, true)) {
                return;
            }
            try {
                metrics.released();
            } finally {
                semaphore.release();
            }
        }
    }
}
