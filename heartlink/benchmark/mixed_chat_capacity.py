"""T18 paired capacity trials against an app and a PostgreSQL database owned by this run."""

import argparse
import base64
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import hmac
import json
import math
import os
from pathlib import Path
import random
import socket
import subprocess
from threading import Event
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen
from uuid import uuid4


SEED = 20261209
SECRET = b"heartlink-disposable-t18-fixture-secret"
ADMISSION = "heartlink.swipe.admission.in_flight"
METRICS = (ADMISSION, "hikaricp.connections.active", "hikaricp.connections.pending", "hikaricp.connections.max")
ENV = {**os.environ, "PGPASSWORD": "test"}
CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)


def sql(database, statement):
    result = subprocess.run(
        ["psql", "-X", "-qAt", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1", "-p", "55432",
         "-U", "postgres", "-d", database], input=statement, text=True, capture_output=True,
        timeout=20, env=ENV, creationflags=CREATE_NO_WINDOW,
    )
    if result.returncode:
        raise RuntimeError(f"psql failed in {database}: {result.stderr.strip()}")
    return result.stdout.strip()


def free_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def token(user):
    def encode(value):
        return base64.urlsafe_b64encode(value).rstrip(b"=")

    now = int(time.time())
    claims = json.dumps({"sub": str(user), "iat": now, "exp": now + 1800}).encode()
    payload = encode(b'{"alg":"HS256"}') + b"." + encode(claims)
    return (payload + b"." + encode(hmac.digest(SECRET, payload, "sha256"))).decode()


def request(port, path, user=None, body=None, key=None):
    headers = {} if user is None else {"Authorization": "Bearer " + token(user)}
    if body is not None:
        headers["Content-Type"] = "application/json"
    if key is not None:
        headers["Idempotency-Key"] = key
    call = Request(f"http://127.0.0.1:{port}{path}", data=body, headers=headers)
    try:
        with urlopen(call, timeout=8) as response:
            return response.status, response.read()
    except HTTPError as error:
        with error:
            return error.code, error.read()


@contextmanager
def application(database, cap, args, label):
    port, management = free_port(), free_port()
    while management == port:
        management = free_port()
    environment = {**os.environ, "SPRING_PROFILES_ACTIVE": "", "DB_USERNAME": "postgres", "DB_PASSWORD": "test",
                   "DB_URL": f"jdbc:postgresql://127.0.0.1:55432/{database}", "JWT_SECRET": SECRET.decode(),
                   "HEARTLINK_RATE_LIMIT_ENABLED": "false", "HEARTLINK_SWIPE_ADMISSION_ENABLED": "true",
                   "HEARTLINK_SWIPE_MAX_IN_FLIGHT": str(cap), "HEARTLINK_SWIPE_ADMISSION_TIMEOUT": args.acquire_timeout,
                   "MANAGEMENT_SERVER_PORT": str(management), "MANAGEMENT_SERVER_ADDRESS": "127.0.0.1"}
    log_path = args.output / f"app-{label}.log"
    with log_path.open("w", encoding="utf-8") as log:
        process = subprocess.Popen(
            [args.java, "-Xms128m", "-Xmx512m", "-jar", str(args.jar), f"--server.port={port}",
             "--server.address=127.0.0.1"], stdout=log, stderr=subprocess.STDOUT,
            env=environment, creationflags=CREATE_NO_WINDOW,
        )
        try:
            for _ in range(180):
                if process.poll() is not None:
                    raise RuntimeError(f"Application exited. See {log_path}")
                try:
                    if request(management, "/actuator/health")[0] == 200:
                        break
                except URLError:
                    pass
                time.sleep(.25)
            else:
                raise RuntimeError(f"Application startup timed out. See {log_path}")
            yield port, management
        finally:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=10)


