package mcp.server.zap.core.service;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import mcp.server.zap.report.RetainedReportFormat;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.json.JsonMapper;

/** Validate the companion's closed, ordered projection before binding its digest to a job. */
final class RetainedReportJson {
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(6)
                    .maxNumberLength(11).maxNameLength(32).maxStringLength(512).build())
            .build()).build();

    private RetainedReportJson() {}

    static boolean matches(InputStream input, String nativeId) {
        // Enforce one byte per code point before permitting byte-range reads of this schema.
        try (var parser = JSON.createParser(new InputStreamReader(input, StandardCharsets.US_ASCII.newDecoder()))) {
            require(parser.nextToken() == JsonToken.START_OBJECT);
            require(Integer.toString(number(parser, "scanId", 0)).equals(nativeId));
            String next = parser.nextName();
            boolean named = "schemaVersion".equals(next);
            if (named) {
                require(parser.nextToken() == JsonToken.VALUE_NUMBER_INT
                        && parser.getIntValue() == RetainedReportFormat.SCHEMA_VERSION);
                field(parser, "scope", JsonToken.VALUE_STRING);
                require(RetainedReportFormat.SCOPE.equals(parser.getString()));
                next = parser.nextName();
            }
            require("findings".equals(next) && parser.nextToken() == JsonToken.START_ARRAY);
            readFindings(parser, named, null);
            return parser.nextToken() == JsonToken.END_OBJECT && parser.nextToken() == null;
        } catch (RuntimeException invalid) {
            // Parser errors can quote untrusted input. Do not attach them to an MCP response or log.
            return false;
        }
    }

    /** Publish the companion's on-demand template once. Never rewrite a pinned artifact. */
    static void writeFileFindings(JsonParser parser, JsonGenerator output) {
        require(parser.currentToken() == JsonToken.START_ARRAY);
        output.writeNumberProperty("schemaVersion", RetainedReportFormat.SCHEMA_VERSION);
        output.writeStringProperty("scope", RetainedReportFormat.SCOPE);
        output.writeArrayPropertyStart("findings");
        readFindings(parser, false, output);
        output.writeEndArray();
    }

    // A staged template is projected into a new file. Already stored bytes must pass as-is.
    private static void readFindings(JsonParser parser, boolean named, JsonGenerator file) {
        var seen = new HashSet<Integer>();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            require(parser.currentToken() == JsonToken.START_OBJECT);
            int rule = number(parser, "ruleId", 0);
            String label = file == null ? readLabel(parser, rule, named) : RetainedReportFormat.ruleName(rule);
            int count = number(parser, "count", 1);
            field(parser, "instances", JsonToken.START_ARRAY);
            if (file != null) {
                file.writeStartObject();
                file.writeNumberProperty("ruleId", rule);
                file.writeStringProperty("ruleName", label);
                file.writeNumberProperty("count", count);
                file.writeArrayPropertyStart("instances");
            }
            for (int i = 0; i < count; i++) {
                readOccurrence(parser, label, seen, file);
            }
            require(parser.nextToken() == JsonToken.END_ARRAY);
            require(parser.nextToken() == JsonToken.END_OBJECT);
            if (file != null) {
                file.writeEndArray();
                file.writeEndObject();
            }
        }
    }

    private static String readLabel(JsonParser parser, int rule, boolean named) {
        String fallback = "Rule " + rule;
        if (!named) return fallback;
        field(parser, "ruleName", JsonToken.VALUE_STRING);
        String label = parser.getString();
        // An earlier companion may predate the addition of this rule to the catalog.
        require(fallback.equals(label) || RetainedReportFormat.ruleName(rule).equals(label));
        return label;
    }

    private static void readOccurrence(JsonParser parser, String label, Set<Integer> seen, JsonGenerator file) {
        require(parser.nextToken() == JsonToken.START_OBJECT);
        int alert = number(parser, "alertId", 0);
        require(seen.add(alert));
        int history = number(parser, "historyId", -1);
        int source = number(parser, "sourceHistoryId", -1);
        field(parser, "name", JsonToken.VALUE_STRING);
        if (file == null) require(label.equals(parser.getString()));
        field(parser, "uri", JsonToken.VALUE_STRING);
        String uri = parser.getString();
        String origin = RetainedReportFormat.origin(uri);
        int risk = number(parser, "risk", 0);
        require(risk <= 3 && parser.nextToken() == JsonToken.END_OBJECT);
        if (file == null) {
            require(origin.equals(uri));
            return;
        }
        file.writeStartObject();
        file.writeNumberProperty("alertId", alert);
        file.writeNumberProperty("historyId", history);
        file.writeNumberProperty("sourceHistoryId", source);
        file.writeStringProperty("name", label);
        file.writeStringProperty("uri", origin);
        file.writeNumberProperty("risk", risk);
        file.writeEndObject();
    }

    private static int number(JsonParser parser, String name, int minimum) {
        field(parser, name, JsonToken.VALUE_NUMBER_INT);
        int value = parser.getIntValue();
        require(value >= minimum && !(value == 0 && "-0".equals(parser.getString())));
        return value;
    }

    private static void field(JsonParser parser, String name, JsonToken type) {
        require(parser.nextToken() == JsonToken.PROPERTY_NAME && name.equals(parser.currentName())
                && parser.nextToken() == type);
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException("Invalid per-run report");
    }
}
