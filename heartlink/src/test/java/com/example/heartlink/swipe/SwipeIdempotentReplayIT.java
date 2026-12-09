package com.example.heartlink.swipe;

import com.example.heartlink.common.security.JwtService;
import com.example.heartlink.entity.User;
import com.example.heartlink.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SwipeIdempotentReplayIT {
    private static final String KEY = "swipe-retry-1";

    @LocalServerPort int port;
    @Autowired UserRepository users;
    @Autowired JwtService jwt;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    private final HttpClient http = HttpClient.newHttpClient();
    private Long a;
    private Long b;
    private Long c;

    @BeforeEach
    void createFixtures() {
        a = newUser();
        b = newUser();
        c = newUser();
    }

    @AfterEach
    void cleanFixtures() {
        http.close();
        jdbc.update("delete from notifications where user_id in (?, ?, ?)", a, b, c);
        jdbc.update("delete from matches where user_a_id in (?, ?, ?)", a, b, c);
        jdbc.update("delete from swipes where swiper_id in (?, ?, ?)", a, b, c);
        users.deleteAllById(List.of(a, b, c));
    }

    @Test
    void discardedResponseCanBeRecoveredFromCommittedSnapshot() throws Exception {
        var discarded = http.send(swipeRequest(a, KEY, b, "pass"), HttpResponse.BodyHandlers.discarding());
        assertThat(discarded.statusCode()).isEqualTo(201);
        String snapshot = jdbc.queryForObject("""
                select response_body from swipe_idempotency_keys where user_id = ? and response_status = 201
                """, String.class, a);

        var replay = swipe(a, KEY, b, "pass");
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(replay.headers().firstValue("Content-Type")).contains("application/json");
        assertThat(replay.body()).isEqualTo(snapshot);
        assertThat(json.readTree(replay.body()).path("matched").asBoolean()).isFalse();
        assertCounts(1, 0, 0, 1);
    }

    @Test
    void replayReturnsOriginalMatchEvenAfterCancellation() throws Exception {
        assertThat(swipe(b, null, a, "like").statusCode()).isEqualTo(201);
        var first = swipe(a, KEY, b, "like");
        assertThat(first.statusCode()).isEqualTo(201);
        var body = json.readTree(first.body());
        assertThat(body.path("matched").asBoolean()).isTrue();
        long matchId = body.path("match").path("id").asLong();
        var cancel = request(a, "/api/v1/matches/" + matchId).DELETE().build();
        assertThat(http.send(cancel, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);

        var replay = swipe(a, KEY, b, "like");
        assertThat(replay.statusCode()).isEqualTo(first.statusCode());
        assertThat(replay.body()).isEqualTo(first.body());
        assertThat(jdbc.queryForObject("select status from matches where id = ?", String.class, matchId))
                .isEqualTo("CANCELLED");
        assertCounts(2, 1, 2, 1);
    }

    @Test
    void keyIsScopedToUserAndAChangedTargetOrActionConflicts() throws Exception {
        var first = swipe(a, KEY, c, "like");
        var other = swipe(b, KEY, c, "pass");
        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(other.statusCode()).isEqualTo(201);
        assertThat(other.body()).isNotEqualTo(first.body());
        assertThat(swipe(b, KEY, c, "pass").body()).isEqualTo(other.body());
        assertError(swipe(a, KEY, c, "pass"), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertError(swipe(a, KEY, b, "like"), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(swipe(a, KEY, c, "like").body()).isEqualTo(first.body());
        assertCounts(2, 0, 0, 2);
    }

    @Test
    void concurrentSameKeyRequestsCreateOneSwipeAndReturnIdenticalResponses() throws Exception {
        assertThat(swipe(b, null, a, "like").statusCode()).isEqualTo(201);
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return swipe(a, KEY, b, "like");
            });
            var second = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return swipe(a, KEY, b, "like");
            });
            var original = first.get(12, TimeUnit.SECONDS);
            var retry = second.get(12, TimeUnit.SECONDS);
            assertThat(original.statusCode()).isEqualTo(201);
            assertThat(retry.statusCode()).isEqualTo(201);
            assertThat(retry.body()).isEqualTo(original.body());
            assertThat(json.readTree(retry.body()).path("matched").asBoolean()).isTrue();
        }
        assertCounts(2, 1, 2, 1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void notificationOrSnapshotFailureRollsBackBusinessAndKey(boolean rejectSnapshot) throws Exception {
        assertThat(swipe(b, null, a, "like").statusCode()).isEqualTo(201);
        String table = rejectSnapshot ? "swipe_idempotency_keys" : "notifications";
        String condition = rejectSnapshot ? "response_status is null" : "id < 0";
        jdbc.execute("alter table " + table + " add constraint t14_test_reject check (" + condition + ") not valid");
        try {
            assertThat(swipe(a, KEY, b, "like").statusCode()).isEqualTo(500);
            assertCounts(1, 0, 0, 0);
        } finally {
            jdbc.execute("alter table " + table + " drop constraint t14_test_reject");
        }

        var retry = swipe(a, KEY, b, "like");
        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(json.readTree(retry.body()).path("matched").asBoolean()).isTrue();
        assertCounts(2, 1, 2, 1);
    }

    @Test
    void expiredKeyCanBeReusedWithoutReswipingOriginalTarget() throws Exception {
        var first = swipe(a, KEY, b, "pass");
        assertThat(first.statusCode()).isEqualTo(201);
        jdbc.update("update swipe_idempotency_keys set expires_at = now() - interval '1 second' where user_id = ?", a);
        assertError(swipe(a, KEY, b, "pass"), 409, "ALREADY_SWIPED");

        var replacement = swipe(a, KEY, c, "like");
        assertThat(replacement.statusCode()).isEqualTo(201);
        assertThat(replacement.body()).isNotEqualTo(first.body());
        assertThat(swipe(a, KEY, c, "like").body()).isEqualTo(replacement.body());
        assertCounts(2, 0, 0, 1);
    }

    @Test
    void malformedKeyIsRejectedAndMissingKeyPreservesLegacyBehavior() throws Exception {
        for (String key : List.of("", "with space", "k".repeat(129))) {
            assertError(swipe(a, key, b, "pass"), 400, "INVALID_IDEMPOTENCY_KEY");
        }
        assertThat(swipe(a, null, b, "pass").statusCode()).isEqualTo(201);
        assertError(swipe(a, null, b, "like"), 409, "ALREADY_SWIPED");
        assertCounts(1, 0, 0, 0);
    }

    private Long newUser() {
        return users.saveAndFlush(User.builder().email(UUID.randomUUID() + "@example.com")
                .name("Swipe replay test").passwordHash("unused").build()).getId();
    }

    private HttpRequest.Builder request(long user, String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + jwt.issue(user));
    }

    private HttpRequest swipeRequest(long user, String key, long target, String action) {
        var request = request(user, "/api/v1/swipes").header("Content-Type", "application/json");
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return request.POST(HttpRequest.BodyPublishers.ofString(
                "{\"target_id\":" + target + ",\"action\":\"" + action + "\"}")).build();
    }

    private HttpResponse<String> swipe(long user, String key, long target, String action) throws Exception {
        return http.send(swipeRequest(user, key, target, action), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as("HTTP status for %s", response.body()).isEqualTo(status);
        assertThat(json.readTree(response.body()).path("error").path("code").asText()).isEqualTo(code);
    }

    private void assertCounts(long swipes, long matches, long notifications, long keys) {
        assertThat(jdbc.queryForObject("select count(*) from swipes where swiper_id in (?, ?, ?)",
                Long.class, a, b, c)).isEqualTo(swipes);
        assertThat(jdbc.queryForObject("select count(*) from matches where user_a_id in (?, ?, ?)",
                Long.class, a, b, c)).isEqualTo(matches);
        assertThat(jdbc.queryForObject("select count(*) from notifications where user_id in (?, ?, ?)",
                Long.class, a, b, c)).isEqualTo(notifications);
        assertThat(jdbc.queryForObject("select count(*) from swipe_idempotency_keys where user_id in (?, ?, ?)",
                Long.class, a, b, c)).isEqualTo(keys);
    }
}
