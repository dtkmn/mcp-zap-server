package mcp.server.zap.core.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.xml.parsers.DocumentBuilderFactory;
import mcp.server.zap.core.configuration.ScanHistoryLedgerProperties;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportGenerationRequest;
import mcp.server.zap.core.gateway.GatewayRecordFactory;
import mcp.server.zap.core.gateway.ZapEngineReportAccess;
import mcp.server.zap.core.history.ScanHistoryLedgerService;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.SqliteScanJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import mcp.server.zap.extension.api.evidence.EvidenceMetadataEnricher;
import mcp.server.zap.extension.api.protection.ReportArtifactBoundary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.zaproxy.clientapi.core.ApiResponseFactory;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.core.ClientApiException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

public class ReportServiceTest {
    private EngineReportAccess reportAccess;
    private ReportService service;
    private ScanHistoryLedgerService ledger;
    @TempDir
    Path testDirectory;

    @BeforeEach
    void setup() {
        reportAccess = mock(EngineReportAccess.class);
        ledger = mock(ScanHistoryLedgerService.class);
        service = reportService(reportAccess);
    }

    private ReportService reportService(EngineReportAccess access) {
        var result = new ReportService(access, ledger);
        ReflectionTestUtils.setField(result, "reportDirectory", testDirectory.toString());
        return result;
    }

    private ClientApi stubCompanionExport(UUID session, String json, String responseAction) throws Exception {
        return stubCompanionExport(Map.of(session.toString(), json), responseAction);
    }

