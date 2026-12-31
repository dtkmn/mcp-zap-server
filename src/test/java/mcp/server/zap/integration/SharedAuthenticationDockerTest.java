package mcp.server.zap.integration;

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import mcp.server.zap.core.bootstrap.PostgresLocalBootstrapper;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.gateway.EngineContextAccess;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportContext;
import mcp.server.zap.core.gateway.EngineRuntimeAccess;
import mcp.server.zap.core.service.ScanJobQueueService;
import mcp.server.zap.core.service.auth.bootstrap.CredentialReferenceResolver;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext.HierarchyMode;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestContextManager;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.zaproxy.clientapi.core.ApiResponse;
import org.zaproxy.clientapi.core.ApiResponseElement;
import org.zaproxy.clientapi.core.ApiResponseSet;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.gen.Spider;

import static mcp.server.zap.integration.McpReplicaTestSupport.call;
import static mcp.server.zap.integration.McpReplicaTestSupport.client;
import static mcp.server.zap.integration.McpReplicaTestSupport.stubObserver;
import static mcp.server.zap.integration.McpReplicaTestSupport.text;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@Tag("docker")
@Testcontainers
class SharedAuthenticationDockerTest {
    private static final String VALIDATE = "zap_auth_session_validate";

    @Container
    static final PostgreSQLContainer POSTGRES = McpReplicaTestSupport.postgres();

