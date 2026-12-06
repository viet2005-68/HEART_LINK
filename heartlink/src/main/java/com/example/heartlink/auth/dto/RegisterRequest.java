package com.example.heartlink.auth.dto;

import com.example.heartlink.auth.validation.MaxUtf8Bytes;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * BCrypt accepts at most 72 UTF-8 bytes; {@link MaxUtf8Bytes} enforces the byte ceiling
 * accurately for multi-byte Unicode characters without truncating or pre-hashing.
 */
public record RegisterRequest(@NotBlank @Email @Size(max = 255) String email,
                              @NotBlank @Size(min = 6) @MaxUtf8Bytes(72) String password,
                              @NotBlank @Size(max = 100) String name,
                              @Size(max = 500) String bio) {
    /** Trim the email before validation so surrounding whitespace is not rejected by {@code @Email}. */
    public RegisterRequest {
        email = email == null ? null : email.trim();
    }

    @Override
    public String toString() {
        return "RegisterRequest[email=" + email + ", password=[REDACTED], name=" + name + "]";
    }
}
