package mcp.server.zap.core.service;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import mcp.server.zap.core.service.protection.ScanJobAccessBoundary;
import mcp.server.zap.core.service.queue.ScanJobClaimManager;
import mcp.server.zap.core.service.queue.ScanJobClaimMetrics;
import mcp.server.zap.core.service.queue.ScanJobLaunchSafety;
import mcp.server.zap.core.service.queue.ScanJobDispatcher;
import mcp.server.zap.core.service.queue.ScanJobParameterNames;
import mcp.server.zap.core.service.queue.ScanJobQueueState;
import mcp.server.zap.core.service.queue.ScanJobQueueStateNormalizer;
import mcp.server.zap.core.service.queue.ScanJobResultApplier;
import mcp.server.zap.core.service.queue.ScanJobResponseFormatter;
import mcp.server.zap.core.service.queue.ScanJobRetryPolicy;
import mcp.server.zap.core.service.queue.ScanJobRuntimeExecutor;
import mcp.server.zap.core.service.queue.ScanJobStopRequest;
import mcp.server.zap.core.service.queue.ScanJobWorkPlan;
import mcp.server.zap.core.service.queue.leadership.LeadershipDecision;
import mcp.server.zap.core.service.queue.leadership.QueueLeadershipCoordinator;
import mcp.server.zap.core.service.queue.leadership.SingleNodeQueueLeadershipCoordinator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.UnaryOperator;

@Service
public class ScanJobQueueService {
    private static final Logger log = LoggerFactory.getLogger(ScanJobQueueService.class);

    private static final String PARAM_TARGET_URL = ScanJobParameterNames.TARGET_URL;
    private static final String PARAM_RECURSE = ScanJobParameterNames.RECURSE;
    private static final String PARAM_POLICY = ScanJobParameterNames.POLICY;
    private static final String PARAM_CONTEXT_ID = ScanJobParameterNames.CONTEXT_ID;
    private static final String PARAM_USER_ID = ScanJobParameterNames.USER_ID;
    private static final String PARAM_MAX_CHILDREN = ScanJobParameterNames.MAX_CHILDREN;
    private static final String PARAM_SUBTREE_ONLY = ScanJobParameterNames.SUBTREE_ONLY;
    private static final String PARAM_IDEMPOTENCY_KEY = ScanJobParameterNames.IDEMPOTENCY_KEY;
    private static final String DEFAULT_REQUESTER_ID = "anonymous";
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;
    private static final long DEFAULT_CLAIM_LEASE_MS = 15000L;

    private final UrlValidationService urlValidationService;
    private final ScanLimitProperties scanLimitProperties;
    private final ScanJobRetryPolicy activeRetryPolicy;
    private final ScanJobRetryPolicy spiderRetryPolicy;
    private final ScanJobStore scanJobStore;
    private final QueueLeadershipCoordinator queueLeadershipCoordinator;
    private final ScanJobResponseFormatter responseFormatter;
    private final ScanJobQueueStateNormalizer queueStateNormalizer = new ScanJobQueueStateNormalizer();
    private final ScanJobDispatcher dispatcher;
    private final String workerNodeId;

    private long claimLeaseMs = DEFAULT_CLAIM_LEASE_MS;
    private Duration engineBusyMaxWait = Duration.ofMinutes(3);
    private Duration cancelMaxWait = Duration.ofSeconds(30);
    private ScanJobClaimManager claimManager;
    private ScanJobResultApplier resultApplier;
    private QueueStateMetrics queueStateMetrics = QueueStateMetrics.noop();
    private ClientWorkspaceResolver clientWorkspaceResolver;
    private ScanJobAccessBoundary scanJobAccessBoundary;
    private ScanJobLaunchSafety launchSafety;
    private PostgresRetainedReports databaseReports;

    @Autowired(required = false)
    void setDatabaseReports(PostgresRetainedReports databaseReports) {
        this.databaseReports = databaseReports;
    }

    void configureLaunchSafety(ScanJobLaunchSafety safety) {
        if (launchSafety != null) throw new IllegalStateException("Launch safety is already configured");
        launchSafety = Objects.requireNonNull(safety);
        dispatcher.setLaunchSafety(safety);
        resultApplier.setLaunchSafety(safety);
        safety.configureWorker(workerNodeId, claimLeaseMs);
        safety.recover();
        restoreStateFromStore();
    }

    private List<ScanJob> unfinishedJobs = List.of();
    private final ReentrantLock queueLock = new ReentrantLock();

    @Autowired
    public ScanJobQueueService(ActiveScanService activeScanService,
                               SpiderScanService spiderScanService,
                               ObjectProvider<AjaxSpiderService> ajaxSpiderServiceProvider,
                               ObjectProvider<ClientSpiderService> clientSpiderServiceProvider,
                               UrlValidationService urlValidationService,
                               ScanLimitProperties scanLimitProperties,
                               ScanJobStore scanJobStore,
                               ObjectProvider<QueueLeadershipCoordinator> queueLeadershipCoordinatorProvider,
                               ObjectProvider<MeterRegistry> meterRegistryProvider,
                               ScanJobLaunchSafety launchSafety,
                               @Value("${zap.scan.queue.virtual-threads.enabled:false}") boolean virtualThreadsEnabled,
                               @Value("${zap.scan.queue.claim-lease-ms:15000}") long claimLeaseMs,
                               @Value("${zap.scan.queue.retry.active.max-attempts:3}") int activeMaxAttempts,
                               @Value("${zap.scan.queue.retry.active.initial-backoff-ms:2000}") long activeInitialBackoffMs,
                               @Value("${zap.scan.queue.retry.active.max-backoff-ms:30000}") long activeMaxBackoffMs,
                               @Value("${zap.scan.queue.retry.active.multiplier:2.0}") double activeBackoffMultiplier,
                               @Value("${zap.scan.queue.retry.spider.max-attempts:2}") int spiderMaxAttempts,
                               @Value("${zap.scan.queue.retry.spider.initial-backoff-ms:1000}") long spiderInitialBackoffMs,
                               @Value("${zap.scan.queue.retry.spider.max-backoff-ms:10000}") long spiderMaxBackoffMs,
                               @Value("${zap.scan.queue.retry.spider.multiplier:2.0}") double spiderBackoffMultiplier,
                               @Value("${zap.scan.queue.engine-busy-max-wait-ms:180000}") long engineBusyMaxWaitMs,
                               @Value("${zap.scan.queue.cancel-max-wait-ms:${zap.scan.queue.ajax-cancel-max-wait-ms:30000}}") long cancelMaxWaitMs) {
        this(
                activeScanService,
                spiderScanService,
                ajaxSpiderServiceProvider.getIfAvailable(),
                clientSpiderServiceProvider.getIfAvailable(),
                urlValidationService,
                scanLimitProperties,
                new RetryPolicy(activeMaxAttempts, activeInitialBackoffMs, activeMaxBackoffMs, activeBackoffMultiplier),
                new RetryPolicy(spiderMaxAttempts, spiderInitialBackoffMs, spiderMaxBackoffMs, spiderBackoffMultiplier),
                virtualThreadsEnabled,
                scanJobStore,
                queueLeadershipCoordinatorProvider.getIfAvailable(SingleNodeQueueLeadershipCoordinator::new)
        );
        this.claimLeaseMs = sanitizeClaimLeaseMs(claimLeaseMs);
        if (engineBusyMaxWaitMs < 0) {
            throw new IllegalArgumentException("zap.scan.queue.engine-busy-max-wait-ms must not be negative");
        }
        this.engineBusyMaxWait = Duration.ofMillis(engineBusyMaxWaitMs);
        if (cancelMaxWaitMs <= 0) {
            throw new IllegalArgumentException("zap.scan.queue.cancel-max-wait-ms must be positive");
        }
        this.cancelMaxWait = Duration.ofMillis(cancelMaxWaitMs);
        MeterRegistry meterRegistry = meterRegistryProvider.getIfAvailable();
        this.claimManager = new ScanJobClaimManager(
                this.scanJobStore,
                this.workerNodeId,
                ScanJobClaimMetrics.create(meterRegistry)
        );
        this.resultApplier = new ScanJobResultApplier(
                this.scanJobStore,
                this.workerNodeId,
                this.claimManager,
                this.activeRetryPolicy,
                this.spiderRetryPolicy,
                this.engineBusyMaxWait
        );
        this.queueStateMetrics = QueueStateMetrics.create(meterRegistry, scanJobStore);
        configureLaunchSafety(launchSafety);
    }

