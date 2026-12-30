package mcp.server.zap.core.service.jobstore;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import mcp.server.zap.core.model.ScanJob;
import org.springframework.data.convert.ConverterBuilder;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.DateTimeFeature;

/**
 * Supplies the PostgreSQL column converters used by {@link SpringScanJobRows}.
 * A job's parameters, routing intent and launch attempt each occupy one JSON text column, and
 * instants map directly to JDBC timestamps.
 */
final class ScanJobColumnTypes {
    private static final TypeReference<Map<String, String>> PARAMETERS = new TypeReference<>() {};

    private ScanJobColumnTypes() {}

    static List<Object> converters(ObjectMapper objectMapper) {
        ObjectMapper mapper = objectMapper.rebuild().findAndAddModules()
                .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS).build();
        List<Object> converters = new ArrayList<>();
        converters.addAll(ConverterBuilder.writing(Map.class, String.class, mapper::writeValueAsString)
                .andReading(value -> mapper.readValue(value, PARAMETERS)).getConverters());
        converters.addAll(ConverterBuilder.writing(ScanJob.RoutingIntent.class, String.class, mapper::writeValueAsString)
                .andReading(value -> Objects.requireNonNull(
                        mapper.readValue(value, ScanJob.RoutingIntent.class), "Missing routing intent")).getConverters());
        converters.addAll(ConverterBuilder.writing(ScanJob.LaunchAttempt.class, String.class, mapper::writeValueAsString)
                .andReading(value -> mapper.readValue(value, ScanJob.LaunchAttempt.class)).getConverters());
        converters.addAll(ConverterBuilder.writing(Instant.class, Timestamp.class, Timestamp::from)
                .andReading(Timestamp::toInstant).getConverters());
        return converters;
    }
}
