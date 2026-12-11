package com.example.heartlink.auth;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T05 and T29 full-stack HTTP + PostgreSQL integration tests:
 *  - Multi-byte Unicode 72/73+ UTF-8 byte boundary over real Tomcat + PostgreSQL.
 *  - Legacy seed.sql BCrypt account login compatibility.
 *  - Real PostgreSQL uq_users_email unique constraint -> 409 EMAIL_TAKEN.
 *  - Real PostgreSQL non-email CHECK constraint -> 500 Internal Server Error (never EMAIL_TAKEN, never leaking secrets).
 */
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.hikari.maximum-pool-size=4")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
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

    @AfterEach
    void closeHttp() {
        http.close();
    }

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
    void profileAndLogoutFollowTheHttpContract() throws Exception {
        String email = "profile@example.com";
        var created = register(email, "Original", "old bio");
        assertThat(created.statusCode()).isEqualTo(201);
        var login = login(email);
        assertThat(login.statusCode()).isEqualTo(200);
        JsonNode tokens = objectMapper.readTree(login.body());
        String access = tokens.path("access_token").asText();
        String refresh = tokens.path("refresh_token").asText();
        assertThat(tokens.path("token_type").asText()).isEqualTo("bearer");
        assertThat(tokens.path("expires_in").asLong()).isPositive();
        assertThat(refresh).isNotBlank();

        assertError(profile("GET", null, null), 401, "UNAUTHENTICATED");
        assertProfile(profile("GET", access, null), email, "Original", "old bio");
        assertProfile(profile("PATCH", access, "{\"name\":\" Updated \"}"), email, "Updated", "old bio");
        assertProfile(profile("PATCH", access, "{\"name\":null,\"bio\":null}"), email, "Updated", null);
        assertError(profile("PATCH", access, "{}"), 400, "NO_FIELDS_TO_UPDATE");
        assertError(profile("PATCH", access, "{\"name\":\"   \"}"), 400, "VALIDATION_ERROR");
        assertError(profile("PATCH", access, objectMapper.writeValueAsString(Map.of("bio", "x".repeat(501)))),
                400, "VALIDATION_ERROR");
        assertProfile(profile("GET", access, null), email, "Updated", null);

        for (String token : List.of(refresh, refresh, "unknown-token")) {
            var logout = tokenRequest("logout", token);
            assertThat(logout.statusCode()).isEqualTo(204);
            assertThat(logout.body()).isEmpty();
        }
        assertError(tokenRequest("refresh", refresh), 401, "INVALID_REFRESH_TOKEN");
        assertProfile(profile("GET", access, null), email, "Updated", null);

        jdbc.update("delete from refresh_tokens");
        jdbc.update("delete from users where email = ?", email);
        assertError(profile("GET", access, null), 401, "USER_NOT_FOUND");
        assertError(profile("PATCH", access, "{\"bio\":null}"), 401, "USER_NOT_FOUND");
    }

    @Test
    void concurrentRegistrationReachesTheUniqueConstraintAndCreatesOneNormalizedAccount() throws Exception {
        String email = "race@example.com";
        var responses = raceWhileBlocked("lock table users in share mode",
                () -> register("  RACE@example.com  ", "First", "fixture"),
                () -> register(email, "Second", "fixture"));
        assertThat(responses).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(201, 409);
        assertError(responses.stream().filter(response -> response.statusCode() == 409).findFirst().orElseThrow(),
                409, "EMAIL_TAKEN");
        assertThat(jdbc.queryForList("select email from users", String.class)).containsExactly(email);
        assertThat(login(email).statusCode()).isEqualTo(200);
    }

    @Test
    void concurrentRefreshRotatesOnlyOnceAndRejectsReplayedAndExpiredTokens() throws Exception {
        String email = "rotation@example.com";
        assertThat(register(email, "Rotation", "fixture").statusCode()).isEqualTo(201);
        var login = login(email);
        assertThat(login.statusCode()).isEqualTo(200);
        String original = objectMapper.readTree(login.body()).path("refresh_token").asText();
        assertThat(original).isNotBlank();

        var responses = raceWhileBlocked("select id from refresh_tokens for update",
                () -> tokenRequest("refresh", original), () -> tokenRequest("refresh", original));
        assertThat(responses).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(200, 401);
        assertError(responses.stream().filter(response -> response.statusCode() == 401).findFirst().orElseThrow(),
                401, "INVALID_REFRESH_TOKEN");
        var rotated = objectMapper.readTree(responses.stream().filter(response -> response.statusCode() == 200)
                .findFirst().orElseThrow().body());
        String replacement = rotated.path("refresh_token").asText();
        assertThat(replacement).isNotBlank().isNotEqualTo(original);
        assertProfile(profile("GET", rotated.path("access_token").asText(), null), email, "Rotation", "fixture");
        assertThat(jdbc.queryForObject("select count(*) from refresh_tokens", Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from refresh_tokens where revoked_at is null", Long.class))
                .isEqualTo(1);
        assertError(tokenRequest("refresh", original), 401, "INVALID_REFRESH_TOKEN");
        assertThat(jdbc.update("update refresh_tokens set expires_at = now() - interval '1 second' where revoked_at is null"))
                .isEqualTo(1);
        assertError(tokenRequest("refresh", replacement), 401, "INVALID_REFRESH_TOKEN");
        assertThat(jdbc.queryForObject("select count(*) from refresh_tokens", Long.class)).isEqualTo(2);
    }

    @Test
    void observedHttpValidationIsAdvertisedInOpenApi() throws Exception {
        assertError(postJson("/api/v1/auth/login", Map.of()), 400, "VALIDATION_ERROR");
        assertError(postJson("/api/v1/auth/refresh", Map.of()), 400, "VALIDATION_ERROR");
        assertError(postJson("/api/v1/auth/logout", Map.of()), 400, "VALIDATION_ERROR");
        JsonNode contract;
        try (var reader = Files.newBufferedReader(Path.of("openapi.yaml"))) {
            contract = objectMapper.valueToTree(new Yaml().load(reader));
        }
        JsonNode paths = contract.path("paths");
        for (String route : List.of("login", "register", "refresh", "logout")) {
            assertThat(paths.path("/api/v1/auth/" + route).path("post").path("responses").path("400")
                    .path("$ref").asText()).isEqualTo("#/components/responses/BadRequest");
        }
        for (String method : List.of("get", "patch")) {
            JsonNode responses = paths.path("/api/v1/users/me").path(method).path("responses");
            assertThat(responses.has("401")).isTrue();
            assertThat(responses.has("404")).isFalse();
        }
        assertThat(contract.at("/components/schemas/TokenResponse/required").toString())
                .isEqualTo("[\"access_token\",\"token_type\",\"expires_in\",\"refresh_token\"]");
        assertThat(contract.at("/components/schemas/UserProfile/properties/bio/nullable").asBoolean()).isTrue();
        assertThat(contract.at("/components/schemas/UserProfile/properties/created_at/format").asText()).isEqualTo("date-time");
    }

    private List<HttpResponse<String>> raceWhileBlocked(String lockSql,
            java.util.concurrent.Callable<HttpResponse<String>> first,
            java.util.concurrent.Callable<HttpResponse<String>> second) throws Exception {
        try (var workers = Executors.newFixedThreadPool(2);
             Connection lock = DriverManager.getConnection(IT_DB_URL, DB_USER, DB_PASS);
             Statement statement = lock.createStatement()) {
            lock.setAutoCommit(false);
            statement.execute(lockSql);
            var firstResponse = workers.submit(first);
            var secondResponse = workers.submit(second);
            try {
                // Check actual database waiters so a precheck-only run cannot pass as a race.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                int blocked;
                do {
                    blocked = jdbc.queryForObject("""
                            select count(*) from pg_stat_activity
                            where datname = current_database() and wait_event_type = 'Lock'
                            """, Integer.class);
                    if (blocked == 2) {
                        break;
                    }
                    Thread.sleep(20);
                } while (System.nanoTime() < deadline);
                assertThat(blocked).as("both HTTP requests reached a database write lock").isEqualTo(2);
            } finally {
                lock.rollback();
            }
            return List.of(firstResponse.get(5, TimeUnit.SECONDS), secondResponse.get(5, TimeUnit.SECONDS));
        }
    }

    private void assertProfile(HttpResponse<String> response, String email, String name, String bio) {
        assertThat(response.statusCode()).isEqualTo(200);
        var profile = objectMapper.readTree(response.body());
        assertThat(profile.path("id").asLong()).isPositive();
        assertThat(profile.path("email").asText()).isEqualTo(email);
        assertThat(profile.path("name").asText()).isEqualTo(name);
        if (bio == null) {
            assertThat(profile.path("bio").isNull()).isTrue();
        } else {
            assertThat(profile.path("bio").asText()).isEqualTo(bio);
        }
        assertThat(java.time.Instant.parse(profile.path("created_at").asText())).isNotNull();
        assertThat(profile.has("password_hash")).isFalse();
    }

    private void assertError(HttpResponse<String> response, int status, String code) throws Exception {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(errorCode(response)).isEqualTo(code);
        assertThat(objectMapper.readTree(response.body()).path("error").path("message").asText()).isNotBlank();
    }

    private HttpResponse<String> register(String email, String name, String bio) throws Exception {
        return postJson("/api/v1/auth/register", Map.of("email", email, "password", "fixture-password", "name", name, "bio", bio));
    }

    private HttpResponse<String> login(String email) throws Exception {
        return postJson("/api/v1/auth/login", Map.of("email", email, "password", "fixture-password"));
    }

    private HttpResponse<String> tokenRequest(String action, String token) throws Exception {
        return postJson("/api/v1/auth/" + action, Map.of("refresh_token", token));
    }

    private HttpResponse<String> profile(String method, String access, String body) throws Exception {
        return request(method, "/api/v1/users/me", access, body);
    }

    private HttpResponse<String> postJson(String path, Map<String, Object> body) throws Exception {
        return request("POST", path, null, objectMapper.writeValueAsString(body));
    }

    private HttpResponse<String> request(String method, String path, String access, String body) throws Exception {
        var request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15));
        if (access != null) {
            request.header("Authorization", "Bearer " + access);
        }
        if (body != null) {
            request.header("Content-Type", "application/json; charset=UTF-8");
        }
        return http.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String errorCode(HttpResponse<String> resp) throws Exception {
        JsonNode root = objectMapper.readTree(resp.body());
        return root.path("error").path("code").asText();
    }
}

