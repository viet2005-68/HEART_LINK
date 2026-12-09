package com.example.heartlink.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Optional;

@Repository
public class SwipeIdempotencyRepository {
    private final JdbcTemplate jdbc;

    public SwipeIdempotencyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean tryReserve(long userId, String route, String key, byte[] fingerprint, OffsetDateTime expiresAt) {
        // PostgreSQL locks a conflicting row even when the WHERE clause prevents an update.
        // This keeps a live snapshot stable until the caller reads it in the same transaction.
        return jdbc.update("""
                INSERT INTO swipe_idempotency_keys (user_id, route, idempotency_key, request_fingerprint, expires_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (user_id, route, idempotency_key) DO UPDATE
                   SET request_fingerprint = EXCLUDED.request_fingerprint,
                       expires_at = EXCLUDED.expires_at,
                       response_status = NULL,
                       response_body = NULL
                 WHERE swipe_idempotency_keys.expires_at <= clock_timestamp()
                """, userId, route, key, fingerprint, expiresAt) == 1;
    }

    public Optional<Snapshot> findSnapshot(long userId, String route, String key) {
        var rows = jdbc.query("""
                SELECT request_fingerprint, response_status, response_body
                  FROM swipe_idempotency_keys
                 WHERE user_id = ? AND route = ? AND idempotency_key = ?
                """, (row, index) -> new Snapshot(row.getBytes("request_fingerprint"),
                row.getObject("response_status", Integer.class), row.getString("response_body")), userId, route, key);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    public void saveSnapshot(long userId, String route, String key, int status, String body) {
        int updated = jdbc.update("""
                UPDATE swipe_idempotency_keys
                   SET response_status = ?, response_body = ?
                 WHERE user_id = ? AND route = ? AND idempotency_key = ? AND response_status IS NULL
                """, status, body, userId, route, key);
        if (updated != 1) {
            throw new IllegalStateException("Swipe idempotency reservation is unavailable");
        }
    }

    public record Snapshot(byte[] fingerprint, Integer status, String body) {}
}
