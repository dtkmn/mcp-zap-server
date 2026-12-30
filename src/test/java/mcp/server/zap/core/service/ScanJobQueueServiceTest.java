package mcp.server.zap.core.service;

import com.sun.net.httpserver.HttpServer;
import mcp.server.zap.core.configuration.ApiKeyProperties;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineAjaxSpiderExecution;
import mcp.server.zap.core.gateway.EngineBusyException;
import mcp.server.zap.core.gateway.EngineScanExecution;
import mcp.server.zap.core.gateway.GatewayRecordFactory;
import mcp.server.zap.core.gateway.NativeScanLaunch;
import org.junit.jupiter.api.extension.RegisterExtension;
import mcp.server.zap.core.gateway.TimeoutZapClientApi;
import mcp.server.zap.core.gateway.ZapEngineAjaxSpiderExecution;
import mcp.server.zap.core.gateway.ZapEngineAdapter;
import mcp.server.zap.core.model.ScanEngineObservation.EngineState;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.auth.bootstrap.AuthSessionService;
import mcp.server.zap.core.service.authz.ToolActionAvailability;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import mcp.server.zap.core.service.protection.RequestIdentityHolder;
import mcp.server.zap.core.service.queue.ScanJobClaimToken;
import mcp.server.zap.core.service.queue.ScanJobLaunchSafety;
import mcp.server.zap.core.service.queue.leadership.LeadershipDecision;
import mcp.server.zap.core.service.queue.leadership.QueueLeadershipCoordinator;
import mcp.server.zap.core.service.queue.leadership.SingleNodeQueueLeadershipCoordinator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static mcp.server.zap.core.service.GuardedQueueTestSupport.startReplies;
import static mcp.server.zap.core.service.GuardedQueueTestSupport.launch;

public class ScanJobQueueServiceTest {
    @RegisterExtension
    final GuardedQueueTestSupport launches = new GuardedQueueTestSupport();

    private ActiveScanService activeScanService;
    private final EngineScanExecution companion = mock(EngineScanExecution.class);
    private SpiderScanService spiderScanService;
    private AjaxSpiderService ajaxSpiderService;
    private ClientSpiderService clientSpiderService;
    private UrlValidationService urlValidationService;
    private ScanLimitProperties scanLimitProperties;

    @BeforeEach
    void setup() {
        activeScanService = mock(ActiveScanService.class);
        spiderScanService = mock(SpiderScanService.class);
        ajaxSpiderService = mock(AjaxSpiderService.class);
        clientSpiderService = mock(ClientSpiderService.class);
        doAnswer(invocation -> {
            when(ajaxSpiderService.isAjaxSpiderRunning()).thenReturn(false);
            return null;
        }).when(ajaxSpiderService).stopAjaxSpiderJob();
        urlValidationService = mock(UrlValidationService.class);
        scanLimitProperties = mock(ScanLimitProperties.class);

        when(scanLimitProperties.getMaxConcurrentActiveScans()).thenReturn(1);
        when(scanLimitProperties.getMaxConcurrentSpiderScans()).thenReturn(1);
    }

