package pl.aiwcorpo.mcp.platform.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import pl.aiwcorpo.mcp.platform.connector.ConnectorPolicyData;
import pl.aiwcorpo.mcp.platform.connector.ConnectorRegistry;
import pl.aiwcorpo.mcp.platform.policy.PolicyData;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Every JWT vector of mcp-contracts ({@code test-vectors/jwt}, read from the {@code test-vectors} jar) gives the
 * expected result and reason, first on the verifier and then, for vectors addressed to an MCP server, on the
 * HTTP filter with the request the vector describes.
 */
class InternalJwtVectorsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ROOT = "mcp-contracts/test-vectors/";

    /** Files in test-vectors/jwt of mcp-contracts 9.0.0: the 105 of 8.1.0 and 20 for the receiver in connector mode (path server, purpose, prompt claim). */
    private static final int EXPECTED_VECTORS = 125;

    record Vector(String name, JsonNode data) {
        @Override
        public String toString() {
            return name;
        }
    }

    static List<Vector> vectors() throws IOException {
        Resource[] resources = new PathMatchingResourcePatternResolver()
                .getResources("classpath*:" + ROOT + "jwt/*.json");
        List<Vector> vectors = new ArrayList<>();
        for (Resource resource : resources) {
            try (InputStream in = resource.getInputStream()) {
                vectors.add(new Vector(resource.getFilename(), JSON.readTree(in)));
            }
        }
        vectors.sort(Comparator.comparing(Vector::name));
        return vectors;
    }

    /** The manifest is served without a token: no verifier is involved, only the filter lets it through. */
    private static boolean opensTheManifest(Vector vector) {
        JsonNode request = vector.data().get("request");
        return "http".equals(request.get("kind").asString()) && "GET".equals(request.get("method").asString())
                && ("/.well-known/mcp-manifest".equals(request.get("path").asString())
                || request.get("path").asString().matches("/s/[^/]+/\\.well-known/mcp-manifest"));
    }

    private static boolean isConnector(JsonNode settings) {
        return "connector".equals(settings.path("receiverMode").asString(""));
    }

    /** The servers the connector vectors address all hold a configuration and an approved connection; the policy data is as new as any token. */
    static final ConnectorRegistry REGISTRY = new ConnectorRegistry() {
        @Override
        public boolean configHeld(String serverId) {
            return true;
        }

        @Override
        public boolean connectionApproved(String serverId) {
            return true;
        }

        @Override
        public Optional<String> manifest(String serverId) {
            return Optional.of("{\"serverId\":\"" + serverId + "\"}");
        }

        @Override
        public Answer acceptConfig(String serverId, long tokenRevision, byte[] body) {
            return new Answer(200, "{\"accepted\":true}");
        }

        @Override
        public Answer removeConfig(String serverId, long tokenRevision) {
            return new Answer(204, null);
        }
    };

    static ConnectorPolicyData currentPolicyData() {
        ConnectorPolicyData data = new ConnectorPolicyData();
        for (String server : List.of("mcp-wiki", "mcp-docs")) {
            data.accept(server, new PolicyData(9007199254740991L, Optional.empty(), "[]", List.of("claude-code"), List.of()));
        }
        return data;
    }

    static Stream<Arguments> allVectors() throws IOException {
        return vectors().stream().filter(v -> !opensTheManifest(v)).map(Arguments::of);
    }

    /** A header sent twice is a fact about the request, not the token: only the filter can see it. */
    static Stream<Arguments> verifierVectors() throws IOException {
        return allVectors().filter(a -> !((Vector) a.get()[0]).data().get("request").has("headerOccurrences"));
    }

    static Stream<Arguments> serverVectors() throws IOException {
        return vectors().stream()
                .filter(v -> !"mcp-credential-broker".equals(v.data().get("verifier").get("audience").asString()))
                .map(Arguments::of);
    }

    @Test
    void theWholeDirectoryIsRead() throws IOException {
        assertThat(vectors()).hasSize(EXPECTED_VECTORS);
        Set<String> reasons = new java.util.TreeSet<>();
        vectors().forEach(v -> {
            JsonNode reason = v.data().get("expected").get("reason");
            if (reason != null) {
                reasons.add(reason.asString());
            }
        });
        assertThat(reasons).as("every rejection reason of the contract has a vector")
                .containsAll(Arrays.stream(InternalJwtRejection.values()).filter(r -> !r.infrastructure())
                        .filter(r -> r != InternalJwtRejection.MALFORMED)
                        .map(InternalJwtRejection::code).toList());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("verifierVectors")
    void verifierAgreesWithTheVector(Vector vector) throws Exception {
        JsonNode data = vector.data();
        JsonNode expected = data.get("expected");
        InternalJwtVerifier verifier = verifierFor(data.get("verifier"));
        IntermediaryTokenVerifier intermediary = intermediaryFor(data.get("verifier"));
        String token = data.get("token").isNull() ? null : data.get("token").asString();
        RequestBinding binding = bindingFor(data.get("request"));
        JsonNode request = data.get("request");
        List<String> authorization = request.has("intermediaryToken")
                ? List.of("Bearer " + request.get("intermediaryToken").asString()) : List.of();

        if (expected.get("valid").asBoolean()) {
            CallerContext caller = verifier.verify(token, binding);
            if (intermediary != null) {
                intermediary.verify(authorization);
            }
            JsonNode claims = data.get("claims");
            assertThat(caller.subject()).isEqualTo(claims.get("sub").asString());
            assertThat(caller.requestId()).isEqualTo(claims.get("rid").asString());
            assertThat(caller.policyRevision()).isEqualTo(claims.get("prv").asLong());
            assertThat(caller.tool()).isEqualTo(claims.has("tool") ? claims.get("tool").asString() : null);
            assertThat(caller.principalType()).isEqualTo(claims.has("pty") ? claims.get("pty").asString() : null);
            assertThat(caller.actorSub()).isEqualTo(claims.has("act") ? claims.get("act").get("sub").asString() : null);
            assertThat(caller.actorClient()).isEqualTo(claims.has("act") ? claims.get("act").get("azp").asString() : null);
            assertThat(expected.get("httpStatus").asInt()).isEqualTo(200);
        } else {
            assertThatThrownBy(() -> {
                verifier.verify(token, binding);
                if (intermediary != null) {
                    intermediary.verify(authorization);
                }
            })
                    .isInstanceOf(InternalJwtRejectedException.class)
                    .extracting(ex -> ((InternalJwtRejectedException) ex).reason().code())
                    .isEqualTo(expected.get("reason").asString());
            assertThat(expected.get("httpStatus").asInt()).isEqualTo(401);
        }
    }

    @Test
    void theManifestIgnoresAnAuthorizationHeaderAndTheOtherWellKnownPathStillNeedsOne() throws Exception {
        JsonNode settings = vectors().stream().filter(v -> v.name().equals("valid-manifest-without-token.json"))
                .findFirst().orElseThrow().data().get("verifier");
        InternalJwtFilter filter = new InternalJwtFilter(verifierFor(settings), List.of("/actuator/health"), 1024 * 1024);

        MockHttpServletRequest manifest = new MockHttpServletRequest("GET", "/.well-known/mcp-manifest");
        manifest.setServletPath("/.well-known/mcp-manifest");
        manifest.addHeader("Authorization", "Bearer not-a-jwt");
        MockFilterChain manifestChain = new MockFilterChain();
        MockHttpServletResponse manifestResponse = new MockHttpServletResponse();
        filter.doFilter(manifest, manifestResponse, manifestChain);
        assertThat(manifestChain.getRequest()).as("the manifest is open").isNotNull();
        assertThat(manifestResponse.getStatus()).isEqualTo(200);

        MockHttpServletRequest policyData = new MockHttpServletRequest("POST", "/.well-known/mcp-policy-data");
        policyData.setServletPath("/.well-known/mcp-policy-data");
        policyData.setContent("{}".getBytes(StandardCharsets.UTF_8));
        MockFilterChain policyChain = new MockFilterChain();
        MockHttpServletResponse policyResponse = new MockHttpServletResponse();
        filter.doFilter(policyData, policyResponse, policyChain);
        assertThat(policyChain.getRequest()).isNull();
        assertThat(policyResponse.getStatus()).isEqualTo(401);

        MockHttpServletRequest postToManifest = new MockHttpServletRequest("POST", "/.well-known/mcp-manifest");
        postToManifest.setServletPath("/.well-known/mcp-manifest");
        MockFilterChain postChain = new MockFilterChain();
        MockHttpServletResponse postResponse = new MockHttpServletResponse();
        filter.doFilter(postToManifest, postResponse, postChain);
        assertThat(postChain.getRequest()).as("only GET is open").isNull();
        assertThat(postResponse.getStatus()).isEqualTo(401);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("serverVectors")
    void filterAnswersWithTheVectorsHttpStatus(Vector vector) throws Exception {
        JsonNode data = vector.data();
        JsonNode settings = data.get("verifier");
        String jwtHeader = settings.path("header").asString("Authorization");
        InternalJwtFilter filter = new InternalJwtFilter(verifierFor(settings), List.of("/actuator/health"), 1024 * 1024, null,
                new MissingTokenEventLimiter(MissingTokenEventLimiter.DEFAULT_PER_SECOND, System::nanoTime,
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                jwtHeader, intermediaryFor(settings), isConnector(settings) ? REGISTRY : null,
                isConnector(settings) ? currentPolicyData() : null);
        MockHttpServletRequest request = httpRequestFor(data.get("request"));
        boolean customHeader = !"Authorization".equals(jwtHeader);
        if (!data.get("token").isNull()) {
            int occurrences = data.get("request").path("headerOccurrences").asInt(1);
            for (int i = 0; i < occurrences; i++) {
                request.addHeader(jwtHeader, customHeader ? data.get("token").asString() : "Bearer " + data.get("token").asString());
            }
        }
        if (data.get("request").has("authorization")) {
            request.addHeader("Authorization", data.get("request").get("authorization").asString());
        }
        if (data.get("request").has("intermediaryToken")) {
            request.addHeader("Authorization", "Bearer " + data.get("request").get("intermediaryToken").asString());
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        int expected = data.get("expected").get("httpStatus").asInt();
        if (expected == 200 && opensTheManifest(vector) && isConnector(settings)) {
            assertThat(chain.getRequest()).as("the connector answers its manifest itself").isNull();
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getContentAsString()).contains("\"serverId\":\"mcp-wiki\"");
        } else if (expected == 200 && isConnector(settings) && data.get("request").path("path").asString().endsWith("/.well-known/mcp-connector-config")) {
            assertThat(chain.getRequest()).as("the connector takes the configuration itself").isNull();
            assertThat(response.getStatus()).isIn(200, 204);
        } else if (expected == 200 && isServedByNoOne(data.get("request")) && !isConnector(settings)) {
            // The token is valid (the verifier test above says so), but the starter serves no resources yet: it answers -32601 itself.
            assertThat(chain.getRequest()).as("resources are not served, the request must not reach the MCP endpoint").isNull();
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getContentAsString()).contains("\"code\":-32601");
        } else if (expected == 200) {
            assertThat(chain.getRequest()).as("the request reached the MCP endpoint").isNotNull();
            assertThat(response.getStatus()).isEqualTo(200);
        } else {
            assertThat(chain.getRequest()).as("the request must not reach the MCP endpoint").isNull();
            assertThat(response.getStatus()).isEqualTo(expected);
            assertThat(response.getContentAsString()).contains("\"error\":\"unauthenticated\"");
        }
        if (!opensTheManifest(vector)) {
            assertThat(response.getHeader("Cache-Control")).as("no answer of an authenticated path may be stored").isEqualTo("no-store");
        }
    }

    private static boolean isServedByNoOne(JsonNode request) {
        return "jsonrpc".equals(request.get("kind").asString()) && request.get("method").asString().startsWith("resources/");
    }

    static InternalJwtVerifier verifierFor(JsonNode settings) throws Exception {
        Clock clock = Clock.fixed(Instant.parse(settings.get("now").asString()), ZoneOffset.UTC);
        InMemoryJtiReplayStore store = new InMemoryJtiReplayStore(clock);
        for (JsonNode seen : settings.get("seenJtis")) {
            store.firstUse(seen.asString(), clock.instant().plusSeconds(3600));
        }
        String jwks = read(ROOT + settings.get("jwks").asString());
        return new InternalJwtVerifier(new InternalJwtVerifier.Settings(
                settings.get("issuer").asString(), settings.get("audience").asString(),
                Duration.ofSeconds(settings.get("clockSkewSeconds").asLong()),
                Duration.ofSeconds(settings.get("maxLifetimeSeconds").asLong()),
                settings.get("allowTestKeys").asBoolean(),
                settings.path("devstackProfile").asBoolean(false),
                switch (settings.path("receiverMode").asString("")) {
                    case "adapter" -> ReceiverMode.ADAPTER;
                    case "connector" -> ReceiverMode.CONNECTOR;
                    default -> ReceiverMode.NATIVE;
                }),
                JwksGatewayKeys.of(jwks), store, clock, null);
    }

    /** The check of the intermediary's token a vector's verifier asks for, or {@code null}. */
    static IntermediaryTokenVerifier intermediaryFor(JsonNode settings) throws IOException {
        JsonNode intermediary = settings.get("intermediary");
        if (intermediary == null) {
            return null;
        }
        Clock clock = Clock.fixed(Instant.parse(settings.get("now").asString()), ZoneOffset.UTC);
        String jwks = read(ROOT + intermediary.get("jwks").asString());
        return new IntermediaryTokenVerifier(intermediary.get("issuer").asString(), intermediary.get("audience").asString(),
                IntermediaryTokenVerifier.DEFAULT_ALGORITHMS, () -> jwks, clock, Duration.ofMinutes(10), Duration.ofHours(1), Duration.ofSeconds(30));
    }

    /** The binding a server (or, for the broker's vectors, the broker) derives from the request. */
    static RequestBinding bindingFor(JsonNode request) {
        RequestBinding binding = bindingWithoutServer(request);
        return request.has("pathServerId") ? binding.underServer(request.get("pathServerId").asString()) : binding;
    }

    private static RequestBinding bindingWithoutServer(JsonNode request) {
        String rid = request.get("xRequestId").asString();
        String method = request.get("method").asString();
        if ("jsonrpc".equals(request.get("kind").asString())) {
            if ("tools/call".equals(method)) {
                return RequestBinding.toolCall(request.get("toolName").asString(), rid);
            }
            if ("resources/read".equals(method)) {
                return RequestBinding.resourceRead(request.get("uri").asString(), rid);
            }
            if (McpRequestClassifier.RESOURCE_LIST_METHODS.contains(method)) {
                return RequestBinding.resourceList(rid);
            }
            if ("prompts/get".equals(method) && request.has("pathServerId")) {
                return RequestBinding.promptGet(request.get("promptName").asString(), rid);
            }
            return McpRequestClassifier.PROTOCOL_METHODS.contains(method)
                    ? RequestBinding.protocol(rid) : RequestBinding.other(rid);
        }
        String path = request.get("path").asString();
        if (("POST".equals(method) && ("/v1/credentials/resolve".equals(path) || "/v1/authenticator/verify".equals(path)
                || "/v1/authenticator/invalidate-codes".equals(path)))
                || ("GET".equals(method) && "/v1/authenticator".equals(path))) {
            return RequestBinding.toolScoped(rid);
        }
        if ("GET".equals(method) && "/v1/systems".equals(path)) {
            return RequestBinding.protocol(rid);
        }
        String inner = request.has("pathServerId") ? path.substring(("/s/" + request.get("pathServerId").asString()).length()) : path;
        if ("POST".equals(method) && "/.well-known/mcp-policy-data".equals(inner)) {
            return RequestBinding.policyData(rid);
        }
        if (request.has("pathServerId") && ("POST".equals(method) || "DELETE".equals(method))
                && "/.well-known/mcp-connector-config".equals(inner)) {
            return RequestBinding.connectorConfig(rid);
        }
        return RequestBinding.other(rid);
    }

    static MockHttpServletRequest httpRequestFor(JsonNode request) {
        MockHttpServletRequest http;
        if ("jsonrpc".equals(request.get("kind").asString())) {
            String mcpPath = request.has("pathServerId") ? "/s/" + request.get("pathServerId").asString() + "/mcp" : "/mcp";
            http = new MockHttpServletRequest("POST", mcpPath);
            http.setServletPath(mcpPath);
            String method = request.get("method").asString();
            String body = "tools/call".equals(method)
                    ? "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\""
                            + request.get("toolName").asString() + "\",\"arguments\":{}}}"
                    : "resources/read".equals(method)
                    ? "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"resources/read\",\"params\":{\"uri\":\""
                            + request.get("uri").asString() + "\"}}"
                    : "prompts/get".equals(method) && request.has("promptName")
                    ? "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"prompts/get\",\"params\":{\"name\":\""
                            + request.get("promptName").asString() + "\"}}"
                    : "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\"}";
            http.setContent(body.getBytes(StandardCharsets.UTF_8));
            http.setContentType("application/json");
        } else {
            http = new MockHttpServletRequest(request.get("method").asString(), request.get("path").asString());
            http.setServletPath(request.get("path").asString());
        }
        http.addHeader("X-Request-Id", request.get("xRequestId").asString());
        return http;
    }

    static String read(String classpathResource) throws IOException {
        try (InputStream in = InternalJwtVectorsTest.class.getClassLoader().getResourceAsStream(classpathResource)) {
            assertThat(in).as(classpathResource).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
