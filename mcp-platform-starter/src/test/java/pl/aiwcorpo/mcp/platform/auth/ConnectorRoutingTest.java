package pl.aiwcorpo.mcp.platform.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import pl.aiwcorpo.mcp.platform.connector.ConnectorPolicyData;
import pl.aiwcorpo.mcp.platform.connector.ConnectorRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Routing of the connector filter: it works on the path the container dispatches on, and answers by itself where the contract says so. */
class ConnectorRoutingTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CALL = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"search_pages\",\"arguments\":{}}}";

    private final AtomicReference<String> removed = new AtomicReference<>();

    private final ConnectorRegistry registry = new ConnectorRegistry() {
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
            return Optional.of("{}");
        }

        @Override
        public Answer acceptConfig(String serverId, long tokenRevision, byte[] body) {
            return new Answer(200, "{}");
        }

        @Override
        public Answer removeConfig(String serverId, long tokenRevision) {
            removed.set(serverId);
            return new Answer(204, null);
        }
    };

    private static JsonNode vector(String name) throws Exception {
        try (InputStream in = ConnectorRoutingTest.class.getClassLoader()
                .getResourceAsStream("mcp-contracts/test-vectors/jwt/" + name + ".json")) {
            return JSON.readTree(in);
        }
    }

    private MockFilterChain run(String vectorName, ConnectorPolicyData policyData, String method, String uri, String servletPath, String body,
                                MockHttpServletResponse response) throws Exception {
        JsonNode source = vector(vectorName);
        InternalJwtFilter filter = new InternalJwtFilter(InternalJwtVectorsTest.verifierFor(source.get("verifier")),
                List.of("/actuator/health"), 1024 * 1024, null,
                new MissingTokenEventLimiter(MissingTokenEventLimiter.DEFAULT_PER_SECOND, System::nanoTime,
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                HeaderNames.AUTHORIZATION, null, registry, policyData);
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        request.setServletPath(servletPath);
        request.addHeader("Authorization", "Bearer " + source.get("token").asString());
        request.addHeader("X-Request-Id", source.get("request").get("xRequestId").asString());
        if (body != null) {
            request.setContent(body.getBytes(StandardCharsets.UTF_8));
            request.setContentType("application/json");
        }
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        return chain;
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "/s/mcp-wiki/mcp;x=1|/s/mcp-wiki/mcp",
            "/s/mcp-wiki//mcp|/s/mcp-wiki/mcp",
            "/s/mcp-wiki/%6Dcp|/s/mcp-wiki/mcp",
            "/s/mcp-wiki/x/../mcp|/s/mcp-wiki/mcp",
            "/s/mcp-wiki/../mcp-docs/mcp|/s/mcp-docs/mcp",
            "/s/mcp-wiki/mcp\\x|/s/mcp-wiki/mcp\\x"})
    void aSpellingTheContainerRewritesReachesNothing(String uri, String servletPath) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = run("connector-aud-equals-path", InternalJwtVectorsTest.currentPolicyData(), "POST", uri, servletPath, CALL, response);

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void aSpellingOfTheManifestIsRefusedToo() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = run("connector-aud-equals-path", InternalJwtVectorsTest.currentPolicyData(), "GET",
                "/s/mcp-wiki/.well-known/mcp-manifest;a=b", "/s/mcp-wiki/.well-known/mcp-manifest", null, response);

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void theApplicationGetsTheServerThatWasVerified() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = run("connector-aud-equals-path", InternalJwtVectorsTest.currentPolicyData(), "POST",
                "/s/mcp-wiki/mcp", "/s/mcp-wiki/mcp", CALL, response);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isNotNull();
        assertThat(chain.getRequest().getAttribute(InternalJwtFilter.SERVER_ID_ATTRIBUTE)).isEqualTo("mcp-wiki");
    }
}
