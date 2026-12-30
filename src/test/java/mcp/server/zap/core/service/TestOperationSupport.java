package mcp.server.zap.core.service;

import mcp.server.zap.core.configuration.ApiKeyProperties;
import mcp.server.zap.core.gateway.EngineApiImportAccess;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import org.springframework.jdbc.core.JdbcTemplate;

final class TestOperationSupport {
    private TestOperationSupport() {}

    static OperationIds ids() {
        return new OperationIds(new ClientWorkspaceResolver(new ApiKeyProperties()), "");
    }

    static ApiImportReceipts receipts(EngineApiImportAccess engine) {
        return receipts(engine, ids());
    }

    static ApiImportReceipts receipts(EngineApiImportAccess engine, OperationIds ids) {
        return new ApiImportReceipts(new ApiImportReceiptStore(new JdbcTemplate(TestPostgresJobStore.dataSource())),
                ids, engine);
    }
}
