#!/usr/bin/env python3
"""
Heartlink T12 — Session-resumable recommendation client & benchmark helper.

Key invariants enforced by this client:
1. NEVER derives a resume checkpoint from MAX(target_id) in swipe history
   (doing so skips unswiped gaps when swipe history is sparse or out-of-order).
2. Persists `pending` (fetched-but-not-yet-swiped profiles) together with the
   server-issued opaque `next_cursor` so pausing mid-page never drops unswiped IDs.
3. Separately records and reports `cold_start` (`cursor` omitted) versus `resume`
   (`cursor=<next_cursor>`) request latencies, keeping resume gains distinct from
   cold-start O(H_prefix) behavior.
"""

from __future__ import annotations

import argparse
import json
import statistics
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple


HttpTransport = Callable[[str, str, Optional[Dict[str, Any]]], Tuple[int, Dict[str, Any], float]]


def make_urllib_transport(base_url: str, bearer_token: str, timeout_sec: float = 10.0) -> HttpTransport:
    root = base_url.rstrip("/")

    def _call(method: str, path: str, body: Optional[Dict[str, Any]] = None) -> Tuple[int, Dict[str, Any], float]:
        headers = {
            "Authorization": f"Bearer {bearer_token}",
            "Accept": "application/json",
        }
        payload = None
        if body is not None:
            payload = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json"

        req = urllib.request.Request(root + path, data=payload, headers=headers, method=method)
        t0 = time.perf_counter()
        try:
            with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
                raw = resp.read().decode("utf-8")
                elapsed_ms = (time.perf_counter() - t0) * 1000.0
                return resp.status, (json.loads(raw) if raw else {}), elapsed_ms
        except urllib.error.HTTPError as err:
            raw = err.read().decode("utf-8", errors="replace")
            elapsed_ms = (time.perf_counter() - t0) * 1000.0
            parsed = json.loads(raw) if raw.strip().startswith("{") else {"raw": raw}
            raise RuntimeError(f"HTTP {err.code} on {method} {path}: {parsed} ({elapsed_ms:.2f} ms)") from err

    return _call


