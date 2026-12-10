"""T25 local paired benchmark; Python + psutil + psql + two prebuilt jars.

Creates and drops only uniquely named heartlink_t25_* databases. No shared DB reset.
"""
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
import platform
import random
import socket
import shutil
import subprocess
import threading
import time
import psutil
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import uuid4

SECRET = b"heartlink-disposable-t25-benchmark-secret"
SEED = 20261210
NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)


def save(path, value):
    path.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")


def digest(path):
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def jwt(user):
    def enc(value):
        return base64.urlsafe_b64encode(value).rstrip(b"=")
    payload = enc(b'{"alg":"HS256"}') + b"." + enc(json.dumps(
        {"sub": str(user), "iat": int(time.time()), "exp": int(time.time()) + 7200}).encode())
    return (payload + b"." + enc(hmac.digest(SECRET, payload, "sha256"))).decode()


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class Benchmark:
    def __init__(self, args):
        self.args = args
        self.rows = []
        self.summaries = []
        self.tokens = {i: jwt(i) for i in range(1, 200001)}

    def sql(self, db, statement):
        result = subprocess.run([self.args.psql, "-X", "-qAt", "-v", "ON_ERROR_STOP=1",
                                 "-h", "127.0.0.1", "-p", str(self.args.pg_port),
                                 "-U", self.args.pg_user, "-d", db], input=statement,
                                text=True, capture_output=True, timeout=90, creationflags=NO_WINDOW)
        if result.returncode:
            raise RuntimeError(result.stderr)
        return result.stdout.strip()

    def request(self, port, path, user=1, body=None, record=None):
        headers = {"Authorization": "Bearer " + self.tokens[user]}
        data = None if body is None else json.dumps(body).encode()
        if data is not None:
            headers["Content-Type"] = "application/json"
        start = time.perf_counter()
        error = None
        try:
            try:
                response = urlopen(Request(f"http://127.0.0.1:{port}" + path, data=data,
                                           headers=headers), timeout=15)
            except HTTPError as exc:
                response = exc
            with response:
                status, raw = response.status, response.read()
            value = json.loads(raw) if raw else {}
        except Exception as exc:
            status, value, error = 0, {}, type(exc).__name__
        if record is not None:
            self.rows.append({**record, "status": status, "error": error,
                              "latency_ms": (time.perf_counter() - start) * 1000,
                              "response_class": classify(status)})
        return status, value

    @contextmanager
    def app(self, label, jar):
        db = "heartlink_t25_" + uuid4().hex[:12]
        self.sql("postgres", f"CREATE DATABASE {db};")
        port, management = free_port(), free_port()
        log = (self.args.output / f"{label}-app.log").open("w", encoding="utf-8")
        process = None
        try:
            process = subprocess.Popen(["java", "-Xms128m", "-Xmx512m", "-jar", str(jar),
                f"--server.port={port}", "--server.address=127.0.0.1",
                f"--management.server.port={management}", "--management.server.address=127.0.0.1",
                f"--spring.datasource.url=jdbc:postgresql://127.0.0.1:{self.args.pg_port}/{db}",
                f"--spring.datasource.username={self.args.pg_user}", "--spring.datasource.password=test",
                "--spring.datasource.hikari.maximum-pool-size=10", "--app.jwt.secret=" + SECRET.decode(),
                "--app.traffic.rate-limit.enabled=false", "--app.traffic.swipe-admission.maximum-in-flight=8"],
                env={**os.environ, "SPRING_PROFILES_ACTIVE": ""}, stdout=log,
                stderr=subprocess.STDOUT, creationflags=NO_WINDOW)
            self.process = psutil.Process(process.pid)
            for _ in range(240):
                if process.poll() is not None:
                    raise RuntimeError(f"{label} exited; inspect app log")
                try:
                    with urlopen(f"http://127.0.0.1:{port}/api/v1/users/me", timeout=1):
                        pass
                    break
                except HTTPError:
                    break
                except OSError:
                    time.sleep(.25)
            else:
                raise RuntimeError("App startup timeout")
            self.sql(db, """
                INSERT INTO users(id,email,password_hash,name,bio,created_at)
                SELECT id,'t25-'||id||'@example.test','unused','User '||id,'Fixture',now()
                FROM generate_series(1,200000) id;
                SELECT setval(pg_get_serial_sequence('users','id'),200000);
            """)
            yield db, port
        finally:
            if process:
                process.terminate()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
            log.close()
            self.sql("postgres", f"DROP DATABASE {db} WITH (FORCE);")

    def reset(self, db, phase2):
        if not db.startswith("heartlink_t25_"):
            raise RuntimeError("Refusing to reset non-benchmark database")
        tables = "notifications,messages,matches,swipes"
        if phase2:
            tables += ",swipe_idempotency_keys"
        self.sql(db, f"TRUNCATE {tables} RESTART IDENTITY;" + """
            INSERT INTO matches(user_a_id,user_b_id,status,created_at) VALUES(1,2,'ACTIVE',now());
            INSERT INTO messages(match_id,sender_id,content,created_at)
            SELECT 1,1,'Fixture '||id,now() FROM generate_series(1,60) id;
            ANALYZE;
        """)

    def timed(self, label, run, case, port, operation, workers=4):
        def window(seconds, record):
            start = time.perf_counter()
            def worker(worker_id):
                index = 0
                while time.perf_counter() - start < seconds:
                    user, path, body, kind = operation(worker_id, index)
                    meta = {"version": label, "run": run, "case": case, "kind": kind,
                            "worker": worker_id, "index": index} if record else None
                    self.request(port, path, user, body, meta)
                    index += 1
            with ThreadPoolExecutor(workers) as pool:
                list(pool.map(worker, range(workers)))
            return time.perf_counter() - start
        # Warm each route; writes use a separate identity range and never consume measured pairs.
        until = time.perf_counter()+self.args.warmup
        warm_index = 0
        while time.perf_counter()<until:
            user,path,body,_ = operation(0,0)
            if body is not None:
                user,body = 190000+warm_index%1000,{"target_id":191001,"action":"pass"}
            self.request(port,path,user,body)
            warm_index += 1
        before_cpu = sum(self.process.cpu_times()[:2])
        elapsed = window(self.args.duration, True)
        if elapsed>self.args.duration+max(5,self.args.duration*.25):
            raise RuntimeError(f"Measurement interrupted ({elapsed:.1f}s); do not use this window")
        resources = {"cpu_seconds":sum(self.process.cpu_times()[:2])-before_cpu,
                     "rss_end_bytes":self.process.memory_info().rss}
        save(self.args.output/f"{label}-{run}-{case}-resources.json",resources)
        self.summarize(label, run, case, elapsed)

    def summarize(self, label, run, case, elapsed):
        rows = [r for r in self.rows if (r["version"], r["run"], r["case"]) == (label, run, case)]
        for kind in sorted({r["kind"] for r in rows}):
            subset = [r for r in rows if r["kind"] == kind]
            latency = sorted(r["latency_ms"] for r in subset)
            self.summaries.append({"version": label, "run": run, "case": case, "kind": kind,
                "requests": len(subset), "seconds": elapsed,
                "successful_rps": sum(200 <= r["status"] < 300 for r in subset) / elapsed,
                "p95_ms": latency[math.ceil(.95 * len(latency))-1],
                "status_counts": dict(Counter(str(r["status"]) for r in subset))})
        self.flush()
        print(label, run, case, self.summaries[-1], flush=True)

    def correctness(self, db, port, label, run):
        jobs = [(100+2*i,101+2*i) for i in range(1000)]
        trace = [(a,b) for a,b in jobs for a,b in ((a,b),(b,a),(a,b))]
        random.Random(SEED+run).shuffle(trace)
        start = time.perf_counter()
        def call(pair):
            a,b = pair
            return self.request(port, "/api/v1/swipes", a, {"target_id": b,"action":"like"},
                                {"version":label,"run":run,"case":"correctness","kind":"swipe"})[0]
        with ThreadPoolExecutor(8) as pool:
            codes = Counter(pool.map(call, trace))
        counts = self.sql(db, """SELECT
            (SELECT count(*) FROM swipes),
            (SELECT count(*) FROM matches WHERE id<>1),
            (SELECT count(*) FROM notifications),
            (SELECT count(*) FROM matches m WHERE id<>1 AND
              (SELECT count(*) FROM notifications n WHERE n.match_id=m.id)<>2);""")
        save(self.args.output/f"{label}-{run}-invariants.json", {"counts":counts,"status_counts":dict(codes)})
        if counts != "2000|1000|2000|0" or codes != {201:2000,409:1000}:
            raise RuntimeError(f"Invariant failed: {counts}, {codes}")
        self.summarize(label,run,"correctness",time.perf_counter()-start)

    def chat(self, db, port, label, run, phase2):
        """20 idle consumers; Phase 1 polls every 2s; Phase 2 uses 20 SSE streams.
        Only consumer user 2 receives the ten measured messages. Others stay idle.
        """
        self.sql(db, """TRUNCATE notifications,messages,matches RESTART IDENTITY;
            INSERT INTO matches(user_a_id,user_b_id,status,created_at)
            SELECT 1,id,'ACTIVE',now() FROM generate_series(2,21) id;""")
        stop = threading.Event()
        ready = [threading.Event() for _ in range(20)]
        seen, sent, errors = {}, {}, []
        def consumer(index):
            user = index+2
            try:
                if phase2:
                    stream = urlopen(Request(f"http://127.0.0.1:{port}/api/v1/notifications/stream",
                        headers={"Authorization":"Bearer "+self.tokens[user]}), timeout=20)
                    ready[index].set()
                    with stream:
                        for line in stream:
                            if stop.is_set():
                                break
                            if line.startswith(b"data:"):
                                data = json.loads(line[5:])
                                if "message_id" in data:
                                    seen[data["message_id"]] = time.perf_counter()
                else:
                    ready[index].set()
                    while not stop.is_set():
                        path = f"/api/v1/matches/{index+1}/messages"
                        code, value = self.request(port,path,user,record={"version":label,"run":run,
                            "case":"idle_chat","kind":"poll"})
                        for message in value.get("items",[]):
                            seen.setdefault(message["id"],time.perf_counter())
                        if code != 200:
                            errors.append(str(code))
                        stop.wait(2)
            except Exception as exc:
                if not stop.is_set():
                    errors.append(repr(exc))
        with ThreadPoolExecutor(20) as pool:
            futures = [pool.submit(consumer,i) for i in range(20)]
            try:
                if not all(flag.wait(15) for flag in ready):
                    raise RuntimeError("SSE consumer startup failed")
                start = time.perf_counter()
                time.sleep(2)
                for index in range(10):
                    before = time.perf_counter()
                    code, value = self.request(port,"/api/v1/matches/1/messages",1,{"content":f"T25 {index}"},
                        {"version":label,"run":run,"case":"idle_chat","kind":"send"})
                    if code != 201:
                        raise RuntimeError(f"Send failed: {code}")
                    sent[value["id"]] = before
                    time.sleep(.1)
                time.sleep(3)
                observation = time.perf_counter()-start
            finally:
                stop.set()
            # SSE heartbeat releases idle readers within 15 seconds; sockets have 20s timeout.
            for future in futures:
                future.result(timeout=25)
        delays = [(seen[mid]-at)*1000 for mid,at in sent.items() if mid in seen]
        save(self.args.output/f"{label}-{run}-chat.json", {"consumer_count":20,
            "observation_seconds":observation,"sent":len(sent),"received":len(delays),
            "delays_ms":delays,"errors":errors,"sse_handshakes":20 if phase2 else 0,
            "note":"20 chat pollers vs 20 SSE streams; loopback synthetic model"})
        if errors or len(delays) != 10:
            raise RuntimeError(f"Chat delivery failed: {errors}, {len(delays)}/10")
        self.summarize(label,run,"idle_chat",observation)

    def flush(self):
        save(self.args.output/"raw_requests.json",self.rows)
        save(self.args.output/"summary.json",self.summaries)

    def run(self):
        versions = [("phase1",self.args.baseline_jar,self.args.baseline_ref),
                    ("phase2",self.args.phase2_jar,self.args.phase2_ref)]
        if self.args.reuse_phase1:
            source = self.args.reuse_phase1
            old_env = json.loads((source/"env.json").read_text())
            new_env = json.loads((self.args.output/"env.json").read_text())
            for key in ("jar_sha256","dataset_users","postgres","postgres_settings","java","heap","hikari_pool"):
                if old_env[key]!=new_env[key]:
                    raise RuntimeError(f"Cannot reuse baseline: {key} differs")
            old_raw = json.loads((source/"raw_requests.json").read_text())
            self.rows = [r for r in old_raw if r["version"]=="phase1"]
            self.summaries = [r for r in json.loads((source/"summary.json").read_text()) if r["version"]=="phase1"]
            for run in range(1,self.args.repeats+1):
                cases = {r["case"] for r in self.summaries if r["run"]==run}
                if cases!={"correctness","recommendation_cold_h20000","uniform","hot","read_only","mixed","idle_chat"}:
                    raise RuntimeError("Incomplete baseline")
            for row in self.summaries:
                if row["case"] not in ("correctness","idle_chat") and not (
                        self.args.duration<=row["seconds"]<=self.args.duration+5):
                    raise RuntimeError("Invalid baseline measurement duration")
            for path in source.glob("phase1-*.json"):
                shutil.copyfile(path,self.args.output/path.name)
            save(self.args.output/"baseline_provenance.json",{
                "source":str(source),"raw_sha256":digest(source/"raw_requests.json"),
                "summary_sha256":digest(source/"summary.json"),"original_environment":old_env,
                "reason":"Baseline completed; Phase 2 interrupted by host pause and rerun separately"})
            versions = versions[1:]
        for label, jar, ref in versions:
            with self.app(label,jar) as (db,port):
                phase2 = label == "phase2"
                for run in range(1,self.args.repeats+1):
                    self.reset(db,phase2)
                    self.correctness(db,port,label,run)
                    self.reset(db,phase2)
                    self.sql(db,"""INSERT INTO swipes(swiper_id,target_id,action,created_at)
                        SELECT 3,id,'PASS',now() FROM generate_series(4,20003) id; ANALYZE swipes;""")
                    path = "/api/v1/recommendations?limit=20"
                    self.timed(label,run,"recommendation_cold_h20000",port,
                               lambda w,i:(3,path,None,"read"))
                    code, page = self.request(port,path,3)
                    ids = [p["id"] for p in page["items"]]
                    if code != 200 or len(ids)!=20 or any(uid==3 or 4<=uid<=20003 for uid in ids):
                        raise RuntimeError("Recommendation correctness failed")
                    if phase2:
                        cursor = page["next_cursor"]
                        self.timed(label,run,"recommendation_resume_h20000",port,
                                   lambda w,i:(3,path+"&cursor="+cursor,None,"read"))
                        code, resumed = self.request(port,path+"&cursor="+cursor,3)
                        if code!=200 or any(p["id"]<=ids[-1] for p in resumed["items"]):
                            raise RuntimeError("Resume result failed ordered-page validation")
                        resume_sql = f"SELECT u.id,u.name,u.bio FROM users u WHERE u.id>{ids[-1]} " + \
                            f"AND u.id<>3 AND NOT EXISTS(SELECT 1 FROM swipes s WHERE s.swiper_id=3 " + \
                            f"AND s.target_id>{ids[-1]} AND s.target_id=u.id) ORDER BY u.id LIMIT 21"
                        save(self.args.output/f"{label}-{run}-resume-plan.json",json.loads(
                            self.sql(db,"EXPLAIN(ANALYZE,BUFFERS,FORMAT JSON) "+resume_sql)))
                    projection = "u.id,u.name,u.bio" if phase2 else "u.*"
                    query = f"SELECT {projection} FROM users u WHERE u.id<>3 AND NOT EXISTS " + \
                        "(SELECT 1 FROM swipes s WHERE s.swiper_id=3 AND s.target_id=u.id) ORDER BY u.id LIMIT 21"
                    plan = self.sql(db,"EXPLAIN(ANALYZE,BUFFERS,FORMAT JSON) "+query)
                    save(self.args.output/f"{label}-{run}-cold-plan.json",json.loads(plan))
                    for case in ("uniform","hot","read_only","mixed"):
                        self.reset(db,phase2)
                        def operation(w,i):
                            if case == "read_only" or (case == "mixed" and w<4):
                                return 1,"/api/v1/matches/1/messages",None,"chat_read"
                            if i >= 20000:
                                raise RuntimeError("Write trace exhausted; shorten duration")
                            user = 5000+w*20000+i
                            target = 199000 if case != "uniform" else 199000+i%1000
                            return user,"/api/v1/swipes",{"target_id":target,"action":"like"},"swipe"
                        self.timed(label,run,case,port,operation,4 if case=="read_only" else 8)
                    self.reset(db,phase2)
                    self.chat(db,port,label,run,phase2)


