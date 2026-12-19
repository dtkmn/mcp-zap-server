package mcp.server.zap.addon;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.parosproxy.paros.Constant;
import org.parosproxy.paros.control.Control;
import org.parosproxy.paros.core.scanner.Alert;
import org.parosproxy.paros.db.DatabaseException;
import org.parosproxy.paros.extension.ExtensionAdaptor;
import org.parosproxy.paros.extension.ExtensionHook;
import org.zaproxy.addon.reports.ExtensionReports;
import org.zaproxy.addon.reports.ReportData;
import org.zaproxy.addon.reports.Template;
import org.zaproxy.zap.ZAP;
import org.zaproxy.zap.extension.alert.AlertNode;
import org.zaproxy.zap.extension.ascan.ActiveScanEventPublisher;
import org.zaproxy.zap.model.ScanEventPublisher;

/** Renders stored findings using ZAP Reports without changing the session alert tree. */
public final class ExtensionMcpZap extends ExtensionAdaptor {
    private static final Logger LOGGER = Logger.getLogger(ExtensionMcpZap.class.getName());
    private RetainedReportApi api;

    public ExtensionMcpZap() {
        super("ExtensionMcpZap");
    }

    @Override
    public void hook(ExtensionHook hook) {
        super.hook(hook);
        String instanceId = loadInstanceId();
        api = new RetainedReportApi(this, instanceId);
        hook.addSessionListener(api);
        hook.addApiImplementor(api);
        ZAP.getEventBus().registerConsumer(api, ActiveScanEventPublisher.getPublisher().getPublisherName(),
                ScanEventPublisher.SCAN_STARTED_EVENT, ScanEventPublisher.SCAN_STOPPED_EVENT);
    }

    private String loadInstanceId() {
        try {
            return ZapInstanceIdentity.loadOrCreate(Path.of(Constant.getZapHome()));
        } catch (IOException | RuntimeException failure) {
            LOGGER.log(Level.WARNING, "Persistent ZAP instance identity unavailable; reportContext and retainedReportV3 disabled ({0})",
                    failure.getClass().getSimpleName());
            return null;
        }
    }

    @Override
    public void unload() {
        if (api != null) {
            ZAP.getEventBus().unregisterConsumer(api);
        }
        super.unload();
    }

    /**
     * The caller must bind these occurrence IDs to the session being rendered.
     * The session-wide alert tree cannot establish membership.
     */
    public Path renderRetained(int scanId, Map<Integer, List<Integer>> membership)
            throws DatabaseException, IOException {
        if (!membership.containsKey(scanId)) {
            throw new IllegalArgumentException("No retained membership for this scan");
        }
        return renderRetained(scanId, List.copyOf(membership.get(scanId))).file();
    }

    RetainedReport renderRetained(int scanId, List<Integer> ids) throws DatabaseException, IOException {
        if (scanId < 0) throw new IllegalArgumentException("Invalid scan ID");
        var table = getModel().getDb().getTableAlert();
        var root = new AlertNode(-1, "Retained findings");
        var groups = new LinkedHashMap<FindingKey, AlertNode>();
        var seen = new HashSet<Integer>();
        for (int id : ids) {
            if (id < 0 || !seen.add(id)) {
                throw new IllegalArgumentException("Invalid or repeated occurrence");
            }
            var row = table.read(id);
            if (row == null || row.getAlertId() != id || row.getSourceId() != Alert.Source.ACTIVE.getId()) {
                throw new IllegalStateException("Missing or unrelated occurrence");
            }
            var alert = new Alert(row);
            if (alert.getMessage() == null || alert.getUri().isBlank() || alert.getRisk() < 0) {
                throw new IllegalStateException("Incomplete or excluded occurrence");
            }
            // One rule can emit distinct findings, and different rules can share a name.
            var group = groups.computeIfAbsent(new FindingKey(alert), key -> {
                var parent = node(alert);
                root.add(parent);
                return parent;
            });
            group.add(node(alert));
        }

        var data = new ReportData("retained");
        data.setTitle("Retained findings");
        data.setAlertTreeRootNode(root);
        data.addReportObjects("mcpzapScanId", scanId);
        var reports = Control.getSingleton().getExtensionLoader().getExtension(ExtensionReports.class);
        Path home = Path.of(Constant.getZapHome());
        var template = new Template(home.resolve("mcpzap/retained/template.yaml").toFile());
        Path file = Files.createTempFile(home, "retained-", ".json");
        try {
            reports.generateReport(data, template, file.toString(), false);
            return RetainedReport.validate(file, scanId, seen);
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(file);
            throw failure;
        }
    }

    private record FindingKey(int ruleId, String alertRef, String name, int risk, int confidence) {
        FindingKey(Alert alert) {
            this(alert.getPluginId(), alert.getAlertRef(), alert.getName(), alert.getRisk(), alert.getConfidence());
        }
    }

    private static AlertNode node(Alert alert) {
        var node = new AlertNode(alert.getRisk(), alert.getName());
        node.setAlert(alert);
        return node;
    }
}
