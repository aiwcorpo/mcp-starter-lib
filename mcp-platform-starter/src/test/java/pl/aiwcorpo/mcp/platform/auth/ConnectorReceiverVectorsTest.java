package pl.aiwcorpo.mcp.platform.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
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
import pl.aiwcorpo.mcp.platform.connector.ConnectorPolicyData;
import pl.aiwcorpo.mcp.platform.connector.ConnectorRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The {@code receiver} vectors of {@code connector-config} (mcp-contracts): what the connector answers under {@code /s/<serverId>/}, in the
 * order of {@code receiverAnswer}. The vector names the path by a word and whether the token is valid; the request below is the one a
 * gateway would send, with a token taken from the {@code jwt} vectors (the clock stands at the time those were made).
 */
class ConnectorReceiverVectorsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int RECEIVER_VECTORS = 13;

    record Vector(String name, JsonNode data) {
        @Override
        public String toString() {
            return name;
        }
    }

    static List<Vector> vectors() throws IOException {
        Resource[] resources = new PathMatchingResourcePatternResolver()
                .getResources("classpath*:mcp-contracts/test-vectors/connector-config/*.json");
        List<Vector> vectors = new ArrayList<>();
        for (Resource resource : resources) {
            try (InputStream in = resource.getInputStream()) {
                JsonNode data = JSON.readTree(in);
                if ("receiver".equals(data.path("kind").asString())) {
                    vectors.add(new Vector(resource.getFilename(), data));
                }
            }
        }
        vectors.sort(Comparator.comparing(Vector::name));
        return vectors;
    }

    static Stream<Arguments> receiverVectors() throws IOException {
        return vectors().stream().map(Arguments::of);
    }

    @Test
    void everyReceiverVectorIsRead() throws IOException {
        assertThat(vectors()).hasSize(RECEIVER_VECTORS);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("receiverVectors")
    void theFilterAnswersAsTheVectorSays(Vector vector) throws Exception {
        JsonNode input = vector.data().get("input");
        JsonNode expected = vector.data().get("expected");
        boolean configHeld = input.path("configHeld").asBoolean(true);
        boolean tlsApproved = input.path("tlsApproved").asBoolean(true);
        String catalog = input.path("catalog").asString("ready");
        boolean lastCatalogExists = input.path("lastCatalogExists").asBoolean(false);
        boolean manifestAvailable = "ready".equals(catalog) || ("failed".equals(catalog) && lastCatalogExists);
        ConnectorRegistry registry = new ConnectorRegistry() {
            @Override
            public boolean configHeld(String serverId) {
                return configHeld;
            }

            @Override
            public boolean connectionApproved(String serverId) {
                return tlsApproved;
            }

            @Override
            public Optional<String> manifest(String serverId) {
                return manifestAvailable ? Optional.of("{}") : Optional.empty();
            }

            @Override
            public Answer acceptConfig(String serverId, long tokenRevision, byte[] body) {
                return new Answer(200, "{}");
            }

            @Override
            public Answer removeConfig(String serverId, long tokenRevision) {
                return new Answer(204, null);
            }
        };
        JsonNode tokenSource = tokenVector(input.path("path").asString());
        InternalJwtFilter filter = new InternalJwtFilter(InternalJwtVectorsTest.verifierFor(tokenSource.get("verifier")),
                List.of("/actuator/health"), 1024 * 1024, null,
                new MissingTokenEventLimiter(MissingTokenEventLimiter.DEFAULT_PER_SECOND, System::nanoTime,
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                HeaderNames.AUTHORIZATION, null, registry, InternalJwtVectorsTest.currentPolicyData());

        MockHttpServletRequest request = request(input, tokenSource);
        if (input.path("tokenValid").asBoolean(true) && !"manifest".equals(input.path("path").asString())
                && input.has("serverIdSegment")) {
            request.addHeader("Authorization", "Bearer " + tokenSource.get("token").asString());
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(expected.get("status").asInt());
        if (expected.has("body")) {
            assertThat(JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8))).isEqualTo(expected.get("body"));
        }
        if (expected.get("status").asInt() != 200) {
            assertThat(chain.getRequest()).as("nothing but a 200 may reach the application").isNull();
        }
    }

    /** A request that has a valid token for the word the vector uses for the path. */
    private static JsonNode tokenVector(String path) throws IOException {
        String name = "config".equals(path) ? "valid-connector-config-push" : "connector-aud-equals-path";
        try (InputStream in = ConnectorReceiverVectorsTest.class.getClassLoader()
                .getResourceAsStream("mcp-contracts/test-vectors/jwt/" + name + ".json")) {
            return JSON.readTree(in);
        }
    }

    private static MockHttpServletRequest request(JsonNode input, JsonNode tokenSource) {
        if (!input.has("serverIdSegment")) {
            MockHttpServletRequest origin = new MockHttpServletRequest("GET", "/.well-known/mcp-manifest");
            origin.setServletPath("/.well-known/mcp-manifest");
            return origin;
        }
        String base = "/s/" + input.get("serverIdSegment").asString();
        String word = input.get("path").asString();
        String method = "manifest".equals(word) || "manifest-lookalike".equals(word) ? "GET" : "POST";
        String path = switch (word) {
            case "manifest" -> base + "/.well-known/mcp-manifest";
            case "manifest-lookalike" -> base + "/.well-known/mcp-manifest-lookalike";
            case "config" -> base + "/.well-known/mcp-connector-config";
            case "mcp" -> base + "/mcp";
            default -> throw new IllegalArgumentException("unknown path word " + word);
        };
        MockHttpServletRequest http = new MockHttpServletRequest(method, path);
        http.setServletPath(path);
        if ("POST".equals(method) && "mcp".equals(word)) {
            http.setContent(("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\""
                    + tokenSource.get("request").get("toolName").asString() + "\",\"arguments\":{}}}").getBytes(StandardCharsets.UTF_8));
            http.setContentType("application/json");
        }
        http.addHeader("X-Request-Id", tokenSource.get("request").get("xRequestId").asString());
        return http;
    }
}
