"""Each repetition gets fresh DB, server and stub. stdlib only."""
import argparse
import csv
import datetime as dt
import gzip
import hashlib
import json
import math
import os
import platform
import sqlite3
import statistics
import sys
import tempfile
import time
from collections import Counter
from pathlib import Path

from model import Broker, NS, SEED, Server, Trace, VARIANTS, initialize, input_hash, payloads

ROOT = Path(__file__).resolve().parent
PUBLIC_SHA = "0353761ab62b00a6fb505062fa5374702724b3d7"
FOLLOWUP_SHA = "1667e94cc8641fc69da3d1e0b28f034ed7fa2ae9"
CASES = [
    ("single", 1, 1), ("small", 10, 1), ("parallel1", 100, 1),
    ("parallel4", 100, 4), ("parallel16", 100, 16), ("scale", 1000, 16),
    ("before_publish", 10, 4), ("decline", 10, 4), ("late", 10, 4),
    ("redelivery", 10, 4), ("accepted_restart", 10, 4), ("unknown_no_reply", 10, 4),
    ("expired_restart", 10, 4)]
NORMAL = {case[0] for case in CASES[:6]}
RESTART = {"before_publish", "accepted_restart", "unknown_no_reply", "expired_restart"}
ALL_DIST = ("admit_to_commit", "commit_to_accept", "receipt_to_apply", "end_to_end")
COUNT_KEYS = ("command_writes", "job_writes", "publish_attempts", "definite_declines",
              "accepted", "applied", "completed_event", "fan_request", "timeout_transition",
              "recovery_dispatch")


