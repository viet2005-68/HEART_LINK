package com.example.heartlink.auth;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.heartlink.common.error.GlobalExceptionHandler;
import com.example.heartlink.common.security.JwtProperties;
import com.example.heartlink.common.security.JwtService;
import com.example.heartlink.entity.User;
import com.example.heartlink.repository.RefreshTokenRepository;
import com.example.heartlink.repository.UserRepository;
import jakarta.servlet.ServletException;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Standalone HTTP tests for /api/v1/auth/register and /api/v1/auth/login (no PostgreSQL required).
 * Covers UTF-8 72/73+ byte boundaries (ASCII, Vietnamese, emoji), wrong passwords, legacy BCrypt hashes,
 * duplicate email vs non-email integrity errors, and log-redaction safety.
 */
class AuthHttpTests {

    private static final Instant NOW = Instant.parse("2026-12-06T00:00:00Z");
    private static final JwtProperties JWT_PROPS =
            new JwtProperties("standalone-http-test-secret-at-least-32-bytes!", 3600, 604800);
    private static final String LEGACY_SEED_HASH =
            "$2a$10$DuSMEmXqBUBN2MaSDuCix.pqSO30r5FflH..jSf2yTzCgygxHwqva";

    private final UserRepository userRepository = mock(UserRepository.class);
    private final RefreshTokenRepository refreshTokenRepository = mock(RefreshTokenRepository.class);
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder(4);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final JwtService jwtService = new JwtService(JWT_PROPS, clock);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, User> inMemoryUsers = new LinkedHashMap<>();
    private final AtomicLong idSeq = new AtomicLong(100);

    private LocalValidatorFactoryBean validator;
    private MockMvc mvc;
    private Logger rootLogger;
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        inMemoryUsers.clear();
        when(userRepository.existsByEmail(anyString())).thenAnswer(inv -> inMemoryUsers.containsKey(inv.getArgument(0)));
        when(userRepository.findByEmail(anyString())).thenAnswer(inv -> Optional.ofNullable(inMemoryUsers.get(inv.getArgument(0))));
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(inv -> {
            User u = inv.getArgument(0);
            if (inMemoryUsers.containsKey(u.getEmail())) {
                SQLException sqlEx = new SQLException(
                        "ERROR: duplicate key value violates unique constraint \"uq_users_email\"", "23505");
                throw new DataIntegrityViolationException(
                        "duplicate email", new ConstraintViolationException("dup", sqlEx, "uq_users_email"));
            }
            u.setId(idSeq.incrementAndGet());
            inMemoryUsers.put(u.getEmail(), u);
            return u;
        });

        validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();