def seed_database(db):
    sql(db, """
        INSERT INTO users(id,email,password_hash,name,bio,created_at)
        SELECT id, 'test'||id||'@example.test', 'unused', 'Test '||id, 'Fixture profile', now()
        FROM generate_series(1, 3000) AS id;
        INSERT INTO matches(user_a_id,user_b_id,status,created_at) VALUES (1,2,'ACTIVE',now());
        INSERT INTO messages(match_id,sender_id,content,created_at)
        SELECT 1, 1 + id % 2, 'Fixture message '||id, now() FROM generate_series(1, 60) AS id;
        CREATE UNLOGGED TABLE benchmark_pairs (a bigint NOT NULL, b bigint NOT NULL, PRIMARY KEY (a,b));
    """)


def reset_writes(db):
    sql(db, """
        DELETE FROM notifications;
        DELETE FROM matches WHERE id <> 1;
        DELETE FROM swipe_idempotency_keys;
        DELETE FROM swipes;
        DELETE FROM benchmark_pairs;
    """)


def swipe(port, user, target, key):
    body = json.dumps({"target_id": target, "action": "like"}).encode()
    return request(port, "/api/v1/swipes", user, body, key)


def check_fault_recovery(db, port):
    if swipe(port, 3000, 2999, "fault-reverse")[0] != 201:
        raise RuntimeError("Could not prepare reciprocal fault fixture")
    sql(db, "ALTER TABLE notifications ADD CONSTRAINT t17_test_fault CHECK (user_id <> 2999) NOT VALID;")
    try:
        if swipe(port, 2999, 3000, "fault-retry")[0] != 500:
            raise RuntimeError("Expected the notification failure to return HTTP 500")
        if sql(db, """
            SELECT (SELECT count(*) FROM swipes WHERE swiper_id=2999),
                   (SELECT count(*) FROM matches WHERE user_a_id=2999),
                   (SELECT count(*) FROM notifications WHERE user_id IN (2999,3000)),
                   (SELECT count(*) FROM swipe_idempotency_keys WHERE user_id=2999);
        """) != "0|0|0|0":
            raise RuntimeError("Failed notification left committed state")
    finally:
        sql(db, "ALTER TABLE notifications DROP CONSTRAINT t17_test_fault;")
    first = swipe(port, 2999, 3000, "fault-retry")
    if first[0] != 201 or first != swipe(port, 2999, 3000, "fault-retry"):
        raise RuntimeError("Failed notification retry could not be replayed")
    if sql(db, """
        SELECT (SELECT count(*) FROM matches WHERE user_a_id=2999 AND user_b_id=3000),
               (SELECT count(*) FROM notifications WHERE user_id IN (2999,3000));
    """) != "1|2":
        raise RuntimeError("Fault recovery did not restore the match and both notifications")


