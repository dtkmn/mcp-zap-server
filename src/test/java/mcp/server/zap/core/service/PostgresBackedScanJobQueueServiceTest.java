package mcp.server.zap.core.service;

import com.zaxxer.hikari.HikariDataSource;
import tools.jackson.databind.ObjectMapper;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.model.ScanEngineObservation.EngineState;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.gateway.NativeScanLaunch;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.queue.ScanJobClaimToken;
import mcp.server.zap.core.service.queue.ScanJobStartTarget;
import mcp.server.zap.core.service.queue.ScanJobLaunchSafety;
import mcp.server.zap.core.service.queue.leadership.LeadershipDecision;
import mcp.server.zap.core.service.queue.leadership.QueueLeadershipCoordinator;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.eq;
import static mcp.server.zap.core.service.GuardedQueueTestSupport.extractJobId;
import static mcp.server.zap.core.service.GuardedQueueTestSupport.observedOrigin;
import static mcp.server.zap.core.service.GuardedQueueTestSupport.observedReplies;
import static mcp.server.zap.core.service.GuardedQueueTestSupport.workerId;

@Tag("docker")
@Testcontainers
class PostgresBackedScanJobQueueServiceTest {
    @RegisterExtension
    final GuardedQueueTestSupport launches = new GuardedQueueTestSupport();

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withReuse(false)
            .withCommand("postgres", "-c", "shared_buffers=32MB", "-c", "max_connections=30")
            .withCreateContainerCmdModifier(command -> command.getHostConfig()
                    .withMemory(256L * 1024 * 1024)
                    .withNanoCPUs(1_000_000_000L));

    private ActiveScanService activeScanService;
    private SpiderScanService spiderScanService;
    private AjaxSpiderService ajaxSpiderService;
    private ClientSpiderService clientSpiderService;
    private UrlValidationService urlValidationService;
    private ScanLimitProperties scanLimitProperties;

    @AutoClose
    private static final HikariDataSource pool = new HikariDataSource();

    @BeforeAll
    static void migrateSchema() {
        pool.setJdbcUrl(POSTGRES.getJdbcUrl());
        pool.setUsername(POSTGRES.getUsername());
        pool.setPassword(POSTGRES.getPassword());
        pool.setMaximumPoolSize(4);
        Flyway.configure()
                .dataSource(pool)
                .locations("classpath:db/postgresql")
                .load()
                .migrate();
    }

