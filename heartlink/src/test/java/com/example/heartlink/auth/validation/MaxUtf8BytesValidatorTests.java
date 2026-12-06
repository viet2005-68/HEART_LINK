package com.example.heartlink.auth.validation;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MaxUtf8BytesValidatorTests {

    @Test
    void validatesExact72And73ByteBoundariesAcrossAsciiAndUnicode() {
        // 1-byte ASCII
        assertThat(MaxUtf8BytesValidator.isValidUtf8WithinBytes("a".repeat(72), 72)).isTrue();
        assertThat(MaxUtf8BytesValidator.isValidUtf8WithinBytes("a".repeat(73), 72)).isFalse();

        // 2-byte UTF-8 ('đ' = 2 bytes): 36 * 2 = 72 bytes, + 'a' = 73 bytes
        assertThat(MaxUtf8BytesValidator.isValidUtf8WithinBytes("đ".repeat(36), 72)).isTrue();
        assertThat(MaxUtf8BytesValidator.isValidUtf8WithinBytes("đ".repeat(36) + "a", 72)).isFalse();

        // 3-byte Vietnamese UTF-8 ('ậ' = 3 bytes): 24 * 3 = 72 bytes (only 24 chars!), + 'a' = 73 bytes (25 chars!)
        assertThat(MaxUtf8BytesValidator.isValidUtf8WithinBytes("ậ".repeat(24), 72)).isTrue();
        assertThat(MaxUtf8BytesValidator.isValidUtf8WithinBytes("ậ".repeat(24) + "a", 72)).isFalse();
        assertThat(MaxUtf8BytesValidator.isValidUtf8WithinBytes("ậ".repeat(25), 72)).isFalse();

        // 4-byte UTF-8 emoji ('🔒' = 4 bytes, 2 UTF-16 chars): 18 * 4 = 72 bytes (36 chars), + '!' = 73 bytes
        assertThat(MaxUtf8BytesValidator.isValidUtf8WithinBytes("🔒".repeat(18), 72)).isTrue();
        assertThat(MaxUtf8BytesValidator.isValidUtf8WithinBytes("🔒".repeat(18) + "!", 72)).isFalse();

        // Mixed Vietnamese + emoji + ASCII: "MậtKhẩu🔒" = 1+3+1+1+1+3+1+4 = 15 bytes -> 15*4 + 12 = 72 bytes
        String mixed72 = "MậtKhẩu🔒".repeat(4) + "123456789012";
        assertThat(MaxUtf8BytesValidator.isValidUtf8WithinBytes(mixed72, 72)).isTrue();
        assertThat(MaxUtf8BytesValidator.isValidUtf8WithinBytes(mixed72 + "x", 72)).isFalse();
    }

    @Test
    void rejectsMalformedUnpairedSurrogatesInsteadOfReplacingWithQuestionMark() {
        String unpairedHighSurrogate = "abcdef\uD83D";
        assertThat(MaxUtf8BytesValidator.isValidUtf8WithinBytes(unpairedHighSurrogate, 72)).isFalse();
    }
}

