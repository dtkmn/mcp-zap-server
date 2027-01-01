package mcp.server.zap.core.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import mcp.server.zap.core.gateway.ZapEngineReportAccess;
import mcp.server.zap.core.configuration.ApiKeyProperties;
import mcp.server.zap.core.service.queue.ScanJobRouting;
import mcp.server.zap.core.service.queue.ObservationWriterGuard;
import mcp.server.zap.core.configuration.ScanJobStoreProperties;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.gateway.GatewayRecordFactory;
import mcp.server.zap.core.gateway.TimeoutZapClientApi;
import mcp.server.zap.core.gateway.ZapEngineAdapter;
import mcp.server.zap.core.gateway.ZapEngineAjaxSpiderExecution;
import mcp.server.zap.core.gateway.ZapEngineScanExecution;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.service.auth.bootstrap.AuthSessionService;
import mcp.server.zap.core.service.authz.ToolActionAvailability;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.queue.ScanJobLaunchSafety;
import mcp.server.zap.core.service.queue.leadership.SingleNodeQueueLeadershipCoordinator;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import org.zaproxy.clientapi.core.ApiResponseSet;
import org.zaproxy.clientapi.core.ClientApi;
import tools.jackson.databind.ObjectMapper;

/**
 * Full end-to-end verification running a real ZAP 2.17.1 container with the freshly built
 * MCP ZAP companion add-on (.zap), real PostgreSQL 16 (Flyway V1-V13 + NOBYPASSRLS roles),
 * and two independent MCP queue replicas (Pod A and Pod B) across all four scan types.
 */
@Tag("docker")
@Testcontainers
class CompanionUnifiedStatusHandoverDockerTest {
    private static final String ZAP_API_KEY = "e2e-companion-api-key";
    private static final String SHARED_SIGNING_SECRET = "e2e-shared-operation-signing-secret";
    private static final String OBSERVER_ROLE = "mcp_zap_e2e_observer";
    private static final String RUNTIME_ROLE = "mcp_zap_e2e_runtime";
    private static final String ROLE_PASSWORD = "e2e-role-password";
    private static final String FAST_POLICY = "fast-e2e-policy";

    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres")
            .withDatabaseName("zap_e2e")
            .withUsername("migrator")
            .withPassword("migrator-pass")
            .withReuse(false)
            .withCommand("postgres", "-c", "shared_buffers=32MB", "-c", "max_connections=40")
            .withCreateContainerCmdModifier(c -> c.getHostConfig()
                    .withMemory(256L * 1024 * 1024).withNanoCPUs(1_000_000_000L));

    @Container
    static final GenericContainer<?> TARGET = new GenericContainer<>(DockerImageName.parse("nginx:1.27-alpine"))
            .withNetwork(NETWORK)
            .withNetworkAliases("e2e-target")
            .withCopyToContainer(Transferable.of("""
                    server {
                        listen 80;
                        root /usr/share/nginx/html;
                        index index.html;
                        location = /slow-page { limit_rate 1024; }
                        location / { try_files $uri $uri/ =404; }
                    }
                    """), "/etc/nginx/conf.d/default.conf")
            .withCopyToContainer(Transferable.of("""
                    <!doctype html>
                    <html><body><h1>Fast E2E Target</h1><a href="/leaf.html">Leaf</a></body></html>
                    """), "/usr/share/nginx/html/fast.html")
            .withCopyToContainer(Transferable.of("<!doctype html><html><body>Leaf page</body></html>"),
                    "/usr/share/nginx/html/leaf.html")
            .withCopyToContainer(Transferable.of("""
                    <!doctype html>
                    <html><body><a href="/slow-page">Slow</a></body></html>
                    """), "/usr/share/nginx/html/slow-crawl.html")
            .withCopyToContainer(Transferable.of("x".repeat(12 * 1024)),
                    "/usr/share/nginx/html/slow-page")
            .withCopyToContainer(Transferable.of("""
                    <!doctype html>
                    <html><body><h1>Slow Attack Fixture</h1>
                    <form action="/fast.html" method="get">
                    <input name="a" value="1"/><input name="b" value="2"/><input name="c" value="3"/>
                    </form></body></html>
                    """), "/usr/share/nginx/html/attack-params.html")
            .withCopyToContainer(Transferable.of("""
                    <!doctype html>
                    <html><body><h1>JS E2E Fixture</h1>
                    <script>fetch('/js-discovered');</script>
                    </body></html>
                    """), "/usr/share/nginx/html/js-app.html")
            .withCopyToContainer(Transferable.of("Discovered via JavaScript"),
                    "/usr/share/nginx/html/js-discovered")
            .withCopyToContainer(Transferable.of("<!doctype html><html><body>Index</body></html>"),
                    "/usr/share/nginx/html/index.html")
            .withExposedPorts(80)
            .waitingFor(Wait.forHttp("/"));

