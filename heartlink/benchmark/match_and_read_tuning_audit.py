#!/usr/bin/env python3
"""
Heartlink T20 — Match List OFFSET/COUNT Plan Audit & Before/After Read-Query Comparison.

Measures EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) and verifies 100% result-set parity on a
deterministic 15,000-user / 26,000-match PostgreSQL 16 snapshot across:
  - Active match counts per user M in {0, 20, 200, 2000} (mixed user_a / user_b + CANCELLED rows)
  - Pagination depths OFFSET in {0, 100, 500, 1000, 1980} with LIMIT 20
  - Variants compared:
      * M0_phase1_or_join_fetch     (Before: OR filter + JOIN FETCH userA, userB + OR COUNT)
      * M1_t20_disjoint_late_proj   (Integrated in T20: disjoint UNION ALL + late partner projection + 2x Index-Only COUNT)
      * M2_backlog_covering_index   (Index-backlog candidate: (user_x_id, status, created_at DESC, id DESC) INCLUDE (partner_id))
"""

from __future__ import annotations

import argparse
import csv
import json
import statistics
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

from recommendation_query_plan_matrix import PgRunner


TOTAL_USERS = 15000
PAGE_LIMIT = 20


M0_LIST_SQL = """
SELECT m.id, m.status, m.created_at,
       CASE WHEN m.user_a_id = {uid} THEN ub.id ELSE ua.id END AS partner_id,
       CASE WHEN m.user_a_id = {uid} THEN ub.name ELSE ua.name END AS partner_name,
       CASE WHEN m.user_a_id = {uid} THEN ub.bio ELSE ua.bio END AS partner_bio,
       ua.email AS ua_email, ua.password_hash AS ua_hash,
       ub.email AS ub_email, ub.password_hash AS ub_hash
FROM matches m
JOIN users ua ON ua.id = m.user_a_id
JOIN users ub ON ub.id = m.user_b_id
WHERE (m.user_a_id = {uid} OR m.user_b_id = {uid})
  AND m.status = 'ACTIVE'
ORDER BY m.created_at DESC, m.id DESC
LIMIT {limit} OFFSET {offset}
"""

M0_COUNT_SQL = """
SELECT count(m.id) AS total
FROM matches m
WHERE (m.user_a_id = {uid} OR m.user_b_id = {uid})
  AND m.status = 'ACTIVE'
"""

M1_LIST_SQL = """
WITH page_matches AS (
    SELECT id, partner_id, status, created_at
    FROM (
        SELECT m.id, m.user_b_id AS partner_id, m.status, m.created_at
        FROM matches m
        WHERE m.user_a_id = {uid} AND m.status = 'ACTIVE'
        UNION ALL
        SELECT m.id, m.user_a_id AS partner_id, m.status, m.created_at
        FROM matches m
        WHERE m.user_b_id = {uid} AND m.status = 'ACTIVE'
    ) active_union
    ORDER BY created_at DESC, id DESC
    LIMIT {limit} OFFSET {offset}
)
SELECT pm.id, pm.status, pm.created_at,
       p.id AS partner_id, p.name AS partner_name, p.bio AS partner_bio
FROM page_matches pm
JOIN users p ON p.id = pm.partner_id
ORDER BY pm.created_at DESC, pm.id DESC
"""

M1_COUNT_SQL = """
SELECT (SELECT count(*) FROM matches WHERE user_a_id = {uid} AND status = 'ACTIVE')
     + (SELECT count(*) FROM matches WHERE user_b_id = {uid} AND status = 'ACTIVE') AS total
"""

M2_BOUNDED_UNION_LIST_SQL = """
WITH page_matches AS (
    SELECT id, partner_id, status, created_at
    FROM (
        (SELECT m.id, m.user_b_id AS partner_id, m.status, m.created_at
         FROM matches m
         WHERE m.user_a_id = {uid} AND m.status = 'ACTIVE'
         ORDER BY m.created_at DESC, m.id DESC
         LIMIT {branch_bound})
        UNION ALL
        (SELECT m.id, m.user_a_id AS partner_id, m.status, m.created_at
         FROM matches m
         WHERE m.user_b_id = {uid} AND m.status = 'ACTIVE'
         ORDER BY m.created_at DESC, m.id DESC
         LIMIT {branch_bound})
    ) active_union
    ORDER BY created_at DESC, id DESC
    LIMIT {limit} OFFSET {offset}
)
SELECT pm.id, pm.status, pm.created_at,
       p.id AS partner_id, p.name AS partner_name, p.bio AS partner_bio
FROM page_matches pm
JOIN users p ON p.id = pm.partner_id
ORDER BY pm.created_at DESC, pm.id DESC
"""


