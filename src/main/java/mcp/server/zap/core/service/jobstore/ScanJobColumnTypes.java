package mcp.server.zap.core.service.jobstore;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import mcp.server.zap.core.model.ScanJob;
import org.springframework.data.convert.ConverterBuilder;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.DateTimeFeature;

/**
 * Supplies the column converters that {@link SpringScanJobRows} uses for both databases.
 * A job's parameters and launch attempt each occupy one JSON text column. SQLite stores
 * instants as UTC text with nine fractional digits so timestamps sort chronologically.
 * PostgreSQL reads and writes them as JDBC timestamps.
 */
final class ScanJobColumnTypes {
    // SQLite sorts these TEXT values lexically. Keep the fixed-width format used in existing files.
    private static final DateTimeFormatter SQLITE_TIME = new DateTimeFormatterBuilder().appendInstant(9).toFormatter();
    private static final TypeReference<Map<String, String>> PARAMETERS = new TypeReference<>() {};

    private ScanJobColumnTypes() {}

    static List<Object> converters(boolean sqlite, ObjectMapper objectMapper) {
        ObjectMapper mapper = objectMapper.rebuild().findAndAddModules()
                .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS).build();
        List<Object> converters = new ArrayList<>();
        converters.addAll(ConverterBuilder.writing(Map.class, String.class, mapper::writeValueAsString)
                .andReading(value -> mapper.readValue(value, PARAMETERS)).getConverters());
        converters.addAll(ConverterBuilder.writing(ScanJob.LaunchAttempt.class, String.class, mapper::writeValueAsString)
                .andReading(value -> mapper.readValue(value, ScanJob.LaunchAttempt.class)).getConverters());
        if (sqlite) {
            converters.addAll(ConverterBuilder.writing(Instant.class, String.class, SQLITE_TIME::format)
                    .andReading(Instant::parse).getConverters());
        } else {
            converters.addAll(ConverterBuilder.writing(Instant.class, Timestamp.class, Timestamp::from)
                    .andReading(Timestamp::toInstant).getConverters());
        }
        return converters;
    }
}
