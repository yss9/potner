package qa;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.potner.alert.application.AlertEvaluationResult;
import com.potner.alert.application.AlertEvaluationService;
import com.potner.command.application.*;
import com.potner.command.domain.*;
import com.potner.command.dto.CommandResultMessage;
import com.potner.command.dto.IssueDeviceCommandRequest;
import com.potner.location.domain.RobotLocationType;
import com.potner.mqtt.application.RobotCommand;
import com.potner.mqtt.application.SensorTelemetryMessageProcessor;
import com.potner.mqtt.dto.SensorTelemetryMessage;
import com.potner.sensor.application.SensorReadingSaveResult;
import com.potner.sensor.application.SensorReadingService;
import com.potner.sensor.domain.*;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

public class LocalFlow {
    private static final String USER = "90000000-0000-4000-8000-000000000001";
    private static final String PLANT = "90000000-0000-4000-8000-000000000002";
    private static final String ROBOT = "90000000-0000-4000-8000-000000000003";
    private static final String DEVICE = "90000000-0000-4000-8000-000000000004";
    private static final LocalDate DAY = LocalDate.parse("2026-12-10");
    private static final IssueDeviceCommandRequest WATER = new IssueDeviceCommandRequest(DeviceCommandType.WATER, null, null);

    private final AnnotationConfigApplicationContext context;
    private final JdbcTemplate db;
    private final DurableDispatch jobs;
    private final DeviceCommandService issue;
    private final DeviceCommandRepository commands;
    private final ObjectMapper json;
    private final Path receipts = Path.of(System.getenv("PORTFOLIO_EVIDENCE_DIR"), "stub-receipts.ndjson");

    LocalFlow(AnnotationConfigApplicationContext ctx) {
        context = ctx;
        db = ctx.getBean(JdbcTemplate.class);
        jobs = ctx.getBean(DurableDispatch.class);
        issue = ctx.getBean(DeviceCommandService.class);
        commands = ctx.getBean(DeviceCommandRepository.class);
        json = ctx.getBean(ObjectMapper.class);
    }

    public static void main(String[] args) throws Exception {
        try (var ctx = new AnnotationConfigApplicationContext(LocalContext.class)) {
            var flow = new LocalFlow(ctx);
            System.out.printf("QA_PHASE %s pid=%d%n", args[0], ProcessHandle.current().pid());
            switch (args[0]) {
                case "issue" -> flow.firstProcess();
                case "recover" -> flow.secondProcess();
                case "reconcile" -> flow.thirdProcess();
                default -> throw new IllegalArgumentException("unknown phase");
            }
        }
    }

    private static void pass(String id, Object... details) {
        System.out.println("QA_CASE_PASS " + id + " " + java.util.Arrays.toString(details));
    }

    private void firstProcess() throws IOException {
        // Fail only after the BEFORE_COMMIT JDBC INSERT succeeded, with its FK already satisfied.
        jobs.rollbackAfterEnqueue = true;
        assertThatThrownBy(() -> issue.issue(USER, PLANT, WATER)).hasStackTraceContaining("QA_ROLLBACK_AFTER_OUTBOX_INSERT");
        jobs.rollbackAfterEnqueue = false;
        assertThat(jobs.insertedBeforeRollback).isEqualTo(1);
        assertThat(commands.count()).isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM qa_outbox", Integer.class)).isZero();
        assertThat(Files.exists(receipts)).isFalse();
        pass("Q01", "failed after 1 outbox insert", "commands=0", "jobs=0", "accepted=0");

        sensors();
        var response = issue.issueAuto(PLANT, WATER, CommandPurpose.WATERING);
        assertThat(response.status()).isEqualTo(DeviceCommandStatus.ISSUED);
        assertThat(response.requestedMl()).isEqualByComparingTo("125");
        assertThat(jobs.ready()).containsExactly(response.requestId());
        assertThat(commands.count()).isEqualTo(1);
        assertThat(Files.exists(receipts)).isFalse();
        pass("Q02", response.requestId(), "ISSUED/READY", "accepted=0");
    }

