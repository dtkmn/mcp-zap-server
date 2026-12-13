package mcp.server.zap.core.history;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Comparator;

/**
 * The recorded time window is half-open so adjacent windows never overlap.
 */
public record ScanHistoryQuery(
        String evidenceType,
        String status,
        String targetContains,
        String workspaceId,
        Instant from,
        Instant to
) {
    public ScanHistoryQuery(String evidenceType, String status, String targetContains, String workspaceId) {
        this(evidenceType, status, targetContains, workspaceId, null, null);
    }

    public ScanHistoryQuery {
        if (from != null && to != null && !from.isBefore(to)) {
            throw new IllegalArgumentException("from must be earlier than to");
        }
    }

    static Instant timestamp(String value, String field) {
        if (value == null || value.isBlank()) return null;
        try {
            return OffsetDateTime.parse(value.trim()).toInstant();
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException(field + " must be an ISO 8601 timestamp with Z or a UTC offset");
        }
    }

    /** The displayed ID breaks ties, including between jobs and stored history. */
    public record Key(Instant recordedAt, String id) {
        static final Comparator<Key> NEWEST_FIRST = Comparator.comparing(Key::recordedAt).thenComparing(Key::id).reversed();

        static Key of(ScanHistoryEntry entry) {
            return new Key(entry.recordedAt(), entry.id());
        }

        boolean isJob() {
            return id.startsWith("job:");
        }

        String jobId() {
            return id.substring("job:".length());
        }
    }
}
