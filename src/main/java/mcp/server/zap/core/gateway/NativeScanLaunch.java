package mcp.server.zap.core.gateway;

import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;

/** Hooks at the native scan-start boundary, after preparation and before its external effect. */
public interface NativeScanLaunch {
    NativeScanLaunch UNTRACKED = new NativeScanLaunch() { };

    default void beforeDispatch() { }

    default void accepted(String scanId) { }

    default void accepted(String scanId, AcceptanceOrigin origin) {
        accepted(scanId);
    }
}
