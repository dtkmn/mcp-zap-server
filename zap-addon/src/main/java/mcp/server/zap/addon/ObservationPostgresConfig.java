package mcp.server.zap.addon;

import java.util.Map;
import java.util.Optional;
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
        long pollIntervalMs
) {
    static final String OBSERVATION_TABLE = "scan_engine_observations";

    static final String ENV_URL = "MCPZAP_OBSERVATION_POSTGRES_URL";
    static final String ENV_USERNAME = "MCPZAP_OBSERVATION_POSTGRES_USERNAME";
    static final String ENV_PASSWORD = "MCPZAP_OBSERVATION_POSTGRES_PASSWORD";
    static final String ENV_POLL_INTERVAL_MS = "MCPZAP_OBSERVATION_POLL_INTERVAL_MS";

    static final long DEFAULT_POLL_INTERVAL_MS = 2000L;
    static final long MIN_POLL_INTERVAL_MS = 500L;
    static final long MAX_POLL_INTERVAL_MS = 15000L;

    private static final Logger LOGGER = Logger.getLogger(ObservationPostgresConfig.class.getName());

    ObservationPostgresConfig {
        if (url == null || !url.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("Observation PostgreSQL URL must start with jdbc:postgresql:");
        }
        if (pollIntervalMs < MIN_POLL_INTERVAL_MS || pollIntervalMs > MAX_POLL_INTERVAL_MS) {
            throw new IllegalArgumentException("Poll interval out of bounds");
        }
        username = username == null ? "" : username.trim();
        password = password == null ? "" : password;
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
        return Optional.of(new ObservationPostgresConfig(rawUrl, user, pass, pollMs));
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
