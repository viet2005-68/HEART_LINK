package com.example.heartlink.auth;

import com.example.heartlink.auth.dto.LoginRequest;
import com.example.heartlink.auth.dto.RegisterRequest;
import com.example.heartlink.auth.dto.RegisterResponse;
import com.example.heartlink.auth.dto.TokenResponse;
import com.example.heartlink.auth.validation.MaxUtf8BytesValidator;
import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.common.security.JwtProperties;
import com.example.heartlink.common.security.JwtService;
import com.example.heartlink.entity.RefreshToken;
import com.example.heartlink.entity.User;
import com.example.heartlink.repository.RefreshTokenRepository;
import com.example.heartlink.repository.UserRepository;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Base64;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;

/**
 * Access tokens are stateless JWTs that expire on their own after expires_in.
 * Refresh tokens are opaque random strings stored as SHA-256 hashes; refresh rotates them and logout revokes them.
 */
@Service
public class AuthService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SQLSTATE_UNIQUE_VIOLATION = "23505";
    private static final Set<String> EMAIL_UNIQUE_CONSTRAINTS = Set.of("uq_users_email", "users_email_key");

    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final long refreshExpiresIn;
    private final Clock clock;

    public AuthService(UserRepository userRepository, RefreshTokenRepository refreshTokenRepository,
                       PasswordEncoder passwordEncoder, JwtService jwtService,
                       JwtProperties jwtProperties, Clock clock) {
        this.userRepository = userRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.refreshExpiresIn = jwtProperties.refreshExpiresIn();
        this.clock = clock;
    }

    @Transactional
    public RegisterResponse register(RegisterRequest request) {
        validatePasswordBeforeBcrypt(request.password(), true);
        String email = normalizeEmail(request.email());
        if (userRepository.existsByEmail(email)) {
            throw emailTaken();
        }
        var user = User.builder()
                .email(email)
                .passwordHash(passwordEncoder.encode(request.password()))
                .name(request.name().trim())
                .bio(request.bio())
                .build();
        try {
            return RegisterResponse.from(userRepository.saveAndFlush(user));
        } catch (DataIntegrityViolationException exception) {
            if (isEmailUniqueViolation(exception)) {
                // Lost a race with a concurrent registration of the same email.
                throw emailTaken();
            }
            throw exception;
        }
    }

    @Transactional
    public TokenResponse login(LoginRequest request) {
        validatePasswordBeforeBcrypt(request.password(), false);
        // Same error for unknown email and wrong password, so emails cannot be enumerated.
        var user = userRepository.findByEmail(normalizeEmail(request.email()))
                .filter(found -> passwordEncoder.matches(request.password(), found.getPasswordHash()))
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS",
                        "Email or password is incorrect"));
        return issueTokens(user.getId());
    }

    @Transactional
    public TokenResponse refresh(String refreshToken) {
        String hash = hash(refreshToken);
        Long userId = refreshTokenRepository.findUserIdByTokenHash(hash).orElse(null);
        // The conditional update makes rotation single-use even under concurrent refresh calls.
        if (userId == null || refreshTokenRepository.revokeIfActive(hash, clock.instant()) == 0) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN",
                    "Refresh token is invalid, expired or revoked");
        }
        return issueTokens(userId);
    }

    /** Idempotent: an unknown or already revoked token is not an error. */
    @Transactional
    public void logout(String refreshToken) {
        refreshTokenRepository.revokeIfActive(hash(refreshToken), clock.instant());
    }

    private static void validatePasswordBeforeBcrypt(String password, boolean enforceMinChars) {
        if (password == null || password.isBlank()
                || (enforceMinChars && password.length() < 6)
                || !MaxUtf8BytesValidator.isValidUtf8WithinBytes(
                        password, MaxUtf8BytesValidator.BCRYPT_MAX_UTF8_BYTES)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Request parameters are invalid");
        }
    }

    static boolean isEmailUniqueViolation(Throwable throwable) {
        IdentityHashMap<Throwable, Boolean> visited = new IdentityHashMap<>();
        for (Throwable curr = throwable; curr != null && visited.put(curr, Boolean.TRUE) == null; curr = curr.getCause()) {
            if (curr instanceof ConstraintViolationException cve) {
                String sqlState = cve.getSQLState();
                if (sqlState != null && !SQLSTATE_UNIQUE_VIOLATION.equals(sqlState)) {
                    return false;
                }
                String constraintName = normalizeConstraintName(cve.getConstraintName());
                if (constraintName != null) {
                    return EMAIL_UNIQUE_CONSTRAINTS.contains(constraintName);
                }
            }
            if (curr instanceof SQLException sqlEx) {
                if (!SQLSTATE_UNIQUE_VIOLATION.equals(sqlEx.getSQLState())) {
                    return false;
                }
                String msg = sqlEx.getMessage();
                if (msg != null) {
                    String lower = msg.toLowerCase(Locale.ROOT);
                    for (String expected : EMAIL_UNIQUE_CONSTRAINTS) {
                        if (lower.contains(expected)) {
                            return true;
                        }
                    }
                }
                return false;
            }
        }
        return false;
    }

    private static String normalizeConstraintName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return null;
        }
        String normalized = rawName.trim().toLowerCase(Locale.ROOT);
        int dot = normalized.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < normalized.length()) {
            normalized = normalized.substring(dot + 1);
        }
        return normalized.replace("\"", "");
    }

    private TokenResponse issueTokens(Long userId) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String refreshToken = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        refreshTokenRepository.save(RefreshToken.builder()
                .user(userRepository.getReferenceById(userId))
                .tokenHash(hash(refreshToken))
                .expiresAt(clock.instant().plusSeconds(refreshExpiresIn))
                .build());
        return TokenResponse.bearer(jwtService.issue(userId), jwtService.getExpiresIn(), refreshToken);
    }

    private static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private static ApiException emailTaken() {
        return new ApiException(HttpStatus.CONFLICT, "EMAIL_TAKEN", "Email is already registered");
    }

    private static String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
