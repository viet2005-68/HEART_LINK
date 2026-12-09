package com.example.heartlink.notification;

import com.example.heartlink.common.security.JwtService;
import com.example.heartlink.entity.User;
import com.example.heartlink.repository.UserRepository;
import com.example.heartlink.swipe.SwipeService;
import com.example.heartlink.swipe.dto.SwipeRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.notifications.stream.maximum-connections=2", "app.notifications.stream.maximum-per-user=1"
})
class NotificationStreamIT {
    @LocalServerPort int port;
    @Autowired UserRepository users;
    @Autowired JwtService jwt;
    @Autowired SwipeService swipes;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;

    @Test
    @Timeout(25)
    void networkStreamEnforcesCapsAndDeliversTheCommittedMatchToBothUsers() throws Exception {
        long a = createUser();
        long b = createUser();
        long c = createUser();
        try (var http = HttpClient.newHttpClient(); var readers = Executors.newCachedThreadPool()) {
            var first = subscribe(http, a);
            try (var firstStream = first.body()) {
                assertThat(first.statusCode()).isEqualTo(200);
                var second = subscribe(http, b);
                try (var secondStream = second.body()) {
                    assertThat(second.statusCode()).isEqualTo(200);
                    var firstReader = new BufferedReader(new InputStreamReader(firstStream, StandardCharsets.UTF_8));
                    var secondReader = new BufferedReader(new InputStreamReader(secondStream, StandardCharsets.UTF_8));
                    assertThat(readFrame(readers, firstReader, firstStream)).contains(":connected");
                    assertThat(readFrame(readers, secondReader, secondStream)).contains(":connected");
                    assertRejection(http, a, 429, "SSE_USER_LIMIT");
                    assertRejection(http, c, 503, "SSE_CAPACITY_EXHAUSTED");

                    long rolledBack = new TransactionTemplate(transactions).execute(status -> {
                        swipe(a, b);
                        long matchId = swipe(b, a);
                        status.setRollbackOnly();
                        return matchId;
                    });
                    swipe(a, b);
                    long committed = swipe(b, a);
                    assertThat(committed).isNotEqualTo(rolledBack);
                    for (String frame : List.of(readFrame(readers, firstReader, firstStream),
                            readFrame(readers, secondReader, secondStream))) {
                        assertThat(frame).contains("event:match.created", "\"match_id\":" + committed,
                                "\"notification_id\":").doesNotContain("\"match_id\":" + rolledBack + "}");
                    }
                }
            }
        } finally {
            jdbc.update("delete from notifications where user_id in (?, ?)", a, b);
            jdbc.update("delete from matches where user_a_id=? and user_b_id=?", a, b);
            jdbc.update("delete from swipes where swiper_id in (?, ?)", a, b);
            users.deleteAllById(List.of(a, b, c));
        }
    }

    private long swipe(long source, long target) {
        var match = swipes.swipe(source, new SwipeRequest(target, "like")).match();
        return match == null ? 0 : match.id();
    }

    private HttpResponse<InputStream> subscribe(HttpClient http, long user) throws Exception {
        return http.sendAsync(request(user), HttpResponse.BodyHandlers.ofInputStream()).get(6, TimeUnit.SECONDS);
    }

    private void assertRejection(HttpClient http, long user, int status, String code) throws Exception {
        var response = http.sendAsync(request(user), HttpResponse.BodyHandlers.ofString()).get(6, TimeUnit.SECONDS);
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.body()).contains(code);
    }

    private HttpRequest request(long user) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/notifications/stream"))
                .header("Authorization", "Bearer " + jwt.issue(user)).header("Accept", "text/event-stream")
                .timeout(Duration.ofSeconds(5)).GET().build();
    }

    private String readFrame(ExecutorService readers, BufferedReader reader, InputStream stream) throws Exception {
        try {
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
        } catch (Exception exception) {
            stream.close();
            throw exception;
        }
    }

    private long createUser() {
        return users.saveAndFlush(User.builder().email(UUID.randomUUID() + "@example.com")
                .name("SSE smoke test").passwordHash("unused").build()).getId();
    }
}
