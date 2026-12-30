package mcp.server.zap.core.gateway;

import java.util.List;
import java.util.UUID;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportContext;

/**
 * Gateway-facing access contract for API/schema import operations.
 */
public interface EngineApiImportAccess {

    ImportResult importOpenApiUrl(UrlImportRequest request);

    ImportResult importOpenApiFile(FileImportRequest request);

    ImportResult importGraphqlUrl(GraphqlUrlImportRequest request);

    ImportResult importGraphqlFile(GraphqlFileImportRequest request);

    ImportResult importSoapUrl(SoapUrlImportRequest request);

    ImportResult importSoapFile(FileOnlyImportRequest request);

    /** Read the saved member without requiring outbound import initialization on the primary. */
    ReportContext contextForReceipt(UUID instanceId);

    record UrlImportRequest(String url, String hostOverride) {
    }

    record FileImportRequest(String filePath, String hostOverride) {
    }

    record GraphqlUrlImportRequest(String endpointUrl, String schemaUrl) {
    }

    record GraphqlFileImportRequest(String endpointUrl, String filePath) {
    }

    record SoapUrlImportRequest(String wsdlUrl) {
    }

    record FileOnlyImportRequest(String filePath) {
    }

    /** An empty diagnostic list is meaningful only when the engine response was recognized. */
    record ImportResult(List<String> values, boolean recognized, ReportContext context) {
        public ImportResult(List<String> values) {
            this(values, true, null);
        }

        public ImportResult(List<String> values, boolean recognized) {
            this(values, recognized, null);
        }

        public ImportResult {
            recognized = recognized && values != null;
            values = values == null ? List.of() : List.copyOf(values);
            if (!recognized || (context != null && context.instanceId() == null)) context = null;
        }
    }
}