def utc():
    return dt.datetime.now(dt.timezone.utc).isoformat()


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def measure(path, case, n, workers, variant, run_id):
    initialize(path)
    start_utc = utc()
    items = payloads(n)
    by_id = {x["requestId"]: x for x in items}
    broker, trace = Broker(), Trace(items)
    server = Server(path, variant, trace, broker, workers)
    affected = {x["requestId"] for x in items if case not in NORMAL and x["i"] % 2 == 0}
    received_first_wave = set()
    before_recovery = {}
    recovery_t0 = None

    def target(data):
        return data["requestId"] in affected

    def receive(data):
        trace.stamp(data["requestId"], "reply_ingress")
        return server.apply(data)

    def issue_publish(data):
        req = data["requestId"]
        server.issue(data)
        if target(data) and case in {"before_publish", "expired_restart"}:
            return
        fault = None
        if target(data) and case == "decline":
            fault = "declined"
        if target(data) and case in {"accepted_restart", "unknown_no_reply"}:
            fault = "ack_gap"
        server.publish(req, data, fault)
        if not target(data) or case in NORMAL:
            # Fast correlated device reply after acceptance.
            receive(data)

    def replay_payload(req, device, kind, requested):
        data = by_id[req]
        assert (data["device"], data["kind"], data["requested"]) == (device, kind, requested)
        return data

    t0 = NS()
    try:
        server.process(issue_publish, items)
        for data in broker.receipts:
            if "result_commit" in trace.data[data["requestId"]]["times_ns"]:
                received_first_wave.add(data["requestId"])
        if case == "late":
            server.process(server.timeout, sorted(affected))
            time.sleep(0.025)
        if case in RESTART or case == "decline":
            before_recovery = server.snapshot()
            if case in RESTART:
                server.close()
                recovery_t0 = NS()
                server = Server(path, variant, trace, broker, workers)
            else:
                recovery_t0 = NS()
            if case == "expired_restart":
                server.process(server.timeout, sorted(affected))
            server.recover(replay_payload)
        pending_replies = [x for x in broker.receipts
                           if x["requestId"] not in received_first_wave and case != "unknown_no_reply"]
        if case == "redelivery":
            pending_replies = [reply for x in pending_replies for reply in (x, x)]
        server.process(receive, pending_replies)
        goals_complete = bool(affected) and all(
            "result_commit" in trace.data[req]["times_ns"] for req in affected)
        recovery_end = NS() if recovery_t0 is not None and goals_complete else None
        # Advance past the deadline for still-undelivered/lost-reply fixtures.
        if case in RESTART or case == "decline":
            server.process(server.timeout, sorted(affected))
        t1 = NS()
        db = server.db()
        job_states = server.snapshot()
        jobs = dict(db.execute("SELECT req,state FROM job"))
        result_rows = db.execute("SELECT req,device,kind,requested,state,message,dispensed FROM command").fetchall()
        assert len(result_rows) == n
        raw = []
        seen = Counter()
        dist = {key: [] for key in ALL_DIST}
        for req, device, kind, requested, state, msg, dispensed in result_rows:
            row = trace.data[req]
            data, counts, stamps = row["input"], row["counts"], row["times_ns"]
            # Expected reply presence is independently specified per semantics.
            should_apply = True
            if req in affected:
                if case in ("unknown_no_reply", "expired_restart"):
                    should_apply = False
                if case == "before_publish" and variant == "after_commit":
                    should_apply = False
                if case == "decline" and variant != "outbox_retry":
                    should_apply = False
            assert (device, kind, requested) == (data["device"], data["kind"], data["requested"])
            expected = (data["status"], data["messageId"], data["reported"]) if should_apply else ("TIMED_OUT", None, None)
            assert (state, msg, dispensed) == expected, (req, expected, state, msg, dispensed)
            assert counts["applied"] == counts["completed_event"] == int(should_apply)
            assert counts["fan_request"] == int(should_apply and data["status"] in {"OK", "SKIPPED"})
            expected_publish = should_apply or (req in affected and case == "unknown_no_reply")
            assert counts["accepted"] == int(expected_publish)
            assert row["reply_outcomes"].count("DUPLICATE") == int(req in affected and case == "redelivery")
            if req in affected and variant != "after_commit" and not should_apply:
                assert jobs[req] == "REVIEW"
            intervals = {}
            for key, begin, end in zip(ALL_DIST,
                    ("admit", "issue_commit", "reply_ingress", "admit"),
                    ("issue_commit", "first_accept", "result_commit", "result_commit")):
                if end in stamps:
                    intervals[key] = (stamps[end] - stamps[begin]) / 1e6
                    dist[key].append(intervals[key])
            seen.update(counts)
            seen["duplicate_reply"] += row["reply_outcomes"].count("DUPLICATE")
            seen["reported_ml_centi"] += dispensed or 0
            seen["unresolved_commands"] += int(not should_apply)
            seen["non_null_amount_matches"] += int(should_apply and dispensed is not None)
            raw.append(dict(run_id=run_id, **row, actual=dict(device=device, kind=kind,
                            requested=requested, status=state, messageId=msg, dispensed=dispensed,
                            job=jobs.get(req)), affected=req in affected, ms=intervals))
        metrics = {}
        def add(key, value, unit, sample):
            metrics[key] = [value, unit, sample]
        for key in COUNT_KEYS + ("unresolved_commands", "duplicate_reply","non_null_amount_matches"):
            add(key, seen[key], "count", n)
        add("committed_commands", n, "commands", n)
        add("reported_total_ml", seen["reported_ml_centi"]/100, "mL", n)
        add("committed_changed_rows", seen["job_writes"] + seen["command_writes"], "rows", n)
        add("errors_unexpected", 0, "count", n)
        add("pending_before_recovery", sum(before_recovery.get(k,0) for k in ("READY","IN_FLIGHT","REVIEW")), "jobs", n) if recovery_t0 is not None else None
        add("pending_end", sum(job_states.get(k,0) for k in ("READY","IN_FLIGHT","REVIEW")), "jobs", n)
        add("review_end", job_states.get("REVIEW",0), "jobs", n)
        add("wall", (t1-t0)/1e6, "ms", n)
        add("throughput_admitted", n*1e9/(t1-t0), "commands/s", n)
        if recovery_t0 is not None:
            add("recovery_complete", (recovery_end-recovery_t0)/1e6 if recovery_end else None, "ms", len(affected))
        for key, values in dist.items():
            vals = sorted(values)
            if not vals:
                continue
            add(key+"_mean", statistics.mean(vals), "ms", len(vals))
            add(key+"_p50", statistics.median(vals), "ms", len(vals))
            for p in (95,99):
                add(key+f"_p{p}", vals[math.ceil(p*len(vals)/100)-1], "ms", len(vals))
        return raw, metrics, dict(run_id=run_id, variant=variant, scenario=case, concurrency=workers,
                 n=n, start_utc=start_utc, end_utc=utc(), measurement_origin_ns=t0, measurement_end_ns=t1,
                 recovery_origin_ns=recovery_t0, recovery_end_ns=recovery_end,
                 job_states_at_restart_or_retry=before_recovery, job_states_end=job_states,
                 input_sha256=input_hash(items), metrics=metrics)
    finally:
        server.close()


