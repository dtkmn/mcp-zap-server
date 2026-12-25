package mcp.server.zap.addon;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.sf.json.JSONObject;
import org.parosproxy.paros.control.Control;
import org.parosproxy.paros.core.scanner.HostProcess;
import org.parosproxy.paros.db.DatabaseException;
import org.parosproxy.paros.extension.SessionChangedListener;
import org.parosproxy.paros.model.Session;
import org.zaproxy.zap.eventBus.Event;
import org.zaproxy.zap.eventBus.EventConsumer;
import org.zaproxy.zap.extension.api.API;
import org.zaproxy.zap.extension.api.ApiAction;
import org.zaproxy.zap.extension.api.ApiException;
import org.zaproxy.zap.extension.api.ApiImplementor;
import org.zaproxy.zap.extension.api.ApiResponse;
import org.zaproxy.zap.extension.api.ApiResponseElement;
import org.zaproxy.zap.extension.api.ApiResponseSet;
import org.zaproxy.zap.extension.ascan.ActiveScan;
import org.zaproxy.zap.extension.ascan.ExtensionActiveScan;
import org.zaproxy.zap.model.ScanEventPublisher;

/** Supplies crawl acceptance identity and exports completed records to MCP staging. */
final class RetainedReportApi extends ApiImplementor implements SessionChangedListener, EventConsumer {
    static final String CRAWL_START_ACTION = "crawlStart";
    static final String REPORT_SESSION_ACTION = "reportSession";
    static final String REPORT_CONTEXT_ACTION = "reportContext";
    static final String EXPORT_ACTION = "retainedReportV2";
    static final String EXPORT_WITH_INSTANCE_ACTION = "retainedReportV3";
    static final String PARAM_OBSERVATION_RUN_ID = "observationRunId";
    private static final String PARAM_INSTANCE_ID = "instanceId";
    private static final String PARAM_SESSION_ID = "sessionId";
    private static final String PARAM_SCAN_ID = "scanId";
    private static final String PARAM_REQUEST_ID = "requestId";
    private static final Logger LOGGER = Logger.getLogger(RetainedReportApi.class.getName());
    private final ExtensionMcpZap extension;
    private final String instanceId;
    private final CrawlObservationTracker observationTracker;
    private final AtomicReference<ReportSession> current = new AtomicReference<>(new ReportSession());

    static final class ReportSession {
        final String id = UUID.randomUUID().toString();
        private final Map<ActiveScan, Boolean> uninterrupted = new WeakHashMap<>();
        private int lastId = -1;
        private boolean active = true;

        // ZAP assigns increasing IDs within a session. A repeated ID cannot establish ownership.
        synchronized void observe(ActiveScan scan, boolean started) {
            if (!active) {
                return;
            }
            if (started && scan.getScanId() > lastId) {
                lastId = scan.getScanId();
                uninterrupted.putIfAbsent(scan, true);
            } else {
                uninterrupted.put(scan, false);
            }
        }

        // Normal completion also sets isStopped(). Only the explicit stop event disqualifies a run.
        synchronized boolean eligible(ActiveScan scan) {
            return active && Boolean.TRUE.equals(uninterrupted.get(scan));
        }

        synchronized void invalidate() {
            active = false;
            uninterrupted.clear();
        }

        synchronized boolean isActive() {
            return active;
        }
    }

    record ExportRequest(int scanId, String requestId) {}

    RetainedReportApi(ExtensionMcpZap extension, String instanceId) {
        this(extension, instanceId, null);
    }