        AuthService authService = new AuthService(
                userRepository, refreshTokenRepository, passwordEncoder, jwtService, JWT_PROPS, clock);
        mvc = MockMvcBuilders.standaloneSetup(new AuthController(authService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setValidator(validator)
                .build();

        rootLogger = (Logger) LoggerFactory.getLogger("com.example.heartlink");
        logAppender = new ListAppender<>();
        logAppender.start();
        rootLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        if (rootLogger != null && logAppender != null) {
            rootLogger.detachAppender(logAppender);
        }
        if (validator != null) {
            validator.destroy();
        }
    }

    @Test
    void accepts72ByteAsciiVietnameseAndEmojiPasswordsAndRejects73PlusBytesWith400() throws Exception {
        List<String> valid72Passwords = List.of(
                "a".repeat(72),                         // 72 ASCII chars = 72 UTF-8 bytes
                "đ".repeat(36),                         // 36 2-byte chars = 72 UTF-8 bytes
                "ậ".repeat(24),                         // 24 3-byte Vietnamese chars = 72 UTF-8 bytes
                "🔒".repeat(18),                        // 18 4-byte emojis (36 UTF-16 chars) = 72 UTF-8 bytes
                "MậtKhẩu🔒".repeat(4) + "123456789012"  // mixed = 72 UTF-8 bytes
        );

        int idx = 0;
        for (String pwd72 : valid72Passwords) {
            assertThat(pwd72.getBytes(StandardCharsets.UTF_8)).hasSize(72);
            String email = "valid" + (idx++) + "@example.com";

            mvc.perform(post("/api/v1/auth/register")
                            .contentType(MediaType.APPLICATION_JSON)
                            .characterEncoding(StandardCharsets.UTF_8)
                            .content(registerJson(email, pwd72, "User " + idx)))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.email").value(email))
                    .andExpect(jsonPath("$.password").doesNotExist())
                    .andExpect(jsonPath("$.passwordHash").doesNotExist());

            MvcResult loginOk = mvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .characterEncoding(StandardCharsets.UTF_8)
                            .content(loginJson(email, pwd72)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.access_token").isString())
                    .andExpect(jsonPath("$.refresh_token").isString())
                    .andReturn();

            String tokenBody = loginOk.getResponse().getContentAsString(StandardCharsets.UTF_8);
            String issuedAccess = objectMapper.readTree(tokenBody).get("access_token").asText();
            String issuedRefresh = objectMapper.readTree(tokenBody).get("refresh_token").asText();

            // 73-byte password with identical 72-byte prefix MUST return 400 (proving no silent truncation)
            mvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .characterEncoding(StandardCharsets.UTF_8)
                            .content(loginJson(email, pwd72 + "z")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));

            assertLogsNeverContain(pwd72, issuedAccess, issuedRefresh);
        }

        List<String> invalidOver72Passwords = List.of(
                "a".repeat(73),          // 73 bytes
                "đ".repeat(36) + "a",    // 37 chars, 73 bytes
                "ậ".repeat(24) + "a",    // 25 chars, 73 bytes
                "ậ".repeat(25),          // 25 chars, 75 bytes
                "🔒".repeat(18) + "!"    // 37 UTF-16 chars, 73 bytes
        );

        for (String over72 : invalidOver72Passwords) {
            assertThat(over72.getBytes(StandardCharsets.UTF_8).length).isGreaterThan(72);

            mvc.perform(post("/api/v1/auth/register")
                            .contentType(MediaType.APPLICATION_JSON)
                            .characterEncoding(StandardCharsets.UTF_8)
                            .content(registerJson("over@example.com", over72, "Over")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));

            mvc.perform(post("/api/v1/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .characterEncoding(StandardCharsets.UTF_8)
                            .content(loginJson("over@example.com", over72)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));

            assertLogsNeverContain(over72);
        }
    }

    @Test
    void wrongPasswordReturns401AndLegacySeedAccountLogsInCleanly() throws Exception {
        inMemoryUsers.put("anna@example.com", User.builder()
                .id(1L)
                .email("anna@example.com")
                .passwordHash(LEGACY_SEED_HASH)
                .name("Anna")
                .build());

        // Legacy account from Phase 1 seed.sql logs in with 200 OK
        mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginJson("Anna@Example.com", "123456")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token_type").value("bearer"));

        // Wrong password returns 401 INVALID_CREDENTIALS
        mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginJson("anna@example.com", "wrong-password")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void duplicateEmailReturns409WhileNonEmailIntegrityFailureIsNotMappedToEmailTaken() throws Exception {
        // First registration succeeds
        mvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerJson("dup@example.com", "123456", "First")))
                .andExpect(status().isCreated());

        // Second registration (pre-check) returns 409 EMAIL_TAKEN
        mvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerJson(" DUP@example.com ", "123456", "Second")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("EMAIL_TAKEN"));

        // Race condition: existsByEmail returns false, saveAndFlush throws uq_users_email -> 409 EMAIL_TAKEN
        when(userRepository.existsByEmail("race@example.com")).thenReturn(false);
        SQLException dupEmailSql = new SQLException(
                "ERROR: duplicate key value violates unique constraint \"uq_users_email\"", "23505");
        when(userRepository.saveAndFlush(any(User.class))).thenThrow(
                new DataIntegrityViolationException("race", new ConstraintViolationException("race", dupEmailSql, "uq_users_email")));

        mvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerJson("race@example.com", "123456", "Race")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("EMAIL_TAKEN"));

        // Non-email DB integrity violation (e.g. CHECK constraint 23514) MUST NOT return 409 EMAIL_TAKEN
        SQLException checkSql = new SQLException("ERROR: new row violates check constraint \"chk_users_name\"", "23514");
        DataIntegrityViolationException nonEmailIntegrity = new DataIntegrityViolationException(
                "check violation", new ConstraintViolationException("check", checkSql, "chk_users_name"));
        when(userRepository.existsByEmail("other@example.com")).thenReturn(false);
        when(userRepository.saveAndFlush(any(User.class))).thenThrow(nonEmailIntegrity);

        assertThatThrownBy(() -> mvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerJson("other@example.com", "123456", "Other"))))
                .isInstanceOf(ServletException.class)
                .hasRootCause(checkSql);
    }

    @Test
    void sqlMessageMentioningEmailConstraintDoesNotBecomeHttp409() {
        for (String constraint : List.of("uq_users_email_archive", "users_email_key_backup", "uq_users_email")) {
            SQLException sql = new SQLException(
                    "duplicate key violates unique constraint \"" + constraint + "\"", "23505");
            when(userRepository.saveAndFlush(any(User.class)))
                    .thenThrow(new DataIntegrityViolationException("unstructured driver error", sql));
            assertThatThrownBy(() -> mvc.perform(post("/api/v1/auth/register")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(registerJson("fresh@example.com", "123456", "Fresh"))))
                    .isInstanceOf(ServletException.class).hasRootCause(sql);
        }
    }

    private String registerJson(String email, String password, String name) throws Exception {
        return objectMapper.writeValueAsString(Map.of(
                "email", email,
                "password", password,
                "name", name
        ));
    }

    private String loginJson(String email, String password) throws Exception {
        return objectMapper.writeValueAsString(Map.of(
                "email", email,
                "password", password
        ));
    }

    private void assertLogsNeverContain(String... secrets) {
        for (ILoggingEvent event : logAppender.list) {
            String formatted = event.getFormattedMessage();
            for (String secret : secrets) {
                assertThat(formatted).doesNotContain(secret);
            }
        }
    }
}

