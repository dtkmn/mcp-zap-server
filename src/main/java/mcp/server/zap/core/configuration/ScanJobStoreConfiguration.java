package mcp.server.zap.core.configuration;

import javax.sql.DataSource;
import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import tools.jackson.databind.ObjectMapper;

@Slf4j
@Configuration
@EnableConfigurationProperties({ScanJobStoreProperties.class, ScanLaunchSafetyProperties.class})
public class ScanJobStoreConfiguration {

    // Check before either Flyway or the job store can open a database.
    @Bean
    static BeanFactoryPostProcessor validateStorageProfiles(Environment environment) {
        return beanFactory -> {
            if (environment.containsProperty("zap.scan.jobs.store.backend")
                    || environment.containsProperty("zap.scan.queue.store.backend")) {
                throw new IllegalStateException("Remove ZAP_SCAN_JOBS_STORE_BACKEND or ZAP_SCAN_QUEUE_STORE_BACKEND "
                        + "(zap.scan.jobs.store.backend or zap.scan.queue.store.backend). "
                        + "PostgreSQL is the sole runtime database; configure ZAP_SCAN_JOBS_STORE_POSTGRES_URL.");
            }
            if (environment.matchesProfiles("sqlite")) {
                throw new IllegalStateException("SQLite storage was removed in v0.20.0. "
                        + "Remove 'sqlite' from spring.profiles.active and configure PostgreSQL via "
                        + "ZAP_SCAN_JOBS_STORE_POSTGRES_URL.");
            }
            if (environment.containsProperty("ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY")
                    || environment.containsProperty("zap.scan.jobs.launch-safety.journal-directory")) {
                throw new IllegalStateException("Remove ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY or "
                        + "zap.scan.jobs.launch-safety.journal-directory. Launch ownership is stored in PostgreSQL.");
            }
        };
    }

    // Boot builds the pool from the same database settings used for session locks.
    @Bean
    @Profile("!test | postgres")
    JdbcConnectionDetails postgresConnectionDetails(ScanJobStoreProperties properties) {
        var postgres = properties.getPostgres();
        if (postgres.getUrl() == null || postgres.getUrl().isBlank()) {
            throw new IllegalStateException("Postgres scan job storage requires its URL; refusing a local fallback that could lose launch ownership");
        }
        return postgres;
    }

    @Bean("scanJobStore")
    @Profile("!test | postgres")
    @DependsOnDatabaseInitialization
    PostgresScanJobStore postgresJobStore(DataSource dataSource, ScanJobStoreProperties properties,
                                          ObjectProvider<ObjectMapper> objectMapper, ScanHistoryLedgerProperties history) {
        try {
            log.info("Scan job store backend: postgres");
            return new PostgresScanJobStore(dataSource, properties.getPostgres(), objectMapper.getIfAvailable(ObjectMapper::new),
                    history.getPostgres().getTableName());
        } catch (RuntimeException e) {
            throw new IllegalStateException("Postgres scan job initialization failed; launch ownership must not fall back to local storage", e);
        }
    }
}
