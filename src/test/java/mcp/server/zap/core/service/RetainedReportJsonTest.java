package mcp.server.zap.core.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RetainedReportJsonTest {
    private static final String INSTANCE = """
            {"alertId":42,"historyId":9,"sourceHistoryId":-1,"name":"Rule 5","uri":"https://[::1]:8443","risk":2}""";
    private static final String REPORT = """
            {"scanId":7,"findings":[{"ruleId":5,"count":1,"instances":[%s]}]}""".formatted(INSTANCE);
    private static final String SCOPE =
            "Only active findings recorded for this Operation ID. Passive findings and other operations are excluded.";
    private static final String HEADER = """
            {"scanId":7,"schemaVersion":2,"scope":"%s","findings":[""".formatted(SCOPE);
    private static final String GROUP = """
            {"ruleId":6,"ruleName":"Path Traversal","count":1,"instances":[%s]}""".formatted(
            INSTANCE.replace("Rule 5", "Path Traversal"));

    @Test
    void acceptsOnlyTheMatchingCatalogNameOrAnEarlierNumericLabelForEveryOccurrence() {
        String current = HEADER + GROUP + "]}";
        assertThat(matches(current)).isTrue();
        assertThat(matches(HEADER + "]}")).isTrue();
        // Two different alert families may legitimately share a rule.
        assertThat(matches(HEADER + GROUP + "," + GROUP.replace("\"alertId\":42", "\"alertId\":43") + "]}")).isTrue();
        assertThat(matches(current.replace("Path Traversal", "Rule 6"))).isTrue();
        assertThat(matches(current.replace("\"ruleId\":6", "\"ruleId\":999999")
                .replace("Path Traversal", "Rule 999999"))).isTrue();
        assertThat(matches(current.replace("Path Traversal", "HTTP Only Site"))).isFalse();
        assertThat(matches(current.replace("\"name\":\"Path Traversal\"", "\"name\":\"Rule 6\""))).isFalse();
        assertThat(matches(current.replace("Path Traversal", "/account?token=secret"))).isFalse();
        assertThat(matches(current.replace("\"ruleId\":6", "\"ruleId\":999999"))).isFalse();
        assertThat(matches(current.replace("\"ruleName\":\"Path Traversal\",", ""))).isFalse();
        assertThat(matches(current.replace("\"ruleId\":6", "\"ruleId\":6,\"ruleId\":6"))).isFalse();
        assertThat(matches(REPORT.replace("\"ruleId\":5", "\"ruleId\":6").replace("Rule 5", "Path Traversal"))).isFalse();
    }

    @Test
    void rejectsPartialOrForgedScopeEvenWhenTheReportIsEmpty() {
        String empty = HEADER + "]}";
        assertThat(matches(empty.replace(SCOPE, "all results"))).isFalse();
        assertThat(matches(empty.replace("\"scope\":\"" + SCOPE + "\",", ""))).isFalse();
        assertThat(matches(empty.replace("\"schemaVersion\":2,", ""))).isFalse();
        assertThat(matches(empty.replace("\"schemaVersion\":2", "\"schemaVersion\":3"))).isFalse();
        assertThat(matches(empty.replace("\"scope\":", "\"scope\":\"" + SCOPE + "\",\"scope\":"))).isFalse();
        assertThat(matches(empty.replace("\"findings\":", "\"extra\":true,\"findings\":"))).isFalse();
    }

    @Test
    void bindsNativeIdAndExactOccurrenceSetBeforePinning() {
        assertThat(matches(REPORT)).isTrue();
        assertThat(matches(REPORT.replace("\"scanId\":7", "\"scanId\":8"))).isFalse();
        assertThat(matches(REPORT.replace("\"count\":1", "\"count\":2"))).isFalse();
        assertThat(matches(REPORT.replace("\"count\":1", "\"count\":2")
                .replace(INSTANCE, INSTANCE + "," + INSTANCE))).isFalse();
        assertThat(matches(REPORT.replace("\"risk\":2", "\"risk\":2,\"risk\":3"))).isFalse();
        assertThat(matches(REPORT.replace("Rule 5", "Custom label"))).isFalse();
        assertThat(matches(REPORT + "{}")).isFalse();
        assertThat(matches(REPORT.substring(0, REPORT.length() - 1))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://user@example.org", "https://example.org/", "https://example.org?x=1",
            "https://example.org#section", "https://[::1%1]", "file://example.org", "http://example.org:0",
            "https://example.org:65536", "https://example.org/é"})
    void rejectsAnUnexpectedUriBeforeReturningAnyPage(String unsafe) {
        assertThat(matches(REPORT.replace("https://[::1]:8443", unsafe))).isFalse();
    }

    private boolean matches(String json) {
        return RetainedReportJson.matches(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), "7");
    }
}
