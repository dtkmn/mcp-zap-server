package mcp.server.zap.core.gateway;

import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;

/** Hooks at the native scan-start boundary, after preparation and before its external effect. */
public interface NativeScanLaunch {
    NativeScanLaunch UNTRACKED = new NativeScanLaunch() { };

    /** Only the queue can supply a destination. This is not a receipt. */
    default EngineReportAccess.ReportContext expectedContext() { return null; }

    default void beforeDispatch() { }

    /** Per-run consent is fixed at dispatch. A later policy change cannot opt an old run in. */
    default boolean preserveReport() { return false; }

    default void accepted(String scanId) { }

    default void accepted(String scanId, AcceptanceOrigin origin) {
        accepted(scanId);
    }
}