    private static GenericContainer<?> zap;
    private static ClientApi zapClient;
    private static HikariDataSource runtimePool;
    private static PostgresScanJobStore runtimeStore;
    private static String zapInstanceId;

    @BeforeAll
    static void startCluster() throws Exception {
        Path addonArchive = resolveAddonArchive();
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/postgresql")
                .load()
                .migrate();

        try (Connection conn = POSTGRES.createConnection(""); Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE ROLE " + OBSERVER_ROLE + " LOGIN PASSWORD '" + ROLE_PASSWORD + "' NOSUPERUSER NOBYPASSRLS");
            stmt.execute("GRANT USAGE ON SCHEMA public TO " + OBSERVER_ROLE);
            stmt.execute("GRANT SELECT, INSERT, UPDATE ON TABLE scan_engine_observations TO " + OBSERVER_ROLE);
            stmt.execute("GRANT EXECUTE ON FUNCTION mcp_zap_publish_observation_probe(text,text,text) TO " + OBSERVER_ROLE);

            stmt.execute("CREATE ROLE " + RUNTIME_ROLE + " LOGIN PASSWORD '" + ROLE_PASSWORD + "' NOSUPERUSER NOBYPASSRLS");
            stmt.execute("GRANT USAGE ON SCHEMA public TO " + RUNTIME_ROLE);
            stmt.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE scan_jobs, scan_history_entries TO " + RUNTIME_ROLE);
            stmt.execute("GRANT SELECT ON TABLE scan_engine_observations TO " + RUNTIME_ROLE);
            stmt.execute("GRANT EXECUTE ON FUNCTION mcp_zap_consume_observation_probe(text,text,text,regclass) TO " + RUNTIME_ROLE);
            stmt.execute("INSERT INTO scan_engine_observation_readers (reader_role) VALUES ('" + RUNTIME_ROLE + "')");
        }

        zap = ZapDockerTestSupport.zapContainer(
                        "-config", "api.disablekey=false",
                        "-config", "api.key=" + ZAP_API_KEY)
                .withNetwork(NETWORK)
                .withSharedMemorySize(512L * 1024 * 1024L)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(addonArchive),
                        "/zap/plugin/" + addonArchive.getFileName())
                .withEnv("MCPZAP_OBSERVATION_POSTGRES_URL", "jdbc:postgresql://postgres:5432/zap_e2e")
                .withEnv("MCPZAP_OBSERVATION_POSTGRES_USERNAME", OBSERVER_ROLE)
                .withEnv("MCPZAP_OBSERVATION_POSTGRES_PASSWORD", ROLE_PASSWORD)
                .withEnv("MCPZAP_OBSERVATION_POLL_INTERVAL_MS", "500");
        zap.start();

        zapClient = new TimeoutZapClientApi(zap.getHost(), zap.getMappedPort(8090), ZAP_API_KEY, 5_000, 30_000);
        ZapDockerTestSupport.awaitZapApiReady(zapClient);

        ApiResponseSet reportContext = (ApiResponseSet) zapClient.callApi("POST", "mcpzap", "action", "reportContext", Map.of());
        zapInstanceId = reportContext.getStringValue("instanceId");
        assertThat(zapInstanceId).isNotBlank();

        try (Connection conn = POSTGRES.createConnection("");
             PreparedStatement writer = conn.prepareStatement(
                     "INSERT INTO scan_engine_observation_writers (writer_role, instance_id) VALUES (?, ?)")) {
            writer.setString(1, OBSERVER_ROLE);
            writer.setString(2, zapInstanceId);
            assertThat(writer.executeUpdate()).isEqualTo(1);
        }

