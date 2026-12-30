package mcp.server.zap.core.history;

import mcp.server.zap.core.history.ScanHistoryQuery.Key;
import mcp.server.zap.core.model.ScanJob;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

public interface ScanHistoryStore {

    ScanHistoryEntry append(ScanHistoryEntry entry);

    Optional<ScanHistoryEntry> load(String entryId);

    List<ScanHistoryEntry> list(ScanHistoryQuery query, int limit);

    /** Only project the URL when a job needs a normalized target comparison. */
    record Candidate(Key key, String jobTarget) {}

    /** Newest keys first. Each source is read in bounded batches as the caller consumes them. */
    Stream<Candidate> candidates(ScanHistoryQuery query, Set<String> requesters, Key after, int batchSize);

    List<ScanJob> jobsById(List<String> ids);

    List<ScanHistoryEntry> entriesById(List<String> ids);

    /** Scoped scan targets, in bounded pages. Optional access rules may further restrict the rows. */
    default Stream<String> jobTargets(String workspace, Set<String> requesters, String host, Predicate<ScanJob> access) {
        return jobTargetsByPage(workspace, requesters, host, access == null ? null : page -> access);
    }

    /** Build the access predicate after each bounded page has left the JDBC connection. */
    Stream<String> jobTargetsByPage(String workspace, Set<String> requesters, String host,
                                    Function<List<ScanJob>, Predicate<ScanJob>> pageAccess);

    Stream<String> ledgerTargets(String workspace, String host, Predicate<ScanHistoryEntry> access);

    void deleteBefore(Instant cutoff);
}
