package mcp.server.zap.core.service.queue;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.gateway.EngineScanExecution;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.service.jobstore.ScanJobStore;

/** Deliver a guarded stop with the original worker's lease or a held receipt after owner loss. */
@Slf4j
final class ObservedCrawlStop {
    private final ScanJobStore store;
    private final EngineScanExecution engine;

    ObservedCrawlStop(ScanJobStore store, EngineScanExecution engine) {
        this.store = store;
        this.engine = engine;
    }

    void process(ScanJob candidate, String controllerId, String workerId) {
        Instant now = Instant.now();
        if (!candidate.permitsCrawlStop(controllerId, workerId, now)
                || now.isBefore(candidate.getCancelNextAttemptAt())) return;
        var attempt = candidate.getLaunchAttempt();
        try {
            if (now.isBefore(candidate.getCancelDeadlineAt())) {
                if (candidate.getLaunchAttempt().crawlStop() != null || !hasFreshRun(candidate, now)) return;
            }
            // Commit the reservation before sending. A lost reply cannot cause a blind retry.
            ScanJob reserved = store.updateObservedCrawlStop(candidate,
                    locked -> reserve(locked, controllerId, workerId)).orElse(null);
            if (reserved == null || reserved.getLaunchAttempt().resolutionVersion() == attempt.resolutionVersion()) {
                return;
            }
            deliver(reserved, controllerId, workerId);
        } catch (RuntimeException unavailable) {
            // Either the reservation failed or the reply is uncertain. Never expose transport data.
            log.warn("Stop unconfirmed for job {}. Waiting for companion evidence.", candidate.getId());
        }
    }

    private boolean hasFreshRun(ScanJob job, Instant now) {
        return store.loadEngineObservationStrict(job)
                .filter(sample -> sample.isCurrentRunningFor(job, now, ScanEngineObservation.DEFAULT_STALE_AFTER))
                .isPresent();
    }

    private Runnable prepare(ScanJob job) {
        return Objects.requireNonNull(engine.prepareObservedCrawlStop(ScanEngineObservation.expectedComponent(job.getType()),
                job.getZapScanId(), job.acceptanceOrigin()));
    }

    private void deliver(ScanJob reserved, String controllerId, String workerId) {
        var receipt = reserved.getLaunchAttempt();
        var authorized = new AtomicReference<ScanEngineObservation>();
        boolean attempted = false;
        try {
            // Resolve outside the transaction. Only the replica with the durable reservation
            // can reach this point. Recheck the receipt and sample after discovery.
            Runnable deliver = prepare(reserved);
            var checked = store.updateObservedCrawlStop(reserved, locked -> {
                ScanEngineObservation sample = store.loadEngineObservationStrict(locked).orElse(null);
                Instant dispatchAt = Instant.now();
                if (dispatchAt.isBefore(locked.getCancelDeadlineAt())
                        && locked.permitsCrawlStop(controllerId, workerId, dispatchAt)
                        && sample != null && sample.observedSeq() >= receipt.crawlStop().afterSeq()
                        && sample.isCurrentRunningFor(locked, dispatchAt, ScanEngineObservation.DEFAULT_STALE_AFTER)) {
                    authorized.set(sample);
                }
            }).orElse(null);
            ScanEngineObservation running = authorized.get();
            if (checked == null || running == null) return;
            Instant sendAt = Instant.now();
            if (!sendAt.isBefore(checked.getCancelDeadlineAt())
                    || !running.isCurrentRunningFor(checked, sendAt, ScanEngineObservation.DEFAULT_STALE_AFTER)
                    || !checked.permitsCrawlStop(controllerId, workerId, sendAt)) return;
            // The committed reservation excludes retries and operator clearance. No
            // queue transaction or database connection spans the external call.
            attempted = true;
            deliver.run();
            // The owner or outcome may have changed during delivery. A stale reply
            // must never resurrect a job, clear capacity or authorize another send.
            store.updateObservedCrawlStop(checked, ScanJob::acknowledgeCrawlStop);
        } finally {
            if (!attempted) {
                // The lease or evidence changed before we invoked the action. Only this
                // reservation can be withdrawn. Preserve the original request and deadline.
                store.updateLaunchAttempt(reserved.getId(), receipt.id(), receipt.resolutionVersion(),
                        locked -> locked.withdrawUnsentCrawlStop(receipt));
            }
        }
    }

    private void reserve(ScanJob locked, String controllerId, String workerId) {
        Instant now = Instant.now();
        if (!locked.permitsCrawlStop(controllerId, workerId, now)) return;
        if (!now.isBefore(locked.getCancelDeadlineAt())) {
            locked.recordCancellationFailure("Stop unconfirmed. Capacity remains held. Check the original operation for updates.");
            return;
        }
        if (!locked.getCancelNextAttemptAt().equals(locked.getCancelRequestedAt())) {
            return;
        }
        ScanEngineObservation sample = store.loadEngineObservationStrict(locked).orElse(null);
        if (sample != null && sample.isCurrentRunningFor(locked, now, ScanEngineObservation.DEFAULT_STALE_AFTER)) {
            locked.reserveCrawlStop(sample, controllerId, workerId, now);
        }
    }
}
