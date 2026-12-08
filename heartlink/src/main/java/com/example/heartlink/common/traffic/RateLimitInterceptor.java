package com.example.heartlink.common.traffic;

import com.example.heartlink.common.error.ApiError;
import com.example.heartlink.common.observability.MetricPort;
import com.example.heartlink.common.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;

@Component
public class RateLimitInterceptor implements HandlerInterceptor {
    private static final String API_PREFIX = "/api/v1/";
    private static final String AUTH_PREFIX = "/api/v1/auth/";
    private static final String RATE_LIMITED_BODY = "{\"error\":{\"code\":\"RATE_LIMITED\",\"message\":\"Too many requests\"}}";

    private final TrafficLimitProperties properties;
    private final TokenBucketRegistry buckets;
    private final TokenBucketRegistry.Policy userPolicy;
    private final TokenBucketRegistry.Policy authPolicy;
    private final ClientIpResolver clientIpResolver;
    private final MetricPort metrics;
    private final Clock clock;

    public RateLimitInterceptor(TrafficLimitProperties properties, TokenBucketRegistry buckets,
                                @Qualifier("userRateLimitPolicy") TokenBucketRegistry.Policy userRateLimitPolicy,
                                @Qualifier("authRateLimitPolicy") TokenBucketRegistry.Policy authRateLimitPolicy,
                                ClientIpResolver clientIpResolver, MetricPort metrics, Clock clock) {
        this.properties = properties;
        this.buckets = buckets;
        this.userPolicy = userRateLimitPolicy;
        this.authPolicy = authRateLimitPolicy;
        this.clientIpResolver = clientIpResolver;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        if (!properties.isEnabled()) {
            return true;
        }
        Object routeAttribute = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (!(routeAttribute instanceof String route) || !route.startsWith(API_PREFIX)) {
            return true;
        }

        boolean authRoute = route.startsWith(AUTH_PREFIX);
        String principal;
        TokenBucketRegistry.Policy policy;
        if (authRoute) {
            principal = "ip:" + clientIpResolver.resolve(request.getRemoteAddr(),
                    request.getHeader("X-Forwarded-For"));
            policy = authPolicy;
        } else {
            Object userId = request.getAttribute(CurrentUser.ID);
            if (!(userId instanceof Number number)) {
                // JwtAuthFilter handles missing/invalid credentials before MVC dispatch.
                return true;
            }
            principal = "user:" + number.longValue();
            policy = userPolicy;
        }

        var decision = buckets.consume(new TokenBucketRegistry.Key(principal, route), policy, clock.instant());
        if (decision.allowed()) {
            return true;
        }
        writeRateLimited(response, decision.retryAfter());
        metrics.increment(MetricPort.Event.RATE_LIMIT_REJECTED, MetricPort.Outcome.FAILURE);
        return false;
    }

    private static void writeRateLimited(HttpServletResponse response, Duration retryAfter) throws IOException {
        long retrySeconds = retryAfter.getSeconds() + (retryAfter.getNano() > 0 ? 1 : 0);
        response.setStatus(429);
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1, retrySeconds)));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(RATE_LIMITED_BODY);
    }
}
