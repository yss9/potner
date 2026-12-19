"""Offline WATER publication and reply model. No MQTT client or network imports."""
import hashlib
import json
import random
import sqlite3
import threading
import time
import uuid
from collections import Counter
from concurrent.futures import ThreadPoolExecutor

SEED = 20261210
VARIANTS = ("after_commit", "outbox_once", "outbox_retry")
NS = time.perf_counter_ns


def payloads(n):
    rng = random.Random(SEED)
    result = []
    for i in range(n):
        req = str(uuid.UUID(int=rng.getrandbits(128), version=4))
        mid = str(uuid.UUID(int=rng.getrandbits(128), version=4))
        status = ("OK", "OK", "SKIPPED", "BUSY", "ERROR")[i % 5]
        requested = rng.randrange(100, 140) * 100
        supplied = requested - rng.randrange(51, 300) if status == "OK" else None
        if status == "SKIPPED":
            supplied = 0
        result.append(dict(i=i, requestId=req, messageId=mid, device=f"sim-{i:04}",
                           kind="WATER", requested=requested, reported=supplied, status=status))
    return result


def input_hash(items):
    body = json.dumps(items, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(body.encode()).hexdigest()


class Broker:
    """External to server lifetime. 'accept' explicitly acknowledges stub transfer only."""
    def __init__(self):
        self.receipts = []
        self.lock = threading.Lock()

    def accept(self, data):
        with self.lock:
            self.receipts.append(data.copy())


class Trace:
    """Observation only. Server recovery reads SQLite; it never uses these traces."""
    def __init__(self, items):
        self.lock = threading.Lock()
        self.data = {x["requestId"]: {"input": x, "times_ns": {}, "counts": Counter(),
                                      "reply_outcomes": []} for x in items}

    def stamp(self, req, name):
        with self.lock:
            self.data[req]["times_ns"].setdefault(name, NS())

    def add(self, req, key, count=1):
        with self.lock:
            self.data[req]["counts"][key] += count

    def outcome(self, req, name):
        with self.lock:
            self.data[req]["reply_outcomes"].append(name)


SCHEMA = """
CREATE TABLE command(
 req TEXT PRIMARY KEY, device TEXT NOT NULL, kind TEXT NOT NULL, requested INTEGER NOT NULL,
 state TEXT NOT NULL, message TEXT, dispensed INTEGER);
CREATE TABLE job(req TEXT PRIMARY KEY REFERENCES command(req), state TEXT NOT NULL,
 attempts INTEGER NOT NULL DEFAULT 0);
CREATE INDEX work_ready ON job(state, req);
"""


def connect(path):
    db = sqlite3.connect(path, isolation_level=None, timeout=30, check_same_thread=False)
    db.execute("PRAGMA synchronous=FULL")
    db.execute("PRAGMA foreign_keys=ON")
    return db


def initialize(path):
    db = connect(path)
    try:
        assert db.execute("PRAGMA journal_mode=WAL").fetchone()[0] == "wal"
        db.executescript(SCHEMA)
    finally:
        db.close()


class Server:
    def __init__(self, path, variant, trace, broker, workers):
        self.path, self.variant, self.trace, self.broker = path, variant, trace, broker
        self.pool = ThreadPoolExecutor(workers)
        self.local = threading.local()
        self.connections = []
        self.lock = threading.Lock()

    def db(self):
        if not hasattr(self.local, "db"):
            self.local.db = connect(self.path)
            with self.lock:
                self.connections.append(self.local.db)
        return self.local.db

    def close(self):
        self.pool.shutdown(wait=True)
        for db in self.connections:
            db.close()

    def process(self, fn, items):
        return list(self.pool.map(fn, items))

    def issue(self, data, rollback=False):
        req = data["requestId"]
        self.trace.stamp(req, "admit")
        db = self.db()
        db.execute("BEGIN IMMEDIATE")
        db.execute("INSERT INTO command(req,device,kind,requested,state) VALUES(?,?,?,?,'ISSUED')",
                   (req, data["device"], data["kind"], data["requested"]))
        if self.variant != "after_commit":
            db.execute("INSERT INTO job(req,state) VALUES(?,'READY')", (req,))
        if rollback:
            db.rollback()
            return
        db.commit()
        self.trace.stamp(req, "issue_commit")
        self.trace.add(req, "command_writes")
        if self.variant != "after_commit":
            self.trace.add(req, "job_writes")

    def set_job(self, req, state):
        self.db().execute("UPDATE job SET state=? WHERE req=?", (state, req))
        self.trace.add(req, "job_writes")

    def publish(self, req, device_payload, fault=None):
        db = self.db()
        if self.variant != "after_commit":
            updated = db.execute("""
                UPDATE job SET state='IN_FLIGHT', attempts=attempts+1
                WHERE req=? AND state='READY' AND attempts<2 AND EXISTS(
                SELECT 1 FROM command WHERE req=? AND state='ISSUED')
            """, (req, req)).rowcount
            if not updated:
                return
            self.trace.add(req, "job_writes")
        self.trace.add(req, "publish_attempts")
        if fault == "declined":
            self.trace.add(req, "definite_declines")
            if self.variant != "after_commit":
                tries = db.execute("SELECT attempts FROM job WHERE req=?", (req,)).fetchone()[0]
                ready = self.variant == "outbox_retry" and tries < 2
                self.set_job(req, "READY" if ready else "REVIEW")
            return
        self.broker.accept(device_payload)
        self.trace.stamp(req, "first_accept")
        self.trace.add(req, "accepted")
        if self.variant != "after_commit" and fault != "ack_gap":
            self.set_job(req, "ACKED")

    def apply(self, data):
        req = data["requestId"]
        db = self.db()
        db.execute("BEGIN IMMEDIATE")
        row = db.execute("SELECT device,kind,state,message FROM command WHERE req=?", (req,)).fetchone()
        if row is None:
            reason = "UNKNOWN_REQUEST"
        elif row[0] != data["device"]:
            reason = "DEVICE_MISMATCH"
        elif row[1] != data["kind"]:
            reason = "TYPE_MISMATCH"
        elif row[3] == data["messageId"]:
            reason = "DUPLICATE"
        elif row[2] not in ("ISSUED", "TIMED_OUT"):
            reason = "ALREADY_COMPLETED"
        elif data["status"] not in ("OK", "SKIPPED", "BUSY", "ERROR"):
            reason = "INVALID_STATUS"
        else:
            db.execute("UPDATE command SET state=?,message=?,dispensed=? WHERE req=?",
                       (data["status"], data["messageId"], data["reported"], req))
            if self.variant != "after_commit":
                db.execute("UPDATE job SET state='RESOLVED' WHERE req=?", (req,))
            db.commit()
            self.trace.stamp(req, "result_commit")
            self.trace.add(req, "command_writes")
            if self.variant != "after_commit":
                self.trace.add(req, "job_writes")
            self.trace.add(req, "applied")
            self.trace.add(req, "completed_event")
            if data["status"] in ("OK", "SKIPPED"):
                self.trace.add(req, "fan_request")
            self.trace.outcome(req, "APPLIED")
            return "APPLIED"
        db.rollback()
        if req in self.trace.data:
            self.trace.outcome(req, reason)
        return reason

    def timeout(self, req):
        # Harness advances the scheduler only for explicit deadline fixtures.
        count = self.db().execute(
            "UPDATE command SET state='TIMED_OUT' WHERE req=? AND state='ISSUED'", (req,)).rowcount
        if count:
            self.trace.add(req, "command_writes")
            self.trace.add(req, "timeout_transition")

    def snapshot(self):
        return dict(self.db().execute("SELECT state, count(*) FROM job GROUP BY state"))

    def recover(self, device_fixture):
        if self.variant == "after_commit":
            return
        db = self.db()
        # A live dispatch is never reclaimed; called only after old server has stopped.
        for (req,) in db.execute("SELECT req FROM job WHERE state='IN_FLIGHT'").fetchall():
            self.set_job(req, "REVIEW")
        ready = db.execute("""SELECT j.req,c.device,c.kind,c.requested,c.state FROM job j
                              JOIN command c ON j.req=c.req WHERE j.state='READY'""").fetchall()
        def dispatch(row):
            req, device, kind, requested, state = row
            if state != "ISSUED":
                self.set_job(req, "REVIEW")
                return
            self.trace.add(req, "recovery_dispatch")
            # command data come from the DB; generated device behavior lives in the fixture
            self.publish(req, device_fixture(req, device, kind, requested))
        self.process(dispatch, ready)
