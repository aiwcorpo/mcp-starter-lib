package pl.aiwcorpo.mcp.platform.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.util.Optional;
import java.util.OptionalLong;
import pl.aiwcorpo.mcp.manifest.PolicyDataGate;
import pl.aiwcorpo.mcp.platform.connector.ConnectorPolicyData;
import pl.aiwcorpo.mcp.platform.connector.ConnectorRegistry;
import pl.aiwcorpo.mcp.platform.connector.ConnectorRoute;
import pl.aiwcorpo.mcp.platform.observability.AuditLogger;
import pl.aiwcorpo.mcp.platform.observability.CorrelationIdFilter;
import pl.aiwcorpo.mcp.platform.policy.PolicyData;

/**
 * Admits only requests from the gateway: a valid internal JWT (C2) of the purpose of the endpoint, bound to this very request.
 * There is no client certificate on the server port (CC-249). Anything else gets 401, never an anonymous caller.
 *
 * <p>On success the verified caller is in {@link CallerContext} for the rest of the request. Infrastructure
 * failures (JWKS, Redis) refuse the request with 503: the token could not be judged, so it is not accepted.
 *
 * <p>A refused request leaves an {@code authentication} audit event (C8, CC-071, CC-120): the reasons the gateway
 * knows for a token of its own (a token of the wrong purpose is {@code wrong_purpose}) and, for the two infrastructure
 * failures, {@code jwks_unavailable} and {@code replay_store_unavailable} with {@code upstream_unavailable}.
 * Refusals that need no key ({@code missing_token}, {@code malformed}, {@code alg_not_allowed}, {@code unknown_kid},
 * {@code bad_signature}) have a per-process budget each for the audit event and the log line ({@link MissingTokenEventLimiter});
 * the rest is not capped.
 *
 * <p>Paths in {@code unauthenticatedPaths} (by default the health endpoints) and {@code GET /.well-known/mcp-manifest} (C14: the
 * manifest is served without authentication, an {@code Authorization} header that arrives is ignored) are passed through untouched.
 * They are exact paths, never patterns, and a request is let through only when its raw URI is literally one
 * of them: no {@code ;}, {@code ..}, percent-encoding, backslash or double slash, compared case-sensitively.
 * Anything that the container might normalize to a different path is verified like every other request, so
 * {@code /actuator/health/..;/mcp} and similar spellings get 401 rather than reaching the MCP endpoint.
 *
 * <p>With a {@link ConnectorRegistry} the filter serves many servers ({@code receiver-mode: connector}) and the rules above apply
 * per server, under {@code /s/<serverId>/}: a path that is not under a valid {@code serverId} is 404 without a body (so there is nothing
 * at the origin, {@code /.well-known/*} included); the manifest is open only at the exact path; the token's {@code aud} must equal the
 * {@code serverId}; the configuration path needs a token of purpose {@code connector-config} and no configuration held; every other
 * path is 409 {@code config_missing} without one, and the MCP endpoint is 503 {@code connection_not_approved} until the leg to the foreign
 * server is approved. Order as in {@code receiverAnswer} of the contracts: segment, manifest, token (401), configuration path, 409, 503.
 */
public class InternalJwtFilter extends OncePerRequestFilter implements Ordered {

