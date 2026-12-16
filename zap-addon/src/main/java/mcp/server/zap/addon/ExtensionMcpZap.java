package mcp.server.zap.addon;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.parosproxy.paros.Constant;
import org.parosproxy.paros.control.Control;
import org.parosproxy.paros.core.scanner.Alert;
import org.parosproxy.paros.db.DatabaseException;
import org.parosproxy.paros.extension.ExtensionAdaptor;
import org.zaproxy.addon.reports.ExtensionReports;
import org.zaproxy.addon.reports.ReportData;
import org.zaproxy.addon.reports.Template;
import org.zaproxy.zap.extension.alert.AlertNode;

/** Renders stored findings using ZAP Reports without changing the session alert tree. */
public final class ExtensionMcpZap extends ExtensionAdaptor {
    public ExtensionMcpZap() {
        super("ExtensionMcpZap");
    }

    /**
     * The caller pairs a frozen session database with its trusted membership record.
     * A numeric scan ID is meaningful only within that pair. This prototype does not
     * authenticate the pair or infer membership from the session alert tree.
     */
    public Path renderRetained(int scanId, Map<Integer, List<Integer>> membership)
            throws DatabaseException, IOException {
        if (scanId < 0 || !membership.containsKey(scanId)) {
            throw new IllegalArgumentException("No retained membership for this scan");
        }
        var table = getModel().getDb().getTableAlert();
        var root = new AlertNode(-1, "Retained findings");
        var groups = new LinkedHashMap<Integer, AlertNode>();
        var seen = new HashSet<Integer>();
        for (int id : List.copyOf(membership.get(scanId))) {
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
            // Names can coincide across different rules. Keep each saved occurrence.
            AlertNode group = groups.get(alert.getPluginId());
            if (group == null) {
                group = node(alert);
                root.add(group);
                groups.put(alert.getPluginId(), group);
            }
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
            return file;
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(file);
            throw failure;
        }
    }

    private static AlertNode node(Alert alert) {
        var node = new AlertNode(alert.getRisk(), alert.getName());
        node.setAlert(alert);
        return node;
    }
}
