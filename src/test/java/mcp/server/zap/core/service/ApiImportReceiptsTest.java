package mcp.server.zap.core.service;

import java.sql.Connection;
import java.util.List;
import java.util.UUID;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineApiImportAccess;
import mcp.server.zap.core.gateway.EngineApiImportAccess.FileImportRequest;
import mcp.server.zap.core.gateway.EngineApiImportAccess.ImportResult;
import mcp.server.zap.core.service.ApiImportReceiptStore.Outcome;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ApiImportReceiptsTest {
    private static final FileImportRequest REQUEST = new FileImportRequest("private-source", null);
    private final EngineApiImportAccess engine = mock(EngineApiImportAccess.class);
    private final OperationIds ids = TestOperationSupport.ids();
    private final ApiImportReceipts reader = TestOperationSupport.receipts(engine, ids);

    private OpenApiService submitter(ApiImportReceipts receipts) {
        return new OpenApiService(engine, mock(UrlValidationService.class),
                mock(OpenApiContentImportService.class), receipts);
    }

    private OpenApiService submitter(Connection connection) {
        var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        return submitter(new ApiImportReceipts(new ApiImportReceiptStore(jdbc), ids, engine));
    }

    private String statusAfterError(Throwable error) {
        assertThat(error).isInstanceOf(IllegalStateException.class).hasMessageStartingWith("Operation ID: zop_")
                .hasMessageNotContaining("private");
        String id = error.getMessage().lines().findFirst().orElseThrow().substring("Operation ID: ".length());
        return reader.status(id, ids.verify(id));
    }

    @Test
    void missingInitialWriteStopsBeforeDispatchWithoutPromisingAnId() throws Exception {
        var connection = TestPostgresJobStore.dataSource().getConnection();
        var service = submitter(connection);
        connection.close();
        assertThatThrownBy(() -> service.importOpenApiSpecFile(REQUEST.filePath(), null))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("Operation ID:");
        verifyNoInteractions(engine);
    }

    @Test
    void losingTheDatabaseAfterDispatchLeavesAnUnconfirmedReceiptReadableOnANewConnection() throws Exception {
        try (var connection = TestPostgresJobStore.dataSource().getConnection()) {
            var service = submitter(connection);
            when(engine.importOpenApiFile(REQUEST)).thenAnswer(invocation -> {
                connection.close();
                return new ImportResult(List.of());
            });
            var error = catchThrowable(() -> service.importOpenApiSpecFile(REQUEST.filePath(), null));
            assertThat(error).hasMessageContaining("Could not confirm").hasMessageNotContaining("COMPLETED");
            assertThat(statusAfterError(error)).contains("Status: OUTCOME_UNKNOWN", "Origin recorded: NO")
                    .doesNotContain("COMPLETED", "PROCESSING", "private");
        }
        verify(engine).importOpenApiFile(REQUEST);
        verifyNoMoreInteractions(engine);
    }

    @ParameterizedTest
    @CsvSource({"false,FAILED", "true,OUTCOME_UNKNOWN"})
    void failedDispatchAndUncertainTransportHaveDifferentDurableResults(boolean sent, String outcome) {
        when(engine.importOpenApiFile(REQUEST)).thenThrow(sent
                ? new ZapApiException("private failure", new java.net.SocketTimeoutException())
                : ZapApiException.beforeDispatch("private failure", null));
        var service = submitter(TestOperationSupport.receipts(engine, ids));
        var error = catchThrowable(() -> service.importOpenApiSpecFile(REQUEST.filePath(), null));
        assertThat(error).hasMessageContaining("Status: " + outcome);
        assertThat(statusAfterError(error)).contains("Status: " + outcome, "Origin recorded: NO")
                .doesNotContain("private", "Progress:", "COMPLETED");
        verify(engine).importOpenApiFile(REQUEST);
        verifyNoMoreInteractions(engine);
    }

    @Test
    void pendingIsNotProofOfProcessingAndOnlyAnExplicitAcknowledgementCanSayProcessing() {
        var writer = TestOperationSupport.receipts(engine, ids);
        var attempt = writer.begin("graphql", "file");
        String id = attempt.operationId();
        var verified = ids.verify(id);
        assertThat(reader.status(id, verified)).contains("Status: OUTCOME_UNKNOWN", "Original context: UNKNOWN")
                .doesNotContain("PROCESSING", "RUNNING");
        writer.finish(attempt, Outcome.PROCESSING, null);
        assertThat(reader.status(id, verified)).contains("Status: PROCESSING", "No final result")
                .doesNotContain("COMPLETED", "Progress:");
        verifyNoInteractions(engine);
    }

    @Test
    void missingOrConflictingReceiptDoesNotRevealWhetherTheIdOnceExisted() {
        var attempt = reader.begin("soap", "url");
        for (String key : List.of(UUID.randomUUID().toString(), attempt.pending().id().toString())) {
            String wrong = ids.encode("import", "receipt", "openapi/file", key, ids.currentOwner());
            assertThatThrownBy(() -> reader.status(wrong, ids.verify(wrong)))
                    .hasMessage("operationId is not visible to the current requester");
        }
        verifyNoInteractions(engine);
    }
}
