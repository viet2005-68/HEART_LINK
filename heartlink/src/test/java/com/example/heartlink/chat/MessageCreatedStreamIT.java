package com.example.heartlink.chat;

import com.example.heartlink.chat.dto.SendMessageRequest;
import com.example.heartlink.common.security.JwtProperties;
import com.example.heartlink.common.security.JwtService;
import com.example.heartlink.entity.User;
import com.example.heartlink.notification.NotificationStream;
import com.example.heartlink.notification.UserEventStream;
import com.example.heartlink.repository.UserRepository;
import com.example.heartlink.swipe.SwipeService;
import com.example.heartlink.swipe.dto.SwipeRequest;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.hikari.maximum-pool-size=4")
@Import(MessageCreatedStreamIT.RecordingConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MessageCreatedStreamIT {
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired JwtService jwt;
    @Autowired JwtProperties jwtProperties;
    @Autowired SwipeService swipes;
    @Autowired ChatService chat;
    @Autowired PlatformTransactionManager transactions;
    @Autowired NotificationStream stream;
    @Autowired RecordingStream recording;
    @Autowired ObjectMapper json;

    private long a;
    private long b;
    private long outsider;
    private long matchId;

    @BeforeEach
    void setUp() {
        a = user();
        b = user();
        outsider = user();
        recording.deliveries.clear();
    }

    @AfterEach
    void removeFixtures() {
        jdbc.update("delete from messages where match_id = ?", matchId);
        jdbc.update("delete from notifications where match_id = ?", matchId);
        jdbc.update("delete from matches where id = ?", matchId);
        jdbc.update("delete from swipes where swiper_id in (?, ?)", a, b);
        users.deleteAllById(List.of(a, b, outsider));
    }

    @Test
    @Timeout(45)
    void publishesOnlyAfterCommitToBothParticipantsAndAllTheirDevices() throws Exception {
        matchId = createMatch();
        try (var http = HttpClient.newHttpClient(); var readers = Executors.newCachedThreadPool();
             var first = connect(http, readers, a); var secondDevice = connect(http, readers, a);
             var partner = connect(http, readers, b); var observer = connect(http, readers, outsider)) {
            var transaction = new TransactionTemplate(transactions);
            long rolledBack = transaction.execute(status -> {
                long id = send(a, "rollback fixture");
                assertThat(recording.deliveries).isEmpty();
                status.setRollbackOnly();
                return id;
            });
            assertThat(recording.deliveries).isEmpty();
            assertThat(jdbc.queryForObject("select count(*) from messages where id = ?", Long.class, rolledBack)).isZero();

            long messageId = transaction.execute(status -> {
                long id = send(a, "private content");
                assertThat(recording.deliveries).isEmpty();
                return id;
            });
            assertThat(recording.deliveries).containsExactly(
                    new Delivery(a, "message.created", null), new Delivery(b, "message.created", null));

            for (var device : List.of(first, secondDevice, partner)) {
                String frame = device.next(readers);
                assertThat(frame).contains("event:message.created").doesNotContain("id:", "private content");
                JsonNode payload = json.readTree(frame.lines().filter(line -> line.startsWith("data:"))
                        .findFirst().orElseThrow().substring("data:".length()));
                assertThat(payload.size()).isEqualTo(2);
                assertThat(payload.path("match_id").asLong()).isEqualTo(matchId);
                assertThat(payload.path("message_id").asLong()).isEqualTo(messageId);
            }

            stream.publish(outsider, "observer.probe", null, "sentinel");
            assertThat(observer.next(readers)).contains("event:observer.probe").doesNotContain("message.created");
        }
    }

    @Test
    @Timeout(40)
    void reconnectUsesRestToDrainOfflinePagesAndUnmatchStillBlocksReads() throws Exception {
        matchId = createMatch();
        long checkpoint = send(a, "seen before disconnect");
        try (var http = HttpClient.newHttpClient(); var readers = Executors.newCachedThreadPool()) {
            try (var initial = connect(http, readers, b)) {
                var page = get(http, b, "?after=0");
                assertThat(json.readTree(page.body()).path("next_after").asLong()).isEqualTo(checkpoint);
            }

            var expected = new ArrayList<Long>();
            for (int i = 0; i < 5; i++) {
                expected.add(send(a, "offline " + i));
            }
            try (var reconnected = connect(http, readers, b)) {
                var seen = new ArrayList<Long>();
                long after = checkpoint;
                for (int page = 0; page < 3; page++) {
                    var response = get(http, b, "?after=" + after + "&limit=2");
                    assertThat(response.statusCode()).isEqualTo(200);
                    var body = json.readTree(response.body());
                    body.path("items").forEach(item -> seen.add(item.path("id").asLong()));
                    after = body.path("next_after").asLong();
                    assertThat(body.path("has_more").asBoolean()).isEqualTo(page < 2);
                }
                assertThat(seen).containsExactlyElementsOf(expected);
                assertThat(json.readTree(get(http, b, "?after=" + after).body()).path("items").isEmpty()).isTrue();

                long afterReconnect = send(a, "online again");
                assertThat(reconnected.next(readers)).contains("\"message_id\":" + afterReconnect + "}");
                var cancelled = request(a, "/api/v1/matches/" + matchId).DELETE().build();
                assertThat(http.send(cancelled, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);
                var denied = get(http, b, "?after=" + after);
                assertThat(denied.statusCode()).isEqualTo(404);
                assertThat(denied.body()).contains("MATCH_NOT_FOUND");
            }
        }
    }

    @Test
    @Timeout(45)
    void matchAndChatHintsAreScopedAndReconnectRecoversEachMessageOnce() throws Exception {
        try (var http = HttpClient.newHttpClient(); var readers = Executors.newCachedThreadPool();
             var alice = connect(http, readers, a); var observer = connect(http, readers, outsider)) {
            var recovery = new ChatRecovery();
            var transaction = new TransactionTemplate(transactions);
            String expiringToken = shortToken(b);

            try (var bob = connect(http, readers, expiringToken)) {
                matchId = transaction.execute(status -> {
                    long pending = createMatch();
                    assertOnlyProbe(readers, a, alice);
                    assertOnlyProbe(readers, b, bob);
                    return pending;
                });
                long aliceNotification = assertMatchFrame(alice.next(readers));
                long bobNotification = assertMatchFrame(bob.next(readers));
                assertThat(aliceNotification).isNotEqualTo(bobNotification);

                long online = transaction.execute(status -> {
                    long pending = send(a, "online before expiry");
                    assertOnlyProbe(readers, a, alice);
                    assertOnlyProbe(readers, b, bob);
                    return pending;
                });
                assertThat(messageHint(alice.next(readers))).isEqualTo(online);
                recovery.onHint(http, bob.next(readers));
                assertThat(recovery.rendered).containsExactly(online);
                assertOnlyProbe(readers, outsider, observer);
                readers.submit(() -> {
                    for (String line; (line = bob.reader.readLine()) != null; ) {
                        assertThat(line).isIn("", ":heartbeat");
                    }
                    return null;
                }).get(12, TimeUnit.SECONDS);
            }

            var expired = request(expiringToken, "/api/v1/notifications/stream").GET().build();
            assertThat(http.send(expired, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
            var offline = new ArrayList<Long>();
            for (int i = 0; i < 3; i++) {
                long id = postMessage(http, "offline " + i);
                offline.add(id);
                assertThat(messageHint(alice.next(readers))).isEqualTo(id);
            }

            try (var reconnected = connect(http, readers, b)) {
                recovery.catchUp(http);
                assertThat(recovery.rendered.subList(1, recovery.rendered.size())).containsExactlyElementsOf(offline);
                int reads = recovery.reads;
                for (long id : List.of(offline.getLast(), offline.getFirst(), offline.getLast())) {
                    stream.publish(b, "message.created", null, Map.of("match_id", matchId, "message_id", id));
                    recovery.onHint(http, reconnected.next(readers));
                }
                assertThat(recovery.reads).isEqualTo(reads);
                assertThat(recovery.rendered).doesNotHaveDuplicates();

                long next = postMessage(http, "online after reconnect");
                recovery.onHint(http, reconnected.next(readers));
                assertThat(recovery.rendered).hasSize(5).endsWith(next).doesNotHaveDuplicates();
                assertThat(messageHint(alice.next(readers))).isEqualTo(next);
                assertOnlyProbe(readers, outsider, observer);

                var cancelled = request(a, "/api/v1/matches/" + matchId).DELETE().build();
                assertThat(http.send(cancelled, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);
                var denied = get(http, b, "?after=" + recovery.cursor);
                assertThat(denied.statusCode()).isEqualTo(404);
                assertThat(json.readTree(denied.body()).path("error").path("code").asText()).isEqualTo("MATCH_NOT_FOUND");
                var sendDenied = http.send(messageRequest("too late"), HttpResponse.BodyHandlers.discarding());
                assertThat(sendDenied.statusCode()).isEqualTo(404);
                assertOnlyProbe(readers, a, alice);
                assertOnlyProbe(readers, b, reconnected);
                assertOnlyProbe(readers, outsider, observer);
            }
        }
    }

    private void assertOnlyProbe(ExecutorService readers, long user, SseConnection connection) {
        // A frame queued after the operation makes the absence of prior events observable without sleeping.
        stream.publish(user, "acceptance.probe", null, "sentinel");
        try {
            assertThat(connection.next(readers)).isEqualTo("event:acceptance.probe\ndata:sentinel\n");
        } catch (Exception exception) {
            throw new AssertionError("Could not read the SSE ordering probe", exception);
        }
    }

    private long assertMatchFrame(String frame) {
        var data = data(frame, "match.created");
        assertThat(data.path("match_id").asLong()).isEqualTo(matchId);
        long id = data.path("notification_id").asLong();
        assertThat(id).isPositive();
        assertThat(frame).contains("id:" + id + "\n");
        return id;
    }

    private long messageHint(String frame) {
        var data = data(frame, "message.created");
        assertThat(data.path("match_id").asLong()).isEqualTo(matchId);
        assertThat(data.size()).isEqualTo(2);
        assertThat(frame.lines().toList()).noneMatch(line -> line.startsWith("id:"));
        long id = data.path("message_id").asLong();
        assertThat(id).isPositive();
        return id;
    }

    private JsonNode data(String frame, String name) {
        assertThat(frame.lines().toList()).contains("event:" + name);
        return json.readTree(frame.lines().filter(line -> line.startsWith("data:"))
                .findFirst().orElseThrow().substring("data:".length()));
    }

    private HttpRequest messageRequest(String content) {
        return request(a, "/api/v1/matches/" + matchId + "/messages").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("content", content)))).build();
    }

    private long postMessage(HttpClient http, String content) throws Exception {
        var response = http.send(messageRequest(content), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(201);
        return json.readTree(response.body()).path("id").asLong();
    }

    private long createMatch() {
        swipes.swipe(a, new SwipeRequest(b, "like"));
        return swipes.swipe(b, new SwipeRequest(a, "like")).match().id();
    }

    private String shortToken(long user) {
        var key = Keys.hmacShaKeyFor(jwtProperties.secret().getBytes(StandardCharsets.UTF_8));
        return Jwts.builder().subject(Long.toString(user)).expiration(Date.from(Instant.now().plusSeconds(8)))
                .signWith(key).compact();
    }

    private final class ChatRecovery {
        private final List<Long> rendered = new ArrayList<>();
        private long cursor;
        private int reads;

        private void onHint(HttpClient http, String frame) throws Exception {
            if (messageHint(frame) > cursor) {
                catchUp(http);
            }
        }

        private void catchUp(HttpClient http) throws Exception {
            JsonNode page;
            do {
                var response = get(http, b, "?after=" + cursor + "&limit=2");
                reads++;
                assertThat(response.statusCode()).isEqualTo(200);
                page = json.readTree(response.body());
                for (var message : page.path("items")) {
                    long id = message.path("id").asLong();
                    assertThat(id).isGreaterThan(cursor);
                    rendered.add(id);
                    cursor = id;
                }
                assertThat(page.path("next_after").asLong()).isEqualTo(cursor);
            } while (page.path("has_more").asBoolean());
        }
    }

    private HttpResponse<String> get(HttpClient http, long user, String query) throws Exception {
        return http.send(request(user, "/api/v1/matches/" + matchId + "/messages" + query).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private SseConnection connect(HttpClient http, ExecutorService readers, long user) throws Exception {
        return connect(http, readers, jwt.issue(user));
    }

    private SseConnection connect(HttpClient http, ExecutorService readers, String token) throws Exception {
        var request = request(token, "/api/v1/notifications/stream").header("Accept", "text/event-stream").GET().build();
        var response = http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).get(6, TimeUnit.SECONDS);
        var connection = new SseConnection(response.body());
        try {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(connection.next(readers)).contains(":connected");
            return connection;
        } catch (Exception | AssertionError failure) {
            connection.close();
            throw failure;
        }
    }

    private HttpRequest.Builder request(long user, String path) {
        return request(jwt.issue(user), path);
    }

    private HttpRequest.Builder request(String token, String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token).timeout(Duration.ofSeconds(5));
    }

    private long send(long user, String content) {
        return chat.send(user, matchId, new SendMessageRequest(content)).id();
    }

    private long user() {
        return users.saveAndFlush(User.builder().email(UUID.randomUUID() + "@example.com")
                .name("Chat SSE test").passwordHash("unused").build()).getId();
    }

    private static final class SseConnection implements AutoCloseable {
        private final InputStream body;
        private final BufferedReader reader;

        private SseConnection(InputStream body) {
            this.body = body;
            reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
        }

        private String next(ExecutorService readers) throws Exception {
            try {
                return readers.submit(() -> {
                    var frame = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (!line.isEmpty()) {
                            frame.append(line).append('\n');
                        } else if (!frame.isEmpty()) {
                            if (!frame.toString().startsWith(":heartbeat")) {
                                return frame.toString();
                            }
                            frame.setLength(0);
                        }
                    }
                    throw new IOException("SSE stream ended before a frame arrived");
                }).get(5, TimeUnit.SECONDS);
            } catch (Exception exception) {
                close();
                throw exception;
            }
        }

        @Override
        public void close() throws IOException {
            body.close();
        }
    }

    record Delivery(long userId, String name, Long id) {}

    static final class RecordingStream implements UserEventStream {
        private final NotificationStream delegate;
        private final List<Delivery> deliveries = new CopyOnWriteArrayList<>();

        RecordingStream(NotificationStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public void publish(long userId, String eventName, Long eventId, Object payload) {
            deliveries.add(new Delivery(userId, eventName, eventId));
            delegate.publish(userId, eventName, eventId, payload);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RecordingConfiguration {
        @Bean
        @Primary
        RecordingStream recordingStream(NotificationStream stream) {
            return new RecordingStream(stream);
        }
    }
}
