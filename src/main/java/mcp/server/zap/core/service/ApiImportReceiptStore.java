package mcp.server.zap.core.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportContext;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ArgumentPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.stereotype.Component;

/** Durable, caller-scoped results of import requests. These records do not occupy scan queue slots. */
@Component
@DependsOnDatabaseInitialization
public class ApiImportReceiptStore {
    public enum Outcome { PENDING, PROCESSING, COMPLETED, COMPLETED_WITH_WARNINGS, FAILED, OUTCOME_UNKNOWN }

    public record Receipt(UUID id, String requester, String workspace, String definitionType, String sourceKind,
                          Outcome outcome, ReportContext context, Instant createdAt, Instant updatedAt) {}

    private static final String COLUMNS = "receipt_id, requester_id, workspace_id, definition_type, source_kind, "
            + "outcome, instance_id, session_id, created_at, updated_at";
    private static final String WRITE_FAILURE = "Could not write the API import receipt in PostgreSQL. "
            + "Check migration V18 and the MCP runtime grants on api_import_receipts.";

    private final JdbcTemplate jdbc;

    public ApiImportReceiptStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Receipt begin(String requester, String workspace, String definitionType, String sourceKind) {
        try {
            // INSERT ... RETURNING checks creation and read access. Verify the remaining write grants
            // in the same statement before allowing the caller to change the engine session.
            return jdbc.query("""
                    INSERT INTO api_import_receipts (receipt_id, requester_id, workspace_id, definition_type, source_kind)
                    SELECT ?, ?, ?, ?, ?
                    WHERE has_column_privilege('api_import_receipts', 'outcome', 'UPDATE')
                      AND has_column_privilege('api_import_receipts', 'instance_id', 'UPDATE')
                      AND has_column_privilege('api_import_receipts', 'session_id', 'UPDATE')
                      AND has_column_privilege('api_import_receipts', 'updated_at', 'UPDATE')
                    RETURNING %s
                    """.formatted(COLUMNS), committedWrite(UUID.randomUUID(), requester, workspace, definitionType, sourceKind),
                    rows -> {
                        if (!rows.next()) throw new IllegalStateException(WRITE_FAILURE);
                        return read(rows);
                    });
        } catch (DataAccessException failure) {
            throw new IllegalStateException(WRITE_FAILURE, failure);
        }
    }

    public void finish(Receipt pending, Outcome outcome, ReportContext context) {
        if (pending.outcome() != Outcome.PENDING || outcome == null || outcome == Outcome.PENDING
                || (context != null && context.instanceId() == null)) {
            throw new IllegalStateException("Invalid API import receipt transition");
        }
        try {
            int changed = jdbc.update("""
                    UPDATE api_import_receipts
                       SET outcome = ?, instance_id = ?, session_id = ?, updated_at = greatest(created_at, statement_timestamp())
                     WHERE receipt_id = ? AND requester_id = ? AND workspace_id = ?
                       AND definition_type = ? AND source_kind = ? AND created_at = ? AND outcome = 'PENDING'
                    """, committedWrite(outcome.name(), context == null ? null : context.instanceId(),
                    context == null ? null : context.sessionId(), pending.id(), pending.requester(), pending.workspace(),
                    pending.definitionType(), pending.sourceKind(), Timestamp.from(pending.createdAt())));
            if (changed != 1) throw new IllegalStateException("API import receipt is missing or no longer pending");
        } catch (DataAccessException failure) {
            throw new IllegalStateException(WRITE_FAILURE, failure);
        }
    }

    public Receipt require(UUID id, String requester, String workspace) {
        try {
            return jdbc.query("""
                    SELECT %s FROM api_import_receipts
                     WHERE receipt_id = ? AND requester_id = ? AND workspace_id = ?
                    """.formatted(COLUMNS), rows -> {
                if (!rows.next()) throw new IllegalArgumentException("operationId is not visible to the current requester");
                return read(rows);
            }, id, requester, workspace);
        } catch (DataAccessException failure) {
            throw new IllegalStateException("Could not read the API import receipt from PostgreSQL", failure);
        }
    }

    private static Receipt read(ResultSet row) throws SQLException {
        UUID instance = row.getObject("instance_id", UUID.class);
        UUID session = row.getObject("session_id", UUID.class);
        if ((instance == null) != (session == null)) throw new IllegalStateException("Incomplete API import origin");
        return new Receipt(row.getObject("receipt_id", UUID.class), row.getString("requester_id"),
                row.getString("workspace_id"), row.getString("definition_type"), row.getString("source_kind"),
                Outcome.valueOf(row.getString("outcome")), instance == null ? null : new ReportContext(instance, session),
                row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant());
    }

    private static PreparedStatementSetter committedWrite(Object... values) {
        return statement -> {
            // An outer transaction could roll back a receipt after a non-transactional import.
            if (!statement.getConnection().getAutoCommit()) {
                throw new IllegalStateException("API import receipt writes require PostgreSQL auto-commit");
            }
            new ArgumentPreparedStatementSetter(values).setValues(statement);
        };
    }
}
