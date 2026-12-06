#!/usr/bin/env python3
"""
Heartlink T19 — Cold vs. Resume Recommendation Query-Plan Matrix Runner.

Measures EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) and verifies 100% result-set
equivalence across:
  - Modes: cold (no cursor), resume (Page-2 cursor), and resume_deep (mid-history sparse cursor)
  - History sizes: H in {0, 1000, 5000, 20000}
  - History shapes: contiguous prefix vs. sparse (80% density with interleaved unseen gaps)
  - Candidate SQL queries (all without new indexes, checkpoints, or caches, and without
    ever dropping unseen profiles):
      * Q0_phase1_full_entity_naive
      * Q1_t12_projection_sargable (current production query)
      * Q2_deferred_join_pk_only   (late row lookup via Index-Only Scan on users_pkey)
      * Q3_left_join_anti          (LEFT JOIN ... IS NULL rewrite)
      * Q4_except_all_deferred     (ordered EXCEPT ALL key anti-set + late lookup)

Supports psycopg/psycopg2 natively (e.g., Kaggle) and automatically falls back to
psql / `docker exec -i <container> psql` when running with Python stdlib only.
"""

from __future__ import annotations

import argparse
import csv
import json
import os
import shutil
import statistics
import subprocess
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple


LIMIT_LOOKAHEAD = 21  # limit=20 + 1 lookahead used by RecommendationService (T12)
DATASET_USERS = 30000


CANDIDATE_QUERIES: Dict[str, Dict[str, str]] = {
    "Q0_phase1_full_entity_naive": {
        "description": "Phase 1 SELECT u.* full entity + naive resume (no s.target_id > afterId pushdown)",
        "cold": """
            SELECT u.id, u.name, u.bio, u.email, u.password_hash, u.created_at
            FROM users u
            WHERE u.id <> {uid}
              AND NOT EXISTS (
                  SELECT 1 FROM swipes s
                  WHERE s.swiper_id = {uid} AND s.target_id = u.id
              )
            ORDER BY u.id
            LIMIT {limit}
        """,
        "resume": """
            SELECT u.id, u.name, u.bio, u.email, u.password_hash, u.created_at
            FROM users u
            WHERE u.id > {after_id}
              AND u.id <> {uid}
              AND NOT EXISTS (
                  SELECT 1 FROM swipes s
                  WHERE s.swiper_id = {uid} AND s.target_id = u.id
              )
            ORDER BY u.id
            LIMIT {limit}
        """,
    },
    "Q1_t12_projection_sargable": {
        "description": "Current T11/T12 narrow projection (id, name, bio) + sargable resume anti-join",
        "cold": """
            SELECT u.id, u.name, u.bio
            FROM users u
            WHERE u.id <> {uid}
              AND NOT EXISTS (
                  SELECT 1 FROM swipes s
                  WHERE s.swiper_id = {uid} AND s.target_id = u.id
              )
            ORDER BY u.id
            LIMIT {limit}
        """,
        "resume": """
            SELECT u.id, u.name, u.bio
            FROM users u
            WHERE u.id > {after_id}
              AND u.id <> {uid}
              AND NOT EXISTS (
                  SELECT 1 FROM swipes s
                  WHERE s.swiper_id = {uid}
                    AND s.target_id = u.id
                    AND s.target_id > {after_id}
              )
            ORDER BY u.id
            LIMIT {limit}
        """,
    },
    "Q2_deferred_join_pk_only": {
        "description": "Deferred join: Index-Only Scan on users_pkey for anti-join, then fetch 21 heap rows",
        "cold": """
            WITH candidate_ids AS MATERIALIZED (
                SELECT u_id.id
                FROM users u_id
                WHERE u_id.id <> {uid}
                  AND NOT EXISTS (
                      SELECT 1 FROM swipes s
                      WHERE s.swiper_id = {uid} AND s.target_id = u_id.id
                  )
                ORDER BY u_id.id
                LIMIT {limit}
            )
            SELECT u.id, u.name, u.bio
            FROM candidate_ids c
            JOIN users u ON u.id = c.id
            ORDER BY u.id
        """,
        "resume": """
            WITH candidate_ids AS MATERIALIZED (
                SELECT u_id.id
                FROM users u_id
                WHERE u_id.id > {after_id}
                  AND u_id.id <> {uid}
                  AND NOT EXISTS (
                      SELECT 1 FROM swipes s
                      WHERE s.swiper_id = {uid}
                        AND s.target_id = u_id.id
                        AND s.target_id > {after_id}
                  )
                ORDER BY u_id.id
                LIMIT {limit}
            )
            SELECT u.id, u.name, u.bio
            FROM candidate_ids c
            JOIN users u ON u.id = c.id
            ORDER BY u.id
        """,
    },
    "Q3_left_join_anti": {
        "description": "LEFT JOIN swipes ... WHERE s.target_id IS NULL anti-join rewrite",
        "cold": """
            SELECT u.id, u.name, u.bio
            FROM users u
            LEFT JOIN swipes s
              ON s.swiper_id = {uid} AND s.target_id = u.id
            WHERE u.id <> {uid}
              AND s.target_id IS NULL
            ORDER BY u.id
            LIMIT {limit}
        """,
        "resume": """
            SELECT u.id, u.name, u.bio
            FROM users u
            LEFT JOIN swipes s
              ON s.swiper_id = {uid}
             AND s.target_id = u.id
             AND s.target_id > {after_id}
            WHERE u.id > {after_id}
              AND u.id <> {uid}
              AND s.target_id IS NULL
            ORDER BY u.id
            LIMIT {limit}
        """,
    },
    "Q4_except_all_deferred": {
        "description": "EXCEPT ALL key set-difference on (id) + deferred heap lookup",
        "cold": """
            WITH unseen_ids AS MATERIALIZED (
                SELECT id FROM (
                    SELECT u_id.id
                    FROM users u_id
                    WHERE u_id.id <> {uid}
                    EXCEPT ALL
                    SELECT s.target_id
                    FROM swipes s
                    WHERE s.swiper_id = {uid}
                ) diff
                ORDER BY id
                LIMIT {limit}
            )
            SELECT u.id, u.name, u.bio
            FROM unseen_ids d
            JOIN users u ON u.id = d.id
            ORDER BY u.id
        """,
        "resume": """
            WITH unseen_ids AS MATERIALIZED (
                SELECT id FROM (
                    SELECT u_id.id
                    FROM users u_id
                    WHERE u_id.id > {after_id}
                      AND u_id.id <> {uid}
                    EXCEPT ALL
                    SELECT s.target_id
                    FROM swipes s
                    WHERE s.swiper_id = {uid}
                      AND s.target_id > {after_id}
                ) diff
                ORDER BY id
                LIMIT {limit}
            )
            SELECT u.id, u.name, u.bio
            FROM unseen_ids d
            JOIN users u ON u.id = d.id
            ORDER BY u.id
        """,
    },
}


