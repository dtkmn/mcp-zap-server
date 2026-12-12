package mcp.server.zap.core.history;

import java.time.Instant;
import java.util.Map;
import mcp.server.zap.core.gateway.TargetDescriptor;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Embedded;

/**
 * Shared evidence-ledger entry for scan runs, durable queue jobs, and report artifacts.
 */
public record ScanHistoryEntry(
        @Id @Column("ledger_id") String id,
        Instant recordedAt,
        String evidenceType,
        String operationKind,
        String status,
        String engineId,
        @Embedded(prefix = "target_", onEmpty = Embedded.OnEmpty.USE_NULL) TargetDescriptor target,
        String executionMode,
        String backendReference,
        String artifactId,
        String artifactType,
        String artifactLocation,
        String mediaType,
        String clientId,
        String workspaceId,
        @Column("metadata_json") Map<String, String> metadata
) {
    public ScanHistoryEntry {
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }
}
