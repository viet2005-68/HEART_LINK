# T16 Swipe Admission Runbook

Admission control applies only to `POST /api/v1/swipes`. The MVC interceptor runs after the cheap rate-limit check and before dispatch to `SwipeController`, so requests waiting for a permit do not enter `SwipeService` or start its database transaction.

## Configuration

| Environment variable | Default | Purpose |
| --- | ---: | --- |
| `HEARTLINK_SWIPE_ADMISSION_ENABLED` | `true` | Enable the gate |
| `HEARTLINK_SWIPE_MAX_IN_FLIGHT` | `8` | Maximum admitted swipe requests per application process |
| `HEARTLINK_SWIPE_ADMISSION_TIMEOUT` | `PT0.25S` | Finite time a request may wait for a permit |
| `HEARTLINK_SWIPE_ADMISSION_RETRY_AFTER` | `PT1S` | Retry delay returned on HTTP 503 |

The gate also allows at most `HEARTLINK_SWIPE_MAX_IN_FLIGHT` requests to wait for permits. Once that queue fills, new contenders receive `503` immediately, which bounds the number of servlet workers occupied by swipe requests. Keep the in-flight cap below the Hikari maximum so other routes have database capacity. T09's pair-lock adapter keeps its own finite PostgreSQL lock timeout and maps it to `503`.

## Responses and metrics

When capacity is unavailable before the wait expires, the API returns HTTP `503`, error code `SWIPE_ADMISSION_REJECTED`, and a `Retry-After` header. The existing pair-lock timeout remains a separate 503 error. Rejections increment `heartlink.events` with fixed `event=swipe_admission_rejected` and `outcome=failure` tags; admitted requests use `swipe_admission_admitted` / `success`. The gauge `heartlink.swipe.admission.in_flight` reports current admitted requests without user or request labels.

## Benchmark procedure

Use `benchmark/swipe-admission.env.example` as the starting configuration. Against the disposable PostgreSQL test database, run concurrent authenticated swipe requests while sending recommendation reads in parallel. Record throughput, p50/p95 latency, 503 count, the in-flight gauge, and Hikari active connections. Increase or decrease `HEARTLINK_SWIPE_MAX_IN_FLIGHT` and `HEARTLINK_SWIPE_ADMISSION_TIMEOUT` between runs; do not change the connection-pool size as part of this task. A benchmark result is valid only when the final in-flight gauge returns to zero and the read route continues to return responses under write saturation.
