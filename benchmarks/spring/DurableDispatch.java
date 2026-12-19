package qa;

import com.potner.command.application.DeviceCommandCompletedEvent;
import com.potner.command.application.DeviceCommandIssuedEvent;
import com.potner.command.application.DeviceCommandPublishListener;
import com.potner.command.config.DeviceCommandProperties;
import com.potner.command.domain.DeviceCommandRepository;
import com.potner.mqtt.application.RobotCommandPublisher;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.ObjectMapper;

/** Research-only, single live dispatcher. Requires exclusive ownership during restart reconciliation. */
public final class DurableDispatch {
    enum Delivery { ACCEPT, DECLINE_BEFORE_ACCEPT, STOP_AFTER_ACCEPT }

    private final JdbcTemplate db;
    private final DeviceCommandRepository commands;
    private final ObjectMapper json;
    private final Clock clock;
    private final DeviceCommandProperties properties;
    boolean rollbackAfterEnqueue;
    int insertedBeforeRollback;

    public DurableDispatch(JdbcTemplate db, DeviceCommandRepository commands, ObjectMapper json,
                           Clock clock, DeviceCommandProperties properties) {
        this.db = db;
        this.commands = commands;
        this.json = json;
        this.clock = clock;
        this.properties = properties;
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void enqueue(DeviceCommandIssuedEvent event) {
        // The FK references the JPA row. Flush the INSERT on the shared connection.
        commands.flush();
        int written = db.update("INSERT INTO qa_outbox(request_id,payload,state) VALUES(?,?,'READY')",
                event.requestId(), json.writeValueAsString(event));
        if (rollbackAfterEnqueue) {
            insertedBeforeRollback = written;
            throw new IllegalStateException("QA_ROLLBACK_AFTER_OUTBOX_INSERT");
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void resolved(DeviceCommandCompletedEvent event) {
        // Older commands can have a valid reply without a job. A result never creates dispatch work.
        db.update("UPDATE qa_outbox SET state='RESOLVED' WHERE request_id=? AND state<>'RESOLVED'",
                event.requestId());
    }

    /** Invoke once after the old owner has exited. Never reclaim IN_FLIGHT for auto-send. */
    public int holdUnconfirmedOnRestart() {
        return db.update("UPDATE qa_outbox SET state='REVIEW' WHERE state='IN_FLIGHT'");
    }

    public List<String> ready() {
        db.update("""
                UPDATE qa_outbox j JOIN device_command c ON c.request_id=j.request_id
                SET j.state='REVIEW'
                WHERE j.state='READY' AND (c.status<>'ISSUED' OR c.issued_at < ?)
                """, cutoff());
        return db.queryForList("SELECT request_id FROM qa_outbox WHERE state='READY' ORDER BY request_id",
                String.class);
    }

    /** A stub explicitly signals refusal before acceptance. A void MQTT publish call cannot do this. */
    public int dispatch(String id, Delivery delivery, RobotCommandPublisher peer) {
        int claimed = db.update("""
                UPDATE qa_outbox j JOIN device_command c ON c.request_id=j.request_id
                SET j.state='IN_FLIGHT', j.attempts=j.attempts+1
                WHERE j.request_id=? AND j.state='READY' AND j.attempts<2
                  AND c.status='ISSUED' AND c.issued_at>=?
                """, id, cutoff());
        if (claimed == 0) return 0;
        if (delivery == Delivery.DECLINE_BEFORE_ACCEPT) {
            return db.update("""
                    UPDATE qa_outbox SET state=IF(attempts<2,'READY','REVIEW')
                    WHERE request_id=? AND state='IN_FLIGHT'
                    """, id);
        }
        String snapshot = db.queryForObject("SELECT payload FROM qa_outbox WHERE request_id=?", String.class, id);
        var event = json.readValue(snapshot, DeviceCommandIssuedEvent.class);
        // Reuse the original mapping to construct the command payload, without registering a second listener.
        new DeviceCommandPublishListener(peer).onCommandIssued(event);
        if (delivery == Delivery.STOP_AFTER_ACCEPT) return 0;
        return db.update("UPDATE qa_outbox SET state='ACKED' WHERE request_id=? AND state='IN_FLIGHT'", id);
    }

    private LocalDateTime cutoff() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).minusSeconds(properties.timeoutSeconds());
    }

}
