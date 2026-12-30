package mcp.server.zap.core.gateway;

import static mcp.server.zap.core.configuration.ScanLimitProperties.DEFAULT_MAX_SPIDER_SCAN_DURATION_IN_MINS;

import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;

/**
 * Gateway-facing execution contract for browser-backed crawling.
 */
public interface EngineAjaxSpiderExecution {

    String startAjaxSpider(AjaxSpiderScanRequest request);

    default String startAjaxSpider(AjaxSpiderScanRequest request, NativeScanLaunch launch) {
        launch.beforeDispatch();
        String id = startAjaxSpider(request);
        launch.accepted(id);
        return id;
    }

    AjaxSpiderStatus readAjaxSpiderStatus();

    default AjaxSpiderStatus readAjaxSpiderStatus(AcceptanceOrigin origin) {
        if (origin != null) {
            throw new IllegalStateException("Origin-verified AJAX Spider status is not supported");
        }
        return readAjaxSpiderStatus();
    }

    void stopAjaxSpider();

    default void stopAjaxSpider(AcceptanceOrigin origin) {
        if (origin != null) {
            throw new IllegalStateException("Origin-verified AJAX Spider stop is not supported");
        }
        stopAjaxSpider();
    }

    record AjaxSpiderScanRequest(String targetUrl, int maxDurationMinutes) {
        public AjaxSpiderScanRequest {
            if (maxDurationMinutes < 0) {
                throw new IllegalArgumentException("maxSpiderScanDurationInMins must be zero (unlimited) or greater");
            }
        }

        public AjaxSpiderScanRequest(String targetUrl) {
            this(targetUrl, DEFAULT_MAX_SPIDER_SCAN_DURATION_IN_MINS);
        }
    }

    record AjaxSpiderStatus(String status, String discoveredCount, boolean running) {
    }
}
