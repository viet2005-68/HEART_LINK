package com.example.heartlink.chat;

import com.example.heartlink.chat.dto.SendMessageRequest;
import com.example.heartlink.common.security.JwtService;
import com.example.heartlink.entity.User;
import com.example.heartlink.notification.NotificationStream;
import com.example.heartlink.notification.UserEventStream;
import com.example.heartlink.repository.UserRepository;
import com.example.heartlink.swipe.SwipeService;
import com.example.heartlink.swipe.dto.SwipeRequest;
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
import java.util.ArrayList;
import java.util.List;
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
        swipes.swipe(a, new SwipeRequest(b, "like"));
        matchId = swipes.swipe(b, new SwipeRequest(a, "like")).match().id();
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

    private HttpResponse<String> get(HttpClient http, long user, String query) throws Exception {
        return http.send(request(user, "/api/v1/matches/" + matchId + "/messages" + query).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private SseConnection connect(HttpClient http, ExecutorService readers, long user) throws Exception {
        var request = request(user, "/api/v1/notifications/stream").header("Accept", "text/event-stream").GET().build();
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
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + jwt.issue(user)).timeout(Duration.ofSeconds(5));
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
