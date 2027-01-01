package mcp.server.zap.core.gateway;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.exception.ZapApiException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.zaproxy.clientapi.core.ApiResponse;
import org.zaproxy.clientapi.core.ApiResponseElement;
import org.zaproxy.clientapi.core.ApiResponseList;
import org.zaproxy.clientapi.core.ApiResponseSet;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.core.ClientApiException;

/**
 * ZAP-backed implementation of the gateway report access boundary.
 */
@Slf4j
@Component
public class ZapEngineReportAccess implements EngineReportAccess {

    private static final String PARAM_SESSION_ID = "sessionId";
    static final String OBSERVATION_PROBE = "observationProbe";

    private final ZapInstanceRouter router;

    @Autowired
    public ZapEngineReportAccess(ZapInstanceRouter router) {
        this.router = router;
    }

    public ZapEngineReportAccess(ClientApi zap) {
        this(ZapInstanceRouter.single(zap));
    }

    @Override
    public boolean requiresAcceptedOrigin() {
        return router.isMultiInstance();
    }

    @Override
    public UUID reportSession() {
        var primary = router.verifiedPrimary();
        if (primary.context() != null) return primary.context().sessionId();
        return UUID.fromString(companion(primary.client(), "reportSession", Map.of()));
    }

    @Override
    public ReportContext reportContext() {
        var primary = router.verifiedPrimary();
        if (primary.context() != null) return primary.context();
        try {
            return ZapInstanceRouter.readContext(primary.client());
        } catch (ClientApiException failure) {
            // Only fall back when talking to an older 0.2.0 companion that lacks reportContext.
            if (isBadAction(failure)) {
                return new ReportContext(null, reportSession());
            }
            throw new ZapApiException("Retained report unavailable for this ZAP session", failure);
        }
    }

    @Override
    public boolean probeObservationWriter(ReportContext expected, UUID challenge) {
        var route = router.verifiedPrimary();
        if (route.context() != null) expected.requireDestination(route.context());
        var params = Map.of("instanceId", expected.instanceId().toString(),
                PARAM_SESSION_ID, expected.sessionId().toString(), "challenge", challenge.toString());
        try {
            ApiResponse response = route.client().callApi("POST", "mcpzap", "action", OBSERVATION_PROBE, params);
            return response instanceof ApiResponseSet set && OBSERVATION_PROBE.equals(set.getName())
                    && "1".equals(set.getStringValue("version"))
                    && params.entrySet().stream().allMatch(e -> e.getValue().equals(set.getStringValue(e.getKey())));
        } catch (ClientApiException failure) {
            return false;
        }
    }

    @Override
    public String exportRetainedReport(UUID sessionId, String scanId, UUID requestId) {
        ClientApi owner = router.clientForRetainedReport(null, sessionId);
        return companion(owner, "retainedReportV2", Map.of(PARAM_SESSION_ID, sessionId.toString(),
                "scanId", scanId, "requestId", requestId.toString()));
    }

    @Override
    public String exportRetainedReport(UUID instanceId, UUID sessionId, String scanId, UUID requestId) {
        if (instanceId == null) {
            return exportRetainedReport(sessionId, scanId, requestId);
        }
        ClientApi targetZap = router.clientForRetainedReport(instanceId, sessionId);
        return companion(targetZap, "retainedReportV3", Map.of("instanceId", instanceId.toString(),
                PARAM_SESSION_ID, sessionId.toString(), "scanId", scanId, "requestId", requestId.toString()));
    }

    private static boolean isBadAction(ClientApiException failure) {
        return "bad_action".equalsIgnoreCase(failure.getCode());
    }

    private String companion(ClientApi targetZap, String action, Map<String, String> arguments) {
        try {
            ApiResponse response = targetZap.callApi("POST", "mcpzap", "action", action, arguments);
            // ZAP names the XML response root after the requested action.
            if (response instanceof ApiResponseElement element && action.equals(element.getName())) {
                return element.getValue();
            }
            throw new IllegalStateException("Invalid response from the report companion");
        } catch (ClientApiException failure) {
            throw new ZapApiException("Retained report unavailable for this ZAP session", failure);
        }
    }