def setup_match_snapshot(pg: PgRunner, dbname: str, repo_heartlink_dir: Path) -> None:
    pg.exec_script(
        "postgres",
        f"SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '{dbname}' AND pid <> pg_backend_pid();",
    )
    pg.exec_script("postgres", f"DROP DATABASE IF EXISTS {dbname};")
    pg.exec_script("postgres", f"CREATE DATABASE {dbname};")

    for mig in (
        "V1__baseline_schema.sql",
        "V2__audit_and_add_pair_self_checks.sql",
        "V3__create_swipe_idempotency_keys.sql",
    ):
        pg.exec_script(dbname, (repo_heartlink_dir / "src/main/resources/db/migration" / mig).read_text(encoding="utf-8"))

    # Probe users:
    #   uid 100:  M = 0 active matches
    #   uid 200:  M = 20 active matches   (10 as user_a, 10 as user_b) + 5 CANCELLED
    #   uid 3000: M = 200 active matches  (100 as user_a, 100 as user_b) + 50 CANCELLED
    #   uid 7500: M = 2000 active matches (1000 as user_a, 1000 as user_b) + 500 CANCELLED
    populate_sql = f"""
    INSERT INTO users (id, email, password_hash, name, bio, created_at)
    OVERRIDING SYSTEM VALUE
    SELECT g,
           'u' || g || '@t20.heartlink.local',
           '$2a$10$DuSMEmXqBUBN2MaSDuCix.pqSO30r5FflH..jSf2yTzCgygxHwqva',
           'User ' || g,
           CASE WHEN g % 8 = 0 THEN NULL
                ELSE 'Profile bio for user #' || g || ' with realistic byte length for match list audit'
           END,
           TIMESTAMPTZ '2026-01-01 00:00:00+00' + (g || ' seconds')::interval
      FROM generate_series(1, {TOTAL_USERS}) AS g;
    SELECT setval(pg_get_serial_sequence('users', 'id'), {TOTAL_USERS}, true);

    -- uid 200: M = 20 ACTIVE + 5 CANCELLED
    INSERT INTO matches (user_a_id, user_b_id, status, created_at)
    SELECT 20 + g, 200, 'ACTIVE', TIMESTAMPTZ '2026-02-01 00:00:00+00' + ((g / 2) || ' minutes')::interval
      FROM generate_series(1, 10) AS g
    UNION ALL
    SELECT 200, 200 + g, 'ACTIVE', TIMESTAMPTZ '2026-02-01 00:00:00+00' + ((g / 2) || ' minutes')::interval
      FROM generate_series(1, 10) AS g
    UNION ALL
    SELECT 30 + g, 200, 'CANCELLED', TIMESTAMPTZ '2026-02-02 00:00:00+00'
      FROM generate_series(1, 5) AS g;

    -- uid 3000: M = 200 ACTIVE + 50 CANCELLED
    INSERT INTO matches (user_a_id, user_b_id, status, created_at)
    SELECT 300 + g, 3000, 'ACTIVE', TIMESTAMPTZ '2026-03-01 00:00:00+00' + ((g / 3) || ' minutes')::interval
      FROM generate_series(1, 100) AS g
    UNION ALL
    SELECT 3000, 3000 + g, 'ACTIVE', TIMESTAMPTZ '2026-03-01 00:00:00+00' + ((g / 3) || ' minutes')::interval
      FROM generate_series(1, 100) AS g
    UNION ALL
    SELECT 400 + g, 3000, 'CANCELLED', TIMESTAMPTZ '2026-03-05 00:00:00+00'
      FROM generate_series(1, 50) AS g;

    -- uid 7500: M = 2000 ACTIVE + 500 CANCELLED
    INSERT INTO matches (user_a_id, user_b_id, status, created_at)
    SELECT 500 + g, 7500, 'ACTIVE', TIMESTAMPTZ '2026-04-01 00:00:00+00' + ((g / 4) || ' minutes')::interval
      FROM generate_series(1, 1000) AS g
    UNION ALL
    SELECT 7500, 7500 + g, 'ACTIVE', TIMESTAMPTZ '2026-04-01 00:00:00+00' + ((g / 4) || ' minutes')::interval
      FROM generate_series(1, 1000) AS g
    UNION ALL
    SELECT 1500 + g, 7500, 'CANCELLED', TIMESTAMPTZ '2026-04-10 00:00:00+00'
      FROM generate_series(1, 500) AS g;

    -- Disjoint background active matches (~23,600 rows in 9000..14904) so table statistics are realistic
    INSERT INTO matches (user_a_id, user_b_id, status, created_at)
    SELECT g, g + d, 'ACTIVE', TIMESTAMPTZ '2026-01-15 00:00:00+00' + ((g + d) || ' seconds')::interval
      FROM generate_series(9000, 14900) AS g
      CROSS JOIN generate_series(1, 4) AS d;
    """
    pg.exec_script(dbname, populate_sql)
    pg.exec_script(dbname, "VACUUM ANALYZE users;")
    pg.exec_script(dbname, "VACUUM ANALYZE matches;")


