package mcp.server.zap.addon;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.parosproxy.paros.Constant;
import org.parosproxy.paros.control.Control;
import org.parosproxy.paros.core.scanner.Alert;
import org.parosproxy.paros.db.DatabaseException;
import org.parosproxy.paros.extension.Extension;
import org.parosproxy.paros.extension.ExtensionAdaptor;
import org.parosproxy.paros.extension.ExtensionHook;
import org.zaproxy.addon.reports.ExtensionReports;
import org.zaproxy.addon.reports.ReportData;
import org.zaproxy.addon.reports.Template;
import org.zaproxy.zap.ZAP;
import org.zaproxy.zap.extension.alert.AlertNode;
import org.zaproxy.zap.extension.ascan.ActiveScan;
import org.zaproxy.zap.extension.ascan.ActiveScanEventPublisher;
import org.zaproxy.zap.extension.ascan.ExtensionActiveScan;
import org.zaproxy.zap.model.GenericScanner2;
import org.zaproxy.zap.model.ScanController;
import org.zaproxy.zap.model.ScanEventPublisher;

/** Renders stored findings using ZAP Reports without changing the session alert tree. */
public final class ExtensionMcpZap extends ExtensionAdaptor {
    private static final Logger LOGGER = Logger.getLogger(ExtensionMcpZap.class.getName());
    private static final String EXT_SPIDER = "ExtensionSpider2";
    private static final String EXT_CLIENT = "ExtensionClientIntegration";
    private final AtomicReference<RetainedReportApi> apiRef = new AtomicReference<>();
    private RetainedReportApi api;
    private CrawlObservationTracker observationTracker;

    public ExtensionMcpZap() {
        super("ExtensionMcpZap");
    }

    @Override
    public void hook(ExtensionHook hook) {
        super.hook(hook);
        String instanceId = loadInstanceId();
        observationTracker = createObservationTracker(instanceId);
        api = new RetainedReportApi(this, instanceId, observationTracker);
        apiRef.set(api);
        hook.addSessionListener(api);
        hook.addApiImplementor(api);
        ZAP.getEventBus().registerConsumer(api, ActiveScanEventPublisher.getPublisher().getPublisherName(),
                ScanEventPublisher.SCAN_STARTED_EVENT,
                ScanEventPublisher.SCAN_STOPPED_EVENT,
                ScanEventPublisher.SCAN_COMPLETED_EVENT);
        if (observationTracker != null) {
            ZAP.getEventBus().registerConsumer(api, AjaxRunAttribution.AJAX_EVENT_PUBLISHER,
                    ScanEventPublisher.SCAN_STARTED_EVENT, ScanEventPublisher.SCAN_STOPPED_EVENT);
            ZAP.getEventBus().registerConsumer(api, RetainedReportApi.SPIDER_EVENT_PUBLISHER,
                    ScanEventPublisher.SCAN_STARTED_EVENT,
                    ScanEventPublisher.SCAN_STOPPED_EVENT,
                    ScanEventPublisher.SCAN_COMPLETED_EVENT);
            ZAP.getEventBus().registerConsumer(api, RetainedReportApi.LEGACY_SPIDER_EVENT_PUBLISHER,
                    ScanEventPublisher.SCAN_STARTED_EVENT,
                    ScanEventPublisher.SCAN_STOPPED_EVENT,
                    ScanEventPublisher.SCAN_COMPLETED_EVENT);
        }
    }

    private CrawlObservationTracker createObservationTracker(String instanceId) {
        Optional<ObservationPostgresConfig> configOpt;
        try {
            configOpt = ObservationPostgresConfig.fromEnvironment();
        } catch (IllegalArgumentException invalidConfig) {
            LOGGER.log(Level.WARNING, "Invalid MCP ZAP observation configuration; observation writer disabled ({0})",
                    invalidConfig.getMessage());
            return null;
        }
        if (configOpt.isEmpty()) {
            return null;
        }
        if (instanceId == null) {
            LOGGER.log(Level.WARNING, "Persistent ZAP instance identity unavailable; observation writer disabled");
            return null;
        }
        ObservationPostgresConfig config = configOpt.get();
        PostgresObservationWriter writer = new PostgresObservationWriter(config);
        LOGGER.log(Level.INFO, "MCP ZAP observation writer enabled (table={0}, pollIntervalMs={1})",
                new Object[]{ObservationPostgresConfig.OBSERVATION_TABLE, config.pollIntervalMs()});
        return new CrawlObservationTracker(
                instanceId,
                writer.asSink(),
                new ZapNumericScanBinder(apiRef),
                new AjaxRunAttribution(),
                config.pollIntervalMs()
        );
    }

    /**
     * Binds accepted HTTP Spider, Client Spider, and Active Scan runs to their exact live ZAP
     * {@link GenericScanner2} object and owning {@link Extension} instance. Never trusts a recycled numeric ID.
     */
    private static final class ZapNumericScanBinder implements NumericScanHandle.Binder {
        private final AtomicReference<RetainedReportApi> apiRef;

