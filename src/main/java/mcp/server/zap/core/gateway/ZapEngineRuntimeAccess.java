package mcp.server.zap.core.gateway;

import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.exception.ZapApiException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.zaproxy.clientapi.core.ApiResponse;
import org.zaproxy.clientapi.core.ApiResponseElement;
import org.zaproxy.clientapi.core.ApiResponseList;
import org.zaproxy.clientapi.core.ApiResponseSet;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.core.ClientApiException;

/**
 * ZAP-backed implementation of runtime health and startup configuration.
 */
@Slf4j
@Component
public class ZapEngineRuntimeAccess implements EngineRuntimeAccess {

    private final ZapInstanceRouter router;

    @Autowired
    public ZapEngineRuntimeAccess(ZapInstanceRouter router) {
        this.router = router;
    }

    public ZapEngineRuntimeAccess(ClientApi zap) {
        this(ZapInstanceRouter.single(zap));
    }

    @Override
    public String readVersion() {
        var primary = router.verifiedPrimary();
        try {
            ApiResponseElement versionResponse = (ApiResponseElement) primary.client().core.version();
            return versionResponse.getValue();
        } catch (ClientApiException e) {
            throw new ZapApiException("ZAP connectivity check failed", e);
        }
    }

    @Override
    public ScannerInventory readScannerInventory() {
        var primary = router.verifiedPrimary();
        ClientApi zap = primary.client();
        String version = null;
        try {
            version = elementValue(zap.core.version());
        } catch (ClientApiException | RuntimeException _) {
            // Inventory is optional evidence; never expose the API failure or its request details.
        }

        primary.verifyBeforeDispatch();
        try {
            if (!(zap.autoupdate.installedAddons() instanceof ApiResponseList response)) {
                return new ScannerInventory(version, List.of(), false);
            }
            List<AddOn> addOns = new ArrayList<>();
            for (ApiResponse item : response.getItems()) {
                if (addOns.size() >= ScannerInventory.MAX_ADD_ONS) {
                    return new ScannerInventory(version, addOns, false);
                }
                if (item instanceof ApiResponseSet addOn) {
                    addOns.add(new AddOn(elementValue(addOn.getValue("id")),
                            elementValue(addOn.getValue("version")), elementValue(addOn.getValue("status"))));
                } else {
                    addOns.add(null);
                }
            }
            return new ScannerInventory(version, addOns, true);
        } catch (ClientApiException | RuntimeException _) {
            return new ScannerInventory(version, List.of(), false);
        }
    }

    private String elementValue(ApiResponse response) {
        if (response instanceof ApiResponseElement element && element.getValue() != null) {
            return element.getValue().trim();
        }
        return null;
    }

    @Override
    public void applyNetworkDefaults(NetworkDefaults defaults) {
        var primary = router.verifiedPrimary();
        ClientApi targetZap = primary.client();
        try {
            if (!defaults.userAgent().equals(valueOf(targetZap.network.getDefaultUserAgent()))) {
                primary.verifyBeforeDispatch();
                targetZap.network.setDefaultUserAgent(defaults.userAgent());
                log.info("Configured ZAP default user agent");
            }
            String connectionTimeout = String.valueOf(defaults.connectionTimeoutInSecs());
            if (!connectionTimeout.equals(valueOf(targetZap.network.getConnectionTimeout()))) {
                primary.verifyBeforeDispatch();
                targetZap.network.setConnectionTimeout(connectionTimeout);
                log.info("Configured ZAP target connection timeout to {} seconds", defaults.connectionTimeoutInSecs());
            }
        } catch (ClientApiException e) {
            throw new ZapApiException("ZAP required network configuration failed", e);
        }
        setDnsTtlSuccessfulQueries(primary, defaults.dnsTtlSuccessfulQueries());
    }

    private String valueOf(ApiResponse response) throws ClientApiException {
        if (response instanceof ApiResponseElement element && element.getValue() != null) {
            return element.getValue();
        }
        throw new ClientApiException("ZAP network setting did not return a value");
    }

    private void setDnsTtlSuccessfulQueries(ZapInstanceRouter.Route primary, int dnsTtlSuccessfulQueries) {
        ClientApi targetZap = primary.client();
        try {
            String dnsTtl = String.valueOf(dnsTtlSuccessfulQueries);
            if (!dnsTtl.equals(valueOf(targetZap.network.getDnsTtlSuccessfulQueries()))) {
                primary.verifyBeforeDispatch();
                targetZap.network.setDnsTtlSuccessfulQueries(dnsTtl);
                log.info("Configured ZAP DNS TTL for successful queries to {} seconds", dnsTtlSuccessfulQueries);
            }
        } catch (ClientApiException e) {
            if ("bad_view".equals(e.getCode()) || "bad_action".equals(e.getCode())) {
                log.debug("ZAP does not support the optional DNS TTL setting");
                return;
            }
            throw new ZapApiException("ZAP DNS network configuration failed", e);
        }
    }
}
