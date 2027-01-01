package mcp.server.zap.core.gateway;

import static mcp.server.zap.core.configuration.ScanLimitProperties.DEFAULT_SPIDER_MAX_CHILDREN;

import java.util.List;
import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;

/**
 * Gateway-facing execution contract for crawl and attack operations.
 */
public interface EngineScanExecution {

    /** Total transport deadline for the single companion stop, including a slow response body. */
    int COMPANION_STOP_TIMEOUT_MS = 3_000;

    String startSpiderScan(SpiderScanRequest request);

    default String startSpiderScan(SpiderScanRequest request, NativeScanLaunch launch) {
        launch.beforeDispatch();
        String id = startSpiderScan(request);
        launch.accepted(id);
        return id;
    }

    String startSpiderScanAsUser(AuthenticatedSpiderScanRequest request);

    default String startSpiderScanAsUser(AuthenticatedSpiderScanRequest request, NativeScanLaunch launch) {
        launch.beforeDispatch();
        String id = startSpiderScanAsUser(request);
        launch.accepted(id);
        return id;
    }

    int readSpiderProgressPercent(String scanId);

    default int readSpiderProgressPercent(String scanId, AcceptanceOrigin origin) {
        if (origin != null) {
            throw new IllegalStateException("Origin-verified spider status is not supported");
        }
        return readSpiderProgressPercent(scanId);
    }

    void stopSpiderScan(String scanId);

    /**
     * Resolve the original endpoint outside the queue lock. The companion's existing crawlStop
     * action covers HTTP Spider, Client Spider and Active Scan. The returned action
     * requests a stop for that exact run. Only a subsequent terminal observation proves it ended.
     */
    default Runnable prepareObservedCrawlStop(String component, String scanId, AcceptanceOrigin origin) {
        throw new UnsupportedOperationException("This engine cannot stop a run by its observation ID");
    }

    default void stopSpiderScan(String scanId, AcceptanceOrigin origin) {
        if (origin != null) {
            throw new IllegalStateException("Origin-verified spider stop is not supported");
        }
        stopSpiderScan(scanId);
    }

    String startClientSpiderScan(ClientSpiderScanRequest request);

    default String startClientSpiderScan(ClientSpiderScanRequest request, NativeScanLaunch launch) {
        launch.beforeDispatch();
        String id = startClientSpiderScan(request);
        launch.accepted(id);
        return id;
    }

    int readClientSpiderProgressPercent(String scanId);

    default int readClientSpiderProgressPercent(String scanId, AcceptanceOrigin origin) {
        if (origin != null) {
            throw new IllegalStateException("Origin-verified Client Spider status is not supported");
        }
        return readClientSpiderProgressPercent(scanId);
    }

    void stopClientSpiderScan(String scanId);

    default void stopClientSpiderScan(String scanId, AcceptanceOrigin origin) {
        if (origin != null) {
            throw new IllegalStateException("Origin-verified Client Spider stop is not supported");
        }
        stopClientSpiderScan(scanId);
    }

    String startActiveScan(ActiveScanRequest request);

    default String startActiveScan(ActiveScanRequest request, NativeScanLaunch launch) {
        launch.beforeDispatch();
        String id = startActiveScan(request);
        launch.accepted(id);
        return id;
    }

    String startActiveScanAsUser(AuthenticatedActiveScanRequest request);

    default String startActiveScanAsUser(AuthenticatedActiveScanRequest request, NativeScanLaunch launch) {
        launch.beforeDispatch();
        String id = startActiveScanAsUser(request);
        launch.accepted(id);
        return id;
    }

    int readActiveScanProgressPercent(String scanId);

    default int readActiveScanProgressPercent(String scanId, AcceptanceOrigin origin) {
        if (origin != null) {
            throw new IllegalStateException("Origin-verified active scan status is not supported");
        }
        return readActiveScanProgressPercent(scanId);
    }

