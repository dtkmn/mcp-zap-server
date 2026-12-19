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
import net.sf.json.JSONObject;
import org.parosproxy.paros.control.Control;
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
    static final String REPORT_CONTEXT_ACTION = "reportContext";
    static final String EXPORT_ACTION = "retainedReportV2";
    static final String EXPORT_WITH_INSTANCE_ACTION = "retainedReportV3";
    private final ExtensionMcpZap extension;
    private final String instanceId;
    private volatile ReportSession current = new ReportSession();

    private static final class ReportSession {
        final String id = UUID.randomUUID().toString();
        private final Map<ActiveScan, Boolean> uninterrupted = new WeakHashMap<>();
        private int lastId = -1;

        // ZAP assigns increasing IDs within a session. A repeated ID cannot establish ownership.
        synchronized void observe(ActiveScan scan, boolean started) {
            if (started && scan.getScanId() > lastId) {
                lastId = scan.getScanId();
                uninterrupted.putIfAbsent(scan, true);
            } else {
                uninterrupted.put(scan, false);
            }
        }

        // Normal completion also sets isStopped(). Only the explicit stop event disqualifies a run.
        synchronized boolean eligible(ActiveScan scan) {
            return Boolean.TRUE.equals(uninterrupted.get(scan));
        }
    }

    RetainedReportApi(ExtensionMcpZap extension, String instanceId) {
        this.extension = extension;
        this.instanceId = instanceId;
        addApiAction(new ApiAction("reportSession"));
        addApiAction(new ApiAction(REPORT_CONTEXT_ACTION));
        addApiAction(new ApiAction(EXPORT_ACTION, List.of("sessionId", "scanId", "requestId")));
        addApiAction(new ApiAction(EXPORT_WITH_INSTANCE_ACTION, List.of("instanceId", "sessionId", "scanId", "requestId")));
    }

    @Override
    public String getPrefix() {
        return "mcpzap";
    }

    @Override
    public void sessionAboutToChange(Session session) {
        current = null;
    }

    @Override
    public void sessionChanged(Session session) {
        current = new ReportSession();
    }

    @Override public void sessionScopeChanged(Session session) {}
    @Override public void sessionModeChanged(Control.Mode mode) {}

    @Override
    public void eventReceived(Event event) {
        ReportSession session = current;
        if (session == null) return;
        int id = Integer.parseInt(event.getParameters().get(ScanEventPublisher.SCAN_ID));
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
        ReportSession session = current;
        if (session == null) throw new ApiException(ApiException.Type.BAD_STATE);
        if ("reportSession".equals(name)) return new ApiResponseElement("sessionId", session.id);
        if (REPORT_CONTEXT_ACTION.equals(name)) {
            if (instanceId == null) throw new ApiException(ApiException.Type.BAD_STATE);
            Map<String, String> values = new LinkedHashMap<>();
            values.put("instanceId", instanceId);
            values.put("sessionId", session.id);
            return new ApiResponseSet<>(REPORT_CONTEXT_ACTION, values);
        }
        boolean requireInstance = EXPORT_WITH_INSTANCE_ACTION.equals(name);
        if (!EXPORT_ACTION.equals(name) && !requireInstance) throw new ApiException(ApiException.Type.BAD_ACTION);
        if (requireInstance && (instanceId == null || !instanceId.equals(params.optString("instanceId")))) {
            throw new ApiException(ApiException.Type.BAD_STATE);
        }
        if (!session.id.equals(params.optString("sessionId"))) throw new ApiException(ApiException.Type.BAD_STATE);
        String value = params.optString("scanId");
        String requestId = params.optString("requestId");
        int id;
        try {
            id = Integer.parseInt(value);
            if (id < 0 || !Integer.toString(id).equals(value) || !UUID.fromString(requestId).toString().equals(requestId)) {
                throw new ApiException(ApiException.Type.ILLEGAL_PARAMETER);
            }
        } catch (IllegalArgumentException invalid) {
            throw new ApiException(ApiException.Type.ILLEGAL_PARAMETER);
        }
        try {
            return export(session, id, requestId);
        } catch (IOException | DatabaseException | RuntimeException failure) {
            // Do not return private paths, session contents or database exceptions to API clients.
            throw new ApiException(ApiException.Type.BAD_STATE);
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
        if (hosts.isEmpty() || hosts.stream().mapToLong(host -> host.getAlertCount()).sum() != ids.size()) {
            throw new ApiException(ApiException.Type.BAD_STATE);
        }
        RetainedReport rendered = extension.renderRetained(id, ids);
        try {
            if (current != session) throw new ApiException(ApiException.Type.BAD_STATE);
            stage(rendered.file(), requestId);
            if (lookup(id) != scan || !ids.equals(scan.getAlertsIds()) || !session.eligible(scan) || current != session) {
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
