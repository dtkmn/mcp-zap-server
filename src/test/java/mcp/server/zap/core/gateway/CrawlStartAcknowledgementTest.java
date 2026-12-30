package mcp.server.zap.core.gateway;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.zaproxy.clientapi.core.ApiResponse;
import org.zaproxy.clientapi.core.ApiResponseElement;
import org.zaproxy.clientapi.core.ApiResponseSet;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.core.ClientApiException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CrawlStartAcknowledgementTest {
    private final ClientApi zap = mock(ClientApi.class);
    private final NativeScanLaunch launch = mock(NativeScanLaunch.class);
    private final CrawlStartAcknowledgement.LegacyStart legacy = mock(CrawlStartAcknowledgement.LegacyStart.class);

    @ParameterizedTest
    @ValueSource(strings = {"bad_action", "no_implementor"})
    void onlyAnExplicitMissingCompanionFallsBackBeforeAnyAcceptance(String code) throws Exception {
        when(zap.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStart"), anyMap()))
                .thenThrow(new ClientApiException("Companion unavailable", code, null));
        ApiResponseElement response = new ApiResponseElement("scan", "7");
        when(legacy.start()).thenReturn(response);

        var acknowledgement = start("spider");
        acknowledgement.accepted(launch, "7");

        assertThat(acknowledgement.response()).isSameAs(response);
        assertThat(acknowledgement.origin()).isNull();
        verify(legacy).start();
        verify(launch).beforeDispatch();
        verify(launch).accepted("7");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"bad_state", "internal_error", "scan_in_progress", "bad_api_key"})
    void ambiguousOrRejectedCompanionCallNeverLaunchesAgain(String code) throws Exception {
        ClientApiException failure = code == null ? new ClientApiException(new IOException("Reply lost"))
                : new ClientApiException("Failed", code, null);
        when(zap.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStart"), anyMap()))
                .thenThrow(failure);

        assertThatThrownBy(() -> start("spider")).isSameAs(failure);
        verifyNoInteractions(legacy);
        verify(launch).beforeDispatch();
    }

    @ParameterizedTest
    @ValueSource(strings = {"missingInstance", "missingSession", "badUuid", "differentScanId", "missingNativeId", "leadingZeroId", "wrongName", "wrongShape", "missingResponse"})
    void malformedAcknowledgementNeverFallsBackOrAccepts(String defect) throws Exception {
        Map<String, String> values = valid("7");
        switch (defect) {
            case "missingInstance" -> values.remove("instanceId");
            case "missingSession" -> values.remove("sessionId");
            case "badUuid" -> values.put("instanceId", "1-1-1-1-1");
            case "differentScanId" -> values.put("scanId", "8");
            case "missingNativeId" -> values.remove("scanId");
            case "leadingZeroId" -> { values.put("scanId", "07"); values.put("result", "07"); }
            default -> { }
        }
        var response = switch (defect) {
            case "wrongShape" -> new ApiResponseElement("Result", "OK");
            case "missingResponse" -> null;
            default -> responseSet(defect.equals("wrongName") ? "other" : "crawlStart", values);
        };
        when(zap.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStart"), anyMap()))
                .thenReturn(response);

        assertThatThrownBy(() -> start("spider")).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(legacy);
        verify(launch).beforeDispatch();
    }

    @Test
    void ajaxAcknowledgementKeepsNativeIdAbsent() throws Exception {
        Map<String, String> values = valid("OK");
        values.remove("scanId");
        when(zap.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStart"), anyMap()))
                .thenReturn(responseSet("crawlStart", values));

        var acknowledgement = start("ajaxSpider");
        acknowledgement.accepted(launch, "ajax-spider:local");

        verify(launch).accepted("ajax-spider:local", new AcceptanceOrigin(
                UUID.fromString(values.get("instanceId")), UUID.fromString(values.get("sessionId"))));
        values.put("scanId", "7");
        when(zap.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStart"), anyMap()))
                .thenReturn(responseSet("crawlStart", values));
        assertThatThrownBy(() -> start("ajaxSpider")).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(legacy);
    }

    @Test
    void parsesOptionalCanonicalObservationRunIdAndDropsMalformedValuesWithoutFailingAcceptance() throws Exception {
        UUID runId = UUID.randomUUID();
        Map<String, String> values = valid("7");
        values.put("observationRunId", runId.toString());
        when(zap.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStart"), anyMap()))
                .thenReturn(responseSet("crawlStart", values));

        var withRunId = start("spider");
        withRunId.accepted(launch, "7");
        assertThat(withRunId.origin().observationRunId()).isEqualTo(runId);
        verify(launch).accepted("7", new AcceptanceOrigin(
                UUID.fromString(values.get("instanceId")), UUID.fromString(values.get("sessionId")), runId));

        Map<String, String> malformed = valid("8");
        malformed.put("observationRunId", "not-a-canonical-uuid");
        when(zap.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStart"), anyMap()))
                .thenReturn(responseSet("crawlStart", malformed));

        var withoutRunId = start("spider");
        assertThat(withoutRunId.origin().observationRunId()).isNull();
        assertThat(withoutRunId.origin().instanceId()).isEqualTo(UUID.fromString(malformed.get("instanceId")));
        assertThat(withoutRunId.origin().sessionId()).isEqualTo(UUID.fromString(malformed.get("sessionId")));
    }

    @Test
    void activeScanUsesScanStartActionAndFallsBackCleanlyOnOlderCompanion() throws Exception {
        UUID runId = UUID.randomUUID();
        Map<String, String> values = valid("19");
        values.put("observationRunId", runId.toString());
        when(zap.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap()))
                .thenReturn(responseSet("scanStart", values));

        var acknowledgement = start("ascan");
        acknowledgement.accepted(launch, "19");
        assertThat(acknowledgement.origin().observationRunId()).isEqualTo(runId);
        verify(launch).accepted("19", new AcceptanceOrigin(
                UUID.fromString(values.get("instanceId")), UUID.fromString(values.get("sessionId")), runId));
        verifyNoInteractions(legacy);

        when(zap.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap()))
                .thenThrow(new ClientApiException("Unknown action", "bad_action", null));
        ApiResponseElement legacyResponse = new ApiResponseElement("scan", "20");
        when(legacy.start()).thenReturn(legacyResponse);

        var fallback = start("ascan");
        assertThat(fallback.response()).isSameAs(legacyResponse);
        assertThat(fallback.origin()).isNull();
        verify(legacy).start();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyTheQueueCanOptTheActiveRunIntoAutomaticReportStorage(boolean enabled) throws Exception {
        when(launch.preserveReport()).thenReturn(enabled);
        when(zap.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap()))
                .thenReturn(responseSet("scanStart", valid("7")));
        CrawlStartAcknowledgement.start(ZapInstanceRouter.single(zap).selectClientForStart(launch),
                "ascan", "scan", Map.of("preserveReport", String.valueOf(!enabled)), launch, legacy);
        Map<String, String> expected = new LinkedHashMap<>(Map.of("component", "ascan", "action", "scan"));
        if (enabled) expected.put("preserveReport", "true");
        verify(zap).callApi("POST", "mcpzap", "action", "scanStart", expected);
    }

    private CrawlStartAcknowledgement start(String component) throws ClientApiException {
        return CrawlStartAcknowledgement.start(ZapInstanceRouter.single(zap).selectClientForStart(launch),
                component, "scan", Map.of("url", "http://fixture.invalid"), launch, legacy);
    }

    private ApiResponseSet responseSet(String name, Map<String, String> values) {
        Map<String, ApiResponse> fields = new LinkedHashMap<>();
        values.forEach((key, value) -> fields.put(key, new ApiResponseElement(key, value)));
        return new ApiResponseSet(name, fields);
    }

    private Map<String, String> valid(String result) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("instanceId", UUID.randomUUID().toString());
        values.put("sessionId", UUID.randomUUID().toString());
        values.put("result", result);
        values.put("scanId", result);
        return values;
    }
}
