package mcp.server.zap.core.history;

import mcp.gateway.core.url.UrlScope;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.DateTimeFeature;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import mcp.server.zap.core.configuration.ScanHistoryLedgerProperties;
import mcp.server.zap.core.gateway.ArtifactRecord;
import mcp.server.zap.core.gateway.GatewayRecordFactory;
import mcp.server.zap.core.gateway.TargetDescriptor;
import mcp.server.zap.core.history.ScanHistoryQuery.Key;
import mcp.server.zap.core.history.ScanHistoryStore.Candidate;
import mcp.server.zap.core.model.ResolvedScanStatus;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import mcp.server.zap.core.service.protection.ScanHistoryAccessBoundary;
import mcp.server.zap.core.service.protection.ScanJobAccessBoundary;
import mcp.server.zap.extension.api.evidence.EvidenceMetadataEnricher;
import mcp.server.zap.extension.api.evidence.EvidenceMetadataRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Queryable evidence ledger for scan jobs, direct scan starts, and report artifacts.
 */
@Service
public class ScanHistoryLedgerService {
    private static final Logger log = LoggerFactory.getLogger(ScanHistoryLedgerService.class);
    private static final String ENGINE_ZAP = "zap";
    private static final String TYPE_SCAN_JOB = "scan_job";
    private static final String TYPE_SCAN_RUN = "scan_run";
    private static final String TYPE_REPORT_ARTIFACT = "report_artifact";
    private static final int MAX_READ_BATCH = 500;
    private static final int MIN_STATUS_BATCH = 32;

    private final ScanHistoryStore historyStore;
    private final ScanJobStore scanJobStore;
    private final ScanHistoryLedgerProperties properties;
    private final ClientWorkspaceResolver clientWorkspaceResolver;
    private final GatewayRecordFactory gatewayRecordFactory;
    private final ObjectMapper objectMapper;
    private final List<EvidenceMetadataEnricher> evidenceMetadataEnrichers;
    private ScanJobAccessBoundary scanJobAccessBoundary;
    private ScanHistoryAccessBoundary scanHistoryAccessBoundary;

    @Autowired
    public ScanHistoryLedgerService(ScanHistoryStore historyStore,
                                    ScanJobStore scanJobStore,
                                    ScanHistoryLedgerProperties properties,
                                    ClientWorkspaceResolver clientWorkspaceResolver,
                                    GatewayRecordFactory gatewayRecordFactory,
                                    ObjectProvider<ObjectMapper> objectMapperProvider,
                                    ObjectProvider<EvidenceMetadataEnricher> evidenceMetadataEnricherProvider) {
        this(
                historyStore,
                scanJobStore,
                properties,
                clientWorkspaceResolver,
                gatewayRecordFactory,
                objectMapperProvider.getIfAvailable(ObjectMapper::new),
                evidenceMetadataEnricherProvider.orderedStream().toList()
        );
    }

    ScanHistoryLedgerService(ScanHistoryStore historyStore,
                             ScanJobStore scanJobStore,
                             ScanHistoryLedgerProperties properties,
                             ClientWorkspaceResolver clientWorkspaceResolver,
                             GatewayRecordFactory gatewayRecordFactory,
                             ObjectMapper objectMapper) {
        this(historyStore, scanJobStore, properties, clientWorkspaceResolver, gatewayRecordFactory, objectMapper, List.of());
    }

    ScanHistoryLedgerService(ScanHistoryStore historyStore,
                             ScanJobStore scanJobStore,
                             ScanHistoryLedgerProperties properties,
                             ClientWorkspaceResolver clientWorkspaceResolver,
                             GatewayRecordFactory gatewayRecordFactory,
                             ObjectMapper objectMapper,
                             List<EvidenceMetadataEnricher> evidenceMetadataEnrichers) {
        this.historyStore = historyStore;
        this.scanJobStore = Objects.requireNonNull(scanJobStore);
        this.properties = properties;
        this.clientWorkspaceResolver = clientWorkspaceResolver;
        this.gatewayRecordFactory = gatewayRecordFactory;
        this.objectMapper = (objectMapper == null ? new ObjectMapper() : objectMapper)
                .rebuild()
                .findAndAddModules()
                .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();
        this.evidenceMetadataEnrichers = evidenceMetadataEnrichers == null
                ? List.of()
                : evidenceMetadataEnrichers.stream()
                .filter(Objects::nonNull)
                .toList();
    }

    @Autowired(required = false)
    void setScanJobAccessBoundary(ScanJobAccessBoundary scanJobAccessBoundary) {
        this.scanJobAccessBoundary = scanJobAccessBoundary;
    }

    @Autowired(required = false)
    void setScanHistoryAccessBoundary(ScanHistoryAccessBoundary scanHistoryAccessBoundary) {
        this.scanHistoryAccessBoundary = scanHistoryAccessBoundary;
    }

    public void recordReportArtifact(String artifactLocation,
                                     String reportTemplate,
                                     String sites,
                                     Map<String, String> metadata) {
        recordReportArtifact(newLedgerId(), Instant.now(), artifactLocation, reportTemplate, sites, metadata);
    }

    /** The job digest may have committed just before a history write failed. A retry repairs that same entry. */
    public void ensureRetainedReport(ScanJob job, String path, String sha256, Instant publishedAt) {
        Instant cutoff = retentionCutoff();
        if (cutoff != null && publishedAt.isBefore(cutoff)) {
            return;
        }
        String id = "hist_" + UUID.fromString(job.getLaunchAttempt().id());
        var saved = historyStore.load(id);
        if (saved.isPresent()) {
            var entry = saved.get();
            if (!currentWorkspaceId().equals(entry.workspaceId()) || !path.equals(entry.artifactLocation())
                    || !job.getId().equals(entry.metadata().get("jobId")) || !sha256.equals(entry.metadata().get("sha256"))) {
                throw new IllegalStateException("Stored report history does not match this operation");
            }
            return;
        }
        recordReportArtifact(id, publishedAt, path, "retained-json", job.getParameters().get("targetUrl"),
                Map.of("jobId", job.getId(), "sha256", sha256, "template", "retained-json"));
    }

    private void recordReportArtifact(String id, Instant publishedAt, String artifactLocation, String reportTemplate,
                                      String sites, Map<String, String> metadata) {
        if (!hasText(artifactLocation)) {
            return;
        }
        TargetDescriptor target = gatewayRecordFactory.optionalTarget(sites, TargetDescriptor.Kind.WEB);
        String mediaType = mediaTypeFor(reportTemplate, artifactLocation);
        ArtifactRecord artifact = new ArtifactRecord(
                ENGINE_ZAP,
                artifactLocation.trim(),
                "report",
                artifactLocation.trim(),
                mediaType,
                target
        );
        recordReportArtifact(id, publishedAt, artifact, metadata);
    }

    public void recordReportArtifact(ArtifactRecord artifact, Map<String, String> metadata) {
        recordReportArtifact(newLedgerId(), Instant.now(), artifact, metadata);
    }

    private void recordReportArtifact(String id, Instant publishedAt, ArtifactRecord artifact, Map<String, String> metadata) {
        if (artifact == null || !hasText(artifact.location())) {
            return;
        }
        String operation = "report";
        String status = "generated";
        String artifactType = normalize(artifact.artifactType(), "report");
        String mediaType = normalize(artifact.mediaType(), "application/octet-stream");
        append(new ScanHistoryEntry(
                id,
                publishedAt,
                TYPE_REPORT_ARTIFACT,
                operation,
                status,
                normalize(artifact.engineId(), ENGINE_ZAP),
                artifact.target(),
                "artifact",
                artifact.location(),
                artifact.artifactId(),
                artifactType,
                artifact.location(),
                mediaType,
                currentClientId(),
                currentWorkspaceId(),
                enrichedMetadata(TYPE_REPORT_ARTIFACT, operation, status, artifact.target(), metadata)
        ));
    }