class RecommendationResumeSession:
    SCHEMA_VERSION = 1

    def __init__(
        self,
        user_id: int,
        state_file: Path,
        transport: HttpTransport,
        page_size: int = 20,
    ) -> None:
        if page_size < 1 or page_size > 50:
            raise ValueError("page_size must be between 1 and 50")
        self.user_id = user_id
        self.state_file = state_file
        self.transport = transport
        self.page_size = page_size

        self.pending: List[Dict[str, Any]] = []
        self.next_cursor: Optional[str] = None
        self.initialized: bool = False
        self.exhausted: bool = False
        self.cold_latencies_ms: List[float] = []
        self.resume_latencies_ms: List[float] = []

        if self.state_file.exists():
            self._load()

    def _load(self) -> None:
        data = json.loads(self.state_file.read_text(encoding="utf-8"))
        if data.get("schema_version") != self.SCHEMA_VERSION:
            raise ValueError(f"Unsupported session state schema_version: {data.get('schema_version')}")
        if data.get("user_id") != self.user_id:
            raise ValueError(
                f"Session state belongs to user_id={data.get('user_id')}, expected user_id={self.user_id}"
            )
        self.pending = list(data.get("pending", []))
        self.next_cursor = data.get("next_cursor")
        self.initialized = bool(data.get("initialized", False))
        self.exhausted = bool(data.get("exhausted", False))
        self.cold_latencies_ms = list(data.get("cold_latencies_ms", []))
        self.resume_latencies_ms = list(data.get("resume_latencies_ms", []))

    def save(self) -> None:
        self.state_file.parent.mkdir(parents=True, exist_ok=True)
        payload = {
            "schema_version": self.SCHEMA_VERSION,
            "user_id": self.user_id,
            "pending_ids": [item["id"] for item in self.pending],
            "pending": self.pending,
            "next_cursor": self.next_cursor,
            "initialized": self.initialized,
            "exhausted": self.exhausted,
            "cold_latencies_ms": [round(x, 3) for x in self.cold_latencies_ms],
            "resume_latencies_ms": [round(x, 3) for x in self.resume_latencies_ms],
        }
        self.state_file.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    def _fetch_next_page(self) -> None:
        if self.exhausted:
            return
        params: Dict[str, Any] = {"limit": self.page_size}
        is_cold = not self.initialized or self.next_cursor is None
        if not is_cold and self.next_cursor is not None:
            params["cursor"] = self.next_cursor

        query = urllib.parse.urlencode(params)
        status, body, elapsed_ms = self.transport("GET", f"/api/v1/recommendations?{query}", None)
        if status != 200:
            raise RuntimeError(f"Unexpected status {status}: {body}")

        if is_cold:
            self.cold_latencies_ms.append(elapsed_ms)
        else:
            self.resume_latencies_ms.append(elapsed_ms)

        existing_pending_ids = {item["id"] for item in self.pending}
        for item in body.get("items", []):
            if item["id"] != self.user_id and item["id"] not in existing_pending_ids:
                self.pending.append(item)
                existing_pending_ids.add(item["id"])

        self.initialized = True
        self.next_cursor = body.get("next_cursor")
        if self.next_cursor is None:
            self.exhausted = True
        self.save()

    def consume_profiles(
        self,
        max_items: int,
        swipe_action: Optional[str] = None,
        skip_predicate: Optional[Callable[[Dict[str, Any]], bool]] = None,
    ) -> List[Dict[str, Any]]:
        """
        Consumes up to `max_items` profiles, draining buffered `pending` items first before
        requesting subsequent cursor pages. Unconsumed items remain in `pending` on disk.
        If `skip_predicate(item)` returns True, the item is kept in `pending` for a future session.
        """
        consumed: List[Dict[str, Any]] = []
        deferred: List[Dict[str, Any]] = []

        while len(consumed) < max_items:
            if not self.pending and not self.exhausted:
                self._fetch_next_page()
            if not self.pending:
                break

            candidate = self.pending.pop(0)
            if skip_predicate is not None and skip_predicate(candidate):
                deferred.append(candidate)
                continue

            if swipe_action is not None:
                self.transport(
                    "POST",
                    "/api/v1/swipes",
                    {"target_id": candidate["id"], "action": swipe_action},
                )
            consumed.append(candidate)
            self.save()

        if deferred:
            self.pending = deferred + self.pending
            self.save()

        return consumed

    def summary(self) -> Dict[str, Any]:
        return {
            "user_id": self.user_id,
            "pending_count": len(self.pending),
            "pending_ids": [item["id"] for item in self.pending],
            "next_cursor": self.next_cursor,
            "exhausted": self.exhausted,
            "cold_start": {
                "requests": len(self.cold_latencies_ms),
                "median_ms": round(statistics.median(self.cold_latencies_ms), 3) if self.cold_latencies_ms else None,
                "latencies_ms": [round(x, 3) for x in self.cold_latencies_ms],
                "note": "Cold-start (no cursor) still scans past contiguous prefix swipe history O(H_prefix).",
            },
            "resume": {
                "requests": len(self.resume_latencies_ms),
                "median_ms": round(statistics.median(self.resume_latencies_ms), 3) if self.resume_latencies_ms else None,
                "latencies_ms": [round(x, 3) for x in self.resume_latencies_ms],
                "note": "Cursor resume seeks directly to u.id > afterId AND s.target_id > afterId.",
            },
        }


