package pl.aiwcorpo.mcp.platform.connector;

import java.util.Optional;

/**
 * What the application of a receiver in connector mode ({@code receiver-mode: connector}) tells the starter about the servers it fronts.
 * The starter routes {@code /s/<serverId>/...}, verifies the token with {@code aud} equal to the {@code serverId} of the path and keeps the
 * policy data and the {@code jti} values; the configuration of a server, its manifest and the state of the leg to the foreign server belong
 * to the application, which implements this interface.
 *
 * <p>Every method is called on a request thread and must not block on the foreign server. The {@code serverId} always matches the
 * {@code ServerId} pattern of the contracts.
 *
 * <p>For a request that goes on to the application, the verified server is the request attribute
 * {@link pl.aiwcorpo.mcp.platform.auth.InternalJwtFilter#SERVER_ID_ATTRIBUTE}. The application must use it and not a path variable of its own:
 * the filter refuses every path the container would normalize, but only the attribute is the server the token was verified for.
 *
 * <p>A {@code DELETE} of the configuration that is answered {@code 2xx} also drops the policy data of the server. Policy data that expires
 * with the configuration (term without a push) is dropped by the application through {@code ConnectorPolicyData.forget}.
 */
public interface ConnectorRegistry {

    /** Whether a configuration is held for the server: not after a start, a {@code DELETE}, or a term of 15 minutes without a push. */
    boolean configHeld(String serverId);

    /** Whether {@code tls.approved} of the held configuration allows calls to the foreign server; asked only when {@link #configHeld} is true. */
    boolean connectionApproved(String serverId);

    /**
     * The manifest of the server as JSON text, or empty while the catalog is not built ({@code 503 catalog_pending}); the last good one while a
     * rebuild has failed. Asked only when {@link #configHeld} is true. Served without a token.
     */
    Optional<String> manifest(String serverId);

    /**
     * {@code POST} of the configuration, after the token (purpose {@code connector-config}, {@code aud} equal to the server) has been verified.
     * Not asked whether a configuration is held: the push is how one arrives.
     *
     * @param tokenRevision {@code prv} of the token, which the body's {@code revision} must equal
     */
    Answer acceptConfig(String serverId, long tokenRevision, byte[] body);

    /** {@code DELETE} of the configuration with the same token rules; the contract answers {@code 204} whether or not one was held. */
    Answer removeConfig(String serverId, long tokenRevision);

    /** An HTTP answer: the status and a JSON body, or {@code null} for none. */
    record Answer(int status, String json) {
    }
}
