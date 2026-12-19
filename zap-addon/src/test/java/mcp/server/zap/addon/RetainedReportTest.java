package mcp.server.zap.addon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RetainedReportTest {
    @TempDir Path directory;

    private Path render(String findings) throws IOException {
        return Files.writeString(directory.resolve("report.json"),
                "{\"scanId\":7,\"findings\":[" + findings + "]}");
    }

    @Test
    void acceptsRegroupedOccurrencesAndPinsTheOriginalBytes() throws Exception {
        Path file = render("""
                {"count":2,"instances":[{"alertId":12},{"alertId":0}]},
                {"count":1,"instances":[{"alertId":5}]}
                """);
        var report = RetainedReport.validate(file, 7, new HashSet<>(Set.of(0, 5, 12)));
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))),
                report.sha256());
    }

    @Test
    void acceptsNoFindingsOnlyWhenZapRecordedNone() throws Exception {
        Path empty = render("");
        RetainedReport.validate(empty, 7, Set.of());
        assertThrows(IOException.class, () -> RetainedReport.validate(empty, 7, new HashSet<>(Set.of(0))));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"count\":2,\"instances\":[{\"alertId\":0},{\"alertId\":1}]}",
            "{\"count\":1,\"instances\":[{\"alertId\":0}]},{\"count\":2,\"instances\":[{\"alertId\":5},{\"alertId\":0}]}",
            "{\"count\":1,\"instances\":[{\"alertId\":0},{\"alertId\":5}]}",
            "{\"count\":3,\"instances\":[{\"alertId\":0},{\"alertId\":5},{}]}"
    })
    void rejectsSubstitutionRepetitionAndInconsistentCounts(String findings) throws Exception {
        Path file = render(findings);
        assertThrows(IOException.class, () -> RetainedReport.validate(file, 7, new HashSet<>(Set.of(0, 5))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"0\"", "0.0", "4294967296", "1,\"alertId\":0"})
    void neverCoercesAnAmbiguousIdToZero(String id) throws Exception {
        Path file = render("{\"count\":1,\"instances\":[{\"alertId\":" + id + "}]}");
        assertThrows(IOException.class, () -> RetainedReport.validate(file, 7, new HashSet<>(Set.of(0))));
    }
}
