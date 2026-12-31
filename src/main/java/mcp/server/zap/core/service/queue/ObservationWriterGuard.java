package mcp.server.zap.core.service.queue;

import java.util.UUID;
import mcp.server.zap.core.exception.QueueRoutingException;
import mcp.server.zap.core.gateway.EngineBusyException;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportContext;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import org.springframework.stereotype.Component;

/** Prove publication to the queue database without holding a job lock during companion I/O. */
@Component
public final class ObservationWriterGuard {
    private final EngineReportAccess companion;
    private final ScanJobStore store;

    public ObservationWriterGuard(EngineReportAccess companion, ScanJobStore store) {
        this.companion = companion;
        this.store = store;
    }

    void requireReady(ReportContext destination) {
        UUID challenge = UUID.randomUUID();
        try {
            if (companion.probeObservationWriter(destination, challenge)
                    && store.consumeObservationProbe(destination.instanceId(), destination.sessionId(), challenge)) {
                return;
            }
        } catch (EngineBusyException busy) {
            throw busy;
        } catch (RuntimeException unavailable) {
            // Neither database diagnostics nor companion replies belong in client-visible errors.
            throw refusal();
        }
        throw refusal();
    }

    private static QueueRoutingException refusal() {
        return new QueueRoutingException("Companion observation writer unavailable. Check the companion version, "
                + "PostgreSQL connection and writer binding.");
    }
}
