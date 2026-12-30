package mcp.server.zap.core.service;

import mcp.server.zap.core.gateway.NativeScanLaunch;

import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.gateway.EngineScanExecution;
import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;
import mcp.server.zap.core.gateway.EngineScanExecution.ClientSpiderScanRequest;
import org.springframework.stereotype.Service;

/** Queued Client Spider execution. */
@Service
public class ClientSpiderService {
    private final EngineScanExecution engineScanExecution;
    private final UrlValidationService urlValidationService;
    private final ScanLimitProperties scanLimitProperties;

    public ClientSpiderService(EngineScanExecution engineScanExecution,
                               UrlValidationService urlValidationService,
                               ScanLimitProperties scanLimitProperties) {
        this.engineScanExecution = engineScanExecution;
        this.urlValidationService = urlValidationService;
        this.scanLimitProperties = scanLimitProperties;
    }

    public String startClientSpiderJob(String targetUrl, Integer maxDepth, String contextName, String userName, NativeScanLaunch launch) {
        String normalizedContextName = normalizeOptionalName(contextName);
        String normalizedUserName = normalizeOptionalName(userName);
        if ((normalizedContextName == null) != (normalizedUserName == null)) {
            throw new IllegalArgumentException("contextName and userName must both be provided for an authenticated Client Spider crawl");
        }
        urlValidationService.validateUrl(targetUrl);
        int effectiveMaxDepth = maxDepth == null ? scanLimitProperties.getSpiderMaxDepth() : maxDepth;
        if (effectiveMaxDepth < 0) {
            throw new IllegalArgumentException("maxDepth must be zero (unlimited) or greater");
        }
        int maxDurationMinutes = scanLimitProperties.getMaxSpiderScanDurationInMins();
        if (maxDurationMinutes < 0) {
            throw new IllegalArgumentException("maxSpiderScanDurationInMins must be zero (unlimited) or greater");
        }
        ClientSpiderScanRequest request = new ClientSpiderScanRequest(targetUrl, effectiveMaxDepth, maxDurationMinutes,
                        normalizedContextName, normalizedUserName);
        return launch == NativeScanLaunch.UNTRACKED
                ? engineScanExecution.startClientSpiderScan(request)
                : engineScanExecution.startClientSpiderScan(request, launch);
    }

    public int getClientSpiderProgressPercent(String scanId) {
        return engineScanExecution.readClientSpiderProgressPercent(requireScanId(scanId));
    }

    public int getClientSpiderProgressPercent(String scanId, AcceptanceOrigin origin) {
        return engineScanExecution.readClientSpiderProgressPercent(requireScanId(scanId), origin);
    }

    public void stopClientSpiderJob(String scanId) {
        engineScanExecution.stopClientSpiderScan(requireScanId(scanId));
    }

    public void stopClientSpiderJob(String scanId, AcceptanceOrigin origin) {
        engineScanExecution.stopClientSpiderScan(requireScanId(scanId), origin);
    }

    private String normalizeOptionalName(String name) {
        return name == null || name.isBlank() ? null : name.trim();
    }

    private String requireScanId(String scanId) {
        if (scanId == null || scanId.isBlank()) {
            throw new IllegalArgumentException("scanId cannot be null or blank");
        }
        return scanId.trim();
    }
}
