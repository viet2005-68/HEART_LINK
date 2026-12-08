package com.example.heartlink.swipe;

import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.repository.SwipeIdempotencyRepository;
import com.example.heartlink.swipe.dto.SwipeRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ActiveProfiles("test")
@SpringBootTest
class SwipeIdempotencyIT {
    private static final String KEY = "retry-1";

    @Autowired IdempotentSwipeService service;
    @Autowired SwipeIdempotencyRepository reservations;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;

    private TransactionTemplate transaction;
    private Long userId;
    private Long otherUserId;
    private SwipeRequest request;

    @BeforeEach
    void setUp() {
        transaction = new TransactionTemplate(transactionManager);
        transaction.setTimeout(15);
        userId = createUser();
        otherUserId = createUser();
        request = new SwipeRequest(otherUserId, "like");
    }

    @AfterEach
    void removeUsers() {
        jdbc.update("DELETE FROM users WHERE id IN (?, ?)", userId, otherUserId);
    }

    @Test
    void scopeIncludesUserAndRouteAndStorageAcceptsOnlyCompleteSnapshots() {
        OffsetDateTime before = OffsetDateTime.now(ZoneOffset.UTC);
        assertThat(transaction.<Boolean>execute(status -> service.reserve(userId, KEY, request))).isTrue();
        assertThat(transaction.<Boolean>execute(status -> service.reserve(userId, KEY, request))).isFalse();
        assertThat(transaction.<Boolean>execute(status -> service.reserve(otherUserId, KEY, request))).isTrue();
        byte[] fingerprint = IdempotentSwipeService.fingerprint(request);
        assertThat(reservations.tryReserve(userId, "POST /another-route", KEY, fingerprint, before.plusDays(1))).isTrue();

        OffsetDateTime expiresAt = jdbc.queryForObject("""
                SELECT expires_at FROM swipe_idempotency_keys WHERE user_id = ? AND route = ?
                """, (row, n) -> row.getObject(1, OffsetDateTime.class), userId, IdempotentSwipeService.ROUTE);
        assertThat(expiresAt).isBetween(before.plusDays(1).minusNanos(1_000), OffsetDateTime.now(ZoneOffset.UTC).plusDays(1));
        assertThatThrownBy(() -> jdbc.update("""
                UPDATE swipe_idempotency_keys SET response_status = 201 WHERE user_id = ? AND route = ?
                """, userId, IdempotentSwipeService.ROUTE)).isInstanceOf(DataIntegrityViolationException.class);
        String response = "{\"swipe_id\": 42, \"matched\": false}";
        assertThat(jdbc.update("""
                UPDATE swipe_idempotency_keys SET response_status = 201, response_body = ?
                WHERE user_id = ? AND route = ?
                """, response, userId, IdempotentSwipeService.ROUTE)).isEqualTo(1);
        assertThat(jdbc.queryForObject("""
                SELECT response_body FROM swipe_idempotency_keys WHERE user_id = ? AND route = ? AND response_status = 201
                """, String.class, userId, IdempotentSwipeService.ROUTE)).isEqualTo(response);
    }

    @Test
    void requiresOuterTransactionAndRejectsInvalidKeys() {
        assertThatThrownBy(() -> service.reserve(userId, KEY, request))
                .isInstanceOf(IllegalTransactionStateException.class);
        for (String invalid : new String[]{null, "", "has space", "é", "x".repeat(129)}) {
            assertThatThrownBy(() -> transaction.execute(status -> service.reserve(userId, invalid, request)))
                    .isInstanceOfSatisfying(ApiException.class,
                            exception -> assertThat(exception.getCode()).isEqualTo("INVALID_IDEMPOTENCY_KEY"));
        }
        assertThat(transaction.<Boolean>execute(status -> service.reserve(userId, "x".repeat(128), request))).isTrue();
    }

    @Test
    void fingerprintUsesTypedPayloadAndDistinguishesActionAndTarget() {
        byte[] digest = IdempotentSwipeService.fingerprint(request);
        assertThat(digest).hasSize(32)
                .containsExactly(IdempotentSwipeService.fingerprint(new SwipeRequest(otherUserId, "like")))
                .isNotEqualTo(IdempotentSwipeService.fingerprint(new SwipeRequest(otherUserId, "pass")))
                .isNotEqualTo(IdempotentSwipeService.fingerprint(new SwipeRequest(userId, "like")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sameKeyWaitsForOwnerAndCanBeReservedAfterRollback(boolean rollbackOwner) throws Exception {
        var ownerReserved = new CountDownLatch(1);
        var releaseOwner = new CountDownLatch(1);
        var contenderPid = new CompletableFuture<Integer>();
        try (var executor = Executors.newFixedThreadPool(2)) {
            try {
                var owner = executor.submit(() -> transaction.executeWithoutResult(status -> {
                    assertThat(service.reserve(userId, KEY, request)).isTrue();
                    ownerReserved.countDown();
                    await(releaseOwner);
                    if (rollbackOwner) {
                        status.setRollbackOnly();
                    }
                }));
                await(ownerReserved);
                var contender = executor.submit(() -> transaction.execute(status -> {
                    contenderPid.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    return service.reserve(userId, KEY, request);
                }));

                int pid = contenderPid.get(5, TimeUnit.SECONDS);
                long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                boolean blocked = false;
                while (System.nanoTime() < deadline && !contender.isDone()) {
                    if (Boolean.TRUE.equals(jdbc.queryForObject(
                            "SELECT cardinality(pg_blocking_pids(?)) > 0", Boolean.class, pid))) {
                        blocked = true;
                        break;
                    }
                    Thread.sleep(10);
                }
                assertThat(blocked).isTrue();
                releaseOwner.countDown();
                owner.get(5, TimeUnit.SECONDS);
                assertThat(contender.get(5, TimeUnit.SECONDS)).isEqualTo(rollbackOwner);
            } finally {
                releaseOwner.countDown();
            }
        }
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM swipe_idempotency_keys WHERE user_id = ? AND route = ? AND idempotency_key = ?
                """, Long.class, userId, IdempotentSwipeService.ROUTE, KEY)).isEqualTo(1L);
    }

    private Long createUser() {
        return jdbc.queryForObject("""
                INSERT INTO users (email, password_hash, name, created_at)
                VALUES (?, 'unused', 'Idempotency test', CURRENT_TIMESTAMP) RETURNING id
                """, Long.class, UUID.randomUUID() + "@example.com");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