    @Autowired(required = false)
    void setClientWorkspaceResolver(ClientWorkspaceResolver clientWorkspaceResolver) {
        this.clientWorkspaceResolver = clientWorkspaceResolver;
    }

    @Autowired(required = false)
    void setScanJobAccessBoundary(ScanJobAccessBoundary scanJobAccessBoundary) {
        this.scanJobAccessBoundary = scanJobAccessBoundary;
    }

    ScanJobQueueService(ActiveScanService activeScanService,
                        SpiderScanService spiderScanService,
                        UrlValidationService urlValidationService,
                        ScanLimitProperties scanLimitProperties,
                        int maxAttempts,
                        boolean virtualThreadsEnabled,
                        ScanJobStore scanJobStore) {
        this(
                activeScanService,
                spiderScanService,
                null,
                urlValidationService,
                scanLimitProperties,
                maxAttempts,
                virtualThreadsEnabled,
                scanJobStore
        );
    }

    ScanJobQueueService(ActiveScanService activeScanService,
                        SpiderScanService spiderScanService,
                        AjaxSpiderService ajaxSpiderService,
                        UrlValidationService urlValidationService,
                        ScanLimitProperties scanLimitProperties,
                        int maxAttempts,
                        boolean virtualThreadsEnabled,
                        ScanJobStore scanJobStore) {
        this(
                activeScanService,
                spiderScanService,
                ajaxSpiderService,
                urlValidationService,
                scanLimitProperties,
                maxAttempts,
                virtualThreadsEnabled,
                scanJobStore,
                new SingleNodeQueueLeadershipCoordinator()
        );
    }

    ScanJobQueueService(ActiveScanService activeScanService,
                        SpiderScanService spiderScanService,
                        UrlValidationService urlValidationService,
                        ScanLimitProperties scanLimitProperties,
                        int maxAttempts,
                        boolean virtualThreadsEnabled,
                        ScanJobStore scanJobStore,
                        QueueLeadershipCoordinator queueLeadershipCoordinator) {
        this(
                activeScanService,
                spiderScanService,
                null,
                urlValidationService,
                scanLimitProperties,
                maxAttempts,
                virtualThreadsEnabled,
                scanJobStore,
                queueLeadershipCoordinator
        );
    }

    ScanJobQueueService(ActiveScanService activeScanService,
                        SpiderScanService spiderScanService,
                        AjaxSpiderService ajaxSpiderService,
                        UrlValidationService urlValidationService,
                        ScanLimitProperties scanLimitProperties,
                        int maxAttempts,
                        boolean virtualThreadsEnabled,
                        ScanJobStore scanJobStore,
                        QueueLeadershipCoordinator queueLeadershipCoordinator) {
        this(
                activeScanService,
                spiderScanService,
                ajaxSpiderService,
                urlValidationService,
                scanLimitProperties,
                new RetryPolicy(maxAttempts, 0, 0, 1.0),
                new RetryPolicy(maxAttempts, 0, 0, 1.0),
                virtualThreadsEnabled,
                scanJobStore,
                queueLeadershipCoordinator
        );
    }

    ScanJobQueueService(ActiveScanService activeScanService,
                        SpiderScanService spiderScanService,
                        UrlValidationService urlValidationService,
                        ScanLimitProperties scanLimitProperties,
                        RetryPolicy activeRetryPolicy,
                        RetryPolicy spiderRetryPolicy,
                        boolean virtualThreadsEnabled,
                        ScanJobStore scanJobStore) {
        this(
                activeScanService,
                spiderScanService,
                null,
                urlValidationService,
                scanLimitProperties,
                activeRetryPolicy,
                spiderRetryPolicy,
                virtualThreadsEnabled,
                scanJobStore
        );
    }

    ScanJobQueueService(ActiveScanService activeScanService,
                        SpiderScanService spiderScanService,
                        AjaxSpiderService ajaxSpiderService,
                        UrlValidationService urlValidationService,
                        ScanLimitProperties scanLimitProperties,
                        RetryPolicy activeRetryPolicy,
                        RetryPolicy spiderRetryPolicy,
                        boolean virtualThreadsEnabled,
                        ScanJobStore scanJobStore) {
        this(
                activeScanService,
                spiderScanService,
                ajaxSpiderService,
                urlValidationService,
                scanLimitProperties,
                activeRetryPolicy,
                spiderRetryPolicy,
                virtualThreadsEnabled,
                scanJobStore,
                new SingleNodeQueueLeadershipCoordinator()
        );
    }

    ScanJobQueueService(ActiveScanService activeScanService,
                        SpiderScanService spiderScanService,
                        UrlValidationService urlValidationService,
                        ScanLimitProperties scanLimitProperties,
                        RetryPolicy activeRetryPolicy,
                        RetryPolicy spiderRetryPolicy,
                        boolean virtualThreadsEnabled,
                        ScanJobStore scanJobStore,
                        QueueLeadershipCoordinator queueLeadershipCoordinator) {
        this(
                activeScanService,
                spiderScanService,
                null,
                urlValidationService,
                scanLimitProperties,
                activeRetryPolicy,
                spiderRetryPolicy,
                virtualThreadsEnabled,
                scanJobStore,
                queueLeadershipCoordinator
        );
    }

