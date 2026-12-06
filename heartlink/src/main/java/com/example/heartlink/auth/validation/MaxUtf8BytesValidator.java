package com.example.heartlink.auth.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Enforces an exact UTF-8 byte-length ceiling (72 bytes for BCrypt) while rejecting
 * malformed unpaired UTF-16 surrogates instead of silently replacing or truncating them.
 */
public class MaxUtf8BytesValidator implements ConstraintValidator<MaxUtf8Bytes, String> {

    public static final int BCRYPT_MAX_UTF8_BYTES = 72;

    private int maxBytes = BCRYPT_MAX_UTF8_BYTES;

    @Override
    public void initialize(MaxUtf8Bytes constraintAnnotation) {
        this.maxBytes = constraintAnnotation.value();
    }

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        if (value == null) {
            return true; // @NotBlank handles null/blank separately
        }
        return isValidUtf8WithinBytes(value, maxBytes);
    }

    public static boolean isValidUtf8WithinBytes(String value, int maxBytes) {
        if (value == null || maxBytes < 0) {
            return false;
        }
        // Quick lower-bound check: each UTF-16 code unit takes at least 0.5 UTF-8 bytes (surrogate pair = 4 bytes = 2 chars),
        // so only if value.length() > maxBytes can pure ASCII already exceed maxBytes, but multi-byte chars can exceed much earlier.
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(value));
            return encoded.remaining() <= maxBytes;
        } catch (CharacterCodingException ex) {
            return false;
        }
    }
}