def extract_metrics(explain_item: Dict[str, Any]) -> Dict[str, Any]:
    root = explain_item["Plan"]
    operators: List[str] = []
    seq_scan_users = False
    heap_fetches = 0

    def walk(node: Dict[str, Any]) -> None:
        nonlocal seq_scan_users, heap_fetches
        nt = node.get("Node Type", "")
        rel = node.get("Relation Name") or ""
        idx = node.get("Index Name") or ""
        if nt == "Seq Scan" and rel == "users":
            seq_scan_users = True
        heap_fetches += int(node.get("Heap Fetches", 0))
        label = f"{nt}[{idx}]" if idx else (f"{nt}({rel})" if rel else nt)
        operators.append(label)
        for child in node.get("Plans", []):
            walk(child)

    walk(root)
    hit = int(root.get("Shared Hit Blocks", 0))
    read = int(root.get("Shared Read Blocks", 0))
    return {
        "execution_ms": float(explain_item["Execution Time"]),
        "planning_ms": float(explain_item["Planning Time"]),
        "total_blocks": hit + read,
        "shared_hit_blocks": hit,
        "shared_read_blocks": read,
        "heap_fetches": heap_fetches,
        "seq_scan_users": seq_scan_users,
        "plan_signature": " -> ".join(operators),
    }


def normalize_match_rows(rows: Sequence[Dict[str, Any]]) -> List[Tuple[int, str, str, int, str, Optional[str]]]:
    return [
        (
            int(r["id"]),
            str(r["status"]),
            str(r["created_at"]),
            int(r["partner_id"]),
            str(r["partner_name"]),
            r.get("partner_bio"),
        )
        for r in rows
    ]