def stress(db, port, workers, args):
    reports = []
    for run in range(1, args.stress_runs + 1):
        reset_writes(db)
        pairs = [(3 + 2 * i, 4 + 2 * i) if i % 2 == 0 else (3, 4 + 2 * i)
                 for i in range(1, args.stress_pairs + 1)]
        sql(db, "INSERT INTO benchmark_pairs VALUES " + ",".join(f"({a},{b})" for a, b in pairs))
        jobs = [(i, u, v, side) for i, (a, b) in enumerate(pairs) for u, v, side in ((a, b, 0), (b, a, 1), (a, b, 0))]
        random.Random(SEED + run).shuffle(jobs)

        def execute(job):
            index, user, target, side = job
            status, body = swipe(port, user, target, f"stress-{index}-{side}")
            return (index, side), status, body

        snapshots = {}
        with ThreadPoolExecutor(max_workers=workers) as pool:
            for scope, status, body in pool.map(execute, jobs):
                if status != 201 or snapshots.setdefault(scope, body) != body:
                    raise RuntimeError(f"Stress run {run} failed for {scope}, HTTP {status}: {body!r}")
        invariants = json.loads(sql(db, """
            SELECT json_build_object(
                'swipes', (SELECT count(*) FROM swipes),
                'matches', (SELECT count(*) FROM matches WHERE id <> 1),
                'notifications', (SELECT count(*) FROM notifications),
                'completed_keys', (SELECT count(*) FROM swipe_idempotency_keys WHERE response_status=201),
                'missing_reverse_like', (SELECT count(*) FROM benchmark_pairs p WHERE
                    NOT EXISTS (SELECT FROM swipes WHERE swiper_id=p.a AND target_id=p.b AND action='LIKE') OR
                    NOT EXISTS (SELECT FROM swipes WHERE swiper_id=p.b AND target_id=p.a AND action='LIKE')),
                'missing_match_or_notification', (SELECT count(*) FROM benchmark_pairs p WHERE NOT EXISTS (
                    SELECT FROM matches m WHERE m.user_a_id=p.a AND m.user_b_id=p.b
                    AND (SELECT count(*) FROM notifications WHERE match_id=m.id AND user_id=p.a)=1
                    AND (SELECT count(*) FROM notifications WHERE match_id=m.id AND user_id=p.b)=1)),
                'orphan_notifications', (SELECT count(*) FROM notifications n LEFT JOIN matches m ON m.id=n.match_id
                    WHERE m.id IS NULL OR n.user_id NOT IN (m.user_a_id,m.user_b_id)),
                'duplicate_swipes', (SELECT count(*) FROM (SELECT 1 FROM swipes GROUP BY swiper_id,target_id HAVING count(*)>1) d),
                'duplicate_matches', (SELECT count(*) FROM (SELECT 1 FROM matches GROUP BY user_a_id,user_b_id HAVING count(*)>1) d),
                'orphan_matches', (SELECT count(*) FROM matches m LEFT JOIN benchmark_pairs p ON p.a=m.user_a_id AND p.b=m.user_b_id
                    WHERE m.id<>1 AND p.a IS NULL));
        """))
        counts = {"swipes": 2, "matches": 1, "notifications": 2, "completed_keys": 2}
        for name, result in invariants.items():
            if result != counts.get(name, 0) * len(pairs):
                raise RuntimeError(f"Failed stress invariant {name}: {invariants}")
        check_fault_recovery(db, port)
        log = {"run": run, "seed": SEED + run, "pairs": len(pairs), "http_201": len(jobs),
               "notification_fault_rollback_and_retry": True, **invariants}
        reports.append(log)
        print(f"Stress run {run}: {len(pairs)} pairs, {len(jobs)} HTTP 201, invariants met", flush=True)
        write_json(args.output / "stress.json", reports)


def measurement(port, name, **tags):
    query = "?" + urlencode([("tag", f"{key}:{value}") for key, value in tags.items()]) if tags else ""
    status, body = request(port, "/actuator/metrics/" + name + query)
    if status == 404 and tags:
        return 0
    if status != 200:
        raise RuntimeError(f"Metric {name} returned HTTP {status}")
    return json.loads(body)["measurements"][0]["value"]


def health_sample(db, management, start):
    waits = sql(db, """
        SELECT count(*), count(*) FILTER (WHERE locktype = 'advisory'),
               coalesce(round(max(extract(epoch FROM clock_timestamp() - waitstart) * 1000), 2), 0)
        FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid
        WHERE a.datname = current_database() AND NOT l.granted;
    """)
    locks, advisory, wait_age = waits.split("|")
    return {"ms": round((time.monotonic() - start) * 1000, 2), "lock_waiters": int(locks),
            "advisory_waiters": int(advisory), "oldest_lock_wait_ms": float(wait_age),
            **{name: measurement(management, name) for name in METRICS}}


def make_trace(args):
    trace = []
    for batch in range(args.batches):
        offset_ms = batch * 200
        trace += [{"at_ms": offset_ms + jitter, "kind": kind} for jitter, kind in
                  ((0, "chat"), (15, "profile"), (40, "chat"), (55, "profile"))]
        for index in range(12):
            a = 2100 + 2 * (12 * batch + index)
            b = a + 1
            trace += [{"at_ms": offset_ms, "kind": "swipe", "user": a, "target": b},
                      {"at_ms": offset_ms, "kind": "swipe", "user": b, "target": a}]
    return sorted(trace, key=lambda job: job["at_ms"])