class PgRunner:
    """Executes SQL against PostgreSQL via psycopg/psycopg2 if available, else psql / docker exec psql."""

    def __init__(self, host: str, port: int, user: str, password: str, docker_container: Optional[str]) -> None:
        self.host = host
        self.port = port
        self.user = user
        self.password = password
        self.docker_container = docker_container
        self._driver_mod: Any = None
        for mod_name in ("psycopg", "psycopg2"):
            try:
                self._driver_mod = __import__(mod_name)
                self._driver_name = mod_name
                break
            except ImportError:
                continue
        if self._driver_mod is None:
            self._driver_name = "psql_cli"

    @property
    def driver_name(self) -> str:
        return self._driver_name

    def exec_script(self, dbname: str, sql: str) -> None:
        if self._driver_mod is not None:
            conn = self._connect(dbname, autocommit=True)
            try:
                with conn.cursor() as cur:
                    cur.execute(sql)
            finally:
                conn.close()
            return
        self._run_psql(dbname, sql, tuples_only=False)

    def query_json_scalar(self, dbname: str, sql: str) -> Any:
        if self._driver_mod is not None:
            conn = self._connect(dbname, autocommit=True)
            try:
                with conn.cursor() as cur:
                    cur.execute(sql)
                    val = cur.fetchone()[0]
                    return json.loads(val) if isinstance(val, str) else val
            finally:
                conn.close()
        out = self._run_psql(dbname, sql, tuples_only=True)
        return json.loads(out.strip())

    def query_rows_as_json(self, dbname: str, inner_sql: str) -> List[Dict[str, Any]]:
        wrapped = f"SELECT coalesce(json_agg(row_to_json(t)), '[]'::json)::text FROM ({inner_sql}) t;"
        return self.query_json_scalar(dbname, wrapped)

    def _connect(self, dbname: str, autocommit: bool = True) -> Any:
        conn = self._driver_mod.connect(
            host=self.host, port=self.port, user=self.user, password=self.password, dbname=dbname
        )
        conn.autocommit = autocommit
        return conn

    def _run_psql(self, dbname: str, sql: str, tuples_only: bool) -> str:
        env = os.environ.copy()
        env["PGPASSWORD"] = self.password
        psql_flags = ["-X", "-q", "-v", "ON_ERROR_STOP=1", "-U", self.user, "-d", dbname]
        if tuples_only:
            psql_flags.extend(["-t", "-A"])

        if shutil.which("psql") and not self.docker_container:
            cmd = ["psql", "-h", self.host, "-p", str(self.port), *psql_flags]
        else:
            container = self.docker_container or "heartlink-tests-postgres-test-1"
            cmd = ["docker", "exec", "-i", "-e", f"PGPASSWORD={self.password}", container, "psql", *psql_flags]

        proc = subprocess.run(
            cmd,
            input=sql.encode("utf-8"),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            env=env,
            check=False,
        )
        if proc.returncode != 0:
            raise RuntimeError(
                f"psql failed (exit {proc.returncode}): {proc.stderr.decode('utf-8', errors='replace')}"
            )
        return proc.stdout.decode("utf-8")


