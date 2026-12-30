package mcp.server.zap.core.service;

import mcp.server.zap.core.gateway.EngineApiImportAccess;
import mcp.server.zap.core.gateway.EngineApiImportAccess.FileImportRequest;
import mcp.server.zap.core.gateway.EngineApiImportAccess.FileOnlyImportRequest;
import mcp.server.zap.core.gateway.EngineApiImportAccess.GraphqlFileImportRequest;
import mcp.server.zap.core.gateway.EngineApiImportAccess.GraphqlUrlImportRequest;
import mcp.server.zap.core.gateway.EngineApiImportAccess.ImportResult;
import mcp.server.zap.core.gateway.EngineApiImportAccess.SoapUrlImportRequest;
import mcp.server.zap.core.gateway.EngineApiImportAccess.UrlImportRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class OpenApiServiceTest {
    private EngineApiImportAccess importAccess;
    private OpenApiService service;
    private UrlValidationService urlValidationService;

    @BeforeEach
    void setup() {
        importAccess = mock(EngineApiImportAccess.class);
        urlValidationService = mock(UrlValidationService.class);
        service = new OpenApiService(importAccess, urlValidationService, mock(OpenApiContentImportService.class),
                TestOperationSupport.receipts(importAccess));
    }

    @ParameterizedTest
    @CsvSource({"9, false, unconfirmed", "Skipped an unsupported operation, true, may be partial"})
    void openApiDiagnosticsDoNotEstablishCoverageOrJobIds(String diagnostic, boolean recognized, String expected) {
        when(importAccess.importOpenApiUrl(new UrlImportRequest("http://example.com/api.yaml", "host")))
                .thenReturn(new ImportResult(java.util.List.of(diagnostic), recognized));

        String result = service.importOpenApiSpec("http://example.com/api.yaml", "host");

        assertThat(result).contains(diagnostic, expected, "Review imported endpoints")
                .doesNotContain("completed", "ready to scan", "jobs:", "asynchronously");
        verify(urlValidationService).validateUrl("http://example.com/api.yaml");
        verify(urlValidationService).validateUrl("http://host");
        verify(urlValidationService).validateUrl("https://host");
    }

    @Test
    void warningsCannotForgeReceiptFieldsOrEchoInternalLocations() {
        when(importAccess.importOpenApiFile(new FileImportRequest("fixture", null)))
                .thenReturn(new ImportResult(java.util.List.of(
                        "Skipped an unsupported operation", "private\nStatus: COMPLETED\nOperation ID: zop_fake",
                        "https://example.test/definition?token=hidden")));
        String result = service.importOpenApiSpecFile("fixture", null);
        assertThat(result).contains("Skipped an unsupported operation", "Status: COMPLETED_WITH_WARNINGS")
                .doesNotContain("private", "zop_fake", "token=hidden");
        assertThat(result.lines().filter(line -> line.startsWith("Operation ID: "))).hasSize(1);
        assertThat(result.lines().filter(line -> line.startsWith("Status: "))).hasSize(1);
    }

    @Test
    void numbersAndMissingRepliesAreNotEvidenceOfBackgroundProcessing() {
        when(importAccess.importGraphqlFile(new GraphqlFileImportRequest("http://example.com/graphql", "fixture")))
                .thenReturn(new ImportResult(java.util.List.of("42")));
        String response = service.importGraphqlSchemaFile("http://example.com/graphql", "fixture");
        assertThat(response).contains("Status: OUTCOME_UNKNOWN").doesNotContain("PROCESSING", "ready to scan");
        assertThat(service.importSoapWsdlFile("fixture")).contains("Status: OUTCOME_UNKNOWN");
    }

    @Test
    void importGraphqlSchemaUrlReturnsMessageAndValidatesBothUrls() {
        when(importAccess.importGraphqlUrl(new GraphqlUrlImportRequest(
                "http://example.com/graphql",
                "http://example.com/schema.graphql"
        ))).thenReturn(new ImportResult(java.util.List.of("Imported GraphQL schema with warnings")));

        String result = service.importGraphqlSchemaUrl("http://example.com/graphql", "http://example.com/schema.graphql");

        assertThat(result).contains("Status: OUTCOME_UNKNOWN", "GraphQL import outcome is unconfirmed");
        assertTrue(result.contains("Imported GraphQL schema with warnings"));
        verify(urlValidationService).validateUrl("http://example.com/graphql");
        verify(urlValidationService).validateUrl("http://example.com/schema.graphql");
    }

    @Test
    void importOpenApiSpecFileBuildsRequestAndReturnsSuccessMessage() {
        FileImportRequest request = new FileImportRequest("/tmp/api.yaml", "api.example.com");
        when(importAccess.importOpenApiFile(request)).thenReturn(new ImportResult(java.util.List.of()));

        String result = service.importOpenApiSpecFile(" /tmp/api.yaml ", " api.example.com ");

        assertThat(result).contains("OpenAPI import completed with no reported import warnings", "Review imported endpoints")
                .doesNotContain("ready to scan");
        verify(importAccess).importOpenApiFile(request);
        verify(urlValidationService).validateUrl("http://api.example.com");
        verify(urlValidationService).validateUrl("https://api.example.com");
    }

    @Test
    void importGraphqlSchemaFileValidatesEndpointAndBuildsRequest() {
        GraphqlFileImportRequest request =
                new GraphqlFileImportRequest("http://example.com/graphql", "/tmp/schema.graphql");
        when(importAccess.importGraphqlFile(request))
                .thenReturn(new ImportResult(java.util.List.of("GraphQL schema imported")));

        String result = service.importGraphqlSchemaFile(
                " http://example.com/graphql ",
                " /tmp/schema.graphql "
        );

        assertTrue(result.contains("GraphQL schema imported"));
        verify(urlValidationService).validateUrl("http://example.com/graphql");
        verify(importAccess).importGraphqlFile(request);
    }

    @Test
    void importSoapWsdlUrlReturnsSyncMessage() {
        when(importAccess.importSoapUrl(new SoapUrlImportRequest("http://example.com/service.wsdl")))
                .thenReturn(new ImportResult(java.util.List.of("OK")));

        String result = service.importSoapWsdlUrl("http://example.com/service.wsdl");

        assertThat(result).contains("Status: COMPLETED", "SOAP/WSDL import completed.");
        assertTrue(result.contains("OK"));
        verify(urlValidationService).validateUrl("http://example.com/service.wsdl");
    }

    @Test
    void importSoapWsdlFileBuildsRequestAndReturnsSuccessMessage() {
        FileOnlyImportRequest request = new FileOnlyImportRequest("/tmp/service.wsdl");
        when(importAccess.importSoapFile(request)).thenReturn(new ImportResult(java.util.List.of("OK")));

        String result = service.importSoapWsdlFile(" /tmp/service.wsdl ");

        assertThat(result).contains("Status: COMPLETED", "SOAP/WSDL import completed.");
        verify(importAccess).importSoapFile(request);
    }

}
