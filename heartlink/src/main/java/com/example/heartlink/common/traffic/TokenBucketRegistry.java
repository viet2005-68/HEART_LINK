package com.example.heartlink.common.traffic;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** In-process, bounded token-bucket state; it does not promise a cluster-wide quota. */
public final class TokenBucketRegistry {
    private final ConcurrentHashMap<Key, Bucket> buckets = new ConcurrentHashMap<>();
    private final Object admissionLock = new Object();
    private final int maximumEntries;
    private final Duration idleTtl;

    public TokenBucketRegistry(int maximumEntries, Duration idleTtl) {
        if (maximumEntries < 1) {
            throw new IllegalArgumentException("maximumEntries must be positive");
        }
        if (idleTtl == null || idleTtl.isZero() || idleTtl.isNegative()) {
            throw new IllegalArgumentException("idleTtl must be positive");
        }
        this.maximumEntries = maximumEntries;
        this.idleTtl = idleTtl;
    }

    /** Atomically consumes one token for a stable principal/route key. */
    public Decision consume(Key key, Policy policy, Instant now) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(now, "now");

        while (true) {
            Bucket bucket = buckets.get(key);
            if (bucket == null) {
                bucket = admit(key, policy.capacity(), now);
                if (bucket == null) {
                    return Decision.rejected(retryUntilNextExpiry(now));
                }
            }

            synchronized (bucket) {
                if (buckets.get(key) != bucket) {
                    continue;
                }
                if (!bucket.lastSeen.isAfter(now.minus(idleTtl))) {
                    buckets.remove(key, bucket);
                    continue;
                }

                refill(bucket, policy, now);
                if (now.isAfter(bucket.lastSeen)) {
                    bucket.lastSeen = now;
                }
                if (bucket.tokens >= 1.0d) {
                    bucket.tokens -= 1.0d;
                    return Decision.permitted();
                }
                return Decision.rejected(retryForOneToken(bucket.tokens, policy));
            }
        }
    }

    /** Removes idle buckets and returns how many entries were removed. */
    public int cleanupExpired(Instant now) {
        Objects.requireNonNull(now, "now");
        synchronized (admissionLock) {
            return cleanupExpiredLocked(now);
        }
    }

    public int size() {
        return buckets.size();
    }

    private Bucket admit(Key key, int capacity, Instant now) {
        synchronized (admissionLock) {
            Bucket existing = buckets.get(key);
            if (existing != null) {
                return existing;
            }
            cleanupExpiredLocked(now);
            if (buckets.size() >= maximumEntries) {
                return null;
            }
            Bucket created = new Bucket(capacity, now);
            buckets.put(key, created);
            return created;
        }
    }

    private int cleanupExpiredLocked(Instant now) {
        Instant cutoff = now.minus(idleTtl);
        int removed = 0;
        for (var entry : buckets.entrySet()) {
            Bucket bucket = entry.getValue();
            synchronized (bucket) {
                if (!bucket.lastSeen.isAfter(cutoff) && buckets.remove(entry.getKey(), bucket)) {
                    removed++;
                }
            }
        }
        return removed;
    }

    private Duration retryUntilNextExpiry(Instant now) {
        Instant oldest = buckets.values().stream().map(bucket -> {
            synchronized (bucket) {
                return bucket.lastSeen;
            }
        }).min(Instant::compareTo).orElse(now);
        Duration remaining = Duration.between(now, oldest.plus(idleTtl));
        return remaining.isNegative() || remaining.isZero() ? Duration.ofSeconds(1) : remaining;
    }

    private static void refill(Bucket bucket, Policy policy, Instant now) {
        if (now.isAfter(bucket.lastRefill)) {
            Duration elapsed = Duration.between(bucket.lastRefill, now);
            double elapsedNanos = elapsed.getSeconds() * 1_000_000_000d + elapsed.getNano();
            bucket.tokens = Math.min(policy.capacity(), bucket.tokens
                    + elapsedNanos * policy.refillTokens() / policy.refillPeriod().toNanos());
            bucket.lastRefill = now;
        }
    }

    private static Duration retryForOneToken(double tokens, Policy policy) {
        double nanos = (1.0d - tokens) * policy.refillPeriod().toNanos() / policy.refillTokens();
        long retryNanos = nanos >= Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(1L, (long) Math.ceil(nanos));
        return Duration.ofNanos(retryNanos);
    }

    public record Key(String principal, String route) {
        public Key {
            if (principal == null || principal.isBlank() || route == null || route.isBlank()) {
                throw new IllegalArgumentException("principal and route are required");
            }
        }
    }

    public record Policy(int capacity, int refillTokens, Duration refillPeriod) {
        public Policy {
            if (capacity < 1 || refillTokens < 1 || refillPeriod == null
                    || refillPeriod.isZero() || refillPeriod.isNegative()) {
                throw new IllegalArgumentException("token bucket policy values must be positive");
            }
            try {
                refillPeriod.toNanos();
            } catch (ArithmeticException exception) {
                throw new IllegalArgumentException("refillPeriod is too large", exception);
            }
        }
    }

    public record Decision(boolean allowed, Duration retryAfter) {
        private static Decision permitted() { return new Decision(true, Duration.ZERO); }
        private static Decision rejected(Duration retryAfter) { return new Decision(false, retryAfter); }
    }

    private static final class Bucket {
        private double tokens;
        private Instant lastRefill;
        private Instant lastSeen;

        private Bucket(int capacity, Instant now) {
            tokens = capacity;
            lastRefill = now;
            lastSeen = now;
        }
    }
}
