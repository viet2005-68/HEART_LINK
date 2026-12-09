package com.example.heartlink.common.traffic;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;

@Component
public class TokenBucketCleanup {
    private final TokenBucketRegistry buckets;
    private final Clock clock;

    public TokenBucketCleanup(TokenBucketRegistry buckets, Clock clock) {
        this.buckets = buckets;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.traffic.rate-limit.cleanup-interval:PT1M}")
    public void cleanup() {
        buckets.cleanupExpired(clock.instant());
    }
}
