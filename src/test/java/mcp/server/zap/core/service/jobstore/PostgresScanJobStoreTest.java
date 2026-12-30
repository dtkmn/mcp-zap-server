package mcp.server.zap.core.service.jobstore;

import tools.jackson.databind.ObjectMapper;
import mcp.server.zap.core.configuration.ScanJobStoreProperties;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PostgresScanJobStoreTest {

    @Test
    void admissionIntentSurvivesReplayAndStaleWritesWithoutBecomingAcceptance() {
        var first = TestPostgresJobStore.freshStore();
        var second = TestPostgresJobStore.sameDatabaseStore();
        var original = new ScanJob.RoutingIntent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "team");
        var conflicting = new ScanJob.RoutingIntent(UUID.randomUUID(), UUID.randomUUID(), original.authSessionId(), "team");
        var parameters = Map.of("contextId", "1", "userId", "2");
        var job = new ScanJob("job", ScanJobType.SPIDER_SCAN_AS_USER, parameters, Instant.EPOCH, 1, "owner", "key");
        first.admitQueuedJob(job.restoreRoutingIntent(original));

        var replay = new ScanJob("another", job.getType(), parameters, Instant.EPOCH, 1, "owner", "key");
        var stored = second.admitQueuedJob(replay.restoreRoutingIntent(conflicting));
        assertEquals(job.getId(), stored.getId());
        assertEquals(original, stored.getRoutingIntent());
        assertEquals(parameters, stored.getParameters());
        assertNull(stored.getLaunchAttempt());
        assertNull(stored.acceptanceOrigin());
        assertThrows(IllegalStateException.class, () -> stored.restoreRoutingIntent(conflicting));
        assertThrows(IllegalStateException.class, () -> stored.restoreRoutingIntent(null));

        // A detached snapshot with no intent must not erase the admission decision on upsert.
        var detached = new ScanJob(job.getId(), job.getType(), parameters, Instant.EPOCH, 1, "owner", "key");
        detached.recordTransientError("waiting");
        second.upsertAll(List.of(detached));
        var reloaded = first.historyStore().jobsById(List.of(job.getId())).getFirst();
        assertEquals("waiting", reloaded.getLastError());
        assertEquals(original, reloaded.getRoutingIntent());
    }

    @Test
    void unreadableRoutingIntentCannotBeTreatedAsAnUnboundLegacyRow() {
        var store = TestPostgresJobStore.freshStore();
        store.admitQueuedJob(new ScanJob("job", ScanJobType.SPIDER_SCAN, Map.of(), Instant.EPOCH, 1));
        var jdbc = new JdbcTemplate(TestPostgresJobStore.dataSource());
        for (String invalid : List.of("null", "{}")) {
            assertEquals(1, jdbc.update("UPDATE scan_jobs SET routing_intent_json = ? WHERE job_id = 'job'", invalid));
            assertThrows(IllegalStateException.class, () -> store.loadStrict("job"));
            assertThrows(IllegalStateException.class, store::listUnfinished);
        }
    }

    @Test
    void upsertAllToleratesAnUnavailableDatabaseWhenFailFastIsDisabled() {
        ScanJobStoreProperties.Postgres properties = new ScanJobStoreProperties.Postgres();
        properties.setUrl("jdbc:postgresql://127.0.0.1:1/mcp_zap");
        properties.setFailFast(false);

        var store = new PostgresScanJobStore(new DriverManagerDataSource(properties.getUrl()), properties, new ObjectMapper());
        ScanJob job = new ScanJob("job-1", ScanJobType.ACTIVE_SCAN, Map.of(), Instant.EPOCH, 1);

        assertDoesNotThrow(() -> store.upsertAll(List.of(job)));
    }

    @Test
    void ajaxLifecycleLockFailsClosedWhenDatabaseIsUnavailableEvenWithFailSoftStore() {
        ScanJobStoreProperties.Postgres properties = new ScanJobStoreProperties.Postgres();
        properties.setUrl("jdbc:postgresql://127.0.0.1:1/mcp_zap");
        properties.setFailFast(false);
        var store = new PostgresScanJobStore(new DriverManagerDataSource(properties.getUrl()), properties, new ObjectMapper());
        AtomicInteger actionCalls = new AtomicInteger();

        assertThrows(IllegalStateException.class, () -> store.tryWithAjaxLifecycleLock(snapshot -> {
            actionCalls.incrementAndGet();
            return "unsafe";
        }));
        assertEquals(0, actionCalls.get());
    }

    @Test
    void normalizeForCommitSupportsImmutableUpdaterResults() {
        ScanJob laterJob = ScanJob.restore(
                "job-2",
                ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "http://example.com/2", "recurse", "true", "policy", ""),
                Instant.parse("2026-03-09T00:00:02Z"),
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
        ScanJob earlierJob = ScanJob.restore(
                "job-1",
                ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "http://example.com/1", "recurse", "true", "policy", ""),
                Instant.parse("2026-03-09T00:00:01Z"),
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

        List<ScanJob> committedJobs = PostgresScanJobStore.normalizeForCommit(List.of(laterJob, earlierJob));

        assertEquals(List.of("job-1", "job-2"), committedJobs.stream().map(ScanJob::getId).toList());
    }
}
