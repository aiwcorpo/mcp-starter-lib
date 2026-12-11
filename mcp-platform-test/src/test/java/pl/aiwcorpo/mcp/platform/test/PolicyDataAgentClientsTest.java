package pl.aiwcorpo.mcp.platform.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import pl.aiwcorpo.mcp.platform.test.listbean.ListBeanServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The policy data as the gateway writes it since it sends the active agents (mcp-gateway {@code PolicyDataDocument}): the fields in its
 * order, {@code allowedAgentClients} as an empty array when no agent is active, and no such field at all for a server whose manifest is
 * below contracts 8.0.0. Each document goes over {@code POST /.well-known/mcp-policy-data} and is judged by a {@code tools/call}.
 */
@SpringBootTest(classes = ListBeanServer.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.ai.mcp.server.name=platform-policy-data-agent-clients"})
@ActiveProfiles("dev")
@DisplayName("allowedAgentClients in the policy data of the gateway")
class PolicyDataAgentClientsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    static final TestGateway GATEWAY = TestGateway.start("mcp-jira");

    @DynamicPropertySource
    static void gateway(DynamicPropertyRegistry registry) {
        GATEWAY.serverProperties().forEach((name, value) -> registry.add(name, () -> value));
    }

    @AfterAll
    static void stop() {
        GATEWAY.close();
    }

    @LocalServerPort
    int port;

    /**
     * Pushes the next revision in the shape of the gateway: {@code agentClients} null leaves the field out, as the gateway does for a
     * manifest below 8.0.0.
     */
    private void pushAsTheGateway(List<String> agentClients) throws Exception {
        JsonNode current = JSON.readTree(GATEWAY.policyData().json());
        long next = GATEWAY.policyData().revision() + 1;
        ObjectNode body = JSON.createObjectNode();
        body.put("revision", next);
        body.set("approvedPoliciesHash", current.get("approvedPoliciesHash"));
        body.set("scopeMapping", current.get("scopeMapping"));
        body.set("allowedClients", current.get("allowedClients"));
        if (agentClients != null) {
            ArrayNode agents = body.putArray("allowedAgentClients");
            agentClients.forEach(agents::add);
        }
        body.set("overrides", current.get("overrides"));
        GATEWAY.policyData().rawDocument(next, JSON.writeValueAsString(body));

        PolicyDataEndpoint.Ack ack = GATEWAY.policyData().pushTo(URI.create("http://127.0.0.1:" + port));
        assertThat(ack.status()).isEqualTo(200);
        assertThat(ack.revision()).as("the server holds the document just pushed").isEqualTo(next);
    }

    private HttpResponse<String> echo(TestGateway.Token token) throws Exception {
        RawMcp raw = new RawMcp(port);
        return raw.post(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"echo_text\",\"arguments\":{\"text\":\"a\"}}}",
                token.tool("echo_text").mint().headers(), raw.openSession(GATEWAY));
    }

    private HttpResponse<String> agent(String client) throws Exception {
        return echo(GATEWAY.user().client(client).username("service-account-" + client).extraClaim("pty", "agent"));
    }

    private HttpResponse<String> delegated(String client) throws Exception {
        return echo(GATEWAY.user().client(client).extraClaim("pty", "delegated")
                .extraClaim("act", Map.of("sub", "3b7e1f52-9c0a-4d6e-b8f4-71a2c5d90e13", "azp", client)));
    }

    private static void assertAllowed(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"result\"").doesNotContain("access_denied");
    }

    @Test
    @DisplayName("an active agent passes, another agent and an agent client in the human list do not")
    void anActiveAgentPasses() throws Exception {
        pushAsTheGateway(List.of("agent-reports"));

        assertAllowed(agent("agent-reports"));
        assertThat(agent("agent-other").body()).contains("access_denied");
        assertThat(echo(GATEWAY.user().client("claude-code").extraClaim("pty", "agent")).body()).contains("access_denied");
        assertThat(echo(GATEWAY.user().client("agent-reports")).body()).as("a human never comes from the agent list").contains("access_denied");
        assertAllowed(echo(GATEWAY.user()));
    }

    @Test
    @DisplayName("an agent acting for a person is judged by the agent list as well")
    void aDelegatedCallUsesTheAgentList() throws Exception {
        pushAsTheGateway(List.of("agent-reports"));

        assertAllowed(delegated("agent-reports"));
        assertThat(delegated("agent-other").body()).contains("access_denied");
        assertThat(delegated("claude-code").body()).as("a client of the human list does not act for a person").contains("access_denied");
    }

    @Test
    @DisplayName("an empty list, no active agent, refuses every agent and keeps humans")
    void anEmptyListRefusesEveryAgent() throws Exception {
        pushAsTheGateway(List.of());

        assertThat(agent("agent-reports").body()).contains("access_denied");
        assertThat(delegated("agent-reports").body()).contains("access_denied");
        assertAllowed(echo(GATEWAY.user()));
    }

    @Test
    @DisplayName("a document without the field is taken, refuses every agent and keeps humans")
    void aDocumentWithoutTheFieldRefusesEveryAgent() throws Exception {
        pushAsTheGateway(null);

        assertThat(agent("agent-reports").body()).contains("access_denied");
        assertAllowed(echo(GATEWAY.user()));
    }
}
