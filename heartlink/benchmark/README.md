# Heartlink benchmark baseline

## T25 final paired local run

`paired_final_benchmark.py` runs two prebuilt application jars sequentially against
separate generated `heartlink_t25_*` databases on a dedicated PostgreSQL instance.
It resets only databases it creates. Requirements: Java 21, Python with `psutil`,
and PostgreSQL `psql`. Install `psutil` if needed with `python -m pip install psutil`.

Build the baseline from the pinned `6703b4fe7c33d319a0eb9154033e9719d3e48974`
archive and Phase 2 from `72e0eddf2dff25fb04bb4fa8c469a5214f6a995e`. Use
`mvn -B -DskipTests package` in each checkout. Run `mvn -B verify` separately
before measurement; concurrent testing invalidates the performance comparison.

From `heartlink/` (adapt executable paths on Windows):

```powershell
# For a fresh disposable local PostgreSQL cluster (initialization only once):
& 'C:\Program Files\PostgreSQL\17\bin\initdb.exe' -D target/t25-postgres-data `
  -U postgres -A trust --encoding=UTF8 --locale=C
& 'C:\Program Files\PostgreSQL\17\bin\pg_ctl.exe' -D target/t25-postgres-data `
  -l target/t25-postgres.log -o '-h 127.0.0.1 -p 55432 -c max_connections=300' -w start
& 'C:\Program Files\PostgreSQL\17\bin\createdb.exe' -h 127.0.0.1 -p 55432 -U postgres heartlink_test
mvn -B verify

python benchmark/paired_final_benchmark.py `
  --baseline-jar target/t25-phase1/heartlink/target/heartlink-0.0.1-SNAPSHOT.jar `
  --phase2-jar target/heartlink-0.0.1-SNAPSHOT.jar `
  --baseline-ref 6703b4fe7c33d319a0eb9154033e9719d3e48974 `
  --phase2-ref 72e0eddf2dff25fb04bb4fa8c469a5214f6a995e `
  --psql 'C:\Program Files\PostgreSQL\17\bin\psql.exe' `
  --duration 30 --warmup 5 --repeats 3 --output target/t25-final-v2

python benchmark/package_t25_evidence.py target/t25-final-v2 benchmark/results/t25-final `
  --verification-log target/t25-verify-final.log
```

The output path must not already exist. Password authentication uses the caller's
`PGPASSWORD`/`.pgpass`; the disposable local cluster used for the recorded run
allows loopback trust. The application uses only a disposable fixture JWT secret.

The workload uses 200,000 users; 1,000 reciprocal pairs plus duplicate requests;
cold recommendation with 20,000 historical swipes; Phase 2 cursor resumption;
uniform/hot swipe; read-only/mixed chat; and 20 chat consumers polling every 2s
versus 20 SSE connections. Ten messages per run measure POST-start-to-observation
latency. SSE teardown waiting is excluded from the observation interval.

Rate limiting is disabled for both versions as an explicit throughput ablation.
Phase 2 admission remains enabled (8), Hikari pool is 10, heap is 128/512 MB.
This does not benchmark production quotas. The client is closed-loop and shares
the Windows host with application and DB. CPU/RSS counters cover the Java app,
not PostgreSQL or the load generator. Database reset/ANALYZE does not flush caches;
"cold" means API without cursor, not a cold OS/DB cache. SQL plans are equivalent
hand-written SQL, not intercepted Hibernate SQL. Phase 1 has no cursor-resume API.

Each timed route has >=5s warm-up and >=30s measurement in the final run; shorter
arguments are labelled `pilot_only`. Idle chat is a separate approximately 6s
functional/idle-request experiment, not a 30s throughput experiment. Successful
RPS excludes 409/429/503. Raw records retain status and response class.

`package_t25_evidence.py` verifies source hashes, reconciles every summary with
raw request counts/status/p95, requires all six correctness/chat proofs, then
compresses raw requests and emits a portable SHA-256 manifest. It does not turn
failed or incomplete measurements into a successful result. Run parameters and
environment limitations are preserved in `env.json`.

If Phase 2 is interrupted after all three Phase 1 repetitions complete, rerun
with the same arguments plus `--reuse-phase1 <previous-output>` and a fresh
`--output <new-output>` directory. Reuse validates jar hashes, runtime/database
settings, dataset size, case coverage and baseline window durations. It retains
the baseline provenance instead of mixing incomplete Phase 2 cases. Interruptions
which stretch a measurement window beyond its allowed duration fail explicitly.
Any transport errors are retained and audited; collecting a complete dataset
does not declare the performance gates passed. For the recorded run, the source
baseline is `target/t25-final-v2` and final output is `target/t25-final-complete`.

This directory contains the reproducible workload used by Phase 2 tasks T01 and T02.
The benchmark is intended to compare Phase 1 and Phase 2 on the same source
revision, runtime settings, dataset shape, random trace, and response classes.

## Reproducibility contract

Before running the notebook, record these values in the generated `env.json`:

- source repository, branch, and pinned commit (`REF`);
- Java, PostgreSQL, operating system, CPU and memory;
- JVM options, PostgreSQL options, application port and database port;
- dataset size, benchmark duration, warm-up duration, and random seed;
- scenario-specific concurrency and data-shape settings.

The notebook must use a pinned commit when `REF` is provided. A moving branch
may be used only for an exploratory run and must be labelled as such in the
results. Quick mode is a pipeline smoke test; its numbers must not be used as
performance evidence.

## T02 baseline evidence contract

The reportable baseline must run the pinned notebook with `HL_QUICK` unset. The
focused evidence set is:

- S1 recommendation latency against swipe-history size, including `EXPLAIN
  (ANALYZE, BUFFERS)` output;
- S4 uniform versus Zipf hot-profile contention;
- S7e polling load, plus the existing S3 correctness smoke checks.

Every request record must retain its HTTP status and one response class:
`created_201`, `conflict_409`, `rate_limited_429`, `unavailable_503`,
`other_2xx`, `other_4xx`, `other_5xx`, `timeout_or_exception`, or `other`.
The result directory must contain raw request files, `summary.csv`,
`status_counts.csv`, `explain_recommendations.json`, `env.json`,
`evidence_manifest.json`, and `baseline_report.md`.

The notebook validates that each summary row is backed by the matching raw
request rows. Set `HL_REPLAY_CASE` to a scenario name (for example
`S4_zipf`) to rerun one deterministic case and write a separate replay raw
file. A replay is evidence only when it uses the same pinned revision,
configuration, seed, and dataset reset contract.

The report must state whether it is a Kaggle or local run and must not compare
local CPU/RAM numbers as if they were Kaggle measurements. Missing application
metrics are labelled as external process measurements rather than inferred
from latency alone.

## Dataset isolation

Each scenario owns a separate ID range or creates a fresh database state before
it runs. A reset must affect only the benchmark database. Scenario setup must be
safe to repeat, and a failed scenario must not silently become input data for a
later scenario.

## Trace and result rules

- Random choices are derived from the configured seed and scenario name.
- Store the effective configuration and source revision beside every result.
- Keep raw request records, SQL plans, and summary tables together.
- Report HTTP 201, 409, 429, 503, timeout, and 5xx separately.
- Do not count rejected requests as successful throughput.
- Label local runs separately from Kaggle runs; do not compare them as the same
  machine.

## Suggested commands

Run the notebook sequentially. Set `HL_QUICK=1` only to verify the pipeline:

```bash
HL_QUICK=1 jupyter nbconvert --to notebook --execute benchmark/heartlink_kaggle_bench.ipynb \
  --output /tmp/heartlink-benchmark-smoke.ipynb
