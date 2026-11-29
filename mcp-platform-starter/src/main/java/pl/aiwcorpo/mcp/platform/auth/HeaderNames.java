package pl.aiwcorpo.mcp.platform.auth;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The rule for the name of the header that carries the internal JWT: {@code Authorization} (the default) or an {@code X-} name that
 * is not reserved. The reserved names and prefixes are the list of {@code HeaderName} in {@code schemas/common.schema.json} of
 * mcp-contracts, pinned by the vectors in {@code test-vectors/header-name}; the gateway applies the same list to what an
 * administrator configures, so the two sides agree on which names can be used at all.
 */
public final class HeaderNames {

    public static final String AUTHORIZATION = "Authorization";

    private static final Set<String> RESERVED = Set.of("host", "content-type", "content-length", "content-encoding",
            "transfer-encoding", "connection", "upgrade", "expect", "te", "trailer", "keep-alive", "proxy-connection",
            "proxy-authorization", "proxy-authenticate", "cookie", "set-cookie", "accept", "accept-encoding", "cache-control",
            "pragma", "user-agent", "referer", "origin", "via", "forwarded", "mcp-session-id", "mcp-protocol-version", "mcp-name",
            "last-event-id", "x-request-id", "x-real-ip", "true-client-ip", "x-rewrite-url", "x-http-method-override");
    private static final List<String> RESERVED_PREFIXES = List.of("x-mcp-", "x-forwarded-", "x-original-");
    private static final Pattern SYNTAX = Pattern.compile("^[A-Za-z][A-Za-z0-9-]{0,63}$");
    private static final Pattern X_NAME = Pattern.compile("^x-[a-z0-9-]{1,62}$");

    private HeaderNames() {
    }

    /** Whether {@code name} may carry the internal JWT: {@code Authorization} in any case, or an unreserved {@code X-} name. */
    public static boolean allowedForJwt(String name) {
        if (name == null || !SYNTAX.matcher(name).matches()) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.equals("authorization")) {
            return true;
        }
        return !isReserved(lower) && X_NAME.matcher(lower).matches();
    }

    public static boolean isAuthorization(String name) {
        return AUTHORIZATION.equalsIgnoreCase(name);
    }

    private static boolean isReserved(String lower) {
        return RESERVED.contains(lower) || RESERVED_PREFIXES.stream().anyMatch(lower::startsWith);
    }
}
