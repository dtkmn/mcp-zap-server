package mcp.server.zap.addon;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Opt-in PostgreSQL configuration for the ZAP companion observation writer (default-disabled).
 * Always targets the fixed {@link #OBSERVATION_TABLE} table aligned with V12 and the MCP reader.
 */
record ObservationPostgresConfig(
        String url,
        String username,
        String password,
        long pollIntervalMs,
        UUID podUid,
        UUID bootId,
        UUID previousBootId
) {
    static final String OBSERVATION_TABLE = "scan_engine_observations";

    static final String ENV_URL = "MCPZAP_OBSERVATION_POSTGRES_URL";
    static final String ENV_USERNAME = "MCPZAP_OBSERVATION_POSTGRES_USERNAME";
    static final String ENV_PASSWORD = "MCPZAP_OBSERVATION_POSTGRES_PASSWORD";
    static final String ENV_POLL_INTERVAL_MS = "MCPZAP_OBSERVATION_POLL_INTERVAL_MS";
    static final String ENV_POD_UID = "MCPZAP_POD_UID";
    static final String ENV_BOOT_ID = "MCPZAP_BOOT_ID";
    static final String ENV_PREVIOUS_BOOT_ID = "MCPZAP_PREVIOUS_BOOT_ID";

    static final long DEFAULT_POLL_INTERVAL_MS = 2000L;
    static final long MIN_POLL_INTERVAL_MS = 500L;
    static final long MAX_POLL_INTERVAL_MS = 15000L;

    private static final Logger LOGGER = Logger.getLogger(ObservationPostgresConfig.class.getName());

    ObservationPostgresConfig(String url, String username, String password, long pollIntervalMs) {
        this(url, username, password, pollIntervalMs, null, null, null);
    }

    ObservationPostgresConfig {
        if (url == null || !url.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("Observation PostgreSQL URL must start with jdbc:postgresql:");
        }
        if (pollIntervalMs < MIN_POLL_INTERVAL_MS || pollIntervalMs > MAX_POLL_INTERVAL_MS) {
            throw new IllegalArgumentException("Poll interval out of bounds");
        }
        username = username == null ? "" : username.trim();
        password = password == null ? "" : password;
        // Never fabricate restart evidence for partial metadata or a companion reload.
        if (podUid == null || bootId == null) {
            podUid = null;
            bootId = null;
            previousBootId = null;
        } else if (bootId.equals(previousBootId)) {
            previousBootId = null;
        }
    }

    static Optional<ObservationPostgresConfig> fromEnvironment() {
        return fromMap(System.getenv());
    }

    static Optional<ObservationPostgresConfig> fromMap(Map<String, String> env) {
        if (env == null) {
            return Optional.empty();
        }
        String rawUrl = trimToEmpty(env.get(ENV_URL));
        if (rawUrl.isEmpty()) {
            return Optional.empty();
        }
        if (!rawUrl.startsWith("jdbc:postgresql:")) {
            LOGGER.log(Level.WARNING, "Ignoring invalid {0}: must start with jdbc:postgresql:; observation writer disabled", ENV_URL);
            return Optional.empty();
        }
        long pollMs = DEFAULT_POLL_INTERVAL_MS;
        String rawPoll = trimToEmpty(env.get(ENV_POLL_INTERVAL_MS));
        if (!rawPoll.isEmpty()) {
            try {
                pollMs = Math.max(MIN_POLL_INTERVAL_MS, Math.min(MAX_POLL_INTERVAL_MS, Long.parseLong(rawPoll)));
            } catch (NumberFormatException ignored) {
                LOGGER.log(Level.WARNING, "Invalid {0}; using default {1} ms", new Object[]{ENV_POLL_INTERVAL_MS, DEFAULT_POLL_INTERVAL_MS});
            }
        }
        String user = trimToEmpty(env.get(ENV_USERNAME));
        String pass = env.getOrDefault(ENV_PASSWORD, "");
        return Optional.of(new ObservationPostgresConfig(rawUrl, user, pass, pollMs,
                identity(env.get(ENV_POD_UID)), identity(env.get(ENV_BOOT_ID)), identity(env.get(ENV_PREVIOUS_BOOT_ID))));
    }

    private static UUID identity(String value) {
        if (value == null || value.length() != 36) return null;
        try {
            UUID id = UUID.fromString(value);
            return id.toString().equals(value) ? id : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
