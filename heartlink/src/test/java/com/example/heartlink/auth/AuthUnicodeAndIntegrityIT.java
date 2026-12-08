package com.example.heartlink.auth;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T05 full-stack HTTP + PostgreSQL 16 integration tests:
 *  - Multi-byte Unicode 72/73+ UTF-8 byte boundary over real Tomcat + PostgreSQL.
 *  - Legacy seed.sql BCrypt account login compatibility.
 *  - Real PostgreSQL uq_users_email unique constraint -> 409 EMAIL_TAKEN.
 *  - Real PostgreSQL non-email CHECK constraint -> 500 Internal Server Error (never EMAIL_TAKEN, never leaking secrets).
 */
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AuthUnicodeAndIntegrityIT {

    private static final String ADMIN_URL = "jdbc:postgresql://127.0.0.1:55432/postgres";
    private static final String IT_DB_NAME = "heartlink_t05_it";
    private static final String IT_DB_URL = "jdbc:postgresql://127.0.0.1:55432/" + IT_DB_NAME;
    private static final String DB_USER = "postgres";
    private static final String DB_PASS = "test";
    private static final String LEGACY_SEED_HASH =
            "$2a$10$DuSMEmXqBUBN2MaSDuCix.pqSO30r5FflH..jSf2yTzCgygxHwqva";

    @DynamicPropertySource
    static void registerIsolatedDatabase(DynamicPropertyRegistry registry) {
        try (Connection conn = DriverManager.getConnection(ADMIN_URL, DB_USER, DB_PASS);
             Statement stmt = conn.createStatement()) {
            stmt.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '"
                    + IT_DB_NAME + "' AND pid <> pg_backend_pid()");
            stmt.execute("DROP DATABASE IF EXISTS " + IT_DB_NAME);
            stmt.execute("CREATE DATABASE " + IT_DB_NAME);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create isolated database " + IT_DB_NAME, e);
        }
        registry.add("spring.datasource.url", () -> IT_DB_URL);
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper objectMapper;

    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void cleanTables() {
        jdbc.update("DELETE FROM refresh_tokens");
        jdbc.update("DELETE FROM notifications");
        jdbc.update("DELETE FROM messages");
        jdbc.update("DELETE FROM matches");
        jdbc.update("DELETE FROM swipes");
        jdbc.update("DELETE FROM users");
    }

    @Test
    void unicode72And73ByteBoundariesWrongPasswordAndLegacyAccountWorkOverRealHttpAndPostgres() throws Exception {
        // 24 * 'ậ' (3 bytes) = 72 UTF-8 bytes
        String vn72 = "ậ".repeat(23) + "Ab1";
        String vn72WrongLastByte = "ậ".repeat(23) + "Ab2";
        String vn73 = vn72 + "x";
        assertThat(vn72.getBytes(StandardCharsets.UTF_8)).hasSize(72);
        assertThat(vn73.getBytes(StandardCharsets.UTF_8)).hasSize(73);

        // 73 UTF-8 bytes rejected with 400 on register
        HttpResponse<String> reg73 = postJson("/api/v1/auth/register", Map.of(
                "email", "unicode@example.com",
                "password", vn73,
                "name", "Tài"
        ));
        assertThat(reg73.statusCode()).isEqualTo(400);
        assertThat(errorCode(reg73)).isEqualTo("VALIDATION_ERROR");

        // 72 UTF-8 bytes accepted with 201 on register
        HttpResponse<String> reg72 = postJson("/api/v1/auth/register", Map.of(
                "email", "unicode@example.com",
                "password", vn72,
                "name", "Tài"
        ));
        assertThat(reg72.statusCode()).isEqualTo(201);

        // Login with exact 72-byte Unicode password -> 200 OK
        HttpResponse<String> login72 = postJson("/api/v1/auth/login", Map.of(
                "email", "unicode@example.com",
                "password", vn72
        ));
        assertThat(login72.statusCode()).isEqualTo(200);
        assertThat(objectMapper.readTree(login72.body()).path("access_token").asText()).isNotBlank();

        // Login with wrong 72nd byte -> 401 INVALID_CREDENTIALS
        HttpResponse<String> loginWrong = postJson("/api/v1/auth/login", Map.of(
                "email", "unicode@example.com",
                "password", vn72WrongLastByte
        ));
        assertThat(loginWrong.statusCode()).isEqualTo(401);
        assertThat(errorCode(loginWrong)).isEqualTo("INVALID_CREDENTIALS");

        // Login with 73-byte prefix -> 400 VALIDATION_ERROR (never truncated to match vn72!)
        HttpResponse<String> login73 = postJson("/api/v1/auth/login", Map.of(
                "email", "unicode@example.com",
                "password", vn73
        ));
        assertThat(login73.statusCode()).isEqualTo(400);
        assertThat(errorCode(login73)).isEqualTo("VALIDATION_ERROR");

        // Legacy seed.sql account inserted directly into PostgreSQL still logs in -> 200 OK
        jdbc.update("""
                INSERT INTO users (email, password_hash, name, bio, created_at)
                VALUES ('anna@example.com', ?, 'Anna', 'Seed user', NOW())
                """, LEGACY_SEED_HASH);
        HttpResponse<String> legacyLogin = postJson("/api/v1/auth/login", Map.of(
                "email", "anna@example.com",
                "password", "123456"
        ));
        assertThat(legacyLogin.statusCode()).isEqualTo(200);
    }

    @Test
    void mapsRealPostgresEmailUniqueConstraintTo409ButReturns500ForOtherIntegrityErrors() throws Exception {
        // Trigger a real DB-level uq_users_email unique violation AFTER existsByEmail() runs using a BEFORE INSERT trigger
        jdbc.update("""
                INSERT INTO users (email, password_hash, name, created_at)
                VALUES ('taken-in-db@example.com', ?, 'Existing', NOW())
                """, LEGACY_SEED_HASH);
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION fn_t05_force_dup_email() RETURNS trigger AS $$
                BEGIN
                    NEW.email := 'taken-in-db@example.com';
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql;
                CREATE TRIGGER trg_t05_force_dup_email
                BEFORE INSERT ON users
                FOR EACH ROW EXECUTE FUNCTION fn_t05_force_dup_email();
                """);
        try {
            HttpResponse<String> raceDupResp = postJson("/api/v1/auth/register", Map.of(
                    "email", "fresh-looking@example.com",
                    "password", "123456",
                    "name", "Race Loser"
            ));
            assertThat(raceDupResp.statusCode()).isEqualTo(409);
            assertThat(errorCode(raceDupResp)).isEqualTo("EMAIL_TAKEN");
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS trg_t05_force_dup_email ON users");
            jdbc.execute("DROP FUNCTION IF EXISTS fn_t05_force_dup_email()");
        }

        // Trigger a real PostgreSQL non-email CHECK constraint violation -> must return HTTP 500, NEVER 409 EMAIL_TAKEN
        String sensitivePwd = "DoNotLeakMe123!🔒";
        jdbc.execute("ALTER TABLE users ADD CONSTRAINT chk_t05_reject_name CHECK (name <> 'TRIGGER_CHECK_FAIL')");
        try {
            HttpResponse<String> checkFailResp = postJson("/api/v1/auth/register", Map.of(
                    "email", "unique-valid@example.com",
                    "password", sensitivePwd,
                    "name", "TRIGGER_CHECK_FAIL"
            ));
            assertThat(checkFailResp.statusCode()).isEqualTo(500);
            assertThat(checkFailResp.body())
                    .doesNotContain("EMAIL_TAKEN")
                    .doesNotContain(sensitivePwd)
                    .doesNotContain("chk_t05_reject_name");
        } finally {
            jdbc.execute("ALTER TABLE users DROP CONSTRAINT IF EXISTS chk_t05_reject_name");
        }
    }

    @Test
    void asciiAndEmojiBoundariesWorkThroughRealHttpAndDatabase() throws Exception {
        int index = 0;
        for (String password : List.of("a".repeat(72), "🔒".repeat(18))) {
            String email = "boundary" + index++ + "@example.com";
            assertThat(password.getBytes(StandardCharsets.UTF_8)).hasSize(72);
            assertThat(postJson("/api/v1/auth/register", Map.of(
                    "email", email, "password", password, "name", "Boundary")).statusCode()).isEqualTo(201);
            assertThat(postJson("/api/v1/auth/login", Map.of(
                    "email", email, "password", password)).statusCode()).isEqualTo(200);
            for (String endpoint : List.of("register", "login")) {
                HttpResponse<String> rejected = postJson("/api/v1/auth/" + endpoint, Map.of(
                        "email", email, "password", password + "x", "name", "Boundary"));
                assertThat(rejected.statusCode()).isEqualTo(400);
                assertThat(errorCode(rejected)).isEqualTo("VALIDATION_ERROR");
            }
        }
    }

    @Test
    void similarlyNamedNonEmailUniqueConstraintReturns500InsteadOfEmailTaken() throws Exception {
        jdbc.update("INSERT INTO users (email, password_hash, name, created_at) VALUES (?, ?, ?, NOW())",
                "existing@example.com", LEGACY_SEED_HASH, "Same Name");
        // A different unique constraint whose name contains the real email constraint name.
        jdbc.execute("ALTER TABLE users ADD CONSTRAINT uq_users_email_archive UNIQUE (name)");
        try {
            HttpResponse<String> response = postJson("/api/v1/auth/register", Map.of(
                    "email", "different@example.com", "password", "123456", "name", "Same Name"));
            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.body()).doesNotContain("EMAIL_TAKEN", "uq_users_email_archive", "123456");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE email = 'different@example.com'", Long.class))
                    .isZero();
        } finally {
            jdbc.execute("ALTER TABLE users DROP CONSTRAINT uq_users_email_archive");
        }
    }

    private HttpResponse<String> postJson(String path, Map<String, Object> body) throws Exception {
        String json = objectMapper.writeValueAsString(body);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String errorCode(HttpResponse<String> resp) throws Exception {
        JsonNode root = objectMapper.readTree(resp.body());
        return root.path("error").path("code").asText();
    }
}

