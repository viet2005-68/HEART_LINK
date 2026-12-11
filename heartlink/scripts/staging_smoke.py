"""Verify a local Heartlink image in a disposable Compose project."""

import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import time
from urllib.request import Request, urlopen


ROOT = Path(__file__).resolve().parents[1]
COMPOSE = ROOT / "docker-compose.staging.yml"


class Staging:
    def __init__(self, image, secret_dir):
        self.image = image
        self.project = "heartlink-t31-" + secrets.token_hex(6)
        self.secret_values = []
        self.env = {**os.environ, "HEARTLINK_STAGING_IMAGE": image}
        for name in ("DB_PASSWORD", "JWT_SECRET"):
            value = secrets.token_hex(32)
            path = secret_dir / name
            path.write_text(value, encoding="ascii")
            # The enclosing temporary directory is private. The containers mount only each file.
            path.chmod(0o444)
            self.secret_values.append(value)
            self.env[f"HEARTLINK_STAGING_{name}_FILE"] = str(path)

    def docker(self, *args, check=True, timeout=90):
        result = subprocess.run(["docker", *args], cwd=ROOT, env=self.env, capture_output=True,
                                text=True, encoding="utf-8", errors="replace", timeout=timeout)
        result.stdout = self.redact(result.stdout)
        result.stderr = self.redact(result.stderr)
        if check and result.returncode:
            raise RuntimeError(f"Docker command failed ({result.returncode}): {result.stderr[-1500:]}")
        return result

    def redact(self, value):
        for secret in self.secret_values:
            value = value.replace(secret, "[SECRET DETECTED]")
        return value

    def compose(self, *args, **options):
        return self.docker("compose", "--project-name", self.project, "--file", str(COMPOSE), *args, **options)

    def sql(self, query):
        self.compose("exec", "-T", "postgres", "psql", "-X", "-v", "ON_ERROR_STOP=1",
                     "-U", "heartlink_staging", "-d", "heartlink_staging", "-c", query)

    def readiness(self):
        result = self.compose("exec", "-T", "app", "wget", "-S", "-T", "6", "-O", "-",
                              "http://127.0.0.1:9091/actuator/health/readiness", check=False, timeout=12)
        match = re.search(r"HTTP/\S+ (\d{3})", result.stderr)
        return int(match.group(1)) if match else None

    def wait_for_readiness(self, status):
        deadline = time.monotonic() + 35
        actual = None
        while time.monotonic() < deadline:
            actual = self.readiness()
            if actual == status:
                return actual
            time.sleep(1)
        raise RuntimeError(f"Readiness expected HTTP {status}, last observed HTTP {actual}")


def expect(condition, message):
    if not condition:
        raise RuntimeError(message)