    @BeforeEach
    void setUp() throws Exception {
        activeScanService = mock(ActiveScanService.class);
        spiderScanService = mock(SpiderScanService.class);
        ajaxSpiderService = mock(AjaxSpiderService.class);
        clientSpiderService = mock(ClientSpiderService.class);
        urlValidationService = mock(UrlValidationService.class);
        scanLimitProperties = mock(ScanLimitProperties.class);

        when(scanLimitProperties.getMaxConcurrentActiveScans()).thenReturn(1);
        when(scanLimitProperties.getMaxConcurrentSpiderScans()).thenReturn(1);

        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword()
        ); Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE scan_jobs, scan_engine_observations");
        }
    }

    @Test
    void confirmingScan7ReleasesExactlyOneSlotAndSurvivesPostgresControllerRestart() throws Exception {
        var queue = newReplica("worker");
        var sibling = newReplica("other-worker");
        ScanJobLaunchSafetyQueueIntegrationTest.assertConfirmingScan7ReleasesOneSlot(queue, sibling, newStore());
        queue.shutdownExecutor();
        sibling.shutdownExecutor();
        var replacement = newReplica("replacement");
        assertTrue(replacement.getScanJobStatus("job-7").contains("Confirmed stopped by: operator"));
        org.mockito.Mockito.verifyNoInteractions(activeScanService, spiderScanService, ajaxSpiderService, clientSpiderService);
    }

    @Test
    void admitQueuedJobAssignsQueuePositionAndReusesIdempotentRequest() {
        PostgresScanJobStore store = newStore();

        ScanJob first = new ScanJob(
                "job-1",
                ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "http://example.com/1", "recurse", "true", "policy", ""),
                Instant.parse("2026-03-14T00:00:01Z"),
                3,
                "client-a",
                "idem-a"
        );
        ScanJob second = new ScanJob(
                "job-2",
                ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "http://example.com/2", "recurse", "true", "policy", ""),
                Instant.parse("2026-03-14T00:00:02Z"),
                3,
                "client-a",
                "idem-b"
        );
        ScanJob duplicate = new ScanJob(
                "job-3",
                ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "http://example.com/1", "recurse", "true", "policy", ""),
                Instant.parse("2026-03-14T00:00:03Z"),
                3,
                "client-a",
                "idem-a"
        );

        ScanJob admittedFirst = store.admitQueuedJob(first);
        ScanJob admittedSecond = store.admitQueuedJob(second);
        ScanJob admittedDuplicate = store.admitQueuedJob(duplicate);

        assertEquals(1, admittedFirst.getQueuePosition());
        assertEquals(2, admittedSecond.getQueuePosition());
        assertEquals("job-1", admittedDuplicate.getId());
        assertEquals(2, store.list().size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void queueRepairPreservesPeerStartAndCancellationCommittedAfterItsSnapshot(boolean cancelling) throws Exception {
        PostgresScanJobStore peerStore = newStore();
        ScanJob first = queuedJob("repair-first", ScanJobType.ACTIVE_SCAN, "http://example.com/first", "repair-first");
        ScanJob next = queuedJob("repair-next", ScanJobType.ACTIVE_SCAN, "http://example.com/next", "repair-next");
        first.assignQueuePosition(8);
        next.assignQueuePosition(9);
        peerStore.upsertAll(List.of(first, next));

        CountDownLatch snapshotRead = new CountDownLatch(1);
        CountDownLatch peerCommitted = new CountDownLatch(1);
        PostgresScanJobStore repairStore = spy(newStore());
        doAnswer(invocation -> {
            List<ScanJob> snapshot = (List<ScanJob>) invocation.callRealMethod();
            snapshotRead.countDown();
            assertTrue(peerCommitted.await(5, TimeUnit.SECONDS));
            return snapshot;
        }).when(repairStore).listUnfinished();

        var executor = Executors.newSingleThreadExecutor();
        ScanJobQueueService restored = null;
        Future<ScanJobQueueService> repair = executor.submit(() ->
                replica(repairStore, new TestQueueLeadershipCoordinator("repair-worker", "repair-worker")));
        try {
            assertTrue(snapshotRead.await(5, TimeUnit.SECONDS));
            Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            Instant claimUntil = now.plusSeconds(60);
            ScanJob claimed = peerStore.claimQueuedJobs("peer-worker", now, claimUntil, 1, 1).getFirst();
            ScanJob accepted = peerStore.updateClaimedJob(first.getId(), ScanJobClaimToken.from(claimed), now, job -> {
                job.beginLaunch(new ScanJob.LaunchAttempt("peer-attempt", "peer-controller", now, 0)
                        .withAcceptanceOrigin(TestPostgresJobStore.newOrigin()));
                job.markRunning("7");
                if (cancelling) {
                    job.requestCancellation(now, now.plusSeconds(30));
                }
                return job;
            }).orElseThrow();
            peerCommitted.countDown();
            restored = repair.get(5, TimeUnit.SECONDS);

            ScanJob durable = peerStore.load(first.getId()).orElseThrow();
            assertEquals(ScanJobStatus.RUNNING, durable.getStatus());
            assertEquals("7", durable.getZapScanId());
            assertEquals(accepted.getLaunchAttempt(), durable.getLaunchAttempt());
            assertEquals(accepted.getClaimOwnerId(), durable.getClaimOwnerId());
            assertEquals(accepted.getClaimFenceId(), durable.getClaimFenceId());
            assertEquals(accepted.getClaimExpiresAt(), durable.getClaimExpiresAt());
            assertEquals(accepted.getCancelRequestedAt(), durable.getCancelRequestedAt());
            assertEquals(accepted.getCancelDeadlineAt(), durable.getCancelDeadlineAt());
            assertEquals(cancelling, durable.isCancellationRequested());
            assertEquals(1, peerStore.load(next.getId()).orElseThrow().getQueuePosition());
            assertTrue(peerStore.claimQueuedJobs("third-worker", now, claimUntil, 1, 1).isEmpty());

            restored.processQueueOnceForTesting();
            assertEquals("7", peerStore.load(first.getId()).orElseThrow().getZapScanId());
            verify(activeScanService, never()).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));
        } finally {
            peerCommitted.countDown();
            executor.shutdownNow();
            if (restored != null) {
                restored.shutdownExecutor();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void staleLocalSnapshotCannotDiscardInFlightRenewal(boolean polling) throws Exception {
        CountDownLatch snapshotRead = new CountDownLatch(1);
        CountDownLatch releaseSnapshot = new CountDownLatch(1);
        CountDownLatch workEntered = new CountDownLatch(1);
        CountDownLatch releaseWork = new CountDownLatch(1);
        CountDownLatch claimRenewed = new CountDownLatch(1);
        AtomicBoolean pauseNextSnapshot = new AtomicBoolean();
        PostgresScanJobStore store = spy(newStore());
        doAnswer(invocation -> {
            List<ScanJob> snapshot = (List<ScanJob>) invocation.callRealMethod();
            if (pauseNextSnapshot.compareAndSet(true, false)) {
                snapshotRead.countDown();
                assertTrue(releaseSnapshot.await(5, TimeUnit.SECONDS));
            }
            return snapshot;
        }).when(store).listUnfinished();
        doAnswer(invocation -> {
            int renewed = (int) invocation.callRealMethod();
            if (renewed > 0) claimRenewed.countDown();
            return renewed;
        }).when(store).renewClaims(anyString(), any(), any(), any());
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(invocation -> {
            NativeScanLaunch launch = GuardedQueueTestSupport.launch(invocation);
            launch.beforeDispatch();
            workEntered.countDown();
            assertTrue(releaseWork.await(5, TimeUnit.SECONDS));
            launch.accepted("7", observedOrigin(launch));
            return "7";
        });
        ScanJobQueueService queue = replica(store, new TestQueueLeadershipCoordinator("local-worker", "local-worker"));
        ScanJob job = queuedJob("local-in-flight", ScanJobType.ACTIVE_SCAN, "http://example.com/in-flight", "local-in-flight");
        if (polling) {
            seedOwnedRunning(queue, store, job, "7");
            TestPostgresJobStore.saveObservation(pool, store.loadStrict(job.getId()).orElseThrow(), EngineState.RUNNING, 25);
            // Seeding writes the launch intent through updateClaimedJob. Count only the two racing ticks.
            clearInvocations(store);
            // Pause the asynchronous observation update before taking its row lock. A second
            // tick still has to renew the in-flight claim even with its stale local snapshot.
            doAnswer(invocation -> {
                workEntered.countDown();
                assertTrue(releaseWork.await(5, TimeUnit.SECONDS));
                return invocation.callRealMethod();
            }).when(store).updateClaimedJob(eq(job.getId()), any(), any(), any());
        } else {
            job.assignQueuePosition(1);
            store.upsertAll(List.of(job));
        }
        var executor = Executors.newFixedThreadPool(2);
        try {
            pauseNextSnapshot.set(true);
            Future<?> staleRefresh = executor.submit(queue::processQueueOnceForTesting);
            assertTrue(snapshotRead.await(3, TimeUnit.SECONDS));
            Future<?> dispatch = executor.submit(queue::processQueue);
            assertTrue(workEntered.await(3, TimeUnit.SECONDS));
            dispatch.get(3, TimeUnit.SECONDS);
            releaseSnapshot.countDown();
            assertTrue(claimRenewed.await(3, TimeUnit.SECONDS), "In-flight work must remain eligible for claim renewal");
            staleRefresh.get(3, TimeUnit.SECONDS);
            releaseWork.countDown();
            PostgresScanJobStore observer = newStore();
            await().atMost(3, TimeUnit.SECONDS).untilAsserted(() -> {
                ScanJob saved = observer.load(job.getId()).orElseThrow();
                assertEquals("7", saved.getZapScanId());
                if (polling) assertEquals(25, saved.getLastKnownProgress());
            });
            if (polling) {
                verify(store).updateClaimedJob(eq(job.getId()), any(), any(), any());
                verify(store).readForReconciliation(any());
                verifyNoInteractions(activeScanService);
            } else {
                verify(activeScanService).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));
            }
        } finally {
            releaseSnapshot.countDown();
            releaseWork.countDown();
            executor.shutdownNow();
            queue.shutdownExecutor();
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"node-a", "node-b"})
    void submittingReplicaClaimsAndStartsSharedPostgresJobState(String submitterLabel) {
        PostgresScanJobStore leaderStore = newStore();
        PostgresScanJobStore followerStore = newStore();
        // Rolling updates can overlap workers with the default coordinator or a reused node label.
        QueueLeadershipCoordinator leaderCoordinator = submitterLabel == null ? null
                : new TestQueueLeadershipCoordinator("node-a", "node-a");
        QueueLeadershipCoordinator followerCoordinator = submitterLabel == null ? null
                : new TestQueueLeadershipCoordinator(submitterLabel, "node-a");

        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(observedReplies("42"));

        ScanJobQueueService followerService = replica(followerStore, followerCoordinator);

        String response = followerService.queueActiveScan("http://example.com/ha", "true", null, "ha-idem-1");
        String jobId = extractJobId(response);
        ScanJob queuedJob = followerStore.load(jobId).orElse(null);

        assertNotNull(queuedJob);
        assertEquals(ScanJobStatus.RUNNING, queuedJob.getStatus());
        assertEquals("42", queuedJob.getZapScanId());
        assertTrue(queuedJob.hasLiveClaim(Instant.now()));
        assertEquals(workerId(followerService), queuedJob.getClaimOwnerId());
        verify(activeScanService, times(1)).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));

        ScanJobQueueService leaderService = replica(leaderStore, leaderCoordinator);
        leaderService.processQueueOnceForTesting();

        ScanJob runningJob = leaderStore.load(jobId).orElse(null);
        assertNotNull(runningJob);
        assertEquals(ScanJobStatus.RUNNING, runningJob.getStatus());
        assertEquals("42", runningJob.getZapScanId());
        assertEquals(ScanJobClaimToken.from(queuedJob), ScanJobClaimToken.from(runningJob));
        assertEquals(queuedJob.getClaimExpiresAt(), runningJob.getClaimExpiresAt());
        assertEquals(queuedJob.getLaunchAttempt(), runningJob.getLaunchAttempt());
        verify(activeScanService, times(1)).startActiveScanJob(eq("http://example.com/ha"), eq("true"), eq(null), any(NativeScanLaunch.class));
    }

    @Test
    void concurrentReplicaAdmissionDeduplicatesIdempotencyKeyOnPostgres() throws Exception {
        String leaderId = "node-c";
        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class)))
                .thenAnswer(observedReplies("41"));
        ScanJobQueueService firstService = replica(newStore(), new TestQueueLeadershipCoordinator("node-a", leaderId));
        ScanJobQueueService secondService = replica(newStore(), new TestQueueLeadershipCoordinator("node-b", leaderId));

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier barrier = new CyclicBarrier(2);
            Future<String> firstAdmission = executor.submit(() -> {
                barrier.await();
                return firstService.queueActiveScan("http://example.com/concurrent", "true", null, "pg-idem-1");
            });
            Future<String> secondAdmission = executor.submit(() -> {
                barrier.await();
                return secondService.queueActiveScan("http://example.com/concurrent", "true", null, "pg-idem-1");
            });

            String firstJobId = extractJobId(firstAdmission.get());
            String secondJobId = extractJobId(secondAdmission.get());

            assertEquals(firstJobId, secondJobId);
            assertEquals(1, newStore().list().size());
            assertTrue(newStore().load(firstJobId).orElseThrow().getIdempotencyKey().equals("pg-idem-1"));
            assertEquals("41", newStore().load(firstJobId).orElseThrow().getZapScanId());
            verify(activeScanService, times(1)).startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void expiredForeignClaimKeepsItsReceiptWithoutPollingOrStartingAgain() {
        String leaderId = "node-a";
        ScanJobQueueService leaderService = replica(newStore(), new TestQueueLeadershipCoordinator("node-a", leaderId));
        ScanJobQueueService followerService = replica(newStore(), new TestQueueLeadershipCoordinator("node-b", leaderId));

        when(activeScanService.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class))).thenAnswer(observedReplies("43"));

        String jobId = extractJobId(leaderService.queueActiveScan("http://example.com/recover-pg", "true", null, "pg-recover"));
        ScanJob runningJob = newStore().load(jobId).orElseThrow();
        runningJob.claim(runningJob.getClaimOwnerId(), Instant.now().minusSeconds(30), Instant.now().minusSeconds(1));
        newStore().upsertAll(java.util.List.of(runningJob));

        followerService.processQueueOnceForTesting();

        ScanJob recoveredJob = newStore().load(jobId).orElseThrow();
        assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, recoveredJob.getStatus());
        assertEquals("43", recoveredJob.getZapScanId());
        verify(activeScanService, never()).getActiveScanProgressPercent(anyString());
        verify(activeScanService, never()).getActiveScanProgressPercent(anyString(), any());
        verify(activeScanService, times(1)).startActiveScanJob(eq("http://example.com/recover-pg"), eq("true"), eq(null), any(NativeScanLaunch.class));
    }

    @Test
    void staleClaimTokenCannotUpdateReclaimedPostgresJob() {
        PostgresScanJobStore store = newStore();
        ScanJob job = queuedJob("job-pg-stale", ScanJobType.ACTIVE_SCAN, "http://example.com/stale", "pg-stale-token");
        store.admitQueuedJob(job);

        Instant firstClaimAt = Instant.parse("2026-05-06T00:00:10Z");
        ScanJob firstClaim = store.claimQueuedJobs(
                "node-a",
                firstClaimAt,
                firstClaimAt.plusSeconds(10),
                1,
                1
        ).getFirst();
        ScanJobClaimToken staleToken = ScanJobClaimToken.from(firstClaim);

        Instant secondClaimAt = Instant.parse("2026-05-06T00:00:30Z");
        ScanJob secondClaim = store.claimQueuedJobs(
                "node-a",
                secondClaimAt,
                secondClaimAt.plusSeconds(30),
                1,
                1
        ).getFirst();
        ScanJobClaimToken currentToken = ScanJobClaimToken.from(secondClaim);

        assertTrue(store.updateClaimedJob("job-pg-stale", staleToken, secondClaimAt.plusSeconds(1), claimedJob -> {
            claimedJob.markRunning("A-stale");
            return claimedJob;
        }).isEmpty());
        assertEquals(ScanJobStatus.QUEUED, store.load("job-pg-stale").orElseThrow().getStatus());

        assertTrue(store.updateClaimedJob("job-pg-stale", currentToken, secondClaimAt.plusSeconds(1), claimedJob -> {
            claimedJob.markRunning("A-current");
            return claimedJob;
        }).isPresent());
        ScanJob runningJob = store.load("job-pg-stale").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, runningJob.getStatus());
        assertEquals("A-current", runningJob.getZapScanId());
    }

    @Test
    void postgresRenewalPreservesFenceAndKeepsInFlightTokenUsable() {
        PostgresScanJobStore store = newStore();
        store.admitQueuedJob(queuedJob(
                "job-pg-renew-fence",
                ScanJobType.ACTIVE_SCAN,
                "http://example.com/renew-fence",
                "pg-renew-fence"
        ));

        Instant claimAt = Instant.parse("2026-05-06T00:03:00Z");
        ScanJob claimedJob = store.claimQueuedJobs(
                "node-a",
                claimAt,
                claimAt.plusSeconds(30),
                1,
                1
        ).getFirst();
        ScanJobClaimToken inFlightToken = ScanJobClaimToken.from(claimedJob);

        Instant renewAt = claimAt.plusSeconds(5);
        int renewedCount = store.renewClaims("node-a", List.of("job-pg-renew-fence"), renewAt, renewAt.plusSeconds(45));

        ScanJob renewedJob = store.load("job-pg-renew-fence").orElseThrow();
        assertEquals(1, renewedCount);
        assertEquals(inFlightToken, ScanJobClaimToken.from(renewedJob));
        assertEquals(renewAt, renewedJob.getClaimHeartbeatAt());
        assertEquals(renewAt.plusSeconds(45), renewedJob.getClaimExpiresAt());

        assertTrue(store.updateClaimedJob(
                "job-pg-renew-fence",
                inFlightToken,
                renewAt.plusSeconds(1),
                job -> {
                    job.markRunning("A-renewed-token");
                    return job;
                }
        ).isPresent());
        assertEquals("A-renewed-token", store.load("job-pg-renew-fence").orElseThrow().getZapScanId());
    }

    @Test
    void expiredPostgresClaimCannotRenewOrApplyResultWithoutReclaim() {
        PostgresScanJobStore store = newStore();
        store.admitQueuedJob(queuedJob(
                "job-pg-expired-update",
                ScanJobType.ACTIVE_SCAN,
                "http://example.com/expired-update",
                "pg-expired-update"
        ));

        Instant claimAt = Instant.parse("2026-05-06T00:04:00Z");
        ScanJob claimedJob = store.claimQueuedJobs(
                "node-a",
                claimAt,
                claimAt.plusSeconds(10),
                1,
                1
        ).getFirst();
        ScanJobClaimToken expiredToken = ScanJobClaimToken.from(claimedJob);

        Instant afterExpiry = claimAt.plusSeconds(15);
        int renewedCount = store.renewClaims(
                "node-a",
                List.of("job-pg-expired-update"),
                afterExpiry,
                afterExpiry.plusSeconds(30)
        );
        assertEquals(0, renewedCount);
        assertTrue(store.updateClaimedJob(
                "job-pg-expired-update",
                expiredToken,
                afterExpiry,
                job -> {
                    job.markRunning("A-expired-should-not-apply");
                    return job;
                }
        ).isEmpty());

        ScanJob unchangedJob = store.load("job-pg-expired-update").orElseThrow();
        assertEquals(ScanJobStatus.QUEUED, unchangedJob.getStatus());
        assertEquals(claimAt, unchangedJob.getClaimHeartbeatAt());
        assertEquals(claimAt.plusSeconds(10), unchangedJob.getClaimExpiresAt());
    }

    private ScanJobQueueService replica(PostgresScanJobStore store, QueueLeadershipCoordinator coordinator) {
        return launches.guarded(new ScanJobQueueService(activeScanService, spiderScanService, ajaxSpiderService,
                urlValidationService, scanLimitProperties, 3, false, store, coordinator));
    }

    private ScanJobQueueService newReplica(String workerId) {
        ScanJobQueueService.RetryPolicy retryPolicy = new ScanJobQueueService.RetryPolicy(3, 60_000, 60_000, 1);
        return launches.guarded(new ScanJobQueueService(activeScanService, spiderScanService, ajaxSpiderService, clientSpiderService,
                urlValidationService, scanLimitProperties, retryPolicy, retryPolicy, false, newStore(),
                new TestQueueLeadershipCoordinator(workerId, workerId)));
    }

    private ScanJobLaunchSafety safety(ScanJobQueueService queue) {
        return (ScanJobLaunchSafety) ReflectionTestUtils.getField(queue, "launchSafety");
    }

    private void seedOwnedRunning(ScanJobQueueService queue, PostgresScanJobStore store, ScanJob job, String scanId) {
        store.admitQueuedJob(job);
        Instant now = Instant.now();
        ScanJob claimed = store.claimQueuedJobs(workerId(queue), now, now.plusSeconds(60), 1, 1).getFirst();
        ScanJobLaunchSafety.StartAttempt launch = safety(queue).newAttempt(new ScanJobStartTarget(job.getId(), job.getType(),
                job.getParameters(), ScanJobClaimToken.from(claimed)));
        try {
            launch.beforeDispatch();
            launch.accepted(scanId, observedOrigin(launch));
        } finally {
            launch.finished();
        }
    }

    private PostgresScanJobStore newStore() {
        mcp.server.zap.core.configuration.ScanJobStoreProperties.Postgres properties =
                new mcp.server.zap.core.configuration.ScanJobStoreProperties.Postgres();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setUsername(POSTGRES.getUsername());
        properties.setPassword(POSTGRES.getPassword());
        properties.setFailFast(true);
        return new PostgresScanJobStore(pool, properties, new ObjectMapper());
    }

    private ScanJob queuedJob(String id, ScanJobType type, String targetUrl, String idempotencyKey) {
        return new ScanJob(
                id,
                type,
                Map.of("targetUrl", targetUrl, "recurse", "true", "policy", ""),
                Instant.parse("2026-05-06T00:00:00Z"),
                3,
                "client-a",
                idempotencyKey
        );
    }

    private static final class TestQueueLeadershipCoordinator implements QueueLeadershipCoordinator {
        private final String nodeId;
        private final String leaderId;
        private volatile boolean wasLeader;

        private TestQueueLeadershipCoordinator(String nodeId, String leaderId) {
            this.nodeId = nodeId;
            this.leaderId = leaderId;
        }

        @Override
        public LeadershipDecision evaluateLeadership() {
            boolean isLeaderNow = nodeId.equals(leaderId);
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
