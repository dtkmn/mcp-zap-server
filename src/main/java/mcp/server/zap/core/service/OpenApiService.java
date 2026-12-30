package mcp.server.zap.core.service;

import java.net.URI;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import mcp.server.zap.core.gateway.EngineApiImportAccess;
import mcp.server.zap.core.gateway.EngineApiImportAccess.FileImportRequest;
import mcp.server.zap.core.gateway.EngineApiImportAccess.FileOnlyImportRequest;
import mcp.server.zap.core.gateway.EngineApiImportAccess.GraphqlFileImportRequest;
import mcp.server.zap.core.gateway.EngineApiImportAccess.GraphqlUrlImportRequest;
import mcp.server.zap.core.gateway.EngineApiImportAccess.ImportResult;
import mcp.server.zap.core.gateway.EngineApiImportAccess.SoapUrlImportRequest;
import mcp.server.zap.core.gateway.EngineApiImportAccess.UrlImportRequest;
import mcp.server.zap.core.service.ApiImportReceiptStore.Outcome;
import org.springframework.stereotype.Service;

@Service
public class OpenApiService {

    private static final Pattern PLAIN_DIAGNOSTIC = Pattern.compile("[a-zA-Z0-9 .,()'-]{1,240}");
    private final EngineApiImportAccess engineApiImportAccess;
    private final UrlValidationService urlValidationService;
    private final OpenApiContentImportService contentImportService;
    private final ApiImportReceipts receipts;

    /**
     * Build-time dependency injection constructor.
     */
    public OpenApiService(EngineApiImportAccess engineApiImportAccess, UrlValidationService urlValidationService,
                          OpenApiContentImportService contentImportService, ApiImportReceipts receipts) {
        this.engineApiImportAccess = engineApiImportAccess;
        this.urlValidationService = urlValidationService;
        this.contentImportService = contentImportService;
        this.receipts = receipts;
    }

    public String importOpenApiContent(String content, String hostOverride) {
        return contentImportService.importContent(content, hostOverride);
    }

    /**
     * Import an OpenAPI/Swagger spec by URL and report ZAP's diagnostics.
     *
     * @param apiUrl       The OpenAPI/Swagger spec URL (JSON or YAML)
     * @param hostOverride Optional full HTTP(S) target or authority/path override with an explicit host
     * @return A message indicating the import status
     */
    public String importOpenApiSpec(
            String apiUrl,
            String hostOverride
    ) {
        String normalizedApiUrl = requireText(apiUrl, "apiUrl");
        urlValidationService.validateUrl(normalizedApiUrl);

        var request = new UrlImportRequest(normalizedApiUrl, validateOpenApiTargetOverride(hostOverride));
        return submit("openapi", "url", () -> engineApiImportAccess.importOpenApiUrl(request));
    }


    /**
     * Import an OpenAPI/Swagger spec from a ZAP-readable file and report ZAP's diagnostics.
     *
     * @param filePath     The path to the OpenAPI/Swagger spec file (JSON or YAML)
     * @param hostOverride Optional full HTTP(S) target or authority/path override with an explicit host
     * @return A message indicating the import status
     */
    public String importOpenApiSpecFile(
            String filePath,
            String hostOverride
    ) {
        String normalizedFilePath = requireText(filePath, "filePath");
        var request = new FileImportRequest(normalizedFilePath, validateOpenApiTargetOverride(hostOverride));
        return submit("openapi", "file", () -> engineApiImportAccess.importOpenApiFile(request));
    }

    private String formatOpenApiResponse(ImportResult result) {
        String status;
        if (result == null || !result.recognized()) {
            status = "OpenAPI import outcome is unconfirmed. The response from ZAP was missing or unexpected.";
        } else if (result.values().isEmpty()) {
            status = "OpenAPI import completed with no reported import warnings.";
        } else {
            status = "OpenAPI import returned warnings or errors. Coverage may be partial.";
        }
        return status + " Review imported endpoints before proceeding." + diagnostics(result);
    }

    // Keep brief messages in the immediate reply only. Paths, URLs, control characters and
    // additional receipt fields must not be rendered from arbitrary engine responses.
    private String diagnostics(ImportResult result) {
        if (result == null || result.values().isEmpty()) return "";
        return "\nZAP diagnostics: " + result.values().stream().limit(10)
                .map(value -> PLAIN_DIAGNOSTIC.matcher(value).matches() ? value : "[detail withheld]")
                .collect(Collectors.joining(" | ")) + (result.values().size() > 10 ? " | …" : "");
    }

