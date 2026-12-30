package mcp.server.zap.addon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StoredReportTest {
    private static final String HEADER = """
            {"scanId":7,"schemaVersion":2,"scope":"Only active findings recorded for this Operation ID. \
            Passive findings and other operations are excluded.","findings":""";

    @Test
    void keepsCatalogNamesAndNumericFallbackWithoutCredentialsPathsOrTargetLabels() throws Exception {
        var known = new StoredReport.Occurrence(42, 5, -1,
                "HTTPS://user:pass@EXAMPLE.org:8443/token/secret?q=%22name%22#y", 2);
        var custom = new StoredReport.Occurrence(43, 6, 5, "https://example.org/secret", 1);
        var report = new StoredReport(7, List.of(new StoredReport.Finding(6, List.of(known)),
                new StoredReport.Finding(999999, List.of(custom))), new HashSet<>(Set.of(42, 43)));
        String expected = HEADER + """
                [{"ruleId":6,"ruleName":"Path Traversal","count":1,"instances":[\
                {"alertId":42,"historyId":5,"sourceHistoryId":-1,"name":"Path Traversal","uri":"https://example.org:8443","risk":2}]},\
                {"ruleId":999999,"ruleName":"Rule 999999","count":1,"instances":[\
                {"alertId":43,"historyId":6,"sourceHistoryId":5,"name":"Rule 999999","uri":"https://example.org","risk":1}]}]}""";
        assertEquals(expected, new String(report.openStream().readAllBytes(), StandardCharsets.UTF_8));
        assertEquals(expected.length(), report.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:///private/file", "not a URI?key=secret", "https://[fe80::1%25zone]/",
            "/relative/path", "http://bad_host", "https://example.org:99999", "https:opaque"})
    void neverFallsBackToOriginalTextForInvalidOrigins(String uri) {
        assertEquals("", new StoredReport.Occurrence(0, -1, -1, uri, 0).uri());
    }

    @Test
    void rejectsUnrelatedDuplicateAndMissingOccurrencesEvenAfterProjection() throws Exception {
        var item = new StoredReport.Occurrence(42, 5, -1, "https://example.org/", 2);
        var finding = new StoredReport.Finding(1, List.of(item));
        assertThrows(IOException.class, () -> new StoredReport(7, List.of(finding), new HashSet<>(Set.of(43))));
        assertThrows(IOException.class,
                () -> new StoredReport(7, List.of(finding, finding), new HashSet<>(Set.of(42))));
        assertThrows(IOException.class, () -> new StoredReport(7, List.of(), new HashSet<>(Set.of(42))));
        var empty = new StoredReport(7, List.of(), Set.of());
        assertEquals(HEADER + "[]}",
                new String(empty.openStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    @Test
    void failsWhileWritingAnOversizedProjectionBeforeSubmittingOrCopyingIt() {
        var item = new StoredReport.Occurrence(42, 5, -1, "https://" + "a".repeat(60) + ".example.org/", 2);
        var oversized = new StoredReport.Finding(1, Collections.nCopies(400_000, item));
        assertThrows(StoredReport.TooLarge.class,
                () -> new StoredReport(7, List.of(oversized), new HashSet<>(Set.of(42))));
    }
}
