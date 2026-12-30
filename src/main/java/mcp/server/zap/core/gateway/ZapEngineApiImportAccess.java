package mcp.server.zap.core.gateway;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.zaproxy.clientapi.core.ApiResponse;
import org.zaproxy.clientapi.core.ApiResponseElement;
import org.zaproxy.clientapi.core.ApiResponseList;
import org.zaproxy.clientapi.core.ApiResponseSet;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.core.ClientApiException;

/**
 * ZAP-backed implementation of the gateway API/schema import boundary.
 */
@Component
public class ZapEngineApiImportAccess implements EngineApiImportAccess {

    private final ZapInstanceRouter router;

    @Autowired
    public ZapEngineApiImportAccess(ZapInstanceRouter router) {
        this.router = router;
    }

    public ZapEngineApiImportAccess(ClientApi zap) {
        this(ZapInstanceRouter.single(zap));
    }

    @Override
    public ImportResult importOpenApiUrl(UrlImportRequest request) {
        return submit("OpenAPI/Swagger spec URL", warningList("importUrl"),
                zap -> zap.openapi.importUrl(request.url(), request.hostOverride()));
    }

    @Override
    public ImportResult importOpenApiFile(FileImportRequest request) {
        return submit("OpenAPI/Swagger spec file", warningList("importFile"),
                zap -> zap.openapi.importFile(request.filePath(), request.hostOverride()));
    }

    @Override
    public ImportResult importGraphqlUrl(GraphqlUrlImportRequest request) {
        return submit("GraphQL schema URL", acknowledgement("importUrl"),
                zap -> zap.graphql.importUrl(request.endpointUrl(), request.schemaUrl()));
    }

    @Override
    public ImportResult importGraphqlFile(GraphqlFileImportRequest request) {
        return submit("GraphQL schema file", acknowledgement("importFile"),
                zap -> zap.graphql.importFile(request.endpointUrl(), request.filePath()));
    }

    @Override
    public ImportResult importSoapUrl(SoapUrlImportRequest request) {
        return submit("SOAP/WSDL URL", acknowledgement("importUrl"), zap -> zap.soap.importUrl(request.wsdlUrl()));
    }

    @Override
    public ImportResult importSoapFile(FileOnlyImportRequest request) {
        return submit("SOAP/WSDL file", acknowledgement("importFile"), zap -> zap.soap.importFile(request.filePath()));
    }

    @Override
    public ReportContext contextForReceipt(UUID instanceId) {
        return router.contextForReceipt(instanceId);
    }

    @FunctionalInterface
    private interface ImportCall {
        ApiResponse invoke(ClientApi client) throws ClientApiException;
    }

    private ImportResult submit(String subject, Predicate<ApiResponse> recognized, ImportCall call) {
        var route = router.verifiedPrimary();
        // Native import acknowledgements have no origin fields. Record only matching
        // companion observations on the same route bracketing one dispatch.
        ReportContext before = route.context() != null ? route.context() : observe(route.client());
        ApiResponse response;
        try {
            response = call.invoke(route.client());
        } catch (ClientApiException e) {
            // The response can include uploaded content, internal paths or URL credentials.
            throw new ZapApiException("Error importing " + subject, e);
        }
        ReportContext origin = before != null && before.equals(observe(route.client())) ? before : null;
        return new ImportResult(flattenResponseValues(response), recognized.test(response), origin);
    }

    private static ReportContext observe(ClientApi client) {
        try {
            return ZapInstanceRouter.readContext(client);
        } catch (ClientApiException | RuntimeException unavailable) {
            // Missing companion support on a single endpoint must not trigger a second import.
            return null;
        }
    }

    private static Predicate<ApiResponse> acknowledgement(String action) {
        // ZAP serializes the action name as the XML root, including for ApiResponseElement.OK.
        return response -> response instanceof ApiResponseElement element
                && action.equals(element.getName()) && "OK".equals(element.getValue());
    }

    private Predicate<ApiResponse> warningList(String action) {
        // Only the expected synchronous warning list establishes an OpenAPI outcome.
        return response -> response instanceof ApiResponseList list && action.equals(list.getName())
                && list.getItems().stream().allMatch(item -> item instanceof ApiResponseElement warning
                        && "warning".equals(warning.getName()) && hasText(warning.getValue()));
    }

    private List<String> flattenResponseValues(ApiResponse response) {
        List<String> values = new ArrayList<>();
        if (response == null) {
            return values;
        }

        if (response instanceof ApiResponseElement element) {
            if (hasText(element.getValue())) {
                values.add(element.getValue().trim());
            }
            return values;
        }

        if (response instanceof ApiResponseList list) {
            for (ApiResponse item : list.getItems()) {
                values.addAll(flattenResponseValues(item));
            }
            return values;
        }

        if (response instanceof ApiResponseSet set) {
            for (Map.Entry<String, ApiResponse> entry : set.getValuesMap().entrySet()) {
                List<String> nestedValues = flattenResponseValues(entry.getValue());
                if (nestedValues.isEmpty()) {
                    values.add(entry.getKey());
                } else {
                    for (String nestedValue : nestedValues) {
                        values.add(entry.getKey() + "=" + nestedValue);
                    }
                }
            }
            return values;
        }

        String rendered = response.toString(0).trim();
        if (!rendered.isEmpty()) {
            values.add(rendered);
        }
        return values;
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
