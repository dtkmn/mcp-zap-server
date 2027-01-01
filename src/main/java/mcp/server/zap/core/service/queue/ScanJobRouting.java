package mcp.server.zap.core.service.queue;

import java.util.Map;
import java.util.UUID;
import mcp.server.zap.core.exception.QueueRoutingException;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportContext;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJob.RoutingIntent;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.auth.bootstrap.AuthSessionService;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import org.springframework.stereotype.Component;

/** The submitting pod fixes the permitted destination. A worker cannot substitute its own primary. */
@Component
public final class ScanJobRouting {
    private final EngineReportAccess identity;
    private final AuthSessionService auth;
    private final ClientWorkspaceResolver clients;
    private final ObservationWriterGuard writer;

    public ScanJobRouting(EngineReportAccess identity, AuthSessionService auth, ClientWorkspaceResolver clients,
                          ObservationWriterGuard writer) {
        this.identity = identity;
        this.auth = auth;
        this.clients = clients;
        this.writer = writer;
    }

    RoutingIntent resolve(ScanJob job, String workspace, String authSessionId) {
        requireAuthReference(job.getType(), job.getParameters(), authSessionId != null);
        // Authenticated work inherits the exact prepared context, even if this pod has a different primary.
        ReportContext required = authSessionId == null ? currentEngine()
                : auth.requireQueuedEngine(authSessionId, job.getRequesterId(), workspace, job.getType(), job.getParameters());
        if (required == null || required.instanceId() == null) {
            throw new QueueRoutingException("Cannot verify the ZAP instance and session for this job.");
        }
        writer.requireReady(required);
        return new RoutingIntent(required.instanceId(), required.sessionId(),
                authSessionId == null ? null : UUID.fromString(authSessionId), workspace);
    }

    private static void requireAuthReference(ScanJobType type, Map<String, String> parameters, boolean hasReference) {
        boolean needsAuth = type == ScanJobType.ACTIVE_SCAN_AS_USER || type == ScanJobType.SPIDER_SCAN_AS_USER
                || parameters.containsKey(ScanJobParameterNames.CONTEXT_ID)
                || parameters.containsKey(ScanJobParameterNames.USER_ID)
                || parameters.containsKey(ScanJobParameterNames.CONTEXT_NAME)
                || parameters.containsKey(ScanJobParameterNames.USER_NAME);
        if (needsAuth != hasReference) {
            throw new QueueRoutingException("The prepared authentication reference is missing or inconsistent.");
        }
    }

    private ReportContext currentEngine() {
        try {
            return identity.reportContext();
        } catch (ZapApiException unavailable) {
            throw ZapApiException.beforeDispatch(
                    "Cannot verify the ZAP instance and session. Check the primary and companion add-on.", unavailable);
        }
    }

    void verifyBeforePreparation(ScanJobStartTarget target) {
        verifyAuthorization(target);
        // Spring initializes network settings before entering the engine gateway. Check before that advice too.
        RoutingIntent intent = target.routingIntent();
        var destination = new ReportContext(intent.instanceId(), intent.sessionId());
        destination.requireDestination(currentEngine());
        writer.requireReady(destination);
    }

    void verifyBeforeDispatch(ScanJobStartTarget target) {
        RoutingIntent intent = target.routingIntent();
        writer.requireReady(new ReportContext(intent.instanceId(), intent.sessionId()));
        // The database round trip can outlive the prepared credential or its workspace grant.
        verifyAuthorization(target);
    }

    private void verifyAuthorization(ScanJobStartTarget target) {
        RoutingIntent intent = target.routingIntent();
        if (intent == null) {
            throw new QueueRoutingException("This queued job has no verified destination. Submit a new job.");
        }
        if (!intent.workspaceId().equals(clients.resolveWorkspaceId(target.requesterId()))) {
            throw new QueueRoutingException("The original workspace could not be verified.");
        }
        requireAuthReference(target.type(), target.parameters(), intent.authSessionId() != null);
        if (intent.authSessionId() != null) {
            ReportContext required;
            try {
                required = auth.requireQueuedEngine(intent.authSessionId().toString(), target.requesterId(),
                        intent.workspaceId(), target.type(), target.parameters());
            } catch (IllegalArgumentException invalid) {
                throw new QueueRoutingException("The prepared authentication context is no longer valid.");
            }
            if (!new ReportContext(intent.instanceId(), intent.sessionId()).equals(required)) {
                throw new QueueRoutingException("The prepared authentication context changed.");
            }
        }
    }
}
