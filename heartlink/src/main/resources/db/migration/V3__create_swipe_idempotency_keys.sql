CREATE TABLE swipe_idempotency_keys (
    user_id BIGINT NOT NULL,
    route TEXT NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_fingerprint BYTEA NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    response_status SMALLINT,
    response_body TEXT,
    CONSTRAINT pk_swipe_idempotency_keys PRIMARY KEY (user_id, route, idempotency_key),
    -- Defer the FK lock so reservation does not change the swipe service's user lock order.
    CONSTRAINT fk_swipe_idempotency_keys_user FOREIGN KEY (user_id) REFERENCES users (id)
        ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT chk_swipe_idempotency_key_format CHECK (idempotency_key COLLATE "C" ~ '^[!-~]{1,128}$'),
    CONSTRAINT chk_swipe_idempotency_fingerprint CHECK (octet_length(request_fingerprint) = 32),
    CONSTRAINT chk_swipe_idempotency_response CHECK (
        (response_status IS NULL AND response_body IS NULL)
        OR (response_status IS NOT NULL AND response_status BETWEEN 100 AND 599 AND response_body IS NOT NULL)
    )
);

CREATE INDEX idx_swipe_idempotency_keys_expires_at ON swipe_idempotency_keys (expires_at);
