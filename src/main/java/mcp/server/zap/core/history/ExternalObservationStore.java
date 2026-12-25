package mcp.server.zap.core.history;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Reads recorded snapshots from a flat directory writable only by trusted publishers. */
public final class ExternalObservationStore {
    private static final int MAX_MANIFEST_BYTES = 16 * 1024;
    private static final int MAX_REPORT_BYTES = 8 * 1024 * 1024;
    private static final int MAX_PAGE_BYTES = 16 * 1024;
    private static final Pattern RUN_ID = Pattern.compile("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern UTC = Pattern.compile(
            "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,6})?Z");
    private static final Set<String> FIELDS = Set.of("schemaVersion", "runId", "owner", "workspace",
            "instanceId", "sessionId", "nativeId", "status", "observedAt", "reportSha256", "reportSize");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final Path directory;

    public ExternalObservationStore(Path directory) {
        this.directory = directory.toAbsolutePath().normalize();
    }

    public String status(String runId, String owner, String workspace) {
        return read(runId, owner, workspace, null);
    }

    public String report(String runId, String owner, String workspace, Integer offset, Integer limit) {
        return read(runId, owner, workspace, new Page(offset == null ? 0 : offset, limit == null ? 4096 : limit));
    }

    private String read(String runId, String owner, String workspace, Page page) {
        if (runId == null || !RUN_ID.matcher(runId).matches() || !validLabel(owner) || !validLabel(workspace)) {
            return error("NOT_FOUND");
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(directory) || !Files.isExecutable(directory)) {
            return error("STORAGE_UNAVAILABLE");
        }
        ObjectNode view;
        try (InputStream input = openRegularFile(directory.resolve(runId + ".json"), MAX_MANIFEST_BYTES)) {
            byte[] bytes = input.readNBytes(MAX_MANIFEST_BYTES + 1);
            if (bytes.length > MAX_MANIFEST_BYTES) {
                return error("NOT_FOUND");
            }
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            view = authorizedView(JSON.readTree(json), runId, owner, workspace, page != null);
        } catch (IOException | JacksonException | DateTimeParseException e) {
            return error("NOT_FOUND");
        }
        if (view == null) {
            return error("NOT_FOUND");
        }
        if (page == null) {
            return view.toString();
        }
        if (!view.has("reportSha256")) {
            return error("NO_REPORT");
        }
        int size = view.get("reportSize").intValue();
        if (page.offset < 0 || page.offset > size || page.limit < 1 || page.limit > MAX_PAGE_BYTES) {
            return error("INVALID_RANGE");
        }
        String sha256 = view.get("reportSha256").asString();
        Path report = directory.resolve(runId + "-" + sha256 + ".report");
        try {
            byte[] content = verifiedPage(report, sha256, size, page);
            int end = page.offset + content.length;
            return view.put("offset", page.offset)
                    .put("bytesReturned", content.length)
                    .put("contentBase64", Base64.getEncoder().encodeToString(content))
                    .put("nextOffset", end == size ? null : end)
                    .put("endOfFile", end == size)
                    .toString();
        } catch (IOException | NoSuchAlgorithmException e) {
            return error("REPORT_UNAVAILABLE");
        }
    }

    private static ObjectNode authorizedView(JsonNode manifest, String runId, String owner, String workspace,
                                             boolean report) {
        if (manifest == null || !manifest.isObject() || !runId.equals(text(manifest, "runId"))
                || !owner.equals(text(manifest, "owner")) || !workspace.equals(text(manifest, "workspace"))
                || !manifest.path("schemaVersion").isInt() || manifest.get("schemaVersion").intValue() != 1
                || !FIELDS.containsAll(manifest.propertyNames())) {
            return null;
        }
        ObjectNode view = JSON.createObjectNode().put("ok", true).put("runId", runId);
        for (String field : List.of("instanceId", "sessionId", "nativeId")) {
            String value = text(manifest, field);
            if (!validLabel(value)) {
                return null;
            }
            view.put(field, value);
        }
        String observedAt = text(manifest, "observedAt");
        String status = text(manifest, "status");
        if (!validLabel(status) || !UTC.matcher(observedAt).matches() || OffsetDateTime.parse(observedAt).getYear() == 0) {
            return null;
        }
        if (manifest.has("reportSha256") || manifest.has("reportSize")) {
            String hash = text(manifest, "reportSha256");
            JsonNode size = manifest.path("reportSize");
            if (!SHA256.matcher(hash).matches() || !size.isInt() || size.intValue() < 0
                    || size.intValue() > MAX_REPORT_BYTES) {
                return null;
            }
            if (report) {
                view.put("reportSha256", hash).put("reportSize", size.intValue());
            }
        }
        if (!report) {
            view.put("status", status).put("observedAt", observedAt).put("hasReport", manifest.has("reportSha256"));
        }
        return view;
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.path(name);
        return value.isString() ? value.asString() : "";
    }

    private static boolean validLabel(String value) {
        return value != null && !value.isBlank() && value.length() <= 256
                && !space(value.codePointAt(0)) && !space(value.codePointBefore(value.length()))
                && value.chars().noneMatch(c -> c < 32 || c == 127)
                && StandardCharsets.UTF_8.newEncoder().canEncode(value)
                && value.getBytes(StandardCharsets.UTF_8).length <= 256;
    }

    private static boolean space(int c) {
        return Character.isSpaceChar(c) || Character.isWhitespace(c) || c == 0x85;
    }

    private static InputStream openRegularFile(Path file, int maximum) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.size() > maximum) {
            throw new IOException("Invalid observation file");
        }
        if (file.getFileSystem().supportedFileAttributeViews().contains("unix")
                && ((Number) Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).longValue() != 1) {
            throw new IOException("Observation files must have a single link");
        }
        return Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
    }

    private static byte[] verifiedPage(Path file, String sha256, int size, Page page)
            throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (DigestInputStream input = new DigestInputStream(openRegularFile(file, size), digest)) {
            // Digest the entire attachment, including the bytes outside the requested page.
            byte[] scratch = new byte[MAX_PAGE_BYTES];
            consume(input, page.offset, scratch);
            int count = Math.min(size - page.offset, page.limit);
            byte[] content = input.readNBytes(count);
            consume(input, size - page.offset - count, scratch);
            if (content.length != count || input.read() != -1
                    || !sha256.equals(HexFormat.of().formatHex(digest.digest()))) {
                throw new IOException("Report integrity check failed");
            }
            return content;
        }
    }

    private static void consume(InputStream input, int remaining, byte[] scratch) throws IOException {
        while (remaining > 0) {
            int count = input.read(scratch, 0, Math.min(remaining, scratch.length));
            if (count < 0) {
                throw new EOFException();
            }
            remaining -= count;
        }
    }

    private static String error(String code) {
        return JSON.createObjectNode().put("ok", false).put("error", code).toString();
    }

    private record Page(int offset, int limit) {}
}