    ScanJobQueueService(ActiveScanService activeScanService,
                        SpiderScanService spiderScanService,
                        AjaxSpiderService ajaxSpiderService,
                        UrlValidationService urlValidationService,
                        ScanLimitProperties scanLimitProperties,
                        RetryPolicy activeRetryPolicy,
                        RetryPolicy spiderRetryPolicy,
                        boolean virtualThreadsEnabled,
                        ScanJobStore scanJobStore,
                        QueueLeadershipCoordinator queueLeadershipCoordinator) {
        this(activeScanService, spiderScanService, ajaxSpiderService, null,
                urlValidationService, scanLimitProperties, activeRetryPolicy, spiderRetryPolicy,
                virtualThreadsEnabled, scanJobStore, queueLeadershipCoordinator);
    }

    ScanJobQueueService(ActiveScanService activeScanService,
                        SpiderScanService spiderScanService,
                        AjaxSpiderService ajaxSpiderService,
                        ClientSpiderService clientSpiderService,
                        UrlValidationService urlValidationService,
                        ScanLimitProperties scanLimitProperties,
                        RetryPolicy activeRetryPolicy,
                        RetryPolicy spiderRetryPolicy,
                        boolean virtualThreadsEnabled,
                        ScanJobStore scanJobStore,
                        QueueLeadershipCoordinator queueLeadershipCoordinator) {
        this.urlValidationService = urlValidationService;
        this.scanLimitProperties = scanLimitProperties;
        this.activeRetryPolicy = activeRetryPolicy.sanitized();
        this.spiderRetryPolicy = spiderRetryPolicy.sanitized();
        this.scanJobStore = Objects.requireNonNull(scanJobStore);
        this.queueLeadershipCoordinator = queueLeadershipCoordinator != null
                ? queueLeadershipCoordinator
                : new SingleNodeQueueLeadershipCoordinator();
        this.responseFormatter = new ScanJobResponseFormatter();
        ScanJobRuntimeExecutor runtimeExecutor = new ScanJobRuntimeExecutor(
                activeScanService,
                spiderScanService,
                ajaxSpiderService,
                clientSpiderService
        );
        this.dispatcher = ScanJobDispatcher.create(runtimeExecutor, virtualThreadsEnabled);
        this.workerNodeId = sanitizeWorkerNodeId(this.queueLeadershipCoordinator.nodeId());
        this.claimManager = new ScanJobClaimManager(this.scanJobStore, this.workerNodeId, ScanJobClaimMetrics.noop());
        this.resultApplier = new ScanJobResultApplier(
                this.scanJobStore,
                this.workerNodeId,
                this.claimManager,
                this.activeRetryPolicy,
                this.spiderRetryPolicy
        );

        log.info("Scan queue retry policy active={} spider={} workerNodeId={}",
                this.activeRetryPolicy,
                this.spiderRetryPolicy,
                this.workerNodeId);
    }

    @PreDestroy
    void shutdownExecutor() {
        if (launchSafety != null) {
            launchSafety.close();
        }
        dispatcher.close();
        queueLeadershipCoordinator.close();
    }

    public String queueActiveScan(
            String targetUrl,
            String recurse,
            String policy,
            String idempotencyKey
    ) {
        Map<String, String> parameters = targetParameters(targetUrl);
        parameters.put(PARAM_RECURSE, trimToDefault(recurse, "true"));
        parameters.put(PARAM_POLICY, trimToDefault(policy, ""));
        return submitQueuedScan(ScanJobType.ACTIVE_SCAN, parameters, idempotencyKey);
    }

    public String queueActiveScanAsUser(
            String contextId,
            String userId,
            String targetUrl,
            String recurse,
            String policy,
            String idempotencyKey
    ) {
        return queueActiveScanAsUser(contextId, userId, targetUrl, recurse, policy, idempotencyKey, null);
    }

    String queueActiveScanAsUser(String contextId, String userId, String targetUrl, String recurse, String policy,
                                 String idempotencyKey, String authSessionId) {
        Map<String, String> parameters = userScopedTargetParameters(contextId, userId, targetUrl);
        parameters.put(PARAM_RECURSE, trimToDefault(recurse, "true"));
        parameters.put(PARAM_POLICY, trimToDefault(policy, ""));
        return submitQueuedScan(ScanJobType.ACTIVE_SCAN_AS_USER, parameters, idempotencyKey, authSessionId);
    }

    public String queueSpiderScan(
            String targetUrl,
            String idempotencyKey
    ) {
        return submitQueuedScan(ScanJobType.SPIDER_SCAN, targetParameters(targetUrl), idempotencyKey);
    }

    public String queueAjaxSpiderScan(String targetUrl, String idempotencyKey) {
        return submitQueuedScan(ScanJobType.AJAX_SPIDER, targetParameters(targetUrl), idempotencyKey);
    }

    public String queueClientSpiderScan(String targetUrl, Integer maxDepth, String idempotencyKey) {
        return queueClientSpiderScan(targetUrl, maxDepth, null, null, idempotencyKey);
    }

    public String queueClientSpiderScan(String targetUrl, Integer maxDepth, String contextName,
                                        String userName, String idempotencyKey) {
        return queueClientSpiderScan(targetUrl, maxDepth, contextName, userName, idempotencyKey, null);
    }

    String queueClientSpiderScan(String targetUrl, Integer maxDepth, String contextName, String userName,
                                 String idempotencyKey, String authSessionId) {
        if (maxDepth != null && maxDepth < 0) {
            throw new IllegalArgumentException("Client Spider maxDepth must not be negative");
        }
        String normalizedContextName = normalizeBlankToNull(contextName);
        String normalizedUserName = normalizeBlankToNull(userName);
        if ((normalizedContextName == null) != (normalizedUserName == null)) {
            throw new IllegalArgumentException("Client Spider contextName and userName must be supplied together");
        }
        Map<String, String> parameters = targetParameters(targetUrl);
        if (maxDepth != null) {
            parameters.put(ScanJobParameterNames.MAX_DEPTH, maxDepth.toString());
        }
        if (normalizedContextName != null && normalizedUserName != null) {
            parameters.put(ScanJobParameterNames.CONTEXT_NAME, normalizedContextName);
            parameters.put(ScanJobParameterNames.USER_NAME, normalizedUserName);
        }
        return submitQueuedScan(ScanJobType.CLIENT_SPIDER, parameters, idempotencyKey, authSessionId);
    }

    public String queueSpiderScanAsUser(
            String contextId,
            String userId,
            String targetUrl,
            String maxChildren,
            String recurse,
            String subtreeOnly,
            String idempotencyKey
    ) {
        return queueSpiderScanAsUser(contextId, userId, targetUrl, maxChildren, recurse, subtreeOnly,
                idempotencyKey, null);
    }

    String queueSpiderScanAsUser(String contextId, String userId, String targetUrl, String maxChildren,
                                 String recurse, String subtreeOnly, String idempotencyKey, String authSessionId) {
        Map<String, String> parameters = userScopedTargetParameters(contextId, userId, targetUrl);
        parameters.put(PARAM_MAX_CHILDREN, trimToDefault(maxChildren, ""));
        parameters.put(PARAM_RECURSE, trimToDefault(recurse, "true"));
        parameters.put(PARAM_SUBTREE_ONLY, trimToDefault(subtreeOnly, "false"));
        return submitQueuedScan(ScanJobType.SPIDER_SCAN_AS_USER, parameters, idempotencyKey, authSessionId);
    }

