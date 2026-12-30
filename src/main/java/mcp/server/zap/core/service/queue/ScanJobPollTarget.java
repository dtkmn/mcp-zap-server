package mcp.server.zap.core.service.queue;

import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;
import mcp.server.zap.core.model.ScanJobType;

public record ScanJobPollTarget(String jobId, ScanJobType type, String scanId,
                                ScanJobClaimToken claimToken, AcceptanceOrigin origin) {
    public ScanJobPollTarget(String jobId, ScanJobType type, String scanId, ScanJobClaimToken claimToken) {
        this(jobId, type, scanId, claimToken, null);
    }
}
