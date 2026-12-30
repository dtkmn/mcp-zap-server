package mcp.server.zap.addon;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import mcp.server.zap.report.RetainedReportFormat;

/** The checksum binds MCP's copy to the exact bytes checked against ZAP's saved occurrences. */
record RetainedReport(Path file, String sha256) {
    static final long MAX_BYTES = 50L * 1024 * 1024;
    private static final JsonFactory JSON = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxDocumentLength(MAX_BYTES).maxNestingDepth(8).maxNumberLength(10).build())
            .build();

    static RetainedReport validate(Path file, int scanId, Set<Integer> remaining) throws IOException {
        require(Files.size(file) <= MAX_BYTES);
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
        try (var input = new DigestInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS), digest)) {
            validate(input, scanId, remaining, false);
        }
        return new RetainedReport(file, HexFormat.of().formatHex(digest.digest()));
    }

    static void validateStored(InputStream input, int scanId, Set<Integer> remaining) throws IOException {
        validate(input, scanId, remaining, true);
    }

    private static void validate(InputStream input, int scanId, Set<Integer> remaining, boolean stored)
            throws IOException {
        try (var json = JSON.createParser(input)) {
            require(json.nextToken() == JsonToken.START_OBJECT);
            boolean scan = false;
            boolean findings = false;
            boolean version = false;
            boolean scope = false;
            while (json.nextToken() != JsonToken.END_OBJECT) {
                switch (json.currentName()) {
                    case "scanId" -> scan = integer(json) == scanId;
                    case "schemaVersion" -> {
                        require(stored && integer(json) == RetainedReportFormat.SCHEMA_VERSION);
                        version = true;
                    }
                    case "scope" -> {
                        require(stored && json.nextToken() == JsonToken.VALUE_STRING
                                && RetainedReportFormat.SCOPE.equals(json.getText()));
                        scope = true;
                    }
                    case "findings" -> {
                        require(json.nextToken() == JsonToken.START_ARRAY);
                        while (json.nextToken() != JsonToken.END_ARRAY) {
                            finding(json, remaining);
                        }
                        findings = true;
                    }
                    default -> throw new IOException("Unexpected retained report field");
                }
            }
            require(!stored || (version && scope));
            require(scan && findings && remaining.isEmpty() && json.nextToken() == null);
        }
    }

    private static void finding(JsonParser json, Set<Integer> remaining) throws IOException {
        require(json.currentToken() == JsonToken.START_OBJECT);
        int count = -1;
        int instances = 0;
        while (json.nextToken() != JsonToken.END_OBJECT) {
            switch (json.currentName()) {
                case "count" -> count = integer(json);
                case "instances" -> {
                    require(json.nextToken() == JsonToken.START_ARRAY);
                    while (json.nextToken() != JsonToken.END_ARRAY) {
                        // A repeated ID and an ID from another run both fail removal.
                        require(remaining.remove(alertId(json)));
                        instances++;
                    }
                }
                default -> skipValue(json);
            }
        }
        require(count > 0 && count == instances);
    }

    private static int alertId(JsonParser json) throws IOException {
        require(json.currentToken() == JsonToken.START_OBJECT);
        int id = -1;
        while (json.nextToken() != JsonToken.END_OBJECT) {
            if ("alertId".equals(json.currentName())) {
                id = integer(json);
            } else {
                skipValue(json);
            }
        }
        require(id >= 0);
        return id;
    }

    private static int integer(JsonParser json) throws IOException {
        require(json.nextToken() == JsonToken.VALUE_NUMBER_INT && !json.getText().startsWith("-"));
        return json.getIntValue();
    }

    private static void skipValue(JsonParser json) throws IOException {
        json.nextToken();
        json.skipChildren();
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("Retained report does not match the completed scan");
    }
}