        // Configure a lightweight active scan policy for deterministic fast natural completion.
        zapClient.ascan.addScanPolicy(FAST_POLICY, "LOW", "MEDIUM");
        zapClient.ascan.disableAllScanners(FAST_POLICY);
        zapClient.ascan.enableScanners("6", FAST_POLICY);

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(POSTGRES.getJdbcUrl());
        config.setUsername(RUNTIME_ROLE);
        config.setPassword(ROLE_PASSWORD);
        config.setMaximumPoolSize(6);
        runtimePool = new HikariDataSource(config);
        ScanJobStoreProperties.Postgres postgresProps = new ScanJobStoreProperties().getPostgres();
        postgresProps.setUrl(POSTGRES.getJdbcUrl());
        postgresProps.setUsername(RUNTIME_ROLE);
        postgresProps.setPassword(ROLE_PASSWORD);
        runtimeStore = new PostgresScanJobStore(runtimePool, postgresProps, new ObjectMapper());
    }

    @AfterAll
    static void stopCluster() {
        if (runtimePool != null) {
            runtimePool.close();
        }
        if (zap != null) {
            zap.stop();
        }
    }

    @Test
    void activeScanSupportsScanStartAndDistinguishesNaturalCompletionFromExternalStopAcrossHandover() throws Exception {
        zapClient.core.accessUrl("http://e2e-target/fast.html", "true");
        zapClient.core.accessUrl("http://e2e-target/attack-params.html?a=1&b=2&c=3", "true");

        // 1) Natural Active Scan completion while Pod A goes offline -> Pod B auto-settles to SUCCEEDED and frees capacity.
        McpReplica podA = createReplica("pod-a-ascan-complete", 1, 5);
        String fastOpId;
        String fastJobId;
        try {
            String started = podA.workflow.startAttack("http://e2e-target/fast.html", "false", FAST_POLICY, null, null);
            fastOpId = extractLine(started, "Operation ID: ");
            fastJobId = extractLine(started, "Job ID: ");

            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).untilAsserted(() -> {
                ScanJob job = runtimeStore.loadStrict(fastJobId).orElseThrow();
                assertThat(job.getZapScanId()).isNotBlank();
                assertThat(job.getLaunchAttempt().acceptanceOrigin()).isNotNull();
                assertThat(job.getLaunchAttempt().acceptanceOrigin().instanceId().toString()).isEqualTo(zapInstanceId);
                assertThat(job.getLaunchAttempt().acceptanceOrigin().observationRunId()).isNotNull();
            });
        } finally {
            podA.close();
        }

        // Expiry permits B to fence A's receipt. Only a verified terminal observation frees the slot.
        expireClaim(fastJobId, podA.workerId());
        McpReplica podB = createReplica("pod-b-ascan-complete", 1, 5);
        try {
            await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
                podB.queue.processQueue();
                ScanJob settled = runtimeStore.loadStrict(fastJobId).orElseThrow();
                assertThat(settled.getStatus()).isEqualTo(ScanJobStatus.SUCCEEDED);
                assertThat(settled.getCompletedAt()).isNotNull();
                assertThat(settled.getLastKnownProgress()).isEqualTo(100);
                assertThat(settled.getLaunchAttempt().resolutionVersion()).isEqualTo(1);
            });

            String status = podB.workflow.getOperationStatus(fastOpId);
            assertThat(status)
                    .contains("Status: SUCCEEDED\nOutcome: CONFIRMED_COMPLETE",
                            "Progress: 100%",
                            "Engine Observation State: FINISHED")
                    .doesNotContain("Queue Control State: START_OUTCOME_UNKNOWN",
                            "Controller Restrictions:", "\nStatus: START_OUTCOME_UNKNOWN");

            // Confirm the single active-scan slot was truly released by running a follow-up scan on Pod B.
            String nextStarted = podB.workflow.startAttack("http://e2e-target/fast.html", "false", FAST_POLICY, null, null);
            String nextJobId = extractLine(nextStarted, "Job ID: ");
            // A busy engine can defer a start. Check the owner before the first poll can settle the job.
            ScanJob running = await().pollDelay(Duration.ZERO).atMost(Duration.ofSeconds(30)).until(() -> {
                ScanJob next = runtimeStore.loadStrict(nextJobId).orElseThrow();
                if (next.getStatus() == ScanJobStatus.QUEUED) {
                    podB.queue.processQueueOnceForTesting();
                    return runtimeStore.loadStrict(nextJobId).orElseThrow();
                }
                return next;
            }, job -> job.getStatus() == ScanJobStatus.RUNNING);
            assertThat(running.getClaimOwnerId()).isEqualTo(podB.workerId());
            await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
                podB.queue.processQueue();
                assertThat(runtimeStore.loadStrict(nextJobId).orElseThrow().getStatus())
                        .isEqualTo(ScanJobStatus.SUCCEEDED);
            });
        } finally {
            podB.close();
        }

        // 2) Active Scan running across handover holds capacity & rejects premature reconcile; external stop auto-settles to STOPPED and unblocks waiting job.
        McpReplica podA2 = createReplica("pod-a-ascan-stop", 1, 5);
        String slowOpId;
        String slowJobId;
        String nativeScanId;
        try {
            String started = podA2.workflow.startAttack("http://e2e-target/attack-params.html?a=1&b=2&c=3", "false", null, null, null);
            slowOpId = extractLine(started, "Operation ID: ");
            slowJobId = extractLine(started, "Job ID: ");
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).untilAsserted(() -> {
                ScanJob job = runtimeStore.loadStrict(slowJobId).orElseThrow();
                assertThat(job.getZapScanId()).isNotBlank();
                assertThat(job.getLaunchAttempt().acceptanceOrigin().observationRunId()).isNotNull();
            });
            nativeScanId = runtimeStore.loadStrict(slowJobId).orElseThrow().getZapScanId();
        } finally {
            podA2.close();
        }

        // Fix the lease window explicitly so recovery is independent of runner speed.
        setClaimExpiry(slowJobId, podA2.workerId(), Instant.now().plusSeconds(300));
        String originalFence = runtimeStore.loadStrict(slowJobId).orElseThrow().getClaimFenceId();
        assertThat(originalFence).isNotBlank();
        McpReplica podB2 = createReplica("pod-b-ascan-stop", 1, 5);
        try {
            // B's startup recovery must respect A's unexpired claim despite the different controller.
            ScanJob stillOwned = runtimeStore.loadStrict(slowJobId).orElseThrow();
            assertThat(stillOwned.getStatus()).isEqualTo(ScanJobStatus.RUNNING);
            assertThat(stillOwned.getClaimOwnerId()).isEqualTo(podA2.workerId());
            assertThat(stillOwned.getClaimFenceId()).isEqualTo(originalFence);

            expireClaim(slowJobId, podA2.workerId());
            podB2.launchSafety.refreshHolds();
            ScanJob heldWhileRunning = runtimeStore.loadStrict(slowJobId).orElseThrow();
            assertThat(heldWhileRunning.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);

            // Queue a follower scan while slot 1/1 is held by the running scan.
            String followerStarted = podB2.workflow.startAttack("http://e2e-target/fast.html", "false", FAST_POLICY, null, null);
            String followerJobId = extractLine(followerStarted, "Job ID: ");
            assertThat(runtimeStore.loadStrict(followerJobId).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.QUEUED);

            // While companion reports RUNNING, operator reconciliation MUST be refused.
            await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(300)).untilAsserted(() -> {
                String liveStatus = podB2.workflow.getOperationStatus(slowOpId);
                assertThat(liveStatus)
                        .contains("Status: RUNNING\nQueue Control State: START_OUTCOME_UNKNOWN",
                                "Engine Observation State: RUNNING",
                                "Controller Restrictions:")
                        .doesNotContain("Launch Attempt ID:");
            });
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> podB2.queue.confirmTrackingLostStopped(
                    slowJobId, heldWhileRunning.getLaunchAttempt().id(),
                    heldWhileRunning.getLaunchAttempt().resolutionVersion(), "operator", "Premature"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("still RUNNING");
            assertThat(runtimeStore.loadStrict(followerJobId).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.QUEUED);

            // Now stop the scan externally in ZAP -> companion writes STOPPED_OUTCOME_UNKNOWN -> Pod B auto-settles to STOPPED and dispatches follower!
            zapClient.ascan.stop(nativeScanId);
            await().atMost(Duration.ofSeconds(45)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
                podB2.queue.processQueue();
                assertThat(runtimeStore.loadStrict(slowJobId).orElseThrow().getStatus())
                        .isEqualTo(ScanJobStatus.STOPPED);
            });

            String stoppedStatus = podB2.workflow.getOperationStatus(slowOpId);
            assertThat(stoppedStatus)
                    .contains("Status: STOPPED\nOutcome: UNCONFIRMED",
                            "Engine Observation State: STOPPED (outcome unconfirmed)")
                    .doesNotContain("Queue Control State: START_OUTCOME_UNKNOWN",
                            "Controller Restrictions:", "Status: FINISHED", "Status: SUCCEEDED", "CONFIRMED_COMPLETE");

            await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
                podB2.queue.processQueue();
                assertThat(runtimeStore.loadStrict(followerJobId).orElseThrow().getStatus())
                        .isEqualTo(ScanJobStatus.SUCCEEDED);
            });
        } finally {
            podB2.close();
        }
    }

    @Test
    void httpSpiderEventProofDistinguishesNaturalCompletionFromExternalStopAcrossHandover() throws Exception {
        // 1) Natural HTTP Spider completion while Pod A is offline -> real SpiderEventPublisher confirms FINISHED.
        McpReplica podA = createReplica("pod-a-http-complete");
        String fastOpId;
        String fastJobId;
        try {
            String started = podA.workflow.startCrawl("http://e2e-target/fast.html", "http", null, null);
            fastOpId = extractLine(started, "Operation ID: ");
            fastJobId = extractLine(started, "Job ID: ");
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).untilAsserted(() -> {
                ScanJob job = runtimeStore.loadStrict(fastJobId).orElseThrow();
                assertThat(job.getZapScanId()).isNotBlank();
                assertThat(job.getLaunchAttempt().acceptanceOrigin().observationRunId()).isNotNull();
            });
        } finally {
            podA.close();
        }

        expireClaim(fastJobId, podA.workerId());
        McpReplica podB = createReplica("pod-b-http-complete");
        try {
            podB.launchSafety.refreshHolds();
            await().atMost(Duration.ofSeconds(45)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
                String status = podB.workflow.getOperationStatus(fastOpId);
                assertThat(status)
                        .contains("Status: SUCCEEDED\nOutcome: CONFIRMED_COMPLETE",
                                "Progress: 100%",
                                "Engine Observation State: FINISHED")
                        .doesNotContain("Queue Control State: START_OUTCOME_UNKNOWN",
                                "Controller Restrictions:", "\nStatus: START_OUTCOME_UNKNOWN");
                assertThat(runtimeStore.loadStrict(fastJobId).orElseThrow().getStatus())
                        .isEqualTo(ScanJobStatus.SUCCEEDED);
            });
        } finally {
            podB.close();
        }

        // 2) HTTP Spider stopped externally mid-crawl -> SCAN_STOPPED_EVENT yields STOPPED / UNCONFIRMED.
        McpReplica podA2 = createReplica("pod-a-http-stop");
        String slowOpId;
        String slowJobId;
        String nativeSpiderId;
        try {
            String started = podA2.workflow.startCrawl("http://e2e-target/slow-crawl.html", "http", null, null);
            slowOpId = extractLine(started, "Operation ID: ");
            slowJobId = extractLine(started, "Job ID: ");
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200)).untilAsserted(() -> {
                ScanJob job = runtimeStore.loadStrict(slowJobId).orElseThrow();
                assertThat(job.getZapScanId()).isNotBlank();
                assertThat(job.getLaunchAttempt().acceptanceOrigin().observationRunId()).isNotNull();
            });
            nativeSpiderId = runtimeStore.loadStrict(slowJobId).orElseThrow().getZapScanId();
        } finally {
            podA2.close();
        }

        expireClaim(slowJobId, podA2.workerId());
        zapClient.spider.stop(nativeSpiderId);
        McpReplica podB2 = createReplica("pod-b-http-stop");
        try {
            podB2.launchSafety.refreshHolds();
            await().atMost(Duration.ofSeconds(45)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
                String status = podB2.workflow.getOperationStatus(slowOpId);
                assertThat(status)
                        .contains("Status: STOPPED\nOutcome: UNCONFIRMED",
                                "Engine Observation State: STOPPED (outcome unconfirmed)")
                        .doesNotContain("Queue Control State: START_OUTCOME_UNKNOWN",
                                "Controller Restrictions:", "Status: FINISHED", "Status: SUCCEEDED", "CONFIRMED_COMPLETE");
                assertThat(runtimeStore.loadStrict(slowJobId).orElseThrow().getStatus())
                        .isEqualTo(ScanJobStatus.STOPPED);
            });
        } finally {
            podB2.close();
        }
    }

    @Test
    void clientSpiderAndAjaxSpiderPersistStoppedAndFormatUniformlyNormallyAndAcrossHandover() throws Exception {
        // 1) Normal Client Spider run persists ScanJobStatus.STOPPED (never SUCCEEDED) and unified output.
        McpReplica podA = createReplica("pod-a-client-normal");
        try {
            String started = podA.workflow.startCrawl("http://e2e-target/js-app.html", "client", null, null);
            String opId = extractLine(started, "Operation ID: ");
            String jobId = extractLine(started, "Job ID: ");

            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
                podA.queue.processQueue();
                ScanJob job = runtimeStore.loadStrict(jobId).orElseThrow();
                assertThat(job.getStatus()).isEqualTo(ScanJobStatus.STOPPED);
            });

            String status = podA.workflow.getOperationStatus(opId);
            assertThat(status)
                    .contains("Status: STOPPED\nOutcome: UNCONFIRMED", "Progress: 100%",
                            "Accepted by ZAP instance: " + zapInstanceId)
                    .doesNotContain("Status: SUCCEEDED", "Crawl Status:", "Queue Status:", "CONFIRMED_COMPLETE");
        } finally {
            podA.close();
        }

        // 2) Client Spider Pod A -> Pod B handover projects STOPPED + UNCONFIRMED + HELD.
        McpReplica podA2 = createReplica("pod-a-client-handover");
        String clientOpId;
        String clientJobId;
        try {
            String started = podA2.workflow.startCrawl("http://e2e-target/js-app.html", "client", null, null);
            clientOpId = extractLine(started, "Operation ID: ");
            clientJobId = extractLine(started, "Job ID: ");
            await().atMost(Duration.ofSeconds(45)).pollInterval(Duration.ofMillis(250)).untilAsserted(() -> {
                ScanJob job = runtimeStore.loadStrict(clientJobId).orElseThrow();
                assertThat(job.getZapScanId()).isNotBlank();
                assertThat(job.getLaunchAttempt().acceptanceOrigin().observationRunId()).isNotNull();
            });
        } finally {
            podA2.close();
        }

        expireClaim(clientJobId, podA2.workerId());
        McpReplica podB2 = createReplica("pod-b-client-handover");
        try {
            podB2.launchSafety.refreshHolds();
            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
                String status = podB2.workflow.getOperationStatus(clientOpId);
                assertThat(status)
                        .contains("Status: STOPPED\nOutcome: UNCONFIRMED",
                                "Engine Observation State: STOPPED (outcome unconfirmed)")
                        .doesNotContain("Queue Control State: START_OUTCOME_UNKNOWN",
                                "Controller Restrictions:", "Status: SUCCEEDED", "Status: FINISHED", "Crawl Status:");
                assertThat(runtimeStore.loadStrict(clientJobId).orElseThrow().getStatus())
                        .isEqualTo(ScanJobStatus.STOPPED);
            });
        } finally {
            podB2.close();
        }

        // 3) AJAX Spider normal run persists ScanJobStatus.STOPPED and formats uniformly with unavailable progress.
        McpReplica podAjax = createReplica("pod-a-ajax-normal");
        try {
            String started = podAjax.workflow.startCrawl("http://e2e-target/js-app.html", "browser", null, null);
            String ajaxOpId = extractLine(started, "Operation ID: ");
            String ajaxJobId = extractLine(started, "Job ID: ");

            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
                podAjax.queue.processQueue();
                ScanJob job = runtimeStore.loadStrict(ajaxJobId).orElseThrow();
                assertThat(job.getStatus()).isEqualTo(ScanJobStatus.STOPPED);
            });

            await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
                ScanJob job = runtimeStore.loadStrict(ajaxJobId).orElseThrow();
                ScanEngineObservation obs = runtimeStore.loadEngineObservation(job).orElse(null);
                assertThat(obs).isNotNull();
                assertThat(obs.engineState()).isEqualTo(ScanEngineObservation.EngineState.STOPPED_OUTCOME_UNKNOWN);
            });

            String status = podAjax.workflow.getOperationStatus(ajaxOpId);
            assertThat(status)
                    .contains("Status: STOPPED\nOutcome: UNCONFIRMED",
                            "Progress: unavailable (ZAP does not report a percentage)",
                            "Accepted by ZAP instance: " + zapInstanceId,
                            "Engine Observation State: STOPPED (outcome unconfirmed)")
                    .doesNotContain("Status: SUCCEEDED", "Crawl Status:", "Queue Status:", "100%");
        } finally {
            podAjax.close();
        }
    }

    @Test
    void wedgedStartOutcomeUnknownWithoutCompanionReceiptCanBeReconciledAndFreesSlot() throws Exception {
        zapClient.core.accessUrl("http://e2e-target/fast.html", "true");
        ScanJob wedged = new ScanJob("wedged-blind-start-e2e", mcp.server.zap.core.model.ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "http://e2e-target/fast.html"), java.time.Instant.now(), 1);
        wedged.beginLaunch(new ScanJob.LaunchAttempt("attempt-blind-e2e", "departed-controller",
                java.time.Instant.now(), 0));
        wedged.markLaunchUnknown("HTTP timeout before ZAP returned acceptance receipt");
        runtimeStore.upsertAll(List.of(wedged));

        McpReplica podB = createReplica("pod-b-reconcile", 1, 5);
        try {
            String waitingStarted = podB.workflow.startAttack("http://e2e-target/fast.html", "false", FAST_POLICY, null, null);
            String waitingJobId = extractLine(waitingStarted, "Job ID: ");
            podB.queue.processQueue();
            assertThat(runtimeStore.loadStrict(waitingJobId).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.QUEUED);

            String heldDetail = podB.queue.getScanJobStatus(wedged.getId());
            assertThat(heldDetail).contains(
                    "Status: START_OUTCOME_UNKNOWN",
                    "Launch Attempt ID: attempt-blind-e2e",
                    "Reconciliation Version: 0");

            String reconciled = podB.queue.confirmTrackingLostStopped(
                    wedged.getId(), "attempt-blind-e2e", 0L, "operator-e2e", "Verified ZAP has no active scan");
            assertThat(reconciled).contains(
                    "Status: CANCELLED",
                    "Confirmed stopped by: operator-e2e",
                    "Final scan result: unknown");
            assertThat(runtimeStore.loadStrict(wedged.getId()).orElseThrow().getLaunchAttempt().resolutionVersion())
                    .isEqualTo(1L);

            await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
                podB.queue.processQueue();
                assertThat(runtimeStore.loadStrict(waitingJobId).orElseThrow().getStatus())
                        .isEqualTo(ScanJobStatus.SUCCEEDED);
            });
        } finally {
            podB.close();
        }
    }

    private static void expireClaim(String jobId, String owner) throws SQLException {
        setClaimExpiry(jobId, owner, Instant.EPOCH);
    }

    private static void setClaimExpiry(String jobId, String owner, Instant expiry) throws SQLException {
        try (Connection conn = runtimePool.getConnection();
             PreparedStatement update = conn.prepareStatement("""
                     UPDATE scan_jobs SET claim_expires_at = ?
                     WHERE job_id = ? AND claim_owner_id = ? AND status = 'RUNNING'
                     """)) {
            update.setTimestamp(1, Timestamp.from(expiry));
            update.setString(2, jobId);
            update.setString(3, owner);
            assertThat(update.executeUpdate()).as("Running job %s claimed by %s", jobId, owner).isOne();
        }
    }

    private static McpReplica createReplica(String nodeId) {
        return createReplica(nodeId, 5, 5);
    }

    private static McpReplica createReplica(String nodeId, int maxConcurrentActive, int maxConcurrentSpider) {
        ScanLimitProperties limits = new ScanLimitProperties();
        limits.setMaxActiveScanDurationInMins(1);
        limits.setHostPerScan(2);
        limits.setThreadPerHost(2);
        limits.setSpiderThreadCount(2);
        limits.setMaxSpiderScanDurationInMins(1);
        limits.setSpiderMaxDepth(3);
        limits.setMaxConcurrentActiveScans(maxConcurrentActive);
        limits.setMaxConcurrentSpiderScans(maxConcurrentSpider);

        UrlValidationService urlValidation = mock(UrlValidationService.class);
        ZapEngineScanExecution scanExec = new ZapEngineScanExecution(zapClient);
        ZapEngineAjaxSpiderExecution ajaxExec = new ZapEngineAjaxSpiderExecution(zapClient);
        ActiveScanService active = new ActiveScanService(scanExec, urlValidation, limits);
        SpiderScanService spider = new SpiderScanService(scanExec, urlValidation, limits);
        ClientSpiderService client = new ClientSpiderService(scanExec, urlValidation, limits);
        AjaxSpiderService ajax = new AjaxSpiderService(ajaxExec, urlValidation, limits);
        ajax.setScanJobStore(runtimeStore);

        ScanJobQueueService.RetryPolicy retryPolicy = new ScanJobQueueService.RetryPolicy(1, 0, 0, 1.0);
        ScanJobQueueService queue = new ScanJobQueueService(
                active, spider, ajax, client, urlValidation, limits,
                retryPolicy, retryPolicy, false, runtimeStore,
                new SingleNodeQueueLeadershipCoordinator() {
                    @Override
                    public String nodeId() {
                        return nodeId;
                    }
                });
        var clients = new ClientWorkspaceResolver(new ApiKeyProperties());
        queue.setClientWorkspaceResolver(clients);
        var companion = new ZapEngineReportAccess(zapClient);
        ScanJobLaunchSafety safety = new ScanJobLaunchSafety(runtimeStore, new ScanJobRouting(
                companion, mock(AuthSessionService.class), clients, new ObservationWriterGuard(companion, runtimeStore)));
        queue.configureLaunchSafety(safety);
        ScanWorkflowService workflow = new ScanWorkflowService(
                queue, mock(AuthSessionService.class),
                new ZapEngineAdapter(), new GatewayRecordFactory(), mock(ToolActionAvailability.class),
                new OperationIds(clients, SHARED_SIGNING_SECRET), mock(ApiImportReceipts.class));
        return new McpReplica(GuardedQueueTestSupport.workerId(queue), queue, safety, workflow);
    }

    private record McpReplica(String workerId, ScanJobQueueService queue, ScanJobLaunchSafety launchSafety,
                              ScanWorkflowService workflow) implements AutoCloseable {
        @Override
        public void close() {
            queue.shutdownExecutor();
            launchSafety.close();
        }
    }

    private static String extractLine(String text, String prefix) {
        return text.lines()
                .map(String::trim)
                .filter(line -> line.startsWith(prefix))
                .map(line -> line.substring(prefix.length()).trim())
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing line '" + prefix + "' in:\n" + text));
    }

    private static Path resolveAddonArchive() {
        String configured = System.getProperty("mcpzap.addon.archive");
        if (configured != null && !configured.isBlank()) {
            Path path = Path.of(configured);
            if (Files.isRegularFile(path)) {
                return path;
            }
        }
        Path fallback = Path.of("zap-addon/build/libs/mcpzap-alpha-0.4.0.zap").toAbsolutePath();
        assertThat(fallback).isRegularFile();
        return fallback;
    }
}
