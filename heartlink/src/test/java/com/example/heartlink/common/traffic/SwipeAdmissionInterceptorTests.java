package com.example.heartlink.common.traffic;

import com.example.heartlink.common.observability.MetricPort;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class SwipeAdmissionInterceptorTests {

    @Test
    void releasesPermitAfterHandlerExceptionAndLeavesReadRequestsUnrestricted() throws Exception {
        var registry = new SimpleMeterRegistry();
        var metrics = new SwipeAdmissionMetrics(registry, metricPort(registry));
        var properties = properties(1, Duration.ZERO);
        var gate = new SwipeAdmissionGate(properties, metrics);
        var interceptor = new SwipeAdmissionInterceptor(gate, properties);
        var writeRequest = request("POST", "/api/v1/swipes");

        assertThat(interceptor.preHandle(writeRequest, new MockHttpServletResponse(), new Object())).isTrue();
        assertThat(metrics.inFlight()).isEqualTo(1);
        interceptor.afterCompletion(writeRequest, new MockHttpServletResponse(), new Object(),
                new IllegalStateException("simulated controller failure"));
        assertThat(metrics.inFlight()).isZero();

        var occupied = gate.acquire();
        var readRequest = request("GET", "/api/v1/recommendations");
        assertThat(interceptor.preHandle(readRequest, new MockHttpServletResponse(), new Object())).isTrue();
        assertThat(metrics.inFlight()).isEqualTo(1);
        occupied.close();
        assertThat(metrics.inFlight()).isZero();
    }

    @Test
    void saturatedSwipeReturns503AndRetryAfterWithoutLeakingPermit() throws Exception {
        var registry = new SimpleMeterRegistry();
        var metrics = new SwipeAdmissionMetrics(registry, metricPort(registry));
        var properties = properties(1, Duration.ZERO);
        var gate = new SwipeAdmissionGate(properties, metrics);
        var interceptor = new SwipeAdmissionInterceptor(gate, properties);
        var occupied = gate.acquire();
        var request = request("POST", "/api/v1/swipes");
        var response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Retry-After")).isEqualTo("1");
        assertThat(response.getContentAsString()).contains("SWIPE_ADMISSION_REJECTED");
        assertThat(metrics.inFlight()).isEqualTo(1);
        occupied.close();
        assertThat(metrics.inFlight()).isZero();
    }

    @Test
    void interruptedWaiterIsRejectedAndDoesNotLeakOrReleaseAnotherRequestPermit() throws Exception {
        var registry = new SimpleMeterRegistry();
        var metrics = new SwipeAdmissionMetrics(registry, metricPort(registry));
        var properties = properties(1, Duration.ofSeconds(30));
        var gate = new SwipeAdmissionGate(properties, metrics);
        var occupied = gate.acquire();
        var started = new CountDownLatch(1);
        var outcome = new AtomicReference<SwipeAdmissionGate.Permit>();
        var interrupted = new AtomicBoolean();
        Thread waiter = new Thread(() -> {
            started.countDown();
            outcome.set(gate.acquire());
            interrupted.set(Thread.currentThread().isInterrupted());
        });

        waiter.start();
        assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
        waiter.interrupt();
        waiter.join(1000);

        assertThat(waiter.isAlive()).isFalse();
        assertThat(outcome.get()).isNull();
        assertThat(interrupted.get()).isTrue();
        assertThat(metrics.inFlight()).isEqualTo(1);
        assertThat(registry.get("heartlink.events").tag("event", "swipe_admission_rejected")
                .tag("outcome", "failure").counter().count()).isEqualTo(1);
        occupied.close();
        assertThat(metrics.inFlight()).isZero();
    }

    private static MockHttpServletRequest request(String method, String path) {
        var request = new MockHttpServletRequest();
        request.setMethod(method);
        request.setRequestURI(path);
        return request;
    }

    private static SwipeAdmissionProperties properties(int capacity, Duration timeout) {
        var properties = new SwipeAdmissionProperties();
        properties.setEnabled(true);
        properties.setMaximumInFlight(capacity);
        properties.setAcquireTimeout(timeout);
        properties.setRetryAfter(Duration.ofSeconds(1));
        return properties;
    }

    private static MetricPort metricPort(SimpleMeterRegistry registry) {
        return (event, outcome) -> Counter.builder("heartlink.events")
                .tag("event", event.name().toLowerCase(java.util.Locale.ROOT))
                .tag("outcome", outcome.name().toLowerCase(java.util.Locale.ROOT))
                .register(registry)
                .increment();
    }
}
