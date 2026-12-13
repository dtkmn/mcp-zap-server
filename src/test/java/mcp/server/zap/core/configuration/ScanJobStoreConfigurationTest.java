package mcp.server.zap.core.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import mcp.server.zap.McpServerApplication;
import mcp.server.zap.core.gateway.EngineRuntimeAccess;
import mcp.server.zap.core.history.ScanHistoryLedgerService;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.ScanHistoryMcpToolsService;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.SqliteScanJobStore;
import mcp.server.zap.core.service.protection.RequestIdentityHolder;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.ObjectMapper;

class ScanJobStoreConfigurationTest {
    @TempDir Path root;

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void explicitPostgresCannotLoseLaunchAuthorityThroughBlankUrlFallback(boolean failFast) {
        ScanJobStoreProperties properties = new ScanJobStoreProperties();
        properties.getPostgres().setFailFast(failFast);
        assertThatThrownBy(() -> new ScanJobStoreConfiguration().postgresConnectionDetails(properties))
                .hasMessageContaining("requires its URL");
    }

    @Test
    void failedPostgresConstructionCannotFallBackToMemory() {
        ScanJobStoreProperties properties = new ScanJobStoreProperties();
        properties.getPostgres().setUrl("jdbc:postgresql://unused.invalid/fixture");
        properties.getPostgres().setTableName("invalid;table");
        var mapper = new DefaultListableBeanFactory().getBeanProvider(ObjectMapper.class);
        assertThatThrownBy(() -> new ScanJobStoreConfiguration().postgresJobStore(
                mock(DataSource.class), properties, mapper, new ScanHistoryLedgerProperties()))
                .hasMessageContaining("must not fall back to local storage");
    }

    @Test
    void explicitSqliteReopensTheDefaultDatabase() throws IOException {
        Path state = root.toRealPath().resolve("state");
        var runner = storeContext(state);
        runner.run(first -> {
            var store = first.getBean(SqliteScanJobStore.class);
            store.admitQueuedJob(new ScanJob("job-7", ScanJobType.ACTIVE_SCAN, Map.of(), Instant.now(), 1));
        });
        runner.withPropertyValues("spring.profiles.active=sqlite").run(reopened ->
                assertThat(reopened.getBean(SqliteScanJobStore.class).load("job-7")).isPresent());
    }

