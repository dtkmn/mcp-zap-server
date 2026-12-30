package mcp.server.zap.addon;

import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Identity attached to the successful result of one local crawl-start call. */
record CrawlStartReceipt(String instanceId, String sessionId, String result, String scanId) {
    @FunctionalInterface
    interface Start<E extends Exception> {
        String call() throws E;
    }

    static boolean supports(String component, String action) {
        return switch (component) {
            case "spider", "ajaxSpider" -> "scan".equals(action) || "scanAsUser".equals(action);
            case "clientSpider" -> "scan".equals(action);
            default -> false;
        };
    }

    static boolean supportsScan(String component, String action) {
        if ("ascan".equals(component)) {
            return "scan".equals(action) || "scanAsUser".equals(action);
        }
        return supports(component, action);
    }

    static <E extends Exception> CrawlStartReceipt capture(
            String component, String instanceId, String sessionId,
            BooleanSupplier sameSession, Start<E> start) throws E {
        requireUuid(instanceId);
        requireUuid(sessionId);
        if (!sameSession.getAsBoolean()) {
            throw new IllegalStateException("Crawl session is changing");
        }
        String result = start.call();
        if (!sameSession.getAsBoolean()) {
            throw new IllegalStateException("Crawl acceptance session changed");
        }
        if ("ajaxSpider".equals(component)) {
            if (!"OK".equalsIgnoreCase(result)) {
                throw new IllegalStateException("Crawl acceptance was not acknowledged");
            }
            return new CrawlStartReceipt(instanceId, sessionId, result, null);
        }
        int nativeId;
        try {
            nativeId = Integer.parseInt(result);
        } catch (NumberFormatException invalid) {
            throw new IllegalStateException("Crawl returned an invalid scan identifier", invalid);
        }
        if (nativeId < 0 || !Integer.toString(nativeId).equals(result)) {
            throw new IllegalStateException("Crawl returned an invalid scan identifier");
        }
        return new CrawlStartReceipt(instanceId, sessionId, result, result);
    }

    private static void requireUuid(String value) {
        try {
            if (value == null || !UUID.fromString(value).toString().equals(value)) {
                throw new IllegalArgumentException("Invalid origin identifier");
            }
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("Crawl origin identity is unavailable", invalid);
        }
    }
}