def measure_sql(pg: PgRunner, dbname: str, sql: str, reps: int) -> Tuple[Dict[str, Any], Dict[str, Any]]:
    explain_sql = f"EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) {sql}"
    pg.query_json_scalar(dbname, explain_sql)  # warm-up
    execs: List[float] = []
    plans_ms: List[float] = []
    blocks: List[int] = []
    heaps: List[int] = []
    samples: List[Tuple[float, Dict[str, Any], Dict[str, Any]]] = []

    for _ in range(reps):
        raw = pg.query_json_scalar(dbname, explain_sql)[0]
        m = extract_metrics(raw)
        execs.append(m["execution_ms"])
        plans_ms.append(m["planning_ms"])
        blocks.append(m["total_blocks"])
        heaps.append(m["heap_fetches"])
        samples.append((m["execution_ms"], m, raw))

    samples.sort(key=lambda x: x[0])
    med_m, med_raw = samples[len(samples) // 2][1], samples[len(samples) // 2][2]
    return (
        {
            "median_exec_ms": round(statistics.median(execs), 3),
            "median_plan_ms": round(statistics.median(plans_ms), 3),
            "median_total_blocks": int(statistics.median(blocks)),
            "median_heap_fetches": int(statistics.median(heaps)),
            "seq_scan_users": med_m["seq_scan_users"],
            "plan_signature": med_m["plan_signature"],
        },
        med_raw,
    )


def run_audit(pg: PgRunner, dbname: str, reps: int, committed_dir: Optional[Path], raw_dir: Path) -> List[Dict[str, Any]]:
    pg_version = pg.query_rows_as_json(dbname, "SELECT current_setting('server_version') AS v")[0]["v"]
    pg.exec_script(dbname, "SELECT count(*) FROM users; SELECT count(*) FROM matches;")

    cases = [
        {"active_matches": 0, "uid": 100, "offsets": [0]},
        {"active_matches": 20, "uid": 200, "offsets": [0, 20]},
        {"active_matches": 200, "uid": 3000, "offsets": [0, 100, 180]},
        {"active_matches": 2000, "uid": 7500, "offsets": [0, 100, 500, 1000, 1980]},
    ]

    summary_rows: List[Dict[str, Any]] = []
    highlights: List[Dict[str, Any]] = []

    # Phase A: Measure M0 (Before) vs M1 (Integrated T20) on canonical V1..V3 schema
    baseline_expected: Dict[Tuple[int, int], List[Tuple[Any, ...]]] = {}
    for c in cases:
        uid = c["uid"]
        m_expected = c["active_matches"]

        c0 = int(pg.query_rows_as_json(dbname, M0_COUNT_SQL.format(uid=uid))[0]["total"])
        c1 = int(pg.query_rows_as_json(dbname, M1_COUNT_SQL.format(uid=uid))[0]["total"])
        assert c0 == m_expected and c1 == m_expected, f"Count mismatch for uid={uid}: c0={c0}, c1={c1}, exp={m_expected}"

        for variant_id, count_sql in (("M0_phase1_or_join_fetch", M0_COUNT_SQL), ("M1_t20_disjoint_late_proj", M1_COUNT_SQL)):
            m_stats, raw_plan = measure_sql(pg, dbname, count_sql.format(uid=uid), reps)
            row = {
                "query_kind": "COUNT",
                "active_matches": m_expected,
                "uid": uid,
                "offset": "",
                "variant": variant_id,
                "exact_match": True,
                "returned_rows": 1,
                **m_stats,
            }
            summary_rows.append(row)
            if m_expected in (0, 2000):
                highlights.append({**row, "explain": raw_plan})

        for offset in c["offsets"]:
            r0 = normalize_match_rows(pg.query_rows_as_json(dbname, M0_LIST_SQL.format(uid=uid, limit=PAGE_LIMIT, offset=offset)))
            r1 = normalize_match_rows(pg.query_rows_as_json(dbname, M1_LIST_SQL.format(uid=uid, limit=PAGE_LIMIT, offset=offset)))
            assert r0 == r1, f"List parity failed for uid={uid}, offset={offset}"
            baseline_expected[(uid, offset)] = r0

            m0_stats, raw0 = measure_sql(pg, dbname, M0_LIST_SQL.format(uid=uid, limit=PAGE_LIMIT, offset=offset), reps)
            summary_rows.append(
                {
                    "query_kind": "LIST",
                    "active_matches": m_expected,
                    "uid": uid,
                    "offset": offset,
                    "variant": "M0_phase1_or_join_fetch",
                    "exact_match": True,
                    "returned_rows": len(r0),
                    **m0_stats,
                }
            )
            if m_expected == 2000 and offset in (0, 1000):
                highlights.append({**summary_rows[-1], "explain": raw0})

            if m_expected == 0 or offset >= m_expected:
                # M1 in MatchService short-circuits the page query completely when total == 0 or offset >= total!
                summary_rows.append(
                    {
                        "query_kind": "LIST",
                        "active_matches": m_expected,
                        "uid": uid,
                        "offset": offset,
                        "variant": "M1_t20_disjoint_late_proj",
                        "exact_match": True,
                        "returned_rows": 0,
                        "median_exec_ms": 0.0,
                        "median_plan_ms": 0.0,
                        "median_total_blocks": 0,
                        "median_heap_fetches": 0,
                        "seq_scan_users": False,
                        "plan_signature": "SHORT_CIRCUITED_BY_COUNT (total == 0 or offset >= total)",
                    }
                )
            else:
                m1_stats, raw1 = measure_sql(pg, dbname, M1_LIST_SQL.format(uid=uid, limit=PAGE_LIMIT, offset=offset), reps)
                summary_rows.append(
                    {
                        "query_kind": "LIST",
                        "active_matches": m_expected,
                        "uid": uid,
                        "offset": offset,
                        "variant": "M1_t20_disjoint_late_proj",
                        "exact_match": True,
                        "returned_rows": len(r1),
                        **m1_stats,
                    }
                )
                if m_expected == 2000 and offset in (0, 1000):
                    highlights.append({**summary_rows[-1], "explain": raw1})

    # Phase B: Evaluate M2 covering sort-order index candidate on the temporary audit DB to quantify Index Backlog gain vs residual OFFSET cost
    pg.exec_script(
        dbname,
        """
        CREATE INDEX idx_backlog_matches_a_order ON matches (user_a_id, status, created_at DESC, id DESC) INCLUDE (user_b_id);
        CREATE INDEX idx_backlog_matches_b_order ON matches (user_b_id, status, created_at DESC, id DESC) INCLUDE (user_a_id);
        ANALYZE matches;
        """,
    )
    for offset in (0, 100, 500, 1000, 1980):
        bound = offset + PAGE_LIMIT
        sql2 = M2_BOUNDED_UNION_LIST_SQL.format(uid=7500, limit=PAGE_LIMIT, offset=offset, branch_bound=bound)
        r2 = normalize_match_rows(pg.query_rows_as_json(dbname, sql2))
        assert r2 == baseline_expected[(7500, offset)], f"M2 parity failed at offset={offset}"
        m2_stats, raw2 = measure_sql(pg, dbname, sql2, reps)
        summary_rows.append(
            {
                "query_kind": "LIST_INDEX_BACKLOG_PROBE",
                "active_matches": 2000,
                "uid": 7500,
                "offset": offset,
                "variant": "M2_backlog_covering_index",
                "exact_match": True,
                "returned_rows": len(r2),
                **m2_stats,
            }
        )
        if offset in (0, 1000):
            highlights.append({**summary_rows[-1], "explain": raw2})

    raw_dir.mkdir(parents=True, exist_ok=True)
    _write_csv(raw_dir / "t20_match_audit_summary.csv", summary_rows)
    (raw_dir / "t20_match_audit_highlights.json").write_text(
        json.dumps({"postgresql_version": pg_version, "highlights": highlights}, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )

    if committed_dir is not None:
        committed_dir.mkdir(parents=True, exist_ok=True)
        _write_csv(committed_dir / "t20_match_audit_summary.csv", summary_rows)
        (committed_dir / "t20_match_audit_highlights.json").write_text(
            json.dumps(
                {
                    "platform_kind": "local_docker_probe",
                    "postgresql_version": pg_version,
                    "dataset_users": TOTAL_USERS,
                    "page_limit": PAGE_LIMIT,
                    "repetitions": reps,
                    "highlights": highlights,
                },
                indent=2,
                ensure_ascii=False,
            )
            + "\n",
            encoding="utf-8",
        )
    return summary_rows


def _write_csv(path: Path, rows: Sequence[Dict[str, Any]]) -> None:
    if not rows:
        return
    with path.open("w", newline="", encoding="utf-8") as fh:
        writer = csv.DictWriter(fh, fieldnames=list(rows[0].keys()))
        writer.writeheader()
        writer.writerows(rows)


def main() -> int:
    parser = argparse.ArgumentParser(description="Heartlink T20 Match List OFFSET/COUNT Audit Runner")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=55432)
    parser.add_argument("--user", default="postgres")
    parser.add_argument("--password", default="test")
    parser.add_argument("--dbname", default="heartlink_t20_audit")
    parser.add_argument("--docker-container", default=None)
    parser.add_argument("--reps", type=int, default=5)
    parser.add_argument("--raw-dir", type=Path, default=Path("target/t20-match-audit"))
    parser.add_argument("--save-committed-artifacts", action="store_true")
    args = parser.parse_args()

    repo_heartlink_dir = Path(__file__).resolve().parent.parent
    pg = PgRunner(args.host, args.port, args.user, args.password, args.docker_container)
    try:
        setup_match_snapshot(pg, args.dbname, repo_heartlink_dir)
        committed_dir = (repo_heartlink_dir / "benchmark/plans") if args.save_committed_artifacts else None
        rows = run_audit(pg, args.dbname, args.reps, committed_dir, args.raw_dir)
        print(json.dumps({"status": "OK", "rows_measured": len(rows), "driver": pg.driver_name}, indent=2))
        return 0
    finally:
        try:
            pg.exec_script(
                "postgres",
                f"SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '{args.dbname}' AND pid <> pg_backend_pid();",
            )
            pg.exec_script("postgres", f"DROP DATABASE IF EXISTS {args.dbname};")
        except Exception:
            pass


if __name__ == "__main__":
    sys.exit(main())
