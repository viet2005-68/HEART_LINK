package com.example.heartlink.swipe;

import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.repository.SwipeIdempotencyRepository;
import com.example.heartlink.swipe.dto.SwipeRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.regex.Pattern;

@Service
public class IdempotentSwipeService {
    static final String ROUTE = "POST /api/v1/swipes";
    private static final Pattern KEY_FORMAT = Pattern.compile("[!-~]{1,128}");
    private static final Duration RETENTION = Duration.ofHours(24);

    private final SwipeIdempotencyRepository reservations;
    private final Clock clock;

    public IdempotentSwipeService(SwipeIdempotencyRepository reservations, Clock clock) {
        this.reservations = reservations;
        this.clock = clock;
    }

    /**
     * Claims a fresh key in the caller's transaction. False means another reservation exists.
     * The caller must keep this transaction open through business execution and snapshot storage.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean reserve(long userId, String key, SwipeRequest request) {
        if (key == null || !KEY_FORMAT.matcher(key).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency key must contain 1-128 visible ASCII characters");
        }
        return reservations.tryReserve(userId, ROUTE, key, fingerprint(request),
                clock.instant().plus(RETENTION).atOffset(ZoneOffset.UTC));
    }

    static byte[] fingerprint(SwipeRequest request) {
        if (request == null || request.targetId() == null || request.targetId() <= 0
                || !("like".equals(request.action()) || "pass".equals(request.action()))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Invalid target_id or action");
        }
        String canonical = "v1:" + request.targetId() + ":" + request.action();
        try {
            return MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }
}
