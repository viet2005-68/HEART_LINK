package com.example.heartlink.swipe;

import com.example.heartlink.common.error.ApiException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;

/** PostgreSQL transaction lock shared by both directions of a swipe pair. */
@Repository
public class PairLockRepository {
    private static final byte[] NAMESPACE = "heartlink:swipe-pair:v1:".getBytes(StandardCharsets.UTF_8);
    private static final String LOCK_TIMEOUT = "2s";

    private final JdbcTemplate jdbc;

    public PairLockRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void acquire(long firstUserId, long secondUserId) {
        long key = keyFor(firstUserId, secondUserId);
        String previousTimeout = jdbc.queryForObject("SHOW lock_timeout", String.class);
        jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, LOCK_TIMEOUT);
        try {
            jdbc.query("SELECT pg_advisory_xact_lock(?)", (ResultSetExtractor<Void>) result -> null, key);
        } catch (DataAccessException exception) {
            if (exception.getMostSpecificCause() instanceof SQLException sqlException
                    && "55P03".equals(sqlException.getSQLState())) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "SWIPE_LOCK_TIMEOUT",
                        "This swipe pair is busy. Try again shortly");
            }
            throw exception;
        }
        // A failed lock aborts the transaction. Only restore the prior setting on success.
        jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, previousTimeout);
    }

    static long keyFor(long firstUserId, long secondUserId) {
        byte[] pair = ByteBuffer.allocate(2 * Long.BYTES)
                .putLong(Math.min(firstUserId, secondUserId))
                .putLong(Math.max(firstUserId, secondUserId))
                .array();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(NAMESPACE);
            return ByteBuffer.wrap(digest.digest(pair)).getLong();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }
}
