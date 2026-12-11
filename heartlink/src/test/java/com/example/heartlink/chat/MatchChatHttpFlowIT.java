package com.example.heartlink.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.hikari.maximum-pool-size=4")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MatchChatHttpFlowIT {
    private static final String API = "/api/v1";
    private static final String PASSWORD = "t30a-fixture-password";

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;

    @Test
    @Timeout(45)
    void participantsCanMatchAndChatWhileOutsidersAndCancelledMatchesAreDenied() throws Exception {
        var trace = new ArrayList<>(List.of("actor\tmethod\tpath\tstatus\terror_code"));
        var ids = new ArrayList<Long>();
        String run = UUID.randomUUID().toString();
        try (var http = HttpClient.newHttpClient()) {
            var alice = registerAndLogin(http, trace, ids, "alice", run);
            var bob = registerAndLogin(http, trace, ids, "bob", run);
            var outsider = registerAndLogin(http, trace, ids, "outsider", run);
            assertRecommended(http, trace, alice, bob);

            var first = swipe(http, trace, alice, bob, "t30a-alice-like");
            assertThat(first.path("matched").isBoolean()).isTrue();
            assertThat(first.path("matched").asBoolean()).isFalse();
            var second = swipe(http, trace, bob, alice, "t30a-bob-like");
            assertThat(second.path("matched").asBoolean()).isTrue();
            long match = second.path("match").path("id").asLong();
            assertThat(match).isPositive();
            assertThat(second.path("match").path("with_user_id").asLong()).isEqualTo(alice.id());
            assertThat(swipe(http, trace, bob, alice, "t30a-bob-like")).isEqualTo(second);

            assertMatch(http, trace, alice, bob, match);
            assertMatch(http, trace, bob, alice, match);
            long aliceNotice = assertNotification(http, trace, alice, match);
            long bobNotice = assertNotification(http, trace, bob, match);
            assertThat(aliceNotice).isNotEqualTo(bobNotice);
            assertEmpty(http, trace, outsider, "/matches");
            assertEmpty(http, trace, outsider, "/notifications");

            String matchPath = "/matches/" + match;
            String messages = matchPath + "/messages";
            assertError(call(http, trace, outsider, "GET", messages + "?after=0", null, null, 403), "MATCH_FORBIDDEN");
            assertError(call(http, trace, outsider, "POST", messages, Map.of("content", "outsider"), null, 403),
                    "MATCH_FORBIDDEN");
            assertError(call(http, trace, outsider, "DELETE", matchPath, null, null, 403), "MATCH_FORBIDDEN");

            long firstMessage = send(http, trace, alice, messages, "Hello Bob");
            long secondMessage = send(http, trace, bob, messages, "Hello Alice");
            long thirdMessage = send(http, trace, alice, messages, "See you soon");
            assertThat(List.of(firstMessage, secondMessage, thirdMessage)).isSorted();

            var history = get(http, trace, bob, messages + "?limit=1");
            assertIds(history, thirdMessage);
            assertThat(history.path("next_before").asLong()).isEqualTo(thirdMessage);
            var older = get(http, trace, bob, messages + "?before=" + thirdMessage + "&limit=2");
            assertIds(older, secondMessage, firstMessage);
            assertThat(older.path("next_before").isNull()).isTrue();

            var delta = get(http, trace, alice, messages + "?after=" + firstMessage + "&limit=1");
            assertIds(delta, secondMessage);
            assertThat(delta.path("next_after").asLong()).isEqualTo(secondMessage);
            assertThat(delta.path("has_more").asBoolean()).isTrue();
            var tail = get(http, trace, alice, messages + "?after=" + secondMessage + "&limit=1");
            assertIds(tail, thirdMessage);
            assertThat(tail.path("next_after").asLong()).isEqualTo(thirdMessage);
            assertThat(tail.path("has_more").asBoolean(true)).isFalse();

            call(http, trace, alice, "DELETE", matchPath, null, null, 204);
            for (var participant : List.of(alice, bob)) {
                assertEmpty(http, trace, participant, "/matches");
                assertError(call(http, trace, participant, "GET", messages, null, null, 404), "MATCH_NOT_FOUND");
                assertError(call(http, trace, participant, "GET", messages + "?after=" + thirdMessage, null, null, 404),
                        "MATCH_NOT_FOUND");
                assertError(call(http, trace, participant, "POST", messages, Map.of("content", "too late"), null, 404),
                        "MATCH_NOT_FOUND");
            }
            assertThat(jdbc.queryForObject("select status from matches where id = ?", String.class, match)).isEqualTo("CANCELLED");
            assertThat(jdbc.queryForList("select sender_id from messages where match_id = ? order by id", Long.class, match))
                    .containsExactly(alice.id(), bob.id(), alice.id());
            assertThat(jdbc.queryForList("select user_id from notifications where match_id = ?", Long.class, match))
                    .containsExactlyInAnyOrder(alice.id(), bob.id());
        } finally {
            Path artifact = Path.of("target", "t30a-http-trace.tsv");
            Files.createDirectories(artifact.getParent());
            Files.write(artifact, trace, StandardCharsets.UTF_8);
            for (long id : ids) {
                jdbc.update("delete from messages where sender_id = ?", id);
                jdbc.update("delete from notifications where user_id = ?", id);
                jdbc.update("delete from swipes where swiper_id = ?", id);
                jdbc.update("delete from refresh_tokens where user_id = ?", id);
            }
            for (long id : ids) {
                jdbc.update("delete from matches where user_a_id = ? or user_b_id = ?", id, id);
                jdbc.update("delete from users where id = ?", id);
            }
        }
    }

    private Actor registerAndLogin(HttpClient http, List<String> trace, List<Long> ids, String name, String run)
            throws Exception {
        String email = name + "-" + run + "@example.test";
        var credentials = Map.of("email", email, "password", PASSWORD);
        var anonymous = new Actor(name, 0, null);
        long id = call(http, trace, anonymous, "POST", "/auth/register",
                Map.of("email", email, "password", PASSWORD, "name", name), null, 201).path("id").asLong();
        assertThat(id).isPositive();
        ids.add(id);
        String token = call(http, trace, anonymous, "POST", "/auth/login", credentials, null, 200)
                .path("access_token").asText();
        assertThat(token).isNotBlank();
        return new Actor(name, id, token);
    }

    private void assertRecommended(HttpClient http, List<String> trace, Actor viewer, Actor target) throws Exception {
        String query = "/recommendations?limit=50";
        String cursor = null;
        boolean found = false;
        do {
            var page = get(http, trace, viewer, cursor == null ? query : query + "&cursor="
                    + URLEncoder.encode(cursor, StandardCharsets.UTF_8));
            for (var item : page.path("items")) {
                long id = item.path("id").asLong();
                assertThat(id).isPositive().isNotEqualTo(viewer.id());
                assertPublicProfile(item);
                found |= id == target.id();
            }
            var next = page.path("next_cursor");
            cursor = next.isTextual() ? next.asText() : null;
        } while (!found && cursor != null);
        assertThat(found).as("participant appears in recommendations").isTrue();
    }

    private JsonNode swipe(HttpClient http, List<String> trace, Actor source, Actor target, String key) throws Exception {
        return call(http, trace, source, "POST", "/swipes", Map.of("target_id", target.id(), "action", "like"), key, 201);
    }

    private void assertMatch(HttpClient http, List<String> trace, Actor actor, Actor partner, long match) throws Exception {
        var page = get(http, trace, actor, "/matches");
        assertIds(page, match);
        assertThat(page.path("total").asLong()).isEqualTo(1);
        var item = page.path("items").get(0);
        assertThat(item.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(item.path("user").path("id").asLong()).isEqualTo(partner.id());
        assertPublicProfile(item.path("user"));
    }

    private long assertNotification(HttpClient http, List<String> trace, Actor actor, long match) throws Exception {
        var items = get(http, trace, actor, "/notifications").path("items");
        assertThat(items.isArray()).isTrue();
        assertThat(items.size()).isEqualTo(1);
        var item = items.get(0);
        assertThat(item.path("type").asText()).isEqualTo("MATCH_CREATED");
        assertThat(item.path("match_id").asLong()).isEqualTo(match);
        long id = item.path("id").asLong();
        assertThat(id).isPositive();
        return id;
    }

    private long send(HttpClient http, List<String> trace, Actor actor, String path, String content) throws Exception {
        var message = call(http, trace, actor, "POST", path, Map.of("content", content), null, 201);
        assertThat(message.path("sender_id").asLong()).isEqualTo(actor.id());
        assertThat(message.path("content").asText()).isEqualTo(content);
        long id = message.path("id").asLong();
        assertThat(id).isPositive();
        return id;
    }

    private void assertPublicProfile(JsonNode profile) {
        assertThat(profile.has("email")).isFalse();
        assertThat(profile.has("password_hash")).isFalse();
        assertThat(profile.has("passwordHash")).isFalse();
    }

    private void assertEmpty(HttpClient http, List<String> trace, Actor actor, String path) throws Exception {
        assertIds(get(http, trace, actor, path));
    }

    private void assertIds(JsonNode page, Long... ids) {
        var items = page.path("items");
        assertThat(items.isArray()).isTrue();
        assertThat(StreamSupport.stream(items.spliterator(), false).map(item -> item.path("id").asLong()).toList())
                .containsExactly(ids);
    }

    private void assertError(JsonNode body, String code) {
        assertThat(body.path("error").path("code").asText()).isEqualTo(code);
    }

    private JsonNode get(HttpClient http, List<String> trace, Actor actor, String path) throws Exception {
        return call(http, trace, actor, "GET", path, null, null, 200);
    }

    private JsonNode call(HttpClient http, List<String> trace, Actor actor, String method, String path,
                          Map<String, ?> body, String key, int expectedStatus) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + API + path))
                .timeout(Duration.ofSeconds(8)).header("Accept", "application/json");
        if (actor.token() != null) {
            request.header("Authorization", "Bearer " + actor.token());
        }
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        var response = http.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        var payload = response.body().isBlank() ? json.createObjectNode() : json.readTree(response.body());
        trace.add(String.join("\t", actor.name(), method, API + path, Integer.toString(response.statusCode()),
                payload.path("error").path("code").asText("")));
        assertThat(response.statusCode()).as("%s %s %s", actor.name(), method, path).isEqualTo(expectedStatus);
        return payload;
    }

    private record Actor(String name, long id, String token) {}
}
