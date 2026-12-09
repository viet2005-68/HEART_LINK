package com.example.heartlink.common.observability;

/** Metrics boundary with a closed set of event names and outcomes to prevent sensitive/high-cardinality tags. */
public interface MetricPort {
    void increment(Event event, Outcome outcome);

    enum Event {
        NOTIFICATION_CREATED,
        NOTIFICATION_DELIVERED,
        NOTIFICATION_DELIVERY_FAILED,
        SSE_CONNECTION_REJECTED,
        SSE_QUEUE_OVERFLOW,
        SSE_DISPATCH_REJECTED,
        RATE_LIMIT_REJECTED,
        SWIPE_ADMISSION_ADMITTED,
        SWIPE_ADMISSION_REJECTED
    }

    enum Outcome {
        SUCCESS,
        FAILURE
    }
}