    public String listHistory(String evidenceType, String status, String targetContains, Integer requestedLimit) {
        return listHistory(evidenceType, status, targetContains, requestedLimit, null, null, null);
    }

    public String listHistory(String evidenceType, String status, String targetContains, Integer requestedLimit,
                              String from, String to, String cursor) {
        int limit = boundedLimit(requestedLimit, properties.getMaxListEntries());
        var query = new ScanHistoryQuery(normalizeNullable(evidenceType), normalizeNullable(status),
                normalizeNullable(targetContains), currentWorkspaceId(),
                ScanHistoryQuery.timestamp(from, "from"), ScanHistoryQuery.timestamp(to, "to"));
        Page page = readPage(query, limit, decodeCursor(cursor, query), true);
        List<ScanHistoryEntry> entries = page.entries();

        int days = retentionDays();
        String interval = days == 1 ? "1 day" : days + " days";
        StringBuilder output = new StringBuilder();
        output.append("Scan history ledger\n")
                .append("Scan jobs: no automatic expiry\n")
                .append("Report metadata and legacy scan records: ")
                .append(days == 0 ? "pruning disabled" : "pruned when older than " + interval).append('\n')
                .append("Entries Returned: ").append(entries.size()).append('\n');
        if (entries.isEmpty()) {
            output.append("No scan history entries match current filters.");
            return output.toString();
        }
        if (page.hasMore()) {
            output.append("Next cursor: ").append(encodeCursor(Key.of(entries.getLast()), query)).append('\n');
        }

        int index = 1;
        for (ScanHistoryEntry entry : entries) {
            output.append('\n')
                    .append(index++).append(". ")
                    .append(entry.id()).append(" [").append(entry.evidenceType()).append("]\n")
                    .append("   Recorded At: ").append(entry.recordedAt()).append('\n')
                    .append("   Operation: ").append(entry.operationKind()).append('\n')
                    .append("   Status: ").append(historyStatusLabel(entry)).append('\n')
                    .append("   Target: ").append(targetLabel(entry.target())).append('\n');
            if (isStoppedJob(entry) || isInterruptedJob(entry)) {
                String control = entry.metadata().get("queueControlState");
                if (hasText(control)) output.append("   Queue Control State: ").append(control).append('\n');
                output.append(isActiveScan(entry) ? "   Scan" : "   Crawl")
                        .append(" Outcome: ").append(unconfirmedOutcome(entry)).append('\n');
                String progress = entry.metadata().get("lastKnownProgress");
                output.append("   Progress: ").append(progress == null
                        ? entry.metadata().getOrDefault("progress", "unknown") : progress + "%").append('\n');
            }
            if (hasText(entry.backendReference())) {
                output.append("   Backend Reference: ").append(entry.backendReference()).append('\n');
            }
            if (hasText(entry.artifactLocation())) {
                output.append("   Artifact: ").append(entry.artifactLocation()).append('\n');
            }
        }
        return output.toString();
    }

    public String getHistoryEntry(String entryId) {
        String normalizedEntryId = requireText(entryId, "entryId");
        ScanHistoryEntry entry = loadEntry(normalizedEntryId);
        if (entry == null) {
            throw new IllegalArgumentException("No scan history entry found for ID: " + normalizedEntryId);
        }
        if (scanHistoryAccessBoundary != null && !scanHistoryAccessBoundary.canCurrentRequesterAccess(entry)) {
            throw new IllegalArgumentException("No scan history entry found for ID: " + normalizedEntryId);
        }

        StringBuilder output = new StringBuilder();
        output.append("Scan history entry\n")
                .append("Entry ID: ").append(entry.id()).append('\n')
                .append("Recorded At: ").append(entry.recordedAt()).append('\n')
                .append("Evidence Type: ").append(entry.evidenceType()).append('\n')
                .append("Operation: ").append(entry.operationKind()).append('\n')
                .append("Status: ").append(historyStatusLabel(entry)).append('\n')
                .append("Engine: ").append(entry.engineId()).append('\n')
                .append("Target: ").append(targetLabel(entry.target())).append('\n')
                .append("Execution Mode: ").append(valueOrDefault(entry.executionMode(), "unknown")).append('\n')
                .append("Client: ").append(valueOrDefault(entry.clientId(), "anonymous")).append('\n')
                .append("Workspace: ").append(valueOrDefault(entry.workspaceId(), "default-workspace")).append('\n');
        if (hasText(entry.backendReference())) {
            output.append("Backend Reference: ").append(entry.backendReference()).append('\n');
        }
        if (hasText(entry.artifactLocation())) {
            output.append("Artifact Type: ").append(valueOrDefault(entry.artifactType(), "artifact")).append('\n')
                    .append("Artifact Location: ").append(entry.artifactLocation()).append('\n')
                    .append("Media Type: ").append(valueOrDefault(entry.mediaType(), "unknown")).append('\n');
        }
        if (!entry.metadata().isEmpty()) {
            output.append("Metadata:\n");
            entry.metadata().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(item -> output.append("- ").append(item.getKey()).append(": ").append(item.getValue()).append('\n'));
        }
        return output.toString().trim();
    }