    private static final Logger LOG = LoggerFactory.getLogger(InternalJwtFilter.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * Request attribute with the {@code serverId} the filter verified in connector mode (the path segment the token's {@code aud} equals).
     * The application must read the server from here and not parse its own path variable.
     */
    public static final String SERVER_ID_ATTRIBUTE = InternalJwtFilter.class.getName() + ".serverId";

    /** After the correlation id (10), before the credential (20). */
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 15;

    private static final Set<String> METHODS_WITHOUT_BODY = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    /** Raw URI fragments a container may normalize away; such a request is never exempt from the check. */
    private static final Pattern SUSPICIOUS =
            Pattern.compile("(?i);|\\.\\.|%|\\\\|//");

    private final InternalJwtVerifier verifier;
    private final Set<String> unauthenticatedPaths;
    private final long maxRequestBody;
    private final AuditLogger audit;
    private final MissingTokenEventLimiter missingTokenEvents;
    private final String jwtHeader;
    private final IntermediaryTokenVerifier intermediary;
    private final boolean reasonOnEveryRefusal;
    private final ConnectorRegistry connectors;
    private final ConnectorPolicyData connectorPolicyData;

    /** C14: the body of a configuration push is at most 256 KiB, whatever the general limit. */
    private static final long MAX_CONNECTOR_CONFIG_BODY = 256L * 1024;

    /** Without an audit logger the refusals reach only the application log; for tests of the check itself. */
    public InternalJwtFilter(InternalJwtVerifier verifier, List<String> unauthenticatedPaths, long maxRequestBody) {
        this(verifier, unauthenticatedPaths, maxRequestBody, null);
    }

    /** As below, with the default cap on {@code missing_token} events and its counter in a registry of its own. */
    public InternalJwtFilter(InternalJwtVerifier verifier, List<String> unauthenticatedPaths, long maxRequestBody,
                             AuditLogger audit) {
        this(verifier, unauthenticatedPaths, maxRequestBody, audit,
                new MissingTokenEventLimiter(MissingTokenEventLimiter.DEFAULT_PER_SECOND, System::nanoTime,
                        new SimpleMeterRegistry()));
    }

    /** The internal JWT in {@code Authorization}, no check of an intermediary's token. */
    public InternalJwtFilter(InternalJwtVerifier verifier, List<String> unauthenticatedPaths, long maxRequestBody,
                             AuditLogger audit, MissingTokenEventLimiter missingTokenEvents) {
        this(verifier, unauthenticatedPaths, maxRequestBody, audit, missingTokenEvents, HeaderNames.AUTHORIZATION, null);
    }

    /**
     * @param audit              receives an {@code authentication} event (C8) for every refused request; may be {@code null}
     * @param missingTokenEvents decides which events for a request without a usable token are written and logged; the others are only counted
     * @param jwtHeader          the header the internal JWT is read from; with a name other than {@code Authorization} that header is the only
     *                           source (one occurrence, a bare compact JWS) and a token in {@code Authorization} is never taken for it
     * @param intermediary       checks the token an intermediary sends in {@code Authorization}; {@code null} for no check. Needs a
     *                           {@code jwtHeader} other than {@code Authorization}: both tokens cannot share one header
     */
    public InternalJwtFilter(InternalJwtVerifier verifier, List<String> unauthenticatedPaths, long maxRequestBody,
                             AuditLogger audit, MissingTokenEventLimiter missingTokenEvents, String jwtHeader,
                             IntermediaryTokenVerifier intermediary) {
        this(verifier, unauthenticatedPaths, maxRequestBody, audit, missingTokenEvents, jwtHeader, intermediary, null, null);
    }

    /**
     * @param connectors          the servers a receiver in connector mode fronts; {@code null} for a receiver of one server. The verifier must be
     *                            in {@link ReceiverMode#CONNECTOR} then, so that {@code aud} is checked against the path
     * @param connectorPolicyData the policy data the filter keeps per server; required with {@code connectors}
     */
    public InternalJwtFilter(InternalJwtVerifier verifier, List<String> unauthenticatedPaths, long maxRequestBody,
                             AuditLogger audit, MissingTokenEventLimiter missingTokenEvents, String jwtHeader,
                             IntermediaryTokenVerifier intermediary, ConnectorRegistry connectors, ConnectorPolicyData connectorPolicyData) {
        if ((connectors == null) != (connectorPolicyData == null)) {
            throw new IllegalArgumentException("a receiver of many servers needs both the registry and the policy data store");
        }
        this.connectors = connectors;
        this.connectorPolicyData = connectorPolicyData;
        if (!HeaderNames.allowedForJwt(jwtHeader)) {
            throw new IllegalArgumentException("the header of the internal JWT must be Authorization or an X- name that is not reserved, got '"
                    + jwtHeader + "'");
        }
        if (intermediary != null && HeaderNames.isAuthorization(jwtHeader)) {
            throw new IllegalArgumentException("the check of the intermediary's token needs the internal JWT in a header other than Authorization");
        }
        this.jwtHeader = jwtHeader;
        this.intermediary = intermediary;
        this.reasonOnEveryRefusal = intermediary != null || !HeaderNames.isAuthorization(jwtHeader);
        this.audit = audit;
        this.missingTokenEvents = missingTokenEvents;
        this.verifier = verifier;
        for (String path : unauthenticatedPaths) {
            if (!path.startsWith("/") || SUSPICIOUS.matcher(path).find() || path.contains("*")) {
                throw new IllegalArgumentException("unauthenticated paths must be exact paths, got '" + path + "'");
            }
        }
        this.unauthenticatedPaths = Set.copyOf(unauthenticatedPaths);
        this.maxRequestBody = maxRequestBody;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String raw = request.getRequestURI();
        String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
        if (raw == null || !raw.startsWith(contextPath)) {
            return false;
        }
        String rawPath = raw.substring(contextPath.length());
        if (SUSPICIOUS.matcher(rawPath).find()) {
            return false;
        }
        String normalized = normalizedPath(request);
        if (!rawPath.equals(normalized)) {
            return false;
        }
        return unauthenticatedPaths.contains(normalized)
                || (connectors == null && "GET".equals(request.getMethod()) && McpRequestClassifier.MANIFEST_PATH.equals(normalized));
    }

    /** The raw path without the context path, as routing in connector mode sees it. */
    private static String rawPath(HttpServletRequest request) {
        String raw = request.getRequestURI() == null ? "" : request.getRequestURI();
        String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
        return raw.startsWith(contextPath) ? raw.substring(contextPath.length()) : raw;
    }

    /** A raw path the container would leave as it is: only then may it be taken for the exact open path of the manifest. */
    private static boolean literal(HttpServletRequest request) {
        String raw = rawPath(request);
        return !SUSPICIOUS.matcher(raw).find() && raw.equals(normalizedPath(request));
    }

    /**
     * Whether a request this filter let through is a JSON-RPC {@code initialize}, read from the body it buffered. The
     * transport opens a session for every {@code initialize}, with or without an {@code Mcp-Session-Id}. A request whose
     * body this filter did not buffer counts as one, so a caller that limits sessions errs on the side of refusing.
     */
    public static boolean isInitialize(ServletRequest request) {
        ServletRequest current = request;
        while (!(current instanceof CachedBodyRequest) && current instanceof ServletRequestWrapper wrapper) {
            current = wrapper.getRequest();
        }
        if (!(current instanceof CachedBodyRequest buffered)) {
            return true;
        }
        JsonNode message = StrictJson.parse(buffered.body());
        JsonNode method = message == null ? null : message.get("method");
        return method != null && method.isString() && "initialize".equals(method.asString());
    }

    /** The path the container resolved: servlet path plus path info, as routing sees it. */
    static String normalizedPath(HttpServletRequest request) {
        String servletPath = request.getServletPath() == null ? "" : request.getServletPath();
        String pathInfo = request.getPathInfo() == null ? "" : request.getPathInfo();
        return servletPath + pathInfo;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long start = System.nanoTime();
        ConnectorRoute route = null;
        if (connectors != null) {
            Optional<ConnectorRoute> routed = ConnectorRoute.parse(rawPath(request));
            // The container dispatches on the normalized path, so a spelling it would rewrite (;x=1, //, %6D, ..) must not reach any server.
            if (routed.isEmpty() || !literal(request)) {
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            route = routed.get();
            if (route.kind() == ConnectorRoute.Kind.MANIFEST && "GET".equals(request.getMethod())) {
                serveManifest(route.serverId(), response);
                return;
            }
        }
        // A JWT outside Authorization loses the protection RFC 9111 section 3.5 gives that header, so no answer may be stored by a shared cache.
        response.setHeader("Cache-Control", "no-store");
        List<String> carried = Collections.list(request.getHeaders(jwtHeader));
        if (carried.isEmpty()) {
            reject(request, response, InternalJwtRejection.MISSING_TOKEN, null, start);
            return;
        }
        String token = carried.size() == 1 ? tokenFrom(carried.getFirst()) : null;
        if (token == null) {
            reject(request, response, InternalJwtRejection.MALFORMED, null, start);
            return;
        }

        InternalJwtVerifier.CheckedToken checked;
        try {
            checked = route == null ? verifier.check(token) : verifier.check(token, route.serverId());
        } catch (InternalJwtRejectedException ex) {
            reject(request, response, ex.reason(), null, start);
            return;
        }

        CachedBodyRequest buffered;
        try {
            long limit = route != null && route.kind() == ConnectorRoute.Kind.CONFIG
                    ? Math.min(maxRequestBody, MAX_CONNECTOR_CONFIG_BODY) : maxRequestBody;
            buffered = METHODS_WITHOUT_BODY.contains(request.getMethod())
                    ? null : CachedBodyRequest.read(request, limit);
        } catch (CachedBodyRequest.BodyTooLargeException ex) {
            writeError(response, HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE, badRequestCode(request), null,
                    "The request body is too large.");
            return;
        }
        HttpServletRequest forwarded = buffered == null ? request : buffered;
        RequestBinding binding;
        try {
            byte[] body = buffered == null ? new byte[0] : buffered.body();
            String requestId = singleHeader(request, CorrelationIdFilter.HEADER);
            binding = route == null
                    ? McpRequestClassifier.classify(request.getMethod(), normalizedPath(request), body, requestId)
                    : McpRequestClassifier.classify(request.getMethod(), route.innerPath(), body, requestId, true)
                            .underServer(route.serverId());
        } catch (McpRequestClassifier.InvalidRequestException ex) {
            writeError(response, HttpServletResponse.SC_BAD_REQUEST, badRequestCode(request), null,
                    "The request body must be a single JSON object.");
            return;
        }

        CallerContext caller;
        try {
            caller = verifier.bind(checked, binding);
        } catch (InternalJwtRejectedException ex) {
            reject(request, response, ex.reason(), binding, start);
            return;
        }
        if (intermediary != null) {
            try {
                intermediary.verify(Collections.list(request.getHeaders(HeaderNames.AUTHORIZATION)));
            } catch (InternalJwtRejectedException ex) {
                reject(request, response, ex.reason(), binding, start);
                return;
            }
        }
        if (route != null) {
            if (route.kind() == ConnectorRoute.Kind.CONFIG && !"POST".equals(request.getMethod()) && !"DELETE".equals(request.getMethod())) {
                response.setHeader("Allow", "POST, DELETE");
                response.setStatus(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
                return;
            }
            if (answerForServer(route, binding, caller, buffered, request, response)) {
                return;
            }
        } else if (binding.refusedUntilSupported()) {
            refuseMethod(response, binding, buffered);
            return;
        }
        if (route != null) {
            forwarded.setAttribute(SERVER_ID_ATTRIBUTE, route.serverId());
        }
        CallerContext.bind(caller);
        try {
            chain.doFilter(forwarded, response);
        } finally {
            CallerContext.clear();
        }
    }

    /** The manifest of a server of the connector, open like the one at the origin of a native server. 409 without a configuration, 503 while the catalog is not built. */
    private void serveManifest(String serverId, HttpServletResponse response) throws IOException {
        if (!connectors.configHeld(serverId)) {
            writeJson(response, HttpServletResponse.SC_CONFLICT, configMissing(serverId));
            return;
        }
        Optional<String> manifest = connectors.manifest(serverId);
        if (manifest.isEmpty()) {
            writeJson(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "{\"error\":\"catalog_pending\"}");
            return;
        }
        response.setHeader("Cache-Control", "no-store");
        writeJson(response, HttpServletResponse.SC_OK, manifest.get());
    }

    private static String configMissing(String serverId) {
        return "{\"error\":\"config_missing\",\"serverId\":\"" + serverId + "\"}";
    }

    /**
     * What a receiver of many servers answers by itself to a request whose token is verified, in the order of {@code receiverAnswer}: the
     * configuration path, then 409 {@code config_missing} (before any session is looked up), the policy data push, 503
     * {@code connection_not_approved} for the MCP endpoint, and 409 {@code policy_data_stale} for a call, a read and a prompt.
     *
     * @return true when the request was answered, false when it goes on to the application
     */
    private boolean answerForServer(ConnectorRoute route, RequestBinding binding, CallerContext caller, CachedBodyRequest buffered,
                                    HttpServletRequest request, HttpServletResponse response) throws IOException {
        String serverId = route.serverId();
        if (binding.kind() == RequestBinding.Kind.CONNECTOR_CONFIG) {
            ConnectorRegistry.Answer answer = "DELETE".equals(request.getMethod())
                    ? connectors.removeConfig(serverId, caller.policyRevision())
                    : connectors.acceptConfig(serverId, caller.policyRevision(), buffered.body());
            if ("DELETE".equals(request.getMethod()) && answer.status() / 100 == 2) {
                connectorPolicyData.forget(serverId);
            }
            if (answer.json() == null) {
                response.setStatus(answer.status());
            } else {
                writeJson(response, answer.status(), answer.json());
            }
            return true;
        }
        if (!connectors.configHeld(serverId)) {
            writeJson(response, HttpServletResponse.SC_CONFLICT, configMissing(serverId));
            return true;
        }
        if (binding.kind() == RequestBinding.Kind.POLICY_DATA) {
            acceptPolicyData(serverId, caller, buffered, response);
            return true;
        }
        if (route.kind() != ConnectorRoute.Kind.MCP) {
            return false;
        }
        if (!connectors.connectionApproved(serverId)) {
            writeJson(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "{\"error\":\"connection_not_approved\"}");
            return true;
        }
        String method = switch (binding.kind()) {
            case TOOL_CALL -> "tools/call";
            case RESOURCE_READ -> "resources/read";
            case PROMPT_GET -> "prompts/get";
            default -> null;
        };
        if (method == null) {
            return false;
        }
        // Only the staleness is answered here; a client that is not allowed is refused by the application, in the bytes of a native server.
        PolicyDataGate.ClientDecision gate = connectorPolicyData.decide(serverId, true,
                caller.policyRevision() > 0 ? OptionalLong.of(caller.policyRevision()) : OptionalLong.empty(), method, caller.client(),
                Optional.ofNullable(caller.principalType()));
        if (gate.allowed() || !"policy_data_stale".equals(gate.reason())) {
            return false;
        }
        OptionalLong heldRevision = connectorPolicyData.revision(serverId);
        LOG.info("event=policy_data_stale server={} held={} required={}", serverId,
                heldRevision.isPresent() ? heldRevision.getAsLong() : "none", caller.policyRevision());
        writeJson(response, HttpServletResponse.SC_CONFLICT, "{\"error\":\"policy_data_stale\",\"heldRevision\":"
                + (heldRevision.isPresent() ? Long.toString(heldRevision.getAsLong()) : "null")
                + ",\"requiredRevision\":" + caller.policyRevision() + "}");
        return true;
    }

    /** The push of the policy data of one server: kept per server, the answer the one of C14 with {@code gate: ok} (a foreign server has no policies to gate). */
    private void acceptPolicyData(String serverId, CallerContext caller, CachedBodyRequest buffered, HttpServletResponse response)
            throws IOException {
        PolicyData data;
        try {
            data = PolicyData.parse(buffered.body());
        } catch (IllegalArgumentException ex) {
            writeJson(response, HttpServletResponse.SC_BAD_REQUEST, invalidRequest(ex.getMessage()));
            return;
        }
        if (data.revision() != caller.policyRevision()) {
            writeJson(response, HttpServletResponse.SC_BAD_REQUEST, invalidRequest("the revision of the body differs from prv of the token"));
            return;
        }
        ConnectorPolicyData.Pushed pushed = connectorPolicyData.accept(serverId, data);
        writeJson(response, HttpServletResponse.SC_OK,
                "{\"revision\":" + pushed.revision() + ",\"accepted\":" + pushed.accepted() + ",\"gate\":\"ok\"}");
    }

    private static String invalidRequest(String message) {
        return "{\"error\":\"invalid_request\",\"message\":" + JSON.writeValueAsString(message) + "}";
    }

    private static void writeJson(HttpServletResponse response, int status, String json) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(json);
    }

    /**
     * The token was valid, but the starter serves no resources, prompts, completions or logging yet and declares none of them (CC-259),
     * so the call gets what a server without the method answers: JSON-RPC {@code -32601}. Refused here, before the MCP transport, so
     * no handler Spring AI wires up by itself can answer it. Status 200 as the SDK sends for an unknown method; a 404 would read as a lost session.
     */
    private static void refuseMethod(HttpServletResponse response, RequestBinding binding, CachedBodyRequest buffered) throws IOException {
        LOG.warn("event=mcp_method_refused method={} reason=not_served", binding.refusedMethod());
        JsonNode message = StrictJson.parse(buffered.body());
        JsonNode id = message == null ? null : message.get("id");
        if (id == null) {
            // A notification has no id and gets no JSON-RPC response; the transport answers it 202.
            response.setStatus(HttpServletResponse.SC_ACCEPTED);
            return;
        }
        String echoedId = id.isString() || id.isIntegralNumber() ? JSON.writeValueAsString(id) : "null";
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"jsonrpc\":\"2.0\",\"id\":" + echoedId
                + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}");
    }

    private String tokenFrom(String value) {
        if (HeaderNames.isAuthorization(jwtHeader)) {
            return bearerToken(value);
        }
        return value.isEmpty() || value.chars().anyMatch(Character::isWhitespace) ? null : value;
    }

    private static String bearerToken(String header) {
        if (header.length() < 7 || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        String token = header.substring(7).trim();
        return token.isEmpty() ? null : token;
    }

    private static String singleHeader(HttpServletRequest request, String name) {
        List<String> values = Collections.list(request.getHeaders(name));
        return values.size() == 1 ? values.getFirst() : null;
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, InternalJwtRejection reason,
                        RequestBinding binding, long start) throws IOException {
        String kind = binding == null ? "-" : binding.kind().name().toLowerCase(Locale.ROOT);
        // One decision for the log line and the audit event: a flood without a usable token fills neither.
        boolean report = !MissingTokenEventLimiter.covers(reason) || missingTokenEvents.tryAcquire(reason);
        if (reason.infrastructure()) {
            if (report) {
                LOG.error("event=internal_jwt_unverifiable reason={} method={} path=\"{}\" kind={}", reason.code(),
                        request.getMethod(), logSafe(normalizedPath(request)), kind);
                audit(request, reason, "upstream_unavailable", start);
            }
            response.setHeader("Retry-After", "5");
            writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "upstream_unavailable", null,
                    "The request could not be authenticated right now. Try again later.");
            return;
        }
        if (report) {
            LOG.warn("event=internal_jwt_rejected reason={} method={} path=\"{}\" kind={}", reason.code(),
                    request.getMethod(), logSafe(normalizedPath(request)), kind);
            audit(request, reason, "unauthenticated", start);
        }
        response.setHeader("WWW-Authenticate",
                reason == InternalJwtRejection.MISSING_TOKEN ? "Bearer" : "Bearer error=\"invalid_token\"");
        writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "unauthenticated",
                wellKnown(request) || reasonOnEveryRefusal ? reason.code() : null, "The request was not authenticated by the platform gateway.");
    }

    /**
     * The path as the container decoded it comes from a caller without a token: no quote or control character may close the field or
     * start a new log line, and its length is bounded. The same rule as the log fields of {@code PolicyEngine}.
     */
    private static String logSafe(String path) {
        String flat = path.replaceAll("[\\p{Cntrl}\"]", "'");
        return flat.length() > 300 ? flat.substring(0, 300) : flat;
    }

    private void audit(HttpServletRequest request, InternalJwtRejection reason, String errorCode, long start) {
        if (audit == null) {
            return;
        }
        long latencyMs = (System.nanoTime() - start) / 1_000_000L;
        Optional<ConnectorRoute> route = connectors == null ? Optional.empty() : ConnectorRoute.parse(rawPath(request));
        if (route.isPresent()) {
            audit.authenticationDenied(route.get().serverId(), reason.code(), errorCode, latencyMs);
        } else {
            audit.authenticationDenied(reason.code(), errorCode, latencyMs);
        }
    }

    private boolean wellKnown(HttpServletRequest request) {
        String path = normalizedPath(request);
        return path.startsWith("/.well-known/") || connectors != null && ConnectorRoute.parse(rawPath(request))
                .map(route -> route.innerPath().startsWith("/.well-known/")).orElse(false);
    }

    /** C14 names the refusal of a body on the well-known paths {@code invalid_request}; the MCP endpoint keeps {@code invalid_argument}. */
    private String badRequestCode(HttpServletRequest request) {
        return wellKnown(request) ? "invalid_request" : "invalid_argument";
    }

    /**
     * The 401 of a well-known path carries the C2 reason, as C14 documents (the gateway pulls and pushes there, and it is the one that needs
     * to know why). On the MCP endpoint the reason stays in the log and the audit event, as before, unless the internal JWT travels in a
     * header of its own or an intermediary's token is checked: the gateway then keeps its cached intermediary token only when the body names
     * a reason of the internal JWT, so every 401 has to name one.
     */
    private static void writeError(HttpServletResponse response, int status, String code, String reason, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        // Fixed texts only: nothing from the request is echoed.
        response.getWriter().write("{\"error\":\"" + code + "\"" + (reason == null ? "" : ",\"reason\":\"" + reason + "\"")
                + ",\"message\":\"" + message + "\"}");
    }
}