    RetainedReportApi(ExtensionMcpZap extension, String instanceId, CrawlObservationTracker observationTracker) {
        this.extension = extension;
        this.instanceId = instanceId;
        this.observationTracker = observationTracker;
        addApiAction(new ApiAction(REPORT_SESSION_ACTION));
        addApiAction(new ApiAction(REPORT_CONTEXT_ACTION));
        addApiAction(new ApiAction(CRAWL_START_ACTION, List.of("component", "action"),
                List.of("url", "maxChildren", "recurse", "contextName", "subtreeOnly",
                        "contextId", "userId", "browser", "userName", "maxCrawlDepth",
                        "pageLoadTime", "numberOfBrowsers", "scopeCheck", "inScope")));
        addApiAction(new ApiAction(EXPORT_ACTION, List.of(PARAM_SESSION_ID, PARAM_SCAN_ID, PARAM_REQUEST_ID)));
        addApiAction(new ApiAction(EXPORT_WITH_INSTANCE_ACTION,
                List.of(PARAM_INSTANCE_ID, PARAM_SESSION_ID, PARAM_SCAN_ID, PARAM_REQUEST_ID)));
    }

    @Override
    public String getPrefix() {
        return "mcpzap";
    }

    @Override
    public void sessionAboutToChange(Session session) {
        ReportSession previous = current.getAndSet(null);
        if (previous != null) {
            previous.invalidate();
            if (observationTracker != null) {
                observationTracker.invalidateSession(previous.id);
            }
        }
    }

    @Override
    public void sessionChanged(Session session) {
        ReportSession previous = current.getAndSet(new ReportSession());
        if (previous != null) {
            previous.invalidate();
            if (observationTracker != null) {
                observationTracker.invalidateSession(previous.id);
            }
        }
    }

    @Override
    public void sessionScopeChanged(Session session) {
        // Scope updates do not rotate the ZAP session or active scan IDs.
    }

    @Override
    public void sessionModeChanged(Control.Mode mode) {
        // Mode updates do not rotate the ZAP session or active scan IDs.
    }

    @Override
    public void eventReceived(Event event) {
        if (event != null && event.getPublisher() != null
                && AjaxRunAttribution.AJAX_EVENT_PUBLISHER.equals(event.getPublisher().getPublisherName())) {
            if (observationTracker != null) {
                if (ScanEventPublisher.SCAN_STARTED_EVENT.equals(event.getEventType())) {
                    observationTracker.ajaxAttribution().onScanStarted();
                } else if (ScanEventPublisher.SCAN_STOPPED_EVENT.equals(event.getEventType())) {
                    observationTracker.ajaxAttribution().onScanStopped();
                }
            }
            return;
        }
        ReportSession session = current.get();
        if (session == null) return;
        int id;
        try {
            id = Integer.parseInt(event.getParameters().get(ScanEventPublisher.SCAN_ID));
        } catch (NumberFormatException ignored) {
            return;
        }
        ActiveScan scan = lookup(id);
        if (scan != null && scan.getScanId() == id) {
            session.observe(scan, ScanEventPublisher.SCAN_STARTED_EVENT.equals(event.getEventType()));
        }
    }

    private static ActiveScan lookup(int id) {
        var active = Control.getSingleton().getExtensionLoader().getExtension(ExtensionActiveScan.class);
        return active == null ? null : active.getScan(id);
    }

    @Override
    public ApiResponse handleApiAction(String name, JSONObject params) throws ApiException {
        if (extension.getModel().getOptionsParam().getApiParam().isDisableKey()) {
            throw new ApiException(ApiException.Type.NO_ACCESS);
        }
        ReportSession session = current.get();
        if (session == null) throw new ApiException(ApiException.Type.BAD_STATE);
        if (REPORT_SESSION_ACTION.equals(name)) return new ApiResponseElement(PARAM_SESSION_ID, session.id);
        if (REPORT_CONTEXT_ACTION.equals(name)) return buildReportContext(session);
        if (CRAWL_START_ACTION.equals(name)) return startCrawl(session, params);
        boolean requireInstance = EXPORT_WITH_INSTANCE_ACTION.equals(name);
        if (!EXPORT_ACTION.equals(name) && !requireInstance) throw new ApiException(ApiException.Type.BAD_ACTION);
        verifyIdentity(session, params, requireInstance);
        ExportRequest request = parseExportRequest(params);
        try {
            return export(session, request.scanId(), request.requestId());
        } catch (IOException | DatabaseException | RuntimeException failure) {
            // Do not return private paths, session contents or database exceptions to API clients.
            throw new ApiException(ApiException.Type.BAD_STATE);
        }
    }