    @Test
    void defaultSqliteRetainsHeldJobAndReportHistoryAcrossMcpRestart() throws Exception {
        Path state = root.toRealPath().resolve("state");
        String target = "https://example.test";
        String reportId;
        try {
            RequestIdentityHolder.set("test-client", "test-client");
            try (var first = startMcp(state)) {
                assertThat(first.getBeansOfType(DataSource.class)).isEmpty();
                Instant now = Instant.now();
                var job = new ScanJob("job-7", ScanJobType.ACTIVE_SCAN, Map.of("targetUrl", target),
                        now, 1, "test-client", null);
                job.beginLaunch(new ScanJob.LaunchAttempt("attempt-7", "controller-1", now, 2));
                job.markRunning("7");
                job.updateProgress(42);
                job.markTrackingLost();
                first.getBean(ScanJobStore.class).upsertAll(List.of(job));
                first.getBean(ScanHistoryLedgerService.class).recordReportArtifact(
                        "/reports/scan-7.html", "traditional-html", target, Map.of());

                var tools = first.getBean(ScanHistoryMcpToolsService.class);
                String reports = tools.exportHistory("report_artifact", "generated", target, 10);
                reportId = new ObjectMapper().readTree(reports).at("/entries/0/id").asString();
                assertThat(reportId).isNotBlank();
                assertHeldJobAndReport(tools, reportId);
            }

            try (var database = DriverManager.getConnection("jdbc:sqlite:" + state.resolve("scan-jobs.sqlite").toUri());
                 var query = database.createStatement();
                 var rows = query.executeQuery("""
                         SELECT (SELECT job_id FROM scan_jobs), (SELECT ledger_id FROM scan_history_entries)
                         """)) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("job-7");
                assertThat(rows.getString(2)).isEqualTo(reportId);
            }
            try (var restarted = startMcp(state)) {
                var tools = restarted.getBean(ScanHistoryMcpToolsService.class);
                assertHeldJobAndReport(tools, reportId);
                RequestIdentityHolder.set("other-client", "other-workspace");
                for (String id : List.of("job:job-7", reportId)) {
                    assertThatThrownBy(() -> tools.getHistoryEntry(id))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessage("No scan history entry found for ID: " + id);
                }
            }
        } finally {
            RequestIdentityHolder.clear();
        }
    }

    private static void assertHeldJobAndReport(ScanHistoryMcpToolsService tools, String reportId) {
        assertThat(tools.getHistoryEntry("job:job-7")).contains("Status: tracking_lost",
                "Backend Reference: 7", "Last known progress: 42%", "launchAttemptId: attempt-7",
                "reconciliationVersion: 2", "Workspace: test-client");
        assertThat(tools.getHistoryEntry(reportId)).contains("Evidence Type: report_artifact",
                "Artifact Location: /reports/scan-7.html", "Workspace: test-client");
    }

    private static ConfigurableApplicationContext startMcp(Path state) {
        return new SpringApplicationBuilder(McpServerApplication.class, OfflineEngine.class)
                .profiles("test")
                .run("--server.address=127.0.0.1", "--server.port=0",
                        "--mcp.data.directory=" + state);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class OfflineEngine {
        @Bean @Primary
        EngineRuntimeAccess offlineRuntimeAccess() {
            return mock(EngineRuntimeAccess.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"zap.scan.jobs.store.backend", "zap.scan.queue.store.backend"})
    void retiredBackendSelectorFailsBeforeCreatingSqlite(String key) throws IOException {
        Path state = root.toRealPath().resolve("state");
        storeContext(state).withPropertyValues(key + "=postgres").run(context ->
                assertThat(context.getStartupFailure()).hasMessageContaining("SPRING_PROFILES_ACTIVE=postgres"));
        assertThat(state).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY", "zap.scan.jobs.launch-safety.journal-directory"})
    void retiredDirectorySettingCannotSilentlySwitchQueues(String key) throws IOException {
        Path data = root.toRealPath().resolve("data");
        storeContext(data).withPropertyValues(key + "=" + root.resolve("old")).run(context ->
                assertThat(context.getStartupFailure()).hasMessageContaining("MCP_DATA_DIRECTORY"));
        assertThat(data).doesNotExist();
    }

    @Test
    void conflictingStorageProfilesFailBeforeOpeningAStore() throws IOException {
        Path state = root.toRealPath().resolve("state");
        storeContext(state).withPropertyValues("spring.profiles.active=sqlite,postgres").run(context ->
                assertThat(context.getStartupFailure()).hasMessageContaining("sqlite and postgres"));
        assertThat(state).doesNotExist();
    }

    private ApplicationContextRunner storeContext(Path state) {
        return new ApplicationContextRunner().withUserConfiguration(ScanJobStoreConfiguration.class)
                .withBean(ScanHistoryLedgerProperties.class)
                .withPropertyValues("mcp.data.directory=" + state);
    }

    @Test
    void oldJournalBlocksStartupBeforeTheStoreCreatesFiles() throws IOException {
        Path directory = Files.createDirectory(root.toRealPath().resolve("state"));
        Path journal = Files.writeString(directory.resolve("launches.properties"), "original journal");
        assertThatThrownBy(() -> createSqlite(directory))
                .hasMessageContaining("launches.properties").hasMessageContaining("fresh private state directory");
        assertThat(Files.readString(journal)).isEqualTo("original journal");
        try (var entries = Files.list(directory)) {
            assertThat(entries.toList()).containsExactly(journal);
        }
    }

    @Test
    void rejectsPublicArtifactDirectoryBeforeCreatingDatabase() throws IOException {
        Path reports = root.toRealPath().resolve("reports");
        assertThatThrownBy(() -> createSqlite(reports.resolve("state")))
                .hasMessageContaining("separate from report and automation roots");
        assertThat(reports).doesNotExist();
    }

    private SqliteScanJobStore createSqlite(Path directory) throws IOException {
        var mapper = new DefaultListableBeanFactory().getBeanProvider(ObjectMapper.class);
        return new ScanJobStoreConfiguration().sqliteJobStore(mapper, directory.toString(),
                root.toRealPath().resolve("reports").toString(), root.toRealPath().resolve("automation").toString());
    }
}
