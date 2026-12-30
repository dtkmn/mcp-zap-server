package mcp.server.zap.core.service;

import java.util.Locale;
import java.util.UUID;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineApiImportAccess;
import mcp.server.zap.core.gateway.EngineApiImportAccess.ImportResult;
import mcp.server.zap.core.gateway.EngineBusyException;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportContext;
import mcp.server.zap.core.service.ApiImportReceiptStore.Outcome;
import mcp.server.zap.core.service.ApiImportReceiptStore.Receipt;
import org.springframework.stereotype.Service;
import org.zaproxy.clientapi.core.ClientApiException;

/** Records the existing import call once. Reading a receipt never dispatches or retries an import. */
@Service
public class ApiImportReceipts {
    static final String KIND = "import";
    private static final String MODE = "receipt";

    private final ApiImportReceiptStore store;
    private final OperationIds ids;
    private final EngineApiImportAccess engine;

    public ApiImportReceipts(ApiImportReceiptStore store, OperationIds ids, EngineApiImportAccess engine) {
        this.store = store;
        this.ids = ids;
        this.engine = engine;
    }

    record Attempt(Receipt pending, String operationId) {}

    Attempt begin(String definitionType, String sourceKind) {
        var owner = ids.currentOwner();
        var pending = store.begin(owner.requester(), owner.workspace(), definitionType, sourceKind);
        return new Attempt(pending, ids.encode(KIND, MODE, descriptor(pending), pending.id().toString(), owner));
    }

    private static String descriptor(Receipt receipt) {
        return receipt.definitionType() + "/" + receipt.sourceKind();
    }

    static Outcome outcome(String type, ImportResult result) {
        if (result == null || !result.recognized()) return Outcome.OUTCOME_UNKNOWN;
        if ("openapi".equals(type)) {
            return result.values().isEmpty() ? Outcome.COMPLETED : Outcome.COMPLETED_WITH_WARNINGS;
        }
        if (result.values().size() == 1 && "OK".equals(result.values().getFirst())) {
            return Outcome.COMPLETED;
        }
        return Outcome.OUTCOME_UNKNOWN;
    }

    record Rejection(String message, boolean invalidInput) {
        RuntimeException withReceipt(String receipt) {
            String detail = receipt + "\n" + message;
            return invalidInput ? new IllegalArgumentException(detail) : new IllegalStateException(detail);
        }
    }

    /** Only a definite refusal permits immediate cleanup of a staged definition. */
    static Rejection rejection(Throwable failure, boolean staged) {
        if (failure instanceof EngineBusyException) {
            return new Rejection("ZAP maintenance is in progress. Import did not start.", false);
        }
        if (failure instanceof ZapApiException api && !api.mayHaveDispatched()) {
            return new Rejection("Import did not start. Check the ZAP instance and network configuration.", false);
        }
        for (int depth = 0; failure != null && depth < 8; depth++, failure = failure.getCause()) {
            if (failure instanceof ClientApiException api && api.getCode() != null) {
                return switch (api.getCode().toLowerCase(Locale.ROOT)) {
                    case "no_implementor", "bad_action" -> new Rejection(
                            "ZAP import action is unavailable. Check the required add-on. Import did not start.", false);
                    case "does_not_exist" -> new Rejection(staged
                            ? "ZAP could not read the staged definition. Check the shared mount mapping and reader permissions. Import did not start."
                            : "ZAP could not find the import source.", true);
                    case "illegal_parameter" -> new Rejection(staged
                            ? "ZAP rejected an import parameter. Check the target URL and shared mount configuration. Import did not start."
                            : "ZAP rejected an import parameter.", true);
                    case "bad_external_data" -> new Rejection(staged
                            ? "ZAP rejected the staged OpenAPI definition. Review the supported definition format and restricted content contract."
                            : "ZAP rejected the API definition.", true);
                    default -> null;
                };
            }
        }
        return null;
    }

    String finish(Attempt attempt, Outcome outcome, ReportContext context) {
        String reference = "Operation ID: " + attempt.operationId();
        try {
            store.finish(attempt.pending(), outcome, context);
        } catch (IllegalStateException failure) {
            // The initial receipt committed. A lost acknowledgement is not permission to retry the import.
            throw new IllegalStateException(reference + "\nCould not confirm the saved import outcome. "
                    + "Check zap_operation_status before considering another import.");
        }
        return reference + "\nStatus: " + outcome;
    }

    String status(String operationId, OperationIds.Verified verified) {
        if (!MODE.equals(verified.mode())) throw new IllegalArgumentException("Invalid import receipt mode");
        var owner = verified.owner();
        Receipt row = store.require(UUID.fromString(verified.id()), owner.requester(), owner.workspace());
        if (!descriptor(row).equals(verified.strategy())) {
            throw new IllegalArgumentException("operationId is not visible to the current requester");
        }
        // PENDING is a write intent. A process may have exited before or after the engine call.
        Outcome outcome = row.outcome() == Outcome.PENDING ? Outcome.OUTCOME_UNKNOWN : row.outcome();
        String message = switch (outcome) {
            case COMPLETED -> "Import completed. API coverage has not been verified.";
            case COMPLETED_WITH_WARNINGS -> "Import reported warnings or errors. Coverage may be partial.";
            case PROCESSING -> "Processing was acknowledged. No final result was reported.";
            case FAILED -> "The import was rejected or could not start.";
            default -> "The import outcome is unconfirmed. Check before resubmitting.";
        };
        return "API import receipt.\nOperation ID: " + operationId.trim()
                + "\nDefinition Type: " + row.definitionType() + "\nSource Kind: " + row.sourceKind()
                + "\nStatus: " + outcome + "\nRecorded at: " + row.updatedAt()
                + "\nOrigin recorded: " + (row.context() == null ? "NO" : "YES")
                + "\nOriginal context: " + availability(row.context()) + "\n" + message;
    }

    private String availability(ReportContext saved) {
        if (saved == null) return "UNKNOWN";
        try {
            ReportContext current = engine.contextForReceipt(saved.instanceId());
            if (current == null || current.instanceId() == null) return "UNKNOWN";
            return saved.equals(current) ? "AVAILABLE" : "UNAVAILABLE";
        } catch (RuntimeException unavailable) {
            // Ambiguity, outages and maintenance must not suppress the durable result.
            return "UNKNOWN";
        }
    }
}
