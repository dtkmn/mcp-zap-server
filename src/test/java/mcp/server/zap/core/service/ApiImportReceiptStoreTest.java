package mcp.server.zap.core.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportContext;
import mcp.server.zap.core.service.ApiImportReceiptStore.Outcome;
import mcp.server.zap.core.service.ApiImportReceiptStore.Receipt;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class ApiImportReceiptStoreTest {
    private final JdbcTemplate jdbc = new JdbcTemplate(TestPostgresJobStore.dataSource());
    private final ApiImportReceiptStore store = new ApiImportReceiptStore(jdbc);

    @Test
    void readsAndUpdatesRequireTheOriginalOwnerAndWorkspace() {
        Receipt pending = store.begin("owner", "workspace", "openapi", "content");
        var reader = new ApiImportReceiptStore(new JdbcTemplate(TestPostgresJobStore.dataSource()));
        assertThat(reader.require(pending.id(), "owner", "workspace")).isEqualTo(pending);
        assertThatThrownBy(() -> reader.require(pending.id(), "other", "workspace"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not visible");
        assertThatThrownBy(() -> reader.require(pending.id(), "owner", "other"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not visible");

        var changed = new Receipt(pending.id(), "other", "workspace", "openapi", "content",
                Outcome.PENDING, null, pending.createdAt(), pending.updatedAt());
        assertThatThrownBy(() -> store.finish(changed, Outcome.COMPLETED, null))
                .isInstanceOf(IllegalStateException.class);
        store.finish(pending, Outcome.OUTCOME_UNKNOWN, null);
        Receipt result = reader.require(pending.id(), "owner", "workspace");
        assertThat(result.outcome()).isEqualTo(Outcome.OUTCOME_UNKNOWN);
        assertThat(result.context()).isNull();
        assertThat(result.createdAt()).isEqualTo(pending.createdAt());
        assertThat(result.updatedAt()).isAfterOrEqualTo(result.createdAt());
    }

    @Test
    void concurrentFinalizationKeepsExactlyOneResultWithItsOwnOrigin() throws Exception {
        Receipt pending = store.begin("owner", "workspace", "graphql", "url");
        ReportContext first = new ReportContext(UUID.randomUUID(), UUID.randomUUID());
        ReportContext second = new ReportContext(UUID.randomUUID(), UUID.randomUUID());
        var ready = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> finish(ready, pending, Outcome.COMPLETED, first));
            var b = executor.submit(() -> finish(ready, pending, Outcome.COMPLETED_WITH_WARNINGS, second));
            boolean firstWon = a.get(10, TimeUnit.SECONDS);
            assertThat(b.get(10, TimeUnit.SECONDS)).isNotEqualTo(firstWon);
            Receipt result = store.require(pending.id(), "owner", "workspace");
            assertThat(result.outcome()).isEqualTo(firstWon ? Outcome.COMPLETED : Outcome.COMPLETED_WITH_WARNINGS);
            assertThat(result.context()).isEqualTo(firstWon ? first : second);
        }
    }

    private boolean finish(CyclicBarrier ready, Receipt pending, Outcome outcome, ReportContext origin) throws Exception {
        ready.await(5, TimeUnit.SECONDS);
        try {
            store.finish(pending, outcome, origin);
            return true;
        } catch (IllegalStateException conflict) {
            assertThat(conflict).hasMessageContaining("no longer pending");
            return false;
        }
    }

    @Test
    void rejectsInvalidMetadataAndPartialOrigins() {
        assertThatThrownBy(() -> store.begin("owner", "workspace", "soap", "content"))
                .isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(DataIntegrityViolationException.class);
        Receipt pending = store.begin("owner", "workspace", "soap", "file");
        assertThatThrownBy(() -> jdbc.update("""
                UPDATE api_import_receipts SET outcome = 'COMPLETED', instance_id = ? WHERE receipt_id = ?
                """, UUID.randomUUID(), pending.id())).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(store.require(pending.id(), "owner", "workspace")).isEqualTo(pending);
    }

    @Test
    void refusesAnImportWhoseReceiptCouldRollBackAfterDispatch() throws Exception {
        try (var connection = TestPostgresJobStore.dataSource().getConnection()) {
            connection.setAutoCommit(false);
            try {
                var transactional = new ApiImportReceiptStore(new JdbcTemplate(new SingleConnectionDataSource(connection, true)));
                assertThatThrownBy(() -> transactional.begin("owner", "workspace", "openapi", "file"))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("auto-commit");
            } finally {
                connection.rollback();
            }
        }
    }
}