    private ClientApi stubCompanionExport(Map<String, String> reportsBySession, String responseAction) throws Exception {
        var pending = new HashMap<>(reportsBySession);
        var client = mock(ClientApi.class);
        service = reportService(new ZapEngineReportAccess(client));
        when(client.callApi(eq("POST"), eq("mcpzap"), eq("action"), anyString(), anyMap())).thenAnswer(call -> {
            Map<String, String> params = call.getArgument(4);
            String json = pending.remove(params.get("sessionId"));
            assertNotNull(json, "Unexpected or repeated report session");
            assertEquals("7", params.get("scanId"));
            var staged = testDirectory.resolve(".report-staging").resolve(params.get("requestId"));
            Path raw = Files.writeString(staged.resolve("report.json"), json);
            if (responseAction == null) {
                throw new ClientApiException("bad_state");
            }
            // ZAP wraps a scalar XML result in the requested action name.
            var document = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument();
            var root = document.createElement(responseAction);
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(raw));
            root.setTextContent(HexFormat.of().formatHex(hash));
            return ApiResponseFactory.getResponse(root);
        });
        return client;
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", """
            [{"count":1,"instances":[{"alertId":17}]},{"count":1,"instances":[{"alertId":0}]}]
            """})
    void aVerifiedRunSurvivesRestartWithoutRequeryingTheCurrentSession(String findings) throws Exception {
        Path db = testDirectory.toRealPath().resolve("state/jobs.sqlite");
        UUID session = UUID.randomUUID();
        String json = "{\"scanId\":7,\"findings\":" + findings + "}";
        var client = stubCompanionExport(session, json, "retainedReportV2");
        String publishedJson;
        doThrow(new IllegalStateException("ledger offline")).doNothing()
                .when(ledger).ensureRetainedReport(any(), any(), any(), any());
        try (var store = new SqliteScanJobStore(db, JsonMapper.builder().build())) {
            service.setScanJobStore(store);
            store.upsertAll(List.of(completed(session, "default-workspace")));
            assertThatThrownBy(() -> service.retainedReport(store.loadStrict("job").orElseThrow()))
                    .hasMessage("ledger offline");
            verify(client).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("retainedReportV2"), anyMap());
            try (var paths = Files.walk(testDirectory.resolve("workspaces"))) {
                Path report = paths.filter(Files::isRegularFile).findFirst().orElseThrow();
                publishedJson = Files.readString(report);
                assertReportMetadata(store.loadStrict("job").orElseThrow(), report, json);
            }
        }
        try (var store = new SqliteScanJobStore(db, JsonMapper.builder().build())) {
            service = reportService(reportAccess);
            service.setScanJobStore(store);
            var saved = store.loadStrict("job").orElseThrow();
            String path = service.retainedReport(saved);
            verify(ledger, times(2)).ensureRetainedReport(any(), eq(path),
                    eq(saved.getLaunchAttempt().report().sha256()), eq(saved.getLaunchAttempt().report().publishedAt()));
            assertEquals(publishedJson, service.readReportChunk(path, 0L, publishedJson.length(), null).content());
            // Changing provenance alone must invalidate the pinned report, including an empty report.
            Files.writeString(Path.of(path), publishedJson.replace("\"jobId\":\"job\"", "\"jobId\":\"forged\""));
            assertThatThrownBy(() -> service.retainedReport(saved)).hasMessageContaining("content has changed");
            assertThatThrownBy(() -> service.readReport(path, 100)).hasMessageContaining("content has changed");
            verifyNoMoreInteractions(client);
            verifyNoInteractions(reportAccess);
        }
    }

    @Test
    void rolledBackReceiptNeverExposesAReportAndRetryPublishesExactlyOne() throws Exception {
        Path db = testDirectory.toRealPath().resolve("state/jobs.sqlite");
        var session = UUID.randomUUID();
        var job = completed(session, "default-workspace");
        Path directory = testDirectory.resolve("workspaces/default-workspace");
        try (var store = new SqliteScanJobStore(db, JsonMapper.builder().build());
             var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             var sql = connection.createStatement()) {
            store.upsertAll(List.of(job));
            stubCompanionExport(session, "{\"scanId\":7,\"findings\":[]}", "retainedReportV2");
            service.setScanJobStore(store);
            sql.execute("CREATE TRIGGER reject_receipt BEFORE UPDATE ON scan_jobs "
                    + "BEGIN SELECT RAISE(ABORT, 'fixture rejected receipt'); END");
            assertThatThrownBy(() -> service.retainedReport(job)).hasStackTraceContaining("fixture rejected receipt");
            assertNull(store.loadStrict("job").orElseThrow().getLaunchAttempt().report().sha256());
            try (var files = Files.list(directory)) {
                assertTrue(files.noneMatch(Files::isRegularFile));
            }
            verifyNoInteractions(ledger);

            sql.execute("DROP TRIGGER reject_receipt");
            String retryJson = "{\"scanId\":7,\"findings\":[{\"count\":1,\"instances\":[{\"alertId\":17}]}]}";
            stubCompanionExport(session, retryJson, "retainedReportV2");
            service.setScanJobStore(store);
            Path saved = Path.of(service.retainedReport(store.loadStrict("job").orElseThrow()));
            assertReportMetadata(store.loadStrict("job").orElseThrow(), saved, retryJson);
            try (var files = Files.walk(directory)) {
                assertEquals(List.of(saved), files.filter(Files::isRegularFile).toList());
            }
        }
    }

    @Test
    void redirectedCandidateDirectoryCannotReceiveReportBytesDuringExport() throws Exception {
        var session = UUID.randomUUID();
        var job = completed(session, "default-workspace");
        Path target = Files.createDirectory(testDirectory.resolve("other-workspace"));
        Path candidateDirectory = testDirectory.resolve("workspaces/default-workspace/.report-staging");
        when(reportAccess.exportRetainedReport(isNull(), eq(session), eq("7"), any(UUID.class))).thenAnswer(call -> {
            Files.delete(candidateDirectory);
            Files.createSymbolicLink(candidateDirectory, target);
            byte[] bytes = "{\"scanId\":7,\"findings\":[]}".getBytes(StandardCharsets.UTF_8);
            String requestId = call.getArgument(3, UUID.class).toString();
            Files.write(testDirectory.resolve(".report-staging").resolve(requestId).resolve("report.json"), bytes);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        });
        try (var store = SqliteScanJobStore.inMemory()) {
            service.setScanJobStore(store);
            store.upsertAll(List.of(job));
            assertThatThrownBy(() -> service.retainedReport(job)).hasMessageContaining("symbolic links");
            assertNull(store.loadStrict("job").orElseThrow().getLaunchAttempt().report().sha256());
            try (var files = Files.list(target)) {
                assertTrue(files.findAny().isEmpty());
            }
            verifyNoInteractions(ledger);
        }
    }

    @Test
    void lostCommitAcknowledgementRecoversOnlyThePinnedCandidateAfterRestart() throws Exception {
        Path db = testDirectory.toRealPath().resolve("state/jobs.sqlite");
        String json = "{\"scanId\":7,\"findings\":[]}";
        var session = UUID.randomUUID();
        var job = completed(session, "default-workspace");
        Path directory = testDirectory.resolve("workspaces/default-workspace");
        Path pending = directory.resolve(".report-staging").resolve(job.getLaunchAttempt().id() + ".pending");
        try (var store = new SqliteScanJobStore(db, JsonMapper.builder().build())) {
            store.upsertAll(List.of(job));
            var uncertain = spy(store);
            doAnswer(invocation -> {
                invocation.callRealMethod();
                throw new IllegalStateException("commit acknowledgement lost");
            }).when(uncertain).updateLaunchAttempt(anyString(), anyString(), anyLong(), any());
            stubCompanionExport(session, json, "retainedReportV2");
            service.setScanJobStore(uncertain);
            assertThatThrownBy(() -> service.retainedReport(job)).hasMessage("commit acknowledgement lost");
            assertThatThrownBy(() -> service.readReport(pending.toString(), 100)).hasMessageContaining("staging");
            verifyNoInteractions(ledger);
        }
        try (var store = new SqliteScanJobStore(db, JsonMapper.builder().build())) {
            var pinned = store.loadStrict("job").orElseThrow();
            assertNotNull(pinned.getLaunchAttempt().report().sha256());
            service = reportService(reportAccess);
            service.setScanJobStore(store);
            assertThatThrownBy(() -> service.savedReportPath(pinned)).hasMessageContaining("unavailable on this replica");
            verifyNoInteractions(reportAccess, ledger);
            byte[] bytes = Files.readAllBytes(pending);
            Files.writeString(pending, "{}");
            assertThatThrownBy(() -> service.retainedReport(pinned)).hasMessageContaining("content has changed");
            try (var files = Files.list(directory)) {
                assertTrue(files.noneMatch(Files::isRegularFile));
            }
            Path backup = Files.move(pending, testDirectory.resolve("candidate-backup"));
            Files.write(backup, bytes);
            Files.createSymbolicLink(pending, backup);
            assertThatThrownBy(() -> service.retainedReport(pinned)).hasMessageContaining("symbolic links");
            Files.delete(pending);
            Files.move(backup, pending);
            try (var threads = Executors.newFixedThreadPool(2)) {
                var start = new CyclicBarrier(2);
                Callable<String> recover = () -> {
                    start.await(10, TimeUnit.SECONDS);
                    return service.retainedReport(pinned);
                };
                var first = threads.submit(recover);
                var second = threads.submit(recover);
                Path saved = Path.of(first.get(15, TimeUnit.SECONDS));
                assertEquals(saved.toString(), second.get(15, TimeUnit.SECONDS));
                assertReportMetadata(pinned, saved, json);
            }
            assertTrue(Files.notExists(pending));
            verifyNoInteractions(reportAccess);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void savedReportsStaySeparateWhenTwoSessionsUseTheSameNumber(boolean identicalContent) throws Exception {
        Path db = testDirectory.toRealPath().resolve("state/jobs.sqlite");
        var identities = mock(ClientWorkspaceResolver.class);
        when(identities.resolveCurrentClientId()).thenReturn("test-client");
        when(identities.resolveCurrentWorkspaceId()).thenReturn("default-workspace");
        UUID firstSession = UUID.randomUUID();
        UUID secondSession = UUID.randomUUID();
        var first = completed("first", firstSession, "default-workspace");
        var second = completed("second", secondSession, "default-workspace");
        String firstJson = """
                {"scanId":7,"findings":[{"count":1,"instances":[{"alertId":17}]}]}
                """;
        String alternate = firstJson.replace("17", "18");
        String secondJson = identicalContent ? firstJson : alternate;
        String firstPath;
        String secondPath;
        String firstPublished;
        String secondPublished;
        try (var store = new SqliteScanJobStore(db, JsonMapper.builder().build())) {
            ledger = sqliteLedger(store, identities);
            var client = stubCompanionExport(Map.of(firstSession.toString(), firstJson,
                    secondSession.toString(), secondJson), "retainedReportV2");
            service.setScanJobStore(store);
            service.setClientWorkspaceResolver(identities);
            store.upsertAll(List.of(first, second));
            firstPath = service.retainedReport(store.loadStrict(first.getId()).orElseThrow());
            secondPath = service.retainedReport(store.loadStrict(second.getId()).orElseThrow());
            verify(client, times(2)).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("retainedReportV2"), anyMap());
            assertNotEquals(firstPath, secondPath);
            assertReportMetadata(store.loadStrict(first.getId()).orElseThrow(), Path.of(firstPath), firstJson);
            assertReportMetadata(store.loadStrict(second.getId()).orElseThrow(), Path.of(secondPath), secondJson);
            firstPublished = Files.readString(Path.of(firstPath));
            secondPublished = Files.readString(Path.of(secondPath));
            assertNotEquals(firstPublished, secondPublished);
        }
        try (var store = new SqliteScanJobStore(db, JsonMapper.builder().build())) {
            ledger = sqliteLedger(store, identities);
            service = reportService(reportAccess);
            service.setScanJobStore(store);
            service.setClientWorkspaceResolver(identities);
            var savedSecond = checkSavedReport(store, second, secondPath, secondPublished);
            var savedFirst = checkSavedReport(store, first, firstPath, firstPublished);

            // Replace the first file with different bytes for the same numeric ID.
            Files.writeString(Path.of(firstPath), alternate);
            assertThatThrownBy(() -> service.retainedReport(savedFirst)).hasMessageContaining("content has changed");
            assertEquals(secondPath, service.retainedReport(savedSecond));
            assertEquals(secondPublished, service.readReportChunk(secondPath, 0L, secondPublished.length(), null).content());

            when(identities.resolveCurrentWorkspaceId()).thenReturn("other");
            assertThatThrownBy(() -> service.retainedReport(savedSecond)).hasMessageContaining("unavailable");
            assertThrowsExactly(IllegalArgumentException.class, () -> service.readReport(secondPath, 100));
            verifyNoInteractions(reportAccess);
        }
    }

    private ScanHistoryLedgerService sqliteLedger(SqliteScanJobStore store, ClientWorkspaceResolver identities) {
        var beans = new StaticListableBeanFactory();
        return new ScanHistoryLedgerService(store.historyStore(), store, new ScanHistoryLedgerProperties(),
                identities, new GatewayRecordFactory(), beans.getBeanProvider(ObjectMapper.class),
                beans.getBeanProvider(EvidenceMetadataEnricher.class));
    }

    private void assertReportMetadata(ScanJob saved, Path path, String sourceJson) throws Exception {
        var mapper = JsonMapper.builder().build();
        String published = Files.readString(path);
        var document = mapper.readTree(published);
        var source = mapper.readTree(sourceJson);
        assertEquals(3, document.size());
        assertEquals(source.get("scanId"), document.get("scanId"));
        assertEquals(source.get("findings"), document.get("findings"));
        var metadata = document.get("metadata");
        var attempt = saved.getLaunchAttempt();
        assertEquals(8, metadata.size());
        assertEquals(1, metadata.get("schemaVersion").asInt());
        assertEquals(saved.getId(), metadata.get("jobId").asString());
        assertEquals(attempt.id(), metadata.get("launchAttemptId").asString());
        assertEquals("https://example.invalid", metadata.get("target").get("url").asString());
        assertEquals("recorded", metadata.get("target").get("status").asString());
        assertEquals("job.parameters.targetUrl", metadata.get("target").get("source").asString());
        assertEquals(attempt.controllerId(), metadata.get("mcpController").get("id").asString());
        assertEquals("recorded", metadata.get("mcpController").get("status").asString());
        assertEquals("launch-controller-lifetime", metadata.get("mcpController").get("scope").asString());
        assertEquals("launchAttempt.controllerId", metadata.get("mcpController").get("source").asString());
        assertTrue(metadata.get("zapInstance").get("id").isNull());
        assertEquals("unverified", metadata.get("zapInstance").get("status").asString());
        assertTrue(metadata.get("zapInstance").get("reason").asString().contains("No ZAP instance identity"));
        assertEquals(attempt.report().sessionId().toString(), metadata.get("zapReportSessionId").asString());
        assertEquals(attempt.report().publishedAt(), Instant.parse(metadata.get("publishedAt").asString()));
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
        assertEquals(attempt.report().sha256(), digest);
        assertTrue(path.getFileName().toString().contains(digest));
        assertNotEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(sourceJson.getBytes(StandardCharsets.UTF_8))), digest);
        assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), Files.getPosixFilePermissions(path));
    }

    @Test
    void legacyPinnedReportReplaysWithoutAddingOrGuessingMetadata() throws Exception {
        String json = "{\"scanId\":7,\"findings\":[]}";
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8)));
        var original = completed(UUID.randomUUID(), "default-workspace");
        assertThatThrownBy(() -> service.savedReportPath(original)).hasMessageContaining("No saved report");
        var attempt = original.getLaunchAttempt();
        Instant publishedAt = Instant.parse("2025-01-02T03:04:05Z");
        original.restoreLaunchAttempt(attempt.withReport(new ScanJob.ReportBinding(attempt.report().sessionId(),
                "default-workspace", hash, publishedAt)));
        Path directory = Files.createDirectories(testDirectory.resolve("workspaces/default-workspace"));
        Path file = Files.writeString(directory.resolve("zap-run-" + attempt.id() + "-" + hash + ".json"), json);
        var store = mock(ScanJobStore.class);
        service.setScanJobStore(store);
        assertEquals(file.toString(), service.savedReportPath(original));
        verifyNoInteractions(reportAccess, store, ledger);
        assertEquals(file.toString(), service.retainedReport(original));
        assertEquals(json, Files.readString(file));
        assertEquals(json, service.readReportChunk(file.toString(), 0L, json.length(), hash).content());
        verify(ledger).ensureRetainedReport(original, file.toString(), hash, publishedAt);
        verifyNoInteractions(reportAccess, store);
    }

    @Test
    void recordedZapInstanceUsesV3ExportPinsInstanceIdAndProtectsMetadataHash() throws Exception {
        Path db = testDirectory.toRealPath().resolve("state/jobs.sqlite");
        UUID instance = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        String sourceJson = "{\"scanId\":7,\"findings\":[{\"count\":1,\"instances\":[{\"alertId\":3}]}]}";
        var client = stubCompanionExport(session, sourceJson, "retainedReportV3");
        try (var store = new SqliteScanJobStore(db, JsonMapper.builder().build())) {
            service.setScanJobStore(store);
            var job = completed(session, "default-workspace");
            job.restoreLaunchAttempt(job.getLaunchAttempt()
                    .withReport(new ScanJob.ReportBinding(session, "default-workspace", instance)));
            store.upsertAll(List.of(job));
            Path report = Path.of(service.retainedReport(store.loadStrict("job").orElseThrow()));
            verify(client).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("retainedReportV3"),
                    argThat(params -> instance.toString().equals(params.get("instanceId"))
                            && session.toString().equals(params.get("sessionId"))));
            String published = Files.readString(report);
            var metadata = JsonMapper.builder().build().readTree(published).get("metadata");
            assertEquals(instance.toString(), metadata.get("zapInstance").get("id").asString());
            assertEquals("recorded", metadata.get("zapInstance").get("status").asString());
            assertEquals("zap-home-lifetime", metadata.get("zapInstance").get("scope").asString());
            assertEquals("mcpzap.instanceId", metadata.get("zapInstance").get("source").asString());
            assertEquals(session.toString(), metadata.get("zapReportSessionId").asString());

            var saved = store.loadStrict("job").orElseThrow();
            assertEquals(instance, saved.getLaunchAttempt().report().instanceId());
            assertEquals(report.toString(), service.retainedReport(saved));
            Files.writeString(report, published.replace(instance.toString(), UUID.randomUUID().toString()));
            assertThatThrownBy(() -> service.retainedReport(saved)).hasMessageContaining("content has changed");
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "https://user:password@example.invalid:8443/a%2Fb?token=secret#private|https://example.invalid:8443/a%2Fb|recorded_redacted|3",
            "http://[::1]:8080/a%2Fb?token=secret|http://[::1]:8080/a%2Fb|recorded_redacted|1",
            "https://example.invalid/a%2Fb|https://example.invalid/a%2Fb|recorded|0",
            "https://example.invalid|https://example.invalid|recorded|0",
            "not a target||unverified|0",
            "file:///private/secret||unverified|0",
            "https://example.invalid:70000||unverified|0",
            "||unverified|0"
    })
    void metadataUsesRecordedOriginAndRedactsSensitiveTargetParts(String target, String expectedUrl,
                                                                 String status, int redactedCount) throws Exception {
        Map<String, String> parameters = new HashMap<>();
        if (target != null) parameters.put("targetUrl", target);
        parameters.put("unrelatedCredential", "must-not-be-copied");
        UUID session = UUID.randomUUID();
        var job = completed("job", session, "default-workspace", parameters, "origin-controller");
        job.claim("other-worker", Instant.now(), Instant.now().plusSeconds(60));
        String json = "{\"scanId\":7,\"findings\":[]}";
        stubCompanionExport(session, json, "retainedReportV2");
        try (var store = new SqliteScanJobStore(testDirectory.toRealPath().resolve("state/jobs.sqlite"), JsonMapper.builder().build())) {
            service.setScanJobStore(store);
            store.upsertAll(List.of(job));
            Path file = Path.of(service.retainedReport(store.loadStrict("job").orElseThrow()));
            String text = Files.readString(file);
            var metadata = JsonMapper.builder().build().readTree(text).get("metadata");
            var actual = metadata.get("target");
            assertEquals(status, actual.get("status").asString());
            if (expectedUrl == null) {
                assertTrue(actual.get("url").isNull());
                assertTrue(actual.get("reason").asString().contains("No valid HTTP(S) target"));
            } else {
                assertEquals(expectedUrl, actual.get("url").asString());
            }
            assertEquals(redactedCount, actual.has("redactedComponents") ? actual.get("redactedComponents").size() : 0);
            if (redactedCount == 1) assertEquals("query", actual.get("redactedComponents").get(0).asString());
            assertEquals("origin-controller", metadata.get("mcpController").get("id").asString());
            assertTrue(!text.contains("password") && !text.contains("token") && !text.contains("secret")
                    && !text.contains("must-not-be-copied") && !text.contains("other-worker"));
        }
    }

    @Test
    void legacyUnknownControllerIsExplicitlyUnverified() throws Exception {
        UUID session = UUID.randomUUID();
        var job = completed("job", session, "default-workspace", Map.of(), "legacy-unverified");
        stubCompanionExport(session, "{\"scanId\":7,\"findings\":[]}", "retainedReportV2");
        try (var store = new SqliteScanJobStore(testDirectory.toRealPath().resolve("state/jobs.sqlite"), JsonMapper.builder().build())) {
            service.setScanJobStore(store);
            store.upsertAll(List.of(job));
            var report = JsonMapper.builder().build().readTree(Files.readString(Path.of(service.retainedReport(job))));
            var controller = report.get("metadata").get("mcpController");
            assertTrue(controller.get("id").isNull());
            assertEquals("unverified", controller.get("status").asString());
            assertTrue(controller.get("reason").asString().contains("legacy receipt"));
        }
    }

    @Test
    void rejectsSourceMetadataInsteadOfTrustingOrOverwritingIt() throws Exception {
        UUID session = UUID.randomUUID();
        stubCompanionExport(session, "{\"scanId\":7,\"findings\":[],\"metadata\":{\"jobId\":\"forged\"}}", "retainedReportV2");
        var store = mock(ScanJobStore.class);
        service.setScanJobStore(store);
        assertThatThrownBy(() -> service.retainedReport(completed(session, "default-workspace")))
                .hasMessageContaining("Unexpected retained report field");
        verifyNoInteractions(store, ledger);
        try (var paths = Files.walk(testDirectory)) {
            assertTrue(paths.noneMatch(Files::isRegularFile));
        }
    }

    @Test
    void metadataCopyRechecksThePreviouslyValidatedSourceDigest() throws Exception {
        String original = "{\"scanId\":7,\"findings\":[{\"instances\":[{\"alertId\":17}]}]}";
        Path staging = Files.createDirectories(testDirectory.resolve(".report-staging/test"));
        Path raw = Files.writeString(staging.resolve("report.json"), original);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(raw)));
        ReflectionTestUtils.invokeMethod(service, "validateRetainedReport", testDirectory, raw, "7", hash, true);
        Files.writeString(raw, original.replace("17", "18"));
        var store = mock(ScanJobStore.class);
        service.setScanJobStore(store);
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(service, "addRetainedMetadata", testDirectory,
                raw, staging.resolve("published.json"), hash, completed(UUID.randomUUID(), "default-workspace"), Instant.now()))
                .hasMessageContaining("content has changed");
        verifyNoInteractions(reportAccess, store, ledger);
    }

    private ScanJob checkSavedReport(SqliteScanJobStore store, ScanJob original, String path, String json) {
        var saved = store.loadStrict(original.getId()).orElseThrow();
        var attempt = saved.getLaunchAttempt();
        assertEquals(original.getId(), saved.getId());
        assertEquals(original.getLaunchAttempt().id(), attempt.id());
        assertEquals(original.getLaunchAttempt().report().sessionId(), attempt.report().sessionId());
        assertEquals("7", saved.getZapScanId());
        // Check the persisted row before replay has a chance to repair missing history.
        var entry = store.historyStore().load("hist_" + attempt.id()).orElseThrow();
        assertEquals(original.getRequesterId(), entry.clientId());
        assertEquals(original.getLaunchAttempt().report().workspaceId(), entry.workspaceId());
        assertEquals(original.getId(), entry.metadata().get("jobId"));
        assertEquals(attempt.report().sha256(), entry.metadata().get("sha256"));
        assertEquals(path, entry.artifactLocation());
        assertEquals(path, service.retainedReport(saved));
        var chunk = service.readReportChunk(path, 0L, json.length(), attempt.report().sha256());
        assertTrue(chunk.endOfFile());
        assertEquals(json, chunk.content());
        return saved;
    }

    @Test
    void rejectsMissingOrMismatchedEvidenceBeforePublishing() throws Exception {
        UUID session = UUID.randomUUID();
        var other = completed(session, "other");
        assertThatThrownBy(() -> service.retainedReport(other)).hasMessageContaining("unavailable");
        other.restoreLaunchAttempt(other.getLaunchAttempt().withReport(null));
        assertThatThrownBy(() -> service.retainedReport(other)).hasMessageContaining("unavailable");
        verifyNoMoreInteractions(reportAccess);
        stubCompanionExport(session, "{\"scanId\":8,\"findings\":[]}", "retainedReportV2");
        assertThatThrownBy(() -> service.retainedReport(completed(session, "default-workspace")))
                .hasMessageContaining("does not match");
        try (var paths = Files.walk(testDirectory)) {
            assertTrue(paths.noneMatch(Files::isRegularFile));
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "retainedReport")
    void aRefusedOrLegacyExportLeavesNoReportReceiptOrHistory(String responseAction) throws Exception {
        UUID session = UUID.randomUUID();
        var client = stubCompanionExport(session, "{\"scanId\":7,\"findings\":[]}", responseAction);
        var store = mock(ScanJobStore.class);
        service.setScanJobStore(store);
        var failure = assertThatThrownBy(() -> service.retainedReport(completed(session, "default-workspace")));
        if (responseAction == null) {
            failure.isInstanceOf(ZapApiException.class).hasCauseInstanceOf(ClientApiException.class);
        } else {
            failure.isInstanceOf(IllegalStateException.class).hasMessageContaining("Invalid response");
        }
        verifyNoInteractions(store, ledger);
        verify(client).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("retainedReportV2"), anyMap());
        verifyNoMoreInteractions(client);
        try (var paths = Files.walk(testDirectory)) {
            assertTrue(paths.noneMatch(Files::isRegularFile));
        }
    }

    private ScanJob completed(UUID session, String workspace) {
        return completed("job", session, workspace);
    }

    private ScanJob completed(String jobId, UUID session, String workspace) {
        return completed(jobId, session, workspace, Map.of("targetUrl", "https://example.invalid"), "controller");
    }

    private ScanJob completed(String jobId, UUID session, String workspace, Map<String, String> parameters, String controller) {
        var job = new ScanJob(jobId, ScanJobType.ACTIVE_SCAN, parameters,
                Instant.now(), 1, "test-client", null);
        job.beginLaunch(new ScanJob.LaunchAttempt(UUID.randomUUID().toString(), controller, Instant.now(), 0)
                .withReport(new ScanJob.ReportBinding(session, workspace)));
        job.markRunning("7");
        job.markSucceeded(100);
        return job;
    }

    @Test
    void viewTemplatesReturnsList() {
        when(reportAccess.listReportTemplates()).thenReturn(java.util.List.of("template1", "template2"));

        String result = service.viewTemplates();

        assertEquals("template1\ntemplate2", result);
    }

    @Test
    void generateReportReturnsPath() {
        when(reportAccess.generateReport(org.mockito.ArgumentMatchers.any()))
                .thenReturn("report.html");

        String result = service.generateReport("modern", "light", "");

        assertTrue(result.endsWith("report.html"));
    }

    @Test
    void generateReportOmitsThemeForJsonTemplates() {
        when(reportAccess.generateReport(org.mockito.ArgumentMatchers.any()))
                .thenReturn("report.json");

        String result = service.generateReport("traditional-json-plus", "light", "");

        assertTrue(result.endsWith("report.json"));
        ArgumentCaptor<ReportGenerationRequest> captor = ArgumentCaptor.forClass(ReportGenerationRequest.class);
        verify(reportAccess).generateReport(captor.capture());
        assertEquals("traditional-json-plus", captor.getValue().template());
        assertEquals("", captor.getValue().theme());
    }

    @Test
    void generateReportUsesBoundaryScopedDirectory() throws Exception {
        Path reportRoot = Files.createTempDirectory("report-service-root");
        Path scopedRoot = reportRoot.resolve("tenants/tenant-alpha/workspaces/workspace-one");
        ReflectionTestUtils.setField(service, "reportDirectory", reportRoot.toString());
        service.setReportArtifactBoundary(new ReportArtifactBoundary() {
            @Override
            public Path resolveWriteDirectory(Path defaultDirectory) {
                return scopedRoot;
            }

            @Override
            public Path resolveReadDirectory(Path defaultDirectory) {
                return scopedRoot;
            }
        });

        when(reportAccess.generateReport(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> {
                    ReportGenerationRequest request = invocation.getArgument(0, ReportGenerationRequest.class);
                    Path reportPath = Path.of(request.reportDirectory()).resolve(request.reportFileName() + ".json");
                    Files.createDirectories(reportPath.getParent());
                    Files.writeString(reportPath, "{\"tenant\":\"tenant-alpha\"}");
                    return reportPath.toString();
                });

        String result = service.generateReport("traditional-json-plus", "light", "");

        assertTrue(result.startsWith(scopedRoot.toString()));
        assertTrue(Files.exists(Path.of(result)));
        ArgumentCaptor<ReportGenerationRequest> captor = ArgumentCaptor.forClass(ReportGenerationRequest.class);
        verify(reportAccess).generateReport(captor.capture());
        assertEquals(scopedRoot.toString(), captor.getValue().reportDirectory());
    }

    @Test
    void generateReportRejectsBoundaryWriteDirectoryOutsideConfiguredRoot() throws Exception {
        Path reportRoot = Files.createTempDirectory("report-service-root");
        ReflectionTestUtils.setField(service, "reportDirectory", reportRoot.toString());
        service.setReportArtifactBoundary(new ReportArtifactBoundary() {
            @Override
            public Path resolveWriteDirectory(Path defaultDirectory) {
                return Path.of("/");
            }

            @Override
            public Path resolveReadDirectory(Path defaultDirectory) {
                return defaultDirectory;
            }
        });

        assertThrowsExactly(IllegalArgumentException.class,
                () -> service.generateReport("traditional-json-plus", "light", ""));
    }

    @Test
    void readReportRejectsBoundaryReadDirectoryOutsideConfiguredRoot() throws Exception {
        Path reportRoot = Files.createTempDirectory("report-service-root");
        Path siblingRoot = Files.createTempDirectory("report-service-sibling");
        Path siblingReport = siblingRoot.resolve("report.json");
        Files.writeString(siblingReport, "{\"status\":\"bad\"}");
        ReflectionTestUtils.setField(service, "reportDirectory", reportRoot.toString());
        service.setReportArtifactBoundary(new ReportArtifactBoundary() {
            @Override
            public Path resolveWriteDirectory(Path defaultDirectory) {
                return defaultDirectory;
            }

            @Override
            public Path resolveReadDirectory(Path defaultDirectory) {
                return siblingRoot;
            }
        });

        assertThrowsExactly(IllegalArgumentException.class,
                () -> service.readReport(siblingReport.toString(), 1000));
    }

    @Test
    void generateReportCopiesConfiguredRootPermissionsToWorkspaceDirectoryPath() throws Exception {
        Path reportRoot = Files.createTempDirectory("report-service-root-permissions");
        Path workspaceParent = reportRoot.resolve("workspaces");
        Path workspaceDirectory = workspaceParent.resolve("default-workspace");
        Set<PosixFilePermission> rootPermissions = Set.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
                PosixFilePermission.GROUP_READ,
                PosixFilePermission.GROUP_WRITE,
                PosixFilePermission.GROUP_EXECUTE,
                PosixFilePermission.OTHERS_READ,
                PosixFilePermission.OTHERS_WRITE,
                PosixFilePermission.OTHERS_EXECUTE
        );
        try {
            Files.setPosixFilePermissions(reportRoot, rootPermissions);
        } catch (UnsupportedOperationException ignored) {
            return;
        }
        ReflectionTestUtils.setField(service, "reportDirectory", reportRoot.toString());
        when(reportAccess.generateReport(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(invocation -> {
                    ReportGenerationRequest request = invocation.getArgument(0, ReportGenerationRequest.class);
                    Path reportDirectory = Path.of(request.reportDirectory());
                    assertEquals(rootPermissions, Files.getPosixFilePermissions(reportDirectory));
                    Path reportPath = reportDirectory.resolve(request.reportFileName() + ".json");
                    Files.writeString(reportPath, "{\"status\":\"ok\"}");
                    return reportPath.toString();
                });

        String result = service.generateReport("traditional-json-plus", "light", "");

        assertEquals(rootPermissions, Files.getPosixFilePermissions(workspaceParent));
        assertEquals(rootPermissions, Files.getPosixFilePermissions(workspaceDirectory));
        assertTrue(result.startsWith(workspaceDirectory.toString()));
    }

    @Test
    void readReportReturnsFileContents() throws Exception {
        Path reportDir = Files.createTempDirectory("report-service-test");
        Path reportFile = reportDir.resolve("workspaces/default-workspace/sample-report.json");
        Files.createDirectories(reportFile.getParent());
        Files.writeString(reportFile, "{\"status\":\"ok\"}");
        ReflectionTestUtils.setField(service, "reportDirectory", reportDir.toString());

        String result = service.readReport(reportFile.toString(), 1000);

        assertTrue(result.contains("Report artifact"));
        assertTrue(result.contains("Truncated: no"));
        assertTrue(result.contains("{\"status\":\"ok\"}"));
    }

    @Test
    void readReportRejectsOtherWorkspaceReportPath() throws Exception {
        Path reportDir = Files.createTempDirectory("report-service-test");
        Path otherWorkspaceReport = reportDir.resolve("workspaces/other-workspace/report.json");
        Files.createDirectories(otherWorkspaceReport.getParent());
        Files.writeString(otherWorkspaceReport, "{\"status\":\"other\"}");
        ReflectionTestUtils.setField(service, "reportDirectory", reportDir.toString());

        assertThrowsExactly(IllegalArgumentException.class, () -> service.readReport(otherWorkspaceReport.toString(), 1000));
    }

    @Test
    void readReportRejectsTraversalOutsideReportDirectory() throws Exception {
        Path reportDir = Files.createTempDirectory("report-service-test-root");
        Path outsideFile = Files.createTempFile("report-service-test-outside", ".txt");
        ReflectionTestUtils.setField(service, "reportDirectory", reportDir.toString());

        assertThrowsExactly(IllegalArgumentException.class, () -> service.readReport(outsideFile.toString(), 1000));
    }
}
