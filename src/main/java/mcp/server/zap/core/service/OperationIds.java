package mcp.server.zap.core.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import mcp.server.zap.core.configuration.SecurityStartupValidator;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/** The same v2 signature and caller binding protect queued jobs and import receipts. */
@Component
@Lazy(false)
public class OperationIds {
    private static final String PREFIX_OPERATION_ID = "zop_";
    private static final byte[] PROCESS_OPERATION_SIGNING_SECRET =
            UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8);
    private final ClientWorkspaceResolver clients;
    private final byte[] secret;

    public OperationIds(ClientWorkspaceResolver clients, String signingSecret) {
        this(clients, signingSecret, false);
    }

    @Autowired
    OperationIds(ClientWorkspaceResolver clients,
                 @Value("${mcp.server.guided.operation-signing-secret:${JWT_SECRET:}}") String signingSecret,
                 @Value("${mcp.server.guided.require-persistent-signing:false}") boolean requirePersistentSigning) {
        this.clients = clients;
        String key = signingSecret == null ? "" : signingSecret.trim();
        if (requirePersistentSigning) {
            SecurityStartupValidator.requireOperationSigningSecret(key);
        }
        this.secret = key.isBlank() ? PROCESS_OPERATION_SIGNING_SECRET : key.getBytes(StandardCharsets.UTF_8);
    }

    record Owner(String requester, String workspace) {}
    record Verified(String kind, String mode, String strategy, String id, Owner owner) {}

    Owner currentOwner() {
        String requester = clients.resolveCurrentClientId();
        String workspace = clients.resolveCurrentWorkspaceId();
        if (requester == null || requester.isBlank() || workspace == null || workspace.isBlank()) {
            throw new IllegalStateException("Operation IDs require a client and workspace");
        }
        return new Owner(requester.trim(), workspace.trim());
    }

    String encode(String kind, String mode, String strategy, String id, Owner owner) {
        String payload = String.join("|",
                "v2",
                encodePart(kind),
                encodePart(mode),
                encodePart(strategy),
                encodePart(id),
                encodePart(owner.requester()),
                encodePart(owner.workspace()),
                // The persisted random record ID keeps v2 stable across authorized retries and restarts.
                encodePart(id));
        String signedPayload = payload + "|" + signPayload(payload);
        return PREFIX_OPERATION_ID + Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(signedPayload.getBytes(StandardCharsets.UTF_8));
    }

    Verified verify(String operationId) {
        if (operationId == null || operationId.isBlank()) {
            throw new IllegalArgumentException("operationId cannot be null or blank");
        }
        String normalizedOperationId = operationId.trim();
        if (!normalizedOperationId.startsWith(PREFIX_OPERATION_ID)) {
            throw new IllegalArgumentException("Use the operationId returned by zap_crawl_start, zap_attack_start or zap_target_import");
        }
        String payload;
        try {
            payload = new String(
                    Base64.getUrlDecoder().decode(normalizedOperationId.substring(PREFIX_OPERATION_ID.length())),
                    StandardCharsets.UTF_8
            );
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("operationId is malformed", e);
        }

        String[] parts = payload.split("\\|", -1);
        if (parts.length != 9 || !"v2".equals(parts[0])) {
            throw new IllegalArgumentException("operationId has an unsupported format");
        }
        String signedPayload = String.join("|",
                parts[0],
                parts[1],
                parts[2],
                parts[3],
                parts[4],
                parts[5],
                parts[6],
                parts[7]
        );
        if (!MessageDigest.isEqual(
                signPayload(signedPayload).getBytes(StandardCharsets.UTF_8),
                parts[8].getBytes(StandardCharsets.UTF_8))) {
            throw new IllegalArgumentException("operationId signature is invalid");
        }

        String operationClientId = decodePart(parts[5], "clientId");
        String operationWorkspaceId = decodePart(parts[6], "workspaceId");
        Owner owner = currentOwner();
        if (!operationClientId.equals(owner.requester()) || !operationWorkspaceId.equals(owner.workspace())) {
            throw new IllegalArgumentException("operationId is not visible to the current requester");
        }

        return new Verified(decodePart(parts[1], "operationKind"), decodePart(parts[2], "executionMode"),
                decodePart(parts[3], "strategy"), decodePart(parts[4], "backendId"), owner);
    }

    private String encodePart(String value) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
    }

    private String decodePart(String value, String fieldName) {
        try {
            return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("operationId has malformed " + fieldName, e);
        }
    }

    private String signPayload(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to sign the operation ID", e);
        }
    }
}
