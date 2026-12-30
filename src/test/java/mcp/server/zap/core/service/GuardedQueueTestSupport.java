package mcp.server.zap.core.service;

import static org.mockito.Mockito.mock;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import mcp.server.zap.core.service.queue.ScanJobRouting;
import mcp.server.zap.core.gateway.EngineScanExecution;
import mcp.server.zap.core.gateway.NativeScanLaunch;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.queue.ScanJobLaunchSafety;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import org.springframework.test.util.ReflectionTestUtils;

/** Real launch ownership for manually composed queue tests; no untracked execution mode. */
public final class GuardedQueueTestSupport implements AfterEachCallback {
    private final List<ScanJobQueueService> queues = new ArrayList<>();
    private final List<ScanJobLaunchSafety> safeties = new ArrayList<>();
    private final Set<AutoCloseable> databases = new HashSet<>();

    public ScanJobQueueService guarded(ScanJobQueueService queue) {
        return guarded(queue, null);
    }

    public ScanJobQueueService guarded(ScanJobQueueService queue, EngineScanExecution engine) {
        ScanJobStore store = (ScanJobStore) ReflectionTestUtils.getField(queue, "scanJobStore");
        ScanJobLaunchSafety safety = safetyForStore(store);
        if (engine != null) safety.configureCrawlStops(engine);
        queue.configureLaunchSafety(safety);
        queues.add(queue);
        return queue;
    }

    public ScanJobLaunchSafety safetyForStore(ScanJobStore store) {
        ScanJobLaunchSafety safety = new ScanJobLaunchSafety(store, mock(ScanJobRouting.class));
        safeties.add(safety);
        if (store instanceof AutoCloseable closeable) databases.add(closeable);
        return safety;
    }

    /** Cancellation fixtures start with current-controller receipts, rather than resurrecting legacy work. */
    public ScanJobQueueService guardedWithCurrentOwnedFixtures(ScanJobQueueService queue) {
        ScanJobStore store = (ScanJobStore) ReflectionTestUtils.getField(queue, "scanJobStore");
        var fixtures = List.copyOf(store.list());
        if (store instanceof PostgresScanJobStore) {
            TestPostgresJobStore.truncate();
        } else {
            store.updateAndGet(ignored -> List.of());
        }
        guarded(queue);
        ScanJobLaunchSafety safety = (ScanJobLaunchSafety) ReflectionTestUtils.getField(queue, "launchSafety");
        String worker = (String) ReflectionTestUtils.getField(queue, "workerNodeId");
        for (var original : fixtures) {
            if (original.getStatus() == mcp.server.zap.core.model.ScanJobStatus.RUNNING) {
                var now = java.time.Instant.now();
                var preparing = new mcp.server.zap.core.model.ScanJob(original.getId(), original.getType(),
                        original.getParameters(), original.getCreatedAt(), original.getMaxAttempts(),
                        original.getRequesterId(), original.getIdempotencyKey());
                preparing.claim(worker, now, now.plusSeconds(30));
                store.upsertAll(List.of(preparing));
                var target = new mcp.server.zap.core.service.queue.ScanJobStartTarget(preparing.getId(), preparing.getType(),
                        preparing.getParameters(), mcp.server.zap.core.service.queue.ScanJobClaimToken.from(preparing));
                var attempt = safety.newAttempt(target);
                try {
                    attempt.beforeDispatch();
                    attempt.accepted(original.getZapScanId());
                } finally { attempt.finished(); }
                original.restoreLaunchAttempt(store.load(original.getId()).orElseThrow().getLaunchAttempt());
                original.claim(worker, now, now.plusSeconds(30));
            }
            store.upsertAll(List.of(original));
        }
        // No worker pass here: tests retain explicit control over when cancellation occurs.
        ReflectionTestUtils.invokeMethod(queue, "restoreStateFromStore");
        return queue;
    }

    /** A successful fake native boundary, after preparation has succeeded. */
    public static Answer<String> startReplies(String... scanIds) {
        AtomicInteger index = new AtomicInteger();
        return invocation -> {
            NativeScanLaunch launch = launch(invocation);
            launch.beforeDispatch();
            String scanId = scanIds[Math.min(index.getAndIncrement(), scanIds.length - 1)];
            launch.accepted(scanId);
            return scanId;
        };
    }

    public static NativeScanLaunch launch(InvocationOnMock invocation) {
        return invocation.getArgument(invocation.getArguments().length - 1, NativeScanLaunch.class);
    }

    @Override
    public void afterEach(ExtensionContext context) throws Exception {
        for (ScanJobQueueService queue : queues) queue.shutdownExecutor();
        safeties.forEach(ScanJobLaunchSafety::close);
        for (AutoCloseable database : databases) database.close();
    }
}
