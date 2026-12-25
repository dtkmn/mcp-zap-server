package mcp.server.zap.core.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import mcp.server.zap.core.history.ExternalObservationStore;
import mcp.server.zap.core.service.authz.ToolAuthorizationService;
import mcp.server.zap.core.service.authz.ToolScopeRegistry;
import mcp.server.zap.core.service.protection.RequestIdentityHolder;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.core.env.Environment;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

@Service
public class RecordedRunMcpToolsService {
    private final ExternalObservationStore store;
    private final boolean authenticatedMode;
    private final ToolAuthorizationService authorization;

    public RecordedRunMcpToolsService(Environment environment, ToolAuthorizationService authorization) {
        this.authorization = authorization;
        boolean securityEnabled = environment.getProperty("mcp.server.security.enabled", Boolean.class, true);
        String mode = environment.getProperty("mcp.server.security.mode", "api-key");
        this.authenticatedMode = securityEnabled && ("api-key".equalsIgnoreCase(mode) || "jwt".equalsIgnoreCase(mode));
        String directory = environment.getProperty("zap.observations.directory", "");
        this.store = directory.isBlank() ? null : openStore(Path.of(directory), environment);
    }

    private static ExternalObservationStore openStore(Path root, Environment environment) {
        if (!root.isAbsolute() || !root.normalize().equals(root) || Files.isSymbolicLink(root)) {
            throw new IllegalArgumentException("Recorded runs require a dedicated absolute directory");
        }
        List<String> reserved = List.of(
                environment.getProperty("zap.report.directory", "/zap/wrk"),
                environment.getProperty("zap.automation.local-directory", "/zap/wrk/automation"),
                environment.getProperty("zap.openapi.content-import.local-directory", ""),
                environment.getProperty("mcp.data.directory", ""));
        try {
            Path archive = root.toFile().getCanonicalFile().toPath();
            for (String configured : reserved) {
                if (!configured.isBlank()) {
                    Path other = Path.of(configured).toFile().getCanonicalFile().toPath();
                    if (archive.startsWith(other) || other.startsWith(archive)) {
                        throw new IllegalArgumentException("Recorded runs must be separate from report, automation, import and data directories");
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot verify the recorded-run directory", e);
        }
        return new ExternalObservationStore(root);
    }

    public boolean isEnabled() {
        return store != null && authenticatedMode && authorization.isEnforced();
    }

    @Tool(name = ToolScopeRegistry.RECORDED_STATUS, description = "Read the last status published for your "
            + "external run, including the source instance, source session and observation time. "
            + "This is a recorded observation. The tool does not query ZAP.")
    public String status(@ToolParam(description = "Run UUID returned by the observation publisher") String runId) {
        String owner = requireCaller(ToolScopeRegistry.RECORDED_STATUS);
        return store.status(runId, owner, RequestIdentityHolder.currentWorkspaceId());
    }

    @Tool(name = ToolScopeRegistry.RECORDED_REPORT, description = "Read a byte range of the saved report attached "
            + "to your recorded run. Decode contentBase64 and repeat with nextOffset until endOfFile is true.")
    public String report(@ToolParam(description = "Run UUID returned by the observation publisher") String runId,
                         @ToolParam(required = false, description = "Starting byte offset, default 0") Integer offset,
                         @ToolParam(required = false, description = "Maximum bytes, default 4096, up to 16384") Integer limit) {
        String owner = requireCaller(ToolScopeRegistry.RECORDED_REPORT);
        return store.report(runId, owner, RequestIdentityHolder.currentWorkspaceId(), offset, limit);
    }

    private String requireCaller(String toolName) {
        Authentication caller = SecurityContextHolder.getContext().getAuthentication();
        String owner = RequestIdentityHolder.currentClientId();
        if (!isEnabled() || caller == null || !caller.isAuthenticated() || owner == null
                || !owner.equals(caller.getName()) || RequestIdentityHolder.currentWorkspaceId() == null
                || !authorization.callerHasScopes(caller, toolName)) {
            throw new AccessDeniedException("Reading a recorded run requires an authenticated client and the tool's read scope.");
        }
        return owner;
    }
}