def run_self_test() -> None:
    """Offline deterministic test of pending-ID retention, sparse history, and cold-vs-resume split."""
    viewer_id = 5
    swiped_ids = {2, 50}  # Sparse history including high target_id=50 (MAX(target_id) trap!)
    all_users = [{"id": uid, "name": f"User {uid}", "bio": f"Bio {uid}"} for uid in range(1, 21)]

    def fake_transport(method: str, path: str, body: Optional[Dict[str, Any]]) -> Tuple[int, Dict[str, Any], float]:
        if method == "POST" and path == "/api/v1/swipes":
            assert body is not None
            swiped_ids.add(int(body["target_id"]))
            return 201, {"swipe_id": len(swiped_ids), "matched": False, "match": None}, 0.4
        if method == "GET" and path.startswith("/api/v1/recommendations"):
            parsed = urllib.parse.urlparse(path)
            qs = urllib.parse.parse_qs(parsed.query)
            limit = int(qs["limit"][0])
            after_id = 0
            is_cold = "cursor" not in qs
            if not is_cold:
                token = qs["cursor"][0]
                assert token.startswith("v1:rec:5:")
                after_id = int(token.split(":")[-1])
            eligible = [
                u for u in all_users if u["id"] > after_id and u["id"] != viewer_id and u["id"] not in swiped_ids
            ]
            has_more = len(eligible) > limit
            items = eligible[:limit]
            next_cur = f"v1:rec:{viewer_id}:{items[-1]['id']}" if has_more else None
            return 200, {"items": items, "next_cursor": next_cur}, (8.5 if is_cold else 0.2)
        raise AssertionError(f"Unexpected call {method} {path}")

    with tempfile.TemporaryDirectory() as tmp:
        state_path = Path(tmp) / "session_state.json"

        # Session 1: page_size=6 -> fetches [1, 3, 4, 6, 7, 8] (skips swiped=2 and self=5), consumes only 2 -> 4 pending!
        s1 = RecommendationResumeSession(viewer_id, state_path, fake_transport, page_size=6)
        first_two = s1.consume_profiles(2, swipe_action="pass")
        assert [p["id"] for p in first_two] == [1, 3]
        assert [p["id"] for p in s1.pending] == [4, 6, 7, 8]

        # Session 2: reload from disk -> must serve pending [4, 6, 7, 8] FIRST, then resume via cursor through 20
        s2 = RecommendationResumeSession(viewer_id, state_path, fake_transport, page_size=6)
        rest = s2.consume_profiles(50, swipe_action="like")
        visited_ids = [p["id"] for p in first_two] + [p["id"] for p in rest]
        expected_ids = [uid for uid in range(1, 21) if uid not in {2, 5}]
        assert visited_ids == expected_ids, f"Expected {expected_ids}, got {visited_ids}"

        report = s2.summary()
        assert report["exhausted"] is True
        assert report["pending_count"] == 0
        assert report["cold_start"]["requests"] == 1
        assert report["resume"]["requests"] == 2
        print(json.dumps({"self_test": "PASSED", "summary": report}, indent=2))


def main() -> int:
    parser = argparse.ArgumentParser(description="Heartlink T12 session-resumable recommendation client")
    parser.add_argument("--self-test", action="store_true", help="Run deterministic offline self-test and exit")
    parser.add_argument("--base-url", default="http://localhost:8080", help="Heartlink API base URL")
    parser.add_argument("--token", help="Bearer JWT access token for the current user")
    parser.add_argument("--user-id", type=int, help="Authenticated user ID owning the state file")
    parser.add_argument("--state-file", type=Path, help="Path to persist pending IDs and next_cursor JSON")
    parser.add_argument("--page-size", type=int, default=20, help="GET /api/v1/recommendations limit (1..50)")
    parser.add_argument("--consume", type=int, default=20, help="Number of profiles to consume in this session")
    parser.add_argument("--swipe-action", choices=["like", "pass"], help="Optional swipe action to POST per consumed item")
    args = parser.parse_args()

    if args.self_test:
        run_self_test()
        return 0

    if not args.token or args.user_id is None or args.state_file is None:
        parser.error("--token, --user-id, and --state-file are required unless --self-test is set")

    transport = make_urllib_transport(args.base_url, args.token)
    session = RecommendationResumeSession(
        user_id=args.user_id,
        state_file=args.state_file,
        transport=transport,
        page_size=args.page_size,
    )
    consumed = session.consume_profiles(args.consume, swipe_action=args.swipe_action)
    output = {
        "consumed_count": len(consumed),
        "consumed_ids": [p["id"] for p in consumed],
        "session": session.summary(),
    }
    print(json.dumps(output, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())

