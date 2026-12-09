package com.example.heartlink.common.traffic;

import com.example.heartlink.common.observability.MetricPort;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;

@Component
public class SwipeAdmissionMetrics {
    private final AtomicInteger inFlight = new AtomicInteger();
    private final MetricPort metrics;

    public SwipeAdmissionMetrics(MeterRegistry registry, MetricPort metrics) {
        this.metrics = metrics;
        Gauge.builder("heartlink.swipe.admission.in_flight", inFlight, AtomicInteger::get)
                .description("Number of swipe requests admitted and not yet completed")
                .register(registry);
    }

    void admitted() {
        inFlight.incrementAndGet();
        try {
            metrics.increment(MetricPort.Event.SWIPE_ADMISSION_ADMITTED, MetricPort.Outcome.SUCCESS);
        } catch (RuntimeException exception) {
            inFlight.decrementAndGet();
            throw exception;
        }
    }

    void rejected() {
        metrics.increment(MetricPort.Event.SWIPE_ADMISSION_REJECTED, MetricPort.Outcome.FAILURE);
    }

    void released() {
        int remaining = inFlight.decrementAndGet();
        if (remaining < 0) {
            inFlight.incrementAndGet();
            throw new IllegalStateException("Swipe admission in-flight metric became negative");
        }
    }

    public int inFlight() {
        return inFlight.get();
    }
}
