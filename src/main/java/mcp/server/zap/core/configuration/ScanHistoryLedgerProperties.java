package mcp.server.zap.core.configuration;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "zap.scan.history")
public class ScanHistoryLedgerProperties {

    /**
     * History ledger backend. Defaults to {@code in-memory} for a SQLite job store
     * and {@code postgres} for a PostgreSQL job store.
     */
    private String backend = "";
    private int retentionDays = 180;
    private int maxListEntries = 50;
    private int maxExportEntries = 500;
    private final Postgres postgres = new Postgres();

    @Getter
    @Setter
    public static class Postgres {
        private String url = "";
        private String username = "";
        private String password = "";
        private String tableName = "scan_history_entries";
        private boolean failFast = false;
    }
}
