package mcp.server.zap.core.gateway;

import mcp.server.zap.core.exception.ZapApiException;
import org.zaproxy.clientapi.core.ClientApiException;

/** The original scan handle is no longer valid. This does not establish a terminal outcome. */
public final class ScanTrackingLostException extends ZapApiException {
    private final String scanId;

    public ScanTrackingLostException(String scanId, ClientApiException cause) {
        super("ZAP no longer recognizes scan ID " + scanId, cause);
        this.scanId = scanId;
    }

    static ScanTrackingLostException sessionChanged(String scanId) {
        return new ScanTrackingLostException(scanId);
    }

    private ScanTrackingLostException(String scanId) {
        super("The accepting ZAP instance has changed sessions. The original run's outcome is unverified.",
                new IllegalStateException("ZAP session identity changed"));
        this.scanId = scanId;
    }

    public String scanId() {
        return scanId;
    }
}
