package com.example.heartlink.common.traffic;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class TokenBucketRegistryTests {
    private static final TokenBucketRegistry.Policy POLICY =
            new TokenBucketRegistry.Policy(3, 1, Duration.ofSeconds(10));
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void allowsConfiguredBurstThenReturnsRetryDuration() {
        var registry = new TokenBucketRegistry(10, Duration.ofMinutes(5));
        var key = new TokenBucketRegistry.Key("user:1", "/api/v1/messages");

        assertThat(registry.consume(key, POLICY, START).allowed()).isTrue();
        assertThat(registry.consume(key, POLICY, START).allowed()).isTrue();
        assertThat(registry.consume(key, POLICY, START).allowed()).isTrue();
        var denied = registry.consume(key, POLICY, START);

        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfter()).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void refillsAtConfiguredRateAndKeepsDifferentKeysIndependent() {
        var registry = new TokenBucketRegistry(10, Duration.ofMinutes(5));
        var firstUser = new TokenBucketRegistry.Key("user:1", "/api/v1/messages");
        var secondUser = new TokenBucketRegistry.Key("user:2", "/api/v1/messages");

        for (int i = 0; i < 3; i++) {
            registry.consume(firstUser, POLICY, START);
        }
        assertThat(registry.consume(firstUser, POLICY, START).allowed()).isFalse();
        assertThat(registry.consume(secondUser, POLICY, START).allowed()).isTrue();
        assertThat(registry.consume(firstUser, POLICY, START.plusSeconds(10)).allowed()).isTrue();
    }

    @Test
    void boundsRegistryAndExpiresIdleEntries() {
        var registry = new TokenBucketRegistry(2, Duration.ofSeconds(30));
        var first = new TokenBucketRegistry.Key("ip:192.0.2.1", "/api/v1/auth/login");
        var second = new TokenBucketRegistry.Key("ip:192.0.2.2", "/api/v1/auth/login");
        var third = new TokenBucketRegistry.Key("ip:192.0.2.3", "/api/v1/auth/login");

        assertThat(registry.consume(first, POLICY, START).allowed()).isTrue();
        assertThat(registry.consume(second, POLICY, START).allowed()).isTrue();
        var full = registry.consume(third, POLICY, START.plusSeconds(1));
        assertThat(full.allowed()).isFalse();
        assertThat(registry.size()).isEqualTo(2);

        assertThat(registry.cleanupExpired(START.plusSeconds(31))).isEqualTo(2);
        assertThat(registry.consume(third, POLICY, START.plusSeconds(31)).allowed()).isTrue();
        assertThat(registry.size()).isEqualTo(1);
    }
}
