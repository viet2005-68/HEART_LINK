package com.example.heartlink.notification;

import com.example.heartlink.common.security.JwtProperties;
import com.example.heartlink.common.security.JwtService;
import com.example.heartlink.entity.User;
import com.example.heartlink.repository.UserRepository;
import com.example.heartlink.swipe.SwipeService;
import com.example.heartlink.swipe.dto.SwipeRequest;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.notifications.stream.maximum-connections=2",
        "app.notifications.stream.maximum-per-user=2",
        "app.notifications.stream.writer-threads=1",
        "app.notifications.stream.pending-per-connection=1"
})
class NotificationStreamLifecycleIT {
    @LocalServerPort int port;
    @Autowired UserRepository users;
    @Autowired JwtService jwt;
    @Autowired JwtProperties jwtProperties;
    @Autowired SwipeService swipes;
    @Autowired UserEventStream events;
    @Autowired NotificationStream stream;
    @Autowired MeterRegistry meters;
    @Autowired JdbcTemplate jdbc;

    @Test
    @Timeout(45)
    void disconnectReleasesResourcesAndNotificationHistoryRecoversMissedEvent() throws Exception {
        long a = createUser();
        long b = createUser();
        try (var http = HttpClient.newHttpClient(); var readers = Executors.newCachedThreadPool()) {
            swipes.swipe(a, new SwipeRequest(b, "like"));
            var response = subscribe(http, a, jwt.issue(a));
            try (InputStream body = response.body()) {
                assertThat(response.statusCode()).isEqualTo(200);
                var reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
                assertThat(readFrame(readers, reader)).contains(":connected");
                body.close();
                body.close();
                // A closed peer is detected on the next write; the send must fail and remove its registry entry.
                events.publish(a, "dummy.disconnect-check", 1L, "probe");
            }

            // An idle disconnected socket is noticed on the next 15-second heartbeat write.
            awaitResourcesAtZero(Duration.ofSeconds(22));
            var match = swipes.swipe(b, new SwipeRequest(a, "like")).match();
            assertThat(match).isNotNull();

            var history = http.send(get("/api/v1/notifications", jwt.issue(a)),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(history.statusCode()).isEqualTo(200);
            assertThat(history.body()).contains("MATCH_CREATED", "\"match_id\":" + match.id());
        } finally {
            cleanupUsers(a, b);
        }
    }

    @Test
    @Timeout(15)
    void expiredJwtClosesNetworkStreamAndReleasesAllResources() throws Exception {
        long user = createUser();
        try (var http = HttpClient.newHttpClient(); var readers = Executors.newCachedThreadPool()) {
            String token = tokenExpiringIn(user, Duration.ofSeconds(5));
            var response = subscribe(http, user, token);
            try (InputStream body = response.body()) {
                assertThat(response.statusCode()).isEqualTo(200);
                var reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
                assertThat(readFrame(readers, reader)).contains(":connected");
                assertThat(readToEnd(readers, reader).get(8, TimeUnit.SECONDS)).isTrue();
            }
            awaitResourcesAtZero();
        } finally {
            cleanupUsers(user);
        }
    }

    @Test
    @Timeout(25)
    void multipleDevicesReceiveEventsAndClosingOneDoesNotCloseTheOther() throws Exception {
        long user = createUser();
        try (var http = HttpClient.newHttpClient(); var readers = Executors.newCachedThreadPool()) {
            String token = tokenExpiringIn(user, Duration.ofSeconds(8));
            var first = subscribe(http, user, token);
            var second = subscribe(http, user, token);
            try (InputStream firstBody = first.body(); InputStream secondBody = second.body()) {
                assertThat(first.statusCode()).isEqualTo(200);
                assertThat(second.statusCode()).isEqualTo(200);
                var firstReader = new BufferedReader(new InputStreamReader(firstBody, StandardCharsets.UTF_8));
                var secondReader = new BufferedReader(new InputStreamReader(secondBody, StandardCharsets.UTF_8));
                assertThat(readFrame(readers, firstReader)).contains(":connected");
                assertThat(readFrame(readers, secondReader)).contains(":connected");

                firstBody.close();
                firstBody.close();
                events.publish(user, "dummy.multi-device", 7L, "device-two-only");
                assertThat(readFrame(readers, secondReader)).contains("event:dummy.multi-device", "device-two-only");
            }
            awaitResourcesAtZero(Duration.ofSeconds(15));
        } finally {
            cleanupUsers(user);
        }
    }

    @Test
    @Timeout(30)
    void slowNetworkReaderOverflowsBoundedMailboxWithoutBlockingPublisherAndEventuallyCloses() throws Exception {
        long user = createUser();
        try (var http = HttpClient.newHttpClient(); var readers = Executors.newCachedThreadPool()) {
            var response = subscribe(http, user, jwt.issue(user));
            try (InputStream body = response.body()) {
                assertThat(response.statusCode()).isEqualTo(200);
                var reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
                assertThat(readFrame(readers, reader)).contains(":connected");

                double rejectedBefore = counter("sse_queue_overflow");
                String largePayload = "x".repeat(512 * 1024);
                long started = System.nanoTime();
                for (long id = 1; id <= 128 && counter("sse_queue_overflow") == rejectedBefore; id++) {
                    events.publish(user, "dummy.slow-reader", id, largePayload);
                }
                long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

                assertThat(elapsedMillis).isLessThan(2_000);
                assertThat(counter("sse_queue_overflow")).isGreaterThan(rejectedBefore);

                // Resume reading so the in-flight socket write can finish and the server can close the stream.
                assertThat(readToEnd(readers, reader).get(10, TimeUnit.SECONDS)).isTrue();
            }

            awaitResourcesAtZero();
            var history = http.send(get("/api/v1/notifications", jwt.issue(user)),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(history.statusCode()).isEqualTo(200);
        } finally {
            cleanupUsers(user);
        }
    }

    @Test
    @Timeout(15)
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void applicationShutdownClosesLiveNetworkStreamsAndRejectsNewSubscriptions() throws Exception {
        long user = createUser();
        try (var http = HttpClient.newHttpClient(); var readers = Executors.newCachedThreadPool()) {
            var response = subscribe(http, user, jwt.issue(user));
            try (InputStream body = response.body()) {
                assertThat(response.statusCode()).isEqualTo(200);
                var reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
                assertThat(readFrame(readers, reader)).contains(":connected");

                stream.shutdown();

                assertThat(readToEnd(readers, reader).get(5, TimeUnit.SECONDS)).isTrue();
            }
            awaitResourcesAtZero();
            var rejected = http.send(get("/api/v1/notifications/stream", jwt.issue(user)),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(rejected.statusCode()).isEqualTo(503);
            assertThat(rejected.body()).contains("SSE_CAPACITY_EXHAUSTED");
        } finally {
            cleanupUsers(user);
        }
    }

    private HttpResponse<InputStream> subscribe(HttpClient http, long user, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/api/v1/notifications/stream"))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "text/event-stream")
                .timeout(Duration.ofSeconds(12)).GET().build();
        return http.sendAsync(request,
                HttpResponse.BodyHandlers.ofInputStream()).get(6, TimeUnit.SECONDS);
    }

    private HttpRequest get(String path, String token) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token)
                .timeout(Duration.ofSeconds(12)).GET().build();
    }

    private java.util.concurrent.Future<Boolean> readToEnd(ExecutorService readers, BufferedReader reader) {
        return readers.submit(() -> {
            while (reader.readLine() != null) { }
            return true;
        });
    }

    private String readFrame(ExecutorService readers, BufferedReader reader) throws Exception {
        return readers.submit(() -> {
            var frame = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    if (!frame.isEmpty() && !frame.toString().contains(":heartbeat")) {
                        return frame.toString();
                    }
                    frame.setLength(0);
                } else {
                    frame.append(line).append('\n');
                }
            }
            return frame.toString();
        }).get(5, TimeUnit.SECONDS);
    }

    private void awaitResourcesAtZero() throws InterruptedException {
        awaitResourcesAtZero(Duration.ofSeconds(5));
    }

    private void awaitResourcesAtZero(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline
                && (gauge("heartlink.sse.connections") != 0
                || gauge("heartlink.sse.dispatch.active") != 0
                || gauge("heartlink.sse.dispatch.queued") != 0)) {
            Thread.sleep(25);
        }
        assertThat(gauge("heartlink.sse.connections")).isZero();
        assertThat(gauge("heartlink.sse.dispatch.active")).isZero();
        assertThat(gauge("heartlink.sse.dispatch.queued")).isZero();
        assertThat(gauge("heartlink.sse.dispatch.threads")).isLessThanOrEqualTo(1);
    }

    private double gauge(String name) {
        return meters.get(name).gauge().value();
    }

    private double counter(String event) {
        var counter = meters.find("heartlink.events")
                .tags("event", event, "outcome", "failure").counter();
        return counter == null ? 0 : counter.count();
    }

    private String tokenExpiringIn(long userId, Duration lifetime) {
        Instant now = Instant.now();
        var key = Keys.hmacShaKeyFor(jwtProperties.secret().getBytes(StandardCharsets.UTF_8));
        return Jwts.builder().subject(Long.toString(userId)).issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(lifetime))).signWith(key).compact();
    }

    private long createUser() {
        return users.saveAndFlush(User.builder().email(UUID.randomUUID() + "@example.com")
                .name("SSE lifecycle test").passwordHash("unused").build()).getId();
    }

    private void cleanupUsers(long... ids) {
        var userIds = java.util.Arrays.stream(ids).boxed().toList();
        jdbc.update("delete from notifications where user_id in (" + placeholders(ids.length) + ")", boxed(ids));
        jdbc.update("delete from matches where user_a_id in (" + placeholders(ids.length)
                + ") or user_b_id in (" + placeholders(ids.length) + ")", concat(ids, ids));
        jdbc.update("delete from swipes where swiper_id in (" + placeholders(ids.length)
                + ") or target_id in (" + placeholders(ids.length) + ")", concat(ids, ids));
        users.deleteAllById(userIds);
    }

    private static String placeholders(int count) {
        return String.join(",", java.util.Collections.nCopies(count, "?"));
    }

    private static Object[] concat(long[] first, long[] second) {
        Object[] values = new Object[first.length + second.length];
        for (int i = 0; i < first.length; i++) {
            values[i] = first[i];
            values[first.length + i] = second[i];
        }
        return values;
    }

    private static Object[] boxed(long[] values) {
        Object[] result = new Object[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = values[i];
        }
        return result;
    }
}
