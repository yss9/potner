"""Small invariant checks with separate SQLite DBs. No timing benchmark."""
import tempfile
import unittest
from collections import Counter
from pathlib import Path
from unittest.mock import patch

from candidate import ConditionalJobServer
from model import Broker, Server, Trace, VARIANTS, initialize, payloads


class Contract(unittest.TestCase):
    def setup_server(self, variant, n=5, server_class=ConditionalJobServer):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        path = Path(temp.name)/"local.sqlite"
        initialize(path)
        data = payloads(n)
        broker, obs = Broker(), Trace(data)
        srv = server_class(path, variant, obs, broker, 4)
        self.addCleanup(srv.close)
        return srv, data

    def test_rollback_no_command_no_job_no_delivery(self):
        for variant in VARIANTS:
            s, data = self.setup_server(variant)
            s.issue(data[0], rollback=True)
            self.assertEqual(s.db().execute("SELECT count(*) FROM command").fetchone(), (0,))
            self.assertEqual(s.snapshot(), {})
            self.assertEqual(s.broker.receipts, [])

    def test_topic_id_validation_and_terminal_replay(self):
        for variant in VARIANTS:
            s, items = self.setup_server(variant)
            d = items[0]
            s.issue(d)
            for key, value, expected in (("requestId","not-a-known-command","UNKNOWN_REQUEST"),
                    ("device","another-sim","DEVICE_MISMATCH"),("kind","FAN","TYPE_MISMATCH"),
                    ("status","UNSUPPORTED","INVALID_STATUS")):
                self.assertEqual(s.apply({**d, key:value}),expected)
            s.publish(d["requestId"], d)
            self.assertEqual(s.apply(d),"APPLIED")
            self.assertEqual(s.apply(d),"DUPLICATE")
            self.assertEqual(s.apply({**d,"messageId":items[1]["messageId"]}),"ALREADY_COMPLETED")
            self.assertEqual(s.trace.data[d["requestId"]]["counts"]["completed_event"],1)

    def test_contention_only_one_eligible_dispatch_and_reply_application(self):
        for variant in VARIANTS[1:]:
            s, items = self.setup_server(variant)
            d = items[0]
            s.issue(d)
            s.process(lambda x: s.publish(x["requestId"],x), [d]*16)
            self.assertEqual(len(s.broker.receipts),1)
            results = s.process(s.apply, [d]*16)
            self.assertEqual(Counter(results), {"APPLIED":1,"DUPLICATE":15})

    def test_reported_quantities_and_status_after_timeout(self):
        for variant in VARIANTS:
            s, items = self.setup_server(variant)
            for d in items:
                req=d["requestId"]
                s.issue(d)
                s.publish(req,d)
                s.timeout(req)
                self.assertEqual(s.apply(d),"APPLIED")
                stored=s.db().execute("SELECT state,requested,dispensed,message FROM command WHERE req=?", (req,)).fetchone()
                self.assertEqual(stored,(d["status"],d["requested"],d["reported"],d["messageId"]))
                expected = int(d["status"] in ("OK","SKIPPED"))
                self.assertEqual(s.trace.data[req]["counts"]["fan_request"],expected)

    def test_retry_cap_when_definitively_declined(self):
        s, data = self.setup_server("outbox_retry")
        d=data[0]
        req=d["requestId"]
        s.issue(d)
        for _ in range(4):
            s.publish(req,d,"declined")
        self.assertEqual(s.snapshot(),{"REVIEW":1})
        self.assertEqual(s.trace.data[req]["counts"]["publish_attempts"],2)
        self.assertEqual(s.broker.receipts,[])

    def test_partial_amount_on_error_is_preserved_in_sum(self):
        for variant in VARIANTS:
            s, items = self.setup_server(variant)
            for d in items:
                reported = {**d, "reported":725} if d["status"] == "ERROR" else d
                s.issue(d)
                s.publish(d["requestId"], d)
                s.apply(reported)
            actual = s.db().execute("SELECT SUM(dispensed) FROM command WHERE kind='WATER'").fetchone()[0]
            self.assertEqual(actual, sum((d["reported"] or 0) for d in items)+725)

    def test_reply_before_ack_and_ack_before_reply(self):
        for cls in (Server, ConditionalJobServer):
            for reply_first in (True,False):
                s, items=self.setup_server("outbox_retry",server_class=cls)
                d=items[0]
                s.issue(d)
                original=s.broker.accept
                def accept(data):
                    original(data)
                    if reply_first:
                        self.assertEqual(s.apply(data),"APPLIED")
                with patch.object(s.broker,"accept",accept):
                    s.publish(d["requestId"],d)
                if not reply_first:
                    self.assertEqual(s.apply(d),"APPLIED")
                expected="ACKED" if cls is Server and reply_first else "RESOLVED"
                self.assertEqual(s.snapshot(),{expected:1})
                self.assertEqual(len(s.broker.receipts),1)
                self.assertEqual(s.trace.data[d["requestId"]]["counts"]["applied"],1)

    def test_stale_recovery_review_cannot_overwrite_resolution(self):
        s, items=self.setup_server("outbox_retry")
        d=items[0]
        s.issue(d)
        s.publish(d["requestId"],d,"ack_gap")
        s.apply(d)
        s.set_job(d["requestId"],"REVIEW")
        self.assertEqual(s.snapshot(),{"RESOLVED":1})

    def test_known_ack_without_reply_never_reissued(self):
        for variant in VARIANTS[1:]:
            s, data = self.setup_server(variant)
            d=data[0]
            req=d["requestId"]
            s.issue(d)
            s.publish(req,d)
            s.timeout(req)
            def unexpected(*args):
                self.fail("ambiguous command was automatically resent")
            s.recover(unexpected)
            self.assertEqual(s.snapshot(),{"ACKED":1})
            self.assertEqual(len(s.broker.receipts),1)
            self.assertEqual(s.apply(d),"APPLIED")


if __name__=="__main__":
    unittest.main(verbosity=2)
