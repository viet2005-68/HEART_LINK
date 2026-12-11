# Test workflow

Unit tests do not require PostgreSQL:

```powershell
.\mvnw.cmd -B test
```

Integration tests use only the disposable PostgreSQL service on `127.0.0.1:55432`.
Start it and run the required full gate with:

```powershell
docker compose -f docker-compose.test.yml up -d --wait
.\mvnw.cmd -B verify
```

`verify` runs unit tests and every `*IT` integration-test class. If the test database
is unavailable, integration tests fail the build instead of being skipped. The test
Spring profile pins application integration tests to `heartlink_test`; do not point
it to a development or shared database.

Reports are written to `target/surefire-reports` for unit tests and
`target/failsafe-reports` for integration tests. Stop the disposable database with:

```powershell
docker compose -f docker-compose.test.yml down
```

## T31 staging candidate

From a fresh checkout, run the Java 21 test gate against the test database above. From `heartlink/`, build the candidate and run the staging smoke test with Docker Compose and Python 3.9 or later.

```powershell
$revision = git rev-parse HEAD
docker build --pull --build-arg "IMAGE_REVISION=$revision" --tag "heartlink:$revision" .
python scripts/staging_smoke.py --image "heartlink:$revision" --output target/t31-staging
```

The Dockerfile builds the JAR from source in a pinned Maven stage. The runtime stage uses Java 21 as a non-root user. Staging uses a randomly named Compose project, a fresh PostgreSQL volume, file-mounted credentials and a dynamically assigned loopback API port. PostgreSQL and Actuator have no host port. The smoke command cleans up its own project and volume.

The smoke checks missing JWT startup failure, readiness after Flyway and schema validation, and register/login/recommendation/match/chat over HTTP. It stops its PostgreSQL instance to verify readiness returns `503`, restarts it to verify `200`, and checks startup fails while a required index is renamed. The index is restored before the final readiness check. Readiness checks database availability during runtime. Schema drift is validated at startup.

`target/t31-staging/smoke.json` records the source revision, local image content ID, platform, HTTP checks and staging results without credential values. The `Heartlink staging candidate` workflow runs the same image smoke after the test gate on manual dispatch or a `v*` tag. It stores the smoke report and exports the verified image with an archive SHA-256. The image stays in the job artifacts. An image loaded from that archive can be compared with the `image_id` in `smoke.json`.

## Internal observability

Actuator health and metrics run on the separate management listener, defaulting to
`127.0.0.1:9091`. Only `health` and `metrics` are exposed, and health details are
hidden. Override `MANAGEMENT_SERVER_PORT` and `MANAGEMENT_SERVER_ADDRESS` only for
an internal monitoring network; the Docker Compose app does not publish this port.

Useful endpoints from the application host are `/actuator/health`,
`/actuator/metrics/http.server.requests`, and
`/actuator/metrics/hikaricp.connections.active` on the management listener.
Requests receive an `X-Request-ID` response header. Supplied IDs must be UUIDs;
other values are replaced before being added to the log context. Request IDs are
not metric dimensions. Custom metrics use `MetricPort` with closed event/outcome
enums, while `EventPublisherPort` is the application event boundary.
