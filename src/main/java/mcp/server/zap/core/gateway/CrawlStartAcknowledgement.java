package mcp.server.zap.core.gateway;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;
import org.zaproxy.clientapi.core.ApiResponse;
import org.zaproxy.clientapi.core.ApiResponseElement;
import org.zaproxy.clientapi.core.ApiResponseSet;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.core.ClientApiException;

/** Receives identity from the same add-on response that acknowledged a requested scan or crawl. */
@Slf4j
record CrawlStartAcknowledgement(ApiResponse response, AcceptanceOrigin origin) {
    @FunctionalInterface
    interface LegacyStart {
        ApiResponse start() throws ClientApiException;
    }

    static CrawlStartAcknowledgement start(ClientApi zap, String component, String action,
                                           Map<String, String> parameters, NativeScanLaunch launch,
                                           LegacyStart legacy) throws ClientApiException {
        launch.beforeDispatch();
        if (launch == NativeScanLaunch.UNTRACKED) {
            return new CrawlStartAcknowledgement(legacy.start(), null);
        }
        String companionAction = "ascan".equals(component) ? "scanStart" : "crawlStart";
        Map<String, String> request = new LinkedHashMap<>();
        request.put("component", component);
        request.put("action", action);
        parameters.forEach((key, value) -> {
            if (value != null) request.put(key, value);
        });
        ApiResponse response;
        try {
            response = zap.callApi("POST", "mcpzap", "action", companionAction, request);
        } catch (ClientApiException unsupported) {
            // Only an absent outer action proves that no scan was dispatched by the companion.
            if (!"bad_action".equals(unsupported.getCode()) && !"no_implementor".equals(unsupported.getCode())) {
                throw unsupported;
            }
            return new CrawlStartAcknowledgement(legacy.start(), null);
        }
        return parse(component, companionAction, response);
    }

    private static CrawlStartAcknowledgement parse(String component, String expectedAction, ApiResponse response) {
        if (!(response instanceof ApiResponseSet set) || !expectedAction.equals(set.getName())) {
            throw new IllegalStateException("Scan acceptance response is missing or malformed");
        }
        UUID instance = canonicalUuid(set.getStringValue("instanceId"));
        UUID session = canonicalUuid(set.getStringValue("sessionId"));
        UUID observationRunId = optionalCanonicalUuid(set.getStringValue("observationRunId"));
        String value = set.getStringValue("result");
        String nativeId = set.getStringValue("scanId");
        if ("ajaxSpider".equals(component)) {
            if (!"OK".equalsIgnoreCase(value) || nativeId != null) {
                throw new IllegalStateException("AJAX acknowledgement must contain OK without a native scan ID");
            }
        } else if (value == null || !value.equals(nativeId) || !nativeId.matches("0|[1-9][0-9]{0,9}")
                || Long.parseLong(nativeId) > Integer.MAX_VALUE) {
            throw new IllegalStateException("Crawl acknowledgement has no matching native scan ID");
        }
        return new CrawlStartAcknowledgement(new ApiResponseElement("result", value),
                new AcceptanceOrigin(instance, session, observationRunId));
    }

    private static UUID optionalCanonicalUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return canonicalUuid(value);
        } catch (IllegalStateException malformed) {
            log.warn("Ignoring malformed observationRunId in crawlStart acknowledgement");
            return null;
        }
    }

    private static UUID canonicalUuid(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (!id.toString().equals(value)) throw new IllegalArgumentException();
            return id;
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new IllegalStateException("Crawl acknowledgement contains an invalid origin identity", invalid);
        }
    }

    void accepted(NativeScanLaunch launch, String scanId) {
        if (origin == null) launch.accepted(scanId);
        else launch.accepted(scanId, origin);
    }
}