    public String getScanJobStatus(
            String jobId
    ) {
        ScanJob job = loadVisibleJob(requireText(jobId, "jobId"));
        return statusResponse(job, loadObservation(job));
    }

    private String statusResponse(ScanJob job, ScanEngineObservation observation) {
        Instant now = Instant.now();
        job = reconcileTerminalStop(job, observation, now);
        if (job.awaitsCompanionSettlement() && observation != null && observation.isTerminal() && launchSafety != null) {
            Optional<ScanJob> settled = launchSafety.trySettleFromObservation(job, observation, now);
            if (settled.isPresent()) {
                job = settled.get();
                applyCommittedStoredJobs(scanJobStore.listUnfinished());
            } else if (job.canSettleFromCompanion(observation)) {
                // Another pod may have resolved this version between our status read and the row lock.
                job = loadVisibleJob(job.getId());
                observation = loadObservation(job);
            }
        }
        String reportStatus;
        if (job.hasDatabaseReport()) {
            reportStatus = databaseReports == null ? "TEMPORARILY_UNAVAILABLE" : databaseReports.status(job);
        } else {
            reportStatus = PostgresRetainedReports.skippedStatus(job);
        }
        return responseFormatter.formatJobDetail(job, job.getQueuePosition(), now, observation, reportStatus);
    }

    private ScanEngineObservation loadObservation(ScanJob job) {
        return job.hasObservationRun() ? scanJobStore.loadEngineObservation(job).orElse(null) : null;
    }

    private ScanJob reconcileTerminalStop(ScanJob job) {
        if (!job.hasObservationRun() || !job.getStatus().isTerminal()) return job;
        return reconcileTerminalStop(job, scanJobStore.loadEngineObservation(job).orElse(null), Instant.now());
    }

    private ScanJob reconcileTerminalStop(ScanJob job, ScanEngineObservation observation, Instant now) {
        if (!job.needsStopCorrection(observation, now)) return job;
        // Earlier versions could persist success before the terminal sample arrived. Check
        // the exact receipt again under lock without reopening the run or moving its end time.
        var attempt = job.getLaunchAttempt();
        return scanJobStore.updateLaunchAttempt(job.getId(), attempt.id(), attempt.resolutionVersion(),
                        locked -> locked.correctObservedStop(observation, now))
                .orElseThrow(() -> new IllegalStateException("Job receipt changed. Retry with the original operation ID"));
    }

    ScanJob completedReportJob(String jobId) {
        String id = requireText(jobId, "jobId");
        ScanJob job = requireWorkspaceAccess(id, scanJobStore.loadStrict(id)
                .filter(stored -> Objects.equals(stored.getRequesterId(), resolveRequesterId()))
                .orElse(null));
        job = reconcileTerminalStop(job);
        if (!job.getType().isActiveFamily() || job.getStatus() != ScanJobStatus.SUCCEEDED
                || job.getCompletedAt() == null || job.getCancelRequestedAt() != null || job.trackingWasLost()) {
            throw new IllegalStateException("A retained report requires a successfully completed active scan");
        }
        ScanJob.LaunchAttempt attempt = job.getLaunchAttempt();
        if (attempt == null || "legacy-unverified".equals(attempt.controllerId())
                || !isCanonicalScanId(job.getZapScanId())) {
            throw new IllegalStateException("Retained report unavailable for this operation: missing verified launch receipt");
        }
        return job;
    }

    private static boolean isCanonicalScanId(String value) {
        try {
            int id = Integer.parseInt(value);
            return id >= 0 && Integer.toString(id).equals(value);
        } catch (NumberFormatException _) {
            return false;
        }
    }

    /** Prefer a verified result for lost tracking, otherwise record the authorized confirmation locally. */
    public String confirmTrackingLostStopped(String jobId, String launchAttemptId, long expectedResolutionVersion,
                                             String operatorId, String reason) {
        String id = requireText(jobId, "jobId");
        String attempt = requireText(launchAttemptId, "launchAttemptId");
        ScanJob visible = requireWorkspaceAccess(id, scanJobStore.loadStrict(id).orElse(null));
        if (!visible.isReconcilableHold()) {
            throw new IllegalStateException(
                    "Only a TRACKING_LOST or START_OUTCOME_UNKNOWN job can be confirmed stopped");
        }
        ScanJob resolved = requireLaunchSafety().confirmTrackingLostStopped(id, attempt, expectedResolutionVersion,
                new ScanJob.StopConfirmation(operatorId, reason), job -> requireWorkspaceAccess(id, job));
        return responseFormatter.formatJobDetail(resolved, resolved.getQueuePosition(), Instant.now());
    }

    private ScanJob requireWorkspaceAccess(String id, ScanJob job) {
        if (job == null || !inCurrentWorkspace(job)
                || (scanJobAccessBoundary != null && !scanJobAccessBoundary.canCurrentRequesterAccess(job))) {
            throw jobNotFound(id);
        }
        return job;
    }

    /**
     * Return the retained job history for diagnostics.
     */
    public List<ScanJob> listJobsSnapshot() {
        return scanJobStore.list().stream()
                .sorted(Comparator.comparing(ScanJob::getCreatedAt).thenComparing(ScanJob::getId))
                .toList();
    }

    public String cancelScanJob(
            String jobId
    ) {
        String normalizedJobId = requireText(jobId, "jobId");
        ScanJob stored = loadVisibleJob(normalizedJobId);
        if (stored.getStatus().isTerminal()) {
            return alreadyTerminalResponse(stored);
        }
        if (stored.getStatus() == ScanJobStatus.RUNNING && stored.hasBoundRunForStop()
                && !stored.hasLiveClaim(Instant.now()) && requireLaunchSafety().isForeignLaunch(stored)) {
            // The caller can arrive before the next queue tick. Fence the expired owner first.
            launchSafety.refreshHolds();
        }
        CancelDecision[] decision = new CancelDecision[1];
        List<ScanJob> committedJobs = updateQueueState(currentState -> {
            ScanJob job = currentState.jobs().get(normalizedJobId);
            // A competing worker may have finished the job. Recompute on every transaction retry.
            decision[0] = job == null ? new CancelDecision(CancelAction.ALREADY_TERMINAL)
                    : cancelLockedJob(requireVisibleJob(normalizedJobId, job), currentState);
            return currentState;
        });
        applyCommittedStoredJobs(committedJobs);
        CancelDecision committed = decision[0];
        return switch (committed.action()) {
            case ALREADY_TERMINAL -> {
                ScanJob job = loadVisibleJob(normalizedJobId);
                if (!job.getStatus().isTerminal()) {
                    throw new IllegalStateException("Scan job changed during cancellation; check its current status");
                }
                yield alreadyTerminalResponse(job);
            }
            // Reuse the verified sample. Held receipts still go through the ownership checks after commit.
            case OBSERVED_END -> statusResponse(loadVisibleJob(normalizedJobId), committed.observedEnd());
            case STOP_UNAVAILABLE -> getScanJobStatus(normalizedJobId);
            case COMPANION_STOP -> {
                requireLaunchSafety().processObservedCrawlStop(loadVisibleJob(normalizedJobId));
                yield getScanJobStatus(normalizedJobId);
            }
            case CHECK_STATUS -> {
                processQueue();
                yield getScanJobStatus(normalizedJobId);
            }
            case CANCELLED_QUEUED -> {
                processQueue();
                // Only return the committed cancellation. A stop-only caller cannot request full job details.
                yield "Job ID: " + normalizedJobId + "\nStatus: CANCELLED\nOutcome: CANCELLED";
            }
        };
    }