    @Override
    public List<String> listReportTemplates() {
        ClientApi zap = router.verifiedPrimary().client();
        try {
            ApiResponse raw = zap.reports.templates();
            if (!(raw instanceof ApiResponseList list)) {
                throw new IllegalStateException("Getting report templates failed: " + raw);
            }
            List<String> templates = new ArrayList<>();
            for (ApiResponse item : list.getItems()) {
                templates.add(item.toString());
            }
            return List.copyOf(templates);
        } catch (ClientApiException e) {
            log.error("Error getting report templates: {}", e.getMessage(), e);
            throw new ZapApiException("Error getting report templates: " + e.getMessage(), e);
        }
    }

    @Override
    public String generateReport(ReportGenerationRequest request) {
        return generateReport(router.verifiedPrimary().client(), request, request.contexts(), request.sites());
    }

    @Override
    public String generateScopedReport(ReportGenerationRequest request) {
        List<URI> scopes = Arrays.stream(request.sites().split("\\|", -1)).map(URI::create).toList();
        if (scopes.stream().noneMatch(scope -> scope.getRawPath().equals("/"))) {
            return generateReport(request);
        }
        if (!request.contexts().isBlank()) {
            throw new IllegalArgumentException("Target-scoped reports use their own isolated report context");
        }
        var primary = router.verifiedPrimary();
        ClientApi zap = primary.client();
        String contextName = "mcp-report-" + UUID.randomUUID();
        boolean created = false;
        Throwable failure = null;
        ZapApiException cleanupFailure = null;
        String reportPath;
        try {
            zap.context.newContext(contextName);
            created = true;
            // A new ZAP context defaults to in-scope. Keep report selection from changing scan scope.
            primary.verifyBeforeDispatch();
            zap.context.setContextInScope(contextName, "false");
            for (URI scope : scopes) {
                primary.verifyBeforeDispatch();
                zap.context.includeInContext(contextName, reportScopeRegex(scope));
            }
            // Native report filters use raw startsWith in both alert selection and site grouping.
            // The context enforces exact origins while a bare root also admits empty-path alerts.
            String engineSites = String.join("|", scopes.stream().map(scope -> {
                String site = scope.toString();
                return scope.getRawPath().equals("/") ? site.substring(0, site.length() - 1) : site;
            }).toList());
            primary.verifyBeforeDispatch();
            reportPath = generateReport(zap, request, contextName, engineSites);
        } catch (ClientApiException e) {
            ZapApiException wrapped = new ZapApiException("Error preparing target-scoped ZAP report", e);
            failure = wrapped;
            throw wrapped;
        } catch (RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            if (created) {
                try {
                    primary.verifyBeforeDispatch();
                    zap.context.removeContext(contextName);
                } catch (ClientApiException | ZapApiException | EngineBusyException e) {
                    ZapApiException cleanup = new ZapApiException("Error removing target-scoped report context", e);
                    if (failure != null) {
                        failure.addSuppressed(cleanup);
                    } else {
                        cleanupFailure = cleanup;
                    }
                }
            }
        }
        if (cleanupFailure != null) {
            throw cleanupFailure;
        }
        return reportPath;
    }

    private String reportScopeRegex(URI scope) {
        String authority = Pattern.quote(scope.getScheme() + "://" + scope.getHost());
        int defaultPort = scope.getScheme().equals("https") ? 443 : 80;
        String port = scope.getPort() == -1
                ? "(?::" + defaultPort + ")?"
                : ":" + scope.getPort();
        // ZAP compiles context includes case-insensitively; URL paths remain case-sensitive.
        String path = scope.getRawPath().equals("/") ? "(?:[/?#].*)?"
                : "(?-i:" + Pattern.quote(scope.getRawPath()) + ").*";
        return "\\A(?i:" + authority + ")" + port + path + "\\z";
    }

    private String generateReport(ClientApi zap, ReportGenerationRequest request, String contexts, String sites) {
        try {
            ApiResponse raw = zap.reports.generate(
                    request.title(),
                    request.template(),
                    request.theme(),
                    request.description(),
                    contexts,
                    sites,
                    request.sections(),
                    request.includedConfidences(),
                    request.includedRisks(),
                    request.reportFileName(),
                    request.reportFileNamePattern(),
                    request.reportDirectory(),
                    request.display()
            );
            if (!(raw instanceof ApiResponseElement element)) {
                throw new IllegalStateException("Report generation failed: " + raw);
            }
            return element.getValue();
        } catch (ClientApiException e) {
            log.error("Error generating ZAP report: {}", e.getMessage(), e);
            throw new ZapApiException("Error generating ZAP report: " + e.getMessage(), e);
        }
    }
}