    private void sensors() {
        SensorReadingService service = context.getBean(SensorReadingService.class);
        SensorReadingRepository readings = context.getBean(SensorReadingRepository.class);
        var measured = OffsetDateTime.parse("2026-12-10T11:29:49+09:00");
        var single = new SensorTelemetryMessage(uuid(1), "qa-pi", SensorType.ILLUMINANCE,
                new BigDecimal("814.625"), SensorUnit.LUX, measured);
        assertThat(service.save(single)).isEqualTo(SensorReadingSaveResult.SAVED);
        assertThat(service.save(single)).isEqualTo(SensorReadingSaveResult.DUPLICATE);
        var stored = readings.findAllByDeviceMessageIdOrderBySensorType(single.messageId().toString());
        assertThat(stored).hasSize(1);
        var row = stored.getFirst();
        assertThat(row.getPlantId()).isEqualTo(PLANT);
        assertThat(row.getRobotId()).isEqualTo(ROBOT);
        assertThat(row.getSourceDeviceId()).isEqualTo(DEVICE);
        assertThat(row.getSensorType()).isEqualTo(single.sensorType());
        assertThat(row.getMeasuredValue()).isEqualByComparingTo(single.value());
        assertThat(row.getUnit()).isEqualTo(single.unit());
        assertThat(row.getQuality()).isEqualTo(SensorQuality.GOOD);
        assertThat(row.getMeasuredAt()).isEqualTo(LocalDateTime.parse("2026-12-10T02:29:49"));
        assertThat(row.getReceivedAt()).isEqualTo(LocalDateTime.parse("2026-12-10T02:30:00"));
        pass("Q03", "SAVED/DUPLICATE", "1 row", row.getMeasuredValue(), row.getUnit(), row.getMeasuredAt());

        var next = new SensorTelemetryMessage(uuid(2), "qa-pi", SensorType.ILLUMINANCE,
                new BigDecimal("816.625"), SensorUnit.LUX, measured.plusSeconds(10));
        var alerts = context.getBean(AlertEvaluationService.class);
        when(alerts.evaluate(PLANT, next.sensorType())).thenReturn(AlertEvaluationResult.UNCHANGED);
        var processor = context.getBean(SensorTelemetryMessageProcessor.class);
        for (int delivery = 0; delivery < 2; delivery++) {
            processor.process("potner/device/qa-pi/sensor/telemetry", json.writeValueAsString(next));
        }
        assertThat(readings.countByDeviceMessageId(next.messageId().toString())).isEqualTo(1);
        verify(alerts, times(1)).evaluate(PLANT, next.sensorType());
        pass("Q04", "new message + identical JSON redelivery", "1 stored row", "1 alert evaluator call");
    }

    private void secondProcess() {
        assertThat(jobs.holdUnconfirmedOnRestart()).isZero();
        String water = onlyReady();
        assertThat(jobs.dispatch(water, DurableDispatch.Delivery.ACCEPT, this::accepted)).isEqualTo(1);
        state(water, "ACKED", 1);
        assertThat(receiptCount(water)).isEqualTo(1);
        var report = waterReport(water, 3, "118.75");
        receive(report, DeviceCommandType.WATER);
        receive(report, DeviceCommandType.WATER);
        verifyResolved(water, report);
        var complete = context.getBean(LocalContext.Completions.class);
        assertThat(complete.ids).containsExactly(water);
        assertThat(commands.count()).isEqualTo(2);
        pass("Q05", water, "READY/ACKED/RESOLVED", "1 stub acceptance", "1 completion", "1 following FAN row");

        String fan = onlyReady();
        assertThat(jobs.dispatch(fan, DurableDispatch.Delivery.ACCEPT, this::accepted)).isEqualTo(1);
        var fanReply = new CommandResultMessage(uuid(4), "qa-pi", fan, "OK", null, null,
                new BigDecimal("24.0"), null, null, null);
        receive(fanReply, DeviceCommandType.FAN);
        assertThat(commands.findById(fan).orElseThrow().getRunSeconds()).isEqualTo(24);
        String home = onlyReady();
        assertThat(jobs.dispatch(home, DurableDispatch.Delivery.ACCEPT, this::accepted)).isEqualTo(1);
        var homeReply = new CommandResultMessage(uuid(5), "qa-nav", home, "OK", null, null, null, null, null, null);
        receive(homeReply, DeviceCommandType.NAVIGATE);
        state(home, "RESOLVED", 1);
        assertThat(commands.findById(home).orElseThrow().getDestination()).isEqualTo(RobotLocationType.HOME);
        assertThat(complete.ids).containsExactly(water, fan, home);
        assertThat(commands.count()).isEqualTo(3);
        assertThat(jobs.ready()).isEmpty();
        var display = issue.getCommands(USER, PLANT, DAY, DAY).commands();
        assertThat(display).hasSize(3);
        assertThat(display).allMatch(c -> c.status() == DeviceCommandStatus.OK);
        assertThat(display.stream().filter(c -> c.requestId().equals(water)).findFirst().orElseThrow().dispensedMl())
                .isEqualByComparingTo("118.75");
        assertThat(commands.sumDispensedMlBetween(PLANT, DAY.atStartOfDay(), DAY.plusDays(1).atStartOfDay()))
                .isEqualByComparingTo("118.75");
        pass("Q06", water, fan, home, "3 OK", "sum=118.75mL", "fan=24s", "HOME");

        String uncertain = issue.issue(USER, PLANT, WATER).requestId();
        jobs.dispatch(uncertain, DurableDispatch.Delivery.STOP_AFTER_ACCEPT, this::accepted);
        state(uncertain, "IN_FLIGHT", 1);
        assertThat(receiptCount(uncertain)).isEqualTo(1);
        pass("Q07", uncertain, "IN_FLIGHT after stub accepted", "no acknowledgement recorded");
    }