def classify(status):
    special = {201:"created_201",409:"conflict_409",429:"rate_limited_429",503:"unavailable_503"}
    return special.get(status, "other_2xx" if 200<=status<300 else "other_4xx" if 400<=status<500
                       else "other_5xx" if status>=500 else "timeout_or_exception")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("baseline-jar","phase2-jar","output"):
        parser.add_argument("--"+name,type=Path,required=True)
    parser.add_argument("--baseline-ref",required=True)
    parser.add_argument("--phase2-ref",required=True)
    parser.add_argument("--psql",default="psql")
    parser.add_argument("--pg-port",type=int,default=55432)
    parser.add_argument("--pg-user",default="postgres")
    parser.add_argument("--repeats",type=int,default=3)
    parser.add_argument("--duration",type=float,default=30)
    parser.add_argument("--warmup",type=float,default=5)
    parser.add_argument("--reuse-phase1",type=Path)
    args = parser.parse_args()
    if args.repeats < 3 or args.duration < 5:
        parser.error("Reportable run requires >=3 repeats and >=5 seconds/case")
    args.output.mkdir(parents=True,exist_ok=False)
    bench = Benchmark(args)
    manifest = {"seed":SEED,"platform":platform.platform(),"python":platform.python_version(),
        "cpu_count":os.cpu_count(),"memory_bytes":psutil.virtual_memory().total,
        "psutil_version":psutil.__version__,"postgres":bench.sql("postgres","SELECT version();"),
        "postgres_settings":{k:bench.sql("postgres","SHOW "+k) for k in
                             ("max_connections","shared_buffers","synchronous_commit")},
        "dataset_users":200000,"correctness_pairs_per_run":1000,"measured_workers":8,
        "java":subprocess.check_output(["java","-version"],stderr=subprocess.STDOUT,text=True),
        "arguments":{k:str(v) if isinstance(v,Path) else v for k,v in vars(args).items()},
        "jar_sha256":{"phase1":digest(args.baseline_jar),"phase2":digest(args.phase2_jar)},
        "runner_sha256":digest(Path(__file__)),"heap":"128m/512m","hikari_pool":10,
        "rate_limit":"disabled ablation in both; phase2 admission enabled cap8",
        "limitations":["Sequential versions, loopback load generator shares host",
                        "Synthetic JWT fixtures, no login cost", "CPU/RSS sampled for app only, not DB/client",
                        "Sequential route warm-up; closed-loop clients; no production SLA"],
        "evidence_level":"paired_local" if args.duration>=30 and args.warmup>=5 else "pilot_only"}
    save(args.output/"env.json",manifest)
    try:
        bench.run()
    finally:
        bench.flush()
        save(args.output/"evidence_manifest.json", {p.name:digest(p) for p in args.output.iterdir()
                                                   if p.is_file() and p.name!="evidence_manifest.json"})
    unexpected = [r for r in bench.rows if r["status"] not in (200,201,409,429,503)]
    print(f"Data collection complete; {len(unexpected)} unexpected responses retained for T26 review",flush=True)


if __name__ == "__main__":
    main()
