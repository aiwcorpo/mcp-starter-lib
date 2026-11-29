package pl.aiwcorpo.mcp.platform.connector;

import java.util.Optional;
import pl.aiwcorpo.mcp.platform.autoconfigure.PlatformConfigurationGuard;

/**
 * Where a request of a receiver in connector mode points (CC-278): {@code /s/<serverId>} and what follows. The {@code serverId} segment is
 * matched as raw bytes against the {@code ServerId} pattern of the contracts, so {@code mcp%2Dwiki} is not one; a path that does not start with
 * a valid segment has no route and is {@code 404} without a body.
 *
 * @param serverId  the segment, a valid {@code ServerId}
 * @param kind      which endpoint the rest of the path is, exactly (a path that only ends alike is {@link Kind#OTHER})
 * @param innerPath the path after {@code /s/<serverId>}, empty when there is none
 */
public record ConnectorRoute(String serverId, Kind kind, String innerPath) {

    public enum Kind {
        MANIFEST("/.well-known/mcp-manifest"),
        POLICY_DATA("/.well-known/mcp-policy-data"),
        CONFIG("/.well-known/mcp-connector-config"),
        MCP("/mcp"),
        OTHER(null);

        private final String path;

        Kind(String path) {
            this.path = path;
        }
    }

    private static final String PREFIX = "/s/";

    /** @param rawPath the request path as it arrived, without the context path; no decoding or normalization is applied */
    public static Optional<ConnectorRoute> parse(String rawPath) {
        if (rawPath == null || !rawPath.startsWith(PREFIX)) {
            return Optional.empty();
        }
        int slash = rawPath.indexOf('/', PREFIX.length());
        String segment = slash < 0 ? rawPath.substring(PREFIX.length()) : rawPath.substring(PREFIX.length(), slash);
        if (!PlatformConfigurationGuard.SERVER_ID.matcher(segment).matches()) {
            return Optional.empty();
        }
        String inner = slash < 0 ? "" : rawPath.substring(slash);
        Kind kind = Kind.OTHER;
        for (Kind candidate : Kind.values()) {
            if (candidate.path != null && candidate.path.equals(inner)) {
                kind = candidate;
            }
        }
        return Optional.of(new ConnectorRoute(segment, kind, inner));
    }
}
