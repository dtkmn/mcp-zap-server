package mcp.server.zap.core.gateway;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportContext;
import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;
import org.zaproxy.clientapi.core.ApiResponse;
import org.zaproxy.clientapi.core.ApiResponseSet;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.core.ClientApiException;

/**
 * Routes ZAP API calls across one or more configured ZAP instances keyed by each instance's
 * persistent companion {@code instanceId}.
 *
 * <p>Single-ZAP deployments use the primary {@link ClientApi} with zero extra configuration.
 * Multi-ZAP deployments configure {@code zap.server.instances} ({@code ZAP_INSTANCES}) as a
 * comma-separated list of {@code host[:port]} or {@code <canonical-uuid>=host[:port]} entries.
 * New jobs and their preparation stay on the verified primary endpoint. Follow-up operations
 * verify the accepted instance and session.
 */
public final class ZapInstanceRouter {

    record Endpoint(ClientApi client, UUID pinnedInstanceId, String label) {
        Endpoint {
            Objects.requireNonNull(client, "client");
            Objects.requireNonNull(label, "label");
        }
    }

    private final ClientApi primaryClient;
    private final List<Endpoint> endpoints;
    private final Map<UUID, Endpoint> pins;
    private final boolean multiInstance;

    private ZapInstanceRouter(ClientApi primaryClient, List<Endpoint> endpoints, boolean multiInstance) {
        this.primaryClient = Objects.requireNonNull(primaryClient, "primaryClient");
        if (endpoints == null || endpoints.isEmpty()) {
            throw new IllegalArgumentException("At least one ZAP endpoint is required");
        }
        this.endpoints = List.copyOf(endpoints);
        Map<UUID, Endpoint> pinned = new HashMap<>();
        for (Endpoint endpoint : endpoints) {
            UUID id = endpoint.pinnedInstanceId();
            if (id != null && pinned.putIfAbsent(id, endpoint) != null) {
                throw new IllegalArgumentException("Duplicate pinned ZAP instance ID in zap.server.instances: " + id);
            }
        }
        this.pins = Map.copyOf(pinned);
        this.multiInstance = multiInstance;
    }

    /** Single-instance router wrapping one ZAP client (default local/single-ZAP deployment and tests). */
    public static ZapInstanceRouter single(ClientApi primaryClient) {
        return new ZapInstanceRouter(primaryClient, List.of(new Endpoint(primaryClient, null, "primary")), false);
    }

    /** Package-private factory for tests wiring explicit mock or live endpoints. */
    static ZapInstanceRouter ofEndpoints(ClientApi primaryClient, List<Endpoint> endpoints) {
        return new ZapInstanceRouter(primaryClient, endpoints, true);
    }

    /**
     * Build a router from Spring configuration. When {@code configuredInstances} is blank, returns a
     * single-instance router backed by {@code primaryClient}.
     */
    public static ZapInstanceRouter fromConfiguration(
            ClientApi primaryClient,
            String primaryHost,
            int primaryPort,
            String apiKey,
            int connectTimeoutMs,
            int readTimeoutMs,
            String configuredInstances,
            EngineMaintenanceGate maintenanceGate
    ) {
        Objects.requireNonNull(primaryClient, "primaryClient");
        if (configuredInstances == null || configuredInstances.isBlank()) {
            return single(primaryClient);
        }
        String normalizedPrimaryHost = normalizeHost(primaryHost);
        List<Endpoint> parsed = new ArrayList<>();
        Set<String> seenAddresses = new LinkedHashSet<>();
        for (String rawToken : configuredInstances.split(",")) {
            String token = rawToken.trim();
            if (token.isEmpty()) {
                continue;
            }
            UUID pinnedUuid = null;
            String addressPart = token;
            int eq = token.indexOf('=');
            if (eq >= 0) {
                String rawUuid = token.substring(0, eq).trim();
                addressPart = token.substring(eq + 1).trim();
                pinnedUuid = parseStrictCanonicalUuid(rawUuid, token);
            }
            HostPort hostPort = parseHostPort(addressPart, primaryPort, token);
            String addressKey = hostPort.host().toLowerCase(Locale.ROOT) + ":" + hostPort.port();
            if (!seenAddresses.add(addressKey)) {
                throw new IllegalArgumentException("Duplicate ZAP endpoint in zap.server.instances: " + addressKey);
            }
            ClientApi client = hostPort.host().equalsIgnoreCase(normalizedPrimaryHost) && hostPort.port() == primaryPort
                    ? primaryClient
                    : new TimeoutZapClientApi(hostPort.host(), hostPort.port(), apiKey,
                            connectTimeoutMs, readTimeoutMs, maintenanceGate);
            parsed.add(new Endpoint(client, pinnedUuid, addressKey));
        }
        return new ZapInstanceRouter(primaryClient, parsed, true);
    }

    public boolean isMultiInstance() {
        return multiInstance;
    }