    private void thirdProcess() {
        String uncertain = db.queryForObject("SELECT request_id FROM qa_outbox WHERE state='IN_FLIGHT'", String.class);
        assertThat(jobs.holdUnconfirmedOnRestart()).isEqualTo(1);
        assertThat(jobs.ready()).isEmpty();
        assertThat(jobs.holdUnconfirmedOnRestart()).isZero();
        assertThat(jobs.dispatch(uncertain, DurableDispatch.Delivery.ACCEPT, this::accepted)).isZero();
        state(uncertain, "REVIEW", 1);
        assertThat(receiptCount(uncertain)).isEqualTo(1);
        assertThat(commands.findById(uncertain).orElseThrow().getStatus()).isEqualTo(DeviceCommandStatus.ISSUED);
        var tx = new TransactionTemplate(context.getBean(JpaTransactionManager.class));
        tx.executeWithoutResult(ignored -> assertThat(commands.markIssuedTimedOutBefore(DAY.plusDays(1).atStartOfDay(),
                DeviceCommandStatus.ISSUED, DeviceCommandStatus.TIMED_OUT)).isEqualTo(1));
        var late = waterReport(uncertain, 6, "115.25");
        receive(late, DeviceCommandType.WATER);
        receive(late, DeviceCommandType.WATER);
        verifyResolved(uncertain, late);
        assertThat(receiptCount(uncertain)).isEqualTo(1);
        assertThat(context.getBean(LocalContext.Completions.class).ids).containsExactly(uncertain);
        pass("Q08", uncertain, "IN_FLIGHT/REVIEW", "attempts=1", "1 stub acceptance",
                "late reply after timeout", "RESOLVED/OK", "115.25mL", "1 completion");

        String fast = issue.issue(USER, PLANT, WATER).requestId();
        var immediate = waterReport(fast, 7, "114.50");
        int changed = jobs.dispatch(fast, DurableDispatch.Delivery.ACCEPT, (uid, command) -> {
            accepted(uid, command);
            receive(immediate, DeviceCommandType.WATER);
            state(fast, "RESOLVED", 1);
        });
        assertThat(changed).isZero();
        verifyResolved(fast, immediate);
        assertThat(receiptCount(fast)).isEqualTo(1);
        pass("Q09", fast, "reply committed before ACK update", "ACK affected=0", "RESOLVED/OK", "1 acceptance");

        String decline = issue.issue(USER, PLANT, WATER).requestId();
        assertThat(jobs.dispatch(decline, DurableDispatch.Delivery.DECLINE_BEFORE_ACCEPT, this::accepted)).isEqualTo(1);
        state(decline, "READY", 1);
        assertThat(jobs.dispatch(decline, DurableDispatch.Delivery.DECLINE_BEFORE_ACCEPT, this::accepted)).isEqualTo(1);
        state(decline, "REVIEW", 2);
        assertThat(jobs.dispatch(decline, DurableDispatch.Delivery.ACCEPT, this::accepted)).isZero();
        assertThat(receiptCount(decline)).isZero();
        assertThat(commands.findById(decline).orElseThrow().getDispensedMl()).isNull();
        pass("Q10", decline, "2 definite refusals", "0 accepted", "REVIEW", "dispensed=null");
        assertThat(context.getBean(SensorReadingRepository.class).count()).isEqualTo(2);
        legacyResult();
    }

