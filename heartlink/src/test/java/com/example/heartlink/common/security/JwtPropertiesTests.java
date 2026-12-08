package com.example.heartlink.common.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtPropertiesTests {
    @Test
    void acceptsSecretsWithAtLeast32Utf8BytesAndPositiveExpirations() {
        assertThatCode(() -> new JwtProperties("a".repeat(32), 1, 1)).doesNotThrowAnyException();
        assertThatCode(() -> new JwtProperties("ậ".repeat(11), 1, 1)).doesNotThrowAnyException();
    }

    @Test
    void rejectsMissingOrShortSecretAndInvalidExpirations() {
        for (String secret : new String[]{null, "", "a".repeat(31), "ậ".repeat(10)}) {
            assertThatThrownBy(() -> new JwtProperties(secret, 3600, 604800))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("32 UTF-8 bytes");
        }
        assertThatThrownBy(() -> new JwtProperties("a".repeat(32), 0, 604800))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("positive");
        assertThatThrownBy(() -> new JwtProperties("a".repeat(32), 3600, -1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("positive");
    }
}
