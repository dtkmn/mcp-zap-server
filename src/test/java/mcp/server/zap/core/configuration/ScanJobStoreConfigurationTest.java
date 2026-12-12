package mcp.server.zap.core.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import javax.crypto.SecretKey;
import mcp.server.zap.McpServerApplication;
import mcp.server.zap.core.gateway.EngineRuntimeAccess;
import mcp.server.zap.core.history.ScanHistoryLedgerService;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.ScanHistoryMcpToolsService;
import mcp.server.zap.core.service.ScanWorkflowService;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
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
import org.springframework.core.env.SystemEnvironmentPropertySource;
import tools.jackson.databind.ObjectMapper;

class ScanJobStoreConfigurationTest {
    @TempDir Path root;

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void explicitPostgresCannotLoseLaunchAuthorityThroughBlankUrlFallback(boolean failFast) {
        ScanJobStoreProperties properties = new ScanJobStoreProperties();
        properties.getPostgres().setFailFast(failFast);
        assertThatThrownBy(() -> createPostgres(properties)).hasMessageContaining("requires its URL");
    }

    @Test
    void failedPostgresConstructionCannotFallBackToMemory() {
        ScanJobStoreProperties properties = new ScanJobStoreProperties();
        properties.getPostgres().setUrl("jdbc:postgresql://unused.invalid/fixture");
        properties.getPostgres().setTableName("invalid;table");
        assertThatThrownBy(() -> createPostgres(properties)).hasMessageContaining("must not fall back to local storage");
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
    void defaultSqliteRetainsHeldJobOperationAndReportHistoryAcrossMcpRestart() throws Exception {
        Path state = root.toRealPath().resolve("state");
        String target = "https://127.0.0.1";
        String reportId;
        String operationId;
        try {
            RequestIdentityHolder.set("test-client", "test-client");
            try (var first = startMcp(state)) {
                Instant now = Instant.now();
                var job = new ScanJob("job-7", ScanJobType.ACTIVE_SCAN,
                        Map.of("targetUrl", target, "recurse", "true", "policy", ""), now, 1, "test-client", "request-7");
                job.beginLaunch(new ScanJob.LaunchAttempt("attempt-7", "controller-1", now, 2));
                job.markRunning("7");
                job.updateProgress(42);
                job.markTrackingLost();
                first.getBean(ScanJobStore.class).upsertAll(List.of(job));
                // Idempotent admission issues a handle for the held job without starting a native scan.
                String response = first.getBean(ScanWorkflowService.class).startAttack(target, "true", null, "request-7", null);
                operationId = response.lines().filter(line -> line.startsWith("Operation ID: "))
                        .map(line -> line.substring("Operation ID: ".length())).findFirst().orElseThrow();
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
                var workflow = restarted.getBean(ScanWorkflowService.class);
                assertThat(workflow.getAttackStatus(operationId)).contains("Job ID: job-7", "Status: TRACKING_LOST",
                        "Last known progress: 42%");
                RequestIdentityHolder.set("other-client", "test-client");
                assertThatThrownBy(() -> workflow.stopAttack(operationId)).hasMessageContaining("not visible");
                RequestIdentityHolder.set("test-client", "other-workspace");
                assertThatThrownBy(() -> workflow.getAttackStatus(operationId)).hasMessageContaining("not visible");
                RequestIdentityHolder.set("other-client", "other-workspace");
                for (String id : List.of("job:job-7", reportId)) {
                    assertThatThrownBy(() -> tools.getHistoryEntry(id))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessage("No scan history entry found for ID: " + id);
                }
            }
            // Two contexts in one JVM used to share the same static signing secret even with different databases.
            RequestIdentityHolder.set("test-client", "test-client");
            try (var separate = startMcp(root.toRealPath().resolve("other-state"))) {
                assertThatThrownBy(() -> separate.getBean(ScanWorkflowService.class).stopAttack(operationId))
                        .hasMessageContaining("signature is invalid");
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

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void dedicatedEnvironmentSecretTakesPrecedenceOverJwtUnlessBlank(boolean dedicated) throws IOException {
        Path state = root.toRealPath().resolve("state");
        String jwt = "synthetic-jwt-secret-for-fallback-testing";
        String operation = dedicated ? "synthetic-operation-secret-for-testing" : " ";
        var env = new SystemEnvironmentPropertySource("testEnv",
                Map.of("MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET", operation, "JWT_SECRET", jwt));
        storeContext(state).withInitializer(context -> context.getEnvironment().getPropertySources().addFirst(env))
                .run(context -> {
                    assertThat(context.getBean(SecretKey.class).getEncoded())
                            .isEqualTo((dedicated ? operation : jwt).getBytes(StandardCharsets.UTF_8));
                    assertThat(state.resolve("operation-signing.key")).doesNotExist();
                });
    }

    @Test
    void postgresRequiresASharedPrivateSigningSecret() {
        var configuration = new ScanJobStoreConfiguration();
        var postgres = mock(PostgresScanJobStore.class);
        assertThatThrownBy(() -> configuration.operationSigningKey(postgres, " ", ""))
                .hasMessageContaining("all MCP replicas");
        assertThatThrownBy(() -> configuration.operationSigningKey(postgres, "weak", ""))
                .hasMessageContaining("at least 32 characters");
        assertThatThrownBy(() -> configuration.operationSigningKey(postgres, "", "your-jwt-secret-key-at-least-32-bytes-here"))
                .hasMessageContaining("placeholder");
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "replaced", "truncated", "readable-by-others", "linked"})
    void sqliteRefusesMissingDamagedOrExposedSigningKeys(String damage) throws IOException {
        Path state = root.toRealPath().resolve("state");
        var runner = storeContext(state).withPropertyValues("mcp.server.guided.operation-signing-secret=", "JWT_SECRET=");
        Path key = state.resolve("operation-signing.key");
        runner.run(context -> assertThat(context).hasNotFailed());
        assertThat(Files.getPosixFilePermissions(key)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        assertThat(Files.size(key)).isEqualTo(32);
        switch (damage) {
            case "missing" -> Files.delete(key);
            case "replaced" -> Files.write(key, new byte[32]);
            case "truncated" -> Files.write(key, new byte[31]);
            case "readable-by-others" -> Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r--r--"));
            case "linked" -> Files.createSymbolicLink(key, Files.move(key, state.resolve("target")));
            default -> throw new AssertionError(damage);
        }
        runner.run(context -> assertThat(context.getStartupFailure()).hasMessageContaining("operation signing key"));
    }

    @Test
    void unpairedKeyIsPreservedWhileAnOperatorSuppliesAReplacement() throws IOException {
        Path state = root.toRealPath().resolve("state");
        var runner = storeContext(state).withPropertyValues("JWT_SECRET=");
        var external = runner.withPropertyValues("mcp.server.guided.operation-signing-secret=synthetic-external-key-for-recovery");
        external.run(context -> assertThat(context).hasNotFailed());
        // Simulate a first local key written before its fingerprint reached SQLite.
        Path key = Files.write(state.resolve("operation-signing.key"), new byte[32]);
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        runner.withPropertyValues("mcp.server.guided.operation-signing-secret=").run(context ->
                assertThat(context.getStartupFailure()).hasMessageContaining("Unpaired SQLite operation signing key"));
        external.run(context -> assertThat(context).hasNotFailed());
        assertThat(Files.readAllBytes(key)).isEqualTo(new byte[32]);
    }

    private static ConfigurableApplicationContext startMcp(Path state) {
        return new SpringApplicationBuilder(McpServerApplication.class, OfflineEngine.class)
                .profiles("test")
                .run("--server.address=127.0.0.1", "--server.port=0",
                        "--mcp.server.guided.operation-signing-secret=", "--JWT_SECRET=",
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

    private ScanJobStore createPostgres(ScanJobStoreProperties properties) {
        var mapper = new DefaultListableBeanFactory().getBeanProvider(ObjectMapper.class);
        return new ScanJobStoreConfiguration().postgresJobStore(properties, mapper, new ScanHistoryLedgerProperties());
    }

    private SqliteScanJobStore createSqlite(Path directory) throws IOException {
        var mapper = new DefaultListableBeanFactory().getBeanProvider(ObjectMapper.class);
        return new ScanJobStoreConfiguration().sqliteJobStore(mapper, directory.toString(),
                root.toRealPath().resolve("reports").toString(), root.toRealPath().resolve("automation").toString());
    }
}
