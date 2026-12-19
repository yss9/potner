package qa;

import com.potner.alert.application.AlertEvaluationService;
import com.potner.command.application.*;
import com.potner.command.config.DeviceCommandProperties;
import com.potner.command.domain.DeviceCommandRepository;
import com.potner.device.domain.IotDeviceRepository;
import com.potner.location.domain.RobotLocationRepository;
import com.potner.mqtt.application.SensorTelemetryMessageProcessor;
import com.potner.mqtt.application.SensorTelemetryTopicParser;
import com.potner.mqtt.application.SensorTelemetryValueValidator;
import com.potner.plant.domain.PlantRepository;
import com.potner.sensor.application.SensorReadingService;
import com.potner.sensor.config.SensorQueryProperties;
import com.potner.sensor.domain.SensorReadingRepository;
import jakarta.persistence.EntityManagerFactory;
import jakarta.validation.Validator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.hibernate.validator.HibernateValidator;
import org.hibernate.validator.messageinterpolation.ParameterMessageInterpolator;
import org.mockito.Mockito;
import org.springframework.context.annotation.*;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableTransactionManagement
@EnableJpaRepositories(basePackageClasses = {DeviceCommandRepository.class, SensorReadingRepository.class,
        IotDeviceRepository.class, PlantRepository.class, RobotLocationRepository.class})
@Import({DeviceCommandService.class, DeviceCommandResultService.class, AutoWateringOrchestrator.class,
        CommandResultMessageProcessor.class, CommandResultTopicParser.class, SensorReadingService.class,
        SensorTelemetryMessageProcessor.class, SensorTelemetryTopicParser.class, SensorTelemetryValueValidator.class,
        DurableDispatch.class})
public class LocalContext {
    @Bean DataSource dataSource() {
        String url = System.getenv("PORTFOLIO_LAB_URL");
        if (url == null || !url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/portfolio_lab\\?.*") ||
                System.getenv("PORTFOLIO_LAB_DATADIR") == null) throw new IllegalStateException("local lab only");
        return new DriverManagerDataSource(url, System.getenv("SPRING_DATASOURCE_USERNAME"),
                System.getenv("SPRING_DATASOURCE_PASSWORD"));
    }

    @Bean LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource ds) {
        var factory = new LocalContainerEntityManagerFactoryBean();
        factory.setDataSource(ds);
        factory.setPackagesToScan("com.potner");
        factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "none", "hibernate.jdbc.time_zone", "UTC"));
        return factory;
    }

    @Bean JpaTransactionManager transactionManager(EntityManagerFactory factory, DataSource ds) {
        var tx = new JpaTransactionManager(factory);
        tx.setDataSource(ds);
        return tx;
    }

    @Bean JdbcTemplate db(DataSource ds) { return new JdbcTemplate(ds); }
    @Bean Clock clock() { return Clock.fixed(Instant.parse("2026-12-10T02:30:00Z"), ZoneOffset.UTC); }
    @Bean ObjectMapper json() { return JsonMapper.builder().findAndAddModules().build(); }
    @Bean Validator validator() {
        return jakarta.validation.Validation.byProvider(HibernateValidator.class).configure()
                .messageInterpolator(new ParameterMessageInterpolator()).buildValidatorFactory().getValidator();
    }
    @Bean SensorQueryProperties sensorProperties() { return new SensorQueryProperties("Z", 60, 7, 30); }
    @Bean DeviceCommandProperties properties() {
        return new DeviceCommandProperties(120, 30, 30, true, true, 8, 17, 60, true, 10, 16,
                true, 600, 9000, 8, 22, 15, 6);
    }

    @Bean AlertEvaluationService alerts() { return Mockito.mock(AlertEvaluationService.class); }
    @Bean Completions completions() { return new Completions(); }
    static final class Completions {
        final List<String> ids = new ArrayList<>();
        @TransactionalEventListener
        public void accept(DeviceCommandCompletedEvent event) { ids.add(event.requestId()); }
    }
}
