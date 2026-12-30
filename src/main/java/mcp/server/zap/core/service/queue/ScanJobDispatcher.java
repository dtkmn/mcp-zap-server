package mcp.server.zap.core.service.queue;

import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.exception.QueueRoutingException;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineBusyException;
import mcp.server.zap.core.gateway.ScanTrackingLostException;
import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;
import mcp.server.zap.core.model.ScanJobType;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
public class ScanJobDispatcher implements AutoCloseable {
    private static final AtomicInteger PLATFORM_THREAD_COUNTER = new AtomicInteger(0);
    private static final int SHUTDOWN_GRACE_SECONDS = 5;

    private final ScanJobRuntimeExecutor runtimeExecutor;
    private final ExecutorService ioExecutor;
    private ScanJobLaunchSafety launchSafety;

    public void setLaunchSafety(ScanJobLaunchSafety launchSafety) {
        if (this.launchSafety != null) throw new IllegalStateException("Launch safety is already configured");
        this.launchSafety = Objects.requireNonNull(launchSafety);
    }

    public ScanJobDispatcher(ScanJobRuntimeExecutor runtimeExecutor, ExecutorService ioExecutor) {
        this.runtimeExecutor = Objects.requireNonNull(runtimeExecutor);
        this.ioExecutor = Objects.requireNonNull(ioExecutor);
    }

    public static ScanJobDispatcher create(ScanJobRuntimeExecutor runtimeExecutor, boolean virtualThreadsEnabled) {
        if (virtualThreadsEnabled) {
            log.info("Scan queue IO dispatcher initialized with virtual threads");
            return new ScanJobDispatcher(runtimeExecutor, Executors.newVirtualThreadPerTaskExecutor());
        }
        ExecutorService executor = Executors.newCachedThreadPool(task -> {
            Thread t = new Thread(task);
            t.setDaemon(true);
            t.setName("scan-queue-io-" + PLATFORM_THREAD_COUNTER.incrementAndGet());
            return t;
        });
        log.info("Scan queue IO dispatcher initialized with cached platform thread pool");
        return new ScanJobDispatcher(runtimeExecutor, executor);
    }

    private ScanJobLaunchSafety requireLaunchSafety() {
        return Objects.requireNonNull(launchSafety, "Queued execution requires configured launch safety");
    }

    /** Returns a completion per job. A completion includes its fenced store update and claim-marker release. */
    public Map<String, CompletableFuture<Void>> dispatch(ScanJobWorkPlan workPlan, ScanJobResultApplier applier,
                                                          Instant claimUntil) {
        ScanJobLaunchSafety safety = requireLaunchSafety();
        Map<String, CompletableFuture<Void>> completions = new LinkedHashMap<>();
        for (ScanJobPollTarget target : workPlan.pollTargets()) {
            completions.put(target.jobId(), submit(target.jobId(), () -> {
                ScanJobPollResult result = executePollTarget(target);
                ScanJobLaunchSafety.persistCompletion(() -> applier.applyPollResult(result, claimUntil));
            }, () -> applier.release(target)));
        }
        for (ScanJobStartTarget target : workPlan.startTargets()) {
            completions.put(target.jobId(), submit(target.jobId(), () -> {
                ScanJobStartResult result = executeStartTarget(target, safety.newAttempt(target));
                ScanJobLaunchSafety.persistCompletion(() -> applier.applyStartResult(result));
            }, () -> applier.release(target)));
        }
        return completions;
    }

    private CompletableFuture<Void> submit(String jobId, Runnable apply, Runnable release) {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        FutureTask<Void> task = new FutureTask<>(apply, null) {
            @Override
            protected void done() {
                release.run();
                if (isCancelled()) {
                    completion.cancel(false);
                } else if (state() == Future.State.FAILED) {
                    Throwable failure = exceptionNow();
                    log.error("Failed to process scan queue job {}", jobId, failure);
                    completion.completeExceptionally(failure);
                } else {
                    completion.complete(null);
                }
            }
        };
        try {
            ioExecutor.execute(task);
        } catch (RejectedExecutionException closed) {
            task.cancel(false);
        }
        return completion;
    }

    public void executeStopRequest(ScanJobStopRequest stopRequest) {
        requireLaunchSafety().executeOwnedStop(stopRequest, () -> {
            runtimeExecutor.stopAjaxSpider(stopRequest.origin());
            if (readProgress(stopRequest.type(), stopRequest.scanId(), stopRequest.origin()) < 100) {
                throw new IllegalStateException("Stop request returned, but native termination is not yet confirmed");
            }
        });
    }

    @Override
    public void close() {
        // A task removed before it runs must release its reservation and settle its completion too.
        for (Runnable pending : ioExecutor.shutdownNow()) {
            if (pending instanceof Future<?> future) {
                future.cancel(false);
            }
        }
        try {
            if (!ioExecutor.awaitTermination(SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS)) {
                log.warn("Scan queue workers are still running after {} seconds of shutdown", SHUTDOWN_GRACE_SECONDS);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while waiting for scan queue workers to shut down");
        }
    }

    private int readProgress(ScanJobType type, String scanId, AcceptanceOrigin origin) {
        return origin == null
                ? runtimeExecutor.readProgress(type, scanId)
                : runtimeExecutor.readProgress(type, scanId, origin);
    }

    private ScanJobPollResult executePollTarget(ScanJobPollTarget target) {
        try {
            int progress = readProgress(target.type(), target.scanId(), target.origin());
            return ScanJobPollResult.success(target, progress);
        } catch (ScanTrackingLostException e) {
            if (target.type() == ScanJobType.AJAX_SPIDER || !Objects.equals(e.scanId(), target.scanId())) {
                return ScanJobPollResult.failure(target, "Runtime status check failed without a matching native scan ID");
            }
            return ScanJobPollResult.trackingLost(target);
        } catch (Exception e) {
            return ScanJobPollResult.failure(target, "Runtime status check failed: " + e.getMessage());
        }
    }

    private ScanJobStartResult executeStartTarget(ScanJobStartTarget target, ScanJobLaunchSafety.StartAttempt attempt) {
        try {
            attempt.verifyBeforePreparation();
            String scanId = runtimeExecutor.startScan(target, attempt);
            return ScanJobStartResult.success(target, scanId);
        } catch (QueueRoutingException refusal) {
            // If an unexpected exception arrives beyond the write-ahead barrier, retain the hold.
            attempt.failed();
            return ScanJobStartResult.refused(target, refusal.getMessage());
        } catch (EngineBusyException e) {
            attempt.rejected();
            return ScanJobStartResult.busy(target, e.getMessage());
        } catch (Exception e) {
            if (e instanceof ZapApiException failure && !failure.mayHaveDispatched()) {
                attempt.withheld();
            } else {
                attempt.failed();
            }
            return ScanJobStartResult.failure(target, "Startup failed: " + e.getMessage());
        } finally {
            attempt.finished();
        }
    }
}