def http_smoke(base_url):
    steps = []

    def call(method, path, status, body=None, token=None):
        headers = {"Accept": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        if body is not None:
            headers["Content-Type"] = "application/json"
        request = Request(base_url + "/api/v1" + path, method=method, headers=headers,
                          data=json.dumps(body).encode() if body is not None else None)
        with urlopen(request, timeout=10) as response:
            expect(response.status == status, f"Unexpected status for {method} {path}")
            steps.append({"method": method, "path": path, "status": status})
            payload = response.read()
            return json.loads(payload) if payload else None

    actors = []
    for name in ("alice", "bob"):
        credentials = {"email": f"{name}@staging.example.test", "password": secrets.token_urlsafe(24)}
        account = call("POST", "/auth/register", 201, {**credentials, "name": name})
        login = call("POST", "/auth/login", 200, credentials)
        expect(login["access_token"] and login["refresh_token"], "Login did not issue both tokens")
        actors.append((account["id"], login["access_token"]))

    (alice, alice_token), (bob, bob_token) = actors
    candidates = call("GET", "/recommendations", 200, token=alice_token)
    expect([item["id"] for item in candidates["items"]] == [bob], "Recommendation did not return Bob")
    first = call("POST", "/swipes", 201, {"target_id": bob, "action": "like"}, alice_token)
    second = call("POST", "/swipes", 201, {"target_id": alice, "action": "like"}, bob_token)
    expect(not first["matched"] and second["matched"], "Reciprocal swipe did not create one match")
    match_id = second["match"]["id"]
    for _, token in actors:
        matches = call("GET", "/matches", 200, token=token)
        expect([item["id"] for item in matches["items"]] == [match_id], "Participant could not see the match")
    path = f"/matches/{match_id}/messages"
    message = call("POST", path, 201, {"content": "Staging smoke"}, alice_token)
    delta = call("GET", path + "?after=0", 200, token=bob_token)
    expect([item["id"] for item in delta["items"]] == [message["id"]]
           and delta["items"][0]["sender_id"] == alice, "Chat delta did not return the participant's message")
    return steps


def inspect_candidate(staging):
    image = json.loads(staging.docker("image", "inspect", staging.image).stdout)[0]
    expect(image["Config"]["User"] == "10001:10001", "Candidate is not configured for the expected non-root user")
    expect(all(entry.split("=", 1)[0] not in ("DB_PASSWORD", "POSTGRES_PASSWORD", "JWT_SECRET")
               for entry in image["Config"]["Env"]), "Candidate bakes in a credential environment variable")
    revision = image["Config"].get("Labels", {}).get("org.opencontainers.image.revision", "")
    expect(bool(re.fullmatch(r"[0-9a-f]{40}", revision)), "Candidate needs the full commit SHA label")
    expect(staging.image.endswith(":" + revision) or staging.image == image["Id"],
           "Candidate tag must match its commit SHA")
    return image, revision


def smoke(staging, report):
    image, revision = inspect_candidate(staging)
    report.update({"image": staging.image, "image_id": image["Id"], "repo_digests": image.get("RepoDigests") or [],
                   "revision": revision, "platform": f"{image['Os']}/{image['Architecture']}"})
    report["state"] = "compose configuration"
    config = staging.compose("config", "--format", "json").stdout
    expect("[SECRET DETECTED]" not in config, "Compose config exposed a secret")
    services = json.loads(config)["services"]
    expect(not services["postgres"].get("ports"), "PostgreSQL has a host port")
    expect(all(port.get("host_ip") == "127.0.0.1" and port["target"] == 8080 for port in services["app"]["ports"]),
           "Unexpected application port publish")
    report["postgres_image"] = services["postgres"]["image"]

    report["state"] = "startup with missing JWT secret"
    staging.compose("up", "-d", "--wait", "--wait-timeout", "55", "postgres")
    missing = staging.compose("run", "--rm", "--no-deps", "-e", "JWT_SECRET=", "app", check=False)
    expect(missing.returncode != 0 and "must contain at least 32 UTF-8 bytes" in missing.stdout + missing.stderr,
           "Application did not fail startup on the missing JWT secret")
    expect("[SECRET DETECTED]" not in missing.stdout + missing.stderr, "Missing-secret probe logged credentials")
    report["missing_jwt_exit"] = missing.returncode

    report["state"] = "ready with migrated database"
    staging.compose("up", "-d", "--wait", "--wait-timeout", "85", "app", timeout=110)
    report["readiness_with_db"] = staging.wait_for_readiness(200)
    host = staging.compose("port", "app", "8080").stdout.strip()
    expect(bool(re.fullmatch(r"127\.0\.0\.1:\d+", host)), "Unexpected host for the staging API")
    report["http_requests"] = http_smoke("http://" + host)

    report["state"] = "readiness DB outage and recovery"
    staging.compose("stop", "postgres")
    report["readiness_without_db"] = staging.wait_for_readiness(503)
    staging.compose("up", "-d", "--wait", "--wait-timeout", "55", "postgres")
    report["readiness_after_recovery"] = staging.wait_for_readiness(200)

    report["state"] = "startup with schema drift"
    staging.compose("stop", "app")
    staging.sql("ALTER INDEX idx_messages_match_id RENAME TO t31_missing_expected_index")
    try:
        drift = staging.compose("run", "--rm", "--no-deps", "app", check=False)
        expect(drift.returncode != 0 and "SchemaDriftException" in drift.stdout + drift.stderr,
               "Application did not reject the drifted schema on startup")
        expect("[SECRET DETECTED]" not in drift.stdout + drift.stderr, "Drift probe logged credentials")
        report["schema_drift_exit"] = drift.returncode
    finally:
        staging.sql("ALTER INDEX t31_missing_expected_index RENAME TO idx_messages_match_id")
    staging.compose("up", "-d", "--wait", "--wait-timeout", "85", "app", timeout=110)
    report["readiness_after_schema_restore"] = staging.wait_for_readiness(200)

    report["state"] = "credential exposure checks"
    logs = staging.compose("logs", "--no-color").stdout
    metadata = staging.docker("image", "inspect", staging.image).stdout
    layers = staging.docker("history", "--no-trunc", staging.image).stdout
    expect("[SECRET DETECTED]" not in logs + metadata + layers, "Credentials appeared in logs or image metadata")
    report["state"] = "cleanup"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", required=True, help="Local candidate tag or image ID")
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    report = {"started_at": datetime.now(timezone.utc).isoformat(), "state": "image validation"}
    with tempfile.TemporaryDirectory(prefix="heartlink-t31-") as temp:
        directory = Path(temp)
        staging = Staging(args.image, directory)
        try:
            smoke(staging, report)
        except Exception as error:
            report["error"] = staging.redact(str(error))
            raise SystemExit(f"Staging failed during {report['state']}: {report['error']}") from None
        finally:
            try:
                staging.compose("down", "--volumes", "--remove-orphans")
                report["cleanup"] = "passed"
                if report["state"] == "cleanup":
                    report["state"] = "passed"
            except Exception as error:
                report["cleanup"] = staging.redact(str(error))
                raise SystemExit(f"Staging cleanup failed: {report['cleanup']}") from None
            finally:
                # Required for removal of read-only files on Windows.
                for path in directory.iterdir():
                    path.chmod(0o600)
                (args.output / "smoke.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(f"Staging smoke passed: {report['image_id']}")


if __name__ == "__main__":
    main()
