package mcp.server.zap.core.gateway;

import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.zaproxy.clientapi.core.ApiResponse;
import org.zaproxy.clientapi.core.ApiResponseElement;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.core.ClientApiException;

/**
 * ZAP-backed implementation of the browser spider execution boundary.
 */
@Slf4j
@Component
public class ZapEngineAjaxSpiderExecution implements EngineAjaxSpiderExecution {
    private static final String ZAP_QUEUE_SCAN_ID_PREFIX = "ajax-spider:";
    private static final int AJAX_BROWSER_COUNT = 1;

    private final ZapInstanceRouter router;

    @Autowired
    public ZapEngineAjaxSpiderExecution(ZapInstanceRouter router) {
        this.router = router;
    }

    public ZapEngineAjaxSpiderExecution(ClientApi zap) {
        this(ZapInstanceRouter.single(zap));
    }

    @Override
    public String startAjaxSpider(AjaxSpiderScanRequest request) {
        return startAjaxSpider(request, NativeScanLaunch.UNTRACKED);
    }

    @Override
    public String startAjaxSpider(AjaxSpiderScanRequest request, NativeScanLaunch launch) {
        var route = router.selectClientForStart(launch);
        ClientApi targetZap = route.client();
        try {
            assertAjaxSpiderAvailable(targetZap);
            assertAjaxSpiderIdle(targetZap);
            configureAjaxSpiderBrowsers(targetZap);
            configureAjaxSpiderDuration(targetZap, request.maxDurationMinutes());
            accessTarget(targetZap, request.targetUrl());
            CrawlStartAcknowledgement acknowledgement = CrawlStartAcknowledgement.start(route, "ajaxSpider", "scan",
                    Map.of("url", request.targetUrl(), "inScope", "false", "contextName", "", "subtreeOnly", ""), launch,
                    () -> targetZap.ajaxSpider.scan(request.targetUrl(), "false", "", ""));
            if (!"OK".equalsIgnoreCase(responseValue(acknowledgement.response(), "ajaxSpider.scan()"))) {
                throw new IllegalStateException("AJAX Spider did not return a supported positive launch acknowledgement");
            }
            log.info("AJAX Spider scan started for URL: {}", request.targetUrl());
            String id = ZAP_QUEUE_SCAN_ID_PREFIX + System.currentTimeMillis();
            acknowledgement.accepted(launch, id);
            return id;
        } catch (ClientApiException e) {
            if ("scan_in_progress".equals(e.getCode())) {
                throw new EngineBusyException("ZAP is busy with another AJAX Spider scan", e);
            }
            log.error("Error launching AJAX Spider for URL {}: {}", request.targetUrl(), e.getMessage(), e);
            throw new ZapApiException("Error launching AJAX Spider for URL " + request.targetUrl() + ": " + e.getMessage(), e);
        }
    }

    @Override
    public AjaxSpiderStatus readAjaxSpiderStatus() {
        return readAjaxSpiderStatus(null);
    }

    @Override
    public AjaxSpiderStatus readAjaxSpiderStatus(AcceptanceOrigin origin) {
        ClientApi targetZap = router.clientForRun(origin, null);
        try {
            ApiResponse statusResponse = targetZap.ajaxSpider.status();
            String status = responseValue(statusResponse, "ajaxSpider.status()");
            if (!"running".equalsIgnoreCase(status) && !"stopped".equalsIgnoreCase(status)) {
                throw new IllegalStateException("AJAX Spider status is unknown; stopped execution is not established");
            }
            ApiResponse messagesResponse = targetZap.ajaxSpider.numberOfResults();
            String messagesCount = responseValue(messagesResponse, "ajaxSpider.numberOfResults()");
            boolean running = "running".equalsIgnoreCase(status);
            router.verifyCurrent(targetZap, origin, null);
            return new AjaxSpiderStatus(status, messagesCount, running);
        } catch (ClientApiException e) {
            log.error("Error retrieving AJAX Spider status: {}", e.getMessage(), e);
            throw new ZapApiException("Error retrieving AJAX Spider status", e);
        }
    }

