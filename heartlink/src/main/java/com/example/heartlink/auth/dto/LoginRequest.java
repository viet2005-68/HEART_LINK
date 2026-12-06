package com.example.heartlink.auth.dto;

import com.example.heartlink.auth.validation.MaxUtf8Bytes;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

public record LoginRequest(@NotBlank @Email String email,
                           @NotBlank @MaxUtf8Bytes(72) String password) {
    /** Trim the email before validation so surrounding whitespace is not rejected by {@code @Email}. */
    public LoginRequest {
        email = email == null ? null : email.trim();
    }

    @Override
    public String toString() {
        return "LoginRequest[email=" + email + ", password=[REDACTED]]";
    }
}