    private enum CancelAction { ALREADY_TERMINAL, OBSERVED_END, STOP_UNAVAILABLE, COMPANION_STOP, CHECK_STATUS, CANCELLED_QUEUED }

    private record CancelDecision(CancelAction action, ScanEngineObservation observedEnd) {
        CancelDecision(CancelAction action) { this(action, null); }
    }

    private CancelDecision cancelLockedJob(ScanJob job, ScanJobQueueState state) {
        if (job.getStatus() == ScanJobStatus.TRACKING_LOST) {
            // Never arm a deferred stop from a missing, stale or replaced run. The status
            // read can still reconcile a verified terminal result from the original receipt.
            if (!job.hasBoundRunForStop() || scanJobStore.loadEngineObservationStrict(job)
                    .filter(sample -> sample.isCurrentRunningFor(job, Instant.now(), ScanEngineObservation.DEFAULT_STALE_AFTER))
                    .isEmpty()) {
                return new CancelDecision(CancelAction.STOP_UNAVAILABLE);
            }
        }

        // Order the decision by what is visible under the job lock, not by comparing host clocks.
        // A pending request may have caused the observed stop and still needs confirmation.
        if (job.hasObservationRun() && !job.isCancellationPending()
                && (job.getStatus() == ScanJobStatus.RUNNING || job.getStatus() == ScanJobStatus.START_OUTCOME_UNKNOWN)) {
            ScanEngineObservation sample = scanJobStore.loadEngineObservationStrict(job).orElse(null);
            if (sample != null && sample.matches(job) && job.followsCrawlStop(sample)
                    && !sample.hasFutureTimestamp(Instant.now())) {
                if (job.canSettleFromCompanion(sample)) {
                    return new CancelDecision(CancelAction.OBSERVED_END, sample);
                }
                if (sample.engineState() == ScanEngineObservation.EngineState.STOPPED_OUTCOME_UNKNOWN) {
                    if (job.getStatus() == ScanJobStatus.RUNNING) {
                        job.markStopped(sample.progressPercent());
                    }
                    return new CancelDecision(CancelAction.OBSERVED_END, sample);
                }
                if (sample.engineState() == ScanEngineObservation.EngineState.FINISHED
                        && !job.getType().hasUnconfirmedNativeStop()) {
                    if (job.getStatus() == ScanJobStatus.RUNNING) job.markSucceeded(100);
                    return new CancelDecision(CancelAction.OBSERVED_END, sample);
                }
            }
        }

        Instant now = Instant.now();
        // A lost start reply may still arrive. Preserve cancellation intent via the unresolved
        // launch path below, without trying to stop anything until that receipt is verified.
        if (job.needsObservedStop()) {
            if (!job.hasBoundRunForStop()) return new CancelDecision(CancelAction.STOP_UNAVAILABLE);
            job.requestCancellation(now, now.plus(cancelMaxWait));
            return new CancelDecision(CancelAction.COMPANION_STOP);
        }
        if (job.hasUnresolvedLaunch()
                || (job.getType() == ScanJobType.AJAX_SPIDER
                && (job.getStatus() == ScanJobStatus.RUNNING
                || (job.getStatus() == ScanJobStatus.QUEUED
                && (job.hasLiveClaim(now) || job.isCancellationRequested()))))) {
            job.requestCancellation(now, now.plus(cancelMaxWait));
            return new CancelDecision(CancelAction.CHECK_STATUS);
        }
        if (job.getStatus() == ScanJobStatus.QUEUED) {
            state.queuedJobIds().remove(job.getId());
            job.markCancelled();
            return new CancelDecision(CancelAction.CANCELLED_QUEUED);
        }
        throw new IllegalStateException("Unexpected unfinished job status during cancellation: " + job.getStatus());
    }

    /**
     * Reserve eligible jobs together. Workers persist their results independently.
     */
    @Scheduled(fixedDelayString = "${zap.scan.queue.dispatch-interval-ms:5000}")
    public void processQueue() {
        dispatchReadyJobs(null);
    }

    private Map<String, CompletableFuture<Void>> dispatchReadyJobs(String waitForStartId) {
        requireLaunchSafety();
        observeLeadership();
        launchSafety.refreshHolds();
        restoreStateFromStore(false);
        Instant now = Instant.now();
        // Also cover a request that arrived before the previous owner's lease expired.
        snapshotJobsForClaimObservation().stream().filter(ScanJob::isCancellationPending)
                .forEach(launchSafety::processObservedCrawlStop);
        processAjaxCancellations(now);
        now = Instant.now();
        expireEngineBusyWaits(now);
        Instant claimUntil = now.plusMillis(claimLeaseMs);
        claimManager.renewInFlightClaims(now, claimUntil);

        boolean admissionFenced = launchSafety.admissionFenced();
        ScanJobWorkPlan workPlan = claimManager.claimWork(
                snapshotJobsForClaimObservation(),
                admissionFenced ? 0 : scanLimitProperties.getMaxConcurrentActiveScans(),
                admissionFenced ? 0 : scanLimitProperties.getMaxConcurrentSpiderScans(),
                now,
                claimUntil
        );
        var completions = dispatcher.dispatch(workPlan, resultApplier, claimUntil);
        applyCommittedStoredJobs(scanJobStore.listUnfinished());
        // An enqueue reply can include its own native receipt. A scheduled tick waits for no worker.
        if (waitForStartId != null && workPlan.startTargets().stream()
                .anyMatch(start -> waitForStartId.equals(start.jobId()))) {
            awaitCompletion(completions.get(waitForStartId));
        }
        return completions;
    }

    private static void awaitCompletion(CompletableFuture<Void> completion) {
        try {
            completion.join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw failure;
        }
    }

    private ScanJobLaunchSafety requireLaunchSafety() {
        return Objects.requireNonNull(launchSafety, "Queued execution requires configured launch safety");
    }

