package mcp.server.zap.core.configuration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import javax.sql.DataSource;
import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.SqliteScanJobStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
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
                        + "Set SPRING_PROFILES_ACTIVE=postgres for PostgreSQL, or use the default SQLite store.");
            }
            if (environment.matchesProfiles("sqlite & postgres")) {
                throw new IllegalStateException("The sqlite and postgres storage profiles cannot be active together. "
                        + "Choose one in spring.profiles.active.");
            }
            if (!environment.matchesProfiles("postgres") && (environment.containsProperty("ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY")
                    || environment.containsProperty("zap.scan.jobs.launch-safety.journal-directory"))) {
                throw new IllegalStateException("Remove ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY or "
                        + "zap.scan.jobs.launch-safety.journal-directory. Use MCP_DATA_DIRECTORY for private SQLite storage.");
            }
        };
    }

    // Boot builds the pool from the same database settings used for session locks.
    @Bean
    @Profile("postgres")
    JdbcConnectionDetails postgresConnectionDetails(ScanJobStoreProperties properties) {
        var postgres = properties.getPostgres();
        if (postgres.getUrl() == null || postgres.getUrl().isBlank()) {
            throw new IllegalStateException("Postgres scan job storage requires its URL; refusing a local fallback that could lose launch ownership");
        }
        return postgres;
    }

    @Bean("scanJobStore")
    @Profile("postgres")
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

    @Bean("scanJobStore")
    @Profile("!postgres")
    @DependsOnDatabaseInitialization
    SqliteScanJobStore sqliteJobStore(ObjectProvider<ObjectMapper> objectMapper,
                                     @Value("${mcp.data.directory}") String dataDirectory,
                                     @Value("${zap.report.directory:/zap/wrk}") String reportRoot,
                                     @Value("${zap.automation.local-directory:/zap/wrk/automation}") String automationRoot) {
        Path directory = Path.of(dataDirectory);
        requirePrivateDirectory(directory, List.of(Path.of(reportRoot), Path.of(automationRoot)));
        SqliteScanJobStore store = new SqliteScanJobStore(directory.resolve("scan-jobs.sqlite"), objectMapper.getIfAvailable(ObjectMapper::new));
        log.info("Scan job store backend: sqlite");
        return store;
    }

    private static void requirePrivateDirectory(Path directory, List<Path> artifactRoots) {
        if (!directory.isAbsolute() || directory.getNameCount() == 0 || !directory.equals(directory.normalize())) {
            throw new IllegalArgumentException("SQLite job storage requires a dedicated, absolute directory");
        }
        try {
            Path state = canonicalPath(directory);
            for (Path root : artifactRoots) {
                Path artifact = canonicalPath(root.toAbsolutePath());
                if (state.startsWith(artifact) || artifact.startsWith(state)) {
                    throw new IllegalArgumentException("SQLite job storage must be separate from report and automation roots");
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot verify private SQLite job storage directory", e);
        }
    }

    private static Path canonicalPath(Path path) throws IOException {
        Path existing = path;
        while (Files.notExists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        return existing.toRealPath().resolve(existing.relativize(path)).normalize();
    }
}
