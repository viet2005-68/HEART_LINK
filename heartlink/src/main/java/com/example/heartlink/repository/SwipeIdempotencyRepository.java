package com.example.heartlink.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;

@Repository
public class SwipeIdempotencyRepository {
    private final JdbcTemplate jdbc;

    public SwipeIdempotencyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean tryReserve(long userId, String route, String key, byte[] fingerprint, OffsetDateTime expiresAt) {
        return jdbc.update("""
                INSERT INTO swipe_idempotency_keys (user_id, route, idempotency_key, request_fingerprint, expires_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (user_id, route, idempotency_key) DO NOTHING
                """, userId, route, key, fingerprint, expiresAt) == 1;
    }
}