    private void legacyResult() {
        // Materialize exactly the earlier persisted shape: a real ISSUED row without a qa_outbox row.
        var historic = commands.save(DeviceCommand.issue(PLANT, ROBOT, "qa-pi", DeviceCommandType.WATER,
                CommandInitiator.USER, null, new BigDecimal("125"), null, null, DAY.atTime(2, 29)));
        String id = historic.getRequestId();
        assertThat(jobs.ready()).isEmpty();
        assertThat(jobs.dispatch(id, DurableDispatch.Delivery.ACCEPT, this::accepted)).isZero();
        var result = context.getBean(DeviceCommandResultService.class);
        var reply = waterReport(id, 8, "110");
        assertThat(result.apply("qa-pi", DeviceCommandType.WATER, reply)).isEqualTo(CommandResultApplyOutcome.APPLIED);
        assertThat(result.apply("qa-pi", DeviceCommandType.WATER, reply)).isEqualTo(CommandResultApplyOutcome.DUPLICATE);
        var saved = commands.findById(id).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(DeviceCommandStatus.OK);
        assertThat(saved.getResultMessageId()).isEqualTo(reply.messageId().toString());
        assertThat(saved.getDispensedMl()).isEqualByComparingTo("110");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM qa_outbox WHERE request_id=?", Integer.class, id)).isZero();
        assertThat(receiptCount(id)).isZero();
        assertThat(context.getBean(LocalContext.Completions.class).ids.stream().filter(id::equals).count()).isEqualTo(1);
        pass("Q11", id, "existing command with no job", "APPLIED/DUPLICATE", "OK 110mL", "1 completion",
                "0 jobs created", "0 dispatches accepted");
    }

    private void accepted(String device, RobotCommand command) {
        var payload = json.valueToTree(command.payload());
        String id = payload.get("requestId").asString();
        var row = commands.findById(id).orElseThrow();
        assertThat(row.getDeviceUid()).isEqualTo(device);
        assertThat(row.getCommandType().commandName()).isEqualTo(command.name());
        switch (command.payload()) {
            case WaterCommandPayload water -> assertThat(water.ml()).isEqualByComparingTo("125");
            case FanCommandPayload fan -> assertThat(fan.seconds()).isEqualTo(30);
            case NavigateCommandPayload home -> {
                assertThat(home.destination()).isEqualTo("HOME");
                assertThat(home.x()).isEqualByComparingTo("1.25");
                assertThat(home.y()).isEqualByComparingTo("2.5");
                assertThat(home.yaw()).isEqualByComparingTo("0.125");
            }
            default -> throw new AssertionError("unexpected command emitted: " + command.name());
        }
        String line = json.writeValueAsString(Map.of("device", device, "topicCommand", command.name(), "payload", payload));
        try {
            Files.writeString(receipts, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private long receiptCount(String id) {
        try (var lines = Files.lines(receipts)) {
            return lines.filter(line -> json.readTree(line).path("payload").path("requestId").asString().equals(id)).count();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void receive(CommandResultMessage input, DeviceCommandType type) {
        var processor = context.getBean(CommandResultMessageProcessor.class);
        String topic = "potner/device/" + input.deviceId() + "/result/" + type.commandName();
        processor.process(topic, json.writeValueAsString(input));
    }

    private void verifyResolved(String id, CommandResultMessage report) {
        state(id, "RESOLVED", 1);
        var row = commands.findById(id).orElseThrow();
        assertThat(row.getStatus()).isEqualTo(DeviceCommandStatus.OK);
        assertThat(row.getResultMessageId()).isEqualTo(report.messageId().toString());
        assertThat(row.getDispensedMl()).isEqualByComparingTo(report.dispensedMl());
    }

    private String onlyReady() {
        var ready = jobs.ready();
        assertThat(ready).hasSize(1);
        return ready.getFirst();
    }

    private void state(String id, String state, int attempts) {
        assertThat(db.queryForObject("SELECT state FROM qa_outbox WHERE request_id=?", String.class, id)).isEqualTo(state);
        assertThat(db.queryForObject("SELECT attempts FROM qa_outbox WHERE request_id=?", Integer.class, id)).isEqualTo(attempts);
    }

    private static UUID uuid(int number) { return new UUID(10, number); }
    private static CommandResultMessage waterReport(String id, int number, String amount) {
        return new CommandResultMessage(uuid(number), "qa-pi", id, "OK",
                new BigDecimal("125.0"), new BigDecimal(amount), null, false, null, null);
    }
}