def csv_write(path, rows):
    with path.open("w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=list(rows[0]))
        w.writeheader()
        w.writerows(rows)


def run(args):
    dest = Path(args.output).resolve()
    dest.mkdir(parents=True, exist_ok=False)
    start = time.monotonic()
    source = {f:digest(ROOT/f) for f in ("experiment.py","model.py")}
    env = dict(start_utc=utc(), platform=platform.platform(), python=sys.version, sqlite=sqlite3.sqlite_version,
               logical_cpu=os.cpu_count(), processor=platform.processor(), pragmas=dict(journal_mode="WAL", synchronous="FULL"),
               timeout_sec=30, external_dependencies=[], public_sha=PUBLIC_SHA,
               reply_logic_reference=FOLLOWUP_SHA, code_sha256=source, args=vars(args),
               argv=sys.orig_argv, duration_limit_seconds=1800, seed=SEED)
    (dest/"environment.json").write_text(json.dumps(env,indent=2),encoding="utf-8")
    ledger = []
    cases = [c for c in CASES if not args.case or c[0] in args.case]
    if args.pilot:
        cases = [(c,min(n,10),min(w,4)) for c,n,w in cases]
    with (dest/"runs.jsonl").open("w", encoding="utf-8") as f:
        for case,n,workers in cases:
            variants = list(VARIANTS) if case == "decline" else [VARIANTS[0], VARIANTS[2]]
            for rep in range(0, (1 if args.pilot else args.repeats)+1):
                order = variants[rep%len(variants):]+variants[:rep%len(variants)]
                for idx,variant in enumerate(order):
                    assert time.monotonic()-start < 1800
                    rid = f"{case}-{variant}-r{rep}"
                    with tempfile.TemporaryDirectory(prefix="potner-reliability-") as tmp:
                        rows,metrics,run_info = measure(Path(tmp)/"isolated.sqlite",case,n,workers,variant,rid)
                    run_info.update(repeat_index=rep,warmup=rep==0,order=idx)
                    rawfile = f"{rid}.jsonl.gz"
                    with gzip.open(dest/rawfile,"wt",encoding="utf-8") as g:
                        for row in rows:
                            g.write(json.dumps(row,separators=(",",":"))+"\n")
                    f.write(json.dumps(run_info,separators=(",",":"))+"\n")
                    f.flush()
                    for key,(value,unit,count) in metrics.items():
                        ledger.append(dict(experiment_id="POT-MQTT-"+case, run_id=rid, baseline_or_variant=variant,
                            commit_sha=PUBLIC_SHA, environment_id="POT-MQTT-WIN-SQLITE-FULL",
                            input_id=run_info["input_sha256"], seed=SEED, warmup=rep==0,
                            repeat_index=rep, workload=n, concurrency=workers, metric_name=key,
                            value=value, unit=unit, sample_count=count,
                            status="observed" if value is not None else "unrecovered",
                            raw_evidence_path=f"workstreams/POT-MQTT/raw/{dest.name}/{rawfile}",
                            summary_path=f"workstreams/POT-MQTT/raw/{dest.name}/runs.jsonl",
                            model_sha256=source["model.py"], runner_sha256=source["experiment.py"]))
            print(f"{utc()} {case} complete",flush=True)
    csv_write(dest/"ledger.csv",ledger)
    (dest/"ledger.json").write_text(json.dumps(ledger,ensure_ascii=False,separators=(",",":")),encoding="utf-8")
    print(f"{utc()} {len(ledger)} metric rows",flush=True)


if __name__ == "__main__":
    a = argparse.ArgumentParser()
    a.add_argument("--output",required=True)
    a.add_argument("--pilot",action="store_true")
    a.add_argument("--case",action="append",choices=[c[0] for c in CASES])
    a.add_argument("--repeats",type=int,default=5,choices=range(1,11))
    run(a.parse_args())
