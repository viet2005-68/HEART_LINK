# T25 — Paired final benchmark

- [x] T25: workload runner, three repetitions per version, raw evidence and validation.
- [ ] T26: final performance gate interpretation and conclusions.

## Recorded results (10 December 2026)

The bundle contains **944,810 request records and 54 summary rows**, independently
reconciled with raw counts, HTTP status distributions and p95 calculations.
All six correctness runs met `2000 swipes / 1000 new matches / 2000 notifications / 0 missing pairs`.
All six chat runs observed 10/10 messages without consumer errors.

Median of the three runs (not a single pooled percentile):

| Workload | Phase 1 successful RPS | Phase 2 successful RPS | Phase 1 p95 ms | Phase 2 p95 ms |
|---|---:|---:|---:|---:|
| Recommendation, no cursor, H=20,000 | 308.74 | 374.56 | 30.97 | 24.40 |
| Recommendation resume, H=20,000 | Not supported | 793.94 | Not supported | 17.69 |
| Uniform swipe | 1630.34 | 1081.62 | 7.88 | 10.49 |
| Hot-profile swipe | 423.73 | 1404.43 | 34.12 | 8.25 |
| Mixed chat read | 770.29 | 937.17 | 19.64 | 6.82 |
| Mixed swipe | 449.96 | 551.04 | 26.79 | 10.09 |
| Read-only chat | 632.63 | 865.72 | 23.08 | 17.58 |

Hot-profile throughput increased in this local run, while uniform throughput
decreased. Both observations are retained; this is not evidence that every route
improved. The interrupted schedule and shared-host client limit causal claims.

Per-run p95 POST-start-to-observation delay: Phase 1 **2041.57 / 2008.82 / 2023.64 ms**;
Phase 2 **79.74 / 33.07 / 31.14 ms**. Phase 1 observes polled content; Phase 2 observes
an SSE hint. Phase 2 generates zero idle polls in the experiment but a real client
still performs REST fetch/recovery when needed.

**One transport exception is retained:** Phase 1 run 1, uniform swipe, `URLError`
(`status=0`); no additional unexpected responses occurred. It is excluded from
successful RPS and preserved in `response_audit.json`. Its cause is unconfirmed.
Completing T25 data collection does not mark all T26 performance gates passed.

Portable evidence: [manifest](../benchmark/results/t25-final/evidence_manifest.json),
[summary CSV](../benchmark/results/t25-final/summary.csv),
[status counts](../benchmark/results/t25-final/status_counts.csv),
[compressed raw requests](../benchmark/results/t25-final/raw_requests.json.gz),
[verification](../benchmark/results/t25-final/verification.json),
[transport audit](../benchmark/results/t25-final/response_audit.json).

## Scope

This task supplies reproducible measurements and raw evidence for T26. It adds
no application behavior. Baseline: `6703b4fe7c33d319a0eb9154033e9719d3e48974`;
Phase 2: `72e0eddf2dff25fb04bb4fa8c469a5214f6a995e` (includes T22 and T24).
Both jars were built from those revisions with Java 21.

## Workload and isolation

- Dedicated disposable PostgreSQL 17.4 cluster on loopback port 55432; the
  existing PostgreSQL service at 5432 was left running unchanged.
- Windows 11, 16 logical CPUs, approximately 16 GB RAM; application, database
  and Python client share the machine.
- Java 21.0.8; heap 128–512 MB; Hikari maximum pool 10 in both versions.
- PostgreSQL: `shared_buffers=128MB`, `max_connections=300`, synchronous commit on.
- Each version creates its own uniquely named database with 200,000 users.
- Request seed `20261210`; correctness trace is shuffled deterministically.
- Three repetitions, 5s route warm-up and 30s timed measurement per load case.
- Recommendation: no cursor with H=20,000; Phase 2 additionally measures cursor
  resumption. Cold means no API cursor, not empty OS/PostgreSQL caches.
- Swipe: eight closed-loop clients; uniform targets over 1,000 IDs vs one hot
  target. Targets are offered from the same deterministic per-worker sequence;
  completed request counts differ because this is closed-loop, not fixed RPS.