    private void processAjaxCancellations(Instant now) {
        List<ScanJob> pending = snapshotJobsForClaimObservation().stream()
                .filter(job -> job.getType() == ScanJobType.AJAX_SPIDER && job.isCancellationPending())
                .filter(job -> !job.hasUnresolvedLaunch())
                .toList();
        for (ScanJob candidate : pending) {
            if (!now.isBefore(candidate.getCancelDeadlineAt())) {
                updateAjaxCancellation(candidate, job -> job.recordCancellationFailure(cancellationUnconfirmed()));
                continue;
            }
            if (now.isBefore(candidate.getCancelNextAttemptAt())) {
                continue;
            }
            // The same gate protects direct and queued AJAX starts on every worker. Keep it
            // until the stop call returns: a timed-out future must never become a late global stop.
            scanJobStore.tryWithAjaxLifecycleLock(currentJobs -> {
                ScanJob current = currentJobs.stream()
                        .filter(job -> candidate.getId().equals(job.getId()))
                        .findFirst().orElse(null);
                Instant attemptAt = Instant.now();
                if (!sameCancellation(candidate, current) || !current.isCancellationPending()
                        || launchSafety.isForeignLaunch(current)
                        || attemptAt.isBefore(current.getCancelNextAttemptAt())
                        || !attemptAt.isBefore(current.getCancelDeadlineAt())
                        || !hasText(current.getZapScanId())
                        || (current.getStatus() == ScanJobStatus.QUEUED && current.hasLiveClaim(attemptAt))) {
                    return false;
                }
                boolean conflictingOwner = currentJobs.stream()
                        .filter(job -> !job.getId().equals(current.getId()))
                        .filter(job -> job.getType() == ScanJobType.AJAX_SPIDER && !job.getStatus().isTerminal())
                        .anyMatch(job -> job.getStatus() == ScanJobStatus.RUNNING
                                || job.hasUnresolvedLaunch()
                                || job.isCancellationRequested() || job.hasLiveClaim(attemptAt));
                if (conflictingOwner) {
                    return false;
                }
                ScanJob expected = claimManager.copyJobs(List.of(current)).iterator().next();
                RuntimeException stopFailure = null;
                try {
                    dispatcher.executeStopRequest(ScanJobStopRequest.owned(current));
                } catch (RuntimeException e) {
                    stopFailure = e;
                }
                Instant finishedAt = Instant.now();
                RuntimeException failure = stopFailure;
                updateAjaxCancellation(expected, job -> applyCancellationResult(job, failure, finishedAt));
                return true;
            });
        }
    }

    private void applyCancellationResult(ScanJob job, RuntimeException failure, Instant finishedAt) {
        // The old AJAX container may have exited while its stop request was in flight.
        if (job.hasObservationRun()) {
            var read = scanJobStore.readForReconciliation(job);
            if (read.sample() != null && read.sample().engineState() == ScanEngineObservation.EngineState.INTERRUPTED
                    && job.applyCompanionObservation(read.sample(), read.readAt())) return;
        }
        if (failure == null) {
            job.markCancelled();
            return;
        }
        Instant retryAt = finishedAt.plusMillis(policyFor(job.getType()).computeDelayMs(job.getCancelAttemptCount() + 1));
        boolean expired = !finishedAt.isBefore(job.getCancelDeadlineAt());
        Instant next = expired ? null : (retryAt.isAfter(job.getCancelDeadlineAt()) ? job.getCancelDeadlineAt() : retryAt);
        job.scheduleCancellationRetry(next, expired ? cancellationUnconfirmed()
                : "Cancellation pending; ZAP stop request failed: " + failure.getMessage());
    }

    private void updateAjaxCancellation(ScanJob expected, java.util.function.Consumer<ScanJob> update) {
        List<ScanJob> committed = updateQueueState(state -> {
            ScanJob current = state.jobs().get(expected.getId());
            if (sameCancellation(expected, current)) {
                update.accept(current);
                if (current.getStatus().isTerminal()) {
                    state.queuedJobIds().remove(current.getId());
                }
            }
            return state;
        });
        applyCommittedStoredJobs(committed);
    }

    private boolean sameCancellation(ScanJob expected, ScanJob current) {
        return current != null && current.isCancellationRequested()
                && Objects.equals(expected.getCancelRequestedAt(), current.getCancelRequestedAt())
                && Objects.equals(expected.getCancelDeadlineAt(), current.getCancelDeadlineAt())
                && Objects.equals(expected.getZapScanId(), current.getZapScanId())
                && Objects.equals(expected.getLaunchAttempt(), current.getLaunchAttempt());
    }

    private String cancellationUnconfirmed() {
        return "Unable to confirm cancellation; the scan may still be running. "
                + "Automatic stop retries ended. Request cancellation again to retry.";
    }

    ScanJob getJobForTesting(String jobId) {
        return scanJobStore.load(jobId).orElse(null);
    }

    private void expireEngineBusyWaits(Instant now) {
        if (snapshotJobsForClaimObservation().stream().noneMatch(job -> busyWaitExpired(job, now))) {
            return;
        }
        List<ScanJob> committedJobs = updateQueueState(state -> {
            for (ScanJob job : state.jobs().values()) {
                if (busyWaitExpired(job, now)) {
                    job.markFailed("Engine busy wait timed out after " + engineBusyMaxWait.toMillis()
                            + " ms: " + job.getLastError());
                    state.queuedJobIds().remove(job.getId());
                }
            }
            return state;
        });
        applyCommittedStoredJobs(committedJobs);
    }

    private boolean busyWaitExpired(ScanJob job, Instant now) {
        return job.getStatus() == ScanJobStatus.QUEUED
                && !job.isCancellationRequested()
                && job.getBusyWaitStartedAt() != null
                && !job.hasLiveClaim(now)
                && !now.isBefore(job.getBusyWaitStartedAt().plus(engineBusyMaxWait));
    }

    void processQueueOnceForTesting() {
        var submitted = dispatchReadyJobs(null).values();
        awaitCompletion(CompletableFuture.allOf(submitted.toArray(CompletableFuture<?>[]::new)));
    }

    /**
     * Continue evaluating optional coordinator leadership for observability only.
     */
    private void observeLeadership() {
        LeadershipDecision leadershipDecision = queueLeadershipCoordinator.evaluateLeadership();
        if (leadershipDecision.acquiredLeadership()) {
            log.info("Queue maintenance leadership acquired on node {}. Normal scan dispatch now uses durable job claims.",
                    workerNodeId);
        }
        if (leadershipDecision.lostLeadership()) {
            log.warn("Queue maintenance leadership lost on node {}. Claim-based dispatch remains active on all replicas.",
                    workerNodeId);
        }
    }

    /**
     * Restore in-memory queue state from durable storage with normalization.
     */
    private void restoreStateFromStore() {
        restoreStateFromStore(true);
    }

    private void restoreStateFromStore(boolean verbose) {
        List<ScanJob> persistedJobs = scanJobStore.listUnfinished();

        ScanJobQueueState normalizedState = queueStateNormalizer.normalize(persistedJobs);
        int repairedRunningJobs = 0;
        if (normalizedState.normalized()) {
            // The initial read only detects repair work. Re-read under the store's
            // transaction lock so repair cannot overwrite a peer's accepted start or claim.
            int[] repairCount = new int[1];
            List<ScanJob> committedJobs = updateQueueState(currentState -> {
                repairCount[0] = currentState.repairedRunningJobs();
                return currentState;
            });
            normalizedState = queueStateNormalizer.normalize(committedJobs);
            repairedRunningJobs = repairCount[0];
        }

        queueLock.lock();
        try {
            applyNormalizedStateLocked(normalizedState, Instant.now());
        } finally {
            queueLock.unlock();
        }

        if (repairedRunningJobs > 0) {
            log.warn("Repaired {} restored RUNNING jobs missing ZAP scan IDs", repairedRunningJobs);
        }
        if (verbose) {
            log.info(
                    "Restored {} unfinished scan jobs (queue depth {})",
                    normalizedState.jobs().size(),
                    normalizedState.queuedJobIds().size()
            );
        }
    }

