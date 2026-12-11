package mcp.server.zap.core.configuration;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "zap.scan.history")
public class ScanHistoryLedgerProperties {

    public static final String DEFAULT_TABLE = "scan_history_entries";

    private int retentionDays = 180;
    private int maxListEntries = 50;
    private int maxExportEntries = 500;
    private final Postgres postgres = new Postgres();

    @Getter
    @Setter
    public static class Postgres {
        private String tableName = DEFAULT_TABLE;
    }
}
