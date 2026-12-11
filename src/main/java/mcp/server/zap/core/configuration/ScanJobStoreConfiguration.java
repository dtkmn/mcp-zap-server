package mcp.server.zap.core.configuration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.SqliteScanJobStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

@Slf4j
@Configuration
@EnableConfigurationProperties({ScanJobStoreProperties.class, ScanLaunchSafetyProperties.class})
public class ScanJobStoreConfiguration {

    @Bean
    @DependsOnDatabaseInitialization
    ScanJobStore scanJobStore(ScanJobStoreProperties properties, ObjectProvider<ObjectMapper> objectMapperProvider,
                              ScanLaunchSafetyProperties storage, ScanHistoryLedgerProperties history,
                              @Value("${zap.report.directory:/zap/wrk}") String reportRoot,
                              @Value("${zap.automation.local-directory:/zap/wrk/automation}") String automationRoot) {
        ObjectMapper objectMapper = objectMapperProvider.getIfAvailable(ObjectMapper::new);
        String backend = properties.getBackend() == null ? ScanJobStoreProperties.SQLITE : properties.getBackend().trim();
        if (ScanJobStoreProperties.isPostgres(backend)) {
            if (properties.getPostgres().getUrl() == null || properties.getPostgres().getUrl().isBlank()) {
                throw new IllegalStateException("Postgres scan job storage requires its URL; refusing a local fallback that could lose launch ownership");
            }
            try {
                log.info("Scan job store backend: postgres");
                return new PostgresScanJobStore(properties.getPostgres(), objectMapper, history.getPostgres().getTableName());
            } catch (RuntimeException e) {
                throw new IllegalStateException("Postgres scan job initialization failed; launch ownership must not fall back to local storage", e);
            }
        }

        if (!ScanJobStoreProperties.isSqlite(backend)) {
            throw new IllegalArgumentException("Unknown scan job store backend '" + backend
                    + "'. Choose sqlite with a fresh private state directory, or select postgres.");
        }
        Path directory = Path.of(storage.getJournalDirectory());
        requirePrivateDirectory(directory, List.of(Path.of(reportRoot), Path.of(automationRoot)));
        SqliteScanJobStore store = new SqliteScanJobStore(directory.resolve("scan-jobs.sqlite"), objectMapper);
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