    private ApiResponse startCrawl(ReportSession session, JSONObject params) throws ApiException {
        String component = params.optString("component");
        String action = params.optString("action");
        if (!CrawlStartReceipt.supports(component, action)) {
            throw new ApiException(ApiException.Type.ILLEGAL_PARAMETER);
        }
        ApiImplementor delegate = API.getInstance().getImplementors().get(component);
        ApiAction nativeAction = delegate == null ? null : delegate.getApiAction(action);
        if (nativeAction == null) {
            // The companion exists. A missing crawler must not look like an old companion.
            throw new ApiException(ApiException.Type.BAD_STATE);
        }
        JSONObject forwarded = new JSONObject();
        for (var parameter : nativeAction.getParameters()) {
            String name = parameter.getName();
            if (parameter.isRequired() && (!params.has(name) || params.getString(name).isEmpty())) {
                throw new ApiException(ApiException.Type.MISSING_PARAMETER, name);
            }
            if (params.has(name)) forwarded.put(name, params.getString(name));
        }
        AjaxRunAttribution.AjaxRunHandle ajaxHandle = null;
        try {
            if (observationTracker != null && "ajaxSpider".equals(component)) {
                try {
                    ajaxHandle = observationTracker.ajaxAttribution().beginCapture(
                            session.id, () -> current.get() == session && session.isActive());
                } catch (RuntimeException failure) {
                    LOGGER.log(Level.WARNING, "AJAX observation pre-capture failed; continuing without observation ({0})",
                            failure.getClass().getSimpleName());
                    ajaxHandle = null;
                }
            }
            CrawlStartReceipt receipt;
            try {
                receipt = CrawlStartReceipt.capture(component, instanceId, session.id,
                        () -> current.get() == session && session.isActive(), () -> {
                            ApiResponse response = delegate.handleApiAction(action, forwarded);
                            if (!(response instanceof ApiResponseElement element)) {
                                throw new IllegalStateException("Unexpected crawl acknowledgement");
                            }
                            return element.getValue();
                        });
            } finally {
                if (ajaxHandle != null && observationTracker != null) {
                    observationTracker.ajaxAttribution().clearCallerBinding();
                }
            }
            String observationRunId = CrawlObservationTracker.attachOptionalObservation(
                    observationTracker,
                    component,
                    session.id,
                    () -> current.get() == session && session.isActive(),
                    receipt,
                    ajaxHandle);
            Map<String, String> values = new LinkedHashMap<>();
            values.put(PARAM_INSTANCE_ID, receipt.instanceId());
            values.put(PARAM_SESSION_ID, receipt.sessionId());
            values.put("result", receipt.result());
            if (receipt.scanId() != null) values.put(PARAM_SCAN_ID, receipt.scanId());
            if (observationRunId != null) values.put(PARAM_OBSERVATION_RUN_ID, observationRunId);
            return new ApiResponseSet<>(CRAWL_START_ACTION, values);
        } catch (ApiException failure) {
            if (ajaxHandle != null) {
                ajaxHandle.abort();
            }
            if (failure.getType() == ApiException.Type.BAD_ACTION
                    || failure.getType() == ApiException.Type.NO_IMPLEMENTOR) {
                // Never turn an error after entering a start handler into permission to try again.
                throw new ApiException(ApiException.Type.BAD_STATE);
            }
            throw failure;
        } catch (RuntimeException failure) {
            if (ajaxHandle != null) {
                ajaxHandle.abort();
            }
            throw new ApiException(ApiException.Type.BAD_STATE);
        }
    }

    private ApiResponse buildReportContext(ReportSession session) throws ApiException {
        if (instanceId == null) throw new ApiException(ApiException.Type.BAD_STATE);
        Map<String, String> values = new LinkedHashMap<>();
        values.put(PARAM_INSTANCE_ID, instanceId);
        values.put(PARAM_SESSION_ID, session.id);
        return new ApiResponseSet<>(REPORT_CONTEXT_ACTION, values);
    }

