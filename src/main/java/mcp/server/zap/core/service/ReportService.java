package mcp.server.zap.core.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportGenerationRequest;
import mcp.server.zap.core.history.ScanHistoryLedgerService;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import mcp.server.zap.extension.api.protection.ReportArtifactBoundary;
import mcp.server.zap.report.RetainedReportFormat;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.net.URI;
import java.util.stream.Stream;

/**
 * Service for generating ZAP reports.
 * This service provides methods to view available report templates and generate reports in various formats.
 */
@Slf4j
@Service
public class ReportService {
    private static final int DEFAULT_REPORT_READ_MAX_CHARS = 20000;
    private static final int MAX_REPORT_READ_MAX_CHARS = 200000;
    static final long MAX_REPORT_ARTIFACT_BYTES = 50L * 1024 * 1024;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");
    private static final Pattern SAFE_WORKSPACE_SEGMENT = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,80}$");
    private static final Pattern RETAINED_FILE = Pattern.compile("zap-run-[0-9a-f-]{36}-([0-9a-f]{64})[.]json");
    private static final String REPORT_STAGING_DIRECTORY = ".report-staging";
    private static final String TARGET_REPORT_SECTIONS = "alertcount|instancecount|alertdetails";
    private static final String HTTPS_SCHEME = "https";
    private static final String META_STATUS = "status";
    private static final String META_SOURCE = "source";
    private static final String META_REASON = "reason";
    private static final String STATUS_RECORDED = "recorded";
    private static final String STATUS_UNVERIFIED = "unverified";
    private static final Set<String> REPORT_IDENTITY_FIELDS = Set.of("@programName", "@version", "@generated", "created");
    private static final Set<String> SITE_IDENTITY_FIELDS = Set.of("@name", "@host", "@port", "@ssl");
    private static final JsonMapper REPORT_JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(100).maxStringLength((int) MAX_REPORT_ARTIFACT_BYTES).build())
            .build()).build();

    private final EngineReportAccess engineReportAccess;
    private final ScanHistoryLedgerService scanHistoryLedgerService;
    private ClientWorkspaceResolver clientWorkspaceResolver;
    private ReportArtifactBoundary reportArtifactBoundary;
    private ScanJobStore scanJobStore;
    private PostgresRetainedReports databaseReports;

    @Autowired(required = false)
    void setDatabaseReports(PostgresRetainedReports databaseReports) {
        this.databaseReports = databaseReports;
    }

    @Autowired
    void setScanJobStore(ScanJobStore scanJobStore) {
        this.scanJobStore = scanJobStore;
    }

    @Value("${zap.report.directory:/zap/wrk}")
    private String reportDirectory;

    public ReportService(EngineReportAccess engineReportAccess, ScanHistoryLedgerService scanHistoryLedgerService) {
        this.engineReportAccess = engineReportAccess;
        this.scanHistoryLedgerService = scanHistoryLedgerService;
    }

    @Autowired(required = false)
    void setClientWorkspaceResolver(ClientWorkspaceResolver clientWorkspaceResolver) {
        this.clientWorkspaceResolver = clientWorkspaceResolver;
    }

    @Autowired(required = false)
    void setReportArtifactBoundary(ReportArtifactBoundary reportArtifactBoundary) {
        this.reportArtifactBoundary = reportArtifactBoundary;
    }

    /**
     * List the available report templates.
     *
     * @return A string representation of the available report templates
     */
    public String viewTemplates() {
        StringBuilder sb = new StringBuilder();
        for (String template : engineReportAccess.listReportTemplates()) {
            sb.append(template).append("\n");
        }
        return sb.toString().trim();
    }


    /**
     * Generate a report for selected URL prefixes, or the full engine session when sites is blank.
     * Scoped reports omit session metadata which ZAP does not filter by site.
     *
     * @param reportTemplate The report template to use (e.g. traditional-html-plus/traditional-json-plus)
     * @param theme         The report theme (dark/light)
     * @param sites         HTTP(S) URL prefixes separated by pipes or commas; blank means full session
     * @return The path to the generated report file
     */
    public String generateReport(
            String reportTemplate,
            String theme,
            String sites
    ) {
        List<URI> scopes = reportScopes(sites);
        String effectiveTemplate = scopedTemplate(reportTemplate, scopes);
        String normalizedSites = scopes.isEmpty() ? "" : String.join("|", scopes.stream().map(URI::toString).toList());
        String normalizedTheme = normalizeTheme(effectiveTemplate, theme);
        try {
            Path configuredReportRoot = Paths.get(reportDirectory).toAbsolutePath().normalize();
            Path effectiveReportRoot = resolveWriteReportDirectory(configuredReportRoot);
            validateArtifactPath(configuredReportRoot, effectiveReportRoot, false);
            Files.createDirectories(effectiveReportRoot);
            inheritConfiguredRootPermissions(configuredReportRoot, effectiveReportRoot);
            String basename = "zap-report-" + UUID.randomUUID();
            Path reportPath;
            if (scopes.isEmpty()) {
                reportPath = generateEngineReport(effectiveReportRoot, basename, effectiveTemplate,
                        normalizedTheme, normalizedSites, "", false);
                requireGeneratedPath(effectiveReportRoot, reportPath);
            } else {
                reportPath = generateScopedReport(configuredReportRoot, effectiveReportRoot, basename,
                        effectiveTemplate, normalizedTheme, normalizedSites, scopes);
            }
            recordReportArtifact(reportPath.toString(), effectiveTemplate, normalizedTheme, normalizedSites);
            return reportPath.toString();
        } catch (IOException e) {
            log.error("Error preparing report directory {}: {}", reportDirectory, e.getMessage(), e);
            throw new ZapApiException("Error preparing report directory", e);
        }
    }

    /** Only resolve after checking the signed operation, workspace, receipt and job state. */
    void requireDatabaseReport(ScanJob job) {
        requireReportBinding(job);
        requireDatabaseReports().requireAvailable(job);
    }

    String retainedReport(ScanJob job) {
        var binding = requireReportBinding(job);
        if (job.hasDatabaseReport()) throw new IllegalStateException("Cannot export a database report to a file");
        if (binding.sha256() == null && job.acceptanceOrigin() == null && engineReportAccess.requiresAcceptedOrigin()) {
            throw new IllegalStateException("Cannot export this report without an acknowledged ZAP instance and session");
        }
        Path root = Paths.get(reportDirectory).toAbsolutePath().normalize();
        Path directory = resolveReadReportDirectory(root);
        UUID attemptId = UUID.fromString(job.getLaunchAttempt().id());
        Path pending = directory.resolve(REPORT_STAGING_DIRECTORY).resolve(attemptId + ".pending");
        try {
            if (binding.sha256() == null) {
                job = exportAndPinRetainedReport(job, root, directory, pending);
                binding = requireReportBinding(job);
            }
            Path saved = retainedReportPath(directory, attemptId, binding);
            validateArtifactPath(root, saved, false);
            if (Files.notExists(saved, LinkOption.NOFOLLOW_LINKS)) {
                requireWritableWorkspace(root, directory);
                try {
                    validateRetainedReport(root, pending, null, binding.sha256(), true);
                    Files.move(pending, saved, StandardCopyOption.ATOMIC_MOVE);
                } catch (NoSuchFileException missing) {
                    // A concurrent replay can finish the same rename. Accept only the pinned bytes below.
                    if (Files.notExists(saved, LinkOption.NOFOLLOW_LINKS)) throw missing;
                }
            }
            validateRetainedReport(root, saved, null, binding.sha256(), false);
            scanHistoryLedgerService.ensureRetainedReport(job, saved.toString(), binding.sha256(), binding.publishedAt());
            return saved.toString();
        } catch (IOException e) {
            throw new ZapApiException("Retained report unavailable", e);
        }
    }

    private ScanJob.ReportBinding requireReportBinding(ScanJob job) {
        var attempt = job.getLaunchAttempt();
        var binding = attempt == null ? null : attempt.report();
        if (binding == null || !currentWorkspaceId().equals(binding.workspaceId())) {
            throw new IllegalStateException("Retained report unavailable for this operation");
        }
        // Legacy saved bytes may predate acknowledgements. Never let a second, contradictory
        // identity override the receipt, even if the report hash and native number both match.
        var origin = job.acceptanceOrigin();
        if (origin != null && (!origin.instanceId().equals(binding.instanceId())
                || !origin.sessionId().equals(binding.sessionId()))) {
            throw new IllegalStateException("Retained report does not match the accepted ZAP instance and session");
        }
        return binding;
    }

    /** Resolve only bytes previously published by the authorized job's verified attempt. */
    String savedReportPath(ScanJob job) {
        var binding = requireReportBinding(job);
        if (job.hasDatabaseReport()) {
            throw new IllegalStateException("Use the original Operation ID to read this PostgreSQL report");
        }
        if (binding.sha256() == null) {
            throw new IllegalStateException("No saved report is available for this operation yet");
        }
        Path root = Paths.get(reportDirectory).toAbsolutePath().normalize();
        Path saved = retainedReportPath(resolveReadReportDirectory(root), UUID.fromString(job.getLaunchAttempt().id()), binding);
        if (Files.notExists(saved, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("The saved report for this operation is unavailable on this replica");
        }
        return saved.toString();
    }

    private static Path retainedReportPath(Path directory, UUID attemptId, ScanJob.ReportBinding binding) {
        return directory.resolve("zap-run-" + attemptId + "-" + binding.sha256() + ".json");
    }

    private ScanJob exportAndPinRetainedReport(ScanJob job, Path root, Path directory, Path pending) throws IOException {
        var binding = job.getLaunchAttempt().report();
        String scanId = Objects.requireNonNull(job.getZapScanId(), "Missing retained report scan ID");
        requireWritableWorkspace(root, directory);
        validateArtifactPath(root, pending, true);
        Files.createDirectories(directory);
        inheritConfiguredRootPermissions(root, directory);
        Files.createDirectories(pending.getParent(),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path staging = Files.createDirectory(stagingPath(root),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try {
            String hash = engineReportAccess.exportRetainedReport(binding.instanceId(), binding.sessionId(),
                    scanId, UUID.fromString(staging.getFileName().toString()));
            Path raw = staging.resolve("report.json");
            validateRetainedReport(root, raw, scanId, hash, true);
            // Use the history row's precision before hashing and pinning the report metadata.
            Instant publishedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
            Path prepared = staging.resolve("published.json");
            hash = addRetainedMetadata(root, raw, prepared, hash, job, publishedAt);
            return pinRetainedReport(job, root, prepared, pending, hash, publishedAt);
        } finally {
            removeStagingDirectory(staging);
        }
    }

    private void requireWritableWorkspace(Path root, Path directory) {
        validateArtifactPath(root, directory, false);
        if (!directory.equals(resolveWriteReportDirectory(root))) {
            throw new IllegalStateException("Retained reports require a shared read and write workspace");
        }
    }

    /** Add recorded provenance before pinning the final bytes. Existing pinned files are never rewritten. */
    private String addRetainedMetadata(Path root, Path raw, Path prepared, String expected,
                                      ScanJob job, Instant publishedAt) throws IOException {
        var before = validateArtifact(root, raw, true);
        MessageDigest sourceDigest = sha256Digest();
        MessageDigest publishedDigest = sha256Digest();
        try (ReportInputStream source = new ReportInputStream(Files.newInputStream(raw, LinkOption.NOFOLLOW_LINKS));
             DigestInputStream input = new DigestInputStream(source, sourceDigest);
             JsonParser parser = REPORT_JSON.createParser(input);
             var channel = Files.newByteChannel(prepared,
                     Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                     PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
             ReportOutputStream destination = new ReportOutputStream(Channels.newOutputStream(channel));
             DigestOutputStream hashed = new DigestOutputStream(destination, publishedDigest);
             JsonGenerator output = REPORT_JSON.createGenerator(hashed)) {
            requireToken(parser.nextToken(), JsonToken.START_OBJECT);
            output.writeStartObject();
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                requireToken(parser.currentToken(), JsonToken.PROPERTY_NAME);
                String field = parser.currentName();
                if (!"scanId".equals(field) && !"findings".equals(field)) {
                    throw new IllegalArgumentException("Unexpected retained report field");
                }
                parser.nextToken();
                if ("findings".equals(field)) {
                    RetainedReportJson.writeFileFindings(parser, output);
                } else {
                    output.writeName(field);
                    output.copyCurrentStructure(parser);
                }
            }
            if (parser.nextToken() != null || source.bytesRead != before.size()
                    || !HexFormat.of().formatHex(sourceDigest.digest()).equals(expected)) {
                throw new IllegalArgumentException("Retained report content has changed");
            }
            var after = validateArtifact(root, raw, true);
            if (!Objects.equals(before.fileKey(), after.fileKey())
                    || !before.lastModifiedTime().equals(after.lastModifiedTime()) || before.size() != after.size()) {
                throw new IllegalArgumentException("Retained report changed during metadata generation");
            }
            var attempt = job.getLaunchAttempt();
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("schemaVersion", 1);
            metadata.put("jobId", job.getId());
            metadata.put("launchAttemptId", attempt.id());
            metadata.put("target", retainedTarget(job.getParameters().get("targetUrl")));
            Map<String, Object> controller = new LinkedHashMap<>();
            boolean knownController = !"legacy-unverified".equals(attempt.controllerId());
            controller.put("id", knownController ? attempt.controllerId() : null);
            controller.put(META_STATUS, knownController ? STATUS_RECORDED : STATUS_UNVERIFIED);
            controller.put("scope", "launch-controller-lifetime");
            controller.put(META_SOURCE, "launchAttempt.controllerId");
            if (!knownController) {
                controller.put(META_REASON, "The legacy receipt does not identify its launch controller.");
            }
            metadata.put("mcpController", controller);
            Map<String, Object> instance = new LinkedHashMap<>();
            UUID instanceId = attempt.report().instanceId();
            if (instanceId != null) {
                instance.put("id", instanceId.toString());
                instance.put(META_STATUS, STATUS_RECORDED);
                instance.put("scope", "zap-home-lifetime");
                instance.put(META_SOURCE, "mcpzap.instanceId");
            } else {
                instance.put("id", null);
                instance.put(META_STATUS, STATUS_UNVERIFIED);
                instance.put(META_REASON, "No ZAP instance identity was recorded for this job.");
            }
            metadata.put("zapInstance", instance);
            metadata.put("zapReportSessionId", attempt.report().sessionId().toString());
            metadata.put("publishedAt", publishedAt.toString());
            output.writeName("metadata");
            REPORT_JSON.writeValue(output, metadata);
            output.writeEndObject();
        } catch (JacksonException failure) {
            throw new IllegalArgumentException("Invalid retained report JSON", failure);
        }
        validateArtifact(root, prepared, true);
        return HexFormat.of().formatHex(publishedDigest.digest());
    }

    private Map<String, Object> retainedTarget(String value) {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("url", null);
        target.put(META_STATUS, STATUS_UNVERIFIED);
        target.put(META_SOURCE, "job.parameters.targetUrl");
        target.put(META_REASON, "No valid HTTP(S) target was recorded.");
        if (value == null || value.isBlank()) {
            return target;
        }
        try {
            URI uri = URI.create(value);
            if ((!"http".equalsIgnoreCase(uri.getScheme()) && !HTTPS_SCHEME.equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getPort() > 65535 || uri.getPort() == 0) {
                return target;
            }
            String safeUrl = uri.getScheme() + "://" + uri.getHost()
                    + (uri.getPort() == -1 ? "" : ":" + uri.getPort()) + uri.getRawPath();
            List<String> redacted = new ArrayList<>();
            if (uri.getRawUserInfo() != null) redacted.add("userinfo");
            if (uri.getRawQuery() != null) redacted.add("query");
            if (uri.getRawFragment() != null) redacted.add("fragment");
            target.put("url", safeUrl);
            target.put(META_STATUS, redacted.isEmpty() ? STATUS_RECORDED : "recorded_redacted");
            target.remove(META_REASON);
            if (!redacted.isEmpty()) {
                target.put("redactedComponents", redacted);
            }
        } catch (IllegalArgumentException _) {
            // Invalid input must never be copied into report metadata as a fallback.
        }
        return target;
    }

    private ScanJob pinRetainedReport(ScanJob job, Path root, Path prepared, Path pending, String hash, Instant publishedAt) {
        var attempt = job.getLaunchAttempt();
        var binding = attempt.report();
        var pinned = new ScanJob.ReportBinding(binding.sessionId(), binding.workspaceId(),
                hash, publishedAt, binding.instanceId());
        // Recheck the receipt under lock. All engine calls and hashing happen before this transaction.
        return scanJobStore.updateLaunchAttempt(job.getId(), attempt.id(), attempt.resolutionVersion(), current -> {
            if (current.getStatus() != ScanJobStatus.SUCCEEDED || !attempt.equals(current.getLaunchAttempt())
                    || !job.getZapScanId().equals(current.getZapScanId())
                    || !job.getRequesterId().equals(current.getRequesterId())) {
                throw new IllegalStateException("Report receipt changed. Retry with the original operation ID");
            }
            // A delayed stop may have arrived while preparing the bytes outside this transaction.
            if (current.hasObservationRun() && scanJobStore.loadEngineObservation(current)
                    .filter(sample -> sample.isVerifiedStopFor(current, Instant.now())).isPresent()) {
                throw new IllegalStateException("Cannot pin a completed report for a stopped scan");
            }
            try {
                // A rollback or an unknown commit must never expose an unpinned file. Only an
                // unpinned receipt under this store lock can replace this attempt's candidate.
                validateArtifactPath(root, pending, true);
                Files.move(prepared, pending, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException failure) {
                throw new IllegalStateException("Unable to stage retained report", failure);
            }
            return current.restoreLaunchAttempt(attempt.withReport(pinned));
        }).orElseThrow(() -> new IllegalStateException("Report receipt is no longer available"));
    }

    private void validateRetainedReport(Path root, Path file, String sourceScanId, String expected, boolean allowStaging)
            throws IOException {
        var before = validateArtifact(root, file, allowStaging);
        MessageDigest digest = sha256Digest();
        try (ReportInputStream source = new ReportInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS));
             DigestInputStream input = new DigestInputStream(source, digest)) {
            if (sourceScanId != null) {
                validateRunIdentity(input, sourceScanId);
            } else {
                // Enriched reports need only the pinned bytes. Avoid decoding and counting every Unicode character.
                input.transferTo(OutputStream.nullOutputStream());
            }
            if (source.bytesRead != before.size() || !HexFormat.of().formatHex(digest.digest()).equals(expected)) {
                throw new IllegalArgumentException("Retained report content has changed");
            }
        }
        var after = validateArtifact(root, file, allowStaging);
        if (!Objects.equals(before.fileKey(), after.fileKey()) || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || before.size() != after.size()) {
            throw new IllegalArgumentException("Retained report changed during validation");
        }
    }

    private void validateRunIdentity(InputStream input, String scanId) {
        try (JsonParser parser = REPORT_JSON.createParser(input)) {
            requireToken(parser.nextToken(), JsonToken.START_OBJECT);
            boolean id = false;
            boolean findings = false;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                requireToken(parser.currentToken(), JsonToken.PROPERTY_NAME);
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                if ("scanId".equals(field)) {
                    id = value == JsonToken.VALUE_NUMBER_INT && scanId.equals(parser.getString());
                } else if ("findings".equals(field)) {
                    requireToken(value, JsonToken.START_ARRAY);
                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                        requireToken(parser.currentToken(), JsonToken.START_OBJECT);
                        parser.skipChildren();
                    }
                    findings = true;
                } else {
                    throw new IllegalArgumentException("Unexpected retained report field");
                }
            }
            if (!id || !findings || parser.nextToken() != null) {
                throw new IllegalArgumentException("Retained report does not match the requested run");
            }
        } catch (JacksonException failure) {
            throw new IllegalArgumentException("Invalid retained report JSON", failure);
        }
    }

    private Path generateEngineReport(Path directory, String basename, String template,
                                      String theme, String sites, String sections, boolean scoped) {
        ReportGenerationRequest request = new ReportGenerationRequest(
                "My ZAP Scan Report", template, theme, "", "", sites, sections, "", "",
                basename, "", directory.toString(), "false");
        String fileName = scoped ? engineReportAccess.generateScopedReport(request)
                : engineReportAccess.generateReport(request);
        return resolveReportPath(directory, requireText(fileName, "generated report path"));
    }

    private Path generateScopedReport(Path configuredRoot, Path destinationRoot, String basename,
                                      String template, String theme, String sites, List<URI> scopes) throws IOException {
        Path staging = Files.createDirectory(stagingPath(configuredRoot));
        try {
            inheritConfiguredRootPermissions(configuredRoot, staging);
            boolean json = template.equals("traditional-json") || template.equals("traditional-json-plus");
            Path raw = generateEngineReport(staging, basename, template, theme, sites,
                    json ? "" : TARGET_REPORT_SECTIONS, true);
            requireGeneratedPath(staging, raw);
            validateArtifact(configuredRoot, raw, true);
            Path prepared = raw;
            if (json) {
                prepared = staging.resolve("scoped.json");
                projectScopedJson(configuredRoot, raw, prepared, scopes);
            }
            Path published = destinationRoot.resolve(raw.getFileName());
            requireGeneratedPath(destinationRoot, published);
            validateArtifactPath(configuredRoot, published, false);
            Files.move(prepared, published, StandardCopyOption.ATOMIC_MOVE);
            return published;
        } finally {
            removeStagingDirectory(staging);
        }
    }

    private Path stagingPath(Path configuredRoot) throws IOException {
        Path stagingRoot = configuredRoot.resolve(REPORT_STAGING_DIRECTORY);
        validateArtifactPath(configuredRoot, stagingRoot, true);
        Files.createDirectories(stagingRoot);
        return stagingRoot.resolve(UUID.randomUUID().toString());
    }

    private void requireGeneratedPath(Path directory, Path path) {
        if (!directory.equals(path.getParent())) {
            throw new IllegalArgumentException("Generated report must remain directly inside its assigned directory");
        }
    }

    private void removeStagingDirectory(Path staging) throws IOException {
        try (Stream<Path> entries = Files.walk(staging)) {
            for (Path entry : entries.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(entry);
            }
        }
    }

    private String scopedTemplate(String template, List<URI> scopes) {
        String normalized = requireText(template, "reportTemplate");
        if (scopes.isEmpty()) {
            return normalized;
        }
        return switch (normalized) {
            case "traditional-json", "traditional-json-plus", "traditional-md", "traditional-html" -> normalized;
            // HTML-plus has an unconditional session-wide active-scan counter.
            case "traditional-html-plus" -> "traditional-html";
            default -> throw new IllegalArgumentException("Target-scoped reports support traditional-json, "
                    + "traditional-json-plus, traditional-html, traditional-html-plus, or traditional-md only");
        };
    }

    private List<URI> reportScopes(String sites) {
        if (!hasText(sites)) {
            return List.of();
        }
        String[] values = sites.trim().split("[|,]", -1);
        if (values.length > 100) {
            throw new IllegalArgumentException("A report may include at most 100 URL prefixes");
        }
        List<URI> scopes = new ArrayList<>();
        for (String value : values) {
            URI uri = reportUri(requireText(value, "report URL prefix"));
            if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new IllegalArgumentException("Report URL prefixes must not contain queries or fragments");
            }
            uri = canonicalReportScope(uri);
            if (!scopes.contains(uri)) {
                scopes.add(uri);
            }
        }
        return List.copyOf(scopes);
    }

    private URI canonicalReportScope(URI uri) {
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.contains(":") && !host.startsWith("[")) {
            host = "[" + host + "]";
        }
        int port = uri.getPort();
        String explicitPort = port == -1 || port == (scheme.equals(HTTPS_SCHEME) ? 443 : 80) ? "" : ":" + port;
        String path = uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        return URI.create(scheme + "://" + host + explicitPort + path);
    }

    private URI reportUri(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Reports require an absolute HTTP(S) URL", e);
        }
        if (!("http".equalsIgnoreCase(uri.getScheme()) || HTTPS_SCHEME.equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getPort() == 0 || uri.getPort() < -1 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("Reports require an absolute HTTP(S) URL without user information");
        }
        return uri;
    }

    private boolean sameOrigin(URI first, URI second) {
        return first.getScheme().equalsIgnoreCase(second.getScheme())
                && first.getHost().equalsIgnoreCase(second.getHost())
                && effectivePort(first) == effectivePort(second);
    }

    private int effectivePort(URI uri) {
        return uri.getPort() == -1 ? (HTTPS_SCHEME.equalsIgnoreCase(uri.getScheme()) ? 443 : 80) : uri.getPort();
    }

    private boolean withinReportScope(URI uri, List<URI> scopes, boolean exactPrefix) {
        String path = uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        return scopes.stream().anyMatch(scope -> sameOrigin(scope, uri)
                && (exactPrefix ? scope.getRawPath().equals(path)
                : path.startsWith(scope.getRawPath())));
    }

    private void projectScopedJson(Path configuredRoot, Path raw, Path prepared, List<URI> scopes) throws IOException {
        BasicFileAttributes before = validateArtifact(configuredRoot, raw, true);
        try (ReportInputStream source = new ReportInputStream(Files.newInputStream(raw, LinkOption.NOFOLLOW_LINKS));
             JsonParser parser = REPORT_JSON.createParser(source);
             ReportOutputStream destination = new ReportOutputStream(Files.newOutputStream(prepared,
                     StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS));
             JsonGenerator output = REPORT_JSON.createGenerator(destination)) {
            requireToken(parser.nextToken(), JsonToken.START_OBJECT);
            output.writeStartObject();
            boolean sitesSeen = false;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                requireToken(parser.currentToken(), JsonToken.PROPERTY_NAME);
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                if (REPORT_IDENTITY_FIELDS.contains(field)) {
                    requireToken(value, JsonToken.VALUE_STRING);
                    output.writeStringProperty(field, parser.getString());
                } else if ("site".equals(field)) {
                    output.writeName(field);
                    projectReportSites(parser, output, scopes);
                    sitesSeen = true;
                } else {
                    parser.skipChildren();
                }
            }
            if (!sitesSeen || parser.nextToken() != null) {
                throw new IllegalArgumentException("Invalid target-scoped JSON report structure");
            }
            output.writeEndObject();
            BasicFileAttributes after = validateArtifact(configuredRoot, raw, true);
            if (before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !Objects.equals(before.fileKey(), after.fileKey()) || source.bytesRead != before.size()) {
                throw new IllegalArgumentException("Report changed during target-scope validation");
            }
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Invalid target-scoped JSON report structure", e);
        }
        validateArtifact(configuredRoot, prepared, true);
    }

    private void projectReportSites(JsonParser parser, JsonGenerator output, List<URI> scopes) {
        requireToken(parser.currentToken(), JsonToken.START_ARRAY);
        output.writeStartArray();
        Set<URI> sites = new HashSet<>();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            requireToken(parser.currentToken(), JsonToken.START_OBJECT);
            output.writeStartObject();
            URI site = null;
            boolean alertsSeen = false;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                requireToken(parser.currentToken(), JsonToken.PROPERTY_NAME);
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                if (SITE_IDENTITY_FIELDS.contains(field)) {
                    requireToken(value, JsonToken.VALUE_STRING);
                    if (field.equals("@name")) {
                        site = reportUri(parser.getString());
                        if (site.getRawQuery() != null || site.getRawFragment() != null
                                || !withinReportScope(site, scopes, true)) {
                            throw new IllegalArgumentException("Generated report site is outside the requested URL prefixes");
                        }
                    }
                } else if (field.equals("alerts")) {
                    output.writeName(field);
                    projectReportAlerts(parser, output, scopes);
                    alertsSeen = true;
                } else {
                    parser.skipChildren();
                }
            }
            if (site == null || !alertsSeen) {
                throw new IllegalArgumentException("Generated report site must contain identity and alerts");
            }
            site = canonicalReportScope(site);
            if (!sites.add(site)) {
                throw new IllegalArgumentException("Generated report contains duplicate site records");
            }
            output.writeStringProperty("@name", site.toString());
            output.writeStringProperty("@host", site.getHost());
            output.writeStringProperty("@port", Integer.toString(effectivePort(site)));
            output.writeStringProperty("@ssl", Boolean.toString(HTTPS_SCHEME.equalsIgnoreCase(site.getScheme())));
            output.writeEndObject();
        }
        if (!sites.equals(Set.copyOf(scopes))) {
            throw new IllegalArgumentException("Generated report must contain the requested sites");
        }
        output.writeEndArray();
    }

    private void projectReportAlerts(JsonParser parser, JsonGenerator output, List<URI> scopes) {
        requireToken(parser.currentToken(), JsonToken.START_ARRAY);
        output.writeStartArray();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            requireToken(parser.currentToken(), JsonToken.START_OBJECT);
            output.writeStartObject();
            boolean instancesSeen = false;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                requireToken(parser.currentToken(), JsonToken.PROPERTY_NAME);
                String field = parser.currentName();
                parser.nextToken();
                output.writeName(field);
                if (field.equals("instances")) {
                    projectAlertInstances(parser, output, scopes);
                    instancesSeen = true;
                } else {
                    output.copyCurrentStructure(parser);
                }
            }
            if (!instancesSeen) {
                throw new IllegalArgumentException("Generated report alert must contain instances");
            }
            output.writeEndObject();
        }
        output.writeEndArray();
    }

    private void projectAlertInstances(JsonParser parser, JsonGenerator output, List<URI> scopes) {
        requireToken(parser.currentToken(), JsonToken.START_ARRAY);
        output.writeStartArray();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            requireToken(parser.currentToken(), JsonToken.START_OBJECT);
            output.writeStartObject();
            boolean uriSeen = false;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                requireToken(parser.currentToken(), JsonToken.PROPERTY_NAME);
                String field = parser.currentName();
                parser.nextToken();
                if (field.equals("uri")) {
                    requireToken(parser.currentToken(), JsonToken.VALUE_STRING);
                    URI uri = reportUri(parser.getString());
                    if (!withinReportScope(uri, scopes, false)) {
                        throw new IllegalArgumentException("Generated report instance is outside the requested URL prefixes");
                    }
                    uriSeen = true;
                }
                output.writeName(field);
                output.copyCurrentStructure(parser);
            }
            if (!uriSeen) {
                throw new IllegalArgumentException("Generated report instance must contain a URL");
            }
            output.writeEndObject();
        }
        output.writeEndArray();
    }

    private void requireToken(JsonToken actual, JsonToken expected) {
        if (actual != expected) {
            throw new IllegalArgumentException("Invalid JSON report structure");
        }
    }

    private void recordReportArtifact(String reportPath, String reportTemplate, String theme, String sites) {
        Map<String, String> metadata = new LinkedHashMap<>();
        if (hasText(reportTemplate)) {
            metadata.put("template", reportTemplate.trim());
        }
        if (hasText(theme)) {
            metadata.put("theme", theme.trim());
        }
        try {
            scanHistoryLedgerService.recordReportArtifact(reportPath, reportTemplate, sites, metadata);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Report generated at " + reportPath
                    + " but its history entry could not be saved.", failure);
        }
    }

    private String normalizeTheme(String reportTemplate, String theme) {
        if (!templateSupportsTheme(reportTemplate)) {
            return "";
        }
        return theme == null ? "" : theme;
    }

    private boolean templateSupportsTheme(String reportTemplate) {
        if (reportTemplate == null) {
            return false;
        }
        String normalizedTemplate = reportTemplate.toLowerCase(Locale.ROOT);
        return !normalizedTemplate.equals("traditional-html")
                && !normalizedTemplate.equals("traditional-pdf")
                && !normalizedTemplate.contains("json")
                && !normalizedTemplate.contains("xml")
                && !normalizedTemplate.contains("sarif")
                && !normalizedTemplate.endsWith("-md");
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    public String readReport(
            String reportPath,
            Integer maxChars
    ) {
        int boundedMaxChars = validateMaxChars(maxChars);
        ReportChunk chunk = readReportChunk(reportPath, 0L, boundedMaxChars, null);
        return preview(chunk, boundedMaxChars);
    }

    private PostgresRetainedReports requireDatabaseReports() {
        if (databaseReports == null) throw new IllegalStateException("Report status: TEMPORARILY_UNAVAILABLE");
        return databaseReports;
    }

    String readDatabaseReport(ScanJob job, Integer maxChars) {
        int limit = validateMaxChars(maxChars);
        return preview(readDatabaseReportChunk(job, 0L, limit, null), limit);
    }

    ReportChunk readDatabaseReportChunk(ScanJob job, Long offset, Integer maxChars, String expectedSha256) {
        requireReportBinding(job);
        return requireDatabaseReports().read(job, readOptions(offset, maxChars, expectedSha256));
    }

    private String preview(ReportChunk chunk, int boundedMaxChars) {
        String content = chunk.content();
        boolean truncated = !chunk.endOfFile() || content.length() > boundedMaxChars;
        int end = Math.min(content.length(), boundedMaxChars);
        if (end < content.length() && end > 0 && Character.isHighSurrogate(content.charAt(end - 1))) {
            end--;
        }
        String body = content.substring(0, end);
        return new StringBuilder()
                .append("Report artifact").append('\n')
                .append(chunk.reportPath() == null ? "Storage: PostgreSQL" : "Path: " + chunk.reportPath()).append('\n')
                .append("Characters Returned: ").append(body.length()).append('\n')
                .append("Truncated: ").append(truncated ? "yes" : "no").append('\n')
                .append('\n')
                .append(body)
                .toString();
    }

    record ReadOptions(long offset, int limit, String expected) {
        ReportChunk chunk(String path, long total, String digest, String page) {
            if (offset > total) {
                throw new IllegalArgumentException("offset is beyond the end of the report");
            }
            if (expected != null && !expected.equalsIgnoreCase(digest)) {
                throw new IllegalArgumentException("Report SHA-256 changed; restart retrieval from offset zero");
            }
            int returned = page.codePointCount(0, page.length());
            boolean endOfFile = offset + returned == total;
            return new ReportChunk(path, offset, endOfFile ? null : offset + returned,
                    returned, endOfFile, total, "unicodeCodePoints", digest, page, null);
        }
    }

    private ReadOptions readOptions(Long offset, Integer maxChars, String expectedSha256) {
        int boundedMaxChars = validateMaxChars(maxChars);
        long start = offset == null ? 0 : offset;
        if (start < 0) {
            throw new IllegalArgumentException("offset must be zero or greater");
        }
        String expected = expectedSha256 == null ? null : expectedSha256.trim();
        if (expected != null && !SHA256.matcher(expected).matches()) {
            throw new IllegalArgumentException("expectedSha256 must contain 64 hexadecimal characters");
        }
        return new ReadOptions(start, boundedMaxChars, expected);
    }

    /** Stream the artifact to verify its identity. Offsets and lengths count Unicode code points. */
    public ReportChunk readReportChunk(String reportPath, Long offset, Integer maxChars, String expectedSha256) {
        String normalizedReportPath = requireText(reportPath, "reportPath");
        var options = readOptions(offset, maxChars, expectedSha256);
        int boundedMaxChars = options.limit();
        long start = options.offset();
        Path configuredRoot = Paths.get(reportDirectory).toAbsolutePath().normalize();
        Path reportRoot = resolveReadReportDirectory(configuredRoot);
        Path resolvedPath = resolveReportPath(reportRoot, normalizedReportPath);
        if (!resolvedPath.startsWith(reportRoot)) {
            throw new IllegalArgumentException("Report path must stay within the configured report directory");
        }
        try {
            BasicFileAttributes before = validateReadableArtifact(configuredRoot, resolvedPath);
            MessageDigest digest = sha256Digest();
            StringBuilder page = new StringBuilder(Math.min(boundedMaxChars, 8192));
            long characters = 0;
            long consumedBytes;
            try (ReportInputStream source = new ReportInputStream(
                         Files.newInputStream(resolvedPath, LinkOption.NOFOLLOW_LINKS));
                 DigestInputStream hashed = new DigestInputStream(source, digest);
                 BufferedReader reader = new BufferedReader(new InputStreamReader(hashed,
                         StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                                 .onUnmappableCharacter(CodingErrorAction.REPORT)))) {
                int first;
                while ((first = reader.read()) != -1) {
                    int codePoint = first;
                    if (Character.isHighSurrogate((char) first)) {
                        int second = reader.read();
                        if (second == -1 || !Character.isLowSurrogate((char) second)) {
                            throw new IOException("Invalid Unicode in report artifact");
                        }
                        codePoint = Character.toCodePoint((char) first, (char) second);
                    }
                    if (characters >= start && characters - start < boundedMaxChars) {
                        page.appendCodePoint(codePoint);
                    }
                    characters++;
                }
                consumedBytes = source.bytesRead;
            }
            BasicFileAttributes after = validateReadableArtifact(configuredRoot, resolvedPath);
            if (before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !Objects.equals(before.fileKey(), after.fileKey()) || consumedBytes != before.size()) {
                throw new IllegalArgumentException("Report changed while reading; restart retrieval");
            }
            String actualSha = HexFormat.of().formatHex(digest.digest());
            var retained = RETAINED_FILE.matcher(resolvedPath.getFileName().toString());
            if (retained.matches() && !retained.group(1).equals(actualSha)) {
                throw new IllegalArgumentException("Retained report content has changed");
            }
            return options.chunk(resolvedPath.toString(), characters, actualSha, page.toString());
        } catch (IOException e) {
            log.error("Error reading report {}: {}", resolvedPath, e.getMessage(), e);
            throw new ZapApiException("Error reading generated report", e);
        }
    }

    private BasicFileAttributes validateReadableArtifact(Path configuredRoot, Path path) throws IOException {
        return validateArtifact(configuredRoot, path, false);
    }

    private BasicFileAttributes validateArtifact(Path configuredRoot, Path path, boolean allowStaging) throws IOException {
        validateArtifactPath(configuredRoot, path, allowStaging);
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile()) {
            throw new IllegalArgumentException("Report path must identify a regular file");
        }
        if (attributes.size() > MAX_REPORT_ARTIFACT_BYTES) {
            throw new IllegalArgumentException("Report exceeds the 50 MiB artifact limit");
        }
        try {
            if (((Number) Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).longValue() != 1) {
                throw new IllegalArgumentException("Report files must not have multiple hard links");
            }
        } catch (UnsupportedOperationException ignored) {
            // File systems without Unix attributes still enforce workspace and symbolic-link checks.
        }
        return attributes;
    }

    private void validateArtifactPath(Path configuredRoot, Path path, boolean allowStaging) {
        if (!path.startsWith(configuredRoot) || Files.isSymbolicLink(configuredRoot)) {
            throw new IllegalArgumentException("Report path must remain under its configured directory without symbolic links");
        }
        Path current = configuredRoot;
        for (Path segment : configuredRoot.relativize(path)) {
            if (!allowStaging && segment.toString().equals(REPORT_STAGING_DIRECTORY)) {
                throw new IllegalArgumentException("Report generation staging files cannot be read");
            }
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException("Report paths must not contain symbolic links");
            }
        }
    }

    private MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required for report artifacts", e);
        }
    }

    public record ReportChunk(String reportPath, long offset, Long nextOffset, int charactersReturned,
                              boolean endOfFile, long totalCharacters, String offsetUnit,
                              String artifactSha256, String content,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String scope) {
        ReportChunk forOperation() {
            // Keep scope outside the original artifact, even for older reports and partial pages.
            return new ReportChunk(reportPath, offset, nextOffset, charactersReturned, endOfFile,
                    totalCharacters, offsetUnit, artifactSha256, content, RetainedReportFormat.SCOPE);
        }
    }

    private static final class ReportInputStream extends FilterInputStream {
        private long bytesRead;

        private ReportInputStream(InputStream input) {
            super(input);
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            count(value == -1 ? 0 : 1);
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int boundedLength = (int) Math.min(length, MAX_REPORT_ARTIFACT_BYTES + 1 - bytesRead);
            int count = super.read(buffer, offset, boundedLength);
            count(Math.max(count, 0));
            return count;
        }

        private void count(int count) {
            bytesRead += count;
            if (bytesRead > MAX_REPORT_ARTIFACT_BYTES) {
                throw new IllegalArgumentException("Report exceeds the 50 MiB artifact limit");
            }
        }
    }

    private static final class ReportOutputStream extends FilterOutputStream {
        private long bytesWritten;

        private ReportOutputStream(OutputStream output) {
            super(output);
        }

        @Override
        public void write(int value) throws IOException {
            count(1);
            out.write(value);
        }

        @Override
        public void write(byte[] buffer, int offset, int length) throws IOException {
            count(length);
            out.write(buffer, offset, length);
        }

        private void count(int count) {
            bytesWritten += count;
            if (bytesWritten > MAX_REPORT_ARTIFACT_BYTES) {
                throw new IllegalArgumentException("Report exceeds the 50 MiB artifact limit");
            }
        }
    }

    private String requireText(String value, String fieldName) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(fieldName + " cannot be null or blank");
        }
        return value.trim();
    }

    private int validateMaxChars(Integer maxChars) {
        int effectiveMaxChars = maxChars == null ? DEFAULT_REPORT_READ_MAX_CHARS : maxChars;
        if (effectiveMaxChars <= 0) {
            throw new IllegalArgumentException("maxChars must be greater than 0");
        }
        return Math.min(effectiveMaxChars, MAX_REPORT_READ_MAX_CHARS);
    }

    private Path resolveReportPath(Path reportRoot, String reportPath) {
        Path candidate = Paths.get(reportPath);
        if (candidate.isAbsolute()) {
            return candidate.toAbsolutePath().normalize();
        }
        return reportRoot.resolve(candidate).normalize();
    }

    private Path resolveWriteReportDirectory(Path configuredReportRoot) {
        if (reportArtifactBoundary == null) {
            return workspaceScopedDirectory(configuredReportRoot);
        }
        return requireDirectoryUnderConfiguredRoot(
                configuredReportRoot,
                reportArtifactBoundary.resolveWriteDirectory(configuredReportRoot),
                "write"
        );
    }

    private Path resolveReadReportDirectory(Path configuredReportRoot) {
        if (reportArtifactBoundary == null) {
            return workspaceScopedDirectory(configuredReportRoot);
        }
        return requireDirectoryUnderConfiguredRoot(
                configuredReportRoot,
                reportArtifactBoundary.resolveReadDirectory(configuredReportRoot),
                "read"
        );
    }

    private Path requireDirectoryUnderConfiguredRoot(Path configuredReportRoot,
                                                     Path extensionDirectory,
                                                     String accessMode) {
        if (extensionDirectory == null) {
            throw new IllegalArgumentException("Report artifact boundary returned null " + accessMode + " directory");
        }
        Path normalizedRoot = configuredReportRoot.toAbsolutePath().normalize();
        Path normalizedDirectory = extensionDirectory.toAbsolutePath().normalize();
        if (!normalizedDirectory.startsWith(normalizedRoot)) {
            throw new IllegalArgumentException(
                    "Report artifact boundary " + accessMode + " directory must stay within the configured report directory"
            );
        }
        return normalizedDirectory;
    }

    private Path workspaceScopedDirectory(Path configuredReportRoot) {
        return configuredReportRoot
                .resolve("workspaces")
                .resolve(workspacePathSegment(currentWorkspaceId()))
                .normalize();
    }

    private void inheritConfiguredRootPermissions(Path configuredReportRoot, Path effectiveReportRoot) throws IOException {
        Path normalizedRoot = configuredReportRoot.toAbsolutePath().normalize();
        Path normalizedEffectiveRoot = effectiveReportRoot.toAbsolutePath().normalize();
        if (normalizedRoot.equals(normalizedEffectiveRoot) || !Files.exists(normalizedRoot)) {
            return;
        }
        try {
            Set<PosixFilePermission> rootPermissions = Files.getPosixFilePermissions(normalizedRoot);
            if (!normalizedEffectiveRoot.startsWith(normalizedRoot)) {
                Files.setPosixFilePermissions(normalizedEffectiveRoot, rootPermissions);
                return;
            }
            Path current = normalizedRoot;
            for (Path segment : normalizedRoot.relativize(normalizedEffectiveRoot)) {
                current = current.resolve(segment);
                Files.setPosixFilePermissions(current, rootPermissions);
            }
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX file systems do not expose permissions through java.nio.
        }
    }

    private String currentWorkspaceId() {
        if (clientWorkspaceResolver == null) {
            return "default-workspace";
        }
        String workspaceId = clientWorkspaceResolver.resolveCurrentWorkspaceId();
        return hasText(workspaceId) ? workspaceId.trim() : "default-workspace";
    }

    private String workspacePathSegment(String workspaceId) {
        String normalized = hasText(workspaceId) ? workspaceId.trim() : "default-workspace";
        if (SAFE_WORKSPACE_SEGMENT.matcher(normalized).matches()) {
            return normalized;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(normalized.getBytes(StandardCharsets.UTF_8));
            return "ws-" + HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required for workspace report paths", e);
        }
    }

}