    @Override
    public void stopAjaxSpider() {
        stopAjaxSpider(null);
    }

    @Override
    public void stopAjaxSpider(AcceptanceOrigin origin) {
        ClientApi targetZap = router.clientForRun(origin, null);
        try {
            targetZap.ajaxSpider.stop();
            router.verifyCurrent(targetZap, origin, null);
            log.info("AJAX Spider scan stopped");
        } catch (ClientApiException e) {
            log.error("Error stopping AJAX Spider: {}", e.getMessage(), e);
            throw new ZapApiException("Error stopping AJAX Spider", e);
        }
    }

    private void assertAjaxSpiderAvailable(ClientApi targetZap) {
        try {
            ApiResponse optionMaxDurationResponse = targetZap.ajaxSpider.optionMaxDuration();
            log.debug("AJAX Spider addon is available. Current max duration: {}",
                    responseValue(optionMaxDurationResponse, "ajaxSpider.optionMaxDuration()"));
        } catch (ClientApiException e) {
            log.error("AJAX Spider addon is not available in this ZAP installation: {}", e.getMessage());
            throw new ZapApiException(
                    "AJAX Spider is unavailable. Use a ZAP distribution that includes the AJAX Spider (spiderAjax) add-on.", e);
        }
    }

    private void assertAjaxSpiderIdle(ClientApi targetZap) {
        try {
            String status = responseValue(targetZap.ajaxSpider.status(), "ajaxSpider.status()");
            if ("running".equalsIgnoreCase(status)) {
                throw new EngineBusyException("ZAP is busy with another AJAX Spider scan", null);
            }
            if (!"stopped".equalsIgnoreCase(status)) {
                throw new IllegalStateException("AJAX Spider status is unknown; idle execution is not established");
            }
        } catch (ClientApiException e) {
            throw new ZapApiException("Could not verify AJAX Spider is idle before configuring its duration", e);
        }
    }

    private void configureAjaxSpiderBrowsers(ClientApi targetZap) {
        try {
            // Do not let a CPU-derived ZAP default multiply browser startup work per crawl.
            ApiResponse response = targetZap.ajaxSpider.setOptionNumberOfBrowsers(AJAX_BROWSER_COUNT);
            if (!"OK".equalsIgnoreCase(responseValue(response, "ajaxSpider.setOptionNumberOfBrowsers()"))) {
                throw new IllegalStateException("AJAX Spider did not acknowledge its browser count setting");
            }
            log.info("AJAX Spider browser count configured: {}", AJAX_BROWSER_COUNT);
        } catch (ClientApiException e) {
            throw new ZapApiException("Could not configure AJAX Spider browser count", e);
        }
    }

    private void configureAjaxSpiderDuration(ClientApi targetZap, int maxDurationMinutes) {
        try {
            ApiResponse response = targetZap.ajaxSpider.setOptionMaxDuration(maxDurationMinutes);
            if (!"OK".equalsIgnoreCase(responseValue(response, "ajaxSpider.setOptionMaxDuration()"))) {
                throw new IllegalStateException("AJAX Spider did not acknowledge its maximum duration setting");
            }
            log.info("AJAX Spider maximum duration configured: {} minutes (0 means unlimited)", maxDurationMinutes);
        } catch (ClientApiException e) {
            throw new ZapApiException("Could not configure AJAX Spider maximum duration", e);
        }
    }

    private void accessTarget(ClientApi targetZap, String targetUrl) {
        try {
            log.debug("Accessing URL to add to sites tree: {}", targetUrl);
            targetZap.core.accessUrl(targetUrl, "true");
            Thread.sleep(1000);
            log.info("URL added to ZAP sites tree: {}", targetUrl);
        } catch (ClientApiException e) {
            log.warn("Could not access URL (will still attempt scan): {}", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Thread interrupted while waiting for URL to be added");
        }
    }

    private String responseValue(ApiResponse response, String operationName) {
        if (!(response instanceof ApiResponseElement element)) {
            throw new IllegalStateException("Unexpected response from " + operationName + ": " + response);
        }
        return element.getValue();
    }
}