def paired_trial(db, app, management, trace, mixed):
    reset_writes(db)

    def execute(job):
        began = time.monotonic()
        if job["kind"] == "swipe":
            status, body = swipe(app, job["user"], job["target"], None)
        else:
            path = "/api/v1/matches/1/messages?limit=20" if job["kind"] == "chat" else "/api/v1/users/me"
            status, body = request(app, path, 1)
        error = json.loads(body).get("error", {}).get("code") if status >= 400 else None
        return {**job, "started_ms": round((began - start) * 1000, 2),
                "latency_ms": round((time.monotonic() - began) * 1000, 2), "status": status, "error": error}

    def sample_while_running(done):
        samples = []
        while not done.is_set():
            samples.append(health_sample(db, management, start))
            done.wait(.035)
        return samples

    done = Event()
    before = {event: measurement(management, "heartlink.events", event=event) for event in
              ("swipe_admission_admitted", "swipe_admission_rejected")}
    start = time.monotonic()
    with ThreadPoolExecutor(max_workers=64) as pool, ThreadPoolExecutor(max_workers=1) as sampler:
        metrics = sampler.submit(sample_while_running, done)
        try:
            jobs = []
            for job in trace:
                if mixed or job["kind"] != "swipe":
                    time.sleep(max(0, start + job["at_ms"] / 1000 - time.monotonic()))
                    jobs.append(pool.submit(execute, job))
            events = [job.result() for job in jobs]
        finally:
            done.set()
        samples = metrics.result()
    recovery_start = time.monotonic()
    recovery_metrics = (ADMISSION, "hikaricp.connections.active", "hikaricp.connections.pending", "lock_waiters")
    while True:
        final = health_sample(db, management, start)
        if not any(final[name] for name in recovery_metrics):
            break
        if time.monotonic() - recovery_start > 5:
            raise RuntimeError(f"Capacity did not recover after load: {final}")
        time.sleep(.15)
    counts = Counter(event["error"] or str(event["status"]) for event in events if event["kind"] == "swipe")
    expected = {"201", "SWIPE_ADMISSION_REJECTED", "SWIPE_LOCK_TIMEOUT"}
    if set(counts) - expected or any(event["status"] != 200 for event in events if event["kind"] != "swipe"):
        raise RuntimeError(f"Unexpected workload status: {Counter(e['status'] for e in events)}")
    admitted = measurement(management, "heartlink.events", event="swipe_admission_admitted") - before["swipe_admission_admitted"]
    rejected = measurement(management, "heartlink.events", event="swipe_admission_rejected") - before["swipe_admission_rejected"]
    offered = sum(counts.values())
    if offered != admitted + rejected or rejected != counts["SWIPE_ADMISSION_REJECTED"]:
        raise RuntimeError("HTTP results did not reconcile with admission counters")
    offered_seconds = (trace[-1]["at_ms"] // 200 + 1) * .2
    elapsed_seconds = max(event["started_ms"] + event["latency_ms"] for event in events) / 1000
    summary = {"offered_swipes": offered, "admitted_swipes": int(admitted), "successful_swipes": counts["201"],
               "rejected_swipes": int(rejected), "lock_timeouts": counts["SWIPE_LOCK_TIMEOUT"],
               "offered_swipes_per_second": round(offered / offered_seconds, 2),
               "admitted_swipes_per_second": round(admitted / elapsed_seconds, 2),
               "successful_swipes_per_second": round(counts["201"] / elapsed_seconds, 2),
               "observed_recovery_ms": round((time.monotonic() - recovery_start) * 1000, 2)}
    for kind in ("chat", "profile"):
        reads = sorted(event["latency_ms"] for event in events if event["kind"] == kind)
        summary[f"{kind}_success"] = len(reads)
        summary[f"{kind}_p95_ms"] = reads[math.ceil(.95 * len(reads)) - 1]
    summary.update({f"peak_{name}": max(sample[name] for sample in samples) for name in
                    (*METRICS, "lock_waiters", "advisory_waiters", "oldest_lock_wait_ms")})
    return summary, events, samples, final


def write_json(path, data):
    path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", required=True, type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--caps", type=int, nargs="+", default=[8, 4])
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--batches", type=int, default=12)
    parser.add_argument("--write-delay-ms", type=int, default=65)
    parser.add_argument("--acquire-timeout", default="PT0.25S")
    parser.add_argument("--stress-runs", type=int, default=3)
    parser.add_argument("--stress-pairs", type=int, default=1000)
    args = parser.parse_args()
    if (not args.jar.is_file() or not 1 <= args.batches <= 30 or not 0 <= args.write_delay_ms < 1000
            or not 1 <= args.stress_pairs <= 1000 or args.stress_runs < 0 or args.repeats < 1
            or any(not 1 <= cap <= 9 for cap in args.caps) or len(set(args.caps)) != len(args.caps)):
        parser.error("Invalid jar, fixture size, write delay, repeat count, or caps (use unique values from 1 to 9).")
    args.output.mkdir(parents=True, exist_ok=False)
    db = "heartlink_t18_" + uuid4().hex[:12]
    trace = make_trace(args)
    with args.jar.open("rb") as artifact:
        jar_hash = hashlib.file_digest(artifact, "sha256").hexdigest()
    manifest = {"seed": SEED, "caps": args.caps, "repeats": args.repeats, "batches": args.batches,
                "write_delay_ms": args.write_delay_ms, "acquire_timeout": args.acquire_timeout,
                "rate_limit_enabled": False, "jar_sha256": jar_hash, "postgresql": sql("postgres", "SHOW server_version;"),
                "java": subprocess.check_output([args.java, "-version"], stderr=subprocess.STDOUT, text=True,
                                               timeout=10, creationflags=CREATE_NO_WINDOW).splitlines()}
    write_json(args.output / "manifest.json", manifest)
    write_json(args.output / "trace.json", trace)
    sql("postgres", f"CREATE DATABASE {db};")
    try:
        with application(db, max(args.caps), args, "stress") as (app, _):
            seed_database(db)
            stress(db, app, min(max(args.caps), 8), args)
            sql(db, f"""
                CREATE FUNCTION t18_delay_swipe() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN PERFORM pg_sleep({args.write_delay_ms / 1000}); RETURN NEW; END; $$;
                CREATE TRIGGER t18_delay_swipe BEFORE INSERT ON swipes
                FOR EACH ROW EXECUTE FUNCTION t18_delay_swipe();
            """)
        summaries = []
        for cap in args.caps:
            with application(db, cap, args, f"cap-{cap}") as (app, management):
                paired_trial(db, app, management, trace, mixed=True)  # Identical warm-up for both capacities.
                for run in range(1, args.repeats + 1):
                    for mode in ("read_only", "mixed") if run % 2 else ("mixed", "read_only"):
                        summary, raw, samples, final = paired_trial(db, app, management, trace, mode == "mixed")
                        summary = {"cap": cap, "run": run, "mode": mode, **summary}
                        summaries.append(summary)
                        write_json(args.output / f"cap-{cap}-run-{run}-{mode}.json", {"summary": summary, "requests": raw,
                                   "metrics": samples, "final": final})
                        write_json(args.output / "summary.json", summaries)
                        print(summary, flush=True)
        for cap in args.caps:
            if not all(row["rejected_swipes"] > 0 for row in summaries if row["cap"] == cap and row["mode"] == "mixed"):
                raise RuntimeError(f"Mixed trace did not demonstrate saturation for cap {cap}")
    finally:
        sql("postgres", f"DROP DATABASE {db} WITH (FORCE);")


if __name__ == "__main__":
    main()
