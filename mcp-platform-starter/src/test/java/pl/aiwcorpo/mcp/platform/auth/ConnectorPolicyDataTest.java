package pl.aiwcorpo.mcp.platform.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletResponse;
import pl.aiwcorpo.mcp.platform.connector.ConnectorPolicyData;
import pl.aiwcorpo.mcp.platform.policy.PolicyData;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The policy data a connector keeps per server, and the 409 policy_data_stale its filter answers before the application sees a call. */
class ConnectorPolicyDataTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static PolicyData data(long revision, String client) {
        return new PolicyData(revision, Optional.empty(), "[]", List.of(client), List.of());
    }

    @Test
    void everyServerHoldsItsOwnRevisionAndOnlyAHigherOneReplacesIt() {
        ConnectorPolicyData held = new ConnectorPolicyData();

        assertThat(held.accept("mcp-wiki", data(5, "claude-code"))).isEqualTo(new ConnectorPolicyData.Pushed(5, true));
        assertThat(held.accept("mcp-wiki", data(5, "other"))).isEqualTo(new ConnectorPolicyData.Pushed(5, false));
        assertThat(held.accept("mcp-wiki", data(3, "other"))).isEqualTo(new ConnectorPolicyData.Pushed(5, false));
        assertThat(held.accept("mcp-docs", data(2, "claude-code"))).isEqualTo(new ConnectorPolicyData.Pushed(2, true));
        assertThat(held.revision("mcp-wiki")).hasValue(5);
        assertThat(held.revision("mcp-docs")).hasValue(2);

        held.forget("mcp-wiki");
        assertThat(held.revision("mcp-wiki")).isEmpty();
        assertThat(held.revision("mcp-docs")).hasValue(2);
    }

    @Test
    void theClientIsCheckedAgainstTheListOfTheServerItIsCalling() {
        ConnectorPolicyData held = new ConnectorPolicyData();
        held.accept("mcp-wiki", data(5, "claude-code"));
        held.accept("mcp-docs", data(5, "other-client"));

        assertThat(held.decide("mcp-wiki", true, OptionalLong.of(5), "tools/call", "claude-code", Optional.empty()).allowed()).isTrue();
        assertThat(held.decide("mcp-docs", true, OptionalLong.of(5), "tools/call", "claude-code", Optional.empty()).reason())
                .isEqualTo("policy_forbid");
        assertThat(held.decide("mcp-docs", true, OptionalLong.of(9), "tools/call", "other-client", Optional.empty()).reason())
                .isEqualTo("policy_data_stale");
    }

    @Test
    void aCallToAServerWithoutPolicyDataIsAnsweredStaleAtTheDoor() throws Exception {
        JsonNode vector;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("mcp-contracts/test-vectors/jwt/connector-aud-equals-path.json")) {
            vector = JSON.readTree(in);
        }
        InternalJwtFilter filter = new InternalJwtFilter(InternalJwtVectorsTest.verifierFor(vector.get("verifier")),
                List.of("/actuator/health"), 1024 * 1024, null,
                new MissingTokenEventLimiter(MissingTokenEventLimiter.DEFAULT_PER_SECOND, System::nanoTime,
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                HeaderNames.AUTHORIZATION, null, InternalJwtVectorsTest.REGISTRY, new ConnectorPolicyData());
        var request = InternalJwtVectorsTest.httpRequestFor(vector.get("request"));
        request.addHeader("Authorization", "Bearer " + vector.get("token").asString());
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8)))
                .isEqualTo(JSON.readTree("{\"error\":\"policy_data_stale\",\"heldRevision\":null,\"requiredRevision\":41}"));
        assertThat(chain.getRequest()).isNull();
    }
}
