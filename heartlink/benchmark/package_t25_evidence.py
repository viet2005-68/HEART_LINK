"""Validate T25 raw/summary reconciliation, then preserve a portable evidence bundle."""
import argparse
from collections import Counter
import csv
import gzip
import hashlib
import json
import math
from pathlib import Path
import re
import shutil
import statistics


def canonicalize(destination):
    """Use LF for Git text files so manifest hashes survive Windows/Linux checkout."""
    (destination/".gitattributes").write_text(
        "*.json text eol=lf\n*.csv text eol=lf\n*.gz binary\n.gitattributes text eol=lf\n",newline="\n")
    for path in destination.iterdir():
        if path.suffix in (".json", ".csv"):
            path.write_bytes(path.read_bytes().replace(b"\r\n",b"\n"))
    hashes = {}
    for path in destination.iterdir():
        if path.name=="evidence_manifest.json":
            continue
        with path.open("rb") as file:
            hashes[path.name]=hashlib.file_digest(file,"sha256").hexdigest()
    (destination/"evidence_manifest.json").write_text(json.dumps(hashes,indent=2)+"\n",newline="\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source",type=Path)
    parser.add_argument("destination",type=Path)
    parser.add_argument("--verification-log",type=Path)
    args = parser.parse_args()
    manifest = json.loads((args.source/"evidence_manifest.json").read_text())
    for name, expected in manifest.items():
        with (args.source/name).open("rb") as file:
            assert hashlib.file_digest(file,"sha256").hexdigest()==expected, name
    rows = json.loads((args.source/"raw_requests.json").read_text())
    summary = json.loads((args.source/"summary.json").read_text())
    for item in summary:
        raw = [r for r in rows if all(r[k]==item[k] for k in ("version","run","case","kind"))]
        assert len(raw)==item["requests"]
        assert dict(Counter(str(r["status"]) for r in raw))==item["status_counts"]
        latency = sorted(r["latency_ms"] for r in raw)
        assert latency[math.ceil(.95*len(latency))-1]==item["p95_ms"]
        assert all(r["error"] for r in raw if r["status"]==0), "Transport errors must be retained"
    expected = {"correctness","recommendation_cold_h20000","uniform","hot","read_only","mixed","idle_chat"}
    for version in ("phase1","phase2"):
        for run in (1,2,3):
            actual = {r["case"] for r in summary if r["version"]==version and r["run"]==run}
            assert actual==expected|({"recommendation_resume_h20000"} if version=="phase2" else set())
            proof = json.loads((args.source/f"{version}-{run}-invariants.json").read_text())
            assert proof["counts"]=="2000|1000|2000|0"
            chat = json.loads((args.source/f"{version}-{run}-chat.json").read_text())
            assert chat["sent"]==chat["received"]==10 and not chat["errors"]
    args.destination.mkdir(parents=True,exist_ok=False)
    if args.verification_log:
        log = args.verification_log.read_text(encoding="utf-8",errors="replace")
        gates = re.findall(r"\[INFO\] Results:\s*\n\[INFO\]\s*\n\[INFO\] Tests run: (\d+), "
                           r"Failures: (\d+), Errors: (\d+), Skipped: (\d+)",log)
        assert "BUILD SUCCESS" in log and len(gates)==2 and all(
            int(n)==0 for gate in gates for n in gate[1:]), "Verification log must pass both gates"
        (args.destination/"verification.json").write_text(json.dumps({"command":"mvn -B verify",
            "unit_tests":int(gates[0][0]),"integration_tests":int(gates[1][0]),
            "failures":0,"errors":0,"skipped":0},indent=2)+"\n")
        with (args.destination/"verify.log.gz").open("wb") as output:
            with gzip.GzipFile(fileobj=output,mode="wb",mtime=0) as compressed:
                compressed.write(args.verification_log.read_bytes())
    unexpected = [r for r in rows if r["status"] not in (200,201,409,429,503)]
    (args.destination/"response_audit.json").write_text(json.dumps({
        "unexpected_requests":len(unexpected),"details":unexpected,
        "interpretation":"Data collection complete; unexpected responses require T26 review, not a passing performance gate"
    },indent=2)+"\n")
    for path in args.source.iterdir():
        if path.suffix==".json" and path.name not in ("raw_requests.json","evidence_manifest.json"):
            shutil.copyfile(path,args.destination/path.name)
    with (args.destination/"raw_requests.json.gz").open("wb") as output:
        with gzip.GzipFile(fileobj=output,mode="wb",mtime=0) as compressed:
            compressed.write((args.source/"raw_requests.json").read_bytes())
    with (args.destination/"summary.csv").open("w",newline="",encoding="utf-8") as file:
        writer = csv.DictWriter(file,fieldnames=list(summary[0]))
        writer.writeheader()
        writer.writerows({**row,"status_counts":json.dumps(row["status_counts"])} for row in summary)
    with (args.destination/"status_counts.csv").open("w",newline="",encoding="utf-8") as file:
        writer = csv.writer(file)
        writer.writerow(["version","run","case","kind","status","requests"])
        writer.writerows([r["version"],r["run"],r["case"],r["kind"],status,count]
                         for r in summary for status,count in r["status_counts"].items())
    comparison = []
    for case, kind in sorted({(r["case"],r["kind"]) for r in summary}):
        result = {"case":case,"kind":kind}
        for version in ("phase1","phase2"):
            group = [r for r in summary if r["version"]==version and r["case"]==case and r["kind"]==kind]
            if group:
                result[version] = {key:statistics.median(r[key] for r in group)
                                   for key in ("p95_ms","successful_rps")}
        comparison.append(result)
    (args.destination/"comparison.json").write_text(json.dumps(comparison,indent=2)+"\n")
    canonicalize(args.destination)
    print(json.dumps({"validated_requests":len(rows),"summary_rows":len(summary),
                      "destination":str(args.destination),"comparison":comparison},indent=2))


if __name__=="__main__":
    main()
