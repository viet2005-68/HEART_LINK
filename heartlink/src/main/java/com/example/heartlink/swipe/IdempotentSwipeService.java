package com.example.heartlink.swipe;

import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.repository.SwipeIdempotencyRepository;
import com.example.heartlink.swipe.dto.SwipeRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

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
    private final SwipeService swipes;
    private final ObjectMapper json;

    public IdempotentSwipeService(SwipeIdempotencyRepository reservations, Clock clock, SwipeService swipes,
                                  ObjectMapper json) {
        this.reservations = reservations;
        this.clock = clock;
        this.swipes = swipes;
        this.json = json;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Reply swipe(long userId, String key, SwipeRequest request) {
        validateKey(key);
        byte[] fingerprint = fingerprint(request);
        if (tryReserve(userId, key, fingerprint)) {
            // The idempotency row is already locked when SwipeService acquires the pair lock.
            String body = json.writeValueAsString(swipes.swipe(userId, request));
            int status = HttpStatus.CREATED.value();
            reservations.saveSnapshot(userId, ROUTE, key, status, body);
            return new Reply(status, body);
        }

        var snapshot = reservations.findSnapshot(userId, ROUTE, key)
                .orElseThrow(() -> new IllegalStateException("Swipe idempotency reservation disappeared"));
        if (!MessageDigest.isEqual(fingerprint, snapshot.fingerprint())) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT",
                    "Idempotency key was already used with a different swipe request");
        }
        if (snapshot.status() == null || snapshot.body() == null) {
            throw new IllegalStateException("Swipe idempotency reservation has no completed response");
        }
        return new Reply(snapshot.status(), snapshot.body());
    }

    /**
     * Claims a fresh key in the caller's transaction. False means another reservation exists.
     * The caller must keep this transaction open through business execution and snapshot storage.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean reserve(long userId, String key, SwipeRequest request) {
        validateKey(key);
        return tryReserve(userId, key, fingerprint(request));
    }

    private boolean tryReserve(long userId, String key, byte[] fingerprint) {
        return reservations.tryReserve(userId, ROUTE, key, fingerprint,
                clock.instant().plus(RETENTION).atOffset(ZoneOffset.UTC));
    }

    private static void validateKey(String key) {
        if (key == null || !KEY_FORMAT.matcher(key).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency key must contain 1-128 visible ASCII characters");
        }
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

    public record Reply(int status, String body) {}
}
