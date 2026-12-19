"""Post-measurement candidate: an already resolved job is monotonic under a late ACK."""
from model import Server


class ConditionalJobServer(Server):
    def set_job(self, req, state):
        # An issued claim can move to ACKED, READY (definitely declined), or REVIEW.
        # An expired, still READY job can move to REVIEW at startup.
        if state == "REVIEW":
            clause = "state='IN_FLIGHT' OR (state='READY' AND EXISTS(SELECT 1 FROM command WHERE req=job.req AND state<>'ISSUED'))"
        elif state in ("ACKED", "READY"):
            clause = "state='IN_FLIGHT'"
        else:
            raise ValueError(state)
        changed = self.db().execute(f"UPDATE job SET state=? WHERE req=? AND ({clause})",
                                    (state, req)).rowcount
        if changed:
            self.trace.add(req, "job_writes", changed)
