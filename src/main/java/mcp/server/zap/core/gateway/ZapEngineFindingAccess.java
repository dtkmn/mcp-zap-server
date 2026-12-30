package mcp.server.zap.core.gateway;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.exception.ZapApiException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.zaproxy.clientapi.core.Alert;
import org.zaproxy.clientapi.core.ApiResponse;
import org.zaproxy.clientapi.core.ApiResponseList;
import org.zaproxy.clientapi.core.ApiResponseSet;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.core.ClientApiException;

/**
 * ZAP-backed implementation of the gateway findings access boundary.
 */
@Slf4j
@Component
public class ZapEngineFindingAccess implements EngineFindingAccess {

    private final ZapInstanceRouter router;

    @Autowired
    public ZapEngineFindingAccess(ZapInstanceRouter router) {
        this.router = router;
    }

    public ZapEngineFindingAccess(ClientApi zap) {
        this(ZapInstanceRouter.single(zap));
    }

    @Override
    public List<AlertSnapshot> loadAlerts(String baseUrl) {
        ClientApi zap = router.verifiedPrimary().client();
        try {
            ApiResponse response = zap.alert.alerts(trimToNull(baseUrl), "0", "-1", null, null, null);
            if (!(response instanceof ApiResponseList list)) {
                throw new IllegalStateException("Unexpected response from alert.alerts(): " + response);
            }
            List<AlertSnapshot> alerts = new ArrayList<>();
            for (ApiResponse item : list.getItems()) {
                if (item instanceof ApiResponseSet set) {
                    alerts.add(toSnapshot(set));
                }
            }
            return List.copyOf(alerts);
        } catch (ClientApiException e) {
            log.error("Error retrieving alerts for base URL {}: {}", baseUrl, e.getMessage(), e);
            throw new ZapApiException("Error retrieving detailed alerts", e);
        }
    }

    private AlertSnapshot toSnapshot(ApiResponseSet response) {
        // The Java client Alert wrapper does not expose nodeName, method or tags.
        String nodeName = response.getStringValue("nodeName");
        String method = response.getStringValue("method");
        Map<String, String> tags = readTags(response.getValue("tags"));
        Alert alert = new Alert(response);
        return new AlertSnapshot(
                stringValue(alert.getId()),
                stringValue(alert.getPluginId()),
                stringValue(alert.getName()),
                stringValue(alert.getDescription()),
                stringValue(alert.getRisk()),
                stringValue(alert.getConfidence()),
                stringValue(alert.getUrl()),
                stringValue(alert.getParam()),
                stringValue(alert.getAttack()),
                stringValue(alert.getEvidence()),
                stringValue(alert.getReference()),
                stringValue(alert.getSolution()),
                stringValue(alert.getMessageId()),
                stringValue(alert.getCweId()),
                stringValue(alert.getWascId()),
                nodeName,
                method,
                tags
        );
    }

    private Map<String, String> readTags(ApiResponse response) {
        if (response == null) {
            return Map.of();
        }
        if (!(response instanceof ApiResponseList list)) {
            throw new IllegalStateException("Unexpected alert tags response: expected a list");
        }
        Map<String, String> tags = new LinkedHashMap<>();
        for (ApiResponse item : list.getItems()) {
            if (!(item instanceof ApiResponseSet tag)
                    || tag.getStringValue("key") == null || tag.getStringValue("value") == null) {
                throw new IllegalStateException("Unexpected alert tag response: expected key and value");
            }
            tags.put(tag.getStringValue("key"), tag.getStringValue("value"));
        }
        return tags;
    }

    private String trimToNull(String value) {
        return hasText(value) ? value.trim() : null;
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private String stringValue(Object value) {
        return value == null ? null : value.toString();
    }
}