    private void verifyIdentity(ReportSession session, JSONObject params, boolean requireInstance) throws ApiException {
        if (requireInstance && (instanceId == null || !instanceId.equals(params.optString(PARAM_INSTANCE_ID)))) {
            throw new ApiException(ApiException.Type.BAD_STATE);
        }
        if (!session.id.equals(params.optString(PARAM_SESSION_ID))) {
            throw new ApiException(ApiException.Type.BAD_STATE);
        }
    }

    static ExportRequest parseExportRequest(JSONObject params) throws ApiException {
        String value = params.optString(PARAM_SCAN_ID);
        String requestId = params.optString(PARAM_REQUEST_ID);
        try {
            int id = Integer.parseInt(value);
            if (id < 0 || !Integer.toString(id).equals(value) || !UUID.fromString(requestId).toString().equals(requestId)) {
                throw new ApiException(ApiException.Type.ILLEGAL_PARAMETER);
            }
            return new ExportRequest(id, requestId);
        } catch (IllegalArgumentException invalid) {
            throw new ApiException(ApiException.Type.ILLEGAL_PARAMETER);
        }
    }

    private ApiResponse export(ReportSession session, int id, String requestId)
            throws DatabaseException, IOException, ApiException {
        ActiveScan scan = lookup(id);
        if (scan == null || scan.getScanId() != id || scan.getTimeFinished() == null
                || scan.getState() != ActiveScan.State.FINISHED || !session.eligible(scan)) {
            throw new ApiException(ApiException.Type.BAD_STATE);
        }
        List<Integer> ids = List.copyOf(scan.getAlertsIds());
        // ZAP skips unpersisted alerts in getAlertsIds(). A missing record must not look like a clean run.
        var hosts = scan.getHostProcesses();
        if (hosts.isEmpty() || hosts.stream().mapToLong(HostProcess::getAlertCount).sum() != ids.size()) {
            throw new ApiException(ApiException.Type.BAD_STATE);
        }
        RetainedReport rendered = extension.renderRetained(id, ids);
        try {
            if (current.get() != session) throw new ApiException(ApiException.Type.BAD_STATE);
            stage(rendered.file(), requestId);
            if (lookup(id) != scan || !ids.equals(scan.getAlertsIds()) || !session.eligible(scan)
                    || current.get() != session) {
                throw new ApiException(ApiException.Type.BAD_STATE);
            }
            return new ApiResponseElement("sha256", rendered.sha256());
        } finally {
            Files.deleteIfExists(rendered.file());
        }
    }

    private static void stage(Path file, String requestId) throws IOException {
        String configured = System.getenv("ZAP_REPORT_DIRECTORY");
        Path root = Path.of(configured == null || configured.isBlank() ? "/zap/wrk" : configured);
        long size = Files.size(file);
        if (!root.isAbsolute() || !root.equals(root.normalize()) || size == 0 || size > RetainedReport.MAX_BYTES) {
            throw new IOException("Invalid report directory or size");
        }
        try (var request = openDirectory(root.resolve(".report-staging").resolve(requestId));
             var source = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
             var target = request.newByteChannel(Path.of("report.json"),
                     Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                     PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
             var output = Channels.newOutputStream(target)) {
            if (source.transferTo(output) != size) {
                throw new IOException("Report changed during export");
            }
        }
    }

    // Open every component relative to its parent handle so a concurrent path swap cannot redirect writes.
    private static SecureDirectoryStream<Path> openDirectory(Path path) throws IOException {
        if (path.getParent() == null) {
            var directory = Files.newDirectoryStream(path);
            if (directory instanceof SecureDirectoryStream<Path> secure) return secure;
            directory.close();
            throw new IOException("Secure directory handles required");
        }
        try (var parent = openDirectory(path.getParent())) {
            return parent.newDirectoryStream(path.getFileName(), LinkOption.NOFOLLOW_LINKS);
        }
    }
}