    public String exportHistory(String evidenceType, String status, String targetContains, Integer requestedLimit) {
        int limit = boundedLimit(requestedLimit, properties.getMaxExportEntries());
        List<ScanHistoryEntry> entries = queryEntries(evidenceType, status, targetContains, limit);
        Map<String, Object> export = new LinkedHashMap<>();
        export.put("version", 1);
        export.put("generatedAt", Instant.now().toString());
        export.put("retentionDays", retentionDays());
        export.put("entryCount", entries.size());
        export.put("entries", entries.stream().map(this::exportEntry).toList());
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(export);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to export scan history ledger", e);
        }
    }

    public String exportReleaseEvidence(String releaseName, String targetContains, Integer requestedLimit) {
        int limit = boundedLimit(requestedLimit, properties.getMaxExportEntries());
        List<ScanHistoryEntry> entries = queryEntries(null, null, targetContains, limit);

        Map<String, Object> export = new LinkedHashMap<>();
        export.put("version", 1);
        export.put("purpose", "release_evidence");
        export.put("releaseName", valueOrDefault(releaseName, "unnamed-release"));
        export.put("generatedAt", Instant.now().toString());
        export.put("retentionDays", retentionDays());
        export.put("filters", releaseEvidenceFilters(targetContains, limit));
        export.put("summary", releaseEvidenceSummary(entries));
        export.put("warnings", releaseEvidenceWarnings(entries, limit));
        export.put("entries", entries.stream().map(this::exportEntry).toList());
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(export);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to export release evidence bundle", e);
        }
    }

    public String exportCustomerHandoff(String handoffName, String targetContains, Integer requestedLimit) {
        int limit = boundedLimit(requestedLimit, properties.getMaxExportEntries());
        List<ScanHistoryEntry> entries = queryEntries(null, null, targetContains, limit);
        CustomerEvidenceCoverage coverage = customerEvidenceCoverage(entries);
        List<String> notes = customerHandoffNotes(entries, limit, coverage);
        List<String> targets = releaseEvidenceTargets(entries);

        StringBuilder output = new StringBuilder();
        output.append("Customer Evidence Handoff\n")
                .append("Handoff: ").append(valueOrDefault(handoffName, "unnamed-handoff")).append('\n')
                .append("Generated At: ").append(Instant.now()).append('\n')
                .append("Evidence Window: ").append(customerEvidenceWindowLabel(targetContains)).append('\n')
                .append("Readiness: ").append(customerReadiness(entries, notes, coverage)).append('\n');

        output.append('\n').append("Targets\n");
        if (targets.isEmpty()) {
            output.append("- none matched\n");
        } else {
            targets.forEach(target -> output.append("- ").append(target).append('\n'));
        }

        output.append('\n').append("Coverage Summary\n")
                .append("- Evidence entries reviewed: ").append(entries.size()).append('\n')
                .append("- Scan evidence included: ").append(yesNo(entries.stream().anyMatch(this::isScanEvidence))).append('\n')
                .append("- Report evidence included: ").append(yesNo(entries.stream().anyMatch(this::isReportArtifact))).append('\n')
                .append("- Terminal queued scans: ").append(entries.stream().filter(this::isTerminalScanJob).count()).append('\n')
                .append("- Unfinished queued scans: ").append(entries.stream().filter(this::isNonTerminalScanJob).count()).append('\n');

        appendCustomerAcceptanceChecklist(output, entries, limit, coverage);

        output.append('\n').append("Review Notes\n");
        if (notes.isEmpty()) {
            output.append("- none\n");
        } else {
            notes.forEach(note -> output.append("- ").append(note).append('\n'));
        }

        output.append('\n').append("Evidence Included\n");
        if (entries.isEmpty()) {
            output.append("- No evidence matched this handoff window.\n");
        } else {
            entries.forEach(entry -> appendCustomerEvidenceLine(output, entry));
        }

        output.append('\n').append("Customer-Safe Redaction Contract\n")
                .append("- Raw ledger IDs: excluded\n")
                .append("- Backend scan references: excluded\n")
                .append("- Internal client and tenancy IDs: excluded\n")
                .append("- Internal artifact paths: excluded\n")
                .append("- Raw metadata and idempotency keys: excluded\n")
                .append("- Internal filter selector: excluded\n");

        output.append('\n').append("Customer Package Contents\n")
                .append("- Include this summary.\n")
                .append("- Attach reviewed report files separately.\n")
                .append("- Keep raw ledger JSON internal unless it has been explicitly reviewed and redacted.\n");

        output.append('\n').append("Operator Reminder\n")
                .append("- Use the readiness value and checklist as the package gate.\n")
                .append("- Record accepted caveats in the internal release or pilot record.\n");
        return output.toString().trim();
    }

    public boolean hasVisibleScanEvidenceForTarget(String targetUrl) {
        if (!hasText(targetUrl)) return false;
        String host;
        try {
            host = URI.create(targetUrl.trim()).getHost();
        } catch (IllegalArgumentException _) {
            return false;
        }
        if (host == null) return false;
        String normalizedHost = host.toLowerCase(Locale.ROOT);
        if (normalizedHost.endsWith(".")) normalizedHost = normalizedHost.substring(0, normalizedHost.length() - 1);
        return visibleScanTargets(normalizedHost).anyMatch(url -> targetContains(url, targetUrl));
    }

    public List<String> visibleScanTargetBaseUrls() {
        return visibleScanTargets(null)
                .map(this::inventoryUrl)
                .filter(Objects::nonNull)
                .distinct()
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .toList();
    }

    /** Apply extension vetoes before matching a target, even when more than one page is needed. */
    private Stream<String> visibleScanTargets(String host) {
        pruneExpired();
        String workspace = currentWorkspaceId();
        var requesters = clientWorkspaceResolver.requesterIdsForWorkspace(workspace);
        // A job match can satisfy an access check without reading the legacy scan ledger.
        Supplier<Stream<String>> queued = () -> historyStore.jobTargetsByPage(workspace, requesters, host,
                hasCustomAccessRules() ? this::jobTargetAccess : null);
        Supplier<Stream<String>> stored = () -> historyStore.ledgerTargets(workspace, host,
                scanHistoryAccessBoundary == null ? null : this::canReadEntry);
        return Stream.of(queued, stored).flatMap(Supplier::get).filter(this::hasText);
    }

    public List<String> visibleScanTargetHosts() {
        return visibleScanTargetBaseUrls().stream()
                .map(this::hostLabel)
                .filter(this::hasText)
                .distinct()
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .toList();
    }

    private Map<String, Object> releaseEvidenceFilters(String targetContains, int limit) {
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("targetContains", normalizeNullable(targetContains));
        filters.put("limit", limit);
        return filters;
    }

    private Map<String, Object> releaseEvidenceSummary(List<ScanHistoryEntry> entries) {
        List<String> targets = releaseEvidenceTargets(entries);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("entryCount", entries.size());
        summary.put("byEvidenceType", countBy(entries, ScanHistoryEntry::evidenceType));
        summary.put("byStatus", countBy(entries, ScanHistoryEntry::status));
        summary.put("targetCount", targets.size());
        summary.put("targets", targets);
        summary.put("firstRecordedAt", recordedAtBound(entries, true));
        summary.put("lastRecordedAt", recordedAtBound(entries, false));
        summary.put("hasScanEvidence", entries.stream().anyMatch(this::isScanEvidence));
        summary.put("hasReportArtifact", entries.stream().anyMatch(this::isReportArtifact));
        summary.put("nonTerminalScanJobs", entries.stream().filter(this::isNonTerminalScanJob).count());
        return summary;
    }

    private Map<String, Integer> countBy(
            List<ScanHistoryEntry> entries,
            Function<ScanHistoryEntry, String> classifier
    ) {
        TreeMap<String, Integer> counts = new TreeMap<>();
        for (ScanHistoryEntry entry : entries) {
            String key = valueOrDefault(classifier.apply(entry), "unknown");
            counts.merge(key, 1, Integer::sum);
        }
        return counts;
    }

    private List<String> releaseEvidenceTargets(List<ScanHistoryEntry> entries) {
        TreeSet<String> targets = new TreeSet<>();
        for (ScanHistoryEntry entry : entries) {
            String target = targetLabel(entry.target());
            if (hasText(target)) {
                targets.add(target);
            }
        }
        return List.copyOf(targets);
    }

    private String recordedAtBound(List<ScanHistoryEntry> entries, boolean first) {
        return entries.stream()
                .map(ScanHistoryEntry::recordedAt)
                .filter(Objects::nonNull)
                .reduce((left, right) -> first
                        ? (left.isBefore(right) ? left : right)
                        : (left.isAfter(right) ? left : right))
                .map(Instant::toString)
                .orElse(null);
    }

    private List<String> releaseEvidenceWarnings(List<ScanHistoryEntry> entries, int limit) {
        ArrayList<String> warnings = new ArrayList<>();
        if (entries.isEmpty()) {
            warnings.add("No scan history entries matched the requested evidence window.");
            return warnings;
        }
        if (entries.stream().noneMatch(this::isScanEvidence)) {
            warnings.add("No scan evidence entries were included; run or queue at least one scan before using this for release sign-off.");
        }
        if (entries.stream().noneMatch(this::isReportArtifact)) {
            warnings.add("No report artifact entries were included; generate a report before attaching this to a release or pilot handoff.");
        }
        long nonTerminalScanJobs = entries.stream().filter(this::isAwaitingCompletion).count();
        if (nonTerminalScanJobs > 0) {
            warnings.add(nonTerminalScanJobs + " queued scan job(s) are not terminal; wait for completion or use a tighter filter before final sign-off.");
        }
        if (entries.stream().anyMatch(this::isTrackingLost)) {
            warnings.add(ScanJob.TRACKING_LOST_MESSAGE);
        }
        addStoppedWarnings(entries, warnings);
        if (entries.size() >= limit) {
            warnings.add("Evidence entry count reached the export limit; increase limit if the reviewer needs the full evidence window.");
        }
        return warnings;
    }

    private boolean isScanEvidence(ScanHistoryEntry entry) {
        return TYPE_SCAN_JOB.equalsIgnoreCase(entry.evidenceType())
                || TYPE_SCAN_RUN.equalsIgnoreCase(entry.evidenceType());
    }

    private boolean isReportArtifact(ScanHistoryEntry entry) {
        return TYPE_REPORT_ARTIFACT.equalsIgnoreCase(entry.evidenceType());
    }

    private boolean isNonTerminalScanJob(ScanHistoryEntry entry) {
        return TYPE_SCAN_JOB.equalsIgnoreCase(entry.evidenceType()) && !isTerminalScanJob(entry);
    }

    private boolean isAwaitingCompletion(ScanHistoryEntry entry) {
        return isNonTerminalScanJob(entry) && !isTrackingLost(entry) && !isHeldStop(entry);
    }

    private boolean isHeldStop(ScanHistoryEntry entry) {
        return (isStoppedJob(entry) || isInterruptedJob(entry)) && entry.metadata().containsKey("queueControlState");
    }

    private boolean isTrackingLost(ScanHistoryEntry entry) {
        return TYPE_SCAN_JOB.equalsIgnoreCase(entry.evidenceType())
                && ScanJobStatus.TRACKING_LOST.name().equalsIgnoreCase(entry.status());
    }

    private String historyStatusLabel(ScanHistoryEntry entry) {
        if (!isTrackingLost(entry)) return entry.status();
        return entry.status() + " — " + trackingLostSummary(entry);
    }

    private String trackingLostSummary(ScanHistoryEntry entry) {
        String progress = entry.metadata().get("lastKnownProgress");
        return hasText(progress)
                ? ScanJob.TRACKING_LOST_MESSAGE + " Last known progress: " + progress + "%."
                : ScanJob.TRACKING_LOST_MESSAGE;
    }

    private boolean isTerminalScanJob(ScanHistoryEntry entry) {
        return TYPE_SCAN_JOB.equalsIgnoreCase(entry.evidenceType())
                && isTerminalStatus(entry.status()) && !isHeldStop(entry);
    }

    private boolean isFailedOrCancelledScanJob(ScanHistoryEntry entry) {
        return TYPE_SCAN_JOB.equalsIgnoreCase(entry.evidenceType())
                && ("failed".equalsIgnoreCase(entry.status()) || "cancelled".equalsIgnoreCase(entry.status()));
    }

    private boolean isDirectScanRun(ScanHistoryEntry entry) {
        return TYPE_SCAN_RUN.equalsIgnoreCase(entry.evidenceType());
    }

    private boolean isTerminalStatus(String status) {
        return "succeeded".equalsIgnoreCase(status)
                || "stopped".equalsIgnoreCase(status)
                || "interrupted".equalsIgnoreCase(status)
                || "failed".equalsIgnoreCase(status)
                || "cancelled".equalsIgnoreCase(status);
    }

    private CustomerEvidenceCoverage customerEvidenceCoverage(List<ScanHistoryEntry> entries) {
        Map<String, TargetEvidenceBuilder> targetCoverage = new TreeMap<>();
        for (ScanHistoryEntry entry : entries) {
            if (!isScanEvidence(entry) && !isReportArtifact(entry)) {
                continue;
            }
            String key = customerTargetKey(entry.target());
            TargetEvidenceBuilder builder = targetCoverage.computeIfAbsent(
                    key,
                    ignored -> new TargetEvidenceBuilder(targetLabel(entry.target()))
            );
            if (isScanEvidence(entry)) {
                builder.hasScanEvidence = true;
            }
            if (isTerminalScanJob(entry)) {
                builder.hasTerminalQueuedScanEvidence = true;
            }
            if (isDirectScanRun(entry)) {
                builder.hasDirectScanEvidence = true;
            }
            if (isReportArtifact(entry)) {
                builder.hasReportArtifact = true;
            }
        }
        List<TargetEvidenceCoverage> targets = targetCoverage.values().stream()
                .map(TargetEvidenceBuilder::build)
                .toList();
        return new CustomerEvidenceCoverage(targets);
    }

    private String customerTargetKey(TargetDescriptor target) {
        if (target == null) {
            return "target:all";
        }
        if (hasText(target.baseUrl())) {
            return "url:" + canonicalTargetUrl(target.baseUrl());
        }
        if (hasText(target.displayName())) {
            return "label:" + target.displayName().trim().toLowerCase(Locale.ROOT);
        }
        return "target:all";
    }

    private String canonicalTargetUrl(String value) {
        String normalizedValue = value.trim();
        try {
            URI uri = URI.create(normalizedValue);
            String scheme = valueOrDefault(uri.getScheme(), "").toLowerCase(Locale.ROOT);
            String host = valueOrDefault(uri.getHost(), "").toLowerCase(Locale.ROOT);
            if (!hasText(scheme) || !hasText(host)) {
                return normalizedValue.toLowerCase(Locale.ROOT);
            }
            int port = normalizedPort(scheme, uri.getPort());
            return scheme + "://" + host + (port >= 0 ? ":" + port : "") + normalizedTargetPath(uri);
        } catch (IllegalArgumentException ignored) {
            return normalizedValue.toLowerCase(Locale.ROOT);
        }
    }

    private int normalizedPort(String scheme, int port) {
        if (port == 80 && "http".equalsIgnoreCase(scheme)) {
            return -1;
        }
        if (port == 443 && "https".equalsIgnoreCase(scheme)) {
            return -1;
        }
        return port;
    }

    private String normalizedTargetPath(URI uri) {
        String path = uri.normalize().getPath();
        if (!hasText(path)) {
            return "/";
        }
        String trimmed = path.trim();
        while (trimmed.length() > 1 && trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private List<String> customerHandoffNotes(
            List<ScanHistoryEntry> entries,
            int limit,
            CustomerEvidenceCoverage coverage
    ) {
        ArrayList<String> notes = new ArrayList<>();
        if (entries.isEmpty()) {
            notes.add("No scan or report evidence matched the selected handoff window.");
            return notes;
        }
        boolean hasScanEvidence = entries.stream().anyMatch(this::isScanEvidence);
        boolean hasReportArtifact = entries.stream().anyMatch(this::isReportArtifact);
        if (!hasScanEvidence) {
            notes.add("No scan evidence was included; run or queue at least one scan before customer sign-off.");
        }
        if (!hasReportArtifact) {
            notes.add("No report evidence was included; generate and review a report before customer handoff.");
        }
        if (hasScanEvidence && hasReportArtifact && !coverage.hasCompleteScanReportTarget()) {
            notes.add("No target has both scan evidence and report evidence; use a tighter target filter or add the missing evidence before customer sign-off.");
        } else if (coverage.hasIncompleteTargets()) {
            notes.add("Some targets are missing either scan evidence or report evidence: "
                    + String.join(", ", coverage.incompleteTargetLabels()) + ".");
        }
        if (coverage.hasDirectOnlyScanTargets()) {
            notes.add("Some targets only have direct scan launch evidence; terminal queued completion is not proven for: "
                    + String.join(", ", coverage.directOnlyScanTargetLabels()) + ".");
        }
        long unfinishedJobs = entries.stream().filter(this::isAwaitingCompletion).count();
        if (unfinishedJobs > 0) {
            notes.add(unfinishedJobs + " queued scan job(s) are not finished; wait for completion or document the caveat.");
        }
        if (entries.stream().anyMatch(this::isTrackingLost)) {
            notes.add(ScanJob.TRACKING_LOST_MESSAGE);
        }
        long failedOrCancelledJobs = entries.stream().filter(this::isFailedOrCancelledScanJob).count();
        if (failedOrCancelledJobs > 0) {
            notes.add(failedOrCancelledJobs + " queued scan job(s) ended failed or cancelled; do not present this as clean evidence without explanation.");
        }
        addStoppedWarnings(entries, notes);
        if (entries.size() >= limit) {
            notes.add("The handoff reached the export limit; narrow the target filter or increase the limit before final packaging.");
        }
        return notes;
    }

    private String customerEvidenceWindowLabel(String targetContains) {
        return hasText(targetContains) ? "filtered selection" : "all visible evidence";
    }

    private String customerReadiness(
            List<ScanHistoryEntry> entries,
            List<String> notes,
            CustomerEvidenceCoverage coverage
    ) {
        if (entries.isEmpty()
                || entries.stream().noneMatch(this::isScanEvidence)
                || entries.stream().noneMatch(this::isReportArtifact)
                || !coverage.hasCompleteScanReportTarget()
                || entries.stream().anyMatch(this::isFailedOrCancelledScanJob)) {
            return "FAIL";
        }
        return notes.isEmpty() ? "PASS" : "CAVEAT";
    }

    private void appendCustomerAcceptanceChecklist(
            StringBuilder output,
            List<ScanHistoryEntry> entries,
            int limit,
            CustomerEvidenceCoverage coverage
    ) {
        output.append('\n').append("Acceptance Checklist\n");
        appendChecklistLine(output, "Evidence window has entries", !entries.isEmpty());
        appendChecklistLine(output, "Scan evidence is included", entries.stream().anyMatch(this::isScanEvidence));
        appendChecklistLine(output, "Report evidence is included", entries.stream().anyMatch(this::isReportArtifact));
        appendChecklistLine(output, "At least one target has scan and report evidence", coverage.hasCompleteScanReportTarget());
        appendChecklistLine(output, "Terminal queued scan evidence is included", entries.stream().anyMatch(this::isTerminalScanJob));
        appendChecklistLine(output, "No target relies only on direct scan launch evidence", !coverage.hasDirectOnlyScanTargets());
        appendChecklistLine(output, "No unfinished queued scans", entries.stream().noneMatch(this::isNonTerminalScanJob));
        appendChecklistLine(output, "Evidence window stayed within export limit", entries.size() < limit);
    }

    private void appendChecklistLine(StringBuilder output, String label, boolean passed) {
        output.append("- [").append(passed ? 'x' : ' ').append("] ").append(label).append('\n');
    }

    private record CustomerEvidenceCoverage(List<TargetEvidenceCoverage> targets) {
        boolean hasCompleteScanReportTarget() {
            return targets.stream().anyMatch(TargetEvidenceCoverage::hasScanAndReportEvidence);
        }

        boolean hasIncompleteTargets() {
            return targets.stream().anyMatch(target -> !target.hasScanAndReportEvidence());
        }

        List<String> incompleteTargetLabels() {
            return targets.stream()
                    .filter(target -> !target.hasScanAndReportEvidence())
                    .map(TargetEvidenceCoverage::label)
                    .toList();
        }

        boolean hasDirectOnlyScanTargets() {
            return targets.stream().anyMatch(TargetEvidenceCoverage::hasDirectOnlyScanEvidence);
        }

        List<String> directOnlyScanTargetLabels() {
            return targets.stream()
                    .filter(TargetEvidenceCoverage::hasDirectOnlyScanEvidence)
                    .map(TargetEvidenceCoverage::label)
                    .toList();
        }
    }

    private record TargetEvidenceCoverage(
            String label,
            boolean hasScanEvidence,
            boolean hasReportArtifact,
            boolean hasTerminalQueuedScanEvidence,
            boolean hasDirectScanEvidence
    ) {
        boolean hasScanAndReportEvidence() {
            return hasScanEvidence && hasReportArtifact;
        }

        boolean hasDirectOnlyScanEvidence() {
            return hasDirectScanEvidence && !hasTerminalQueuedScanEvidence;
        }
    }

    private static final class TargetEvidenceBuilder {
        private final String label;
        private boolean hasScanEvidence;
        private boolean hasReportArtifact;
        private boolean hasTerminalQueuedScanEvidence;
        private boolean hasDirectScanEvidence;

        private TargetEvidenceBuilder(String label) {
            this.label = label;
        }

        private TargetEvidenceCoverage build() {
            return new TargetEvidenceCoverage(
                    label,
                    hasScanEvidence,
                    hasReportArtifact,
                    hasTerminalQueuedScanEvidence,
                    hasDirectScanEvidence
            );
        }
    }

    private void appendCustomerEvidenceLine(StringBuilder output, ScanHistoryEntry entry) {
        String target = targetLabel(entry.target());
        if (isReportArtifact(entry)) {
            output.append("- Report: ")
                    .append(formatMediaType(entry.mediaType()))
                    .append(" report generated for ").append(target)
                    .append(" at ").append(entry.recordedAt())
                    .append(". Attach the reviewed report file separately.\n");
            return;
        }
        if (TYPE_SCAN_JOB.equalsIgnoreCase(entry.evidenceType())) {
            boolean trackingLost = isTrackingLost(entry);
            output.append("- Queued Scan: ")
                    .append(formatOperation(entry.operationKind()))
                    .append(" for ").append(target)
                    .append(" - ").append(trackingLost ? trackingLostSummary(entry) : formatStatus(entry.status()));
            String progress = entry.metadata().get("lastKnownProgress");
            if ("ajax_spider".equals(entry.operationKind())) {
                output.append(", progress unavailable");
            } else if (hasText(progress) && !trackingLost) {
                output.append(", progress ").append(progress).append('%');
            }
            if (isStoppedJob(entry) || isInterruptedJob(entry)) {
                if ("unknown".equals(entry.metadata().get("progress"))) output.append(", progress unknown");
                output.append(isActiveScan(entry) ? ", scan" : ", crawl")
                        .append(" outcome ").append(unconfirmedOutcome(entry));
                if (isHeldStop(entry)) output.append(", queue slot still held");
            }
            if ("true".equalsIgnoreCase(entry.metadata().get("authenticated"))) {
                output.append(trackingLost ? " Authenticated." : ", authenticated");
            }
            output.append(trackingLost ? " Recorded at " : ", recorded ").append(entry.recordedAt()).append('\n');
            return;
        }
        if (isDirectScanRun(entry)) {
            output.append("- Direct Scan Start: ")
                    .append(formatOperation(entry.operationKind()))
                    .append(" for ").append(target)
                    .append(" - launch recorded at ").append(entry.recordedAt())
                    .append("; terminal completion is not proven by this entry.\n");
            return;
        }
        output.append("- Evidence: ")
                .append(formatOperation(entry.operationKind()))
                .append(" for ").append(target)
                .append(" - ").append(formatStatus(entry.status()))
                .append(", recorded ").append(entry.recordedAt()).append('\n');
    }

    private boolean isStoppedJob(ScanHistoryEntry entry) {
        return TYPE_SCAN_JOB.equals(entry.evidenceType())
                && ("stopped".equals(entry.status()) || ("succeeded".equals(entry.status()) && isBrowserCrawl(entry)));
    }

    private boolean isInterruptedJob(ScanHistoryEntry entry) {
        return TYPE_SCAN_JOB.equals(entry.evidenceType()) && "interrupted".equals(entry.status());
    }

    private String unconfirmedOutcome(ScanHistoryEntry entry) {
        return isInterruptedJob(entry) ? "UNCONFIRMED" : "unknown (ZAP reports stopped)";
    }

    private boolean isActiveScan(ScanHistoryEntry entry) {
        return "active_scan".equals(entry.operationKind()) || "active_scan_as_user".equals(entry.operationKind());
    }

    private boolean isBrowserCrawl(ScanHistoryEntry entry) {
        return "ajax_spider".equals(entry.operationKind()) || "client_spider".equals(entry.operationKind());
    }

    private void addStoppedWarnings(List<ScanHistoryEntry> entries, List<String> warnings) {
        if (entries.stream().anyMatch(this::isInterruptedJob)) {
            warnings.add("ZAP restarted before a run reported its final outcome. Coverage is unconfirmed.");
        }
        if (entries.stream().filter(this::isInterruptedJob).anyMatch(this::isHeldStop)) {
            warnings.add("An interrupted run still holds its queue slot pending settlement.");
        }
        if (entries.stream().filter(this::isStoppedJob).anyMatch(this::isHeldStop)) {
            warnings.add("A stopped run still holds its queue slot pending reconciliation.");
        }
        if (entries.stream().filter(this::isStoppedJob).anyMatch(this::isBrowserCrawl)) {
            warnings.add("Browser crawl completion is unconfirmed. ZAP reports a stop without an outcome. Review crawl coverage.");
        }
        if (entries.stream().filter(this::isStoppedJob).anyMatch(entry -> !isBrowserCrawl(entry))) {
            warnings.add("A scan stopped with an unconfirmed outcome. Verify coverage before sign-off.");
        }
    }

    private String formatOperation(String value) {
        String normalized = valueOrDefault(value, "scan")
                .replace('-', '_')
                .replace(' ', '_')
                .toLowerCase(Locale.ROOT);
        StringBuilder output = new StringBuilder();
        for (String part : normalized.split("_+")) {
            if (!hasText(part)) {
                continue;
            }
            if (!output.isEmpty()) {
                output.append(' ');
            }
            output.append(part.substring(0, 1).toUpperCase(Locale.ROOT));
            if (part.length() > 1) {
                output.append(part.substring(1));
            }
        }
        return output.isEmpty() ? "Scan" : output.toString();
    }

    private String formatStatus(String value) {
        String normalized = valueOrDefault(value, "unknown").toLowerCase(Locale.ROOT);
        return normalized.substring(0, 1).toUpperCase(Locale.ROOT) + normalized.substring(1);
    }

    private String formatMediaType(String mediaType) {
        String normalized = valueOrDefault(mediaType, "report").toLowerCase(Locale.ROOT);
        if (normalized.contains("json")) {
            return "JSON";
        }
        if (normalized.contains("html")) {
            return "HTML";
        }
        if (normalized.contains("xml")) {
            return "XML";
        }
        if (normalized.contains("markdown")) {
            return "Markdown";
        }
        return "Generated";
    }

    private String yesNo(boolean value) {
        return value ? "yes" : "no";
    }

    private Map<String, Object> exportEntry(ScanHistoryEntry entry) {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("id", entry.id());
        output.put("recordedAt", entry.recordedAt() == null ? null : entry.recordedAt().toString());
        output.put("evidenceType", entry.evidenceType());
        output.put("operationKind", entry.operationKind());
        output.put("status", entry.status());
        output.put("engineId", entry.engineId());
        output.put("target", exportTarget(entry.target()));
        output.put("executionMode", entry.executionMode());
        output.put("backendReference", entry.backendReference());
        output.put("artifactId", entry.artifactId());
        output.put("artifactType", entry.artifactType());
        output.put("artifactLocation", entry.artifactLocation());
        output.put("mediaType", entry.mediaType());
        output.put("clientId", entry.clientId());
        output.put("workspaceId", entry.workspaceId());
        output.put("metadata", entry.metadata());
        return output;
    }

    private Map<String, Object> exportTarget(TargetDescriptor target) {
        Map<String, Object> output = new LinkedHashMap<>();
        if (target == null) {
            output.put("kind", "WEB");
            output.put("baseUrl", null);
            output.put("displayName", "All targets");
            return output;
        }
        output.put("kind", target.kind() == null ? "WEB" : target.kind().name());
        output.put("baseUrl", target.baseUrl());
        output.put("displayName", target.displayName());
        return output;
    }

    private ScanHistoryEntry append(ScanHistoryEntry entry) {
        pruneExpired();
        return historyStore.append(entry);
    }

    private Map<String, String> enrichedMetadata(String evidenceType,
                                                 String operationKind,
                                                 String status,
                                                 TargetDescriptor target,
                                                 Map<String, String> metadata) {
        Map<String, String> enriched = new LinkedHashMap<>();
        putMetadata(enriched, metadata);
        if (evidenceMetadataEnrichers.isEmpty()) {
            return enriched;
        }

        String targetUrl = target == null ? null : target.baseUrl();
        for (EvidenceMetadataEnricher enricher : evidenceMetadataEnrichers) {
            try {
                Map<String, String> extensionMetadata = enricher.enrichEvidenceMetadata(new EvidenceMetadataRequest(
                        evidenceType,
                        operationKind,
                        status,
                        targetUrl,
                        enriched
                ));
                putMetadata(enriched, extensionMetadata);
            } catch (RuntimeException e) {
                log.warn("Evidence metadata enricher {} failed for evidence type {} and status {}; skipping provider",
                        enricher.getClass().getName(), evidenceType, status, e);
            }
        }
        return enriched;
    }

    private void putMetadata(Map<String, String> target, Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return;
        }
        source.forEach((key, value) -> {
            if (hasText(key) && value != null) {
                target.putIfAbsent(key.trim(), value);
            }
        });
    }

    private ScanHistoryEntry loadEntry(String entryId) {
        if (entryId.startsWith("job:")) {
            String jobId = entryId.substring("job:".length());
            return projectJobs(scanJobStore.load(jobId).stream()).findFirst().orElse(null);
        }
        return historyStore.load(entryId)
                .filter(this::canReadEntry)
                .orElse(null);
    }

    private List<ScanHistoryEntry> queryEntries(String evidenceType,
                                                String status,
                                                String targetContains,
                                                int limit) {
        var query = new ScanHistoryQuery(normalizeNullable(evidenceType), normalizeNullable(status),
                normalizeNullable(targetContains), currentWorkspaceId());
        return readPage(query, limit, null, false).entries();
    }

    private record Page(List<ScanHistoryEntry> entries, boolean hasMore) {}

    // A cursor is a position, never an access grant. Reject accidental reuse with different filters
    // without putting the workspace or the target search string in the token.
    private String encodeCursor(Key key, ScanHistoryQuery query) {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        byte[] position = objectMapper.writeValueAsBytes(key);
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(objectMapper.writeValueAsBytes(query));
            return encoder.encodeToString(position) + "." + encoder.encodeToString(digest.digest(position));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private Key decodeCursor(String cursor, ScanHistoryQuery query) {
        if (!hasText(cursor)) return null;
        String token = cursor.trim();
        int separator = token.indexOf('.');
        if (separator > 0 && token.length() <= 2048) {
            try {
                var key = objectMapper.readValue(Base64.getUrlDecoder().decode(token.substring(0, separator)), Key.class);
                if (key != null && key.recordedAt() != null && hasText(key.id()) && encodeCursor(key, query).equals(token)) {
                    return key;
                }
            } catch (IllegalArgumentException | tools.jackson.core.JacksonException _) {
                // Keep parse errors and client-supplied data out of the tool response.
            }
        }
        throw new IllegalArgumentException("Invalid cursor. Use the previous page's cursor with the same filters and workspace.");
    }

    private Page readPage(ScanHistoryQuery query, int limit, Key after, boolean paginate) {
        pruneExpired();
        var requesters = clientWorkspaceResolver.requesterIdsForWorkspace(query.workspaceId());
        boolean filterProjectedStatus = "stopped".equalsIgnoreCase(query.status())
                || "interrupted".equalsIgnoreCase(query.status())
                || "running".equalsIgnoreCase(query.status())
                || "start_outcome_unknown".equalsIgnoreCase(query.status())
                || "tracking_lost".equalsIgnoreCase(query.status())
                || "succeeded".equalsIgnoreCase(query.status());
        // A status filter can discard many candidates. Keep small pages batched even for limit=1.
        int minimum = filterProjectedStatus ? MIN_STATUS_BATCH : 1;
        int batch = Math.clamp(limit, minimum, MAX_READ_BATCH);
        // Ordinary pages can establish a next cursor from one extra key without loading its row.
        var keys = historyStore.candidates(query, requesters, after, batch + (paginate ? 1 : 0))
                .filter(candidate -> matchesTarget(query, candidate))
                .map(Candidate::key)
                .iterator();

        var entries = new ArrayList<ScanHistoryEntry>();
        boolean checkLookahead = hasCustomAccessRules() || filterProjectedStatus;
        int take = batch;
        while (keys.hasNext()) {
            // Access rules and terminal observations can both disqualify the lookahead row.
            if (entries.size() == limit && !checkLookahead) return new Page(entries, true);
            var visible = loadVisibleBatch(query, keys, take);
            for (var entry : visible) {
                if (entries.size() == limit) return new Page(entries, paginate);
                entries.add(entry);
            }
            if (!paginate && entries.size() == limit) return new Page(entries, false);
            take = visible.isEmpty() ? batch : Math.clamp((long) limit - entries.size(), minimum, batch);
        }
        return new Page(entries, false);
    }

    private boolean matchesTarget(ScanHistoryQuery query, Candidate candidate) {
        if (query.targetContains() == null || !candidate.key().isJob()) return true;
        // Match the displayed, decoded URL. Raw JSON can contain query strings and escaped paths.
        var target = gatewayRecordFactory.optionalTarget(candidate.jobTarget(), TargetDescriptor.Kind.WEB);
        return targetMatches(query.targetContains(), target, null);
    }

    private List<ScanHistoryEntry> loadVisibleBatch(ScanHistoryQuery query, Iterator<Key> candidates, int take) {
        var keys = new ArrayList<Key>(take);
        while (keys.size() < take && candidates.hasNext()) keys.add(candidates.next());
        var jobIds = keys.stream().filter(Key::isJob).map(Key::jobId).toList();
        var storedIds = keys.stream().filter(key -> !key.isJob()).map(Key::id).toList();
        var visible = new HashMap<Key, ScanHistoryEntry>();
        projectJobs(historyStore.jobsById(jobIds).stream())
                .filter(this::canReadEntry)
                .forEach(entry -> visible.put(Key.of(entry), entry));
        historyStore.entriesById(storedIds).stream()
                .filter(this::canReadEntry)
                .forEach(entry -> visible.put(Key.of(entry), entry));
        // A job can complete between the key and row reads. Skip moved rows and refill in order.
        return keys.stream().map(visible::get).filter(Objects::nonNull).filter(entry -> matches(query, entry)).toList();
    }

    private Stream<ScanHistoryEntry> projectJobs(Stream<ScanJob> candidates) {
        var jobs = candidates.filter(this::canReadJob).toList();
        if (jobs.isEmpty()) return Stream.empty();
        var observations = scanJobStore.loadTerminalObservations(jobs);
        Instant now = Instant.now();
        return jobs.stream().map(job -> fromScanJob(job, observations.get(job.getId()), now));
    }

    private ScanHistoryEntry fromScanJob(ScanJob job, ScanEngineObservation observation, Instant now) {
        String clientId = hasText(job.getRequesterId()) ? job.getRequesterId() : "anonymous";
        String targetUrl = job.getParameters().get("targetUrl");
        TargetDescriptor target = gatewayRecordFactory.optionalTarget(targetUrl, TargetDescriptor.Kind.WEB);
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("attempts", Integer.toString(job.getAttempts()));
        metadata.put("maxAttempts", Integer.toString(job.getMaxAttempts()));
        if (job.isReconcilableHold()) {
            metadata.put("launchAttemptId", job.getLaunchAttempt().id());
            metadata.put("reconciliationVersion", Long.toString(job.getLaunchAttempt().resolutionVersion()));
        }
        ScanJob.StopConfirmation confirmation = job.stopConfirmation();
        if (confirmation != null) {
            metadata.put("scanOutcome", "unknown");
            metadata.put("confirmedStoppedBy", confirmation.operatorId());
            metadata.put("confirmationReason", confirmation.reason());
        }
        ResolvedScanStatus resolved = ResolvedScanStatus.resolve(job, observation, now);
        boolean stopped = resolved.status() == ResolvedScanStatus.DisplayStatus.STOPPED;
        boolean interrupted = resolved.status() == ResolvedScanStatus.DisplayStatus.INTERRUPTED;
        boolean unconfirmed = stopped || interrupted;
        Integer progress = unconfirmed ? resolved.progressPercent() : job.getLastKnownProgressPercent();
        if (job.getType() == ScanJobType.AJAX_SPIDER) {
            metadata.put("progress", "unavailable");
        } else if (progress == null) {
            metadata.put("progress", "unknown");
        } else {
            metadata.put("lastKnownProgress", progress.toString());
        }
        if (unconfirmed) {
            if (job.isReconcilableHold() || interrupted && !job.getStatus().isTerminal()) {
                metadata.put("queueControlState", job.getStatus().name());
            }
            metadata.put(job.getType().isActiveFamily() ? "scanOutcome" : "crawlOutcome",
                    interrupted ? "UNCONFIRMED" : "unknown (ZAP reports stopped)");
        }
        if (job.getQueuePosition() > 0) {
            metadata.put("queuePosition", Integer.toString(job.getQueuePosition()));
        }
        if (job.getIdempotencyKey() != null) {
            metadata.put("idempotencyKey", job.getIdempotencyKey());
        }
        if (!unconfirmed && job.getLastError() != null && !job.getLastError().isBlank()) {
            metadata.put("lastError", truncate(job.getLastError(), 300));
        }
        if (job.getType().name().endsWith("_AS_USER")
                || (job.getType() == ScanJobType.CLIENT_SPIDER && hasText(job.getParameters().get("userName")))) {
            metadata.put("authenticated", "true");
        }
        String operation = job.getType().name().toLowerCase(Locale.ROOT);
        String status = (unconfirmed ? resolved.status().name() : job.getStatus().name()).toLowerCase(Locale.ROOT);
        return new ScanHistoryEntry(
                "job:" + job.getId(),
                effectiveRecordedAt(job),
                TYPE_SCAN_JOB,
                operation,
                status,
                ENGINE_ZAP,
                target,
                "queue",
                hasText(job.getZapScanId()) ? job.getZapScanId() : job.getId(),
                null,
                null,
                null,
                null,
                clientId,
                job.getRoutingIntent() == null ? clientWorkspaceResolver.resolveWorkspaceId(clientId)
                        : job.getRoutingIntent().workspaceId(),
                enrichedMetadata(TYPE_SCAN_JOB, operation, status, target, metadata)
        );
    }

    private boolean matches(ScanHistoryQuery query, ScanHistoryEntry entry) {
        if (query == null) {
            return true;
        }
        if (hasText(query.evidenceType()) && !query.evidenceType().equalsIgnoreCase(entry.evidenceType())) {
            return false;
        }
        if (hasText(query.status()) && !query.status().equalsIgnoreCase(entry.status())) {
            return false;
        }
        if (hasText(query.workspaceId()) && !query.workspaceId().equals(entry.workspaceId())) {
            return false;
        }
        return !hasText(query.targetContains()) || targetMatches(query.targetContains(), entry.target(), entry.artifactLocation());
    }

    private boolean targetMatches(String needle, TargetDescriptor target, String artifact) {
        String haystack = String.join(" ", safe(target == null ? null : target.baseUrl()),
                safe(target == null ? null : target.displayName()), safe(artifact));
        return haystack.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }

    private boolean hasCustomAccessRules() {
        return scanJobAccessBoundary != null || scanHistoryAccessBoundary != null;
    }

    private Predicate<ScanJob> jobTargetAccess(List<ScanJob> page) {
        if (scanHistoryAccessBoundary == null) return this::canReadJob;
        // Apply the same history veto as a detail read, with one observation lookup for the page.
        var allowed = projectJobs(page.stream()).filter(this::canReadEntry)
                .map(ScanHistoryEntry::id).collect(Collectors.toSet());
        return job -> allowed.contains("job:" + job.getId());
    }

    private boolean canReadJob(ScanJob job) {
        if (job == null || (job.getRoutingIntent() != null
                && !job.getRoutingIntent().workspaceId().equals(currentWorkspaceId()))) {
            return false;
        }
        if (scanJobAccessBoundary != null) {
            return scanJobAccessBoundary.canCurrentRequesterAccess(job);
        }
        return currentWorkspaceId().equals(workspaceIdForRequester(job.getRequesterId()));
    }

    private boolean canReadEntry(ScanHistoryEntry entry) {
        if (entry == null) {
            return false;
        }
        if (scanHistoryAccessBoundary != null) {
            return scanHistoryAccessBoundary.canCurrentRequesterAccess(entry);
        }
        String entryWorkspaceId = hasText(entry.workspaceId())
                ? entry.workspaceId().trim()
                : workspaceIdForRequester(entry.clientId());
        return currentWorkspaceId().equals(entryWorkspaceId);
    }

    private boolean targetContains(String evidenceUrl, String requestedUrl) {
        try {
            return UrlScope.parse(evidenceUrl).contains(requestedUrl);
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    /** Keep escaped paths usable for subsequent findings reads, without exposing query parameters. */
    private String inventoryUrl(String url) {
        try {
            UrlScope.parse(url);
            URI uri = URI.create(url.trim());
            return (uri.getScheme() + "://" + uri.getRawAuthority()).toLowerCase(Locale.ROOT) + uri.getRawPath();
        } catch (IllegalArgumentException _) {
            return null;
        }
    }

    private String hostLabel(String baseUrl) {
        try {
            URI uri = URI.create(baseUrl);
            if (hasText(uri.getHost())) {
                return uri.getHost().toLowerCase(Locale.ROOT);
            }
        } catch (IllegalArgumentException ignored) {
            // Fall through to the raw label for non-URI target descriptors.
        }
        return hasText(baseUrl) ? baseUrl.trim().toLowerCase(Locale.ROOT) : null;
    }

    private String workspaceIdForRequester(String requesterId) {
        return valueOrDefault(clientWorkspaceResolver.resolveWorkspaceId(requesterId), "default-workspace");
    }

    private Instant effectiveRecordedAt(ScanJob job) {
        if (job.getCompletedAt() != null) {
            return job.getCompletedAt();
        }
        if (job.getStartedAt() != null) {
            return job.getStartedAt();
        }
        return job.getCreatedAt();
    }

    private Instant retentionCutoff() {
        int days = retentionDays();
        return days == 0 ? null : Instant.now().minusSeconds(days * 24L * 60L * 60L);
    }

    private void pruneExpired() {
        Instant cutoff = retentionCutoff();
        if (cutoff != null) {
            historyStore.deleteBefore(cutoff);
        }
    }

    private int boundedLimit(Integer requestedLimit, int configuredMax) {
        int max = Math.max(1, configuredMax);
        if (requestedLimit == null) {
            return max;
        }
        if (requestedLimit <= 0) {
            throw new IllegalArgumentException("limit must be greater than 0");
        }
        return Math.min(requestedLimit, max);
    }

    private int retentionDays() {
        return Math.max(0, properties.getRetentionDays());
    }

    private String newLedgerId() {
        return "hist_" + UUID.randomUUID();
    }

    private String mediaTypeFor(String reportTemplate, String artifactLocation) {
        String value = (safe(reportTemplate) + " " + safe(artifactLocation)).toLowerCase(Locale.ROOT);
        if (value.contains("json")) {
            return "application/json";
        }
        if (value.contains("xml")) {
            return "application/xml";
        }
        if (value.contains("sarif")) {
            return "application/sarif+json";
        }
        if (value.endsWith(".md") || value.contains("markdown")) {
            return "text/markdown";
        }
        return "text/html";
    }

    private String targetLabel(TargetDescriptor target) {
        if (target == null) {
            return "All targets";
        }
        if (hasText(target.baseUrl())) {
            return target.baseUrl();
        }
        if (hasText(target.displayName())) {
            return target.displayName();
        }
        return "All targets";
    }

    private String currentClientId() {
        return valueOrDefault(clientWorkspaceResolver.resolveCurrentClientId(), "anonymous");
    }

    private String currentWorkspaceId() {
        return valueOrDefault(clientWorkspaceResolver.resolveCurrentWorkspaceId(), "default-workspace");
    }

    private String requireText(String value, String fieldName) {
        if (!hasText(value)) {
            throw new IllegalArgumentException(fieldName + " cannot be null or blank");
        }
        return value.trim();
    }

    private String normalize(String value, String fallback) {
        return hasText(value) ? value.trim().toLowerCase(Locale.ROOT).replace(' ', '_') : fallback;
    }

    private String normalizeNullable(String value) {
        return hasText(value) ? value.trim() : null;
    }

    private String valueOrDefault(String value, String fallback) {
        return hasText(value) ? value.trim() : fallback;
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }

    private String safe(String value) {
        return value == null ? "" : value;
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
