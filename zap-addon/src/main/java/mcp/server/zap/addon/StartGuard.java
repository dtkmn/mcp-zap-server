package mcp.server.zap.addon;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** A legacy caller may omit both fields. A guarded request must match before any handoff. */
final class StartGuard {
    static final String PARAM_INSTANCE_ID = "instanceId";
    static final String PARAM_SESSION_ID = "sessionId";
    static final String PARAM_PRESERVE_REPORT = "preserveReport";

    private StartGuard() {}

    static Set<?> forwardedKeys(Map<?, ?> params, String instanceId, String sessionId) {
        boolean guarded = params.containsKey(PARAM_INSTANCE_ID) || params.containsKey(PARAM_SESSION_ID);
        if (guarded && (instanceId == null || !instanceId.equals(params.get(PARAM_INSTANCE_ID))
                || sessionId == null || !sessionId.equals(params.get(PARAM_SESSION_ID)))) {
            throw new IllegalArgumentException("Managed start identity mismatch");
        }
        // Always consume companion controls locally, even if a native handler declares those names.
        Set<?> keys = new HashSet<>(params.keySet());
        keys.remove(PARAM_INSTANCE_ID);
        keys.remove(PARAM_SESSION_ID);
        keys.remove(PARAM_PRESERVE_REPORT);
        return keys;
    }

    static boolean preserveReport(Map<?, ?> params, boolean scanStart, String component) {
        return scanStart && "ascan".equals(component) && "true".equals(params.get(PARAM_PRESERVE_REPORT));
    }
}