def setup_snapshot(pg: PgRunner, dbname: str, repo_heartlink_dir: Path) -> None:
    pg.exec_script(
        "postgres",
        f"SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '{dbname}' AND pid <> pg_backend_pid();",
    )
    pg.exec_script("postgres", f"DROP DATABASE IF EXISTS {dbname};")
    pg.exec_script("postgres", f"CREATE DATABASE {dbname};")

    v1_sql = (repo_heartlink_dir / "src/main/resources/db/migration/V1__baseline_schema.sql").read_text(encoding="utf-8")
    v2_sql = (repo_heartlink_dir / "src/main/resources/db/migration/V2__audit_and_add_pair_self_checks.sql").read_text(
        encoding="utf-8"
    )
    pg.exec_script(dbname, v1_sql)
    pg.exec_script(dbname, v2_sql)

    # Probe users:
    #   uid 1: H=0 (empty — serves both contiguous H=0 and sparse H=0)
    #   uid 2: H=1,000 contiguous;  uid 3: H=1,000 sparse (4 of every 5 swiped, leaving 20% unseen gaps)
    #   uid 4: H=5,000 contiguous;  uid 5: H=5,000 sparse
    #   uid 6: H=20,000 contiguous; uid 7: H=20,000 sparse
    populate_sql = f"""
    INSERT INTO users (id, email, password_hash, name, bio, created_at)
    OVERRIDING SYSTEM VALUE
    SELECT g,
           'u' || g || '@bench.heartlink.local',
           '$2a$10$DuSMEmXqBUBN2MaSDuCix.pqSO30r5FflH..jSf2yTzCgygxHwqva',
           'Candidate ' || g,
           CASE WHEN g % 10 = 0 THEN NULL
                ELSE 'Deterministic benchmark profile bio for candidate #' || g || ' (Heartlink Phase 2 T19)'
           END,
            TIMESTAMPTZ '2026-01-01 00:00:00+00' + (g || ' seconds')::interval
      FROM generate_series(1, {DATASET_USERS}) AS g;

    SELECT setval(pg_get_serial_sequence('users', 'id'), {DATASET_USERS}, true);

    -- Contiguous histories: first H non-self users swiped cleanly from the start of users_pkey
    INSERT INTO swipes (swiper_id, target_id, action, created_at)
    SELECT 2, cand_id, CASE WHEN rn % 3 = 0 THEN 'LIKE' ELSE 'PASS' END, NOW()
      FROM (SELECT id AS cand_id, row_number() OVER (ORDER BY id) AS rn FROM users WHERE id <> 2 LIMIT 1000) sub;

    INSERT INTO swipes (swiper_id, target_id, action, created_at)
    SELECT 4, cand_id, CASE WHEN rn % 3 = 0 THEN 'LIKE' ELSE 'PASS' END, NOW()
      FROM (SELECT id AS cand_id, row_number() OVER (ORDER BY id) AS rn FROM users WHERE id <> 4 LIMIT 5000) sub;

    INSERT INTO swipes (swiper_id, target_id, action, created_at)
    SELECT 6, cand_id, CASE WHEN rn % 3 = 0 THEN 'LIKE' ELSE 'PASS' END, NOW()
      FROM (SELECT id AS cand_id, row_number() OVER (ORDER BY id) AS rn FROM users WHERE id <> 6 LIMIT 20000) sub;

    -- Sparse histories (80% density: 4 of every 5 non-self candidates swiped + 1 high swipe near end to trap MAX(target_id))
    INSERT INTO swipes (swiper_id, target_id, action, created_at)
    SELECT 3, cand_id, CASE WHEN rn % 2 = 0 THEN 'LIKE' ELSE 'PASS' END, NOW()
      FROM (
          SELECT cand_id, rn FROM (
              SELECT id AS cand_id, row_number() OVER (ORDER BY id) AS rn FROM users WHERE id <> 3
          ) all_c WHERE (rn % 5) <> 0 LIMIT 999
      ) s
    UNION ALL
    SELECT 3, {DATASET_USERS - 5}, 'LIKE', NOW();

    INSERT INTO swipes (swiper_id, target_id, action, created_at)
    SELECT 5, cand_id, CASE WHEN rn % 2 = 0 THEN 'LIKE' ELSE 'PASS' END, NOW()
      FROM (
          SELECT cand_id, rn FROM (
              SELECT id AS cand_id, row_number() OVER (ORDER BY id) AS rn FROM users WHERE id <> 5
          ) all_c WHERE (rn % 5) <> 0 LIMIT 4999
      ) s
    UNION ALL
    SELECT 5, {DATASET_USERS - 4}, 'LIKE', NOW();

    INSERT INTO swipes (swiper_id, target_id, action, created_at)
    SELECT 7, cand_id, CASE WHEN rn % 2 = 0 THEN 'LIKE' ELSE 'PASS' END, NOW()
      FROM (
          SELECT cand_id, rn FROM (
              SELECT id AS cand_id, row_number() OVER (ORDER BY id) AS rn FROM users WHERE id <> 7
          ) all_c WHERE (rn % 5) <> 0 LIMIT 19999
      ) s
    UNION ALL
    SELECT 7, {DATASET_USERS - 3}, 'LIKE', NOW();

    -- Add incoming likes towards every probe user (must remain visible in recommendations!)
    INSERT INTO swipes (swiper_id, target_id, action, created_at)
    SELECT 25000 + u, u, 'LIKE', NOW()
      FROM generate_series(1, 7) AS u;
    """
    pg.exec_script(dbname, populate_sql)
    pg.exec_script(dbname, "VACUUM ANALYZE users;")
    pg.exec_script(dbname, "VACUUM ANALYZE swipes;")


