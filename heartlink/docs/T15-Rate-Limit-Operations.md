# T15 Rate Limit Operations

Rate limiting is enabled by default and uses an in-memory token bucket in each application process. It is not a shared quota across multiple instances.

## Defaults

| Scope | Burst capacity | Refill |
| --- | ---: | ---: |
| Auth route per client IP and route | 5 requests | 5 per minute |
| Authenticated user per route | 60 requests | 60 per minute |

The state registry holds at most 10,000 keys by default. Entries idle for 15 minutes expire, and cleanup runs every minute. Configure these values with `HEARTLINK_RATE_LIMIT_MAX_ENTRIES`, `HEARTLINK_RATE_LIMIT_IDLE_TTL`, and `HEARTLINK_RATE_LIMIT_CLEANUP_INTERVAL`.

Quota settings can be changed with `HEARTLINK_RATE_LIMIT_USER_CAPACITY`, `HEARTLINK_RATE_LIMIT_USER_REFILL_TOKENS`, `HEARTLINK_RATE_LIMIT_USER_REFILL_PERIOD`, `HEARTLINK_RATE_LIMIT_AUTH_CAPACITY`, `HEARTLINK_RATE_LIMIT_AUTH_REFILL_TOKENS`, and `HEARTLINK_RATE_LIMIT_AUTH_REFILL_PERIOD`. Set `HEARTLINK_RATE_LIMIT_ENABLED=false` to disable the limiter in a controlled environment.

## Client IP and trusted proxies

Forwarded client addresses are only used when the direct peer is in the configured trusted proxy CIDRs. Set `HEARTLINK_TRUSTED_PROXY_CIDRS` to a comma-separated list, for example `10.0.0.0/8,192.168.1.10/32`. Leave it empty when the application is reached directly. Do not trust arbitrary `X-Forwarded-For` values from untrusted peers.

## Rejected requests and metrics

A rejected request returns HTTP `429`, a JSON `RATE_LIMITED` error, and a `Retry-After` header in seconds. The OpenAPI description advertises this response for `/api/v1/` operations.

Rejections increment the fixed `heartlink.events` event/outcome metric (`rate_limit_rejected` / `failure`). User IDs, IP addresses, tokens, and request content are not metric labels. The counters describe this process only.
