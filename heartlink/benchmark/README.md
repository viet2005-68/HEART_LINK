# Heartlink benchmark baseline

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
