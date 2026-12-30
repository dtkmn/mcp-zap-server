package mcp.server.zap.core.history;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ExternalObservationStoreTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String RUN = "2cc2df52-edcb-4b0a-9629-6c4cbd559d9e";
    private static final String OTHER = "41facd58-d932-4427-9100-8d4b05b0b3ef";
    private static final String OWNER = "client-a";
    private static final String WORKSPACE = "workspace-a";

    @TempDir
    Path directory;
    private ExternalObservationStore reader;

    @BeforeEach
    void setUp() {
        reader = new ExternalObservationStore(directory);
    }

    @Test
    void readersSeeNewSnapshotsAndDistinguishRunsWithTheSameNativeId() throws Exception {
        ExternalObservationStore otherReader = new ExternalObservationStore(directory);
        ObjectNode record = manifest(RUN);
        save(record);
        save(manifest(OTHER).put("instanceId", "second").put("sessionId", "other").put("status", "finished"));
        JsonNode result = JSON.readTree(otherReader.status(RUN, OWNER, WORKSPACE));
        assertThat(result.get("ok").asBoolean()).isTrue();
        assertThat(result.get("runId").asString()).isEqualTo(RUN);
        assertThat(result.get("instanceId").asString()).isEqualTo("first");
        assertThat(result.get("sessionId").asString()).isEqualTo("session");
        assertThat(result.get("nativeId").asString()).isEqualTo("7");
        assertThat(result.get("status").asString()).isEqualTo("working");
        assertThat(result.get("observedAt").asString()).isEqualTo("2026-03-01T12:00:00Z");
        assertThat(result.get("hasReport").asBoolean()).isFalse();
        assertThat(result.propertyNames()).doesNotContain("owner", "workspace", "reportSha256", "reportSize");
        assertError(otherReader.report(RUN, OWNER, WORKSPACE, null, null), "NO_REPORT");

        save(record.put("status", "stopped").put("observedAt", "2026-03-01T12:01:00.123456Z"));
        assertThat(JSON.readTree(reader.status(RUN, OWNER, WORKSPACE)).get("status").asString()).isEqualTo("stopped");
        assertThat(otherReader.status(RUN, OWNER, WORKSPACE)).isEqualTo(reader.status(RUN, OWNER, WORKSPACE));
        assertThat(JSON.readTree(reader.status(OTHER, OWNER, WORKSPACE)).get("status").asString()).isEqualTo("finished");
    }

    @Test
    void missingForeignAndInvalidIdentifiersAreIndistinguishableBeforeRangeChecks() throws Exception {
        attach(new byte[]{1, 2, 3});
        String missing = reader.status(OTHER, OWNER, WORKSPACE);
        assertError(missing, "NOT_FOUND");
        assertThat(reader.status(RUN, "other", WORKSPACE)).isEqualTo(missing);
        assertThat(reader.status(RUN, OWNER, "other")).isEqualTo(missing);
        assertThat(reader.report(RUN, "other", WORKSPACE, 0, 1)).isEqualTo(missing);
        assertThat(reader.report(RUN, OWNER, "other", -1, 0)).isEqualTo(missing);
        assertThat(reader.status(RUN, null, WORKSPACE)).isEqualTo(missing);
        assertThat(reader.status(RUN, OWNER, " ")).isEqualTo(missing);
        assertThat(reader.status(null, OWNER, WORKSPACE)).isEqualTo(missing);
        for (String id : List.of("7", "../" + RUN, RUN.toUpperCase(Locale.ROOT), "1-2-3-4-5")) {
            assertThat(reader.report(id, OWNER, WORKSPACE, null, null)).isEqualTo(missing);
        }
        Files.writeString(directory.resolve(RUN + ".json"), manifest(OTHER).toString());
        assertThat(reader.status(RUN, OWNER, WORKSPACE)).isEqualTo(missing);
    }

    @Test
    void bytePagesCanResumeOnAnotherReaderWithoutInterpretingTheContent() throws Exception {
        byte[] bytes = new byte[4096 + 16384];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) i;
        }
        attach(bytes);
        JsonNode first = JSON.readTree(reader.report(RUN, OWNER, WORKSPACE, null, null));
        assertThat(first.propertyNames()).doesNotContain("status", "observedAt", "hasReport");
        assertThat(JSON.readTree(reader.status(RUN, OWNER, WORKSPACE)).propertyNames())
                .contains("hasReport").doesNotContain("reportSha256", "reportSize");
        assertThat(first.get("reportSize").asInt()).isEqualTo(bytes.length);
        assertThat(first.get("reportSha256").asString()).isEqualTo(sha256(bytes));
        assertThat(first.get("offset").asInt()).isZero();
        assertThat(first.get("bytesReturned").asInt()).isEqualTo(4096);
        assertThat(first.get("nextOffset").asInt()).isEqualTo(4096);
        assertThat(first.get("endOfFile").asBoolean()).isFalse();
        assertThat(content(first)).isEqualTo(Arrays.copyOf(bytes, 4096));

        ExternalObservationStore otherReader = new ExternalObservationStore(directory);
        JsonNode last = JSON.readTree(otherReader.report(RUN, OWNER, WORKSPACE, first.get("nextOffset").asInt(), 16384));
        assertThat(last.get("reportSha256")).isEqualTo(first.get("reportSha256"));
        assertThat(last.get("offset").asInt()).isEqualTo(4096);
        assertThat(last.get("endOfFile").asBoolean()).isTrue();
        assertThat(last.get("nextOffset").isNull()).isTrue();
        assertThat(content(last)).isEqualTo(Arrays.copyOfRange(bytes, 4096, bytes.length));
    }

    @Test
    void emptyAttachmentIsACompletePage() throws Exception {
        attach(new byte[0]);
        JsonNode page = JSON.readTree(reader.report(RUN, OWNER, WORKSPACE, 0, 1));
        assertThat(page.get("endOfFile").asBoolean()).isTrue();
        assertThat(page.get("nextOffset").isNull()).isTrue();
        assertThat(content(page)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"-1,1", "4,1", "0,0", "0,16385", "2147483647,2147483647"})
    void rejectsInvalidByteRanges(int offset, int limit) throws Exception {
        attach(new byte[]{1, 2, 3});
        assertError(reader.report(RUN, OWNER, WORKSPACE, offset, limit), "INVALID_RANGE");
    }

    @Test
    void verifiesBothSidesOfThePageAndNeverReturnsPartialDataOnFailure() throws Exception {
        Path file = attach(new byte[]{1, 2, 3});
        for (byte[] corrupt : List.of(new byte[]{0, 2, 3}, new byte[]{1, 2, 4},
                new byte[]{1, 2}, new byte[]{1, 2, 3, 4})) {
            Files.write(file, corrupt);
            assertError(reader.report(RUN, OWNER, WORKSPACE, 1, 1), "REPORT_UNAVAILABLE");
        }
        Files.delete(file);
        assertError(reader.report(RUN, OWNER, WORKSPACE, 1, 1), "REPORT_UNAVAILABLE");
        assertThat(JSON.readTree(reader.status(RUN, OWNER, WORKSPACE)).get("hasReport").asBoolean()).isTrue();
        Files.createDirectory(file);
        assertError(reader.report(RUN, OWNER, WORKSPACE, 1, 1), "REPORT_UNAVAILABLE");
    }

    @Test
    void rejectsLinksEvenWhenTheyPointToValidSnapshotData() throws Exception {
        Path report = attach(new byte[]{1, 2, 3});
        Path target = Files.move(report, directory.resolve("original"));
        Files.createSymbolicLink(report, target);
        assertError(reader.report(RUN, OWNER, WORKSPACE, 0, 1), "REPORT_UNAVAILABLE");

        Path record = directory.resolve(RUN + ".json");
        Path saved = Files.move(record, directory.resolve("saved"));
        Files.createSymbolicLink(record, saved);
        assertError(reader.status(RUN, OWNER, WORKSPACE), "NOT_FOUND");
    }

    @Test
    void rejectsMultipleLinksOnUnixLikeThePublisher() throws Exception {
        assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("unix"));
        Path report = attach(new byte[]{1, 2, 3});
        Files.createLink(directory.resolve("other-report"), report);
        assertError(reader.report(RUN, OWNER, WORKSPACE, null, null), "REPORT_UNAVAILABLE");
        Files.createLink(directory.resolve("other-manifest"), directory.resolve(RUN + ".json"));
        assertError(reader.status(RUN, OWNER, WORKSPACE), "NOT_FOUND");
    }

    @Test
    void missingStorageIsDistinctFromAMissingRun() {
        ExternalObservationStore absent = new ExternalObservationStore(directory.resolve("absent"));
        assertError(absent.status(RUN, OWNER, WORKSPACE), "STORAGE_UNAVAILABLE");
        assertError(reader.status(RUN, OWNER, WORKSPACE), "NOT_FOUND");
    }

    @Test
    void failsClosedOnMalformedOrOversizedManifests() throws IOException {
        String json = manifest(RUN).toString();
        Files.write(directory.resolve(RUN + ".json"), json.getBytes(StandardCharsets.UTF_16));
        assertError(reader.status(RUN, OWNER, WORKSPACE), "NOT_FOUND");
        for (String bad : List.of("", json + " {}", json + " ".repeat(16384),
                json.replace("{", "{\"owner\":\"other\","),
                manifest(RUN).put("schemaVersion", "1").toString(),
                manifest(RUN).put("nativeId", 7).toString(),
                manifest(RUN).put("status", "ø".repeat(129)).toString(),
                manifest(RUN).put("instanceId", " first").toString(),
                manifest(RUN).put("sessionId", "bad\nvalue").toString(),
                manifest(RUN).put("observedAt", "2026-02-31T12:00:00Z").toString(),
                manifest(RUN).put("observedAt", "2026-03-01T12:00:00+01:00").toString(),
                manifest(RUN).put("reportSize", 1).toString(),
                manifest(RUN).put("reportSha256", "a".repeat(64)).toString(),
                manifest(RUN).put("reportSha256", "A".repeat(64)).put("reportSize", 0).toString(),
                manifest(RUN).put("reportSha256", "a".repeat(64)).put("reportSize", 8388609).toString(),
                manifest(RUN).put("reportSha256", "a".repeat(64)).put("reportSize", 0.5).toString())) {
            Files.writeString(directory.resolve(RUN + ".json"), bad);
            assertError(reader.status(RUN, OWNER, WORKSPACE), "NOT_FOUND");
        }
    }

    private static ObjectNode manifest(String runId) {
        return JSON.createObjectNode().put("schemaVersion", 1).put("runId", runId)
                .put("owner", OWNER).put("workspace", WORKSPACE)
                .put("instanceId", "first").put("sessionId", "session").put("nativeId", "7")
                .put("status", "working").put("observedAt", "2026-03-01T12:00:00Z");
    }

    private void save(ObjectNode manifest) throws IOException {
        Files.writeString(directory.resolve(manifest.get("runId").asString() + ".json"), manifest.toString());
    }

    private Path attach(byte[] bytes) throws Exception {
        String hash = sha256(bytes);
        Path file = Files.write(directory.resolve(RUN + "-" + hash + ".report"), bytes);
        save(manifest(RUN).put("reportSha256", hash).put("reportSize", bytes.length));
        return file;
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static byte[] content(JsonNode node) {
        return Base64.getDecoder().decode(node.get("contentBase64").asString());
    }

    private static void assertError(String response, String code) {
        assertThat(JSON.readTree(response)).isEqualTo(JSON.createObjectNode().put("ok", false).put("error", code));
    }
}
