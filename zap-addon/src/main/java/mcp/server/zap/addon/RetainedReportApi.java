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
import net.sf.json.JSONObject;
import org.parosproxy.paros.control.Control;
import org.parosproxy.paros.core.scanner.HostProcess;
import org.parosproxy.paros.db.DatabaseException;
import org.parosproxy.paros.extension.SessionChangedListener;
import org.parosproxy.paros.model.Session;
import org.zaproxy.zap.eventBus.Event;
import org.zaproxy.zap.eventBus.EventConsumer;
import org.zaproxy.zap.extension.api.ApiAction;
import org.zaproxy.zap.extension.api.ApiException;
import org.zaproxy.zap.extension.api.ApiImplementor;
import org.zaproxy.zap.extension.api.ApiResponse;
import org.zaproxy.zap.extension.api.ApiResponseElement;
import org.zaproxy.zap.extension.api.ApiResponseSet;
import org.zaproxy.zap.extension.ascan.ActiveScan;
import org.zaproxy.zap.extension.ascan.ExtensionActiveScan;
import org.zaproxy.zap.model.ScanEventPublisher;

/** Exports existing completed records to an MCP-owned staging directory. */
final class RetainedReportApi extends ApiImplementor implements SessionChangedListener, EventConsumer {
    static final String REPORT_SESSION_ACTION = "reportSession";
    static final String REPORT_CONTEXT_ACTION = "reportContext";
    static final String EXPORT_ACTION = "retainedReportV2";
    static final String EXPORT_WITH_INSTANCE_ACTION = "retainedReportV3";
    private static final String PARAM_INSTANCE_ID = "instanceId";
    private static final String PARAM_SESSION_ID = "sessionId";
    private static final String PARAM_SCAN_ID = "scanId";
    private static final String PARAM_REQUEST_ID = "requestId";
    private final ExtensionMcpZap extension;
    private final String instanceId;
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
    }

    record ExportRequest(int scanId, String requestId) {}

    RetainedReportApi(ExtensionMcpZap extension, String instanceId) {
        this.extension = extension;
        this.instanceId = instanceId;
        addApiAction(new ApiAction(REPORT_SESSION_ACTION));
        addApiAction(new ApiAction(REPORT_CONTEXT_ACTION));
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
        }
    }

    @Override
    public void sessionChanged(Session session) {
        ReportSession previous = current.getAndSet(new ReportSession());
        if (previous != null) {
            previous.invalidate();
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
