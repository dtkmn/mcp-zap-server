package mcp.server.zap.core.configuration;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Configuration properties for scan limits and timeouts.
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "zap.scan.limits")
public class ScanLimitProperties {
    public static final int DEFAULT_MAX_SPIDER_SCAN_DURATION_IN_MINS = 15;
    public static final int DEFAULT_SPIDER_MAX_CHILDREN = 1000;

    /**
     * Maximum duration for active scans in minutes. 0 means no limit.
     */
    private int maxActiveScanDurationInMins = 30;

    /**
     * Maximum duration for spider scans in minutes. 0 means no limit.
     */
    private int maxSpiderScanDurationInMins = DEFAULT_MAX_SPIDER_SCAN_DURATION_IN_MINS;

    /**
     * Maximum number of concurrent active scans allowed.
     */
    private int maxConcurrentActiveScans = 3;

    /**
     * Maximum number of concurrent spider scans allowed.
     */
    private int maxConcurrentSpiderScans = 5;

    /**
     * Number of threads per host for active scanning.
     */
    private int threadPerHost = 10;

    /**
     * Maximum number of hosts to scan per active scan. 0 means no limit.
     */
    private int hostPerScan = 5;

    /**
     * Number of threads for spider scanning.
     */
    private int spiderThreadCount = 5;

    /**
     * Maximum depth for HTTP and Client Spider crawls. 0 means unlimited depth.
     */
    private int spiderMaxDepth = 10;

    /**
     * Maximum children per node for HTTP Spider crawls. 0 means no child limit.
     */
    private int spiderMaxChildren = DEFAULT_SPIDER_MAX_CHILDREN;
}