- Mixed: four chat readers plus four hot swipe clients; read-only uses the same
  four chat readers. Application CPU time and end-of-window RSS are recorded.
- Idle experiment: 20 chat pollers at 2s interval vs 20 SSE connections; ten
  messages sent to one observed recipient. About 6s observation per repetition;
  socket teardown waiting is excluded. It is separate from throughput tests.
- Rate limit is disabled on both versions as an explicit performance ablation;
  Phase 2 admission remains enabled at eight. Production quota behavior is not
  inferred from these results.

Only the generated databases are reset/dropped. No development or production
database is modified. Test runs and final measurements execute sequentially.

## Validation

`mvn -B verify` completed successfully before the final measurements:
**73 unit tests + 61 integration tests, zero failures/errors/skips**.
The original accumulated report directory included old XML files; the counts
above come from the current Maven log rather than summing stale reports.

An initial pilot overlapped with tests and exhausted the cluster's initial
100-connection limit. It was excluded. The cluster was restarted with 300
connections and the entire Maven gate passed before starting final measurements.
The first 50,000-user final attempt exhausted a worker's unique write fixture;
it was also excluded. Both versions were restarted with the same 200,000-user
dataset, allocating 20,000 unique actors per worker.
During Phase 2, a nominal 30s resume case took 3346s after a long scheduling/clock
interruption. The exact OS-level cause was not diagnosed.
All Phase 2 measurements from that interrupted process were excluded. The three
completed Phase 1 repetitions were retained after checking their case coverage
and 30–35s measurement durations. Phase 2 was rerun in a fresh database with the
same jars, dataset and environment. `baseline_provenance.json` preserves original
environment and input hashes; this interrupted schedule increases the host-drift
limitation and is not a randomized crossover experiment.

Each correctness repetition requires 3,000 HTTP requests (2,000 HTTP 201 and
1,000 duplicate HTTP 409), exactly 2,000 swipes, 1,000 new matches and 2,000
notifications, with zero matches missing either notification. Chat requires
all ten messages observed without consumer errors. Recommendation checks reject
self/already-swiped profiles and require ordered disjoint cursor continuation.

`package_t25_evidence.py` verifies SHA-256 source hashes and independently
reconciles counts, status classes and p95 against raw requests before packaging.

## Evidence and reproduction

Commands and prerequisites are in [benchmark README](../benchmark/README.md).
The final portable bundle is placed at `benchmark/results/t25-final/` and retains
compressed raw requests, per-run summary, environment/jar hashes, SQL plans,
resource counters, invariants, chat delays and an evidence hash manifest.
Uncompressed final output remains in `target/t25-final-complete/`. Original
baseline application logs remain in `target/t25-final-v2/`.

The bundle's `comparison.json` contains medians of the three runs; it is
measurement input for T26 rather than a production SLA. `summary.json` preserves
each repetition and its status distribution.

## Limitations and remaining tasks

- PostgreSQL 17 local results cannot be compared as identical to the old Kaggle
  PostgreSQL 16 environment.
- Phase 1 and Phase 2 run sequentially, with no alternating-version randomized
  crossover; host load/thermal drift can still affect results.
- The small payloads, synthetic JWTs and closed-loop Python client exclude
  login/BCrypt cost, WAN latency and production user behavior.
- Recommendation EXPLAIN files use equivalent hand-written SQL, not intercepted
  Hibernate statements. Resume has no corresponding Phase 1 API.
- CPU/RSS counters cover only the application; no whole-system energy/CPU claim.
- Notification counts/missing-pair checks are exercised; this is not an exhaustive
  audit of every orphan/FK or a replacement for rollback and authorization tests.
- Idle push timing covers one recipient and ten messages per run; it does not
  prove 1,000-connection capacity or replace T24 lifecycle/T30 full acceptance.
- Chat timing starts before POST: Phase 1 observes message content on the next
  poll, Phase 2 observes the SSE hint. Fetching content after that hint is not
  included in the delay or request reduction; zero idle polls does not mean zero
  REST requests in a real recovery client.
- Final performance gate interpretation and conclusions remain **T26**. Retention,
  restore, final HTTP/SSE acceptance and release staging remain T27–T32.
