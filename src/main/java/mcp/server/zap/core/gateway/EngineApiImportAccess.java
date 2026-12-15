package mcp.server.zap.core.gateway;

import java.util.List;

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
    record ImportResult(List<String> values, boolean recognized) {
        public ImportResult(List<String> values) {
            this(values, true);
        }

        public ImportResult {
            recognized = recognized && values != null;
            values = values == null ? List.of() : List.copyOf(values);
        }
    }
}