    /**
     * Create a new queued job and trigger dispatch loop.
     */
    private AdmittedJob enqueueJob(ScanJobType type, Map<String, String> parameters, String idempotencyKey,
                                   String authSessionId) {
        String requesterId = resolveRequesterId();
        String normalizedIdempotencyKey = normalizeIdempotencyKey(idempotencyKey);
        ScanJob candidate = new ScanJob(
                UUID.randomUUID().toString(),
                type,
                parameters,
                Instant.now(),
                policyFor(type).maxAttempts(),
                requesterId,
                normalizedIdempotencyKey
        );

        // A replay is a read. Do not require a healthy local primary or overwrite the winner's intent.
        if (normalizedIdempotencyKey != null) {
            var existing = scanJobStore.loadByRequesterAndIdempotencyKey(requesterId, normalizedIdempotencyKey);
            if (existing.isPresent()) return replay(existing.get(), candidate, authSessionId);
        }
        // Resolve identity outside the SQL transaction. Admission still serializes concurrent writers.
        try {
            candidate.restoreRoutingIntent(requireLaunchSafety().resolveRouting(candidate,
                    resolveCurrentWorkspaceId(), authSessionId));
        } catch (RuntimeException failure) {
            if (normalizedIdempotencyKey != null) {
                var winner = scanJobStore.loadByRequesterAndIdempotencyKey(requesterId, normalizedIdempotencyKey);
                if (winner.isPresent()) return replay(winner.get(), candidate, authSessionId);
            }
            throw failure;
        }
        ScanJob admitted = scanJobStore.admitQueuedJob(candidate);
        if (!candidate.getId().equals(admitted.getId())) return replay(admitted, candidate, authSessionId);

        log.info("Enqueued scan job {} ({})", admitted.getId(), type);
        dispatchReadyJobs(admitted.getId());
        return new AdmittedJob(scanJobStore.load(admitted.getId()).orElse(admitted), false);
    }

    private String submitQueuedScan(ScanJobType type, Map<String, String> parameters, String idempotencyKey) {
        return submitQueuedScan(type, parameters, idempotencyKey, null);
    }

    private String submitQueuedScan(ScanJobType type, Map<String, String> parameters, String idempotencyKey,
                                    String authSessionId) {
        requireLaunchSafety();
        AdmittedJob admission = enqueueJob(type, parameters, idempotencyKey, authSessionId);
        ScanEngineObservation observation = loadObservation(admission.job());
        Instant now = Instant.now();
        ScanJob job = reconcileTerminalStop(admission.job(), observation, now);
        return responseFormatter.formatSubmission(job, admission.idempotentReplay(), now, observation);
    }

    private String alreadyTerminalResponse(ScanJob job) {
        ScanEngineObservation observation = loadObservation(job);
        Instant now = Instant.now();
        job = reconcileTerminalStop(job, observation, now);
        return responseFormatter.formatAlreadyTerminal(job, now, observation);
    }

    private ScanJob loadVisibleJob(String jobId) {
        ScanJob job = scanJobStore.loadStrict(jobId).orElseThrow(() -> jobNotFound(jobId));
        return requireVisibleJob(jobId, job);
    }

    private ScanJob requireVisibleJob(String jobId, ScanJob job) {
        if (!canCurrentRequesterAccess(job)) {
            throw jobNotFound(jobId);
        }
        return job;
    }

    private static IllegalArgumentException jobNotFound(String jobId) {
        // Missing and inaccessible jobs must be indistinguishable to the caller.
        return new IllegalArgumentException("No scan job found for ID: " + jobId);
    }

    private boolean canCurrentRequesterAccess(ScanJob job) {
        if (job == null || (job.getRoutingIntent() != null
                && !job.getRoutingIntent().workspaceId().equals(resolveCurrentWorkspaceId()))) {
            return false;
        }
        if (scanJobAccessBoundary != null) {
            return scanJobAccessBoundary.canCurrentRequesterAccess(job);
        }
        return inCurrentWorkspace(job);
    }

    private boolean inCurrentWorkspace(ScanJob job) {
        String workspace = resolveCurrentWorkspaceId();
        return workspace.equals(resolveWorkspaceId(job.getRequesterId()))
                && (job.getRoutingIntent() == null || workspace.equals(job.getRoutingIntent().workspaceId()));
    }

    private AdmittedJob replay(ScanJob existingJob, ScanJob requestedJob, String authSessionId) {
        if (!Objects.equals(existingJob.getRequesterId(), requestedJob.getRequesterId())
                || !canCurrentRequesterAccess(existingJob)) {
            throw new IllegalArgumentException("No accessible scan job for this idempotency key");
        }
        ScanJob.RoutingIntent intent = existingJob.getRoutingIntent();
        String originalAuth = intent == null || intent.authSessionId() == null ? null : intent.authSessionId().toString();
        if (!Objects.equals(originalAuth, authSessionId) || existingJob.getType() != requestedJob.getType()
                || !existingJob.getParameters().equals(requestedJob.getParameters())) {
            throw new IllegalStateException(
                    "Idempotency key '" + requestedJob.getIdempotencyKey()
                            + "' has already been used for a different queued scan request."
            );
        }
        return new AdmittedJob(existingJob, true);
    }

    private void applyNormalizedStateLocked(ScanJobQueueState state, Instant now) {
        unfinishedJobs = List.copyOf(state.jobs().values());
        queueStateMetrics.refresh(unfinishedJobs, now);

        // This view can be older than live dispatch work. Only dispatch results
        // release in-flight IDs; refreshing durable state must not discard them.
    }

    private List<ScanJob> updateQueueState(UnaryOperator<ScanJobQueueState> mutator) {
        return scanJobStore.updateUnfinished(currentJobs -> {
            ScanJobQueueState currentState = queueStateNormalizer.normalize(currentJobs);
            ScanJobQueueState mutatedState = mutator.apply(currentState);
            ScanJobQueueState effectiveState = mutatedState != null ? mutatedState : currentState;
            return queueStateNormalizer.storedJobsOf(effectiveState.jobs(), effectiveState.queuedJobIds());
        });
    }

    private void applyCommittedStoredJobs(List<ScanJob> committedJobs) {
        queueLock.lock();
        try {
            applyNormalizedStateLocked(queueStateNormalizer.normalize(committedJobs), Instant.now());
        } finally {
            queueLock.unlock();
        }
    }

    private List<ScanJob> snapshotJobsForClaimObservation() {
        queueLock.lock();
        try {
            return new ArrayList<>(claimManager.copyJobs(unfinishedJobs));
        } finally {
            queueLock.unlock();
        }
    }

