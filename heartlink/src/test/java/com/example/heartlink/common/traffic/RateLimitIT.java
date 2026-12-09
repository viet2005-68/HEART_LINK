package com.example.heartlink.common.traffic;

import com.example.heartlink.common.security.JwtService;
import com.example.heartlink.entity.User;
import com.example.heartlink.repository.UserRepository;
import org.junit.jupiter.api.Test;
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

import static org.assertj.core.api.Assertions.assertThat;

/** End-to-end limiter check against the disposable PostgreSQL-backed test profile. */
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "app.traffic.rate-limit.enabled=true",
        "app.traffic.rate-limit.user-capacity=2",
        "app.traffic.rate-limit.user-refill-tokens=1",
        "app.traffic.rate-limit.user-refill-period=PT1H",
        "app.traffic.rate-limit.auth-capacity=2",
        "app.traffic.rate-limit.auth-refill-tokens=1",
        "app.traffic.rate-limit.auth-refill-period=PT1H",
        "app.traffic.rate-limit.trusted-proxies=127.0.0.1/32"
})
class RateLimitIT {
    private static final String DEFAULT_TEST_DATABASE_URL =
            "jdbc:postgresql://127.0.0.1:55432/heartlink_test";

    @DynamicPropertySource
    static void registerTestDatabase(DynamicPropertyRegistry registry) {
        String databaseUrl = System.getenv().getOrDefault("HEARTLINK_TEST_DB_URL", DEFAULT_TEST_DATABASE_URL);
        registry.add("spring.datasource.url", () -> databaseUrl);
    }

    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    int port;

    @Autowired
    UserRepository users;

    @Autowired
    JwtService jwt;

    @Test
    void enforcesJwtUserAndTrustedProxyQuotasAndAdvertises429InOpenApi() throws Exception {
        Long firstUser = createUser();
        Long secondUser = createUser();

        assertThat(recommendations(firstUser).statusCode()).isEqualTo(200);
        assertThat(recommendations(firstUser).statusCode()).isEqualTo(200);
        HttpResponse<String> userRejected = recommendations(firstUser);
        assertThat(userRejected.statusCode()).isEqualTo(429);
        assertThat(userRejected.headers().firstValue("Retry-After")).isPresent();
        assertThat(userRejected.body()).contains("RATE_LIMITED");
        assertThat(recommendations(secondUser).statusCode()).isEqualTo(200);

        assertThat(login("198.51.100.10").statusCode()).isEqualTo(401);
        assertThat(login("198.51.100.10").statusCode()).isEqualTo(401);
        HttpResponse<String> authRejected = login("198.51.100.10");
        assertThat(authRejected.statusCode()).isEqualTo(429);
        assertThat(authRejected.headers().firstValue("Retry-After")).isPresent();
        assertThat(login("198.51.100.11").statusCode()).isEqualTo(401);

        HttpResponse<String> apiDocs = get("/v3/api-docs", null, null);
        assertThat(apiDocs.statusCode()).isEqualTo(200);
        assertThat(apiDocs.body()).contains("\"429\"").contains("Retry-After");
    }

    private Long createUser() {
        String suffix = UUID.randomUUID().toString();
        return users.saveAndFlush(User.builder()
                .email("rate-limit-" + suffix + "@example.com")
                .name("Rate Limit Test")
                .bio("integration fixture")
                .passwordHash("unused-in-token-auth-tests")
                .build()).getId();
    }

    private HttpResponse<String> recommendations(Long userId) throws Exception {
        return get("/api/v1/recommendations", "Bearer " + jwt.issue(userId), null);
    }

    private HttpResponse<String> login(String forwardedIp) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/api/v1/auth/login"))
                .header("Content-Type", "application/json")
                .header("X-Forwarded-For", forwardedIp)
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"email\":\"missing-" + UUID.randomUUID() + "@example.com\",\"password\":\"wrong-password\"}"))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String authorization, String forwardedIp) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).GET();
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        if (forwardedIp != null) {
            request.header("X-Forwarded-For", forwardedIp);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }
}