    /** Inspect client wiring in configuration tests. Resolve operational calls through a verified route. */
    List<ClientApi> allClients() {
        Set<ClientApi> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<ClientApi> unique = new ArrayList<>();
        if (seen.add(primaryClient)) {
            unique.add(primaryClient);
        }
        for (Endpoint endpoint : endpoints) {
            if (seen.add(endpoint.client())) {
                unique.add(endpoint.client());
            }
        }
        return List.copyOf(unique);
    }

    /** A snapshot for one operation. Only a default single-engine start can lack context. */
    record Route(ClientApi client, ReportContext context) {
        void verifyBeforeDispatch() {
            if (context == null) return;
            try {
                if (context.equals(currentContext(client))) return;
            } catch (ZapApiException invalid) {
                throw ZapApiException.beforeDispatch("Cannot verify ZAP identity during preparation", invalid);
            }
            throw ZapApiException.beforeDispatch("ZAP identity changed during preparation", null);
        }
    }

    Route selectClientForStart(NativeScanLaunch launch) {
        Objects.requireNonNull(launch, "launch");
        if (multiInstance && launch == NativeScanLaunch.UNTRACKED) {
            throw ZapApiException.beforeDispatch("Configured ZAP endpoints require a tracked launch", null);
        }
        Route route = verifiedPrimary();
        ReportContext expected = launch.expectedContext();
        if (expected == null) return route;
        // Even an unconfigured single endpoint can be a different pod's primary.
        if (route.context() == null) {
            route = new Route(primaryClient, currentContext(primaryClient));
            if (route.context() == null) {
                throw ZapApiException.beforeDispatch("Cannot verify the queued ZAP destination", null);
            }
        }
        expected.requireDestination(route.context());
        return route;
    }

    /** Existing authentication and import state belongs to the primary endpoint. */
    Route verifiedPrimary() {
        if (!multiInstance) return new Route(primaryClient, null);
        Endpoint selected = endpoints.stream().filter(endpoint -> endpoint.client() == primaryClient)
                .findFirst().orElseThrow(() -> ZapApiException.beforeDispatch(
                        "The primary ZAP endpoint is absent from the configured instances", null));
        try {
            ReportContext context = currentContext(primaryClient);
            if (context == null || (selected.pinnedInstanceId() != null
                    && !selected.pinnedInstanceId().equals(context.instanceId()))) {
                throw unavailable("The primary endpoint did not present its configured identity");
            }
            return uniqueOwner(context.instanceId(), new Route(primaryClient, context));
        } catch (ZapApiException invalid) {
            throw ZapApiException.beforeDispatch("Cannot verify the primary ZAP endpoint", invalid);
        }
    }

    ClientApi clientForRun(AcceptanceOrigin origin, String scanId) {
        if (origin == null) {
            if (multiInstance) throw unavailable("A verified ZAP instance and session are required");
            return primaryClient;
        }
        Route owner = uniqueOwner(origin.instanceId(), null);
        requireSession(owner.context(), origin, scanId);
        return owner.client();
    }

    /** Do not apply a status returned across a session or endpoint transition. */
    void verifyCurrent(ClientApi client, AcceptanceOrigin origin, String scanId) {
        if (origin != null) requireSession(currentContext(client), origin, scanId);
    }

    private static void requireSession(ReportContext context, AcceptanceOrigin origin, String scanId) {
        if (context == null || !origin.instanceId().equals(context.instanceId())) {
            throw unavailable("The accepting ZAP instance could not be verified");
        }
        if (!origin.sessionId().equals(context.sessionId())) {
            if (scanId == null) throw unavailable("The original ZAP session is no longer available");
            throw ScanTrackingLostException.sessionChanged(scanId);
        }
    }

    /** Receipt reads check the saved member even if this replica has a different primary. */
    ReportContext contextForReceipt(UUID instanceId) {
        return multiInstance ? uniqueOwner(instanceId, null).context() : currentContext(primaryClient);
    }

    ClientApi clientForRetainedReport(UUID instanceId, UUID sessionId) {
        // On the default endpoint V3 itself verifies both identities while producing the artifact.
        if (!multiInstance) return primaryClient;
        if (instanceId == null || sessionId == null) {
            throw unavailable("A verified ZAP instance and session are required for report export");
        }
        Route owner = uniqueOwner(instanceId, null);
        if (!owner.context().sessionId().equals(sessionId)) {
            throw unavailable("The original ZAP session is no longer available for report export");
        }
        return owner.client();
    }

