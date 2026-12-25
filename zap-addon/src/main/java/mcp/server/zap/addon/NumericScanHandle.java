package mcp.server.zap.addon;

/**
 * Identity-bound handle to an accepted HTTP Spider, Client Spider, or Active Scan native scan object.
 * Re-verifies exact object identity and active controller provenance before every sample so
 * scan removal, controller reload, or numeric ID reuse never surfaces recycled-ID progress.
 */
interface NumericScanHandle {

    record Snapshot(boolean valid, boolean stopped, int progressPercent, boolean confirmedCompleted) {
        static Snapshot invalid() {
            return new Snapshot(false, false, 0, false);
        }

        static Snapshot active(boolean stopped, int progressPercent) {
            return new Snapshot(true, stopped, progressPercent, false);
        }

        static Snapshot active(boolean stopped, int progressPercent, boolean confirmedCompleted) {
            return new Snapshot(true, stopped, progressPercent, stopped && confirmedCompleted);
        }
    }

    interface Binder {
        /** Capture the exact live native scan object for the accepted scanId, or return null to fail closed. */
        NumericScanHandle bind(String component, String nativeScanId);
    }

    /** Re-verify object/controller identity and read current native state; returns invalid() if replaced or missing. */
    Snapshot poll();
}