    /**
     * Normalize blank strings to null for optional API parameters.
     */
    private String normalizeBlankToNull(String value) {
        if (!hasText(value)) {
            return null;
        }
        return value.trim();
    }

    private String normalizeIdempotencyKey(String value) {
        String normalized = normalizeBlankToNull(value);
        if (normalized == null) {
            return null;
        }
        if (normalized.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new IllegalArgumentException(
                    PARAM_IDEMPOTENCY_KEY + " must be " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters or fewer"
            );
        }
        return normalized;
    }

    private String resolveRequesterId() {
        if (clientWorkspaceResolver == null) {
            return DEFAULT_REQUESTER_ID;
        }
        return clientWorkspaceResolver.resolveCurrentClientId();
    }

    private String resolveCurrentWorkspaceId() {
        if (clientWorkspaceResolver == null) {
            return resolveWorkspaceId(resolveRequesterId());
        }
        return normalizeWorkspaceId(clientWorkspaceResolver.resolveCurrentWorkspaceId());
    }

    private String resolveWorkspaceId(String requesterId) {
        if (clientWorkspaceResolver == null) {
            return normalizeWorkspaceId(requesterId);
        }
        return normalizeWorkspaceId(clientWorkspaceResolver.resolveWorkspaceId(requesterId));
    }

    private String normalizeWorkspaceId(String value) {
        if (!hasText(value)) {
            return DEFAULT_REQUESTER_ID;
        }
        return value.trim();
    }

    /**
     * Resolve retry policy by scan family.
     */
    private ScanJobRetryPolicy policyFor(ScanJobType type) {
        if (type.isActiveFamily()) {
            return activeRetryPolicy;
        }
        return spiderRetryPolicy;
    }

    private String sanitizeWorkerNodeId(String workerNodeId) {
        if (!hasText(workerNodeId)) {
            return "mcp-zap-node";
        }
        return workerNodeId.trim();
    }

    private long sanitizeClaimLeaseMs(long claimLeaseMs) {
        return Math.max(5000L, claimLeaseMs);
    }

    private Map<String, String> targetParameters(String targetUrl) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put(PARAM_TARGET_URL, normalizeTargetUrl(targetUrl));
        return parameters;
    }

    private Map<String, String> userScopedTargetParameters(String contextId, String userId, String targetUrl) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put(PARAM_CONTEXT_ID, requireText(contextId, PARAM_CONTEXT_ID));
        parameters.put(PARAM_USER_ID, requireText(userId, PARAM_USER_ID));
        parameters.put(PARAM_TARGET_URL, normalizeTargetUrl(targetUrl));
        return parameters;
    }

    private String normalizeTargetUrl(String targetUrl) {
        String normalizedTarget = requireText(targetUrl, PARAM_TARGET_URL);
        urlValidationService.validateUrl(normalizedTarget);
        return normalizedTarget;
    }

    private String trimToDefault(String value, String defaultValue) {
        return hasText(value) ? value.trim() : defaultValue;
    }

    /**
     * Require non-empty text and return trimmed value.
     */
    private String requireText(String value, String fieldName) {
        if (!hasText(value)) {
            throw new IllegalArgumentException(fieldName + " cannot be null or blank");
        }
        return value.trim();
    }

    /**
     * Check whether a value contains non-whitespace text.
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private record AdmittedJob(ScanJob job, boolean idempotentReplay) {
    }

    static final class RetryPolicy extends ScanJobRetryPolicy {
        RetryPolicy(int maxAttempts, long initialBackoffMs, long maxBackoffMs, double multiplier) {
            super(maxAttempts, initialBackoffMs, maxBackoffMs, multiplier);
        }
    }

    private static final class QueueStateMetrics {
        private final Map<ScanJobStatus, AtomicInteger> jobStatusGauges;
        private final AtomicInteger activeClaimsGauge;
        private final AtomicInteger expiredClaimsGauge;

        private QueueStateMetrics(Map<ScanJobStatus, AtomicInteger> jobStatusGauges,
                                  AtomicInteger activeClaimsGauge,
                                  AtomicInteger expiredClaimsGauge) {
            this.jobStatusGauges = jobStatusGauges;
            this.activeClaimsGauge = activeClaimsGauge;
            this.expiredClaimsGauge = expiredClaimsGauge;
        }

        static QueueStateMetrics create(MeterRegistry meterRegistry, ScanJobStore store) {
            if (meterRegistry == null) {
                return noop();
            }

            Map<ScanJobStatus, AtomicInteger> statusGauges = new LinkedHashMap<>();
            for (ScanJobStatus status : ScanJobStatus.values()) {
                var tags = List.of(io.micrometer.core.instrument.Tag.of("status", status.name().toLowerCase(Locale.ROOT)));
                if (status.isTerminal()) {
                    // Read retained totals on metrics collection, outside the dispatch cycle.
                    meterRegistry.gauge("mcp.zap.queue.jobs", tags, store, db -> db.countByStatus(status));
                    continue;
                }
                AtomicInteger gauge = meterRegistry.gauge("mcp.zap.queue.jobs", tags, new AtomicInteger(0));
                statusGauges.put(status, gauge);
            }

            AtomicInteger activeClaimsGauge = meterRegistry.gauge(
                    "mcp.zap.queue.claims",
                    List.of(io.micrometer.core.instrument.Tag.of("state", "active")),
                    new AtomicInteger(0)
            );
            AtomicInteger expiredClaimsGauge = meterRegistry.gauge(
                    "mcp.zap.queue.claims",
                    List.of(io.micrometer.core.instrument.Tag.of("state", "expired")),
                    new AtomicInteger(0)
            );
            return new QueueStateMetrics(statusGauges, activeClaimsGauge, expiredClaimsGauge);
        }

        static QueueStateMetrics noop() {
            return new QueueStateMetrics(Map.of(), null, null);
        }

        void refresh(Iterable<ScanJob> jobs, Instant now) {
            if (jobStatusGauges.isEmpty()) {
                return;
            }

            Map<ScanJobStatus, Integer> counts = new LinkedHashMap<>();
            for (ScanJobStatus status : ScanJobStatus.values()) {
                counts.put(status, 0);
            }

            int activeClaims = 0;
            int expiredClaims = 0;
            for (ScanJob job : jobs) {
                if (job == null || job.getStatus() == null) {
                    continue;
                }
                counts.computeIfPresent(job.getStatus(), (status, count) -> count + 1);
                if (job.getClaimExpiresAt() != null) {
                    if (job.claimExpiredAt(now)) {
                        expiredClaims++;
                    } else {
                        activeClaims++;
                    }
                }
            }

            for (Map.Entry<ScanJobStatus, AtomicInteger> entry : jobStatusGauges.entrySet()) {
                entry.getValue().set(counts.getOrDefault(entry.getKey(), 0));
            }
            if (activeClaimsGauge != null) {
                activeClaimsGauge.set(activeClaims);
            }
            if (expiredClaimsGauge != null) {
                expiredClaimsGauge.set(expiredClaims);
            }
        }
    }
}
