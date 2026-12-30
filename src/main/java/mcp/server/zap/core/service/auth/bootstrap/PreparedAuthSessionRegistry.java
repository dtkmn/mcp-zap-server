package mcp.server.zap.core.service.auth.bootstrap;

import jakarta.annotation.PostConstruct;
import java.util.UUID;
import mcp.server.zap.core.configuration.AuthBootstrapProperties;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportContext;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The shared record is an ownership reference. Credentials and the provider's live
 * login verdict never belong here. Scope every read to both caller and workspace.
 */
@Component
@DependsOnDatabaseInitialization
public class PreparedAuthSessionRegistry {
    private final JdbcTemplate jdbc;
    private final ClientWorkspaceResolver clients;
    private final long ttlMillis;
    private final boolean requireIdentity;
    private final boolean profilesConfigured;

    public PreparedAuthSessionRegistry(JdbcTemplate jdbc, ClientWorkspaceResolver clients,
                                       AuthBootstrapProperties properties,
                                       @Value("${mcp.server.security.enabled:true}") boolean securityEnabled,
                                       @Value("${mcp.server.security.mode:api-key}") String securityMode) {
        this.jdbc = jdbc;
        this.clients = clients;
        this.ttlMillis = properties.getSessionTtl().toMillis();
        this.requireIdentity = securityEnabled && !"none".equalsIgnoreCase(securityMode);
        this.profilesConfigured = !properties.getProfiles().isEmpty();
    }

    @PostConstruct
    void checkConfiguredStorage() {
        if (profilesConfigured) requireWritableStorage();
    }

    // External migrations and grants may change after startup. Check before changing engine state.
    void requireWritableStorage() {
        String unavailable = "Prepared auth sessions require writable PostgreSQL with migration V14 "
                + "and SELECT, INSERT and DELETE on prepared_auth_sessions for the MCP runtime";
        try {
            Boolean ready = jdbc.queryForObject("""
                    WITH required_columns AS (
                        SELECT auth_session_id, requester_id, workspace_id, profile_id, profile_fingerprint,
                               auth_kind, authorized_origin, verification_path, instance_id, session_id,
                               context_id, user_id, prepared_at, expires_at
                        FROM prepared_auth_sessions WHERE FALSE
                    )
                    SELECT NOT current_setting('transaction_read_only')::boolean
                       AND has_table_privilege('prepared_auth_sessions', 'SELECT')
                       AND has_table_privilege('prepared_auth_sessions', 'INSERT')
                       AND has_table_privilege('prepared_auth_sessions', 'DELETE')
                    """, Boolean.class);
            if (!Boolean.TRUE.equals(ready)) throw new IllegalStateException(unavailable);
        } catch (DataAccessException e) {
            throw new IllegalStateException(unavailable, e);
        }
    }

    record Owner(String requester, String workspace) {}

    record Binding(String profileId, String fingerprint, String kind, String origin, String verificationPath,
                   String contextId, String userId, ReportContext engine) {}

    Owner currentOwner() {
        return checkedOwner(clients.resolveCurrentClientId(), clients.resolveCurrentWorkspaceId());
    }

    Owner checkedOwner(String caller, String workspace) {
        if (caller == null || caller.isBlank() || workspace == null || workspace.isBlank()
                || (requireIdentity && ("anonymous".equals(caller) || "anonymousUser".equals(caller)))) {
            throw new IllegalStateException("An authenticated caller and workspace are required for this auth session");
        }
        return new Owner(caller, workspace);
    }

    void save(Owner owner, PreparedAuthSession session, String fingerprint,
              String verificationPath, ReportContext engine) {
        if (!owner.equals(currentOwner()) || session.engineBound() != (engine != null)) {
            throw new IllegalStateException("Auth session ownership changed during preparation");
        }
        try {
            // Bound cleanup work per preparation. Validity is checked independently on every read.
            jdbc.update("""
                    WITH expired AS (
                        DELETE FROM prepared_auth_sessions WHERE auth_session_id IN (
                            SELECT auth_session_id FROM prepared_auth_sessions
                            WHERE expires_at <= statement_timestamp() ORDER BY expires_at LIMIT 64
                        )
                    )
                    INSERT INTO prepared_auth_sessions (
                        auth_session_id, requester_id, workspace_id, profile_id, profile_fingerprint,
                        auth_kind, authorized_origin, verification_path, instance_id, session_id,
                        context_id, user_id, expires_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, statement_timestamp() + ? * INTERVAL '1 millisecond')
                    """, UUID.fromString(session.sessionId()), owner.requester(), owner.workspace(),
                    session.profileId(), fingerprint, session.authKind().wireValue(), session.authorizedOrigin().toString(),
                    verificationPath, engine == null ? null : engine.instanceId(), engine == null ? null : engine.sessionId(),
                    session.contextId(), session.userId(), ttlMillis);
        } catch (DataAccessException e) {
            throw new IllegalStateException("Could not save the prepared auth session in PostgreSQL", e);
        }
    }

    Binding require(String id) {
        return require(id, currentOwner());
    }

    Binding require(String id, Owner owner) {
        UUID key;
        try {
            key = UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw unknown();
        }
        if (!key.toString().equals(id)) throw unknown();
        try {
            return jdbc.query("""
                    SELECT profile_id, profile_fingerprint, auth_kind, authorized_origin, verification_path,
                           instance_id, session_id, context_id, user_id, expires_at > statement_timestamp() AS valid
                      FROM prepared_auth_sessions
                     WHERE auth_session_id = ? AND requester_id = ? AND workspace_id = ?
                    """, rows -> {
                if (!rows.next()) throw unknown();
                if (!rows.getBoolean("valid")) {
                    throw new IllegalArgumentException("Auth session expired. Prepare a new session.");
                }
                UUID instance = rows.getObject("instance_id", UUID.class);
                UUID session = rows.getObject("session_id", UUID.class);
                return new Binding(rows.getString("profile_id"), rows.getString("profile_fingerprint"),
                        rows.getString("auth_kind"), rows.getString("authorized_origin"), rows.getString("verification_path"),
                        rows.getString("context_id"), rows.getString("user_id"),
                        instance == null ? null : new ReportContext(instance, session));
            }, key, owner.requester(), owner.workspace());
        } catch (DataAccessException e) {
            throw new IllegalStateException("Cannot verify the prepared auth session in PostgreSQL", e);
        }
    }

    private static IllegalArgumentException unknown() {
        return new IllegalArgumentException("Unknown auth session ID. Prepare a new session.");
    }
}
