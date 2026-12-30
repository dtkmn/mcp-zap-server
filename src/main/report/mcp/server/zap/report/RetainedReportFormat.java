package mcp.server.zap.report;

import java.net.URI;
import java.util.Locale;

/** Closed vocabulary shared by the companion writer and the MCP reader. */
public final class RetainedReportFormat {
    public static final int SCHEMA_VERSION = 2;
    public static final String SCOPE =
            "Only active findings recorded for this Operation ID. Passive findings and other operations are excluded.";

    private RetainedReportFormat() {}

    /** Keep only the HTTP(S) origin, even when exporting from an older companion template. */
    public static String origin(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        try {
            URI uri = URI.create(raw);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            int port = uri.getPort();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    || host == null || host.contains("%") || host.length() > 253 || port == 0 || port > 65535) {
                return "";
            }
            return scheme.toLowerCase(Locale.ROOT) + "://" + host.toLowerCase(Locale.ROOT)
                    + (port < 0 ? "" : ":" + port);
        } catch (IllegalArgumentException malformed) {
            return "";
        }
    }

    /**
     * English rule titles from ZAP's ascanrules 84 release (rule IDs and Messages.properties).
     * An alert's own title can contain target data. Never use it as a rule name.
     * Keep published labels stable within this schema and ASCII for byte-range paging.
     */
    public static String ruleName(int ruleId) {
        return switch (ruleId) {
            case 0 -> "Directory Browsing";
            case 6 -> "Path Traversal";
            case 7 -> "Remote File Inclusion";
            case 10045 -> "Source Code Disclosure - /WEB-INF Folder";
            case 10047 -> "HTTPS Content Available via HTTP";
            case 10048 -> "Remote Code Execution - Shell Shock";
            case 10058 -> "GET for POST";
            case 10104 -> "User Agent Fuzzer";
            case 10106 -> "HTTP Only Site";
            case 20015 -> "Heartbleed OpenSSL Vulnerability";
            case 20017 -> "Source Code Disclosure - CVE-2012-1823";
            case 20018 -> "Remote Code Execution - CVE-2012-1823";
            case 20019 -> "External Redirect";
            case 30001 -> "Buffer Overflow";
            case 30002 -> "Format String Error";
            case 40003 -> "CRLF Injection";
            case 40008 -> "Parameter Tampering";
            case 40009 -> "Server Side Include";
            case 40012 -> "Cross Site Scripting (Reflected)";
            case 40014 -> "Cross Site Scripting (Persistent)";
            case 40016 -> "Cross Site Scripting (Persistent) - Prime";
            case 40017 -> "Cross Site Scripting (Persistent) - Spider";
            case 40018 -> "SQL Injection";
            case 40019 -> "SQL Injection - MySQL (Time Based)";
            case 40020 -> "SQL Injection - Hypersonic SQL (Time Based)";
            case 40021 -> "SQL Injection - Oracle (Time Based)";
            case 40022 -> "SQL Injection - PostgreSQL (Time Based)";
            case 40027 -> "SQL Injection - MsSQL (Time Based)";
            case 40028 -> "ELMAH Information Leak";
            case 40029 -> "Trace.axd Information Leak";
            case 40032 -> ".htaccess Information Leak";
            case 40034 -> ".env Information Leak";
            case 40035 -> "Hidden File Finder";
            case 40042 -> "Spring Actuator Information Leak";
            case 40043 -> "Log4Shell";
            case 40044 -> "Exponential Entity Expansion (Billion Laughs Attack)";
            case 40045 -> "Spring4Shell";
            case 40048 -> "Remote Code Execution (React2Shell)";
            case 90017 -> "XSLT Injection";
            case 90019 -> "Server Side Code Injection";
            case 90020 -> "Remote OS Command Injection";
            case 90021 -> "XPath Injection";
            case 90023 -> "XML External Entity Attack";
            case 90024 -> "Generic Padding Oracle";
            case 90034 -> "Cloud Metadata Potentially Exposed";
            case 90035 -> "Server Side Template Injection";
            case 90036 -> "Server Side Template Injection (Blind)";
            case 90037 -> "Remote OS Command Injection (Time Based)";
            default -> "Rule " + ruleId;
        };
    }
}