    /**
     * A pin exclusively reserves an identity, even when offline. Only unpinned identities
     * need peer discovery. Ambiguous or malformed discovery responses cannot establish ownership.
     */
    private Route uniqueOwner(UUID instanceId, Route selected) {
        Endpoint pinned = pins.get(instanceId);
        if (pinned != null) {
            if (selected != null && selected.client() != pinned.client()) {
                throw unavailable("The primary claims another endpoint's reserved ZAP identity");
            }
            return selected != null ? selected : checkedOwner(pinned.client(), instanceId);
        }
        Route match = selected;
        ClientApi lastChecked = selected == null ? null : selected.client();
        for (Endpoint endpoint : endpoints) {
            if (endpoint.pinnedInstanceId() != null
                    || (selected != null && selected.client() == endpoint.client())) continue;
            lastChecked = endpoint.client();
            ReportContext context = currentContext(lastChecked);
            if (context == null || !instanceId.equals(context.instanceId())) continue;
            if (match != null) throw unavailable("Multiple ZAP endpoints claim the same instance identity");
            match = new Route(endpoint.client(), context);
        }
        if (match == null) {
            throw unavailable("No verified endpoint for ZAP instance " + instanceId);
        }
        // A slow discovery probe on another endpoint may outlive the owner's session.
        // Finish on the actual owner before preparing a start or using a native number.
        if (lastChecked != match.client()) {
            if (selected == null) return checkedOwner(match.client(), instanceId);
            selected.verifyBeforeDispatch();
        }
        return match;
    }

    private static Route checkedOwner(ClientApi client, UUID instanceId) {
        ReportContext context = currentContext(client);
        if (context == null || !instanceId.equals(context.instanceId())) {
            throw unavailable("No verified endpoint for ZAP instance " + instanceId);
        }
        return new Route(client, context);
    }

    private static ZapApiException unavailable(String message) {
        return new ZapApiException(message, new IllegalStateException(message));
    }

    private static ReportContext currentContext(ClientApi client) {
        try {
            return readContext(client);
        } catch (ClientApiException failure) {
            // An offline peer is not evidence that the original job stopped or changed session.
            return null;
        } catch (EngineBusyException busy) {
            // The maintenance gate refused the probe before dispatch. Let the queue defer
            // this attempt without consuming a retry, even after persisting launch intent.
            throw busy;
        } catch (RuntimeException invalid) {
            throw new ZapApiException("Invalid response from the ZAP identity endpoint", invalid);
        }
    }

    static ReportContext readContext(ClientApi client) throws ClientApiException {
        ApiResponse response = client.callApi("POST", "mcpzap", "action", "reportContext", Map.of());
        if (!(response instanceof ApiResponseSet set) || !"reportContext".equals(set.getName())) {
            throw new IllegalStateException("Invalid response from the report companion");
        }
        UUID instance = parseOptionalCanonicalUuid(set.getStringValue("instanceId"));
        UUID session = parseOptionalCanonicalUuid(set.getStringValue("sessionId"));
        if (instance == null || session == null) {
            throw new IllegalStateException("Incomplete or invalid response from the report companion");
        }
        return new ReportContext(instance, session);
    }

    private record HostPort(String host, int port) {}

    private static HostPort parseHostPort(String raw, int defaultPort, String fullToken) {
        if (raw.isEmpty() || raw.contains("://") || raw.contains("/") || raw.contains("@")
                || raw.contains("?") || raw.contains("#") || raw.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("Invalid ZAP endpoint in zap.server.instances: " + fullToken);
        }
        String host;
        int port = defaultPort;
        if (raw.startsWith("[")) {
            int close = raw.indexOf(']');
            if (close <= 1) {
                throw new IllegalArgumentException("Invalid IPv6 ZAP endpoint in zap.server.instances: " + fullToken);
            }
            host = raw.substring(1, close);
            String remainder = raw.substring(close + 1);
            if (!remainder.isEmpty()) {
                if (!remainder.startsWith(":")) {
                    throw new IllegalArgumentException("Invalid IPv6 ZAP endpoint port in zap.server.instances: " + fullToken);
                }
                port = parsePort(remainder.substring(1), fullToken);
            }
        } else {
            int colon = raw.indexOf(':');
            if (colon >= 0) {
                if (raw.indexOf(':', colon + 1) >= 0) {
                    throw new IllegalArgumentException("Wrap IPv6 hosts in brackets in zap.server.instances: " + fullToken);
                }
                host = raw.substring(0, colon);
                port = parsePort(raw.substring(colon + 1), fullToken);
            } else {
                host = raw;
            }
        }
        if (host.isBlank()) {
            throw new IllegalArgumentException("Missing ZAP host in zap.server.instances: " + fullToken);
        }
        return new HostPort(host, port);
    }

    private static int parsePort(String rawPort, String fullToken) {
        try {
            int port = Integer.parseInt(rawPort);
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("ZAP endpoint port out of range in zap.server.instances: " + fullToken);
            }
            return port;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Invalid ZAP endpoint port in zap.server.instances: " + fullToken, invalid);
        }
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String trimmed = host.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length() > 2) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static UUID parseStrictCanonicalUuid(String raw, String fullToken) {
        UUID parsed = parseOptionalCanonicalUuid(raw);
        if (parsed == null) {
            throw new IllegalArgumentException("Invalid canonical ZAP instance UUID in zap.server.instances: " + fullToken);
        }
        return parsed;
    }

    private static UUID parseOptionalCanonicalUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            UUID parsed = UUID.fromString(raw);
            return parsed.toString().equals(raw) ? parsed : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