    @TempDir
    static Path temp;

    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
            "server.address=127.0.0.1",
            "spring.flyway.enabled=false",
            "zap.scan.limits.max-concurrent-spider-scans=0",
            "spring.datasource.hikari.maximum-pool-size=3",
            "mcp.server.security.mode=api-key",
            "mcp.server.security.enabled=true",
            "mcp.server.security.authorization.mode=enforce",
            "mcp.server.guided.operation-signing-secret=shared-signing-key-for-auth-handover-test",
            "mcp.server.auth.apiKeys[0].clientId=owner",
            "mcp.server.auth.apiKeys[0].workspaceId=shared",
            "mcp.server.auth.apiKeys[0].key=owner-test-key",
            "mcp.server.auth.apiKeys[0].scopes=mcp:tools:list,zap:auth:session:write,zap:auth:test,zap:scan:crawl:run,zap:scan:read",
            "mcp.server.auth.apiKeys[1].clientId=peer",
            "mcp.server.auth.apiKeys[1].workspaceId=shared",
            "mcp.server.auth.apiKeys[1].key=peer-test-key",
            "mcp.server.auth.apiKeys[1].scopes=mcp:tools:list,zap:auth:session:write,zap:auth:test,zap:scan:crawl:run,zap:scan:read",
            "mcp.server.auth.bootstrap.profiles[0].id=handover",
            "mcp.server.auth.bootstrap.profiles[0].kind=form",
            "mcp.server.auth.bootstrap.profiles[0].allowed-origin=http://127.0.0.1",
            "mcp.server.auth.bootstrap.profiles[0].login-url=http://127.0.0.1/login",
            "mcp.server.auth.bootstrap.profiles[0].username=fixture-user",
            "mcp.server.auth.bootstrap.profiles[0].credential-reference=env:HANDOVER_FIXTURE",
            "mcp.server.auth.bootstrap.profiles[0].logged-in-indicator-regex=fixture-indicator",
            "mcp.server.auth.bootstrap.profiles[1].id=browser",
            "mcp.server.auth.bootstrap.profiles[1].kind=browser",
            "mcp.server.auth.bootstrap.profiles[1].allowed-origin=http://127.0.0.1",
            "mcp.server.auth.bootstrap.profiles[1].login-url=http://127.0.0.1/login",
            "mcp.server.auth.bootstrap.profiles[1].username=fixture-user",
            "mcp.server.auth.bootstrap.profiles[1].credential-reference=env:HANDOVER_FIXTURE",
            "mcp.server.auth.bootstrap.profiles[1].logged-in-indicator-regex=fixture-indicator"
    })
    @ActiveProfiles({"test", "postgres"})
    @MockitoBean(types = {ClientApi.class, EngineRuntimeAccess.class, EngineReportAccess.class,
            EngineContextAccess.class, CredentialReferenceResolver.class})
    abstract static class Replica {
        @DynamicPropertySource
        static void storage(DynamicPropertyRegistry properties) {
            McpReplicaTestSupport.runtimeDatabase(properties, POSTGRES);
            properties.add("zap.report.directory", () -> temp.resolve("reports").toString());
        }
    }

    @TestPropertySource(properties = "zap.scan.queue.coordinator.node-id=auth-issuer")
    static class Issuer extends Replica {}

    @TestPropertySource(properties = "zap.scan.queue.coordinator.node-id=auth-reader")
    static class Reader extends Replica {}

    private static final ReportContext ORIGIN = new ReportContext(UUID.randomUUID(), UUID.randomUUID());

    @BeforeAll
    static void install() throws Exception {
        McpReplicaTestSupport.installV11(POSTGRES);
        PostgresLocalBootstrapper.bootstrap(new PostgresLocalBootstrapper.Config(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(),
                "mcp_migrator", "fixture-migrator", "mcp_runtime", "fixture-runtime",
                "mcp_zap_observer", "fixture-observer", null, null,
                Files.writeString(temp.resolve("instance-id"), ORIGIN.instanceId().toString())));
    }

    @Test
    void validatesOriginalAuthSessionOnFreshReplicaAfterIssuerStops() throws Exception {
        var origin = ORIGIN;
        PreparedIds ids = prepareAndStopIssuer(origin);
        String id = ids.form();
        UUID sessionKey = UUID.fromString(id);
        Map<String, Object> args = Map.of("sessionId", id);
        // Only the test fixture may move the expiry into the past. Neither replica has UPDATE.
        var database = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        assertThat(database.queryForObject("""
                SELECT count(*) FROM prepared_auth_sessions
                WHERE auth_session_id = ? AND requester_id = 'owner' AND workspace_id = 'shared'
                    AND instance_id = ? AND session_id = ?
                    AND expires_at - prepared_at = interval '30 minutes'
                """, Integer.class, sessionKey, origin.instanceId(), origin.sessionId())).isOne();
        String stored = database.queryForObject("""
                SELECT row_to_json(s)::text FROM prepared_auth_sessions s WHERE auth_session_id = ?
                """, String.class, sessionKey);
        assertThat(stored).doesNotContain("fixture-value", "fixture-user", "fixture-indicator",
                "HANDOVER_FIXTURE", "/login", "owner-test-key", "password=", "username=");
        assertThat(database.queryForObject("""
                SELECT verification_path FROM prepared_auth_sessions
                WHERE auth_session_id = ? AND auth_kind = 'browser'
                """, String.class, UUID.fromString(ids.browser()))).isEqualTo("/account");

        TestContext reader = new TestContextManager(Reader.class).getTestContext();
        try (McpSyncClient owner = client(reader, "owner-test-key");
             McpSyncClient peer = client(reader, "peer-test-key")) {
            var application = reader.getApplicationContext();
            var identity = application.getBean(EngineReportAccess.class);
            var engine = application.getBean(EngineContextAccess.class);
            doReturn(origin).when(identity).reportContext();
            doReturn(new EngineContextAccess.AuthenticationDiagnostics("32", "19", true, null, null),
                    new EngineContextAccess.AuthenticationDiagnostics("32", "19", false, null, null))
                    .when(engine).testUserAuthentication("32", "19");

            String denied = rejection(peer, args);
            assertThat(denied).doesNotContain(id, "owner", "shared", origin.instanceId().toString());
            assertThat(rejection(peer, Map.of("sessionId", UUID.randomUUID().toString()))).isEqualTo(denied);
            verifyNoInteractions(identity, engine);
            assertThat(text(call(owner, VALIDATE, args))).contains("Session ID: " + id, "Valid: true")
                    .doesNotContain(origin.instanceId().toString(), origin.sessionId().toString());
            // An accessible saved record cannot stand in for the current provider verdict.
            assertThat(text(call(owner, VALIDATE, args))).contains("Session ID: " + id, "Valid: false");
            verify(engine, times(2)).testUserAuthentication("32", "19");

            // The second replica receives only the browser ID. It must recover the exact verification page.
            doReturn(new EngineContextAccess.AuthenticationDiagnostics("33", "20", true, null, null))
                    .when(engine).testUserAuthentication("33", "20", "http://127.0.0.1/account");
            assertThat(text(call(owner, VALIDATE, Map.of("sessionId", ids.browser()))))
                    .contains("Session ID: " + ids.browser(), "Auth Kind: browser", "Valid: true");
            verify(engine).testUserAuthentication("33", "20", "http://127.0.0.1/account");

            clearInvocations(engine);
            doReturn(new ReportContext(origin.instanceId(), UUID.randomUUID())).when(identity).reportContext();
            assertThat(rejection(owner, args)).contains("original ZAP session");
            doReturn(new ReportContext(UUID.randomUUID(), origin.sessionId())).when(identity).reportContext();
            assertThat(rejection(owner, args)).contains("original ZAP session");
            verifyNoInteractions(engine, application.getBean(CredentialReferenceResolver.class));

            // Advance just this fixture past its fixed lifetime without waiting on an application clock.
            doReturn(origin).when(identity).reportContext();
            clearInvocations(identity);
            expirePreparation(database, sessionKey);
            assertThat(rejection(owner, args)).contains("expired");
            assertThat(rejection(peer, args)).isEqualTo(denied);
            // Once the record disappears, even the owner sees the ordinary unknown-ID response.
            assertThat(database.update("DELETE FROM prepared_auth_sessions WHERE auth_session_id = ?", sessionKey))
                    .isOne();
            assertThat(rejection(owner, args)).isEqualTo(denied);
            verifyNoInteractions(identity, engine, application.getBean(CredentialReferenceResolver.class));
        } finally {
            reader.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
        }
    }

    @Test
    void replayAndClaimAfterShutdownPreserveCallerBindingAcrossMcpServers() throws Exception {
        var writer = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), "mcp_zap_observer", "fixture-observer"));
        TestContext issuer = new TestContextManager(Issuer.class).getTestContext();
        var application = (ConfigurableApplicationContext) issuer.getApplicationContext();
        Map<String, Object> first;
        Map<String, Object> second;
        String firstId;
        String secondId;
        try (var owner = client(issuer, "owner-test-key")) {
            var identity = application.getBean(EngineReportAccess.class);
            doReturn(ORIGIN).when(identity).reportContext();
            stubObserver(identity, writer);
            doReturn("fixture-value").when(application.getBean(CredentialReferenceResolver.class))
                    .resolveSecret("env:HANDOVER_FIXTURE");
            var engine = application.getBean(EngineContextAccess.class);
            String auth = prepare(owner, engine, "handover", "", "32", "19", "formBasedAuthentication");
            first = queuedRequest(auth, "first");
            second = queuedRequest(auth, "second");
            firstId = enqueue(owner, first);
            secondId = enqueue(owner, second);
            verify(identity, times(2)).probeObservationWriter(eq(ORIGIN), any(UUID.class));
            assertThat(secondId).isNotEqualTo(firstId);
            // Re-preparing the same profile can return identical engine-local handles.
            String different = prepare(owner, engine, "handover", "", "32", "19", "formBasedAuthentication");
            assertThat(different).isNotEqualTo(auth);
            assertThat(call(owner, "zap_crawl_start", queuedRequest(different, "first")).isError()).isTrue();
        } finally {
            issuer.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
        }
        assertThat(application.isActive()).isFalse();

        TestContext reader = new TestContextManager(Reader.class).getTestContext();
        try (var owner = client(reader, "owner-test-key"); var peer = client(reader, "peer-test-key")) {
            var context = reader.getApplicationContext();
            var identity = context.getBean(EngineReportAccess.class);
            var runtime = context.getBean(EngineRuntimeAccess.class);
            var zap = context.getBean(ClientApi.class);
            var queue = context.getBean(ScanJobQueueService.class);
            doReturn(new ReportContext(UUID.randomUUID(), ORIGIN.sessionId())).when(identity).reportContext();
            clearInvocations(runtime, identity, zap);
            assertThat(enqueue(owner, first)).isEqualTo(firstId);
            assertThat(enqueue(owner, second)).isEqualTo(secondId);
            assertThat(call(peer, "zap_operation_status", firstId).isError()).isTrue();
            assertThat(call(peer, "zap_crawl_start", first).isError()).isTrue();
            verifyNoInteractions(runtime, identity, zap);

            context.getBean(ScanLimitProperties.class).setMaxConcurrentSpiderScans(1);
            queue.processQueue();
            await().untilAsserted(() -> assertThat(text(call(owner, "zap_operation_status", firstId)))
                    .contains("Status: FAILED", "Queue routing refused", "No start request was sent"));
            assertThat(text(call(owner, "zap_crawl_start", first)))
                    .contains("Crawl failed.", firstId, "Status: FAILED", "Queue routing refused")
                    .doesNotContain("Scan job accepted", "Stop if needed", "Poll: call", "applied the prepared");
            verifyNoInteractions(runtime, zap);

            // Restore the same primary. The other queued request is still tied to its own original ID.
            doReturn(ORIGIN).when(identity).reportContext();
            stubObserver(identity, writer);
            zap.spider = mock(Spider.class);
            doReturn(acknowledgement("reportContext", null)).when(zap)
                    .callApi("POST", "mcpzap", "action", "reportContext", Map.of());
            doAnswer(call -> {
                UUID run = UUID.randomUUID();
                writer.update("""
                        INSERT INTO scan_engine_observations
                            (instance_id, session_id, observation_run_id, component, native_scan_id,
                             engine_state, progress_percent, observed_seq, source_observed_at)
                        VALUES (?, ?, ?, 'spider', '7', 'RUNNING', 37, 1, CURRENT_TIMESTAMP)
                        """, ORIGIN.instanceId().toString(), ORIGIN.sessionId().toString(), run.toString());
                return acknowledgement("crawlStart", run);
            }).when(zap).callApi(eq("POST"), eq("mcpzap"), eq("action"),
                    eq("crawlStart"), argThat(params -> ORIGIN.instanceId().toString().equals(params.get("instanceId"))
                            && ORIGIN.sessionId().toString().equals(params.get("sessionId"))
                            && "32".equals(params.get("contextId")) && "19".equals(params.get("userId"))));
            queue.processQueue();
            await().untilAsserted(() -> assertThat(text(call(owner, "zap_operation_status", secondId)))
                    .contains(secondId, "Status: RUNNING", "Progress: 37%", ORIGIN.instanceId().toString(),
                            ORIGIN.sessionId().toString()));
            // Expiry blocks fresh authorization, but must not hide the original job or start another one.
            var database = new JdbcTemplate(new DriverManagerDataSource(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
            expirePreparation(database, UUID.fromString((String) second.get("authSessionId")));
            assertThat(call(owner, "zap_crawl_start", second).isError()).isTrue();
            assertThat(text(call(owner, "zap_operation_status", secondId))).contains(secondId, "Status: RUNNING");
            assertThat(text(call(owner, "zap_operation_status", firstId))).contains(firstId, "Status: FAILED");
            verify(zap).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStart"), any());
            verifyNoInteractions(context.getBean(CredentialReferenceResolver.class));
        } finally {
            reader.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
        }
    }

    private static void expirePreparation(JdbcTemplate database, UUID sessionKey) {
        assertThat(database.update("""
                UPDATE prepared_auth_sessions
                SET prepared_at = statement_timestamp() - interval '31 minutes',
                    expires_at = statement_timestamp() - interval '1 minute'
                WHERE auth_session_id = ?
                """, sessionKey)).isOne();
    }

    private static Map<String, Object> queuedRequest(String auth, String key) {
        return Map.of("targetUrl", "http://127.0.0.1", "strategy", "http",
                "authSessionId", auth, "idempotencyKey", key);
    }

    private static String enqueue(McpSyncClient client, Map<String, Object> request) {
        String receipt = text(call(client, "zap_crawl_start", request));
        assertThat(receipt).contains("Status: QUEUED");
        return receipt.lines().filter(line -> line.startsWith("Operation ID: zop_"))
                .map(line -> line.substring("Operation ID: ".length())).findFirst().orElseThrow();
    }

    private static ApiResponseSet acknowledgement(String action, UUID run) {
        Map<String, ApiResponse> fields = new LinkedHashMap<>();
        fields.put("instanceId", new ApiResponseElement("instanceId", ORIGIN.instanceId().toString()));
        fields.put("sessionId", new ApiResponseElement("sessionId", ORIGIN.sessionId().toString()));
        if ("crawlStart".equals(action)) {
            fields.put("result", new ApiResponseElement("result", "7"));
            fields.put("scanId", new ApiResponseElement("scanId", "7"));
            fields.put("observationRunId", new ApiResponseElement("observationRunId", run.toString()));
        }
        return new ApiResponseSet(action, fields);
    }

    private static String rejection(McpSyncClient client, Map<String, Object> args) {
        var response = call(client, VALIDATE, args);
        assertThat(response.isError()).isTrue();
        return ((TextContent) response.content().getFirst()).text();
    }

    private record PreparedIds(String form, String browser) {}

    private static PreparedIds prepareAndStopIssuer(ReportContext origin) {
        TestContext issuer = new TestContextManager(Issuer.class).getTestContext();
        var application = (ConfigurableApplicationContext) issuer.getApplicationContext();
        try (McpSyncClient client = client(issuer, "owner-test-key")) {
            doReturn(origin).when(application.getBean(EngineReportAccess.class)).reportContext();
            doReturn("fixture-value").when(application.getBean(CredentialReferenceResolver.class))
                    .resolveSecret("env:HANDOVER_FIXTURE");
            var engine = application.getBean(EngineContextAccess.class);
            return new PreparedIds(
                    prepare(client, engine, "handover", "", "32", "19", "formBasedAuthentication"),
                    prepare(client, engine, "browser", "/account", "33", "20", "browserBasedAuthentication"));
        } finally {
            issuer.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
            assertThat(application.isActive()).isFalse();
        }
    }

    private static String prepare(McpSyncClient client, EngineContextAccess engine, String profile, String path,
                                  String contextId, String userId, String method) {
        var context = new EngineContextAccess.ContextSnapshot(profile + "-auth", contextId, true, List.of(), List.of());
        doReturn(new EngineContextAccess.ContextMutationResult(context, true)).when(engine).upsertContext(any());
        doReturn(new EngineContextAccess.AuthenticationConfigResult(contextId, method, true, true, false))
                .when(engine).configureContextAuthentication(any());
        doReturn(new EngineContextAccess.UserMutationResult(contextId, userId, "fixture-user", true, true))
                .when(engine).upsertUser(any());
        String prepared = text(call(client, "zap_auth_session_prepare",
                Map.of("profileId", profile, "targetUrl", "http://127.0.0.1" + path)));
        return prepared.lines().filter(line -> line.startsWith("Session ID: "))
                .map(line -> line.substring("Session ID: ".length())).findFirst().orElseThrow();
    }
}
