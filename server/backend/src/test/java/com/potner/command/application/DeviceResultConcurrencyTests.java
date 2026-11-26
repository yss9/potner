package com.potner.command.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.potner.command.config.DeviceCommandProperties;
import com.potner.command.domain.CommandInitiator;
import com.potner.command.domain.CommandPurpose;
import com.potner.command.domain.DeviceCommand;
import com.potner.command.domain.DeviceCommandRepository;
import com.potner.command.domain.DeviceCommandStatus;
import com.potner.command.domain.DeviceCommandType;
import com.potner.command.dto.CommandResultMessage;
import com.potner.command.dto.IssueDeviceCommandRequest;
import com.potner.location.domain.RobotLocationType;
import jakarta.persistence.EntityManagerFactory;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

@SpringJUnitConfig(DeviceResultConcurrencyTests.TestConfig.class)
@EnabledIfEnvironmentVariable(named = "PORTFOLIO_LAB_URL", matches = "jdbc:mysql:.*")
class DeviceResultConcurrencyTests {
    @Autowired private DeviceCommandRepository commands;
    @Autowired private DeviceCommandResultService results;
    @Autowired private DeviceCommandService nextCommand;
    @Autowired private JpaTransactionManager transactions;
    @Autowired private Events events;

    @Test
    void simultaneousRedeliveryHasOneCommittedEventAndOneFanRequest() throws Exception {
        reset(nextCommand);
        DeviceCommand row = command(DeviceCommandType.WATER);
        CommandResultMessage message = result(row, "OK");
        var fence = new Fence(row.getRequestId(), new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1));
        events.fence = fence;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> apply(row, message));
            assertThat(fence.firstEvent.await(6, TimeUnit.SECONDS)).isTrue();
            var contenderStarted = new CountDownLatch(1);
            var second = pool.submit(() -> {
                contenderStarted.countDown();
                return apply(row, message);
            });
            boolean secondPublishedBeforeCommit;
            try {
                assertThat(contenderStarted.await(3, TimeUnit.SECONDS)).isTrue();
                secondPublishedBeforeCommit = fence.secondEvent.await(700, TimeUnit.MILLISECONDS);
            } finally {
                fence.release.countDown();
            }
            var firstOutcome = first.get(10, TimeUnit.SECONDS);
            var secondOutcome = second.get(10, TimeUnit.SECONDS);
            long following = org.mockito.Mockito.mockingDetails(nextCommand).getInvocations().size();
            long committed = events.committed.stream().filter(row.getRequestId()::equals).count();
            System.out.printf("POTRESULT,duplicate,%s,%s,%d,%d,%s%n",
                    firstOutcome, secondOutcome, committed, following, secondPublishedBeforeCommit);
            assertThat(firstOutcome).isEqualTo(CommandResultApplyOutcome.APPLIED);
            assertThat(secondOutcome).isEqualTo(CommandResultApplyOutcome.DUPLICATE);
            assertThat(committed).isEqualTo(1);
            assertThat(secondPublishedBeforeCommit).isFalse();
            verify(nextCommand, times(1)).issueAuto(eq(row.getPlantId()),
                    eq(new IssueDeviceCommandRequest(DeviceCommandType.FAN, null, null)), eq(CommandPurpose.WATERING));
        } finally {
            events.fence = null;
        }
    }

    @Test
    void wateringBusyOrErrorStopsButFanBusyOrErrorStillRequestsHome() {
        for (String status : new String[] {"BUSY", "ERROR"}) {
            reset(nextCommand);
            var water = command(DeviceCommandType.WATER);
            assertThat(apply(water, result(water, status))).isEqualTo(CommandResultApplyOutcome.APPLIED);
            verifyNoInteractions(nextCommand);

            var fan = command(DeviceCommandType.FAN);
            assertThat(apply(fan, result(fan, status))).isEqualTo(CommandResultApplyOutcome.APPLIED);
            verify(nextCommand).issueAuto(eq(fan.getPlantId()),
                    eq(new IssueDeviceCommandRequest(DeviceCommandType.NAVIGATE, RobotLocationType.HOME, null)),
                    eq(CommandPurpose.WATERING));
            System.out.printf("POTPOLICY,%s,WATER:STOP,FAN:HOME%n", status);
        }
    }

    @Test
    void observesNaturalRaceLatencyWithoutAnArtificialWaitInTheListener() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int round = 0; round < 24; round++) {
                var row = command(DeviceCommandType.WATER);
                var message = result(row, "OK");
                var ready = new CountDownLatch(2);
                var go = new CountDownLatch(1);
                java.util.concurrent.Callable<String> task = () -> {
                    ready.countDown();
                    if (!go.await(6, TimeUnit.SECONDS)) throw new IllegalStateException("start timed out");
                    long start = System.nanoTime();
                    var outcome = apply(row, message);
                    return String.format(java.util.Locale.ROOT, "%s,%.4f", outcome, (System.nanoTime() - start) / 1e6);
                };
                var first = pool.submit(task);
                var second = pool.submit(task);
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                System.out.printf("POTTIMING,%d,%s%n", round, first.get(10, TimeUnit.SECONDS));
                System.out.printf("POTTIMING,%d,%s%n", round, second.get(10, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void lateSuccessReflectsDispensedAmountAfterTimeout() {
        var water = command(DeviceCommandType.WATER);
        new TransactionTemplate(transactions).executeWithoutResult(ignored ->
                commands.markIssuedTimedOutBefore(LocalDateTime.now().plusDays(1),
                        DeviceCommandStatus.ISSUED, DeviceCommandStatus.TIMED_OUT));
        assertThat(apply(water, result(water, "OK"))).isEqualTo(CommandResultApplyOutcome.APPLIED);
        assertThat(commands.findById(water.getRequestId()).orElseThrow().getDispensedMl())
                .isEqualByComparingTo("120");
    }

    private CommandResultApplyOutcome apply(DeviceCommand row, CommandResultMessage message) {
        return results.apply(row.getDeviceUid(), row.getCommandType(), message);
    }

    private DeviceCommand command(DeviceCommandType type) {
        return commands.save(DeviceCommand.issue(UUID.randomUUID().toString(),
                UUID.randomUUID().toString(), "fixture-device", type, CommandInitiator.AUTO,
                CommandPurpose.WATERING, new BigDecimal("125"), null, null, LocalDateTime.now()));
    }

    private static CommandResultMessage result(DeviceCommand row, String status) {
        return new CommandResultMessage(UUID.randomUUID(), row.getDeviceUid(), row.getRequestId(), status,
                null, status.equals("OK") ? new BigDecimal("120") : null, null, false, null, null);
    }

    record Fence(String requestId, CountDownLatch firstEvent, CountDownLatch release, CountDownLatch secondEvent) {}

    static class Events {
        volatile Fence fence;
        final java.util.Queue<String> committed = new java.util.concurrent.ConcurrentLinkedQueue<>();
        private final java.util.Set<String> firstSeen = java.util.concurrent.ConcurrentHashMap.newKeySet();

        @EventListener
        void beforeCommit(DeviceCommandCompletedEvent event) throws InterruptedException {
            Fence current = fence;
            if (current == null || !current.requestId.equals(event.requestId())) return;
            if (firstSeen.add(event.requestId())) {
                current.firstEvent.countDown();
                if (!current.release.await(6, TimeUnit.SECONDS)) throw new IllegalStateException("test fence timed out");
            } else {
                current.secondEvent.countDown();
            }
        }

        @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
        void afterCommit(DeviceCommandCompletedEvent event) {
            committed.add(event.requestId());
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @EnableJpaRepositories(basePackageClasses = DeviceCommandRepository.class)
    @Import(DeviceCommandResultService.class)
    static class TestConfig {
        @Bean
        DataSource dataSource() {
            return new DriverManagerDataSource(System.getenv("PORTFOLIO_LAB_URL"),
                    System.getenv("SPRING_DATASOURCE_USERNAME"), System.getenv("SPRING_DATASOURCE_PASSWORD"));
        }

        @Bean
        LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(dataSource);
            factory.setManagedTypes(PersistenceManagedTypes.of(DeviceCommand.class.getName()));
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "create-drop", "hibernate.jdbc.time_zone", "UTC"));
            return factory;
        }

        @Bean
        JpaTransactionManager transactionManager(EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }

        @Bean Clock clock() { return Clock.systemUTC(); }
        @Bean Events events() { return new Events(); }
        @Bean DeviceCommandService nextCommand() { return mock(DeviceCommandService.class); }

        @Bean
        AutoWateringOrchestrator orchestrator(DeviceCommandService commandService) {
            return new AutoWateringOrchestrator(commandService, null, null, null,
                    new DeviceCommandProperties(120, 30, 30, true, true, 8, 17, 60, true, 10, 16,
                            true, 600, 9000, 8, 22, 15, 6));
        }
    }
}
