package com.example.heartlink.common.traffic;

import com.example.heartlink.common.security.JwtService;
import com.example.heartlink.entity.User;
import com.example.heartlink.repository.UserRepository;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Verifies admission happens before the swipe service can open a database transaction. */
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "app.traffic.rate-limit.enabled=false",
        "app.traffic.swipe-admission.enabled=true",
        "app.traffic.swipe-admission.maximum-in-flight=1",
        "app.traffic.swipe-admission.acquire-timeout=PT1S",
        "app.traffic.swipe-admission.retry-after=PT1S"
})
class SwipeAdmissionIT {
    private static final String DEFAULT_TEST_DATABASE_URL =
            "jdbc:postgresql://127.0.0.1:55432/heartlink_test";

    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    int port;

    @Autowired
    SwipeAdmissionGate gate;

    @Autowired
    SwipeAdmissionMetrics admissionMetrics;

    @Autowired
    UserRepository users;

    @Autowired
    JwtService jwt;

    @Autowired
    HikariDataSource dataSource;

    @Autowired
    MeterRegistry meterRegistry;

    @DynamicPropertySource
    static void registerTestDatabase(DynamicPropertyRegistry registry) {
        String databaseUrl = System.getenv().getOrDefault("HEARTLINK_TEST_DB_URL", DEFAULT_TEST_DATABASE_URL);
        registry.add("spring.datasource.url", () -> databaseUrl);
    }

    @Test
    @Timeout(value = 12, unit = TimeUnit.SECONDS)
    void saturatedSwipeWaitsWithoutTakingConnectionAndReadRouteStillMakesProgress() throws Exception {
        Long callerId = createUser();
        Long targetId = createUser();
        String authorization = "Bearer " + jwt.issue(callerId);
        SwipeAdmissionGate.Permit occupiedPermit = gate.acquire();

        try {
            assertThat(occupiedPermit).isNotNull();
            int activeConnectionsBeforeWait = dataSource.getHikariPoolMXBean().getActiveConnections();
            var blockedSwipe = http.sendAsync(swipeRequest(targetId, authorization),
                    HttpResponse.BodyHandlers.ofString());
            Thread.sleep(150);

            assertThat(blockedSwipe).isNotDone();
            assertThat(dataSource.getHikariPoolMXBean().getActiveConnections())
                    .isEqualTo(activeConnectionsBeforeWait);

            HttpResponse<String> readResponse = http.send(getRequest("/api/v1/recommendations", authorization),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(readResponse.statusCode()).isEqualTo(200);

            HttpResponse<String> rejectedSwipe = blockedSwipe.get(3, TimeUnit.SECONDS);
            assertThat(rejectedSwipe.statusCode()).isEqualTo(503);
            assertThat(rejectedSwipe.headers().firstValue("Retry-After")).contains("1");
            assertThat(rejectedSwipe.body()).contains("SWIPE_ADMISSION_REJECTED");
            assertThat(admissionMetrics.inFlight()).isEqualTo(1);

            HttpResponse<String> apiDocs = http.send(getRequest("/v3/api-docs", null),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(apiDocs.statusCode()).isEqualTo(200);
            assertThat(apiDocs.body()).contains("\"503\"").contains("Retry-After");
            assertThat(meterRegistry.get("heartlink.events").tag("event", "swipe_admission_rejected")
                    .tag("outcome", "failure").counter().count()).isEqualTo(1);
        } finally {
            if (occupiedPermit != null) {
                occupiedPermit.close();
            }
            users.deleteAllById(java.util.List.of(callerId, targetId));
        }

        assertThat(admissionMetrics.inFlight()).isZero();
    }

    private Long createUser() {
        return users.saveAndFlush(User.builder()
                .email("swipe-admission-" + UUID.randomUUID() + "@example.com")
                .name("Swipe Admission Test")
                .passwordHash("unused-in-admission-tests")
                .build()).getId();
    }

    private HttpRequest swipeRequest(Long targetId, String authorization) {
        return HttpRequest.newBuilder(uri("/api/v1/swipes"))
                .header("Authorization", authorization)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"target_id\":" + targetId + ",\"action\":\"like\"}"))
                .build();
    }

    private HttpRequest getRequest(String path, String authorization) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path));
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        return builder.GET().build();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }
}
