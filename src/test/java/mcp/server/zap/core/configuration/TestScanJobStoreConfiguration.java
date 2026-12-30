package mcp.server.zap.core.configuration;

import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import org.springframework.boot.jdbc.health.DataSourceHealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Provides a real {@link PostgresScanJobStore} and {@link JdbcTemplate} backed by the single
 * shared {@code postgres:16-alpine} Testcontainer for {@code @SpringBootTest} tests using
 * {@code @ActiveProfiles("test")} without provisioning their own PostgreSQL datasource.
 */
@Configuration(proxyBeanMethods = false)
@Profile("test & !postgres")
public class TestScanJobStoreConfiguration {

    @Bean("scanJobStore")
    PostgresScanJobStore testPostgresJobStore() {
        return TestPostgresJobStore.freshStore();
    }

    @Bean
    JdbcTemplate testPostgresJdbcTemplate() {
        return new JdbcTemplate(TestPostgresJobStore.dataSource());
    }

    // This profile excludes datasource auto-configuration. Probe the same shared PostgreSQL pool.
    @Bean
    DataSourceHealthIndicator dbHealthIndicator() {
        return new DataSourceHealthIndicator(TestPostgresJobStore.dataSource());
    }
}
