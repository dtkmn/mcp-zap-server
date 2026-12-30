package mcp.server.zap.addon;

import com.fasterxml.jackson.core.JsonFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import mcp.server.zap.report.RetainedReportFormat;

/** A closed projection for PostgreSQL. Never stages a raw ZAP report or a request/response body. */
final class StoredReport {
    private static final JsonFactory JSON = new JsonFactory();

    static final class TooLarge extends RuntimeException {}

    record Finding(int ruleId, List<Occurrence> instances) {}

    record Occurrence(int alertId, int historyId, int sourceHistoryId, String uri, int risk) {
        Occurrence {
            if (alertId < 0 || historyId < -1 || sourceHistoryId < -1 || risk < 0 || risk > 3) {
                throw new IllegalArgumentException("Invalid retained occurrence");
            }
            uri = RetainedReportFormat.origin(uri);
        }
    }

    // Expose fresh read-only streams for validation and JDBC retries, without copying up to 50 MiB.
    private final LimitedBuffer buffer = new LimitedBuffer();

    StoredReport(int scanId, Collection<Finding> findings, Set<Integer> membership) throws IOException {
        try (var out = JSON.createGenerator(buffer)) {
            out.writeStartObject();
            out.writeNumberField("scanId", scanId);
            out.writeNumberField("schemaVersion", RetainedReportFormat.SCHEMA_VERSION);
            out.writeStringField("scope", RetainedReportFormat.SCOPE);
            out.writeArrayFieldStart("findings");
            for (Finding finding : findings) {
                if (finding.ruleId() < 0) throw new IOException("Invalid retained rule");
                // Alert labels can contain target input. Resolve only the rule ID against bundled names.
                String ruleName = RetainedReportFormat.ruleName(finding.ruleId());
                out.writeStartObject();
                out.writeNumberField("ruleId", finding.ruleId());
                out.writeStringField("ruleName", ruleName);
                out.writeNumberField("count", finding.instances().size());
                out.writeArrayFieldStart("instances");
                for (Occurrence instance : finding.instances()) {
                    out.writeStartObject();
                    out.writeNumberField("alertId", instance.alertId());
                    out.writeNumberField("historyId", instance.historyId());
                    out.writeNumberField("sourceHistoryId", instance.sourceHistoryId());
                    out.writeStringField("name", ruleName);
                    out.writeStringField("uri", instance.uri());
                    out.writeNumberField("risk", instance.risk());
                    out.writeEndObject();
                }
                out.writeEndArray();
                out.writeEndObject();
            }
            out.writeEndArray();
            out.writeEndObject();
        }
        RetainedReport.validateStored(openStream(), scanId, membership);
    }

    InputStream openStream() {
        return buffer.openStream();
    }

    int size() {
        return buffer.size();
    }

    private static final class LimitedBuffer extends ByteArrayOutputStream {
        @Override
        public synchronized void write(byte[] bytes, int offset, int length) {
            if (length > RetainedReport.MAX_BYTES - count) throw new TooLarge();
            super.write(bytes, offset, length);
        }

        @Override
        public synchronized void write(int next) {
            if (count >= RetainedReport.MAX_BYTES) throw new TooLarge();
            super.write(next);
        }

        InputStream openStream() {
            return new ByteArrayInputStream(buf, 0, count);
        }
    }
}
