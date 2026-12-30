package mcp.server.zap.core.service.queue;

import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ScanJobResponseFormatterTest {
    private final ScanJobResponseFormatter formatter = new ScanJobResponseFormatter();

    @ParameterizedTest
    @ValueSource(ints = {0, 7})
    void trackingLostShowsOnlyLastKnownProgressAndNoScheduledStop(int progress) {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        ScanJob job = new ScanJob("held", ScanJobType.SPIDER_SCAN, Map.of(), now, 1);
        job.markRunning("0");
        if (progress > 0) job.updateProgress(progress);
        job.requestCancellation(now, now.plusSeconds(30));
        job.markTrackingLost();

        String detail = formatter.formatJobDetail(job, 0, now);
        assertThat(detail)
                .contains("Status: TRACKING_LOST", "Tracking lost. Final scan result unknown.",
                        "Last known progress: " + (progress > 0 ? "7%" : "unknown"), "Cancellation Requested:")
                .doesNotContain("Next Stop Attempt:", "Cancellation Retry Deadline:", "cancellation pending", "Progress: 0%");
        assertThat(formatter.formatSubmission(job, true, now))
                .contains("Status: TRACKING_LOST", "Tracking lost. Final scan result unknown.")
                .doesNotContain("Next Stop Attempt:");
    }

    @Test
    void formatsQueuedSubmissionWithoutQueueServiceState() {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        ScanJob job = new ScanJob(
                "job-1",
                ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "https://example.com"),
                now.minusSeconds(30),
                3,
                "client-a",
                "idem-1"
        );
        job.assignQueuePosition(2);
        job.claim("worker-a", now.minusSeconds(1), now.plusSeconds(30));

        String output = formatter.formatSubmission(job, true, now);

        assertEquals("""
                Scan job accepted
                Job ID: job-1
                Type: ACTIVE_SCAN
                Status: QUEUED
                Attempts: 0/3
                Queue Position: 2
                Claim Owner: worker-a
                Claim Heartbeat: 2026-05-05T23:59:59Z
                Claim Expires: 2026-05-06T00:00:30Z
                Claim State: ACTIVE
                Idempotency Key: idem-1
                Admission: existing job returned for idempotent retry""", output);
    }

    @Test
    void formatsJobDetailWithFullDeadLetterContract() {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        ScanJob job = ScanJob.restore(
                "job-dead",
                ScanJobType.SPIDER_SCAN,
                Map.of("targetUrl", "https://example.com"),
                now.minusSeconds(60),
                2,
                ScanJobStatus.FAILED,
                2,
                null,
                "startup failed",
                null,
                now,
                null,
                0,
                0
        );

        String detail = formatter.formatJobDetail(job, job.getQueuePosition(), now);

        assertEquals("""
                Scan job details
                Job ID: job-dead
                Type: SPIDER_SCAN
                Status: FAILED
                Outcome: FAILED
                Attempts: 2/2
                Progress: 0%
                Submitted: 2026-05-05T23:59:00Z
                Completed: 2026-05-06T00:00:00Z
                Last Error: startup failed
                Dead Letter: true""", detail);
    }

    @Test
    void ajaxTerminalJobsDoNotExposeQueueLifecycleValuesAsCrawlPercentages() {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        ScanJob stoppedJob = new ScanJob("ajax-ended", ScanJobType.AJAX_SPIDER, Map.of(), now, 3);
        stoppedJob.markRunning("ajax-spider:1");
        stoppedJob.markStopped(100);
        ScanJob legacySucceededJob = new ScanJob("ajax-legacy", ScanJobType.AJAX_SPIDER, Map.of(), now, 3);
        legacySucceededJob.markRunning("ajax-spider:3");
        legacySucceededJob.markSucceeded(100);
        ScanJob cancelledJob = new ScanJob("ajax-cancelled", ScanJobType.AJAX_SPIDER, Map.of(), now, 3);
        cancelledJob.markRunning("ajax-spider:2");
        cancelledJob.updateProgress(100);
        cancelledJob.markCancelled();

        for (ScanJob job : List.of(stoppedJob, legacySucceededJob, cancelledJob)) {
            assertThat(formatter.formatJobDetail(job, 0, now))
                    .contains("Progress: unavailable (ZAP does not report a percentage)", "Dispatch context: unknown",
                            "MCP-local AJAX tracking ID: " + job.getZapScanId())
                    .doesNotContain("100%", "ZAP Scan ID:");
            assertThat(formatter.formatSubmission(job, true, now))
                    .contains("MCP-local AJAX tracking ID: " + job.getZapScanId())
                    .doesNotContain("ZAP Scan ID:");
        }
        assertThat(formatter.formatJobDetail(cancelledJob, 0, now))
                .contains("Status: CANCELLED\nOutcome: CANCELLED")
                .doesNotContain("SUCCEEDED");
        for (ScanJob ended : List.of(stoppedJob, legacySucceededJob)) {
            assertThat(formatter.formatJobDetail(ended, 0, now))
                    .contains("Status: STOPPED\nOutcome: UNCONFIRMED")
                    .doesNotContain("Status: SUCCEEDED");
            assertThat(formatter.formatSubmission(ended, true, now))
                    .contains("Status: STOPPED\nOutcome: UNCONFIRMED")
                    .doesNotContain("Status: SUCCEEDED");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void detailDisclosesWhichContextWasRecordedWithoutExposingSourceIdentifiers(boolean instanceRecorded) {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        UUID session = UUID.randomUUID();
        UUID instance = UUID.randomUUID();
        ScanJob job = new ScanJob("active", ScanJobType.ACTIVE_SCAN, Map.of(), now, 1);
        var report = new ScanJob.ReportBinding(session, "workspace", instanceRecorded ? instance : null);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt", "issuer", now, 0).withReport(report));
        job.markRunning("7");

        assertThat(formatter.formatJobDetail(job, 0, now))
                .contains("ZAP Scan ID: 7", instanceRecorded ? "Dispatch context: instance and session observed before dispatch"
                        : "Dispatch context: session observed before dispatch, instance unknown")
                .doesNotContain(session.toString(), instance.toString(), "MCP-local AJAX tracking ID:");
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, names = {"SPIDER_SCAN", "CLIENT_SPIDER", "AJAX_SPIDER"})
    void detailIdentifiesTheAcknowledgingSourceAndKeepsTheAjaxHandleLocal(ScanJobType type) {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID());
        ScanJob job = new ScanJob("crawl", type, Map.of(), now, 1);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt", "issuer", now, 0).withAcceptanceOrigin(origin));
        job.markRunning(type == ScanJobType.AJAX_SPIDER ? "ajax-spider:7" : "7");

        String detail = formatter.formatJobDetail(job, 0, now);
        assertThat(detail).contains("Accepted by ZAP instance: " + origin.instanceId(),
                "Accepted in ZAP session: " + origin.sessionId());
        if (type == ScanJobType.AJAX_SPIDER) {
            assertThat(detail).contains("MCP-local AJAX tracking ID: ajax-spider:7").doesNotContain("ZAP Scan ID:");
        } else {
            assertThat(detail).contains("ZAP Scan ID: 7");
        }
    }

    @Test
    void clientSpiderCompletionReportsItsProgressWithoutClaimingCrawlSuccess() {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        ScanJob stoppedJob = new ScanJob("client-ended", ScanJobType.CLIENT_SPIDER, Map.of(), now, 3);
        stoppedJob.markRunning("client-1");
        stoppedJob.markStopped(100);

        ScanJob legacySucceeded = new ScanJob("client-legacy", ScanJobType.CLIENT_SPIDER, Map.of(), now, 3);
        legacySucceeded.markRunning("client-2");
        legacySucceeded.markSucceeded(100);

        for (ScanJob job : List.of(stoppedJob, legacySucceeded)) {
            for (String response : List.of(formatter.formatJobDetail(job, 0, now), formatter.formatSubmission(job, true, now))) {
                assertThat(response)
                        .contains("\nStatus: STOPPED\nOutcome: UNCONFIRMED\n")
                        .doesNotContain("Status: SUCCEEDED", "CONFIRMED_COMPLETE", "TIMED_OUT", "Crawl Status:", "Queue Status:");
            }
            assertThat(formatter.formatJobDetail(job, 0, now)).contains("\nProgress: 100%");
        }
    }

    @Test
    void aStaleSampleAndAStopWithNoPercentageNeverInheritNativeHundred() {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var job = new ScanJob("late", ScanJobType.ACTIVE_SCAN, Map.of(), now.minusSeconds(90), 1);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt", "issuer", now.minusSeconds(60), 0)
                .withAcceptanceOrigin(origin));
        job.markRunning("7");
        var stale = new ScanEngineObservation(origin.instanceId(), origin.sessionId(), origin.observationRunId(),
                "ascan", "7", ScanEngineObservation.EngineState.RUNNING, 35, null, 1,
                now.minusSeconds(30), now, "observer");
        assertThat(formatter.formatJobDetail(job, 0, now, stale))
                .contains("Status: UNKNOWN", "Last known progress: 35%", "Engine Observed At: " + now.minusSeconds(30))
                .doesNotContain("Status: RUNNING", "TRACKING_LOST", "CONFIRMED_COMPLETE");
        assertThat(formatter.formatSubmission(job, true, now, stale))
                .contains("Status: UNKNOWN", "Outcome: UNCONFIRMED", "Last known progress: 35%")
                .doesNotContain("Status: RUNNING", "Progress: 35%");
        job.markSucceeded(100);
        var stopped = new ScanEngineObservation(origin.instanceId(), origin.sessionId(), origin.observationRunId(),
                "ascan", "7", ScanEngineObservation.EngineState.STOPPED_OUTCOME_UNKNOWN,
                null, null, 2, now.minusSeconds(10), now, "observer");
        assertThat(formatter.formatJobDetail(job, 0, now, stopped))
                .contains("Status: STOPPED\nOutcome: UNCONFIRMED", "Progress: unknown")
                .doesNotContain("null%", "100%", "possible execution remains held");
        assertThat(formatter.formatSubmission(job, true, now, stopped))
                .contains("Status: STOPPED", "Progress: unknown")
                .doesNotContain("Progress: 0%", "Progress: 100%");
    }

    @Test
    void clientStopUsesOnlyMatchingTerminalEvidenceAndKeepsTheQueueProgressSeparate() {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        ScanJob job = new ScanJob("client", ScanJobType.CLIENT_SPIDER, Map.of(), now.minusSeconds(900), 1);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt", "issuer", now.minusSeconds(900), 0)
                .withAcceptanceOrigin(origin));
        job.markRunning("7");
        job.updateProgress(20);
        job.markLaunchUnknown("Native launch outcome is unknown");
        var stopped = new ScanEngineObservation(origin.instanceId(), origin.sessionId(), origin.observationRunId(),
                "clientSpider", "7", ScanEngineObservation.EngineState.STOPPED_OUTCOME_UNKNOWN,
                42, null, 2, now.minusSeconds(2), now, "observer");
        var anotherRun = new ScanEngineObservation(origin.instanceId(), origin.sessionId(), UUID.randomUUID(),
                "clientSpider", "7", ScanEngineObservation.EngineState.STOPPED_OUTCOME_UNKNOWN,
                42, null, 2, now.minusSeconds(2), now, "observer");

        for (String response : List.of(formatter.formatJobDetail(job, 0, now, anotherRun),
                formatter.formatJobDetail(job, 0, now.minusSeconds(1), stopped),
                formatter.formatJobDetail(job, 0, now))) {
            assertThat(response).contains("\nStatus: START_OUTCOME_UNKNOWN", "Last Error: Native launch outcome is unknown")
                    .doesNotContain("\nStatus: STOPPED", "\nProgress: 42%", "Queue Control State:");
        }
        for (String response : List.of(formatter.formatSubmission(job, true, now, anotherRun),
                formatter.formatSubmission(job, true, now.minusSeconds(1), stopped))) {
            assertThat(response).contains("\nStatus: START_OUTCOME_UNKNOWN")
                    .doesNotContain("\nStatus: STOPPED", "\nProgress: 42%", "Queue Control State:");
        }
        for (String response : List.of(formatter.formatJobDetail(job, 0, now, stopped),
                formatter.formatSubmission(job, true, now, stopped))) {
            assertThat(response)
                    .contains("\nStatus: STOPPED\nOutcome: UNCONFIRMED\nQueue Control State: START_OUTCOME_UNKNOWN",
                            "\nProgress: 42%\n", "Controller Restrictions: " + ScanJobResponseFormatter.HELD_CONTROLLER_RESTRICTIONS)
                    .doesNotContain("TIMED_OUT", "SUCCEEDED", "launch outcome is unknown", "\nStatus: START_OUTCOME_UNKNOWN");
        }
        assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, job.getStatus());
        assertEquals("Native launch outcome is unknown", job.getLastError());

        job.markStopped(100);
        assertThat(formatter.formatJobDetail(job, 0, now, stopped))
                .contains("\nStatus: STOPPED\nOutcome: UNCONFIRMED\n", "\nProgress: 42%\n")
                .doesNotContain("Queue Control State:", "Status: SUCCEEDED");
    }

    @Test
    void clientQueueDecisionsAreNotNativeStopReasons() {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        ScanJob failure = new ScanJob("failed", ScanJobType.CLIENT_SPIDER, Map.of(), now, 1);
        failure.markFailed("Timed out waiting for capacity");
        ScanJob cancelled = new ScanJob("cancel", ScanJobType.CLIENT_SPIDER, Map.of(), now, 1);
        cancelled.markCancelled();
        assertThat(formatter.formatJobDetail(failure, 0, now))
                .contains("\nStatus: FAILED\nOutcome: FAILED\n", "Last Error: Timed out waiting for capacity")
                .doesNotContain("Status: STOPPED", "TIMED_OUT", "Crawl Status:");
        assertThat(formatter.formatJobDetail(cancelled, 0, now))
                .contains("\nStatus: CANCELLED\nOutcome: CANCELLED\n")
                .doesNotContain("Status: STOPPED", "Crawl Status:");
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, mode = EnumSource.Mode.EXCLUDE, names = "AJAX_SPIDER")
    void companionCancellationAndStopEvidenceRemainSeparate(ScanJobType type) {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var job = new ScanJob("cancel", type, Map.of(), now.minusSeconds(60), 1);
        String stop = type.isActiveFamily() ? "Scan Stop: " : "Crawl Stop: ";
        String component = ScanEngineObservation.expectedComponent(type);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt", "issuer", now.minusSeconds(55), 0)
                .withAcceptanceOrigin(origin));
        job.markRunning("7");
        job.requestCancellation(now.minusSeconds(10), now.plusSeconds(20));
        assertThat(formatter.formatJobDetail(job, 0, now))
                .contains("\nStatus: UNKNOWN\nOutcome: UNCONFIRMED\n", stop + "pending")
                .doesNotContain("Status: STOPPED", "Next Stop Attempt:");
        var running = new ScanEngineObservation(origin.instanceId(), origin.sessionId(), origin.observationRunId(),
                component, "7", ScanEngineObservation.EngineState.RUNNING,
                30, null, 1, now.minusSeconds(3), now, "observer");
        assertThat(formatter.formatJobDetail(job, 0, now, running))
                .contains("\nStatus: RUNNING\n", "\nProgress: 30%\n", stop + "pending",
                        "Cancellation Retry Deadline: 2026-05-06T00:00:20Z")
                .doesNotContain("Outcome:", "Queue Control State:", "Next Stop Attempt:");

        // A historical cancellation already committed by a previous version stays readable.
        job.markCancelled();
        assertThat(formatter.formatJobDetail(job, 0, now))
                .contains("\nStatus: CANCELLED\nOutcome: CANCELLED\n");
        var stopped = new ScanEngineObservation(origin.instanceId(), origin.sessionId(), origin.observationRunId(),
                component, "7", ScanEngineObservation.EngineState.STOPPED_OUTCOME_UNKNOWN,
                30, null, 2, now.minusSeconds(2), now, "observer");
        assertThat(formatter.formatJobDetail(job, 0, now, stopped))
                .contains("\nStatus: CANCELLED\nOutcome: CANCELLED\n", "\nProgress: 30%\n",
                        "Engine Observation State: STOPPED (outcome unconfirmed)");
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, mode = EnumSource.Mode.EXCLUDE, names = "AJAX_SPIDER")
    void aNativeNumberWithoutAReceiptCannotOfferAStop(ScanJobType type) {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        var job = new ScanJob("older-run", type, Map.of(), now.minusSeconds(60), 1);
        job.markRunning("7");
        String label = type.isActiveFamily() ? "Scan Stop" : "Crawl Stop";
        for (String view : List.of(formatter.formatSubmission(job, true, now), formatter.formatJobDetail(job, 0, now))) {
            assertThat(view).contains("Status: RUNNING", label + ": unavailable")
                    .doesNotContain(label + ": available", label + " Delivery:");
        }
    }

    @Test
    void aPersistedDeliveryWithoutACancellationTimestampNeverOffersASecondStop() {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var job = new ScanJob("held", ScanJobType.ACTIVE_SCAN, Map.of(), now.minusSeconds(60), 1);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt", "issuer", now.minusSeconds(55), 0)
                .withAcceptanceOrigin(origin));
        job.markRunning("7");
        job.markTrackingLost();
        job.restoreLaunchAttempt(new ScanJob.LaunchAttempt("attempt", "issuer", now.minusSeconds(55), 1,
                null, null, origin, new ScanJob.CrawlStop(1, false)));
        var running = new ScanEngineObservation(origin.instanceId(), origin.sessionId(), origin.observationRunId(),
                ScanEngineObservation.expectedComponent(job.getType()), "7", ScanEngineObservation.EngineState.RUNNING,
                30, null, 2, now.minusSeconds(3), now, "observer");
        assertThat(formatter.formatJobDetail(job, 0, now, running))
                .contains("Scan Stop: unconfirmed", "Scan Stop Delivery: unconfirmed")
                .doesNotContain("Scan Stop: available", "Cancellation Requested:");
    }

    @Test
    void explainsEngineWaitingWithoutPresentingItAsAStartupFailure() {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        ScanJob job = new ScanJob("job-busy", ScanJobType.AJAX_SPIDER, Map.of(), now.minusSeconds(30), 2);
        job.markWaitingForEngine(now, now.plusSeconds(10), "Engine is finishing another scan");

        for (String output : List.of(formatter.formatSubmission(job, false, now),
                formatter.formatJobDetail(job, 1, now))) {
            assertThat(output)
                    .contains("Status: QUEUED (waiting for engine)")
                    .contains("Attempts: 0/2")
                    .contains("Waiting Since: 2026-05-06T00:00:00Z")
                    .contains("Waiting Reason: Engine is finishing another scan")
                    .contains("Retry Not Before: 2026-05-06T00:00:10Z")
                    .doesNotContain("Last Error:", "Dead Letter:");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void showsCancellationStateAndDeadlineWithoutClaimingSuccess(boolean pending) {
        Instant now = Instant.parse("2026-05-06T00:00:00Z");
        ScanJob job = new ScanJob("ajax-cancelling", ScanJobType.AJAX_SPIDER, Map.of(), now.minusSeconds(5), 2);
        job.markRunning("ajax-spider:1");
        job.requestCancellation(now, now.plusSeconds(30));
        String reason = pending ? "ZAP stop request failed" : "Unable to confirm cancellation; scan may still be running";
        job.scheduleCancellationRetry(pending ? now.plusSeconds(1) : null, reason);
        String status = pending ? "RUNNING (cancellation pending)"
                : "RUNNING (cancellation unconfirmed; automatic stop retries ended)";

        for (String output : List.of(formatter.formatSubmission(job, true, now),
                formatter.formatJobDetail(job, 0, now))) {
            assertThat(output).contains("Status: " + status,
                    "Cancellation Requested: 2026-05-06T00:00:00Z",
                    "Cancellation Retry Deadline: 2026-05-06T00:00:30Z")
                    .doesNotContain("Status: CANCELLED", "Status: SUCCEEDED");
            if (pending) {
                assertThat(output).contains("Next Stop Attempt: 2026-05-06T00:00:01Z");
            } else {
                assertThat(output).doesNotContain("Next Stop Attempt:");
            }
        }
        assertThat(formatter.formatJobDetail(job, 0, now)).contains("Last Error: " + reason);
    }

    @Test
    void formatsEngineObservationsSeparatelyForHttpClientAndAjaxWithoutAlteringControlPlaneFields() {
        Instant now = Instant.parse("2026-12-20T12:00:30Z");
        UUID instanceId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();

        // 1) HTTP Spider held as START_OUTCOME_UNKNOWN with fresh exact-bound RUNNING observation:
        //    primary Status/Progress reflect observed RUNNING while Queue Control State and restrictions stay separate.
        ScanJob httpHeld = new ScanJob("http-held", ScanJobType.SPIDER_SCAN, Map.of(), now.minusSeconds(40), 2);
        httpHeld.beginLaunch(new ScanJob.LaunchAttempt("attempt-1", "mcp-a", now.minusSeconds(39), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instanceId, sessionId, runId)));
        httpHeld.markRunning("7");
        httpHeld.updateProgress(22);
        httpHeld.markLaunchUnknown("Launch owner is no longer live; ownership of its native scan ID is unknown");

        ScanEngineObservation httpObs = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                ScanEngineObservation.EngineState.RUNNING, 68, null, 4L,
                now.minusSeconds(2), now.minusSeconds(1), "mcp_zap_observer");

        String httpDetail = formatter.formatJobDetail(httpHeld, 0, now, httpObs);
        assertThat(httpDetail)
                .contains("Status: RUNNING",
                        "Queue Control State: START_OUTCOME_UNKNOWN",
                        "Controller Restrictions: " + ScanJobResponseFormatter.HELD_CONTROLLER_RESTRICTIONS,
                        "Progress: 68%",
                        "Engine Observation Run ID: " + runId,
                        "Engine Observation Source: ZAP companion add-on",
                        "Engine Observation State: RUNNING",
                        "Engine Observation Progress: 68%",
                        "Engine Observation Sequence: 4",
                        "Engine Observed At: 2026-12-20T12:00:28Z",
                        "Engine Observation Recorded At: 2026-12-20T12:00:29Z",
                        "Engine Observation Freshness: fresh",
                        "Crawl Stop: available")
                .doesNotContain("Status: START_OUTCOME_UNKNOWN", "Progress: unknown (possible execution remains held)",
                        "Last Error: Launch owner");
        // Persistent job state must remain untouched.
        assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, httpHeld.getStatus());

        // 1b) Client Spider held as START_OUTCOME_UNKNOWN with fresh exact-bound RUNNING observation promotes primary RUNNING + %.
        ScanJob clientHeld = new ScanJob("client-held", ScanJobType.CLIENT_SPIDER, Map.of(), now.minusSeconds(40), 2);
        clientHeld.beginLaunch(new ScanJob.LaunchAttempt("attempt-c1", "mcp-a", now.minusSeconds(39), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instanceId, sessionId, runId)));
        clientHeld.markRunning("2");
        clientHeld.markLaunchUnknown("Launch owner is no longer live; ownership of its native scan ID is unknown");
        ScanEngineObservation clientRunningObs = new ScanEngineObservation(
                instanceId, sessionId, runId, "clientSpider", "2",
                ScanEngineObservation.EngineState.RUNNING, 41, null, 5L,
                now.minusSeconds(3), now.minusSeconds(1), "mcp_zap_observer");
        assertThat(formatter.formatJobDetail(clientHeld, 0, now, clientRunningObs))
                .contains("\nStatus: RUNNING\nQueue Control State: START_OUTCOME_UNKNOWN",
                        "Controller Restrictions: " + ScanJobResponseFormatter.HELD_CONTROLLER_RESTRICTIONS,
                        "Progress: 41%",
                        "Engine Observation State: RUNNING",
                        "Engine Observation Progress: 41%",
                        "Engine Observation Freshness: fresh")
                .doesNotContain("\nStatus: START_OUTCOME_UNKNOWN", "Crawl Status:");

        // 1c) AJAX Spider held as START_OUTCOME_UNKNOWN with fresh exact-bound RUNNING observation promotes primary RUNNING
        //     while keeping AJAX percentage and activity honestly unavailable.
        ScanJob ajaxHeld = new ScanJob("ajax-held", ScanJobType.AJAX_SPIDER, Map.of(), now.minusSeconds(40), 2);
        ajaxHeld.beginLaunch(new ScanJob.LaunchAttempt("attempt-a1", "mcp-a", now.minusSeconds(39), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instanceId, sessionId, runId)));
        ajaxHeld.markRunning("ajax-spider:local");
        ajaxHeld.markLaunchUnknown("Launch owner is no longer live; ownership of its native scan ID is unknown");
        ScanEngineObservation ajaxRunningObs = new ScanEngineObservation(
                instanceId, sessionId, runId, "ajaxSpider", null,
                ScanEngineObservation.EngineState.RUNNING, null, null, 7L,
                now.minusSeconds(2), now.minusSeconds(1), "mcp_zap_observer");
        assertThat(formatter.formatSubmission(ajaxHeld, true, now, ajaxRunningObs))
                .contains("Status: RUNNING", "Queue Control State: START_OUTCOME_UNKNOWN",
                        "Controller Restrictions: " + ScanJobResponseFormatter.HELD_CONTROLLER_RESTRICTIONS,
                        "Progress: unavailable")
                .doesNotContain("%");
        assertThat(formatter.formatJobDetail(ajaxHeld, 0, now, ajaxRunningObs))
                .contains("Status: RUNNING",
                        "Queue Control State: START_OUTCOME_UNKNOWN",
                        "Controller Restrictions: " + ScanJobResponseFormatter.HELD_CONTROLLER_RESTRICTIONS,
                        "Progress: unavailable (ZAP does not report a percentage)",
                        "MCP-local AJAX tracking ID: ajax-spider:local",
                        "Engine Observation State: RUNNING",
                        "Engine Observation Progress: unavailable (ZAP does not report a percentage)",
                        "Engine Observation Activity: unavailable (no run-bound AJAX activity metric)",
                        "Engine Observation Freshness: fresh")
                .doesNotContain("Status: START_OUTCOME_UNKNOWN", "100%", "Engine Observation Activity Count:");

        // 1d) Active Scan held as START_OUTCOME_UNKNOWN with fresh exact-bound RUNNING observation promotes primary RUNNING + %.
        ScanJob activeHeld = new ScanJob("active-held", ScanJobType.ACTIVE_SCAN, Map.of(), now.minusSeconds(40), 2);
        activeHeld.beginLaunch(new ScanJob.LaunchAttempt("attempt-as1", "mcp-a", now.minusSeconds(39), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instanceId, sessionId, runId)));
        activeHeld.markRunning("11");
        activeHeld.markLaunchUnknown("Launch owner is no longer live; ownership of its native scan ID is unknown");
        ScanEngineObservation activeRunningObs = new ScanEngineObservation(
                instanceId, sessionId, runId, "ascan", "11",
                ScanEngineObservation.EngineState.RUNNING, 53, null, 8L,
                now.minusSeconds(2), now.minusSeconds(1), "mcp_zap_observer");
        assertThat(formatter.formatJobDetail(activeHeld, 0, now, activeRunningObs))
                .contains("\nStatus: RUNNING\nQueue Control State: START_OUTCOME_UNKNOWN",
                        "Controller Restrictions: " + ScanJobResponseFormatter.HELD_CONTROLLER_RESTRICTIONS,
                        "Progress: 53%",
                        "Engine Observation State: RUNNING",
                        "Engine Observation Progress: 53%",
                        "Engine Observation Freshness: fresh")
                .doesNotContain("\nStatus: START_OUTCOME_UNKNOWN", "Launch Attempt ID:", "Reconciliation Version:");

        // 2) Client Spider terminal observation retains truthful STOPPED/UNCONFIRMED semantics and never asserts RUNNING/SUCCEEDED.
        ScanEngineObservation clientTerminalObs = new ScanEngineObservation(
                instanceId, sessionId, runId, "clientSpider", "2",
                ScanEngineObservation.EngineState.STOPPED_OUTCOME_UNKNOWN, 100, null, 6L,
                now.minusSeconds(5), now.minusSeconds(4), "mcp_zap_observer");
        assertThat(formatter.formatJobDetail(clientHeld, 0, now, clientTerminalObs))
                .contains("\nStatus: STOPPED\nOutcome: UNCONFIRMED\nQueue Control State: START_OUTCOME_UNKNOWN",
                        "\nProgress: 100%\n",
                        "Engine Observation State: STOPPED (outcome unconfirmed)\n",
                        "Engine Observation Progress: 100%",
                        "Engine Observation Freshness: terminal")
                .doesNotContain("Status: RUNNING", "Status: SUCCEEDED", "\nStatus: START_OUTCOME_UNKNOWN");

        // 2b) HTTP Spider & Active Scan terminal FINISHED observations project FINISHED + CONFIRMED_COMPLETE while keeping control held (never SUCCEEDED).
        ScanEngineObservation httpFinishedObs = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                ScanEngineObservation.EngineState.FINISHED, 100, null, 9L,
                now.minusSeconds(2), now.minusSeconds(1), "mcp_zap_observer");
        assertThat(formatter.formatJobDetail(httpHeld, 0, now, httpFinishedObs))
                .contains("\nStatus: FINISHED\nOutcome: CONFIRMED_COMPLETE\nQueue Control State: START_OUTCOME_UNKNOWN",
                        "Controller Restrictions: " + ScanJobResponseFormatter.HELD_CONTROLLER_RESTRICTIONS,
                        "\nProgress: 100%\n",
                        "Engine Observation State: FINISHED",
                        "Engine Observation Progress: 100%",
                        "Engine Observation Freshness: terminal")
                .doesNotContain("Status: RUNNING", "Status: SUCCEEDED", "\nStatus: START_OUTCOME_UNKNOWN");

        ScanEngineObservation activeFinishedObs = new ScanEngineObservation(
                instanceId, sessionId, runId, "ascan", "11",
                ScanEngineObservation.EngineState.FINISHED, 100, null, 9L,
                now.minusSeconds(2), now.minusSeconds(1), "mcp_zap_observer");
        assertThat(formatter.formatJobDetail(activeHeld, 0, now, activeFinishedObs))
                .contains("\nStatus: FINISHED\nOutcome: CONFIRMED_COMPLETE\nQueue Control State: START_OUTCOME_UNKNOWN",
                        "Controller Restrictions: " + ScanJobResponseFormatter.HELD_CONTROLLER_RESTRICTIONS,
                        "\nProgress: 100%\n",
                        "Engine Observation State: FINISHED")
                .doesNotContain("Status: RUNNING", "Status: SUCCEEDED", "\nStatus: START_OUTCOME_UNKNOWN");

        // 2c) AJAX Spider terminal STOPPED_OUTCOME_UNKNOWN observation projects STOPPED + UNCONFIRMED uniformly while held.
        ScanEngineObservation ajaxStoppedObs = new ScanEngineObservation(
                instanceId, sessionId, runId, "ajaxSpider", null,
                ScanEngineObservation.EngineState.STOPPED_OUTCOME_UNKNOWN, null, null, 9L,
                now.minusSeconds(2), now.minusSeconds(1), "mcp_zap_observer");
        assertThat(formatter.formatJobDetail(ajaxHeld, 0, now, ajaxStoppedObs))
                .contains("\nStatus: STOPPED\nOutcome: UNCONFIRMED\nQueue Control State: START_OUTCOME_UNKNOWN",
                        "Controller Restrictions: " + ScanJobResponseFormatter.HELD_CONTROLLER_RESTRICTIONS,
                        "\nProgress: unavailable (ZAP does not report a percentage)\n",
                        "Engine Observation State: STOPPED (outcome unconfirmed)")
                .doesNotContain("Status: RUNNING", "Status: SUCCEEDED", "\nStatus: START_OUTCOME_UNKNOWN");

        // 3) Stale RUNNING sample must NEVER assert primary RUNNING on a held job (keeps START_OUTCOME_UNKNOWN).
        ScanEngineObservation staleAjaxObs = new ScanEngineObservation(
                instanceId, sessionId, runId, "ajaxSpider", null,
                ScanEngineObservation.EngineState.RUNNING, null, null, 3L,
                now.minusSeconds(25), now.minusSeconds(1), "mcp_zap_observer");
        assertThat(formatter.formatJobDetail(ajaxHeld, 0, now, staleAjaxObs))
                .contains("Status: START_OUTCOME_UNKNOWN",
                        "Progress: unknown (possible execution remains held)",
                        "Engine Observation Progress: unavailable (ZAP does not report a percentage)",
                        "Engine Observation Activity: unavailable (no run-bound AJAX activity metric)",
                        "Engine Observation Freshness: stale (25s since source sample)")
                .doesNotContain("Status: RUNNING", "Queue Control State:", "100%", "Engine Observation Activity Count:");

        // 3b) Future-dated source or DB RUNNING sample must NEVER assert primary RUNNING or promote primary Progress!
        for (ScanEngineObservation futureObs : List.of(
                new ScanEngineObservation(instanceId, sessionId, runId, "spider", "7",
                        ScanEngineObservation.EngineState.RUNNING, 68, null, 5L,
                        now.plusSeconds(5), now.minusSeconds(1), "mcp_zap_observer"),
                new ScanEngineObservation(instanceId, sessionId, runId, "spider", "7",
                        ScanEngineObservation.EngineState.RUNNING, 68, null, 5L,
                        now.minusSeconds(1), now.plusSeconds(5), "mcp_zap_observer"))) {
            assertThat(formatter.formatJobDetail(httpHeld, 0, now, futureObs))
                    .contains("Status: START_OUTCOME_UNKNOWN",
                            "Progress: unknown (possible execution remains held)",
                            "Engine Observation Freshness: invalid (future timestamp)")
                    .doesNotContain("Status: RUNNING", "Queue Control State:", "\nProgress: 68%");
        }

        // 3c) Mismatched 5-tuple observation must NEVER assert primary RUNNING!
        ScanEngineObservation mismatchedObs = new ScanEngineObservation(
                instanceId, UUID.randomUUID(), runId, "spider", "7",
                ScanEngineObservation.EngineState.RUNNING, 68, null, 5L,
                now.minusSeconds(2), now.minusSeconds(1), "mcp_zap_observer");
        assertThat(formatter.formatJobDetail(httpHeld, 0, now, mismatchedObs))
                .contains("Status: START_OUTCOME_UNKNOWN",
                        "Progress: unknown (possible execution remains held)",
                        "Engine Observation: unavailable (no matching observation sample recorded yet)")
                .doesNotContain("Status: RUNNING", "Queue Control State:", "\nProgress: 68%");

        // 3e) Stored terminal outcomes (SUCCEEDED, FAILED, CANCELLED) must NEVER be overwritten by a late RUNNING observation!
        ScanJob terminalSucceeded = new ScanJob("http-done", ScanJobType.SPIDER_SCAN, Map.of(), now.minusSeconds(40), 2);
        terminalSucceeded.beginLaunch(new ScanJob.LaunchAttempt("attempt-s", "mcp-a", now.minusSeconds(39), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instanceId, sessionId, runId)));
        terminalSucceeded.markRunning("7");
        terminalSucceeded.markSucceeded(100);
        assertThat(formatter.formatJobDetail(terminalSucceeded, 0, now, httpObs))
                .contains("Status: SUCCEEDED", "\nProgress: 100%")
                .doesNotContain("Status: RUNNING", "Queue Control State:");

        ScanJob terminalFailed = new ScanJob("http-fail", ScanJobType.SPIDER_SCAN, Map.of(), now.minusSeconds(40), 2);
        terminalFailed.beginLaunch(new ScanJob.LaunchAttempt("attempt-f", "mcp-a", now.minusSeconds(39), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instanceId, sessionId, runId)));
        terminalFailed.markRunning("7");
        terminalFailed.markFailed("scanner failed");
        assertThat(formatter.formatJobDetail(terminalFailed, 0, now, httpObs))
                .contains("Status: FAILED")
                .doesNotContain("Status: RUNNING", "Queue Control State:");

        ScanJob terminalCancelled = new ScanJob("http-cancel", ScanJobType.SPIDER_SCAN, Map.of(), now.minusSeconds(40), 2);
        terminalCancelled.beginLaunch(new ScanJob.LaunchAttempt("attempt-x", "mcp-a", now.minusSeconds(39), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instanceId, sessionId, runId)));
        terminalCancelled.markRunning("7");
        terminalCancelled.markCancelled();
        assertThat(formatter.formatJobDetail(terminalCancelled, 0, now, httpObs))
                .contains("Status: CANCELLED")
                .doesNotContain("Status: RUNNING", "Queue Control State:");

        // A pending stop keeps the verified running state and the queue hold visible at the same time.
        ScanJob heldCancelling = new ScanJob("http-held-cancel", ScanJobType.SPIDER_SCAN, Map.of(), now.minusSeconds(40), 2);
        heldCancelling.beginLaunch(new ScanJob.LaunchAttempt("attempt-c", "mcp-a", now.minusSeconds(39), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instanceId, sessionId, runId)));
        heldCancelling.markRunning("7");
        heldCancelling.markLaunchUnknown("Launch owner is no longer live; ownership of its native scan ID is unknown");
        heldCancelling.requestCancellation(now.minusSeconds(5), now.plusSeconds(30));
        heldCancelling.scheduleCancellationRetry(now.plusSeconds(2), "Waiting for confirmation");
        assertThat(formatter.formatJobDetail(heldCancelling, 0, now, httpObs))
                .contains("Status: RUNNING\nQueue Control State: START_OUTCOME_UNKNOWN (cancellation pending)",
                        "Crawl Stop: pending", "Progress: 68%")
                .doesNotContain("Status: CANCELLED", "Last Error: Launch owner");

        // 4) Replaced/removed native numeric scan (MISSING) becomes unavailable, never surfacing recycled progress or RUNNING.
        ScanEngineObservation missingObs = new ScanEngineObservation(
                instanceId, sessionId, runId, "spider", "7",
                ScanEngineObservation.EngineState.MISSING, 40, null, 5L,
                now.minusSeconds(2), now.minusSeconds(1), "mcp_zap_observer");
        assertThat(formatter.formatJobDetail(httpHeld, 0, now, missingObs))
                .contains("Status: START_OUTCOME_UNKNOWN",
                        "Progress: unknown (possible execution remains held)",
                        "Engine Observation State: unavailable (native scan removed or replaced)",
                        "Engine Observation Progress: unavailable")
                .doesNotContain("Status: RUNNING", "Queue Control State:", "40%");

        // 5) Missing observation when observationRunId is bound reports unavailable explicitly and stays START_OUTCOME_UNKNOWN.
        assertThat(formatter.formatJobDetail(httpHeld, 0, now, null))
                .contains("Status: START_OUTCOME_UNKNOWN",
                        "Progress: unknown (possible execution remains held)",
                        "Launch Attempt ID: attempt-1",
                        "Reconciliation Version: 0",
                        "Engine Observation Run ID: " + runId,
                        "Engine Observation: unavailable (no matching observation sample recorded yet)")
                .doesNotContain("Status: RUNNING", "Queue Control State:");

        // 6) Old receipt without observationRunId emits zero observation lines and never promotes primary Status.
        ScanJob oldReceipt = new ScanJob("old-1", ScanJobType.SPIDER_SCAN, Map.of(), now.minusSeconds(40), 2);
        oldReceipt.beginLaunch(new ScanJob.LaunchAttempt("attempt-4", "mcp-a", now.minusSeconds(39), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instanceId, sessionId)));
        oldReceipt.markRunning("7");
        oldReceipt.markLaunchUnknown("Launch owner is no longer live; ownership of its native scan ID is unknown");
        assertThat(formatter.formatJobDetail(oldReceipt, 0, now, httpObs))
                .contains("Status: START_OUTCOME_UNKNOWN",
                        "Progress: unknown (possible execution remains held)")
                .doesNotContain("Engine Observation", "Status: RUNNING", "Queue Control State:");
    }
}
