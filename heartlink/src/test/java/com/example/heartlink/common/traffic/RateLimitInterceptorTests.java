package com.example.heartlink.common.traffic;

import com.example.heartlink.common.observability.MetricPort;
import com.example.heartlink.common.security.CurrentUser;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitInterceptorTests {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void authRouteIsLimitedByIpAndRouteAndReturns429WithRetryAfter() throws Exception {
        var properties = properties();
        properties.setAuthCapacity(1);
        properties.setAuthRefillTokens(1);
        properties.setAuthRefillPeriod(Duration.ofSeconds(60));
        var registry = new TokenBucketRegistry(100, Duration.ofMinutes(5));
        var meterRegistry = new SimpleMeterRegistry();
        MetricPort metrics = metricPort(meterRegistry);
        var interceptor = interceptor(properties, registry, metrics);
        var firstResponse = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(authRequest("192.0.2.10", "/api/v1/auth/login"),
                firstResponse, new Object())).isTrue();

        var rejectedResponse = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(authRequest("192.0.2.10", "/api/v1/auth/login"),
                rejectedResponse, new Object())).isFalse();

        assertThat(rejectedResponse.getStatus()).isEqualTo(429);
        assertThat(rejectedResponse.getHeader("Retry-After")).isEqualTo("60");
        assertThat(rejectedResponse.getContentAsString())
                .contains("\"code\":\"RATE_LIMITED\"");
        assertThat(meterRegistry.get("heartlink.events")
                .tag("event", "rate_limit_rejected").tag("outcome", "failure")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    void authenticatedUsersHaveSeparateBucketsPerRouteAndIdentityComesFromJwtAttribute() throws Exception {
        var properties = properties();
        properties.setUserCapacity(1);
        properties.setUserRefillTokens(1);
        properties.setUserRefillPeriod(Duration.ofMinutes(1));
        var interceptor = interceptor(properties,
                new TokenBucketRegistry(100, Duration.ofMinutes(5)), (event, outcome) -> { });

        assertThat(interceptor.preHandle(userRequest(10L, "/api/v1/messages"),
                new MockHttpServletResponse(), new Object())).isTrue();
        var sameUserAndRoute = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(userRequest(10L, "/api/v1/messages"),
                sameUserAndRoute, new Object())).isFalse();
        assertThat(interceptor.preHandle(userRequest(11L, "/api/v1/messages"),
                new MockHttpServletResponse(), new Object())).isTrue();
        assertThat(interceptor.preHandle(userRequest(10L, "/api/v1/notifications"),
                new MockHttpServletResponse(), new Object())).isTrue();

        var noJwtIdentity = apiRequest("/api/v1/messages");
        noJwtIdentity.setAttribute("userId", 10L);
        assertThat(interceptor.preHandle(noJwtIdentity, new MockHttpServletResponse(), new Object())).isTrue();
    }

    private static RateLimitInterceptor interceptor(TrafficLimitProperties properties,
                                                       TokenBucketRegistry registry, MetricPort metrics) {
        return new RateLimitInterceptor(properties, registry,
                new TokenBucketRegistry.Policy(properties.getUserCapacity(), properties.getUserRefillTokens(),
                        properties.getUserRefillPeriod()),
                new TokenBucketRegistry.Policy(properties.getAuthCapacity(), properties.getAuthRefillTokens(),
                        properties.getAuthRefillPeriod()),
                new ClientIpResolver(properties.getTrustedProxies()), metrics,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static MetricPort metricPort(SimpleMeterRegistry registry) {
        return (event, outcome) -> io.micrometer.core.instrument.Counter.builder("heartlink.events")
                .tag("event", event.name().toLowerCase(java.util.Locale.ROOT))
                .tag("outcome", outcome.name().toLowerCase(java.util.Locale.ROOT))
                .register(registry).increment();
    }

    private static TrafficLimitProperties properties() {
        var properties = new TrafficLimitProperties();
        properties.setEnabled(true);
        properties.setTrustedProxies(List.of());
        return properties;
    }

    private static MockHttpServletRequest authRequest(String ip, String route) {
        var request = apiRequest(route);
        request.setRemoteAddr(ip);
        request.addHeader("X-Forwarded-For", "198.51.100.99");
        return request;
    }

    private static MockHttpServletRequest userRequest(Long userId, String route) {
        var request = apiRequest(route);
        request.setAttribute(CurrentUser.ID, userId);
        return request;
    }

    private static MockHttpServletRequest apiRequest(String route) {
        var request = new MockHttpServletRequest();
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, route);
        return request;
    }
}