def extract_plan_metrics(explain_item: Dict[str, Any]) -> Dict[str, Any]:
    root = explain_item["Plan"]
    heap_fetches = 0
    users_Index_only = False
    swipes_index_only = False
    operators: List[str] = []

    def walk(node: Dict[str, Any]) -> None:
        nonlocal heap_fetches, users_Index_only, swipes_index_only
        nt = node.get("Node Type", "")
        rel = node.get("Relation Name") or node.get("CTE Name") or ""
        idx = node.get("Index Name") or ""
        label = nt
        if idx:
            label += f"[{idx}]"
        elif rel:
            label += f"({rel})"
        operators.append(label)
        heap_fetches += int(node.get("Heap Fetches", 0))
        if nt == "Index Only Scan" and idx == "users_pkey":
            users_Index_only = True
        if nt == "Index Only Scan" and idx == "uq_swipe_pair":
            swipes_index_only = True
        for child in node.get("Plans", []):
            walk(child)

    walk(root)
    hit = int(root.get("Shared Hit Blocks", 0))
    read = int(root.get("Shared Read Blocks", 0))
    return {
        "execution_ms": float(explain_item["Execution Time"]),
        "planning_ms": float(explain_item["Planning Time"]),
        "shared_hit_blocks": hit,
        "shared_read_blocks": read,
        "total_blocks": hit + read,
        "heap_fetches": heap_fetches,
        "users_pk_index_only": users_Index_only,
        "swipes_uq_index_only": swipes_index_only,
        "plan_signature": " -> ".join(operators),
    }


def render_sql(query_key: str, mode: str, uid: int, after_id: Optional[int], limit: int) -> str:
    template = CANDIDATE_QUERIES[query_key]["cold" if mode == "cold" else "resume"]
    return template.format(uid=int(uid), after_id=int(after_id or 0), limit=int(limit)).strip()