    private ScanJobQueueService defaultQueue() {
        return launches.guarded(new ScanJobQueueService(
                activeScanService, spiderScanService, ajaxSpiderService, clientSpiderService,
                urlValidationService, scanLimitProperties,
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1),
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1),
                false, TestPostgresJobStore.freshStore(), new SingleNodeQueueLeadershipCoordinator()
        ), companion);
    }

    @AfterEach
    void tearDown() {
        RequestIdentityHolder.clear();
    }

    private ScanJobQueueService newServiceWithPolicies(
            ScanJobQueueService.RetryPolicy activePolicy,
            ScanJobQueueService.RetryPolicy spiderPolicy
    ) {
        return launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                ajaxSpiderService,
                urlValidationService,
                scanLimitProperties,
                activePolicy,
                spiderPolicy,
                false,
                TestPostgresJobStore.freshStore()
        ));
    }

    @Test
    void unconfiguredQueueCannotAdmitOrDispatchWork() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJobQueueService unconfigured = new ScanJobQueueService(activeScanService, spiderScanService,
                urlValidationService, scanLimitProperties, 3, false, store);
        try {
            assertThrows(NullPointerException.class,
                    () -> unconfigured.queueActiveScan("http://example.com", "true", null, null));
            assertThrows(NullPointerException.class, unconfigured::processQueue);
            assertTrue(store.list().isEmpty());
            verify(activeScanService, never()).startActiveScanJob(any(), any(), any(), any());
            verify(spiderScanService, never()).startSpiderScanJob(any(), any());
        } finally { unconfigured.shutdownExecutor(); }
    }

    @Test
    void configuredQueueCannotReplaceItsLaunchOwner() {
        var service = defaultQueue();
        assertThrows(IllegalStateException.class,
                () -> service.configureLaunchSafety(mock(ScanJobLaunchSafety.class)));
    }

    @Test
    void clientSpiderJobsUseNativeIdsAndShareTraditionalSpiderCapacity() {
        var service = defaultQueue();
        when(scanLimitProperties.getMaxConcurrentSpiderScans()).thenReturn(2);
        when(clientSpiderService.startClientSpiderJob(eq("http://example.com/client"), eq(4), eq(null), eq(null), any(NativeScanLaunch.class)))
                .thenAnswer(startReplies("client-1", "client-2"));
        when(spiderScanService.startSpiderScanJob(eq("http://example.com/http"), any(NativeScanLaunch.class))).thenAnswer(startReplies("spider-1"));

        String firstId = extractJobId(service.queueClientSpiderScan("http://example.com/client", 4, "client-first"));
        assertEquals(firstId, extractJobId(service.queueClientSpiderScan("http://example.com/client", 4, "client-first")));
        String secondId = extractJobId(service.queueClientSpiderScan("http://example.com/client", 4, "client-second"));
        String spiderId = extractJobId(service.queueSpiderScan("http://example.com/http", null));

        assertEquals(ScanJobType.CLIENT_SPIDER, service.getJobForTesting(firstId).getType());
        assertEquals("client-1", service.getJobForTesting(firstId).getZapScanId());
        assertEquals("client-2", service.getJobForTesting(secondId).getZapScanId());
        assertEquals(ScanJobStatus.RUNNING, service.getJobForTesting(secondId).getStatus());
        assertEquals(ScanJobStatus.QUEUED, service.getJobForTesting(spiderId).getStatus());
        verify(spiderScanService, never()).startSpiderScanJob(anyString(), any(NativeScanLaunch.class));

        when(clientSpiderService.getClientSpiderProgressPercent("client-1")).thenReturn(100);
        advanceQueueUntilRunning(service, spiderId);

        assertEquals(ScanJobStatus.STOPPED, service.getJobForTesting(firstId).getStatus());
        assertEquals(ScanJobStatus.RUNNING, service.getJobForTesting(secondId).getStatus());
        verify(clientSpiderService, times(2)).startClientSpiderJob(eq("http://example.com/client"), eq(4), eq(null), eq(null), any(NativeScanLaunch.class));
        verify(spiderScanService).startSpiderScanJob(eq("http://example.com/http"), any(NativeScanLaunch.class));
        verify(ajaxSpiderService, never()).stopAjaxSpiderJob();
    }

    @Test
    void invalidClientSpiderDepthIsRejectedBeforeAdmission() {
        var service = defaultQueue();
        assertThrows(IllegalArgumentException.class,
                () -> service.queueClientSpiderScan("http://example.com", -1, null));
        verify(clientSpiderService, never()).startClientSpiderJob(anyString(), any(), eq(null), eq(null), any(NativeScanLaunch.class));
    }

    @Test
    void authenticatedClientSpiderNamesAreStoredAndIncludedInIdempotency() {
        var service = defaultQueue();
        when(clientSpiderService.startClientSpiderJob(eq("http://example.com/client"), eq(4), eq("Application"), eq("alice"), any(NativeScanLaunch.class)))
                .thenAnswer(startReplies("client-user-1"));

        String jobId = extractJobId(service.queueClientSpiderScan(
                "http://example.com/client", 4, " Application ", " alice ", "client-auth"));
        ScanJob job = service.getJobForTesting(jobId);

        assertEquals(ScanJobType.CLIENT_SPIDER, job.getType());
        assertEquals("client-user-1", job.getZapScanId());
        assertEquals(Map.of("targetUrl", "http://example.com/client", "maxDepth", "4",
                "contextName", "Application", "userName", "alice"), job.getParameters());
        assertEquals(jobId, extractJobId(service.queueClientSpiderScan(
                "http://example.com/client", 4, "Application", "alice", "client-auth")));
        assertThrows(IllegalStateException.class, () -> service.queueClientSpiderScan(
                "http://example.com/client", 4, "Application", "bob", "client-auth"));
        assertThrows(IllegalStateException.class, () -> service.queueClientSpiderScan(
                "http://example.com/client", 4, "Other application", "alice", "client-auth"));
        assertThrows(IllegalStateException.class, () -> service.queueClientSpiderScan(
                "http://example.com/client", 4, "client-auth"));
        verify(clientSpiderService).startClientSpiderJob(eq("http://example.com/client"), eq(4), eq("Application"), eq("alice"), any(NativeScanLaunch.class));
    }

    @ParameterizedTest
    @MethodSource("partialClientSpiderAuthenticationNames")
    void partialClientSpiderAuthenticationIsRejectedBeforeAdmission(String contextName, String userName) {
        var service = defaultQueue();
        assertThrowsExactly(IllegalArgumentException.class, () -> service.queueClientSpiderScan(
                "http://example.com", null, contextName, userName, null));
        verify(clientSpiderService, never()).startClientSpiderJob(anyString(), any(), anyString(), anyString(), any(NativeScanLaunch.class));
        verify(clientSpiderService, never()).startClientSpiderJob(anyString(), any(), eq(null), eq(null), any(NativeScanLaunch.class));
    }

    static Stream<Arguments> partialClientSpiderAuthenticationNames() {
        return Stream.of(
                Arguments.of("Application", null),
                Arguments.of("Application", ""),
                Arguments.of("Application", " "),
                Arguments.of(null, "alice"),
                Arguments.of("", "alice"),
                Arguments.of(" ", "alice")
        );
    }

    @ParameterizedTest
    @MethodSource("anonymousClientSpiderAuthenticationNames")
    void absentClientSpiderAuthenticationUsesAnonymousCrawl(String contextName, String userName) {
        var service = defaultQueue();
        when(clientSpiderService.startClientSpiderJob(eq("http://example.com/client"), eq(0), eq(null), eq(null), any(NativeScanLaunch.class)))
                .thenAnswer(startReplies("client-anonymous"));

        String jobId = extractJobId(service.queueClientSpiderScan(
                "http://example.com/client", 0, contextName, userName, null));
        ScanJob job = service.getJobForTesting(jobId);

        assertEquals(ScanJobStatus.RUNNING, job.getStatus());
        assertEquals("client-anonymous", job.getZapScanId());
        assertEquals(Map.of("targetUrl", "http://example.com/client", "maxDepth", "0"), job.getParameters());
        verify(clientSpiderService).startClientSpiderJob(eq("http://example.com/client"), eq(0), eq(null), eq(null), any(NativeScanLaunch.class));
        verify(clientSpiderService, never()).startClientSpiderJob(anyString(), any(), anyString(), anyString(), any(NativeScanLaunch.class));
    }

    static Stream<Arguments> anonymousClientSpiderAuthenticationNames() {
        return Stream.of(
                Arguments.of(null, null),
                Arguments.of(null, " "),
                Arguments.of(" ", null),
                Arguments.of(" ", " ")
        );
    }

    @Test
    void authenticatedClientSpiderStartupRetryKeepsAuthenticationAndBindsTheStopToTheAcceptedRun() {
        var service = defaultQueue();
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        when(clientSpiderService.startClientSpiderJob(eq("http://example.com/client"), eq(0), eq("Application"), eq("alice"), any(NativeScanLaunch.class)))
                .thenThrow(new ZapApiException("Browser temporarily unavailable", null))
                .thenAnswer(observedAcceptance(origin));

        String jobId = extractJobId(service.queueClientSpiderScan(
                "http://example.com/client", 0, "Application", "alice", "client-auth-retry"));
        ScanJob waiting = service.getJobForTesting(jobId);
        assertEquals(ScanJobStatus.QUEUED, waiting.getStatus());
        assertEquals(1, waiting.getAttempts());
        assertNull(waiting.getZapScanId());
        assertThat(waiting.getLastError()).contains("Browser temporarily unavailable");

        service.processQueueOnceForTesting();

        ScanJob running = service.getJobForTesting(jobId);
        assertEquals(ScanJobStatus.RUNNING, running.getStatus());
        assertEquals("7", running.getZapScanId());
        assertEquals(origin, running.acceptanceOrigin());
        assertEquals(2, running.getAttempts());
        TestPostgresJobStore.saveObservation(running, EngineState.RUNNING, 35);
        when(companion.prepareObservedCrawlStop("clientSpider", "7", origin))
                .thenReturn(() -> publishStopObservation(origin, EngineState.STOPPED_OUTCOME_UNKNOWN));
        assertThat(service.cancelScanJob(jobId))
                .contains("Status: STOPPED", "Progress: 35%", "Outcome: UNCONFIRMED")
                .doesNotContain("CANCELLED");
        assertEquals(ScanJobStatus.STOPPED, service.getJobForTesting(jobId).getStatus());
        verify(clientSpiderService, times(2)).startClientSpiderJob(eq("http://example.com/client"), eq(0), eq("Application"), eq("alice"), any(NativeScanLaunch.class));
        verify(companion).prepareObservedCrawlStop("clientSpider", "7", origin);
        verifyNoMoreInteractions(companion);
        verifyNoNativeStops();
        verify(clientSpiderService, never()).startClientSpiderJob(anyString(), any(), eq(null), eq(null), any(NativeScanLaunch.class));
    }

    @Test
    void authenticatedClientSpiderStartupFailureExhaustsRetryBudgetWithoutAnonymousFallback() {
        var service = defaultQueue();
        when(clientSpiderService.startClientSpiderJob(eq("http://example.com/client"), eq(null), eq("Application"), eq("alice"), any(NativeScanLaunch.class)))
                .thenThrow(new ZapApiException("Browser authentication failed", null));

        String jobId = extractJobId(service.queueClientSpiderScan(
                "http://example.com/client", null, "Application", "alice", "client-auth-failure"));
        service.processQueueOnceForTesting();
        service.processQueueOnceForTesting();
        service.processQueueOnceForTesting();

        ScanJob failed = service.getJobForTesting(jobId);
        assertEquals(ScanJobStatus.FAILED, failed.getStatus());
        assertEquals(3, failed.getAttempts());
        assertNull(failed.getZapScanId());
        assertThat(service.getScanJobStatus(jobId))
                .contains("Status: FAILED", "Browser authentication failed", "Dead Letter: true");
        verify(clientSpiderService, times(3)).startClientSpiderJob(eq("http://example.com/client"), eq(null), eq("Application"), eq("alice"), any(NativeScanLaunch.class));
        verify(clientSpiderService, never()).startClientSpiderJob(anyString(), any(), eq(null), eq(null), any(NativeScanLaunch.class));
        verify(spiderScanService, never()).startSpiderScanJob(anyString(), any(NativeScanLaunch.class));
        verify(ajaxSpiderService, never()).startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class));
    }

    @Test
    void clientSpiderTransientStatusFailurePreservesRunningScanWithoutLaunchingDuplicate() {
        var service = defaultQueue();
        when(clientSpiderService.startClientSpiderJob(eq("http://example.com/client"), eq(null), eq(null), eq(null), any(NativeScanLaunch.class)))
                .thenAnswer(startReplies("client-poll"));
        when(clientSpiderService.getClientSpiderProgressPercent("client-poll"))
                .thenThrow(new ZapApiException("Client status temporarily unavailable", null))
                .thenReturn(45, 100);

        String jobId = extractJobId(service.queueClientSpiderScan("http://example.com/client", null, null));
        service.processQueueOnceForTesting();

        ScanJob recovering = service.getJobForTesting(jobId);
        assertEquals(ScanJobStatus.RUNNING, recovering.getStatus());
        assertEquals("client-poll", recovering.getZapScanId());
        assertEquals(1, recovering.getAttempts());
        assertThat(recovering.getLastError()).contains("Client status temporarily unavailable");

        service.processQueueOnceForTesting();
        assertEquals(45, service.getJobForTesting(jobId).getLastKnownProgress());
        service.processQueueOnceForTesting();

        assertEquals(ScanJobStatus.STOPPED, service.getJobForTesting(jobId).getStatus());
        assertThat(service.getScanJobStatus(jobId))
                .contains("Status: STOPPED\nOutcome: UNCONFIRMED", "Progress: 100%")
                .doesNotContain("Status: SUCCEEDED", "Queue Status:");
        verify(clientSpiderService).startClientSpiderJob(eq("http://example.com/client"), eq(null), eq(null), eq(null), any(NativeScanLaunch.class));
        verify(clientSpiderService, never()).stopClientSpiderJob(anyString());
    }

    @Test
    void authenticatedClientSpiderQueuedRestartRetainsParametersAndIdempotency() {
        when(scanLimitProperties.getMaxConcurrentSpiderScans()).thenReturn(0);
        PostgresScanJobStore sharedJobStore = TestPostgresJobStore.freshStore();
        ScanJobQueueService writer = launches.guarded(new ScanJobQueueService(
                activeScanService, spiderScanService, ajaxSpiderService, clientSpiderService,
                urlValidationService, scanLimitProperties,
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1),
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1),
                false, sharedJobStore, new SingleNodeQueueLeadershipCoordinator()));
        String jobId = extractJobId(writer.queueClientSpiderScan(
                "http://example.com/client", 0, "Application", "alice", "client-auth-restart"));
        writer.shutdownExecutor();

        ScanJobQueueService restored = launches.guarded(new ScanJobQueueService(
                activeScanService, spiderScanService, ajaxSpiderService, clientSpiderService,
                urlValidationService, scanLimitProperties,
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1),
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1),
                false, sharedJobStore, new SingleNodeQueueLeadershipCoordinator()));
        try {
            assertEquals(jobId, extractJobId(restored.queueClientSpiderScan(
                    "http://example.com/client", 0, "Application", "alice", "client-auth-restart")));
            assertEquals(ScanJobStatus.QUEUED, restored.getJobForTesting(jobId).getStatus());
            when(scanLimitProperties.getMaxConcurrentSpiderScans()).thenReturn(1);
            when(clientSpiderService.startClientSpiderJob(eq("http://example.com/client"), eq(0), eq("Application"), eq("alice"), any(NativeScanLaunch.class)))
                    .thenAnswer(startReplies("client-restored"));

            restored.processQueueOnceForTesting();

            assertEquals(ScanJobStatus.RUNNING, restored.getJobForTesting(jobId).getStatus());
            assertEquals("client-restored", restored.getJobForTesting(jobId).getZapScanId());
            assertEquals(1, sharedJobStore.list().size());
            verify(clientSpiderService).startClientSpiderJob(eq("http://example.com/client"), eq(0), eq("Application"), eq("alice"), any(NativeScanLaunch.class));
            verify(clientSpiderService, never()).startClientSpiderJob(anyString(), any(), eq(null), eq(null), any(NativeScanLaunch.class));
        } finally {
            restored.shutdownExecutor();
        }
    }

    @Test
    void queueActiveScanStartsImmediatelyWhenCapacityAvailable() {
        var service = defaultQueue();
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("A-101"));

        String response = service.queueActiveScan("http://example.com", null, null, null);
        String jobId = extractJobId(response);

        ScanJob job = service.getJobForTesting(jobId);
        assertNotNull(job);
        assertEquals(ScanJobStatus.RUNNING, job.getStatus());
        assertEquals("A-101", job.getZapScanId());
        assertEquals(0, job.getQueuePosition());
        assertEquals(1, job.getAttempts());
        verify(urlValidationService).validateUrl("http://example.com");
        verify(activeScanService).startActiveScanJob(eq("http://example.com"), eq("true"), eq(null), any(NativeScanLaunch.class));
    }

    @Test
    void enforcesConcurrencyAndStartsQueuedJobWhenSlotFrees() {
        var service = defaultQueue();
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class)))
                .thenAnswer(startReplies("A-1", "A-2"));
        when(activeScanService.getActiveScanProgressPercent("A-1"))
                .thenReturn(0, 100);

        String firstResponse = service.queueActiveScan("http://example.com/1", "true", null, null);
        String secondResponse = service.queueActiveScan("http://example.com/2", "true", null, null);

        String firstJobId = extractJobId(firstResponse);
        String secondJobId = extractJobId(secondResponse);

        ScanJob firstJob = service.getJobForTesting(firstJobId);
        ScanJob secondJob = service.getJobForTesting(secondJobId);

        assertEquals(ScanJobStatus.RUNNING, firstJob.getStatus());
        assertEquals(ScanJobStatus.QUEUED, secondJob.getStatus());
        verify(activeScanService, times(1)).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));

        advanceQueueUntilRunning(service, secondJobId);
        firstJob = service.getJobForTesting(firstJobId);
        secondJob = service.getJobForTesting(secondJobId);
        assertEquals(ScanJobStatus.SUCCEEDED, firstJob.getStatus());
        assertEquals("A-2", secondJob.getZapScanId());
        verify(activeScanService, times(2)).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));
    }

    @Test
    void getScanJobStatusRejectsJobsOutsideAccessBoundary() {
        var service = defaultQueue();
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("A-102"));

        String response = service.queueActiveScan("http://example.com", null, null, null);
        String jobId = extractJobId(response);
        service.setScanJobAccessBoundary(job -> false);

        IllegalArgumentException error = assertThrowsExactly(
                IllegalArgumentException.class,
                () -> service.getScanJobStatus(jobId)
        );

        assertEquals("No scan job found for ID: " + jobId, error.getMessage());
    }

    @Test
    void defaultWorkspaceBoundaryRejectsOtherWorkspaceQueueObjects() {
        var service = defaultQueue();
        ApiKeyProperties apiKeyProperties = new ApiKeyProperties();
        ApiKeyProperties.ApiKeyClient clientA = new ApiKeyProperties.ApiKeyClient();
        clientA.setClientId("client-a");
        clientA.setWorkspaceId("workspace-a");
        ApiKeyProperties.ApiKeyClient clientB = new ApiKeyProperties.ApiKeyClient();
        clientB.setClientId("client-b");
        clientB.setWorkspaceId("workspace-b");
        apiKeyProperties.setApiKeys(List.of(clientA, clientB));
        service.setClientWorkspaceResolver(new ClientWorkspaceResolver(apiKeyProperties));
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class)))
                .thenAnswer(startReplies("A-client-a", "A-client-b"));

        RequestIdentityHolder.set("client-a", "workspace-a");
        String clientAJobId = extractJobId(service.queueActiveScan("http://a.example.com", null, null, null));

        RequestIdentityHolder.set("client-b", "workspace-b");
        String clientBJobId = extractJobId(service.queueActiveScan("http://b.example.com", null, null, null));

        String clientBStatus = service.getScanJobStatus(clientBJobId);
        assertTrue(clientBStatus.contains(clientBJobId));
        assertTrue(!clientBStatus.contains(clientAJobId));
        assertThrowsExactly(IllegalArgumentException.class, () -> service.getScanJobStatus(clientAJobId));

        RequestIdentityHolder.set("client-a", "workspace-a");
        assertThrowsExactly(IllegalArgumentException.class, () -> service.cancelScanJob(clientBJobId));
    }

    @Test
    void heldLaunchStatusAllowsAnotherRequesterInTheSameWorkspaceWithoutNativeEffects() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJobQueueService queue = heldStatusVisibilityQueue(store);
        ScanJob held = heldStatusJob("routine-scanner");
        store.upsertAll(List.of(held));

        assertThat(queue.getScanJobStatus(held.getId()))
                .contains("Job ID: " + held.getId(), "Status: START_OUTCOME_UNKNOWN",
                        "Progress: unknown (possible execution remains held)",
                        "Launch Attempt ID: attempt-reconciliation-view",
                        "Reconciliation Version: 2")
                .doesNotContain("sensitive-target.test");
        assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, store.load(held.getId()).orElseThrow().getStatus());
        assertEquals("attempt-reconciliation-view", store.load(held.getId()).orElseThrow().getLaunchAttempt().id());
        assertEquals(2, store.load(held.getId()).orElseThrow().getLaunchAttempt().resolutionVersion());
        verifyNoInteractions(activeScanService, spiderScanService, ajaxSpiderService, clientSpiderService);
    }

    @Test
    void heldLaunchStatusHidesOtherWorkspaceJobsWithoutNativeEffects() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJobQueueService queue = heldStatusVisibilityQueue(store);
        ScanJob held = heldStatusJob("other-scanner");
        store.upsertAll(List.of(held));

        assertThat(assertThrowsExactly(IllegalArgumentException.class, () -> queue.getScanJobStatus(held.getId())))
                .hasMessage("No scan job found for ID: " + held.getId());
        assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, store.load(held.getId()).orElseThrow().getStatus());
        assertEquals("attempt-reconciliation-view", store.load(held.getId()).orElseThrow().getLaunchAttempt().id());
        assertEquals(2, store.load(held.getId()).orElseThrow().getLaunchAttempt().resolutionVersion());
        verifyNoInteractions(activeScanService, spiderScanService, ajaxSpiderService, clientSpiderService);
    }

    @Test
    void heldLaunchStatusRespectsACustomSameWorkspaceDenialWithoutNativeEffects() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJobQueueService queue = heldStatusVisibilityQueue(store);
        ScanJob held = heldStatusJob("routine-scanner");
        store.upsertAll(List.of(held));
        queue.setScanJobAccessBoundary(job -> false);

        assertThat(assertThrowsExactly(IllegalArgumentException.class, () -> queue.getScanJobStatus(held.getId())))
                .hasMessage("No scan job found for ID: " + held.getId());
        assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, store.load(held.getId()).orElseThrow().getStatus());
        assertEquals("attempt-reconciliation-view", store.load(held.getId()).orElseThrow().getLaunchAttempt().id());
        assertEquals(2, store.load(held.getId()).orElseThrow().getLaunchAttempt().resolutionVersion());
        verifyNoInteractions(activeScanService, spiderScanService, ajaxSpiderService, clientSpiderService);
    }

    private ScanJobQueueService heldStatusVisibilityQueue(PostgresScanJobStore store) {
        ScanJobQueueService queue = launches.guarded(new ScanJobQueueService(
                activeScanService, spiderScanService, ajaxSpiderService, clientSpiderService,
                urlValidationService, scanLimitProperties,
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1),
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1), false, store,
                new SingleNodeQueueLeadershipCoordinator()));
        ApiKeyProperties clients = new ApiKeyProperties();
        clients.setApiKeys(List.of(heldStatusClient("status-reader", "shared-workspace"),
                heldStatusClient("routine-scanner", "shared-workspace"),
                heldStatusClient("other-scanner", "other-workspace")));
        queue.setClientWorkspaceResolver(new ClientWorkspaceResolver(clients));
        RequestIdentityHolder.set("status-reader", "shared-workspace");
        return queue;
    }

    private ApiKeyProperties.ApiKeyClient heldStatusClient(String id, String workspace) {
        ApiKeyProperties.ApiKeyClient client = new ApiKeyProperties.ApiKeyClient();
        client.setClientId(id);
        client.setWorkspaceId(workspace);
        return client;
    }

    private ScanJob heldStatusJob(String requester) {
        ScanJob job = new ScanJob("held-reconciliation-view", ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "https://sensitive-target.test"), Instant.now(), 3, requester, null);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt-reconciliation-view", "old-controller", Instant.now(), 2));
        job.markLaunchUnknown("Response was lost");
        return job;
    }

    @Test
    void restoresDurableQueueSnapshotOnServiceRestart() {
        PostgresScanJobStore sharedJobStore = TestPostgresJobStore.freshStore();
        ScanJobQueueService writerService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                sharedJobStore,
                new SingleNodeQueueLeadershipCoordinator()
        ));

        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("A-restart"));

        String runningJobId = extractJobId(writerService.queueActiveScan("http://example.com/restore-1", "true", null, null));
        String queuedJobId = extractJobId(writerService.queueActiveScan("http://example.com/restore-2", "true", null, null));

        ScanJobQueueService restoredService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                sharedJobStore,
                new SingleNodeQueueLeadershipCoordinator()
        ));

        ScanJob restoredRunning = restoredService.getJobForTesting(runningJobId);
        ScanJob restoredQueued = restoredService.getJobForTesting(queuedJobId);

        assertNotNull(restoredRunning);
        assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, restoredRunning.getStatus());
        assertEquals("A-restart", restoredRunning.getZapScanId());

        assertNotNull(restoredQueued);
        assertEquals(ScanJobStatus.QUEUED, restoredQueued.getStatus());
        verify(activeScanService, times(1)).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));
    }

    @Test
    void restartRecoveryRestoresPersistedQueuedJobAndPosition() {
        PostgresScanJobStore sharedJobStore = TestPostgresJobStore.freshStore();
        when(scanLimitProperties.getMaxConcurrentActiveScans()).thenReturn(0);

        ScanJob restoredJob = ScanJob.restore(
                "job-dup",
                ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "http://example.com/dup", "recurse", "true", "policy", ""),
                Instant.now(),
                3,
                ScanJobStatus.QUEUED,
                0,
                null,
                null,
                null,
                null,
                null,
                0,
                0
        );
        restoredJob.assignQueuePosition(1);
        sharedJobStore.upsertAll(List.of(restoredJob));

        ScanJobQueueService restoredService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                sharedJobStore,
                new SingleNodeQueueLeadershipCoordinator()
        ));

        restoredService.processQueueOnceForTesting();
        assertThat(sharedJobStore.listStrict()).singleElement().satisfies(job -> {
            assertEquals("job-dup", job.getId());
            assertEquals(ScanJobStatus.QUEUED, job.getStatus());
            assertEquals(1, job.getQueuePosition());
        });
    }

    @Test
    void restartRecoveryHoldsRunningJobWithoutScanId() {
        PostgresScanJobStore sharedJobStore = TestPostgresJobStore.freshStore();

        ScanJob invalidRunningJob = ScanJob.restore(
                "job-running-no-id",
                ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "http://example.com/running", "recurse", "true", "policy", ""),
                Instant.now(),
                3,
                ScanJobStatus.RUNNING,
                1,
                null,
                null,
                Instant.now(),
                null,
                null,
                10,
                0
        );
        sharedJobStore.upsertAll(List.of(invalidRunningJob));

        ScanJobQueueService restoredService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                sharedJobStore,
                new SingleNodeQueueLeadershipCoordinator()
        ));

        ScanJob repairedJob = restoredService.getJobForTesting("job-running-no-id");
        assertNotNull(repairedJob);
        assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, repairedJob.getStatus());
        assertTrue(repairedJob.hasUnresolvedLaunch());
        assertThat(repairedJob.getLastError()).contains("without a launch receipt");
    }

    @Test
    void submittingReplicaCanClaimAndStartSharedQueuedJob() {
        PostgresScanJobStore sharedJobStore = TestPostgresJobStore.freshStore();
        SharedLeadershipState leadershipState = new SharedLeadershipState("node-a");
        TestQueueLeadershipCoordinator leaderCoordinator = new TestQueueLeadershipCoordinator("node-a", leadershipState);
        TestQueueLeadershipCoordinator followerCoordinator = new TestQueueLeadershipCoordinator("node-b", leadershipState);

        when(scanLimitProperties.getMaxConcurrentActiveScans()).thenReturn(1);
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("A-follower"));

        ScanJobQueueService leaderService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                sharedJobStore,
                leaderCoordinator
        ));
        ScanJobQueueService followerService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                sharedJobStore,
                followerCoordinator
        ));

        String response = followerService.queueActiveScan("http://example.com/follower", "true", null, null);
        String jobId = extractJobId(response);

        ScanJob followerJob = followerService.getJobForTesting(jobId);
        assertNotNull(followerJob);
        assertEquals(ScanJobStatus.RUNNING, followerJob.getStatus());
        assertEquals("A-follower", followerJob.getZapScanId());
        assertEquals("node-b", followerJob.getClaimOwnerId());
        verify(activeScanService, times(1)).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));

        leaderService.processQueueOnceForTesting();

        ScanJob leaderJob = leaderService.getJobForTesting(jobId);
        assertNotNull(leaderJob);
        assertEquals(ScanJobStatus.RUNNING, leaderJob.getStatus());
        assertEquals("A-follower", leaderJob.getZapScanId());
        assertEquals("node-b", leaderJob.getClaimOwnerId());
        verify(activeScanService, times(1)).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));
    }

    @Test
    void repeatedQueueAdmissionWithSameIdempotencyKeyReturnsExistingJob() {
        var service = defaultQueue();
        when(scanLimitProperties.getMaxConcurrentActiveScans()).thenReturn(0);

        String firstResponse = service.queueActiveScan("http://example.com/idempotent", "true", null, "req-123");
        String secondResponse = service.queueActiveScan("http://example.com/idempotent", "true", null, "req-123");

        String firstJobId = extractJobId(firstResponse);
        String secondJobId = extractJobId(secondResponse);
        ScanJob storedJob = service.getJobForTesting(firstJobId);

        assertEquals(firstJobId, secondJobId);
        assertNotNull(storedJob);
        assertEquals("req-123", storedJob.getIdempotencyKey());
        assertTrue(secondResponse.contains("existing job returned for idempotent retry"));
        assertThat(service.listJobsSnapshot()).extracting(ScanJob::getId).containsExactly(firstJobId);

        // The key is a lookup, even when capacity has opened since the first admission.
        when(scanLimitProperties.getMaxConcurrentActiveScans()).thenReturn(1);
        assertThat(service.queueActiveScan("http://example.com/idempotent", "true", null, "req-123"))
                .contains("Status: QUEUED");
        verify(activeScanService, never()).startActiveScanJob(any(), any(), any(), any());
        when(scanLimitProperties.getMaxConcurrentActiveScans()).thenReturn(0);

        // A retry of a finished job must not dispatch another request when a slot opens.
        service.cancelScanJob(firstJobId);
        String waiting = extractJobId(service.queueActiveScan("http://example.com/waiting", "true", null, "req-456"));
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class)))
                .thenAnswer(startReplies("7"));
        when(scanLimitProperties.getMaxConcurrentActiveScans()).thenReturn(1);
        String replay = service.queueActiveScan("http://example.com/idempotent", "true", null, "req-123");
        assertEquals(firstJobId, extractJobId(replay));
        ScanJob untouched = service.getJobForTesting(waiting);
        assertEquals(ScanJobStatus.QUEUED, untouched.getStatus());
        assertNull(untouched.getClaimOwnerId());

        service.processQueueOnceForTesting();
        assertEquals(ScanJobStatus.RUNNING, service.getJobForTesting(waiting).getStatus());
    }

    @Test
    void reusingIdempotencyKeyForDifferentRequestIsRejected() {
        var service = defaultQueue();
        when(scanLimitProperties.getMaxConcurrentActiveScans()).thenReturn(0);

        service.queueActiveScan("http://example.com/idempotent-a", "true", null, "req-456");

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> service.queueActiveScan("http://example.com/idempotent-b", "true", null, "req-456")
        );

        assertTrue(exception.getMessage().contains("already been used"));
    }

    @Test
    void concurrentFollowerAdmissionsDeduplicateSharedIdempotencyKey() throws Exception {
        PostgresScanJobStore sharedJobStore = TestPostgresJobStore.freshStore();
        SharedLeadershipState leadershipState = new SharedLeadershipState("node-c");
        TestQueueLeadershipCoordinator followerCoordinatorA = new TestQueueLeadershipCoordinator("node-a", leadershipState);
        TestQueueLeadershipCoordinator followerCoordinatorB = new TestQueueLeadershipCoordinator("node-b", leadershipState);

        when(scanLimitProperties.getMaxConcurrentActiveScans()).thenReturn(0);

        ScanJobQueueService followerServiceA = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                sharedJobStore,
                followerCoordinatorA
        ));
        ScanJobQueueService followerServiceB = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                sharedJobStore,
                followerCoordinatorB
        ));

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier barrier = new CyclicBarrier(2);
            Future<String> firstAdmission = executor.submit(() -> {
                barrier.await();
                return followerServiceA.queueActiveScan("http://example.com/concurrent", "true", null, "req-789");
            });
            Future<String> secondAdmission = executor.submit(() -> {
                barrier.await();
                return followerServiceB.queueActiveScan("http://example.com/concurrent", "true", null, "req-789");
            });

            String firstJobId = extractJobId(firstAdmission.get());
            String secondJobId = extractJobId(secondAdmission.get());

            assertEquals(firstJobId, secondJobId);
            assertEquals(1, sharedJobStore.list().size());
            assertEquals("req-789", sharedJobStore.load(firstJobId).orElseThrow().getIdempotencyKey());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void queuedAjaxSpiderUsesSharedJobLifecycle() {
        var service = defaultQueue();
        when(ajaxSpiderService.startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("ajax-spider:1"));
        when(ajaxSpiderService.isAjaxSpiderRunning()).thenReturn(true, false);

        String response = service.queueAjaxSpiderScan("http://example.com/spa", "ajax-req-1");
        String jobId = extractJobId(response);

        ScanJob runningJob = service.getJobForTesting(jobId);
        assertNotNull(runningJob);
        assertEquals(ScanJobStatus.RUNNING, runningJob.getStatus());
        assertEquals(ScanJobType.AJAX_SPIDER, runningJob.getType());
        assertEquals("ajax-spider:1", runningJob.getZapScanId());

        service.processQueueOnceForTesting();
        assertEquals(ScanJobStatus.RUNNING, service.getJobForTesting(jobId).getStatus());

        service.processQueueOnceForTesting();
        assertEquals(ScanJobStatus.STOPPED, service.getJobForTesting(jobId).getStatus());
        verify(ajaxSpiderService).startAjaxSpiderJobTracked(eq("http://example.com/spa"), anyString(), any(), any(NativeScanLaunch.class));
        verify(ajaxSpiderService, times(2)).isAjaxSpiderRunning();
    }

    @Test
    void onlyOneAjaxSpiderJobStartsAtATimeEvenWhenSpiderCapacityAllowsMore() {
        var service = defaultQueue();
        when(scanLimitProperties.getMaxConcurrentSpiderScans()).thenReturn(5);
        when(ajaxSpiderService.startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("ajax-spider:1", "ajax-spider:2"));
        when(ajaxSpiderService.isAjaxSpiderRunning()).thenReturn(true, false);

        String firstJobId = extractJobId(service.queueAjaxSpiderScan("http://example.com/spa-1", "ajax-1"));
        String secondJobId = extractJobId(service.queueAjaxSpiderScan("http://example.com/spa-2", "ajax-2"));

        assertEquals(ScanJobStatus.RUNNING, service.getJobForTesting(firstJobId).getStatus());
        assertEquals(ScanJobStatus.QUEUED, service.getJobForTesting(secondJobId).getStatus());
        verify(ajaxSpiderService, times(1)).startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class));

        advanceQueueUntilRunning(service, secondJobId);
        assertEquals(ScanJobStatus.STOPPED, service.getJobForTesting(firstJobId).getStatus());
        verify(ajaxSpiderService, times(2)).startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class));
    }

    private void advanceQueueUntilRunning(ScanJobQueueService service, String jobId) {
        await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> {
            service.processQueueOnceForTesting();
            assertEquals(ScanJobStatus.RUNNING, service.getJobForTesting(jobId).getStatus());
        });
    }

    @Test
    void cancelledAjaxSpiderRemainsCancelledWhenCrawlerStops() {
        var service = defaultQueue();
        when(ajaxSpiderService.startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("ajax-spider:1"));
        when(ajaxSpiderService.isAjaxSpiderRunning()).thenReturn(true);
        String jobId = extractJobId(service.queueAjaxSpiderScan("http://example.com/spa", "ajax-cancel"));

        service.cancelScanJob(jobId);
        when(ajaxSpiderService.isAjaxSpiderRunning()).thenReturn(false);
        service.processQueueOnceForTesting();

        assertEquals(ScanJobStatus.CANCELLED, service.getJobForTesting(jobId).getStatus());
        String status = service.getScanJobStatus(jobId);
        assertTrue(status.contains("Status: CANCELLED"));
        assertTrue(status.contains("Progress: unavailable"));
        assertFalse(status.contains("100%"));
        verify(ajaxSpiderService).stopAjaxSpiderJob();
    }

    @Test
    void failedAjaxStopRemainsPendingUntilRetrySucceedsWithoutConsumingStartupAttempts() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJobQueueService cancellingService = newAjaxCancellationService(store, 0, "cancel-worker");
        when(ajaxSpiderService.startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("ajax-spider:cancel"));
        doThrow(new ZapApiException("Internal Error", null)).doNothing()
                .when(ajaxSpiderService).stopAjaxSpiderJob();
        try {
            String jobId = extractJobId(cancellingService.queueAjaxSpiderScan("http://example.com/spa", null));

            String response = cancellingService.cancelScanJob(jobId);

            ScanJob pending = store.load(jobId).orElseThrow();
            assertEquals(ScanJobStatus.RUNNING, pending.getStatus());
            assertEquals("ajax-spider:cancel", pending.getZapScanId());
            assertTrue(pending.isCancellationPending());
            assertEquals(1, pending.getCancelAttemptCount());
            assertEquals(1, pending.getAttempts());
            assertTrue(response.toLowerCase().contains("cancellation pending"));
            assertTrue(pending.getLastError().contains("Internal Error"));

            cancellingService.processQueueOnceForTesting();

            ScanJob cancelled = store.load(jobId).orElseThrow();
            assertEquals(ScanJobStatus.CANCELLED, cancelled.getStatus());
            assertFalse(cancelled.isCancellationPending());
            assertEquals(1, cancelled.getAttempts());
            verify(ajaxSpiderService, times(2)).stopAjaxSpiderJob();
            verify(ajaxSpiderService, times(1)).startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class));
        } finally {
            cancellingService.shutdownExecutor();
        }
    }

    @Test
    void lateAjaxReceiptIsAdoptedThenExplicitCancellationRetriesBeforeNextCrawl() throws Exception {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        EngineAjaxSpiderExecution engine = mock(EngineAjaxSpiderExecution.class);
        doCallRealMethod().when(engine).startAjaxSpider(any(), any(NativeScanLaunch.class));
        AjaxSpiderService ajax = new AjaxSpiderService(engine, urlValidationService);
        ajax.setScanJobStore(store);
        CountDownLatch startEntered = new CountDownLatch(1);
        CountDownLatch releaseLateStart = new CountDownLatch(1);
        AtomicReference<String> currentCrawl = new AtomicReference<>();
        AtomicReference<String> lastStoppedCrawl = new AtomicReference<>();
        AtomicInteger startCalls = new AtomicInteger();
        AtomicInteger stopCalls = new AtomicInteger();

        when(engine.startAjaxSpider(any())).thenAnswer(invocation -> {
            String scanId = startCalls.incrementAndGet() == 1 ? "ajax-spider:late" : "ajax-spider:newer";
            if (!currentCrawl.compareAndSet(null, scanId)) {
                throw new EngineBusyException("Previous AJAX crawl is still running", null);
            }
            if ("ajax-spider:late".equals(scanId)) {
                startEntered.countDown();
                assertTrue(releaseLateStart.await(5, TimeUnit.SECONDS));
            }
            return scanId;
        });
        doAnswer(invocation -> {
            if (stopCalls.incrementAndGet() == 1) {
                throw new ZapApiException("ZAP rejected cancellation while initializing", null);
            }
            lastStoppedCrawl.set(currentCrawl.getAndSet(null));
            return null;
        }).when(engine).stopAjaxSpider();
        when(engine.readAjaxSpiderStatus()).thenAnswer(invocation ->
                new EngineAjaxSpiderExecution.AjaxSpiderStatus(
                        currentCrawl.get() == null ? "stopped" : "running", "0", currentCrawl.get() != null));

        // One startup attempt prevents a fresh launch retry from hiding lost crawl ownership.
        ScanJobQueueService queue = launches.guarded(new ScanJobQueueService(activeScanService, spiderScanService, ajax,
                urlValidationService, scanLimitProperties,
                new ScanJobQueueService.RetryPolicy(1, 0, 0, 1),
                new ScanJobQueueService.RetryPolicy(1, 0, 0, 1), true, store));
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<String> submission = caller.submit(() -> queue.queueAjaxSpiderScan("http://example.com/late", null));
            assertTrue(startEntered.await(3, TimeUnit.SECONDS));
            ScanJob starting = store.list().getFirst();
            assertEquals(ScanJobStatus.STARTING, starting.getStatus());
            assertNull(starting.getZapScanId());

            releaseLateStart.countDown();
            String jobId = extractJobId(submission.get(5, TimeUnit.SECONDS));
            assertEquals(starting.getId(), jobId);
            assertEquals(0, stopCalls.get(), "A trustworthy late receipt is adopted, not automatically stopped");
            assertEquals("ajax-spider:late", currentCrawl.get());
            queue.cancelScanJob(jobId);
            assertEquals(1, stopCalls.get());

            ScanJob pending = store.load(jobId).orElseThrow();
            assertFalse(pending.getStatus().isTerminal(),
                    "A late AJAX crawl whose cancellation failed must remain tracked; actual status: " + pending.getStatus());
            assertEquals("ajax-spider:late", pending.getZapScanId());
            assertTrue(pending.isCancellationPending(), "The failed stop must be retried");
            Instant probeAt = Instant.now();
            ScanJob candidate = new ScanJob("blocked-after-late-receipt", ScanJobType.AJAX_SPIDER,
                    Map.of("targetUrl", "http://example.com/probe"), probeAt, 1);
            candidate.claim("probe-worker", probeAt, probeAt.plusSeconds(60));
            store.upsertAll(List.of(candidate));
            try {
                EngineBusyException blocked = assertThrows(EngineBusyException.class, () -> ajax.startAjaxSpiderJobTracked(
                        "http://example.com/probe", candidate.getId(), ScanJobClaimToken.from(candidate), mock(NativeScanLaunch.class)));
                assertThat(blocked).hasMessageContaining("active job or pending cancellation");
            } finally {
                candidate.markCancelled();
                store.upsertAll(List.of(candidate));
            }
            assertEquals(1, startCalls.get(), "Pending cancellation must reserve AJAX ownership before contacting ZAP");

            // Submitting another job dispatches the next cancellation retry before its launch.
            String newerId = extractJobId(queue.queueAjaxSpiderScan("http://example.com/newer", null));
            assertEquals(ScanJobStatus.CANCELLED, store.load(jobId).orElseThrow().getStatus());
            assertEquals(ScanJobStatus.RUNNING, store.load(newerId).orElseThrow().getStatus());
            assertEquals(2, stopCalls.get());
            assertEquals(2, startCalls.get());
            assertEquals("ajax-spider:late", lastStoppedCrawl.get(), "Cancellation must stop the original crawl");
            assertEquals("ajax-spider:newer", currentCrawl.get());

            queue.processQueueOnceForTesting();
            assertEquals(2, stopCalls.get(), "Cancellation must not issue another global stop after the newer crawl starts");
            assertEquals("ajax-spider:newer", currentCrawl.get());
            assertEquals(ScanJobStatus.RUNNING, store.load(newerId).orElseThrow().getStatus());
        } finally {
            releaseLateStart.countDown();
            queue.shutdownExecutor();
            caller.shutdownNow();
        }
    }

    @Test
    void delayedAjaxReceiptCannotStopNewerCrawlAfterOriginalCancellation() throws Exception {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        EngineAjaxSpiderExecution engine = mock(EngineAjaxSpiderExecution.class);
        doCallRealMethod().when(engine).startAjaxSpider(any(), any(NativeScanLaunch.class));
        CountDownLatch accepted = new CountDownLatch(1);
        CountDownLatch releaseReturn = new CountDownLatch(1);
        AtomicReference<String> currentCrawl = new AtomicReference<>();
        AtomicInteger starts = new AtomicInteger();
        AtomicInteger stops = new AtomicInteger();
        when(engine.startAjaxSpider(any())).thenAnswer(invocation -> {
            String scanId = starts.incrementAndGet() == 1 ? "ajax-spider:original" : "ajax-spider:newer";
            assertTrue(currentCrawl.compareAndSet(null, scanId));
            return scanId;
        });
        doAnswer(invocation -> {
            stops.incrementAndGet();
            currentCrawl.set(null);
            return null;
        }).when(engine).stopAjaxSpider();
        when(engine.readAjaxSpiderStatus()).thenAnswer(invocation ->
                new EngineAjaxSpiderExecution.AjaxSpiderStatus("running", "0", currentCrawl.get() != null));
        AjaxSpiderService ajax = new AjaxSpiderService(engine, urlValidationService) {
            @Override
            public String startAjaxSpiderJobTracked(String url, String jobId, ScanJobClaimToken token, NativeScanLaunch launch) {
                String scanId = super.startAjaxSpiderJobTracked(url, jobId, token, launch);
                if ("ajax-spider:original".equals(scanId)) {
                    accepted.countDown();
                    assertTrue(assertDoesNotThrow(() -> releaseReturn.await(5, TimeUnit.SECONDS)));
                }
                return scanId;
            }
        };
        ajax.setScanJobStore(store);
        ScanJobQueueService queue = launches.guarded(new ScanJobQueueService(activeScanService, spiderScanService, ajax,
                urlValidationService, scanLimitProperties,
                new ScanJobQueueService.RetryPolicy(1, 0, 0, 1),
                new ScanJobQueueService.RetryPolicy(1, 0, 0, 1), true, store));
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<String> submission = caller.submit(() -> queue.queueAjaxSpiderScan("http://example.com/original", null));
            assertTrue(accepted.await(3, TimeUnit.SECONDS));
            String originalId = store.list().getFirst().getId();
            assertEquals("ajax-spider:original", store.load(originalId).orElseThrow().getZapScanId());

            queue.cancelScanJob(originalId);
            String newerId = extractJobId(queue.queueAjaxSpiderScan("http://example.com/newer", null));
            assertEquals(ScanJobStatus.CANCELLED, store.load(originalId).orElseThrow().getStatus());
            assertEquals(ScanJobStatus.RUNNING, store.load(newerId).orElseThrow().getStatus());
            assertEquals(1, stops.get());

            releaseReturn.countDown();
            assertEquals(originalId, extractJobId(submission.get(5, TimeUnit.SECONDS)));
            queue.processQueueOnceForTesting();

            assertEquals(1, stops.get(), "A stale start callback must not send a global stop for a terminal job");
            assertEquals("ajax-spider:newer", currentCrawl.get());
            assertEquals(ScanJobStatus.RUNNING, store.load(newerId).orElseThrow().getStatus());
            assertEquals(1, store.load(originalId).orElseThrow().getAttempts());
        } finally {
            releaseReturn.countDown();
            queue.shutdownExecutor();
            caller.shutdownNow();
        }
    }

    @Test
    void ajaxStopReadTimeoutReturnsWithCancellationPendingAndKeepsNewCrawlsBlocked() throws Exception {
        CountDownLatch stopReceived = new CountDownLatch(1);
        CountDownLatch releaseResponse = new CountDownLatch(1);
        AtomicInteger requestCount = new AtomicInteger();
        HttpServer zapServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        zapServer.createContext("/", exchange -> {
            requestCount.incrementAndGet();
            stopReceived.countDown();
            try {
                releaseResponse.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        zapServer.start();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        ScanJobQueueService cancellingService = null;
        try {
            var client = new TimeoutZapClientApi("127.0.0.1", zapServer.getAddress().getPort(), "", 200, 200);
            ajaxSpiderService = new AjaxSpiderService(new ZapEngineAjaxSpiderExecution(client), urlValidationService);
            PostgresScanJobStore store = TestPostgresJobStore.freshStore();
            ajaxSpiderService.setScanJobStore(store);
            ScanJob running = runningAjaxJob("stop-read-timeout", Instant.now());
            ScanJob next = new ScanJob("next-after-timeout", ScanJobType.AJAX_SPIDER,
                    Map.of("targetUrl", "http://example.com/next"), Instant.now(), 3);
            store.upsertAll(List.of(running, next));
            cancellingService = newAjaxCancellationService(store, 60_000, "timeout-worker");
            ScanJobQueueService queue = cancellingService;

            Future<String> cancellation = caller.submit(() -> queue.cancelScanJob(running.getId()));

            assertTrue(stopReceived.await(3, TimeUnit.SECONDS), "The stop request should reach ZAP");
            String response = cancellation.get(3, TimeUnit.SECONDS);
            assertEquals(1L, releaseResponse.getCount(), "Cancellation must return while ZAP still withholds its response");
            ScanJob pending = store.load(running.getId()).orElseThrow();
            assertEquals(ScanJobStatus.RUNNING, pending.getStatus());
            assertTrue(pending.isCancellationPending());
            assertEquals(1, pending.getCancelAttemptCount());
            assertEquals(1, pending.getAttempts());
            assertTrue(response.toLowerCase().contains("cancellation pending"));

            queue.processQueueOnceForTesting();
            assertEquals(ScanJobStatus.QUEUED, store.load(next.getId()).orElseThrow().getStatus());
            ScanJob candidate = store.load(next.getId()).orElseThrow();
            Instant probeAt = Instant.now();
            candidate.claim("probe-worker", probeAt, probeAt.plusSeconds(60));
            store.upsertAll(List.of(candidate));
            try {
                EngineBusyException blocked = assertThrows(EngineBusyException.class,
                        () -> ajaxSpiderService.startAjaxSpiderJobTracked("http://example.com/next", candidate.getId(),
                                ScanJobClaimToken.from(candidate), mock(NativeScanLaunch.class)));
                assertThat(blocked).hasMessageContaining("active job or pending cancellation");
            } finally {
                candidate.clearClaim();
                store.upsertAll(List.of(candidate));
            }
            assertEquals(1, requestCount.get(), "A timed-out stop must not release capacity or trigger immediate retries");
        } finally {
            releaseResponse.countDown();
            zapServer.stop(0);
            caller.shutdownNow();
            if (cancellingService != null) {
                cancellingService.shutdownExecutor();
            }
        }
    }

    @Test
    void ajaxCancellationUsesBackoffAndRepeatedRequestsPreserveOriginalDeadline() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJobQueueService cancellingService = newAjaxCancellationService(store, 10_000, "cancel-worker");
        when(ajaxSpiderService.startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("ajax-spider:backoff"));
        doThrow(new ZapApiException("Stop request failed", null)).when(ajaxSpiderService).stopAjaxSpiderJob();
        try {
            String jobId = extractJobId(cancellingService.queueAjaxSpiderScan("http://example.com/spa", null));
            Instant beforeCancel = Instant.now();
            cancellingService.cancelScanJob(jobId);
            ScanJob pending = store.load(jobId).orElseThrow();
            Instant requestedAt = pending.getCancelRequestedAt();
            Instant deadline = pending.getCancelDeadlineAt();
            Instant retryAt = pending.getCancelNextAttemptAt();
            assertFalse(retryAt.isBefore(beforeCancel.plusSeconds(10)));

            cancellingService.processQueueOnceForTesting();
            cancellingService.cancelScanJob(jobId);

            ScanJob unchanged = store.load(jobId).orElseThrow();
            assertEquals(requestedAt, unchanged.getCancelRequestedAt());
            assertEquals(deadline, unchanged.getCancelDeadlineAt());
            assertEquals(retryAt, unchanged.getCancelNextAttemptAt());
            assertEquals(1, unchanged.getCancelAttemptCount());
            assertEquals(1, unchanged.getAttempts());
            verify(ajaxSpiderService, times(1)).stopAjaxSpiderJob();
            verify(ajaxSpiderService, never()).isAjaxSpiderRunning();
        } finally {
            cancellingService.shutdownExecutor();
        }
    }

    @Test
    void restoredWorkerHoldsLegacyAjaxCancellationWithoutResettingItsDeadline() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        ScanJob pending = runningAjaxJob("cancel-restored", now.minusSeconds(90));
        pending.requestCancellation(now.minusSeconds(30), now.plusSeconds(60));
        pending.scheduleCancellationRetry(now.minusSeconds(1), "Stop request failed");
        pending.claim("former-worker", now.minusSeconds(30), now.minusSeconds(1));
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        store.upsertAll(List.of(pending));
        ScanJobQueueService restored = launches.guarded(new ScanJobQueueService(activeScanService, spiderScanService,
                ajaxSpiderService, urlValidationService, scanLimitProperties, 3, false, store,
                new TestQueueLeadershipCoordinator("restored-worker", new SharedLeadershipState("restored-worker"))));
        try {
            ScanJob restoredPending = restored.getJobForTesting(pending.getId());
            assertTrue(restoredPending.isCancellationPending());
            assertEquals(now.minusSeconds(30), restoredPending.getCancelRequestedAt());
            assertEquals(now.plusSeconds(60), restoredPending.getCancelDeadlineAt());
            assertEquals(1, restoredPending.getCancelAttemptCount());

            restored.processQueueOnceForTesting();

            ScanJob cancelled = store.load(pending.getId()).orElseThrow();
            assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, cancelled.getStatus());
            assertEquals(now.plusSeconds(60), cancelled.getCancelDeadlineAt());
            assertEquals(1, cancelled.getAttempts());
            verify(ajaxSpiderService, never()).stopAjaxSpiderJob();
            verify(ajaxSpiderService, never()).startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class));
        } finally {
            restored.shutdownExecutor();
        }
    }

    @Test
    void expiredAjaxCancellationRetainsCapacityWithoutLateStopsAndExplicitRequestOpensNewWindow() {
        Instant now = Instant.now();
        ScanJob pending = runningAjaxJob("cancel-expired", now.minusSeconds(120));
        pending.requestCancellation(now.minusSeconds(90), now.minusSeconds(1));
        ScanJob next = new ScanJob("next-after-expired", ScanJobType.AJAX_SPIDER,
                Map.of("targetUrl", "http://example.com/next"), now, 3);
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        store.upsertAll(List.of(pending, next));
        when(ajaxSpiderService.isAjaxSpiderRunning()).thenReturn(true);
        ScanJobQueueService cancellingService = newAjaxCancellationService(store, 60_000, "cancel-worker");
        try {
            cancellingService.processQueueOnceForTesting();
            cancellingService.processQueueOnceForTesting();

            ScanJob unconfirmed = store.load(pending.getId()).orElseThrow();
            assertEquals(ScanJobStatus.RUNNING, unconfirmed.getStatus());
            assertTrue(unconfirmed.isCancellationRequested());
            assertFalse(unconfirmed.isCancellationPending());
            assertTrue(unconfirmed.getLastError().contains("Unable to confirm cancellation"));
            assertEquals(1, unconfirmed.getAttempts());
            assertEquals(ScanJobStatus.QUEUED, store.load(next.getId()).orElseThrow().getStatus());
            verify(ajaxSpiderService, never()).stopAjaxSpiderJob();
            verify(ajaxSpiderService, never()).startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class));

            doThrow(new ZapApiException("Stop request failed again", null))
                    .when(ajaxSpiderService).stopAjaxSpiderJob();
            cancellingService.cancelScanJob(pending.getId());

            ScanJob retried = store.load(pending.getId()).orElseThrow();
            assertTrue(retried.isCancellationPending());
            assertTrue(retried.getCancelRequestedAt().isAfter(now.minusSeconds(90)));
            assertTrue(retried.getCancelDeadlineAt().isAfter(now));
            assertEquals(1, retried.getCancelAttemptCount());
            assertEquals(1, retried.getAttempts());
            assertEquals(ScanJobStatus.QUEUED, store.load(next.getId()).orElseThrow().getStatus());
            verify(ajaxSpiderService, times(1)).stopAjaxSpiderJob();
        } finally {
            cancellingService.shutdownExecutor();
        }
    }

    @Test
    void statusResultDispatchedBeforeCancellationCannotCompletePendingAjaxJob() throws Exception {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJobQueueService cancellingService = newAjaxCancellationService(store, 60_000, "cancel-worker");
        when(ajaxSpiderService.startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("ajax-spider:stale-status"));
        CountDownLatch pollEntered = new CountDownLatch(1);
        CountDownLatch releasePoll = new CountDownLatch(1);
        when(ajaxSpiderService.isAjaxSpiderRunning()).thenAnswer(invocation -> {
            pollEntered.countDown();
            assertTrue(releasePoll.await(5, TimeUnit.SECONDS));
            return false;
        });
        doThrow(new ZapApiException("Internal Error", null)).when(ajaxSpiderService).stopAjaxSpiderJob();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            String jobId = extractJobId(cancellingService.queueAjaxSpiderScan("http://example.com/spa", null));
            Future<?> poll = executor.submit(cancellingService::processQueueOnceForTesting);
            assertTrue(pollEntered.await(5, TimeUnit.SECONDS));

            cancellingService.cancelScanJob(jobId);
            releasePoll.countDown();
            poll.get(5, TimeUnit.SECONDS);

            ScanJob pending = store.load(jobId).orElseThrow();
            assertEquals(ScanJobStatus.RUNNING, pending.getStatus());
            assertTrue(pending.isCancellationPending());
            assertEquals(1, pending.getAttempts());
            assertTrue(pending.getLastError().contains("Internal Error"));
            verify(ajaxSpiderService, times(1)).stopAjaxSpiderJob();
        } finally {
            releasePoll.countDown();
            executor.shutdownNow();
            cancellingService.shutdownExecutor();
        }
    }

    @Test
    void cancellationDuringClaimedAjaxStartupSurvivesDelayedStartResult() throws Exception {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJobQueueService cancellingService = newAjaxCancellationService(store, 0, "cancel-worker");
        CountDownLatch startEntered = new CountDownLatch(1);
        CountDownLatch releaseStart = new CountDownLatch(1);
        when(ajaxSpiderService.startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(invocation -> {
            launch(invocation).beforeDispatch();
            startEntered.countDown();
            assertTrue(releaseStart.await(5, TimeUnit.SECONDS));
            launch(invocation).accepted("ajax-spider:delayed-start");
            return "ajax-spider:delayed-start";
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> start = executor.submit(() ->
                    cancellingService.queueAjaxSpiderScan("http://example.com/spa", null));
            assertTrue(startEntered.await(5, TimeUnit.SECONDS));
            ScanJob starting = store.list().getFirst();
            String jobId = starting.getId();
            assertEquals(ScanJobStatus.STARTING, starting.getStatus());
            assertTrue(starting.hasLiveClaim(Instant.now()));

            cancellingService.cancelScanJob(jobId);

            ScanJob pendingStart = store.load(jobId).orElseThrow();
            Instant requestedAt = pendingStart.getCancelRequestedAt();
            assertTrue(pendingStart.isCancellationPending());
            assertEquals(ScanJobStatus.STARTING, pendingStart.getStatus());
            assertEquals(1, pendingStart.getAttempts());
            verify(ajaxSpiderService, never()).stopAjaxSpiderJob();

            releaseStart.countDown();
            start.get(5, TimeUnit.SECONDS);

            ScanJob running = store.load(jobId).orElseThrow();
            assertEquals(ScanJobStatus.RUNNING, running.getStatus());
            assertEquals("ajax-spider:delayed-start", running.getZapScanId());
            assertTrue(running.isCancellationPending());
            assertEquals(requestedAt, running.getCancelRequestedAt());
            assertEquals(1, running.getAttempts());

            cancellingService.processQueueOnceForTesting();

            assertEquals(ScanJobStatus.CANCELLED, store.load(jobId).orElseThrow().getStatus());
            verify(ajaxSpiderService, times(1)).stopAjaxSpiderJob();
            verify(ajaxSpiderService, times(1)).startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class));
        } finally {
            releaseStart.countDown();
            executor.shutdownNow();
            cancellingService.shutdownExecutor();
        }
    }

    @Test
    void newerAjaxJobStartsOnlyAfterPendingStopIsAccepted() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJobQueueService cancellingService = newAjaxCancellationService(store, 0, "cancel-worker");
        when(ajaxSpiderService.startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("ajax-spider:first", "ajax-spider:next"));
        doThrow(new ZapApiException("First stop failed", null))
                .doThrow(new ZapApiException("Second stop failed", null)).doNothing()
                .when(ajaxSpiderService).stopAjaxSpiderJob();
        try {
            String firstId = extractJobId(cancellingService.queueAjaxSpiderScan("http://example.com/first", null));
            cancellingService.cancelScanJob(firstId);
            String nextId = extractJobId(cancellingService.queueAjaxSpiderScan("http://example.com/next", null));

            assertEquals(ScanJobStatus.RUNNING, store.load(firstId).orElseThrow().getStatus());
            assertTrue(store.load(firstId).orElseThrow().isCancellationPending());
            assertEquals(ScanJobStatus.QUEUED, store.load(nextId).orElseThrow().getStatus());
            verify(ajaxSpiderService, times(1)).startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class));

            cancellingService.processQueueOnceForTesting();

            assertEquals(ScanJobStatus.CANCELLED, store.load(firstId).orElseThrow().getStatus());
            assertEquals(ScanJobStatus.RUNNING, store.load(nextId).orElseThrow().getStatus());
            var ordered = inOrder(ajaxSpiderService);
            ordered.verify(ajaxSpiderService).startAjaxSpiderJobTracked(eq("http://example.com/first"), anyString(), any(), any(NativeScanLaunch.class));
            ordered.verify(ajaxSpiderService, times(3)).stopAjaxSpiderJob();
            ordered.verify(ajaxSpiderService).startAjaxSpiderJobTracked(eq("http://example.com/next"), anyString(), any(), any(NativeScanLaunch.class));
        } finally {
            cancellingService.shutdownExecutor();
        }
    }

    @Test
    void ambiguousAjaxStartupCancellationDoesNotStopAnUnidentifiedCrawl() {
        Instant now = Instant.now();
        ScanJob pending = new ScanJob("ambiguous-start", ScanJobType.AJAX_SPIDER,
                Map.of("targetUrl", "http://example.com/spa"), now, 3);
        pending.requestCancellation(now, now.plusSeconds(30));
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        store.upsertAll(List.of(pending));
        ScanJobQueueService cancellingService = newAjaxCancellationService(store, 0, "cancel-worker");
        try {
            cancellingService.processQueueOnceForTesting();
            assertEquals(ScanJobStatus.QUEUED, store.load(pending.getId()).orElseThrow().getStatus());
            assertTrue(store.load(pending.getId()).orElseThrow().isCancellationPending());
            verify(ajaxSpiderService, never()).stopAjaxSpiderJob();
        } finally {
            cancellingService.shutdownExecutor();
        }
    }

    @Test
    void conflictingAjaxOwnersPreventGlobalCancellation() {
        Instant now = Instant.now();
        ScanJob pending = runningAjaxJob("pending-owner", now);
        pending.requestCancellation(now, now.plusSeconds(30));
        ScanJob other = runningAjaxJob("conflicting-owner", now);
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        store.upsertAll(List.of(pending, other));
        when(ajaxSpiderService.isAjaxSpiderRunning()).thenReturn(true);
        ScanJobQueueService cancellingService = newAjaxCancellationService(store, 0, "cancel-worker");
        try {
            cancellingService.processQueueOnceForTesting();
            assertTrue(store.load(pending.getId()).orElseThrow().isCancellationPending());
            assertEquals(ScanJobStatus.RUNNING, store.load(other.getId()).orElseThrow().getStatus());
            verify(ajaxSpiderService, never()).stopAjaxSpiderJob();
        } finally {
            cancellingService.shutdownExecutor();
        }
    }

    private ScanJobQueueService newAjaxCancellationService(PostgresScanJobStore store, long retryDelayMs, String workerId) {
        return launches.guardedWithCurrentOwnedFixtures(new ScanJobQueueService(activeScanService, spiderScanService, ajaxSpiderService,
                urlValidationService, scanLimitProperties,
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1),
                new ScanJobQueueService.RetryPolicy(3, retryDelayMs, retryDelayMs, 1),
                false, store, new TestQueueLeadershipCoordinator(workerId, new SharedLeadershipState(workerId))));
    }

    private ScanJob runningAjaxJob(String jobId, Instant createdAt) {
        ScanJob job = new ScanJob(jobId, ScanJobType.AJAX_SPIDER,
                Map.of("targetUrl", "http://example.com/spa"), createdAt, 3);
        job.incrementAttempts();
        job.markRunning("ajax-spider:" + jobId);
        return job;
    }

    @Test
    void recoveredCancellationRetainsCapacityAndDoesNotStopAnUnverifiedId() {
        Instant now = Instant.now();
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob running = new ScanJob("job-7", ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "http://example.com/source"), now.minusSeconds(90), 1);
        running.beginLaunch(new ScanJob.LaunchAttempt("attempt-7", "previous-controller", running.getCreatedAt(), 0));
        running.markRunning("7");
        Instant expiredAt = now.minusSeconds(1);
        running.requestCancellation(expiredAt.minusSeconds(30), expiredAt);
        store.upsertAll(List.of(running));
        ScanJobQueueService queue = launches.guarded(new ScanJobQueueService(activeScanService, spiderScanService,
                ajaxSpiderService, clientSpiderService, urlValidationService, scanLimitProperties,
                new ScanJobQueueService.RetryPolicy(3, 10_000, 10_000, 1),
                new ScanJobQueueService.RetryPolicy(3, 10_000, 10_000, 1), false, store,
                new SingleNodeQueueLeadershipCoordinator()));
        ScanJob held = store.load(running.getId()).orElseThrow();
        assertEquals(ScanJobStatus.TRACKING_LOST, held.getStatus());
        assertFalse(held.isCancellationPending());
        assertNull(held.getCancelNextAttemptAt());

        String waitingId = extractJobId(queue.queueActiveScan("http://example.com/waiting", "true", null, null));
        queue.cancelScanJob(running.getId());
        queue.processQueueOnceForTesting();

        ScanJob stillHeld = store.load(running.getId()).orElseThrow();
        assertEquals(ScanJobStatus.TRACKING_LOST, stillHeld.getStatus());
        assertFalse(stillHeld.isCancellationPending());
        assertEquals(held.getCancelRequestedAt(), stillHeld.getCancelRequestedAt());
        assertEquals("7", stillHeld.getZapScanId());
        assertEquals(ScanJobStatus.QUEUED, store.load(waitingId).orElseThrow().getStatus());
        verify(activeScanService, never()).stopActiveScanJob(any());
        verify(activeScanService, never()).startActiveScanJob(any(), any(), any(), any());

        // Authorized operator reconciliation rejects stale version / wrong attempt, then clears the wedged hold.
        assertThrows(IllegalStateException.class, () -> queue.confirmTrackingLostStopped(
                held.getId(), held.getLaunchAttempt().id(), held.getLaunchAttempt().resolutionVersion() + 1,
                "operator", "Checked old scan"));
        String reconciled = queue.confirmTrackingLostStopped(
                held.getId(), held.getLaunchAttempt().id(), held.getLaunchAttempt().resolutionVersion(),
                "operator", "Checked old scan");
        ScanJob cancelled = store.load(running.getId()).orElseThrow();
        assertThat(reconciled).contains("Status: CANCELLED", "Confirmed stopped by: operator",
                "Completed: " + cancelled.getCompletedAt() + "\n");
        assertEquals(ScanJobStatus.CANCELLED, cancelled.getStatus());
        assertEquals(1L, cancelled.getLaunchAttempt().resolutionVersion());
        verify(activeScanService, never()).stopActiveScanJob(any());
    }

    @Test
    void getScanJobStatusOpportunisticallyAutoSettlesHeldJobOnVerifiedTerminalObservation() {
        UUID instanceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        Instant now = Instant.now();
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob held = new ScanJob("held-auto-settle", ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "http://example.com/auto"), now.minusSeconds(60), 1);
        held.beginLaunch(new ScanJob.LaunchAttempt("attempt-auto", "departed-controller", now.minusSeconds(59), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instanceId, sessionId, runId)));
        held.markRunning("12");
        held.markLaunchUnknown("Launch owner is no longer live");
        store.upsertAll(List.of(held));

        ScanJobQueueService queue = launches.guarded(new ScanJobQueueService(activeScanService, spiderScanService,
                ajaxSpiderService, clientSpiderService, urlValidationService, scanLimitProperties,
                new ScanJobQueueService.RetryPolicy(3, 10_000, 10_000, 1),
                new ScanJobQueueService.RetryPolicy(3, 10_000, 10_000, 1), false, store,
                new SingleNodeQueueLeadershipCoordinator()));

        // Fresh RUNNING observation projects RUNNING without settling or exposing reconcile parameters.
        TestPostgresJobStore.saveObservation(held, EngineState.RUNNING, 55);
        String runningDetail = queue.getScanJobStatus(held.getId());
        assertThat(runningDetail)
                .contains("Status: RUNNING", "Queue Control State: START_OUTCOME_UNKNOWN", "Progress: 55%")
                .doesNotContain("Launch Attempt ID:", "Reconciliation Version:");
        assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, store.load(held.getId()).orElseThrow().getStatus());

        // Verified terminal FINISHED observation auto-settles on status read and rejects subsequent reconcile.
        assertEquals(1, new JdbcTemplate(TestPostgresJobStore.dataSource()).update("""
                UPDATE scan_engine_observations SET engine_state = 'FINISHED', progress_percent = 100,
                    observed_seq = 2, source_observed_at = CURRENT_TIMESTAMP WHERE observation_run_id = ?
                """, runId.toString()));
        assertThrows(IllegalStateException.class, () -> queue.confirmTrackingLostStopped(
                held.getId(), "attempt-auto", 0L, "operator", "Should reject already-finished"));

        String settledDetail = queue.getScanJobStatus(held.getId());
        ScanJob settled = store.load(held.getId()).orElseThrow();
        assertThat(settledDetail)
                .contains("Status: SUCCEEDED\nOutcome: CONFIRMED_COMPLETE", "Progress: 100%",
                        "Engine Observation State: FINISHED", "Completed: " + settled.getCompletedAt() + "\n")
                .doesNotContain("Queue Control State: START_OUTCOME_UNKNOWN", "Controller Restrictions:");
        assertEquals(ScanJobStatus.SUCCEEDED, settled.getStatus());
        assertEquals(1L, settled.getLaunchAttempt().resolutionVersion());
    }

    @Test
    void busyEngineWaitsWithoutConsumingAttemptsAndThenStarts() {
        ScanJobQueueService waitingService = newServiceWithPolicies(
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1),
                new ScanJobQueueService.RetryPolicy(2, 0, 0, 1));
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class)))
                .thenThrow(new EngineBusyException("Engine is busy", null))
                .thenAnswer(startReplies("active-after-wait"));
        try {
            String response = waitingService.queueActiveScan("http://example.com", "true", null, null);
            String jobId = extractJobId(response);
            ScanJob waiting = waitingService.getJobForTesting(jobId);
            assertTrue(response.contains("QUEUED (waiting for engine)"));
            assertEquals(0, waiting.getAttempts());
            assertEquals(1, waiting.getBusyWaitCount());
            assertNull(waiting.getClaimOwnerId());

            waitingService.processQueueOnceForTesting();

            ScanJob running = waitingService.getJobForTesting(jobId);
            assertEquals(ScanJobStatus.RUNNING, running.getStatus());
            assertEquals(1, running.getAttempts());
            assertNull(running.getBusyWaitStartedAt());
        } finally {
            waitingService.shutdownExecutor();
        }
    }

    @Test
    void waitingJobCanBeCancelledBeforeEngineStarts() {
        var service = defaultQueue();
        when(ajaxSpiderService.startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class)))
                .thenThrow(new EngineBusyException("Engine is busy", null));
        String jobId = extractJobId(service.queueAjaxSpiderScan("http://example.com", null));

        service.cancelScanJob(jobId);
        service.processQueueOnceForTesting();

        assertEquals(ScanJobStatus.CANCELLED, service.getJobForTesting(jobId).getStatus());
        assertEquals(0, service.getJobForTesting(jobId).getAttempts());
        verify(ajaxSpiderService, times(1)).startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class));
        verify(ajaxSpiderService, never()).stopAjaxSpiderJob();
    }

    @Test
    void restoredBusyWaitExpiresDespiteFullCapacityAndLaterBackoff() {
        Instant now = Instant.now();
        ScanJob waiting = new ScanJob("busy-expired", ScanJobType.AJAX_SPIDER,
                Map.of("targetUrl", "http://example.com"), now.minusSeconds(300), 2);
        waiting.markWaitingForEngine(now.minusSeconds(181), now.plusSeconds(600), "Engine is busy");
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        store.upsertAll(List.of(waiting));
        when(scanLimitProperties.getMaxConcurrentSpiderScans()).thenReturn(0);
        ScanJobQueueService restored = launches.guarded(new ScanJobQueueService(activeScanService, spiderScanService,
                ajaxSpiderService, urlValidationService, scanLimitProperties, 2, false, store));
        try {
            restored.processQueueOnceForTesting();
            ScanJob expired = store.load("busy-expired").orElseThrow();
            assertEquals(ScanJobStatus.FAILED, expired.getStatus());
            assertEquals(0, expired.getAttempts());
            assertTrue(expired.getLastError().contains("Engine busy wait timed out after 180000 ms"));
            verify(ajaxSpiderService, never()).startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class));
        } finally {
            restored.shutdownExecutor();
        }
    }

    @Test
    void busyWaitDeadlineDoesNotExpireAnotherWorkersLiveStartClaim() {
        Instant now = Instant.now();
        ScanJob waiting = new ScanJob("busy-in-flight", ScanJobType.AJAX_SPIDER,
                Map.of("targetUrl", "http://example.com"), now.minusSeconds(300), 2);
        waiting.markWaitingForEngine(now.minusSeconds(181), now.minusSeconds(1), "Engine is busy");
        waiting.claim("another-worker", now, now.plusSeconds(60));
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        store.upsertAll(List.of(waiting));
        ScanJobQueueService restored = launches.guarded(new ScanJobQueueService(activeScanService, spiderScanService,
                ajaxSpiderService, urlValidationService, scanLimitProperties, 2, false, store));
        try {
            restored.processQueueOnceForTesting();
            assertEquals(ScanJobStatus.QUEUED, store.load("busy-in-flight").orElseThrow().getStatus());
            assertEquals("another-worker", store.load("busy-in-flight").orElseThrow().getClaimOwnerId());
            verify(ajaxSpiderService, never()).startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class));
        } finally {
            restored.shutdownExecutor();
        }
    }

    @Test
    void configuredZeroEngineBusyWaitFailsImmediatelyWithoutConsumingAttempts() {
        when(ajaxSpiderService.startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class)))
                .thenThrow(new EngineBusyException("Engine is busy", null));
        PostgresScanJobStore configuredStore = TestPostgresJobStore.freshStore();
        new ApplicationContextRunner()
                .withBean(ActiveScanService.class, () -> activeScanService)
                .withBean(SpiderScanService.class, () -> spiderScanService)
                .withBean(AjaxSpiderService.class, () -> ajaxSpiderService)
                .withBean(UrlValidationService.class, () -> urlValidationService)
                .withBean(ScanLimitProperties.class, () -> scanLimitProperties)
                .withBean(ScanJobStore.class, () -> configuredStore)
                .withBean(EngineScanExecution.class, () -> mock(EngineScanExecution.class))
                .withBean(ScanJobLaunchSafety.class, () -> launches.safetyForStore(configuredStore))
                .withUserConfiguration(ScanJobQueueService.class)
                .withPropertyValues("zap.scan.queue.engine-busy-max-wait-ms=0")
                .run(context -> {
                    ScanJobQueueService configured = context.getBean(ScanJobQueueService.class);
                    String jobId = extractJobId(configured.queueAjaxSpiderScan("http://example.com", null));
                    ScanJob job = configured.getJobForTesting(jobId);
                    assertEquals(ScanJobStatus.FAILED, job.getStatus());
                    assertEquals(0, job.getAttempts());
                    assertTrue(job.getLastError().contains("timed out after 0 ms"));
                });
    }

    @ParameterizedTest
    @MethodSource("cancellationWindowSettings")
    void configuredCancellationWindowAppliesToAjaxAndCompanionReceipts(long expectedWaitMs, String[] properties) {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob source = new ScanJob("configured-active", ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "http://example.com/source"), Instant.now(), 3);
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        source.markRunning("7");
        source.restoreLaunchAttempt(new ScanJob.LaunchAttempt("configuration-active", "configuration-controller", Instant.now(), 0)
                .withAcceptanceOrigin(origin));
        ScanJob ajax = runningAjaxJob("configured-ajax", Instant.now());
        ajax.restoreLaunchAttempt(new ScanJob.LaunchAttempt("configuration-ajax", "configuration-controller", Instant.now(), 0));
        store.upsertAll(List.of(source, ajax));
        TestPostgresJobStore.saveObservation(source, EngineState.RUNNING, 35);
        doThrow(new ZapApiException("Stop failed", null)).when(ajaxSpiderService).stopAjaxSpiderJob();
        when(ajaxSpiderService.isAjaxSpiderRunning()).thenReturn(true);
        new ApplicationContextRunner()
                .withBean(ActiveScanService.class, () -> activeScanService)
                .withBean(SpiderScanService.class, () -> spiderScanService)
                .withBean(AjaxSpiderService.class, () -> ajaxSpiderService)
                .withBean(UrlValidationService.class, () -> urlValidationService)
                .withBean(ScanLimitProperties.class, () -> scanLimitProperties)
                .withBean(ScanJobStore.class, () -> store)
                .withBean(EngineScanExecution.class, () -> mock(EngineScanExecution.class))
                .withBean(ScanJobLaunchSafety.class, ScanJobQueueServiceTest::mockSafetyForConfigurationTests)
                .withUserConfiguration(ScanJobQueueService.class)
                .withInitializer(context -> {
                    try {
                        new YamlPropertySourceLoader()
                                .load("application", new ClassPathResource("application.yml"))
                                .forEach(propertySource -> context.getEnvironment().getPropertySources().addLast(propertySource));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                })
                .withPropertyValues(properties)
                .withPropertyValues(
                        "zap.scan.queue.virtual-threads.enabled=false",
                        "zap.scan.queue.retry.active.initial-backoff-ms=60000",
                        "zap.scan.queue.retry.active.max-backoff-ms=60000",
                        "zap.scan.queue.retry.spider.initial-backoff-ms=60000",
                        "zap.scan.queue.retry.spider.max-backoff-ms=60000")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ScanJobQueueService configured = context.getBean(ScanJobQueueService.class);
                    configured.cancelScanJob(source.getId());
                    configured.cancelScanJob(ajax.getId());

                    ScanJob cancelledActive = store.load(source.getId()).orElseThrow();
                    ScanJob cancelledAjax = store.load(ajax.getId()).orElseThrow();
                    assertEquals(Duration.ofMillis(expectedWaitMs), Duration.between(cancelledActive.getCancelRequestedAt(), cancelledActive.getCancelDeadlineAt()));
                    assertEquals(Duration.ofMillis(expectedWaitMs), Duration.between(cancelledAjax.getCancelRequestedAt(), cancelledAjax.getCancelDeadlineAt()));
                    // The mocked companion boundary leaves the request awaiting its first reservation.
                    assertTrue(cancelledActive.isCancellationPending());
                    assertEquals(cancelledActive.getCancelRequestedAt(), cancelledActive.getCancelNextAttemptAt());
                    assertEquals(cancelledAjax.getCancelDeadlineAt(), cancelledAjax.getCancelNextAttemptAt());
                    cancelledActive.recordCancellationFailure("Previous cancellation window ended");
                    cancelledAjax.recordCancellationFailure("Previous cancellation window ended");
                    store.upsertAll(List.of(cancelledActive, cancelledAjax));

                    configured.cancelScanJob(cancelledActive.getId());
                    configured.cancelScanJob(ajax.getId());

                    ScanJob retried = store.load(cancelledActive.getId()).orElseThrow();
                    ScanJob retriedAjax = store.load(ajax.getId()).orElseThrow();
                    assertTrue(retried.isCancellationPending());
                    assertTrue(retriedAjax.isCancellationPending());
                    assertEquals(Duration.ofMillis(expectedWaitMs), Duration.between(retried.getCancelRequestedAt(), retried.getCancelDeadlineAt()));
                    assertEquals(Duration.ofMillis(expectedWaitMs), Duration.between(retriedAjax.getCancelRequestedAt(), retriedAjax.getCancelDeadlineAt()));
                    assertEquals(retried.getCancelRequestedAt(), retried.getCancelNextAttemptAt());
                    verify(activeScanService, never()).stopActiveScanJob(any());
                    verify(activeScanService, never()).stopActiveScanJob(any(), any());
                    verify(ajaxSpiderService, times(2)).stopAjaxSpiderJob();
                });
    }

    private static ScanJobLaunchSafety mockSafetyForConfigurationTests() {
        // These contexts isolate legacy configuration aliases and retry-window wiring.
        // Real receipt persistence/native-boundary behavior is exercised by guarded integration tests.
        ScanJobLaunchSafety safety = mock(ScanJobLaunchSafety.class);
        doAnswer(invocation -> {
            invocation.getArgument(1, Runnable.class).run();
            return null;
        }).when(safety).executeOwnedStop(any(), any());
        return safety;
    }

    private static Stream<Arguments> cancellationWindowSettings() {
        return Stream.of(
                Arguments.of(30_000, new String[]{}),
                Arguments.of(7000, new String[]{"zap.scan.queue.cancel-max-wait-ms=7000"}),
                Arguments.of(7000, new String[]{"zap.scan.queue.ajax-cancel-max-wait-ms=7000"}),
                Arguments.of(7000, new String[]{"ZAP_SCAN_QUEUE_CANCEL_MAX_WAIT_MS=7000"}),
                Arguments.of(7000, new String[]{"ZAP_SCAN_QUEUE_AJAX_CANCEL_MAX_WAIT_MS=7000"}),
                Arguments.of(7000, new String[]{
                        "ZAP_SCAN_QUEUE_CANCEL_MAX_WAIT_MS=7000", "ZAP_SCAN_QUEUE_AJAX_CANCEL_MAX_WAIT_MS=17000",
                        "zap.scan.queue.ajax-cancel-max-wait-ms=27000"}),
                Arguments.of(7000, new String[]{
                        "zap.scan.queue.cancel-max-wait-ms=7000", "ZAP_SCAN_QUEUE_CANCEL_MAX_WAIT_MS=17000",
                        "ZAP_SCAN_QUEUE_AJAX_CANCEL_MAX_WAIT_MS=27000", "zap.scan.queue.ajax-cancel-max-wait-ms=37000"})
        );
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void configuredCancellationWindowMustBePositive(long waitMs) {
        new ApplicationContextRunner()
                .withBean(ActiveScanService.class, () -> activeScanService)
                .withBean(SpiderScanService.class, () -> spiderScanService)
                .withBean(UrlValidationService.class, () -> urlValidationService)
                .withBean(ScanLimitProperties.class, () -> scanLimitProperties)
                .withBean(ScanJobStore.class, TestPostgresJobStore::freshStore)
                .withBean(EngineScanExecution.class, () -> mock(EngineScanExecution.class))
                .withBean(ScanJobLaunchSafety.class, ScanJobQueueServiceTest::mockSafetyForConfigurationTests)
                .withUserConfiguration(ScanJobQueueService.class)
                .withPropertyValues("zap.scan.queue.cancel-max-wait-ms=" + waitMs)
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseMessage("zap.scan.queue.cancel-max-wait-ms must be positive"));
    }

    @Test
    void followerReplicaCanCancelQueuedJob() {
        PostgresScanJobStore sharedJobStore = TestPostgresJobStore.freshStore();
        SharedLeadershipState leadershipState = new SharedLeadershipState("node-a");
        TestQueueLeadershipCoordinator leaderCoordinator = new TestQueueLeadershipCoordinator("node-a", leadershipState);
        TestQueueLeadershipCoordinator followerCoordinator = new TestQueueLeadershipCoordinator("node-b", leadershipState);

        when(scanLimitProperties.getMaxConcurrentActiveScans()).thenReturn(0);

        ScanJobQueueService leaderService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                sharedJobStore,
                leaderCoordinator
        ));
        ScanJobQueueService followerService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                sharedJobStore,
                followerCoordinator
        ));

        String jobId = extractJobId(leaderService.queueActiveScan("http://example.com/cancel", "true", null, null));
        String cancelMessage = followerService.cancelScanJob(jobId);
        ScanJob cancelledJob = followerService.getJobForTesting(jobId);

        assertThat(cancelMessage).contains("Job ID: " + jobId, "Status: CANCELLED");
        assertNotNull(cancelledJob);
        assertEquals(ScanJobStatus.CANCELLED, cancelledJob.getStatus());
    }

    @Test
    void queuedJobsPersistQueuePositionInScanJobStore() {
        PostgresScanJobStore scanJobStore = TestPostgresJobStore.freshStore();
        when(scanLimitProperties.getMaxConcurrentActiveScans()).thenReturn(0);

        ScanJobQueueService storeBackedService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                scanJobStore,
                new SingleNodeQueueLeadershipCoordinator()
        ));

        String firstJobId = extractJobId(storeBackedService.queueActiveScan("http://example.com/store-q1", "true", null, null));
        String secondJobId = extractJobId(storeBackedService.queueActiveScan("http://example.com/store-q2", "true", null, null));

        ScanJob firstStoredJob = scanJobStore.load(firstJobId).orElse(null);
        ScanJob secondStoredJob = scanJobStore.load(secondJobId).orElse(null);

        assertNotNull(firstStoredJob);
        assertNotNull(secondStoredJob);
        assertEquals(1, firstStoredJob.getQueuePosition());
        assertEquals(2, secondStoredJob.getQueuePosition());

        String detail = storeBackedService.getScanJobStatus(secondJobId);
        assertTrue(detail.contains("Queue Position: 2"));
        assertTrue(storeBackedService.getScanJobStatus(firstJobId).contains("Queue Position: 1"));
    }

    @Test
    void statusReadCanUseScanJobStoreWithoutQueueSnapshotRestore() {
        PostgresScanJobStore scanJobStore = TestPostgresJobStore.freshStore();
        when(scanLimitProperties.getMaxConcurrentSpiderScans()).thenReturn(0);

        ScanJob storedJob = ScanJob.restore(
                "job-store-only",
                ScanJobType.SPIDER_SCAN,
                Map.of("targetUrl", "http://example.com/store-only"),
                Instant.now(),
                2,
                ScanJobStatus.QUEUED,
                0,
                null,
                null,
                null,
                null,
                null,
                0,
                3
        );
        scanJobStore.upsertAll(List.of(storedJob));

        ScanJobQueueService readService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                scanJobStore,
                new SingleNodeQueueLeadershipCoordinator()
        ));

        String detail = readService.getScanJobStatus("job-store-only");
        assertTrue(detail.contains("Job ID: job-store-only"));
        assertTrue(detail.contains("Queue Position: 1"));
    }

    @Test
    void failoverPromotesFollowerAndResumesQueuedDispatchWithoutDuplicateStart() {
        PostgresScanJobStore sharedJobStore = TestPostgresJobStore.freshStore();
        SharedLeadershipState leadershipState = new SharedLeadershipState("node-a");
        TestQueueLeadershipCoordinator leaderCoordinator = new TestQueueLeadershipCoordinator("node-a", leadershipState);
        TestQueueLeadershipCoordinator followerCoordinator = new TestQueueLeadershipCoordinator("node-b", leadershipState);

        AtomicInteger activeCapacity = new AtomicInteger(0);
        when(scanLimitProperties.getMaxConcurrentActiveScans()).thenAnswer(ignored -> activeCapacity.get());

        ScanJobQueueService leaderService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                sharedJobStore,
                leaderCoordinator
        ));
        ScanJobQueueService followerService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                sharedJobStore,
                followerCoordinator
        ));

        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("A-failover"));

        String queuedJobId = extractJobId(leaderService.queueActiveScan("http://example.com/failover", "true", null, null));
        verify(activeScanService, never()).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));

        leadershipState.setLeaderId("node-b");
        activeCapacity.set(1);
        followerService.processQueueOnceForTesting();

        ScanJob resumedJob = followerService.getJobForTesting(queuedJobId);
        assertNotNull(resumedJob);
        assertEquals(ScanJobStatus.RUNNING, resumedJob.getStatus());
        assertEquals("A-failover", resumedJob.getZapScanId());
        verify(activeScanService, times(1)).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));
    }

    @Test
    void expiredRunningClaimRemainsHeldUntilOwnershipIsReconciled() {
        PostgresScanJobStore sharedJobStore = TestPostgresJobStore.freshStore();
        SharedLeadershipState leadershipState = new SharedLeadershipState("node-a");
        TestQueueLeadershipCoordinator leaderCoordinator = new TestQueueLeadershipCoordinator("node-a", leadershipState);
        TestQueueLeadershipCoordinator followerCoordinator = new TestQueueLeadershipCoordinator("node-b", leadershipState);

        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("A-recover"));
        when(activeScanService.getActiveScanProgressPercent("A-recover")).thenReturn(100);

        ScanJobQueueService leaderService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                sharedJobStore,
                leaderCoordinator
        ));
        ScanJobQueueService followerService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                urlValidationService,
                scanLimitProperties,
                3,
                false,
                sharedJobStore,
                followerCoordinator
        ));

        String jobId = extractJobId(leaderService.queueActiveScan("http://example.com/recover-running", "true", null, null));
        ScanJob runningJob = sharedJobStore.load(jobId).orElseThrow();
        runningJob.claim("node-a", Instant.now().minusSeconds(30), Instant.now().minusSeconds(1));
        sharedJobStore.upsertAll(List.of(runningJob));

        followerService.processQueueOnceForTesting();

        ScanJob recoveredJob = sharedJobStore.load(jobId).orElseThrow();
        assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, recoveredJob.getStatus());
        verify(activeScanService, times(1)).startActiveScanJob(eq("http://example.com/recover-running"), eq("true"), eq(null), any(NativeScanLaunch.class));
        verify(activeScanService, never()).getActiveScanProgressPercent("A-recover");
    }

    @Test
    void cancelQueuedJobMarksCancelled() {
        var service = defaultQueue();
        when(scanLimitProperties.getMaxConcurrentActiveScans()).thenReturn(0);

        String response = service.queueActiveScan("http://example.com", "true", null, null);
        String jobId = extractJobId(response);

        String cancelMessage = service.cancelScanJob(jobId);
        ScanJob job = service.getJobForTesting(jobId);

        assertThat(cancelMessage).contains("Job ID: " + jobId, "Status: CANCELLED");
        assertEquals(ScanJobStatus.CANCELLED, job.getStatus());
        verify(activeScanService, never()).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));
    }

    @Test
    void observedStopWinsOverLateCancellation() {
        var service = defaultQueue();
        ScanJob.AcceptanceOrigin origin = stubObservedAcceptance();
        ScanWorkflowService workflow = workflow(service);
        String first = workflow.startAttack("https://example.invalid", "true", null, "stop", null);
        String jobId = extractJobId(first);
        String operationId = operationId(first);
        TestPostgresJobStore.saveObservation(service.getJobForTesting(jobId), EngineState.STOPPED_OUTCOME_UNKNOWN, 35);
        when(activeScanService.getActiveScanProgressPercent("7", origin)).thenReturn(100);

        assertThat(workflow.getOperationStatus(operationId)).contains("Status: STOPPED", "Outcome: UNCONFIRMED", "Progress: 35%");
        assertThat(workflow.startAttack("https://example.invalid", "true", null, "stop", null))
                .contains("Job ID: " + jobId, "Status: STOPPED", "Outcome: UNCONFIRMED", "Progress: 35%")
                .doesNotContain("Status: UNKNOWN", "CONFIRMED_COMPLETE", "Stop if needed");
        assertThat(service.getJobForTesting(jobId).getStatus()).isEqualTo(ScanJobStatus.RUNNING);
        assertThat(workflow.stopOperation(operationId))
                .contains("Operation ID: " + operationId, "Status: STOPPED", "Outcome: UNCONFIRMED", "Progress: 35%")
                .doesNotContain("CANCELLED", "stop requested");
        ScanJob settled = service.getJobForTesting(jobId);
        assertThat(settled.getStatus()).isEqualTo(ScanJobStatus.STOPPED);
        assertThat(settled.getLastKnownProgress()).isEqualTo(35);
        assertThat(settled.getCancelRequestedAt()).isNull();
        assertThat(settled.getClaimOwnerId()).isNull();

        assertThat(workflow.stopOperation(operationId))
                .contains("already terminal with status STOPPED", "Status: STOPPED", "Outcome: UNCONFIRMED", "Progress: 35%")
                .doesNotContain("CANCELLED", "stop requested");
        assertThat(service.getJobForTesting(jobId).getCompletedAt()).isEqualTo(settled.getCompletedAt());
        assertThat(workflow.getOperationStatus(operationId)).contains("Status: STOPPED", "Outcome: UNCONFIRMED", "Progress: 35%");
        verify(activeScanService, never()).stopActiveScanJob(anyString(), any());
        verify(activeScanService, never()).stopActiveScanJob(anyString());
        verify(activeScanService, never()).getActiveScanProgressPercent("7", origin);
    }

    @Test
    void activeStopDuringTheRequestPreservesUnconfirmedCauseAndMeasuredProgress() {
        var service = defaultQueue();
        ScanJob.AcceptanceOrigin origin = stubObservedAcceptance();
        String jobId = extractJobId(service.queueActiveScan("https://example.invalid", "true", null, null));
        ScanJob running = service.getJobForTesting(jobId);
        TestPostgresJobStore.saveObservation(running, EngineState.RUNNING, 35);
        var deliveries = new AtomicInteger();
        when(companion.prepareObservedCrawlStop("ascan", "7", origin)).thenReturn(() -> {
            deliveries.incrementAndGet();
            assertThat(new JdbcTemplate(TestPostgresJobStore.dataSource()).update("""
                    UPDATE scan_engine_observations SET engine_state = 'STOPPED_OUTCOME_UNKNOWN',
                        observed_seq = 2, source_observed_at = CURRENT_TIMESTAMP WHERE observation_run_id = ?
                    """, origin.observationRunId().toString())).isOne();
        });
        when(activeScanService.getActiveScanProgressPercent("7", origin)).thenReturn(100);

        for (String response : List.of(service.cancelScanJob(jobId), service.getScanJobStatus(jobId))) {
            assertThat(response).contains("Status: STOPPED", "Outcome: UNCONFIRMED", "Progress: 35%")
                    .doesNotContain("CANCELLED", "SUCCEEDED", "Progress: 100%");
        }
        assertThat(deliveries).hasValue(1);
        assertThat(service.getJobForTesting(jobId).getCancelRequestedAt()).isNotNull();
        verify(activeScanService, never()).stopActiveScanJob(anyString(), any());
        verify(activeScanService, never()).getActiveScanProgressPercent(anyString(), any());
    }

    @Test
    void verifiedFinishBeforeCancellationPreservesSuccessfulCompletion() {
        var service = defaultQueue();
        stubObservedAcceptance();
        ScanWorkflowService workflow = workflow(service);
        String first = workflow.startAttack("https://example.invalid", "true", null, null, null);
        String jobId = extractJobId(first);
        String id = operationId(first);
        TestPostgresJobStore.saveObservation(service.getJobForTesting(jobId), EngineState.FINISHED, 100);

        for (String response : List.of(workflow.stopOperation(id), workflow.stopOperation(id), workflow.getOperationStatus(id))) {
            assertThat(response).contains("Operation ID: " + id, "Status: SUCCEEDED", "Outcome: CONFIRMED_COMPLETE", "Progress: 100%")
                    .doesNotContain("CANCELLED", "stop requested", "cancellation pending");
        }
        ScanJob settled = service.getJobForTesting(jobId);
        assertThat(settled.getStatus()).isEqualTo(ScanJobStatus.SUCCEEDED);
        assertThat(settled.getCancelRequestedAt()).isNull();
        verify(activeScanService, never()).stopActiveScanJob(anyString(), any());
        verify(activeScanService, never()).stopActiveScanJob(anyString());
    }

    @Test
    void retryAfterUnconfirmedCancellationDoesNotReopenAnObservedStop() {
        var service = defaultQueue();
        stubObservedAcceptance();
        String jobId = extractJobId(service.queueActiveScan("https://example.invalid", "true", null, null));
        ScanJob expired = service.getJobForTesting(jobId);
        Instant now = Instant.now();
        expired.requestCancellation(now.minusSeconds(40), now.minusSeconds(10));
        expired.recordCancellationFailure("previous request unconfirmed");
        TestPostgresJobStore.sameDatabaseStore().upsertAll(List.of(expired));
        Instant originalRequest = service.getJobForTesting(jobId).getCancelRequestedAt();
        TestPostgresJobStore.saveObservation(expired, EngineState.STOPPED_OUTCOME_UNKNOWN, 35);

        assertThat(service.cancelScanJob(jobId)).contains("Status: STOPPED", "Progress: 35%", "Outcome: UNCONFIRMED");
        assertThat(service.getJobForTesting(jobId).getCancelRequestedAt()).isEqualTo(originalRequest);
        verify(activeScanService, never()).stopActiveScanJob(anyString(), any());
    }

    @Test
    void heldStopSettlesWithoutRecordingANewCancellation() {
        var service = defaultQueue();
        stubObservedAcceptance();
        String jobId = extractJobId(service.queueActiveScan("https://example.invalid", "true", null, null));
        ScanJob held = service.getJobForTesting(jobId);
        held.markLaunchUnknown("controller unavailable");
        TestPostgresJobStore.sameDatabaseStore().upsertAll(List.of(held));
        TestPostgresJobStore.saveObservation(held, EngineState.STOPPED_OUTCOME_UNKNOWN, 35);

        assertThat(service.cancelScanJob(jobId)).contains("Status: STOPPED", "Outcome: UNCONFIRMED", "Progress: 35%");
        ScanJob settled = service.getJobForTesting(jobId);
        assertThat(settled.getStatus()).isEqualTo(ScanJobStatus.STOPPED);
        assertThat(settled.getCancelRequestedAt()).isNull();
        verify(activeScanService, never()).stopActiveScanJob(anyString(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"other-session", "future"})
    void invalidObservationCannotAuthorizeAnActiveStopOrConfirmIt(String evidence) {
        var service = defaultQueue();
        var origin = stubObservedAcceptance();
        String target = "https://example.invalid";
        String jobId = extractJobId(service.queueActiveScan(target, "true", null, "retry"));
        ScanJob sample = service.getJobForTesting(jobId);
        if ("other-session".equals(evidence)) {
            var other = new ScanJob.AcceptanceOrigin(origin.instanceId(), UUID.randomUUID(), origin.observationRunId());
            sample.restoreLaunchAttempt(new ScanJob.LaunchAttempt("other", "peer", Instant.now(), 0)
                    .withAcceptanceOrigin(other));
        }
        TestPostgresJobStore.saveObservation(sample, EngineState.STOPPED_OUTCOME_UNKNOWN, 35);
        if ("future".equals(evidence)) {
            new JdbcTemplate(TestPostgresJobStore.dataSource()).update("""
                    UPDATE scan_engine_observations SET source_observed_at = CURRENT_TIMESTAMP + INTERVAL '1 hour'
                    WHERE observation_run_id = ?
                    """, origin.observationRunId().toString());
        }

        assertThat(service.queueActiveScan(target, "true", null, "retry"))
                .contains("Job ID: " + jobId, "Status: UNKNOWN").doesNotContain("35%", "Status: STOPPED");
        when(activeScanService.getActiveScanProgressPercent("7", origin)).thenReturn(100);
        assertThat(service.cancelScanJob(jobId)).doesNotContain("Status: CANCELLED", "Status: STOPPED", "Status: SUCCEEDED");
        assertThat(service.getJobForTesting(jobId).isCancellationPending()).isTrue();
        verifyNoInteractions(companion);
        verify(activeScanService, never()).stopActiveScanJob(anyString(), any());
    }

    @Test
    void retryUsesFreshProgressForOriginalOperation() {
        var service = defaultQueue();
        stubObservedAcceptance();
        ScanWorkflowService workflow = workflow(service);
        String target = "https://example.invalid";
        String first = workflow.startAttack(target, "true", null, "retry", null);
        String jobId = extractJobId(first);
        String originalId = operationId(first);
        assertThat(workflow.startAttack(target, "true", null, "retry", null))
                .contains("Status: UNKNOWN", "Outcome: UNCONFIRMED");

        TestPostgresJobStore.saveObservation(service.getJobForTesting(jobId), EngineState.RUNNING, 70);
        String replay = workflow.startAttack(target, "true", null, "retry", null);
        assertThat(replay).contains("Admission: existing job returned for idempotent retry", "Job ID: " + jobId,
                        "Status: RUNNING", "Progress: 70%")
                .doesNotContain("Status: UNKNOWN", "Outcome: UNCONFIRMED");
        for (String id : List.of(originalId, operationId(replay))) {
            assertThat(workflow.getOperationStatus(id))
                    .contains("Operation ID: " + id, "Job ID: " + jobId, "Status: RUNNING", "Progress: 70%");
        }
        assertThat(service.listJobsSnapshot()).hasSize(1);
        verify(activeScanService).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));
        verify(activeScanService, never()).getActiveScanProgressPercent(anyString(), any());

        service.setScanJobAccessBoundary(job -> false);
        assertThrows(IllegalArgumentException.class, () -> workflow.startAttack(target, "true", null, "retry", null));
        assertThrows(IllegalArgumentException.class, () -> workflow.stopOperation(originalId));
        verify(activeScanService, never()).stopActiveScanJob(anyString(), any());
    }

    private ScanWorkflowService workflow(ScanJobQueueService service) {
        ToolActionAvailability actions = mock(ToolActionAvailability.class);
        when(actions.canCall(anyString())).thenReturn(true);
        return new ScanWorkflowService(service, mock(AuthSessionService.class),
                new ZapEngineAdapter(), new GatewayRecordFactory(), actions,
                TestOperationSupport.ids(), mock(ApiImportReceipts.class));
    }

    private String operationId(String response) {
        return response.lines().filter(line -> line.startsWith("Operation ID: "))
                .map(line -> line.substring("Operation ID: ".length())).findFirst().orElseThrow();
    }

    private ScanJob.AcceptanceOrigin stubObservedAcceptance() {
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class)))
                .thenAnswer(observedAcceptance(origin));
        return origin;
    }

    private static Answer<String> observedAcceptance(ScanJob.AcceptanceOrigin origin) {
        return invocation -> {
            NativeScanLaunch receipt = launch(invocation);
            receipt.beforeDispatch();
            receipt.accepted("7", origin);
            return "7";
        };
    }

    private static void publishStopObservation(ScanJob.AcceptanceOrigin origin, EngineState state) {
        assertThat(new JdbcTemplate(TestPostgresJobStore.dataSource()).update("""
                UPDATE scan_engine_observations SET engine_state = ?, observed_seq = 2,
                    source_observed_at = CURRENT_TIMESTAMP WHERE observation_run_id = ?
                """, state.name(), origin.observationRunId().toString())).isOne();
    }

    private void verifyNoNativeStops() {
        verify(activeScanService, never()).stopActiveScanJob(any());
        verify(activeScanService, never()).stopActiveScanJob(any(), any());
        verify(spiderScanService, never()).stopSpiderScanJob(any());
        verify(spiderScanService, never()).stopSpiderScanJob(any(), any());
        verify(clientSpiderService, never()).stopClientSpiderJob(any());
        verify(clientSpiderService, never()).stopClientSpiderJob(any(), any());
        verify(ajaxSpiderService, never()).stopAjaxSpiderJob();
        verify(ajaxSpiderService, never()).stopAjaxSpiderJob(any());
    }

    private String queueNumberedJob(ScanJobQueueService service, ScanJobType type, Answer<String> accepted) {
        String target = "https://example.invalid";
        return extractJobId(switch (type) {
            case ACTIVE_SCAN -> {
                when(activeScanService.startActiveScanJob(any(), any(), any(), any(NativeScanLaunch.class)))
                        .thenAnswer(accepted);
                yield service.queueActiveScan(target, "true", null, null);
            }
            case ACTIVE_SCAN_AS_USER -> {
                when(activeScanService.startActiveScanAsUserJob(any(), any(), any(), any(), any(), any(NativeScanLaunch.class)))
                        .thenAnswer(accepted);
                yield service.queueActiveScanAsUser("1", "2", target, "true", null, null);
            }
            case SPIDER_SCAN -> {
                when(spiderScanService.startSpiderScanJob(any(), any(NativeScanLaunch.class))).thenAnswer(accepted);
                yield service.queueSpiderScan(target, null);
            }
            case SPIDER_SCAN_AS_USER -> {
                when(spiderScanService.startSpiderScanAsUserJob(any(), any(), any(), any(), any(), any(), any(NativeScanLaunch.class)))
                        .thenAnswer(accepted);
                yield service.queueSpiderScanAsUser("1", "2", target, null, "true", null, null);
            }
            case CLIENT_SPIDER -> {
                when(clientSpiderService.startClientSpiderJob(any(), any(), any(), any(), any(NativeScanLaunch.class)))
                        .thenAnswer(accepted);
                yield service.queueClientSpiderScan(target, null, null);
            }
            case AJAX_SPIDER -> throw new AssertionError("AJAX has no individually addressable scan ID");
        });
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, names = "AJAX_SPIDER", mode = EnumSource.Mode.EXCLUDE)
    void currentOwnerRefusesUnverifiedRunWithoutArmingCancellation(ScanJobType type) {
        var service = defaultQueue();
        String id = queueNumberedJob(service, type, startReplies("7"));
        ScanJob accepted = service.getJobForTesting(id);
        assertEquals(ScanJobStatus.RUNNING, accepted.getStatus());
        assertTrue(accepted.hasLiveClaim(Instant.now()));
        assertNull(accepted.acceptanceOrigin());

        assertThat(service.cancelScanJob(id)).contains("Stop: unavailable").doesNotContain("cancellation pending", "CANCELLED");
        service.processQueueOnceForTesting();

        ScanJob unchanged = service.getJobForTesting(id);
        assertEquals(ScanJobStatus.RUNNING, unchanged.getStatus());
        assertEquals("7", unchanged.getZapScanId());
        assertNull(unchanged.getCancelRequestedAt());
        assertNull(unchanged.getCancelNextAttemptAt());
        verifyNoInteractions(companion);
        verifyNoNativeStops();
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, names = "AJAX_SPIDER", mode = EnumSource.Mode.EXCLUDE)
    void recoveryClearsUnverifiedStopRetriesImmediatelyAndHoldsCapacity(ScanJobType type) {
        Instant now = Instant.now();
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob accepted = new ScanJob("accepted", type, Map.of("targetUrl", "https://example.invalid"), now, 3);
        accepted.beginLaunch(new ScanJob.LaunchAttempt("old", "former-controller", now, 0));
        accepted.markRunning("7");
        ScanJob legacy = new ScanJob("legacy", type, accepted.getParameters(), now, 3);
        legacy.markRunning("legacy-id");
        for (ScanJob job : List.of(accepted, legacy)) {
            job.requestCancellation(now, now.plusSeconds(60));
            job.scheduleCancellationRetry(now.plusSeconds(30), "Previous stop unconfirmed");
        }
        store.upsertAll(List.of(accepted, legacy));
        ScanJobQueueService recovered = launches.guarded(new ScanJobQueueService(activeScanService, spiderScanService,
                ajaxSpiderService, clientSpiderService, urlValidationService, scanLimitProperties,
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1),
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1), false, store,
                new SingleNodeQueueLeadershipCoordinator()), companion);

        assertThat(store.load("accepted").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
        assertThat(store.load("legacy").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
        for (ScanJob job : List.of(accepted, legacy)) {
            ScanJob held = store.load(job.getId()).orElseThrow();
            assertFalse(held.isCancellationPending());
            assertNull(held.getCancelNextAttemptAt());
            assertThat(recovered.cancelScanJob(job.getId())).contains("Stop: unavailable");
        }
        recovered.processQueueOnceForTesting();
        assertThat(store.listUnfinished()).hasSize(2);
        for (ScanJob job : List.of(accepted, legacy)) {
            ScanJob held = store.load(job.getId()).orElseThrow();
            assertTrue(held.isReconcilableHold());
            assertEquals(job.getZapScanId(), held.getZapScanId());
            assertTrue(held.isCancellationRequested());
            assertNull(held.getCancelNextAttemptAt());
            assertEquals(1, held.getCancelAttemptCount());
        }
        verifyNoInteractions(companion);
        verifyNoNativeStops();
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, names = "AJAX_SPIDER", mode = EnumSource.Mode.EXCLUDE)
    void companionStopRetriesDiscoveryOnceAndOnlyDispatchesToTheRequestedRun(ScanJobType type) {
        var service = defaultQueue();
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        String id = queueNumberedJob(service, type, observedAcceptance(origin));
        ScanJob running = service.getJobForTesting(id);
        TestPostgresJobStore.saveObservation(running, EngineState.RUNNING, 35);
        var store = TestPostgresJobStore.sameDatabaseStore();
        Instant now = Instant.now();
        var other = new ScanJob("other", type, running.getParameters(), now, 3);
        other.beginLaunch(new ScanJob.LaunchAttempt("other-attempt", "other-controller", now, 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())));
        other.markRunning("7");
        other.claim("other-worker", now, now.plusSeconds(60));
        store.upsertAll(List.of(other));

        String component = type.isActiveFamily() ? "ascan" : type == ScanJobType.CLIENT_SPIDER ? "clientSpider" : "spider";
        var deliveries = new AtomicInteger();
        when(companion.prepareObservedCrawlStop(component, "7", origin))
                .thenThrow(new IllegalStateException("Discovery unavailable before dispatch"))
                .thenReturn(deliveries::incrementAndGet);
        assertThat(service.cancelScanJob(id)).contains("Stop: pending");
        ScanJob pending = store.load(id).orElseThrow();
        assertTrue(pending.isCancellationPending());
        assertEquals(ScanJobStatus.RUNNING, pending.getStatus());
        assertNull(pending.getLaunchAttempt().crawlStop());
        assertThat(deliveries).hasValue(0);

        service.processQueueOnceForTesting();
        assertThat(service.cancelScanJob(id)).contains("Stop Delivery: acknowledged").doesNotContain("Status: CANCELLED");
        ScanJob acknowledged = store.load(id).orElseThrow();
        assertEquals(pending.getCancelRequestedAt(), acknowledged.getCancelRequestedAt());
        assertEquals(pending.getCancelDeadlineAt(), acknowledged.getCancelDeadlineAt());
        assertEquals(acknowledged.getCancelDeadlineAt(), acknowledged.getCancelNextAttemptAt());
        assertTrue(acknowledged.isCancellationPending());
        assertEquals(ScanJobStatus.RUNNING, acknowledged.getStatus());

        boolean http = type == ScanJobType.SPIDER_SCAN || type == ScanJobType.SPIDER_SCAN_AS_USER;
        publishStopObservation(origin, http ? EngineState.CANCELLED : EngineState.STOPPED_OUTCOME_UNKNOWN);
        service.processQueueOnceForTesting();
        ScanJob stopped = store.load(id).orElseThrow();
        assertEquals(http ? ScanJobStatus.CANCELLED : ScanJobStatus.STOPPED, stopped.getStatus());
        assertEquals(35, stopped.getLastKnownProgress());
        assertFalse(stopped.isCancellationPending());
        assertEquals("7", stopped.getZapScanId());
        assertEquals(1, stopped.getAttempts());
        assertEquals(2, store.list().size());
        assertEquals(ScanJobStatus.RUNNING, store.load(other.getId()).orElseThrow().getStatus());
        assertNull(store.load(other.getId()).orElseThrow().getCancelRequestedAt());
        assertThat(deliveries).hasValue(1);
        verify(companion, times(2)).prepareObservedCrawlStop(component, "7", origin);
        verifyNoMoreInteractions(companion);
        verifyNoNativeStops();
    }

    @Test
    void startupBackoffDefersRetryUntilDueTime() {
        ScanJobQueueService delayedService = newServiceWithPolicies(
                new ScanJobQueueService.RetryPolicy(3, 60_000, 60_000, 2.0),
                new ScanJobQueueService.RetryPolicy(2, 0, 0, 1.0)
        );
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class)))
                .thenThrow(new ZapApiException("boom", new RuntimeException("boom")));

        String response = delayedService.queueActiveScan("http://example.com", "true", null, null);
        String jobId = extractJobId(response);

        ScanJob job = delayedService.getJobForTesting(jobId);
        assertEquals(ScanJobStatus.QUEUED, job.getStatus());
        assertEquals(1, job.getAttempts());
        assertNotNull(job.getNextAttemptAt());

        delayedService.processQueueOnceForTesting();

        ScanJob unchangedJob = delayedService.getJobForTesting(jobId);
        assertEquals(ScanJobStatus.QUEUED, unchangedJob.getStatus());
        assertEquals(1, unchangedJob.getAttempts());
        verify(activeScanService, times(1)).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));
    }

    @Test
    void retryBudgetIsAppliedPerScanType() {
        ScanJobQueueService policyService = newServiceWithPolicies(
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1.0),
                new ScanJobQueueService.RetryPolicy(2, 0, 0, 1.0)
        );
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class)))
                .thenThrow(new ZapApiException("active boom", new RuntimeException("active boom")));
        when(spiderScanService.startSpiderScanJob(anyString(), any(NativeScanLaunch.class)))
                .thenThrow(new ZapApiException("spider boom", new RuntimeException("spider boom")));

        String activeJobId = extractJobId(policyService.queueActiveScan("http://example.com/active", "true", null, null));
        String spiderJobId = extractJobId(policyService.queueSpiderScan("http://example.com/spider", null));

        policyService.processQueueOnceForTesting();
        policyService.processQueueOnceForTesting();

        ScanJob activeJob = policyService.getJobForTesting(activeJobId);
        ScanJob spiderJob = policyService.getJobForTesting(spiderJobId);

        assertEquals(ScanJobStatus.FAILED, activeJob.getStatus());
        assertEquals(3, activeJob.getAttempts());
        assertEquals(ScanJobStatus.FAILED, spiderJob.getStatus());
        assertEquals(2, spiderJob.getAttempts());
        verify(activeScanService, times(3)).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));
        verify(spiderScanService, times(2)).startSpiderScanJob(anyString(), any(NativeScanLaunch.class));
    }

    @Test
    void queuedJobsInheritTypeSpecificMaxAttemptDefaults() {
        ScanJobQueueService policyService = newServiceWithPolicies(
                new ScanJobQueueService.RetryPolicy(4, 0, 0, 1.0),
                new ScanJobQueueService.RetryPolicy(2, 0, 0, 1.0)
        );
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("A-1"));
        when(spiderScanService.startSpiderScanJob(anyString(), any(NativeScanLaunch.class))).thenAnswer(startReplies("S-1"));

        String activeJobId = extractJobId(policyService.queueActiveScan("http://example.com/active", "true", null, null));
        String spiderJobId = extractJobId(policyService.queueSpiderScan("http://example.com/spider", null));

        ScanJob activeJob = policyService.getJobForTesting(activeJobId);
        ScanJob spiderJob = policyService.getJobForTesting(spiderJobId);

        assertEquals(4, activeJob.getMaxAttempts());
        assertEquals(2, spiderJob.getMaxAttempts());
    }

    @Test
    void exhaustedPreparationRetriesRemainFailedWithDeadLetterDetails() {
        ScanJobQueueService policyService = newServiceWithPolicies(
                new ScanJobQueueService.RetryPolicy(2, 0, 0, 1.0),
                new ScanJobQueueService.RetryPolicy(2, 0, 0, 1.0)
        );
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class)))
                .thenThrow(new ZapApiException("active boom", new RuntimeException("active boom")));

        String failedJobId = extractJobId(policyService.queueActiveScan("http://example.com/dead-letter", "true", null, null));

        policyService.processQueueOnceForTesting();

        ScanJob failedJob = policyService.getJobForTesting(failedJobId);
        assertEquals(ScanJobStatus.FAILED, failedJob.getStatus());
        assertEquals(2, failedJob.getAttempts());

        assertThat(policyService.getScanJobStatus(failedJobId))
                .contains("Job ID: " + failedJobId, "Status: FAILED", "Attempts: 2/2", "Dead Letter: true", "active boom");
    }

    @Test
    void failedIntentPersistenceDoesNotDispatchOrStopANativeScan() {
        FailingUpdateScanJobStore failingStore = new FailingUpdateScanJobStore();
        ScanJobQueueService failFastService = launches.guarded(new ScanJobQueueService(
                activeScanService,
                spiderScanService,
                ajaxSpiderService,
                urlValidationService,
                scanLimitProperties,
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1.0),
                new ScanJobQueueService.RetryPolicy(2, 0, 0, 1.0),
                false,
                failingStore,
                new SingleNodeQueueLeadershipCoordinator()
        ));
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(startReplies("A-orphan"));

        assertThrows(IllegalStateException.class, () ->
                failFastService.queueActiveScan("http://example.com/orphan", "true", null, null)
        );

        verify(activeScanService, never()).stopActiveScanJob("A-orphan");
        ScanJob queuedJob = failingStore.list().getFirst();
        assertEquals(ScanJobStatus.QUEUED, queuedJob.getStatus());
    }

    private String extractJobId(String response) {
        for (String line : response.split("\\R")) {
            if (line.startsWith("Job ID: ")) {
                return line.substring("Job ID: ".length()).trim();
            }
        }
        fail("Unable to extract job ID from response: " + response);
        return null;
    }

    private static final class FailingUpdateScanJobStore extends PostgresScanJobStore {
        private FailingUpdateScanJobStore() {
            super(TestPostgresJobStore.dataSource(), TestPostgresJobStore.defaultProperties(),
                    new tools.jackson.databind.ObjectMapper());
            TestPostgresJobStore.truncate();
        }
        @Override
        public Optional<ScanJob> updateClaimedJob(
                String jobId,
                mcp.server.zap.core.service.queue.ScanJobClaimToken claimToken,
                Instant now,
                UnaryOperator<ScanJob> updater
        ) {
            throw new IllegalStateException("durable write failed");
        }
    }

    private static final class SharedLeadershipState {
        private final AtomicReference<String> leaderId;

        private SharedLeadershipState(String initialLeaderId) {
            this.leaderId = new AtomicReference<>(initialLeaderId);
        }

        private void setLeaderId(String nextLeaderId) {
            leaderId.set(nextLeaderId);
        }

        private String getLeaderId() {
            return leaderId.get();
        }
    }

    private static final class TestQueueLeadershipCoordinator implements QueueLeadershipCoordinator {
        private final String nodeId;
        private final SharedLeadershipState state;
        private volatile boolean wasLeader;

        private TestQueueLeadershipCoordinator(String nodeId, SharedLeadershipState state) {
            this.nodeId = nodeId;
            this.state = state;
        }

        @Override
        public LeadershipDecision evaluateLeadership() {
            boolean isLeaderNow = nodeId.equals(state.getLeaderId());
            boolean acquired = !wasLeader && isLeaderNow;
            boolean lost = wasLeader && !isLeaderNow;
            wasLeader = isLeaderNow;
            return new LeadershipDecision(isLeaderNow, acquired, lost);
        }

        @Override
        public String nodeId() {
            return nodeId;
        }
    }
}