```

For a reportable run, leave `HL_QUICK` unset, set `HL_REF` to the commit being
measured, and preserve the generated results directory and `env.json`.

To verify one deterministic replay after the full run, set for example
`HL_REF=<commit> HL_REPLAY_CASE=S4_zipf` and preserve the generated
`raw_S4_zipf_*_replay.csv.gz` plus `replay_summary.csv`.

## T12 cursor-resume client (`recommendation_resume_client.py`)

`benchmark/recommendation_resume_client.py` demonstrates session resumption for
`GET /api/v1/recommendations?limit=<L>&cursor=<token>` while keeping unswiped
`pending` IDs alongside `next_cursor` (never using `MAX(target_id)` as a
checkpoint) and reporting `cold_start` latency separately from `resume` latency:

```bash
python benchmark/recommendation_resume_client.py --self-test
```

## T19 cold vs. resume query-plan matrix (`recommendation_query_plan_matrix.py`)

`benchmark/recommendation_query_plan_matrix.py` builds an isolated 30,000-user
snapshot from Flyway `V1` + `V2` migrations and collects repeated `EXPLAIN
(ANALYZE, BUFFERS, FORMAT JSON)` plans across `cold`, `resume`, and
`resume_deep_sparse` modes, `H in {0, 1000, 5000, 20000}`, and `{contiguous,
sparse}` swipe histories for five candidate SQL formulations while asserting
100% ordered `(id, name, bio)` result-set parity:

```bash
docker compose -f docker-compose.test.yml up -d --wait
python benchmark/recommendation_query_plan_matrix.py --save-committed-artifacts
```

Raw per-repetition measurements and full JSON plans are written to
`target/t19-query-plan-matrix/`, while the reproducible summary matrix and
highlighted plans are stored in `benchmark/plans/`.

## T20 match `OFFSET`/`COUNT` plan audit (`match_and_read_tuning_audit.py`)

`benchmark/match_and_read_tuning_audit.py` builds an isolated 15,000-user /
26,000-match snapshot from Flyway `V1`..`V3` migrations and measures repeated
`EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)` plans across `M in {0, 20, 200, 2000}`
active matches per user and `OFFSET in {0, 100, 500, 1000, 1980}` while
verifying 100% `COUNT` and ordered `(created_at DESC, id DESC)` page parity
between:

- `M0_phase1_or_join_fetch` (legacy Phase 1 `OR` + `JOIN FETCH userA, userB`);
- `M1_t20_disjoint_late_proj` (integrated T20 disjoint `UNION ALL` + late
  partner projection + two Index-Only `COUNT(*)` subqueries);
- `M2_backlog_covering_index` (index-backlog probe `(user_x_id, status,
  created_at DESC, id DESC) INCLUDE (partner_id)`).

```bash
docker compose -f docker-compose.test.yml up -d --wait
python benchmark/match_and_read_tuning_audit.py --save-committed-artifacts
```

Raw JSON outputs are written to `target/t20-match-audit/`, and committed summary
and highlighted plans are written to `benchmark/plans/t20_match_audit_summary.csv`
and `benchmark/plans/t20_match_audit_highlights.json`.