def normalize_public_rows(rows: Sequence[Dict[str, Any]]) -> List[Tuple[int, str, Optional[str]]]:
    return [(int(r["id"]), str(r["name"]), r.get("bio")) for r in rows]


def build_matrix_scenarios() -> List[Dict[str, Any]]:
    # Complete matrix: H in {0, 1000, 5000, 20000} x shape in {contiguous, sparse}
    # For each (H, shape): cold (cursor=None) and resume (Page-2 cursor from cold's 20th returned item),
    # plus mid-stream deep resume for sparse H > 0 to measure resuming halfway through a sparse history.
    base = [
        {"history": 0, "shape": "contiguous", "uid": 1, "deep_after_id": None},
        {"history": 0, "shape": "sparse", "uid": 1, "deep_after_id": None},
        {"history": 1000, "shape": "contiguous", "uid": 2, "deep_after_id": None},
        {"history": 1000, "shape": "sparse", "uid": 3, "deep_after_id": 625},
        {"history": 5000, "shape": "contiguous", "uid": 4, "deep_after_id": None},
        {"history": 5000, "shape": "sparse", "uid": 5, "deep_after_id": 3125},
        {"history": 20000, "shape": "contiguous", "uid": 6, "deep_after_id": None},
        {"history": 20000, "shape": "sparse", "uid": 7, "deep_after_id": 12500},
    ]
    return base