    public String importGraphqlSchemaUrl(
            String endpointUrl,
            String schemaUrl
    ) {
        String normalizedEndpointUrl = requireText(endpointUrl, "endpointUrl");
        String normalizedSchemaUrl = requireText(schemaUrl, "schemaUrl");
        urlValidationService.validateUrl(normalizedEndpointUrl);
        urlValidationService.validateUrl(normalizedSchemaUrl);

        var request = new GraphqlUrlImportRequest(normalizedEndpointUrl, normalizedSchemaUrl);
        return submit("graphql", "url", () -> engineApiImportAccess.importGraphqlUrl(request));
    }

    private String validateOpenApiTargetOverride(String value) {
        String target = trimToNull(value);
        if (target == null) {
            // No override retains ZAP's definition-derived target resolution. The definition
            // and its references must be trusted; engine egress controls remain necessary.
            return null;
        }

        boolean hasScheme = target.contains("://");
        if (!hasScheme && target.contains("//") && !target.startsWith("//")) {
            // ZAP's lenient target parser treats // as an authority delimiter, even in a path.
            throw new IllegalArgumentException("Invalid hostOverride authority/path syntax");
        }
        String candidate = hasScheme ? target
                : target.startsWith("//") ? "http:" + target : "http://" + target;
        URI uri;
        try {
            uri = URI.create(candidate);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid hostOverride; supply an HTTP(S) target with an explicit host", e);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("hostOverride must include an explicit host; supply a full HTTP(S) target URL instead of a scheme-only or path-only override");
        }
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("hostOverride supports only HTTP and HTTPS");
        }
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getPort() < -1 || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("hostOverride must have a valid port and no user info, query, or fragment");
        }
        urlValidationService.validateUrl(candidate);
        if (!hasScheme) {
            // ZAP inherits HTTP or HTTPS from the definition. Check both possible destinations
            // without substituting the definition download URL for the API's server URL.
            urlValidationService.validateUrl("https:" + uri.getRawSchemeSpecificPart());
        }
        return target;
    }

    public String importGraphqlSchemaFile(
            String endpointUrl,
            String filePath
    ) {
        String normalizedEndpointUrl = requireText(endpointUrl, "endpointUrl");
        String normalizedFilePath = requireText(filePath, "filePath");
        urlValidationService.validateUrl(normalizedEndpointUrl);

        var request = new GraphqlFileImportRequest(normalizedEndpointUrl, normalizedFilePath);
        return submit("graphql", "file", () -> engineApiImportAccess.importGraphqlFile(request));
    }

    public String importSoapWsdlUrl(
            String wsdlUrl
    ) {
        String normalizedWsdlUrl = requireText(wsdlUrl, "wsdlUrl");
        urlValidationService.validateUrl(normalizedWsdlUrl);

        var request = new SoapUrlImportRequest(normalizedWsdlUrl);
        return submit("soap", "url", () -> engineApiImportAccess.importSoapUrl(request));
    }

    public String importSoapWsdlFile(
            String filePath
    ) {
        String normalizedFilePath = requireText(filePath, "filePath");
        var request = new FileOnlyImportRequest(normalizedFilePath);
        return submit("soap", "file", () -> engineApiImportAccess.importSoapFile(request));
    }

    private String requireText(String value, String fieldName) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(fieldName + " cannot be null or blank");
        }
        return value.trim();
    }

    private String trimToNull(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        return value.trim();
    }

    private String submit(String family, String sourceKind, Supplier<ImportResult> dispatch) {
        var attempt = receipts.begin(family, sourceKind);
        ImportResult result;
        try {
            result = dispatch.get();
        } catch (RuntimeException failure) {
            var rejection = ApiImportReceipts.rejection(failure, false);
            String receipt = receipts.finish(attempt, rejection == null ? Outcome.OUTCOME_UNKNOWN : Outcome.FAILED, null);
            if (rejection != null) throw rejection.withReceipt(receipt);
            throw new IllegalStateException(receipt + "\nThe import outcome is unconfirmed. Check before resubmitting.");
        }
        Outcome outcome = ApiImportReceipts.outcome(family, result);
        String receipt = receipts.finish(attempt, outcome, result == null ? null : result.context());
        if ("openapi".equals(family)) return receipt + "\n" + formatOpenApiResponse(result);
        String description = "graphql".equals(family) ? "GraphQL import" : "SOAP/WSDL import";
        String message = switch (outcome) {
            case COMPLETED -> " completed.";
            case PROCESSING -> " accepted for processing. Completion is unconfirmed.";
            default -> " outcome is unconfirmed.";
        };
        return receipt + "\n" + description + message + diagnostics(result);
    }
}
