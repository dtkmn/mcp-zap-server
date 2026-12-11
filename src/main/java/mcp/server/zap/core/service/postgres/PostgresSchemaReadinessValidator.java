package mcp.server.zap.core.service.postgres;

import mcp.server.zap.core.configuration.ScanJobStoreProperties;
import mcp.server.zap.core.configuration.TokenRevocationStoreProperties;
import mcp.server.zap.core.history.ScanHistoryEntry;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.dao.DataAccessException;
import org.springframework.data.jdbc.core.dialect.JdbcPostgresDialect;
import org.springframework.data.relational.core.dialect.RenderContextFactory;
import org.springframework.data.relational.core.sql.Conditions;
import org.springframework.data.relational.core.sql.SQL;
import org.springframework.data.relational.core.sql.Select;
import org.springframework.data.relational.core.sql.SelectBuilder;
import org.springframework.data.relational.core.sql.Table;
import org.springframework.data.relational.core.sql.render.SqlRenderer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.regex.Pattern;

@Component
public class PostgresSchemaReadinessValidator implements InitializingBean {
    private static final Logger log = LoggerFactory.getLogger(PostgresSchemaReadinessValidator.class);
    private static final Pattern SQL_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final SqlRenderer RENDERER = SqlRenderer.create(
            new RenderContextFactory(JdbcPostgresDialect.INSTANCE).createRenderContext());

    private final ScanJobStore jobStore;
    private final ScanJobStoreProperties jobProperties;
    private final TokenRevocationStoreProperties revocationProperties;

    public PostgresSchemaReadinessValidator(ScanJobStore jobStore, ScanJobStoreProperties jobProperties,
                                           TokenRevocationStoreProperties revocationProperties) {
        this.jobStore = jobStore;
        this.jobProperties = jobProperties;
        this.revocationProperties = revocationProperties;
    }

    @Override
    public void afterPropertiesSet() {
        var jobs = jobProperties.getPostgres();
        if (usesPostgres(jobProperties.getBackend(), jobs.getUrl())) {
            if (!(jobStore instanceof PostgresScanJobStore postgres)) {
                throw new IllegalStateException("Postgres schema validation requires the configured Postgres scan job store");
            }
            var jdbc = jdbc(jobs.getUrl(), jobs.getUsername(), jobs.getPassword());
            validateTableAccessible(jdbc, "scan job", postgres.selectMappedColumns(ScanJob.class));
            validateTableAccessible(jdbc, "scan history", postgres.selectMappedColumns(ScanHistoryEntry.class));
        }

        var revocations = revocationProperties.getPostgres();
        if (usesPostgres(revocationProperties.getBackend(), revocations.getUrl())) {
            String table = revocations.getTableName() == null ? "" : revocations.getTableName().trim();
            if (!SQL_IDENTIFIER.matcher(table).matches()) {
                throw new IllegalArgumentException("Invalid JWT revocation table-name '" + revocations.getTableName() + "'");
            }
            validateTableAccessible(jdbc(revocations.getUrl(), revocations.getUsername(), revocations.getPassword()),
                    "JWT revocation", Select.builder().select(SQL.literalOf(1)).from(Table.create(table)));
        }
    }

    private static void validateTableAccessible(JdbcTemplate jdbc, String subject, SelectBuilder.SelectWhere projection) {
        // PostgreSQL resolves columns and checks SELECT privileges even though no rows can match.
        var probe = projection.where(Conditions.isEqual(SQL.literalOf(1), SQL.literalOf(0))).build();
        String sql = RENDERER.render(probe);
        try {
            jdbc.execute(sql);
            log.info("Validated Postgres schema for {}", subject);
        } catch (DataAccessException e) {
            throw new IllegalStateException("Required Postgres schema for " + subject + " is missing or not accessible. "
                    + "Apply Flyway migrations before starting MCP replicas. Readiness query: " + sql, e);
        }
    }

    private static boolean usesPostgres(String backend, String url) {
        return backend != null && "postgres".equalsIgnoreCase(backend.trim()) && StringUtils.hasText(url);
    }

    private static JdbcTemplate jdbc(String url, String username, String password) {
        var dataSource = new DriverManagerDataSource(url);
        if (StringUtils.hasText(username)) {
            dataSource.setUsername(username);
            dataSource.setPassword(password);
        }
        return new JdbcTemplate(dataSource);
    }
}
