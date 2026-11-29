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
import pl.aiwcorpo.mcp.platform.policy.PolicyData;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Routing of the connector filter: it works on the path the container dispatches on, and answers by itself where the contract says so. */
class ConnectorRoutingTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CALL = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"search_pages\",\"arguments\":{}}}";

    private final AtomicReference<String> removed = new AtomicReference<>();
    private final AtomicReference<Long> removedAtRevision = new AtomicReference<>();
    private int removeStatus = 204;
    private int acceptStatus = 200;
    private String acceptJson = "{}";
    private boolean approved = true;

    private final ConnectorRegistry registry = new ConnectorRegistry() {
        @Override
        public boolean configHeld(String serverId) {
            return true;
        }

        @Override
        public boolean connectionApproved(String serverId) {
            return approved;
        }

        @Override
        public Optional<String> manifest(String serverId) {
            return Optional.of("{}");
        }

        @Override
        public Answer acceptConfig(String serverId, long tokenRevision, byte[] body) {
            return new Answer(acceptStatus, acceptJson);
        }

        @Override
        public Answer removeConfig(String serverId, long tokenRevision) {
            removed.set(serverId);
            removedAtRevision.set(tokenRevision);
            return new Answer(removeStatus, null);
        }
    };

    private static JsonNode vector(String name) throws Exception {
        try (InputStream in = ConnectorRoutingTest.class.getClassLoader()
                .getResourceAsStream("mcp-contracts/test-vectors/jwt/" + name + ".json")) {
            return JSON.readTree(in);
        }
    }

    private static final String CONFIG_PATH = "/s/mcp-wiki/.well-known/mcp-connector-config";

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

    private static ConnectorPolicyData holding(String client) {
        ConnectorPolicyData data = new ConnectorPolicyData();
        data.accept("mcp-wiki", new PolicyData(9007199254740991L, Optional.empty(), "[]", List.of(client), List.of()));
        return data;
    }

    @Test
    void aDeleteOfTheConfigurationDropsTheServerAndItsPolicyData() throws Exception {
        ConnectorPolicyData policyData = holding("claude-code");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = run("valid-connector-config-delete", policyData, "DELETE", CONFIG_PATH, CONFIG_PATH, null, response);

        assertThat(response.getStatus()).isEqualTo(204);
        assertThat(response.getContentAsByteArray()).isEmpty();
        assertThat(removed.get()).isEqualTo("mcp-wiki");
        assertThat(removedAtRevision.get()).isEqualTo(1795771800000L);
        assertThat(policyData.revision("mcp-wiki")).isEmpty();
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void aDeleteTheApplicationRefusesKeepsThePolicyData() throws Exception {
        removeStatus = 409;
        ConnectorPolicyData policyData = holding("claude-code");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = run("valid-connector-config-delete", policyData, "DELETE", CONFIG_PATH, CONFIG_PATH, null, response);

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(policyData.revision("mcp-wiki")).isPresent();
        assertThat(chain.getRequest()).isNull();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"GET", "PUT", "PATCH", "HEAD"})
    void aMethodOtherThanPostAndDeleteDoesNotReachTheConfigurationHandler(String method) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = run("valid-connector-config-push", InternalJwtVectorsTest.currentPolicyData(), method, CONFIG_PATH, CONFIG_PATH,
                "GET".equals(method) || "HEAD".equals(method) ? null : "{}", response);

        // The classifier binds only POST and DELETE to the purpose connector-config, so the token of the push is refused for the
        // other methods before the 405 of the filter could apply.
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(removed.get()).isNull();
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void aPushTheApplicationAnswersWithoutABodyIsRelayedAsItIs() throws Exception {
        acceptStatus = 202;
        acceptJson = null;
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = run("valid-connector-config-push", InternalJwtVectorsTest.currentPolicyData(), "POST", CONFIG_PATH, CONFIG_PATH,
                "{}", response);

        assertThat(response.getStatus()).isEqualTo(202);
        assertThat(response.getContentAsByteArray()).isEmpty();
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void aPushTheApplicationRejectsIsRelayedWithItsBody() throws Exception {
        acceptStatus = 400;
        acceptJson = "{\"error\":\"config_rejected\"}";
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = run("valid-connector-config-push", InternalJwtVectorsTest.currentPolicyData(), "POST", CONFIG_PATH, CONFIG_PATH,
                "{}", response);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8))).isEqualTo(JSON.readTree(acceptJson));
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void aConnectionThatIsNotApprovedIsAnsweredBeforeTheApplicationSeesTheCall() throws Exception {
        approved = false;
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = run("connector-aud-equals-path", InternalJwtVectorsTest.currentPolicyData(), "POST", "/s/mcp-wiki/mcp",
                "/s/mcp-wiki/mcp", CALL, response);

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8)).get("error").asString())
                .isEqualTo("connection_not_approved");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void aClientTheListsForbidIsLeftToTheApplicationToRefuse() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = run("connector-aud-equals-path", holding("some-other-client"), "POST", "/s/mcp-wiki/mcp", "/s/mcp-wiki/mcp",
                CALL, response);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.getRequest()).isNotNull();
        assertThat(chain.getRequest().getAttribute(InternalJwtFilter.SERVER_ID_ATTRIBUTE)).isEqualTo("mcp-wiki");
    }

    @Test
    void aStaleRevisionIsAnsweredByTheFilterWithBothRevisions() throws Exception {
        ConnectorPolicyData policyData = new ConnectorPolicyData();
        policyData.accept("mcp-wiki", new PolicyData(1, Optional.empty(), "[]", List.of("claude-code"), List.of()));
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = run("connector-aud-equals-path", policyData, "POST", "/s/mcp-wiki/mcp", "/s/mcp-wiki/mcp", CALL, response);

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8)).get("error").asString()).isEqualTo("policy_data_stale");
        assertThat(JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8)).get("heldRevision").asLong()).isEqualTo(1);
        assertThat(chain.getRequest()).isNull();
    }
}
