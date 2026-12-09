package com.example.heartlink.common.traffic;

import com.example.heartlink.common.observability.MetricPort;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class SwipeAdmissionGateTests {

    @Test
    void boundsConcurrentPermitsRecordsAdmissionAndReleasesExactlyOnce() {
        var registry = new SimpleMeterRegistry();
        var metrics = new SwipeAdmissionMetrics(registry, metricPort(registry));
        var properties = properties(1, Duration.ZERO);
        var gate = new SwipeAdmissionGate(properties, metrics);

        var first = gate.acquire();
        assertThat(first).isNotNull();
        assertThat(metrics.inFlight()).isEqualTo(1);
        assertThat(gate.acquire()).isNull();
        assertThat(metrics.inFlight()).isEqualTo(1);
        assertThat(registry.get("heartlink.events").tag("event", "swipe_admission_admitted")
                .tag("outcome", "success").counter().count()).isEqualTo(1);
        assertThat(registry.get("heartlink.events").tag("event", "swipe_admission_rejected")
                .tag("outcome", "failure").counter().count()).isEqualTo(1);
        assertThat(registry.get("heartlink.swipe.admission.in_flight").gauge().value()).isEqualTo(1);

        first.close();
        first.close();
        assertThat(metrics.inFlight()).isZero();
        var next = gate.acquire();
        assertThat(next).isNotNull();
        next.close();
        assertThat(metrics.inFlight()).isZero();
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
