package com.example.heartlink.common.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.charset.StandardCharsets;

/**
 * app.jwt.secret             - HMAC key, at least 32 bytes (HS256)
 * app.jwt.expires-in         - access token lifetime in seconds
 * app.jwt.refresh-expires-in - refresh token lifetime in seconds
 */
@ConfigurationProperties(prefix = "app.jwt")
public record JwtProperties(String secret, long expiresIn, long refreshExpiresIn) {
    public JwtProperties {
        if (secret == null || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("app.jwt.secret must contain at least 32 UTF-8 bytes");
        }
        if (expiresIn <= 0 || refreshExpiresIn <= 0) {
            throw new IllegalArgumentException("JWT expiration values must be positive");
        }
    }
}
