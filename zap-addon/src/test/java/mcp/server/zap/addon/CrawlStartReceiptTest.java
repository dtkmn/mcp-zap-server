package mcp.server.zap.addon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CrawlStartReceiptTest {
    private static final String INSTANCE_ID = "66a3079e-2efd-4864-8d84-f387ee595bc6";
    private static final String SESSION_ID = "9a53656c-e6cd-4a31-863f-79064cb1f6bd";

    @Test
    void guardedStartRejectsIncompleteOrStaleIdentityBeforeForwarding() {
        for (var request : List.of(
                Map.of("instanceId", INSTANCE_ID),
                Map.of("sessionId", SESSION_ID),
                Map.of("instanceId", "", "sessionId", ""),
                Map.of("instanceId", INSTANCE_ID, "sessionId", SESSION_ID + " "),
                Map.of("instanceId", SESSION_ID, "sessionId", SESSION_ID),
                Map.of("instanceId", INSTANCE_ID, "sessionId", INSTANCE_ID))) {
            assertThrows(IllegalArgumentException.class,
                    () -> StartGuard.forwardedKeys(request, INSTANCE_ID, SESSION_ID));
        }
        var guarded = Map.of("instanceId", INSTANCE_ID, "sessionId", SESSION_ID);
        assertThrows(IllegalArgumentException.class,
                () -> StartGuard.forwardedKeys(guarded, null, SESSION_ID));
    }

    @Test
    void onlyUnguardedOrExactlyMatchingStartsExposeNativeParameters() {
        var legacy = Map.of("contextId", "1", "userId", "7");
        var guarded = Map.of("contextId", "1", "userId", "7", "instanceId", INSTANCE_ID, "sessionId", SESSION_ID);
        for (var request : List.of(legacy, guarded)) {
            assertEquals(Set.of("contextId", "userId"),
                    StartGuard.forwardedKeys(request, INSTANCE_ID, SESSION_ID));
        }
    }

    @Test
    void reportConsentIsConsumedOnlyByManagedActiveStartsAndNeverForwarded() {
        var guarded = Map.of("instanceId", INSTANCE_ID, "sessionId", SESSION_ID,
                "contextId", "1", "preserveReport", "true");
        var unguarded = Map.of("contextId", "1", "preserveReport", "true");
        for (var request : List.of(guarded, unguarded)) {
            assertEquals(Set.of("contextId"), StartGuard.forwardedKeys(request, INSTANCE_ID, SESSION_ID));
            assertFalse(StartGuard.preserveReport(request, false, "ascan"));
            for (var crawler : List.of("spider", "clientSpider", "ajaxSpider")) {
                assertFalse(StartGuard.preserveReport(request, true, crawler));
            }
        }
        assertTrue(StartGuard.preserveReport(guarded, true, "ascan"));
        for (String disabled : List.of("false", "1", "True", "true ", "")) {
            assertFalse(StartGuard.preserveReport(Map.of("preserveReport", disabled), true, "ascan"));
        }
        assertFalse(StartGuard.preserveReport(Map.of(), true, "ascan"));
    }

    @Test
    void permitsOnlySupportedCrawlStartActions() {
        for (String component : List.of("spider", "ajaxSpider")) {
            assertTrue(CrawlStartReceipt.supports(component, "scan"));
            assertTrue(CrawlStartReceipt.supports(component, "scanAsUser"));
        }
        assertTrue(CrawlStartReceipt.supports("clientSpider", "scan"));
        assertFalse(CrawlStartReceipt.supports("clientSpider", "scanAsUser"));
        assertFalse(CrawlStartReceipt.supports("ascan", "scan"));
        assertFalse(CrawlStartReceipt.supports("spider", "stop"));
        assertFalse(CrawlStartReceipt.supports("ajaxSpider", "setOptionBrowserId"));

        assertTrue(CrawlStartReceipt.supportsScan("ascan", "scan"));
        assertTrue(CrawlStartReceipt.supportsScan("ascan", "scanAsUser"));
        assertTrue(CrawlStartReceipt.supportsScan("spider", "scan"));
        assertTrue(CrawlStartReceipt.supportsScan("clientSpider", "scan"));
        assertTrue(CrawlStartReceipt.supportsScan("ajaxSpider", "scan"));
        assertFalse(CrawlStartReceipt.supportsScan("ascan", "stop"));
        assertFalse(CrawlStartReceipt.supportsScan("clientSpider", "scanAsUser"));
    }

    @Test
    void attachesNativeScanIdAndOriginAfterOneDelegation() throws Exception {
        for (String component : List.of("spider", "clientSpider", "ascan")) {
            AtomicInteger calls = new AtomicInteger();
            CrawlStartReceipt receipt = CrawlStartReceipt.capture(
                    component, INSTANCE_ID, SESSION_ID, () -> true, () -> {
                        calls.incrementAndGet();
                        return "7";
                    });

            assertEquals(INSTANCE_ID, receipt.instanceId());
            assertEquals(SESSION_ID, receipt.sessionId());
            assertEquals("7", receipt.result());
            assertEquals("7", receipt.scanId());
            assertEquals(1, calls.get());
        }
    }

    @Test
    void ajaxAcknowledgementDoesNotInventNativeScanId() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CrawlStartReceipt receipt = CrawlStartReceipt.capture(
                "ajaxSpider", INSTANCE_ID, SESSION_ID, () -> true, () -> {
                    calls.incrementAndGet();
                    return "OK";
                });

        assertEquals(INSTANCE_ID, receipt.instanceId());
        assertEquals(SESSION_ID, receipt.sessionId());
        assertEquals("OK", receipt.result());
        assertNull(receipt.scanId());
        assertEquals(1, calls.get());
    }

    @Test
    void missingOrMalformedOriginPreventsDelegation() {
        AtomicInteger calls = new AtomicInteger();
        String[] invalidIds = {null, "", "invalid", "1-1-1-1-1"};
        for (String invalidId : invalidIds) {
            assertThrows(IllegalStateException.class, () -> CrawlStartReceipt.capture(
                    "ajaxSpider", invalidId, SESSION_ID, () -> true, () -> {
                        calls.incrementAndGet();
                        return "OK";
                    }));
            assertThrows(IllegalStateException.class, () -> CrawlStartReceipt.capture(
                    "ajaxSpider", INSTANCE_ID, invalidId, () -> true, () -> {
                        calls.incrementAndGet();
                        return "OK";
                    }));
        }
        assertEquals(0, calls.get());
    }

    @Test
    void sessionAlreadyChangingPreventsDelegation() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> CrawlStartReceipt.capture(
                "spider", INSTANCE_ID, SESSION_ID, () -> false, () -> {
                    calls.incrementAndGet();
                    return "7";
                }));
        assertEquals(0, calls.get());
    }

    @Test
    void sessionChangeDuringDelegationRejectsReceiptWithoutRetry() {
        AtomicBoolean sameSession = new AtomicBoolean(true);
        AtomicInteger calls = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> CrawlStartReceipt.capture(
                "ajaxSpider", INSTANCE_ID, SESSION_ID, sameSession::get, () -> {
                    calls.incrementAndGet();
                    sameSession.set(false);
                    return "OK";
                }));
        assertEquals(1, calls.get());
    }

    @Test
    void delegateFailureIsPreservedWithoutRetry() {
        IOException original = new IOException("delegate rejected the request");
        AtomicInteger calls = new AtomicInteger();
        IOException returned = assertThrows(IOException.class, () -> CrawlStartReceipt.capture(
                "spider", INSTANCE_ID, SESSION_ID, () -> true, () -> {
                    calls.incrementAndGet();
                    throw original;
                }));
        assertSame(original, returned);
        assertEquals(1, calls.get());
    }

    @Test
    void ajaxFailureOrMalformedAcknowledgementDoesNotProduceReceipt() {
        for (String result : new String[] {null, "", "FAIL", "running", "0"}) {
            assertThrows(IllegalStateException.class, () -> CrawlStartReceipt.capture(
                    "ajaxSpider", INSTANCE_ID, SESSION_ID, () -> true, () -> result));
        }
    }

    @Test
    void invalidNativeScanIdDoesNotProduceReceipt() {
        for (String result : new String[] {null, "", "OK", "-1", "01", "7 ", "2147483648"}) {
            assertThrows(IllegalStateException.class, () -> CrawlStartReceipt.capture(
                    "spider", INSTANCE_ID, SESSION_ID, () -> true, () -> result));
        }
    }
}