        private ZapNumericScanBinder(AtomicReference<RetainedReportApi> apiRef) {
            this.apiRef = apiRef;
        }

        @Override
        public NumericScanHandle bind(String component, String nativeScanId) {
            int scanId;
            try {
                scanId = Integer.parseInt(nativeScanId);
                if (scanId < 0 || !Integer.toString(scanId).equals(nativeScanId)) {
                    return null;
                }
            } catch (NumberFormatException invalid) {
                return null;
            }
            if ("spider".equals(component)) {
                return bindSpiderScan(scanId);
            }
            if ("clientSpider".equals(component)) {
                return bindClientSpiderScan(scanId);
            }
            if ("ascan".equals(component)) {
                return bindActiveScan(scanId);
            }
            return null;
        }

        private NumericScanHandle bindSpiderScan(int scanId) {
            Extension extension = lookupExtension(EXT_SPIDER);
            if (!(extension instanceof ScanController<?> controller)) {
                return null;
            }
            GenericScanner2 accepted = controller.getScan(scanId);
            if (accepted == null || accepted.getScanId() != scanId) {
                return null;
            }
            return () -> {
                if (lookupExtension(EXT_SPIDER) != extension) {
                    return NumericScanHandle.Snapshot.invalid();
                }
                GenericScanner2 current = controller.getScan(scanId);
                if (current != accepted || accepted.getScanId() != scanId) {
                    return NumericScanHandle.Snapshot.invalid();
                }
                boolean stopped = accepted.isStopped() && !accepted.isRunning();
                RetainedReportApi reportApi = apiRef.get();
                boolean confirmedCompleted = stopped && reportApi != null
                        && reportApi.isSpiderCompletedUninterrupted(accepted);
                return NumericScanHandle.Snapshot.active(stopped, accepted.getProgress(), confirmedCompleted);
            };
        }

        private NumericScanHandle bindActiveScan(int scanId) {
            ExtensionActiveScan extension = lookupExtension(ExtensionActiveScan.class);
            if (extension == null) {
                return null;
            }
            ActiveScan accepted = extension.getScan(scanId);
            if (accepted == null || accepted.getScanId() != scanId) {
                return null;
            }
            return () -> {
                if (lookupExtension(ExtensionActiveScan.class) != extension) {
                    return NumericScanHandle.Snapshot.invalid();
                }
                ActiveScan current = extension.getScan(scanId);
                if (current != accepted || accepted.getScanId() != scanId) {
                    return NumericScanHandle.Snapshot.invalid();
                }
                boolean stopped = accepted.getState() == ActiveScan.State.FINISHED;
                RetainedReportApi reportApi = apiRef.get();
                boolean confirmedCompleted = stopped && accepted.getTimeFinished() != null
                        && reportApi != null && reportApi.isActiveScanCompletedUninterrupted(accepted);
                return NumericScanHandle.Snapshot.active(stopped, accepted.getProgress(), confirmedCompleted);
            };
        }

        private NumericScanHandle bindClientSpiderScan(int scanId) {
            Extension extension = lookupExtension(EXT_CLIENT);
            if (extension == null) {
                return null;
            }
            Method getScanMethod;
            Object raw;
            try {
                getScanMethod = extension.getClass().getMethod("getScan", int.class);
                raw = getScanMethod.invoke(extension, scanId);
            } catch (ReflectiveOperationException | RuntimeException failure) {
                return null;
            }
            if (!(raw instanceof GenericScanner2 accepted) || accepted.getScanId() != scanId) {
                return null;
            }
            return () -> {
                if (lookupExtension(EXT_CLIENT) != extension) {
                    return NumericScanHandle.Snapshot.invalid();
                }
                Object current;
                try {
                    current = getScanMethod.invoke(extension, scanId);
                } catch (ReflectiveOperationException | RuntimeException failure) {
                    return NumericScanHandle.Snapshot.invalid();
                }
                if (current != accepted || accepted.getScanId() != scanId) {
                    return NumericScanHandle.Snapshot.invalid();
                }
                return NumericScanHandle.Snapshot.active(accepted.isStopped(), accepted.getProgress(), false);
            };
        }

        private static Extension lookupExtension(String name) {
            Control control = Control.getSingleton();
            if (control == null || control.getExtensionLoader() == null) {
                return null;
            }
            return control.getExtensionLoader().getExtension(name);
        }

        private static <T extends Extension> T lookupExtension(Class<T> type) {
            Control control = Control.getSingleton();
            if (control == null || control.getExtensionLoader() == null) {
                return null;
            }
            return control.getExtensionLoader().getExtension(type);
        }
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
        apiRef.set(null);
        if (api != null) {
            ZAP.getEventBus().unregisterConsumer(api);
        }
        if (observationTracker != null) {
            observationTracker.close();
            observationTracker = null;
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