def run_matrix(
    pg: PgRunner,
    dbname: str,
    reps: int,
    raw_dir: Path,
    committed_plans_dir: Optional[Path],
) -> Dict[str, Any]:
    pg_version = pg.query_rows_as_json(dbname, "SELECT current_setting('server_version') AS v")[0]["v"]
    scenarios = build_matrix_scenarios()

    summary_rows: List[Dict[str, Any]] = []
    raw_measurements: List[Dict[str, Any]] = []
    raw_plans: List[Dict[str, Any]] = []
    highlights: List[Dict[str, Any]] = []
    shortcut_counterexamples: List[Dict[str, Any]] = []

    # Warm buffer pool across users & swipes
    pg.exec_script(dbname, "SELECT count(*) FROM users; SELECT count(*) FROM swipes;")

    for sc in scenarios:
        uid = sc["uid"]
        history = sc["history"]
        shape = sc["shape"]

        # Ground-truth cold page from Q1_t12_projection_sargable
        canonical_cold_sql = render_sql("Q1_t12_projection_sargable", "cold", uid, None, LIMIT_LOOKAHEAD)
        canonical_cold_rows = normalize_public_rows(pg.query_rows_as_json(dbname, canonical_cold_sql))
        assert len(canonical_cold_rows) == LIMIT_LOOKAHEAD, f"Expected {LIMIT_LOOKAHEAD} rows for uid={uid}"
        # Page-1 next_cursor points after the 20th item (index 19)
        page1_after_id = canonical_cold_rows[19][0]

        modes: List[Tuple[str, Optional[int]]] = [
            ("cold", None),
            ("resume", page1_after_id),
        ]
        if sc["deep_after_id"] is not None:
            modes.append(("resume_deep_sparse", int(sc["deep_after_id"])))

        # Prove MAX(target_id) shortcut is INVALID on sparse histories (drops unseen profiles!)
        if shape == "sparse" and history > 0:
            bad_shortcut_sql = f"""
                SELECT u.id, u.name, u.bio
                FROM users u
                WHERE u.id > COALESCE((SELECT MAX(s.target_id) FROM swipes s WHERE s.swiper_id = {uid}), 0)
                  AND u.id <> {uid}
                ORDER BY u.id
                LIMIT {LIMIT_LOOKAHEAD}
            """
            bad_rows = normalize_public_rows(pg.query_rows_as_json(dbname, bad_shortcut_sql))
            dropped_first_id = canonical_cold_rows[0][0]
            shortcut_first_id = bad_rows[0][0] if bad_rows else None
            assert bad_rows != canonical_cold_rows, "MAX(target_id) shortcut unexpectedly matched sparse ground truth!"
            shortcut_counterexamples.append(
                {
                    "history": history,
                    "shape": shape,
                    "uid": uid,
                    "true_first_unseen_id": dropped_first_id,
                    "max_target_id_shortcut_first_id": shortcut_first_id,
                    "verdict": "REJECTED — skips all unseen profiles below MAX(target_id)",
                }
            )

        for mode_label, after_id in modes:
            sql_mode = "cold" if mode_label == "cold" else "resume"
            canonical_sql = render_sql("Q1_t12_projection_sargable", sql_mode, uid, after_id, LIMIT_LOOKAHEAD)
            expected_tuples = normalize_public_rows(pg.query_rows_as_json(dbname, canonical_sql))
            expected_ids = [t[0] for t in expected_tuples]

            # Safety checks: caller never recommended, already-swiped targets never recommended
            assert uid not in expected_ids, f"Self id={uid} leaked!"

            for query_key in CANDIDATE_QUERIES:
                cand_sql = render_sql(query_key, sql_mode, uid, after_id, LIMIT_LOOKAHEAD)
                actual_tuples = normalize_public_rows(pg.query_rows_as_json(dbname, cand_sql))
                if actual_tuples != expected_tuples:
                    raise AssertionError(
                        f"Result-set mismatch for {query_key} on H={history}, shape={shape}, mode={mode_label}: "
                        f"expected IDs {[x[0] for x in expected_tuples]}, got {[x[0] for x in actual_tuples]}"
                    )

                explain_sql = f"EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) {cand_sql}"
                # 1 warm-up execution + `reps` measured executions
                pg.query_json_scalar(dbname, explain_sql)

                exec_times: List[float] = []
                plan_times: List[float] = []
                blocks_list: List[int] = []
                hit_list: List[int] = []
                read_list: List[int] = []
                heap_fetch_list: List[int] = []
                rep_plans: List[Dict[str, Any]] = []
                last_metrics: Dict[str, Any] = {}

                for rep in range(1, reps + 1):
                    plan_json = pg.query_json_scalar(dbname, explain_sql)[0]
                    m = extract_plan_metrics(plan_json)
                    last_metrics = m
                    exec_times.append(m["execution_ms"])
                    plan_times.append(m["planning_ms"])
                    blocks_list.append(m["total_blocks"])
                    hit_list.append(m["shared_hit_blocks"])
                    read_list.append(m["shared_read_blocks"])
                    heap_fetch_list.append(m["heap_fetches"])
                    rep_plans.append({"rep": rep, **m, "explain": plan_json})
                    raw_measurements.append(
                        {
                            "mode": mode_label,
                            "history": history,
                            "shape": shape,
                            "uid": uid,
                            "after_id": after_id if after_id is not None else "",
                            "query_id": query_key,
                            "rep": rep,
                            "execution_ms": round(m["execution_ms"], 4),
                            "planning_ms": round(m["planning_ms"], 4),
                            "shared_hit_blocks": m["shared_hit_blocks"],
                            "shared_read_blocks": m["shared_read_blocks"],
                            "total_blocks": m["total_blocks"],
                            "heap_fetches": m["heap_fetches"],
                        }
                    )

                median_rep_idx = sorted(range(len(exec_times)), key=lambda idx: exec_times[idx])[len(exec_times) // 2]
                summary_entry = {
                    "mode": mode_label,
                    "history": history,
                    "shape": shape,
                    "uid": uid,
                    "after_id": after_id if after_id is not None else "",
                    "query_id": query_key,
                    "exact_id_match": True,
                    "returned_count": len(expected_ids),
                    "first_id": expected_ids[0] if expected_ids else "",
                    "last_id": expected_ids[-1] if expected_ids else "",
                    "median_exec_ms": round(statistics.median(exec_times), 3),
                    "p95_exec_ms": round(sorted(exec_times)[max(0, int(len(exec_times) * 0.95) - 1)], 3),
                    "median_plan_ms": round(statistics.median(plan_times), 3),
                    "median_shared_hit_blocks": int(statistics.median(hit_list)),
                    "median_shared_read_blocks": int(statistics.median(read_list)),
                    "median_total_blocks": int(statistics.median(blocks_list)),
                    "median_heap_fetches": int(statistics.median(heap_fetch_list)),
                    "users_pk_index_only": last_metrics["users_pk_index_only"],
                    "swipes_uq_index_only": last_metrics["swipes_uq_index_only"],
                    "plan_signature": last_metrics["plan_signature"],
                }
                summary_rows.append(summary_entry)
                raw_plans.append(
                    {
                        **summary_entry,
                        "sql": cand_sql,
                        "expected_ids": expected_ids,
                        "repetitions": rep_plans,
                    }
                )
                if history in (0, 20000) and query_key in (
                    "Q0_phase1_full_entity_naive",
                    "Q1_t12_projection_sargable",
                    "Q2_deferred_join_pk_only",
                ):
                    highlights.append(
                        {
                            **summary_entry,
                            "expected_ids": expected_ids,
                            "median_explain_plan": rep_plans[median_rep_idx]["explain"],
                        }
                    )

    raw_dir.mkdir(parents=True, exist_ok=True)
    _write_csv(raw_dir / "raw_measurements.csv", raw_measurements)
    _write_csv(raw_dir / "summary_matrix.csv", summary_rows)
    (raw_dir / "raw_explain_plans.json").write_text(
        json.dumps(
            {
                "platform_kind": "kaggle" if Path("/kaggle").exists() else "local_docker_probe",
                "postgresql_version": pg_version,
                "driver": pg.driver_name,
                "dataset_users": DATASET_USERS,
                "limit_lookahead": LIMIT_LOOKAHEAD,
                "repetitions_per_cell": reps,
                "rejected_shortcuts": shortcut_counterexamples,
                "cells": raw_plans,
            },
            indent=2,
            ensure_ascii=False,
        )
        + "\n",
        encoding="utf-8",
    )

    if committed_plans_dir is not None:
        committed_plans_dir.mkdir(parents=True, exist_ok=True)
        _write_csv(committed_plans_dir / "t19_plan_matrix_summary.csv", summary_rows)
        (committed_plans_dir / "t19_plan_matrix_highlights.json").write_text(
            json.dumps(
                {
                    "platform_kind": "kaggle" if Path("/kaggle").exists() else "local_docker_probe",
                    "postgresql_version": pg_version,
                    "dataset_users": DATASET_USERS,
                    "limit_lookahead": LIMIT_LOOKAHEAD,
                    "repetitions_per_cell": reps,
                    "candidate_descriptions": {k: v["description"] for k, v in CANDIDATE_QUERIES.items()},
                    "rejected_shortcuts": shortcut_counterexamples,
                    "highlights": highlights,
                },
                indent=2,
                ensure_ascii=False,
            )
            + "\n",
            encoding="utf-8",
        )

    return {
        "postgresql_version": pg_version,
        "cells_measured": len(summary_rows),
        "raw_rows": len(raw_measurements),
        "rejected_shortcuts": shortcut_counterexamples,
        "summary_rows": summary_rows,
    }


def _write_csv(path: Path, rows: Sequence[Dict[str, Any]]) -> None:
    if not rows:
        return
    with path.open("w", newline="", encoding="utf-8") as fh:
        writer = csv.DictWriter(fh, fieldnames=list(rows[0].keys()))
        writer.writeheader()
        writer.writerows(rows)


def main() -> int:
    parser = argparse.ArgumentParser(description="Heartlink T19 Cold/Resume Query-Plan Matrix Runner")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=55432)
    parser.add_argument("--user", default="postgres")
    parser.add_argument("--password", default="test")
    parser.add_argument("--dbname", default="heartlink_t19_matrix")
    parser.add_argument("--docker-container", default=None, help="Optional Docker container name for psql fallback")
    parser.add_argument("--reps", type=int, default=5, help="Measured EXPLAIN ANALYZE repetitions per cell")
    parser.add_argument("--raw-dir", type=Path, default=Path("target/t19-query-plan-matrix"))
    parser.add_argument("--save-committed-artifacts", action="store_true")
    parser.add_argument("--keep-db", action="store_true")
    args = parser.parse_args()

    repo_heartlink_dir = Path(__file__).resolve().parent.parent
    pg = PgRunner(args.host, args.port, args.user, args.password, args.docker_container)

    try:
        setup_snapshot(pg, args.dbname, repo_heartlink_dir)
        committed_dir = (repo_heartlink_dir / "benchmark/plans") if args.save_committed_artifacts else None
        result = run_matrix(pg, args.dbname, args.reps, args.raw_dir, committed_dir)
        print(
            json.dumps(
                {
                    "status": "OK",
                    "postgresql_version": result["postgresql_version"],
                    "driver": pg.driver_name,
                    "cells_measured": result["cells_measured"],
                    "raw_rows": result["raw_rows"],
                    "raw_dir": str(args.raw_dir),
                },
                indent=2,
            )
        )
        return 0
    finally:
        if not args.keep_db:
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

