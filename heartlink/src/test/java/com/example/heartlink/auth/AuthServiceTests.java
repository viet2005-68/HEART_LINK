package com.example.heartlink.auth;

import com.example.heartlink.auth.dto.LoginRequest;
import com.example.heartlink.auth.dto.RegisterRequest;
import com.example.heartlink.common.error.ApiException;
import com.example.heartlink.common.security.JwtProperties;
import com.example.heartlink.common.security.JwtService;
import com.example.heartlink.entity.RefreshToken;
import com.example.heartlink.entity.User;
import com.example.heartlink.repository.RefreshTokenRepository;
import com.example.heartlink.repository.UserRepository;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AuthServiceTests {
    private static final Instant NOW = Instant.parse("2026-10-22T00:00:00Z");
    private static final JwtProperties PROPS =
            new JwtProperties("test-secret-test-secret-test-secret-123", 3600, 604800);
    // Exact Phase 1 BCrypt hash from seed/seed.sql for password "123456"
    private static final String LEGACY_SEED_HASH =
            "$2a$10$DuSMEmXqBUBN2MaSDuCix.pqSO30r5FflH..jSf2yTzCgygxHwqva";

    private final UserRepository userRepository = mock(UserRepository.class);
    private final RefreshTokenRepository refreshTokenRepository = mock(RefreshTokenRepository.class);
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final JwtService jwtService = new JwtService(PROPS, clock);
    private final AuthService authService =
            new AuthService(userRepository, refreshTokenRepository, encoder, jwtService, PROPS, clock);

    private void givenUser() {
        var user = User.builder().id(1L).email("anna@example.com")
                .passwordHash(encoder.encode("123456")).name("Anna").build();
        when(userRepository.findByEmail("anna@example.com")).thenReturn(Optional.of(user));
    }

    private static void assertApiError(Throwable thrown, HttpStatus status, String code) {
        assertThat(thrown).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(status);
            assertThat(e.getCode()).isEqualTo(code);
        });
    }

    // ----- login -----

    @Test
    void loginReturnsBearerAccessTokenAndStoresHashedRefreshToken() {
        givenUser();
        var response = authService.login(new LoginRequest(" Anna@Example.com ", "123456"));

        assertThat(response.tokenType()).isEqualTo("bearer");
        assertThat(response.expiresIn()).isEqualTo(3600);
        assertThat(jwtService.verify(response.accessToken())).contains(1L);

        var saved = ArgumentCaptor.forClass(RefreshToken.class);
        verify(refreshTokenRepository).save(saved.capture());
        assertThat(response.refreshToken()).isNotBlank();
        assertThat(saved.getValue().getTokenHash()).hasSize(64).isNotEqualTo(response.refreshToken());
        assertThat(saved.getValue().getExpiresAt()).isEqualTo(NOW.plusSeconds(604800));
    }

    @Test
    void legacyPhase1AccountCanStillLogInWithoutPreHashingBreakage() {
        var legacyUser = User.builder()
                .id(42L)
                .email("legacy@example.com")
                .passwordHash(LEGACY_SEED_HASH)
                .name("Legacy Anna")
                .build();
        when(userRepository.findByEmail("legacy@example.com")).thenReturn(Optional.of(legacyUser));

        var response = authService.login(new LoginRequest("legacy@example.com", "123456"));
        assertThat(jwtService.verify(response.accessToken())).contains(42L);
    }

    @Test
    void loginWithWrongPasswordIs401() {
        givenUser();
        assertApiError(catchThrowable(() -> authService.login(new LoginRequest("anna@example.com", "wrong"))),
                HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS");
    }

    @Test
    void loginWithUnknownEmailIs401() {
        when(userRepository.findByEmail("nobody@example.com")).thenReturn(Optional.empty());
        assertApiError(catchThrowable(() -> authService.login(new LoginRequest("nobody@example.com", "123456"))),
                HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS");
    }

    // ----- UTF-8 72-byte boundaries & no-truncation -----

    @Test
    void acceptsExact72Utf8BytesForAsciiVietnameseAndEmojiWithoutTruncation() {
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(invocation -> {
            User u = invocation.getArgument(0);
            u.setId(7L);
            return u;
        });

        for (String valid72 : List.of(
                "a".repeat(72),
                "ậ".repeat(23) + "abc",
                "🔒".repeat(18))) {
            var userCaptor = ArgumentCaptor.forClass(User.class);
            authService.register(new RegisterRequest("u72@example.com", valid72, "User 72", null));
            verify(userRepository).saveAndFlush(userCaptor.capture());

            User stored = User.builder()
                    .id(7L)
                    .email("u72@example.com")
                    .passwordHash(userCaptor.getValue().getPasswordHash())
                    .name("User 72")
                    .build();
            when(userRepository.findByEmail("u72@example.com")).thenReturn(Optional.of(stored));

            // Exact 72-byte password logs in
            assertThat(authService.login(new LoginRequest("u72@example.com", valid72)).accessToken()).isNotBlank();

            // 73-byte extension sharing the exact same 72-byte prefix MUST fail with 400 (never silently truncated!)
            assertApiError(
                    catchThrowable(() -> authService.login(new LoginRequest("u72@example.com", valid72 + "x"))),
                    HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");

            org.mockito.Mockito.clearInvocations(userRepository);
        }

        // Differing only at the 72nd UTF-8 byte returns 401 INVALID_CREDENTIALS
        String p72 = "ậ".repeat(23) + "abc";
        String wrong72ndByte = "ậ".repeat(23) + "abd";
        User stored = User.builder().id(8L).email("diff@example.com")
                .passwordHash(encoder.encode(p72)).name("Diff").build();
        when(userRepository.findByEmail("diff@example.com")).thenReturn(Optional.of(stored));
        assertApiError(
                catchThrowable(() -> authService.login(new LoginRequest("diff@example.com", wrong72ndByte))),
                HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS");
    }

    @Test
    void rejects73PlusUtf8BytesBeforeTouchingRepositoryOrBcryptOnRegisterAndLogin() {
        for (String over72 : List.of(
                "a".repeat(73),
                "đ".repeat(36) + "a",
                "ậ".repeat(24) + "a",
                "ậ".repeat(25),
                "🔒".repeat(18) + "!")) {
            assertApiError(
                    catchThrowable(() -> authService.register(new RegisterRequest("x@example.com", over72, "X", null))),
                    HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
            assertApiError(
                    catchThrowable(() -> authService.login(new LoginRequest("x@example.com", over72))),
                    HttpStatus.BAD_REQUEST, "VALIDATION_ERROR");
        }
        verifyNoInteractions(userRepository, refreshTokenRepository);
    }

    // ----- register & selective unique-constraint mapping -----

    @Test
    void registerHashesPasswordAndNormalizesEmail() {
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(invocation -> {
            User user = invocation.getArgument(0);
            user.setId(9L);
            return user;
        });

        var response = authService.register(new RegisterRequest("New@Example.com", "secret1", " Ivy ", "hi"));

        assertThat(response.id()).isEqualTo(9L);
        assertThat(response.email()).isEqualTo("new@example.com");
        assertThat(response.name()).isEqualTo("Ivy");
        var saved = ArgumentCaptor.forClass(User.class);
        verify(userRepository).saveAndFlush(saved.capture());
        assertThat(encoder.matches("secret1", saved.getValue().getPasswordHash())).isTrue();
    }

    @Test
    void registerWithExistingEmailIs409() {
        when(userRepository.existsByEmail("anna@example.com")).thenReturn(true);
        assertApiError(catchThrowable(() -> authService.register(
                        new RegisterRequest("anna@example.com", "123456", "Anna", null))),
                HttpStatus.CONFLICT, "EMAIL_TAKEN");
        verify(userRepository, never()).saveAndFlush(any());
    }

    @Test
    void registerLosingEmailUniqueConstraintRaceIs409() {
        SQLException pgDupEmail = new SQLException(
                "ERROR: duplicate key value violates unique constraint \"uq_users_email\"", "23505");
        ConstraintViolationException hibernateCve = new ConstraintViolationException(
                "could not execute statement", pgDupEmail, "uq_users_email");
        when(userRepository.saveAndFlush(any(User.class)))
                .thenThrow(new DataIntegrityViolationException("email unique violation", hibernateCve));

        assertApiError(catchThrowable(() -> authService.register(
                        new RegisterRequest("anna@example.com", "123456", "Anna", null))),
                HttpStatus.CONFLICT, "EMAIL_TAKEN");
    }

    @Test
    void registerRethrowsNonEmailDataIntegrityViolationsInsteadOfMappingToEmailTaken() {
        DataIntegrityViolationException genericIntegrity =
                new DataIntegrityViolationException("unexpected db error");
        DataIntegrityViolationException otherUniqueConstraint = new DataIntegrityViolationException(
                "pk collision",
                new ConstraintViolationException(
                        "pk dup", new SQLException("duplicate key violates \"users_pkey\"", "23505"), "users_pkey"));
        DataIntegrityViolationException notNullViolation = new DataIntegrityViolationException(
                "not null",
                new ConstraintViolationException(
                        "null name", new SQLException("null value in column \"name\"", "23502"), null));
        DataIntegrityViolationException checkViolation = new DataIntegrityViolationException(
                "check failed",
                new ConstraintViolationException(
                        "check", new SQLException("violates check constraint \"chk_users_name\"", "23514"), "chk_users_name"));

        for (DataIntegrityViolationException nonEmailError : List.of(
                genericIntegrity, otherUniqueConstraint, notNullViolation, checkViolation)) {
            when(userRepository.saveAndFlush(any(User.class))).thenThrow(nonEmailError);
            Throwable thrown = catchThrowable(() -> authService.register(
                    new RegisterRequest("anna@example.com", "123456", "Anna", null)));
            assertThat(thrown).isSameAs(nonEmailError);
        }
    }

    @Test
    void emailConstraintClassificationRequiresExactMetadataAndUniqueSqlState() {
        for (String name : List.of("uq_users_email", "users_email_key", "public.uq_users_email")) {
            var failure = new ConstraintViolationException("duplicate", new SQLException("duplicate", "23505"), name);
            assertThat(AuthService.isEmailUniqueViolation(new DataIntegrityViolationException("wrapped", failure)))
                    .as("recognized email constraint %s", name).isTrue();
        }
        for (String state : List.of("23502", "23514", "")) {
            var failure = new ConstraintViolationException("not a unique violation", new SQLException("failure", state), "uq_users_email");
            assertThat(AuthService.isEmailUniqueViolation(failure)).as("SQL state %s", state).isFalse();
        }
        var missingState = new ConstraintViolationException("unknown", new SQLException("unknown"), "uq_users_email");
        assertThat(AuthService.isEmailUniqueViolation(missingState)).isFalse();
    }

    @Test
    void unstructuredSqlTextCannotImpersonateEmailConstraint() {
        for (String message : List.of(
                "duplicate key violates unique constraint \"uq_users_email_archive\"",
                "duplicate key violates unique constraint \"users_email_key_backup\"",
                "duplicate key violates unique constraint \"users_pkey\"; detail contains uq_users_email",
                "duplicate key violates unique constraint \"uq_users_email\"")) {
            var failure = new DataIntegrityViolationException("wrapped", new SQLException(message, "23505"));
            assertThat(AuthService.isEmailUniqueViolation(failure)).isFalse();
            when(userRepository.saveAndFlush(any(User.class))).thenThrow(failure);
            assertThat(catchThrowable(() -> authService.register(
                    new RegisterRequest("fresh@example.com", "123456", "Fresh", null))))
                    .isSameAs(failure);
        }
    }

    @Test
    void requestToStringAndExceptionsNeverContainRawPassword() {
        String secret = "Sup3rS3cretTiếngViệt🔒";
        RegisterRequest reg = new RegisterRequest("a@example.com", secret, "Anna", null);
        LoginRequest login = new LoginRequest("a@example.com", secret);

        assertThat(reg.toString()).doesNotContain(secret).contains("[REDACTED]");
        assertThat(login.toString()).doesNotContain(secret).contains("[REDACTED]");

        String over72Secret = secret.repeat(5);
        Throwable thrown = catchThrowable(() -> authService.login(new LoginRequest("a@example.com", over72Secret)));
        assertThat(thrown.getMessage()).doesNotContain(secret).doesNotContain(over72Secret);
    }

    // ----- refresh / logout -----

    @Test
    void refreshRotatesActiveToken() {
        when(refreshTokenRepository.findUserIdByTokenHash(anyString())).thenReturn(Optional.of(1L));
        when(refreshTokenRepository.revokeIfActive(anyString(), eq(NOW))).thenReturn(1);

        var response = authService.refresh("old-token");

        assertThat(jwtService.verify(response.accessToken())).contains(1L);
        assertThat(response.refreshToken()).isNotEqualTo("old-token");
        verify(refreshTokenRepository).save(any(RefreshToken.class));
    }

    @Test
    void refreshWithUnknownTokenIs401() {
        when(refreshTokenRepository.findUserIdByTokenHash(anyString())).thenReturn(Optional.empty());
        assertApiError(catchThrowable(() -> authService.refresh("nope")),
                HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN");
    }

    @Test
    void refreshWithRevokedOrExpiredTokenIs401() {
        when(refreshTokenRepository.findUserIdByTokenHash(anyString())).thenReturn(Optional.of(1L));
        when(refreshTokenRepository.revokeIfActive(anyString(), eq(NOW))).thenReturn(0);
        assertApiError(catchThrowable(() -> authService.refresh("used")),
                HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN");
        verify(refreshTokenRepository, never()).save(any());
    }

    @Test
    void logoutRevokesTokenAndIsIdempotent() {
        authService.logout("any-token");
        verify(refreshTokenRepository).revokeIfActive(anyString(), eq(NOW));
    }
}
