package mcp.server.zap.core.service.auth.bootstrap;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Gateway request model to prepare an authentication session.
 */
public record AuthBootstrapRequest(
        String profileId,
        String targetUrl,
        AuthBootstrapKind authKind,
        HttpOrigin allowedOrigin,
        String credentialReference,
        String loginUrl,
        String username,
        String zapUserName,
        String usernameField,
        String passwordField,
        String headerName,
        String loggedInIndicatorRegex,
        String loggedOutIndicatorRegex
) {
    /** Detect profile changes across replicas. Include the reference, never the resolved secret or caller URL. */
    String profileFingerprint(String providerId) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : new String[]{providerId, profileId, authKind.wireValue(), allowedOrigin.toString(),
                    credentialReference, loginUrl, username, zapUserName, usernameField, passwordField,
                    headerName, loggedInIndicatorRegex, loggedOutIndicatorRegex}) {
                // Length prefixes keep null, empty and adjacent fields distinct.
                String part = value == null ? "-1:" : value.length() + ":" + value;
                digest.update(part.getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Profile fingerprint unavailable", e);
        }
    }
}
