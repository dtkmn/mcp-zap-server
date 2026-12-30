package mcp.server.zap.core.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.ObjectMapper;

class ScanJobStoreConfigurationTest {

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void explicitPostgresCannotLoseLaunchAuthorityThroughBlankUrlFallback(boolean failFast) {
        ScanJobStoreProperties properties = new ScanJobStoreProperties();
        properties.getPostgres().setFailFast(failFast);
        assertThatThrownBy(() -> new ScanJobStoreConfiguration().postgresConnectionDetails(properties))
                .hasMessageContaining("requires its URL");
    }

    @Test
    void failedPostgresConstructionCannotFallBackToMemory() {
        ScanJobStoreProperties properties = new ScanJobStoreProperties();
        properties.getPostgres().setUrl("jdbc:postgresql://unused.invalid/fixture");
        properties.getPostgres().setTableName("invalid;table");
        var mapper = new DefaultListableBeanFactory().getBeanProvider(ObjectMapper.class);
        assertThatThrownBy(() -> new ScanJobStoreConfiguration().postgresJobStore(
                mock(DataSource.class), properties, mapper, new ScanHistoryLedgerProperties()))
                .hasMessageContaining("must not fall back to local storage");
    }

    @ParameterizedTest
    @ValueSource(strings = {"zap.scan.jobs.store.backend", "zap.scan.queue.store.backend"})
    void retiredBackendSelectorFailsFast(String key) {
        storeContext().withPropertyValues(key + "=postgres").run(context ->
                assertThat(context.getStartupFailure())
                        .hasMessageContaining("PostgreSQL is the sole runtime database"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY", "zap.scan.jobs.launch-safety.journal-directory"})
    void retiredDirectorySettingFailsFast(String key) {
        storeContext().withPropertyValues(key + "=/tmp/old-journal").run(context ->
                assertThat(context.getStartupFailure())
                        .hasMessageContaining("Launch ownership is stored in PostgreSQL"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sqlite", "sqlite,postgres", "prod,sqlite"})
    void retiredSqliteProfileFailsBeforeOpeningAStore(String profiles) {
        storeContext().withPropertyValues("spring.profiles.active=" + profiles).run(context ->
                assertThat(context.getStartupFailure())
                        .hasMessageContaining("SQLite storage was removed in v0.20.0"));
    }

    private ApplicationContextRunner storeContext() {
        return new ApplicationContextRunner()
                .withUserConfiguration(ScanJobStoreConfiguration.class)
                .withBean(ScanHistoryLedgerProperties.class);
    }
}