    void stopActiveScan(String scanId);

    default void stopActiveScan(String scanId, AcceptanceOrigin origin) {
        if (origin != null) {
            throw new IllegalStateException("Origin-verified active scan stop is not supported");
        }
        stopActiveScan(scanId);
    }

    List<String> listActiveScanPolicyNames();

    List<PolicyCategorySnapshot> loadActiveScanPolicyCategories(String scanPolicyName);

    List<ScannerRuleSnapshot> loadActiveScanPolicyRules(String scanPolicyName);

    void updateActiveScanRuleState(ActiveScanRuleMutation mutation);

    record SpiderScanRequest(
            String targetUrl,
            int maxDepth,
            int threadCount,
            int maxDurationMinutes,
            int maxChildren
    ) {
        public SpiderScanRequest {
            if (maxDepth < 0 || maxChildren < 0) {
                throw new IllegalArgumentException("Spider depth and child limits must be zero (unlimited) or greater");
            }
        }

        public SpiderScanRequest(String targetUrl, int maxDepth, int threadCount, int maxDurationMinutes) {
            this(targetUrl, maxDepth, threadCount, maxDurationMinutes, DEFAULT_SPIDER_MAX_CHILDREN);
        }
    }

    record AuthenticatedSpiderScanRequest(
            String contextId,
            String userId,
            String targetUrl,
            String maxChildren,
            String recurse,
            String subtreeOnly,
            int threadCount,
            int maxDurationMinutes,
            int maxDepth
    ) {
        public AuthenticatedSpiderScanRequest {
            if (maxDepth < 0) {
                throw new IllegalArgumentException("Spider depth must be zero (unlimited) or greater");
            }
        }

        public AuthenticatedSpiderScanRequest(String contextId, String userId, String targetUrl,
                                              String maxChildren, String recurse, String subtreeOnly,
                                              int threadCount, int maxDurationMinutes) {
            this(contextId, userId, targetUrl, maxChildren, recurse, subtreeOnly,
                    threadCount, maxDurationMinutes, 10);
        }
    }

    record ClientSpiderScanRequest(
            String targetUrl,
            int maxDepth,
            int maxDurationMinutes,
            String contextName,
            String userName
    ) {
        public ClientSpiderScanRequest(String targetUrl, int maxDepth, int maxDurationMinutes) {
            this(targetUrl, maxDepth, maxDurationMinutes, null, null);
        }
    }

    record ActiveScanRequest(
            String targetUrl,
            String recurse,
            String policy,
            int maxDurationMinutes,
            int hostPerScan,
            int threadPerHost
    ) {
    }

    record AuthenticatedActiveScanRequest(
            String contextId,
            String userId,
            String targetUrl,
            String recurse,
            String policy,
            int maxDurationMinutes,
            int hostPerScan,
            int threadPerHost
    ) {
    }

    record ActiveScanRuleMutation(
            String scanPolicyName,
            List<String> ruleIds,
            Boolean enabled,
            String attackStrength,
            String alertThreshold
    ) {
        public ActiveScanRuleMutation {
            ruleIds = ruleIds == null ? List.of() : List.copyOf(ruleIds);
        }
    }

    record PolicyCategorySnapshot(
            String id,
            String name,
            boolean enabled,
            String attackStrength,
            String alertThreshold
    ) {
    }

    record ScannerRuleSnapshot(
            String id,
            String name,
            String policyId,
            boolean enabled,
            String attackStrength,
            String alertThreshold,
            String quality,
            String status,
            List<String> dependencies
    ) {
        public ScannerRuleSnapshot {
            dependencies = dependencies == null ? List.of() : List.copyOf(dependencies);
        }

        public boolean hasOverride() {
            return !enabled
                    || !"DEFAULT".equalsIgnoreCase(attackStrength)
                    || !"DEFAULT".equalsIgnoreCase(alertThreshold);
        }
    }
}
