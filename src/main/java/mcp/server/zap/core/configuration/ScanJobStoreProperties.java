package mcp.server.zap.core.configuration;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "zap.scan.jobs.store")
public class ScanJobStoreProperties {

    public static final String SQLITE = "sqlite";

    private String backend = SQLITE;

    private final Postgres postgres = new Postgres();

    public static boolean isSqlite(String backend) {
        return SQLITE.equalsIgnoreCase(backend);
    }

    public static boolean isPostgres(String backend) {
        return backend != null && "postgres".equalsIgnoreCase(backend.trim());
    }

    @Getter
    @Setter
    public static class Postgres {
        private String url = "";
        private String username = "";
        private String password = "";
        private String tableName = "scan_jobs";
        private boolean failFast = false;
    }
}
