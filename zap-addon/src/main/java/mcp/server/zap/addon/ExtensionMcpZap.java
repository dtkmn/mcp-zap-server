package mcp.server.zap.addon;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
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
    private CrawlObservationTracker observationTracker;
    private PostgresReportWriter reportWriter;

    public ExtensionMcpZap() {
        super("ExtensionMcpZap");
    }

    @Override
    public void hook(ExtensionHook hook) {
        super.hook(hook);
        try (var registration = new HookRegistration()) {
            registerApi(hook);
            registration.complete = true;
        }
    }

    /** Roll back a partial hook and preserve the registration error if cleanup also fails. */
    private final class HookRegistration implements AutoCloseable {
        private boolean complete;

        @Override
        public void close() {
            if (!complete) releaseResources();
        }
    }

    private void registerApi(ExtensionHook hook) {
        String instanceId = loadInstanceId();
        observationTracker = createObservationTracker(instanceId);
        var api = new RetainedReportApi(this, instanceId, observationTracker);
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
        reportWriter = new PostgresReportWriter(config);
        LOGGER.log(Level.INFO, "MCP ZAP observation writer enabled (table={0}, pollIntervalMs={1})",
                new Object[]{ObservationPostgresConfig.OBSERVATION_TABLE, config.pollIntervalMs()});
        return new CrawlObservationTracker(
                instanceId,
                new PostgresObservationWriter(config),
                new ZapNumericScanBinder(apiRef, reportWriter),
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
        private final PostgresReportWriter reports;

        private ZapNumericScanBinder(AtomicReference<RetainedReportApi> apiRef, PostgresReportWriter reports) {
            this.apiRef = apiRef;
            this.reports = reports;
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
            return NumericScanHandle.httpSpider(
                    () -> lookupExtension(EXT_SPIDER) == extension && controller.getScan(scanId) == accepted
                            && accepted.getScanId() == scanId,
                    accepted::isStopped, accepted::isRunning, accepted::getProgress,
                    () -> {
                        RetainedReportApi reportApi = apiRef.get();
                        return reportApi == null ? ScanCompletionTracker.Completion.NONE : reportApi.spiderCompletion(accepted);
                    },
                    () -> {
                        RetainedReportApi reportApi = apiRef.get();
                        return reportApi != null && reportApi.requestSpiderStop(accepted);
                    });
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
            NumericScanHandle live = NumericScanHandle.activeScan(
                    () -> lookupExtension(ExtensionActiveScan.class) == extension
                            && extension.getScan(scanId) == accepted && accepted.getScanId() == scanId,
                    () -> accepted.getState() == ActiveScan.State.FINISHED,
                    () -> accepted.getTimeFinished() != null, accepted::getProgress,
                    () -> {
                        RetainedReportApi reportApi = apiRef.get();
                        return reportApi != null && reportApi.isActiveScanCompletedUninterrupted(accepted);
                    },
                    () -> {
                        RetainedReportApi reportApi = apiRef.get();
                        return reportApi != null && reportApi.requestActiveScanStop(accepted);
                    });
            return new NumericScanHandle.Reportable(live, sample -> reports.submit(sample, live, () -> {
                RetainedReportApi reportApi = apiRef.get();
                if (reportApi == null) throw new IOException("Companion unloaded");
                return reportApi.renderStored(sample, accepted);
            }));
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
            return NumericScanHandle.clientCrawl(() -> {
                try {
                    return lookupExtension(EXT_CLIENT) == extension && getScanMethod.invoke(extension, scanId) == accepted
                            && accepted.getScanId() == scanId;
                } catch (ReflectiveOperationException | RuntimeException failure) {
                    return false;
                }
            }, accepted::isStopped, accepted::isRunning, accepted::getProgress, accepted::stopScan);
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
        releaseResources();
        super.unload();
    }

    private void releaseResources() {
        var api = apiRef.getAndSet(null);
        try (PostgresReportWriter reports = reportWriter;
             CrawlObservationTracker tracker = observationTracker) {
            if (api != null) {
                ZAP.getEventBus().unregisterConsumer(api);
            }
        } finally {
            observationTracker = null;
            reportWriter = null;
        }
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
        var root = new AlertNode(-1, "Retained findings");
        var groups = new LinkedHashMap<FindingKey, AlertNode>();
        var seen = visitOccurrences(ids, alert -> {
            // One rule can emit distinct findings, and different rules can share a name.
            var group = groups.computeIfAbsent(new FindingKey(alert), key -> {
                var parent = node(alert);
                root.add(parent);
                return parent;
            });
            group.add(node(alert));
        });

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

    StoredReport renderStored(int scanId, List<Integer> ids) throws DatabaseException, IOException {
        // Even with empty URIs and one-digit IDs every projected occurrence exceeds 80 bytes.
        if (ids.size() > RetainedReport.MAX_BYTES / 80) throw new StoredReport.TooLarge();
        var groups = new LinkedHashMap<FindingKey, StoredReport.Finding>();
        var seen = visitOccurrences(ids, alert -> {
            if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("Companion unloaded");
            var finding = groups.computeIfAbsent(new FindingKey(alert),
                    key -> new StoredReport.Finding(key.ruleId(), new ArrayList<>()));
            finding.instances().add(new StoredReport.Occurrence(alert.getAlertId(), alert.getHistoryId(),
                    alert.getSourceHistoryId(), alert.getUri(), alert.getRisk()));
        });
        return new StoredReport(scanId, groups.values(), seen);
    }

    private Set<Integer> visitOccurrences(List<Integer> ids, Consumer<Alert> visitor) throws DatabaseException {
        var table = getModel().getDb().getTableAlert();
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
            visitor.accept(alert);
        }
        return seen;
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
