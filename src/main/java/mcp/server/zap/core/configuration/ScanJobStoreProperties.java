package mcp.server.zap.core.configuration;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;

@Getter
@Setter
@ConfigurationProperties(prefix = "zap.scan.jobs.store")
public class ScanJobStoreProperties {

    private final Postgres postgres = new Postgres();

    @Getter
    @Setter
    public static class Postgres implements JdbcConnectionDetails {
        private String url = "";
        private String username = "";
        private String password = "";
        private String tableName = "scan_jobs";
        private boolean failFast = false;

        @Override
        public String getJdbcUrl() {
            return url;
        }

        @Override
        public String getUsername() {
            return username;
        }

        @Override
        public String getPassword() {
            return password;
        }
    }
}
