package pl.aiwcorpo.mcp.platform.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import pl.aiwcorpo.mcp.platform.CapturedLogs;
import pl.aiwcorpo.mcp.platform.auth.CallerContext;
import pl.aiwcorpo.mcp.platform.auth.TestCallers;
import pl.aiwcorpo.mcp.platform.error.McpErrorMapper;
import pl.aiwcorpo.mcp.platform.error.SanitizedToolException;
import pl.aiwcorpo.mcp.platform.guard.RiskClassifiedTool;
import pl.aiwcorpo.mcp.platform.guard.RiskLevel;
import pl.aiwcorpo.mcp.platform.guard.ToolRiskRegistry;
import pl.aiwcorpo.mcp.platform.input.ToolInputPolicy;
import pl.aiwcorpo.mcp.platform.policy.AdapterPolicyData;
import pl.aiwcorpo.mcp.platform.policy.PolicyData;

/** The client check of the sidecar of an adapter, where the tool runs: the vectors adapter-*-azp-*-refused at the level of the tool. */
class AdapterClientGateTest {

    private final ListAppender<ILoggingEvent> auditLines = new ListAppender<>();
    private final AuditLogger audit = new AuditLogger("test.audit.adapter", "mcp-wiki");
    private final McpErrorMapper errors = new McpErrorMapper(List.of(), "http://localhost:18090/connections?system={system}");
    private int calls;

    AdapterClientGateTest() {
        auditLines.start();
        ((Logger) LoggerFactory.getLogger("test.audit.adapter")).addAppender(auditLines);
    }

    private record Tool(Runnable onCall) implements ToolCallback, RiskClassifiedTool {

        @Override
        public String title() {
            return "Search";
        }

        @Override
        public boolean resultWithoutResources() {
            return true;
        }

        @Override
        public RiskLevel riskLevel() {
            return RiskLevel.READ_ONLY;
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return DefaultToolDefinition.builder().name("search").description("test")
                    .inputSchema("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}").build();
        }

        @Override
        public String call(String toolInput) {
            onCall.run();
            return "{}";
        }
    }

    private ToolCallback gated(AdapterPolicyData data) {
        return new AuditingToolCallback(new Tool(() -> calls++), audit, errors, new ToolRiskRegistry(ToolRiskRegistry.Unclassified.FAIL),
                List.of(), ToolInputPolicy.STRICT, 1_000_000, null, data);
    }

    private static AdapterPolicyData holding(long revision, List<String> clients, List<String> agentClients) {
        AdapterPolicyData data = new AdapterPolicyData();
        data.accept(new PolicyData(revision, Optional.empty(), "[]", clients, List.of(), List.of(), agentClients));
        return data;
    }

    private static CallerContext agent(String client) {
        return new CallerContext("svc-reports", null, List.of(), client, "search", "0192d1b2-7c3a-7d4e-8f10-2a3b4c5d6e7f", 1L, null,
                null, null, CallerContext.PRINCIPAL_AGENT, null, null);
    }

    @Test
    void aHumanClientInTheListRunsTheTool() {
        ToolCallback callback = gated(holding(1, List.of("claude-code"), List.of("agent-reports")));

        TestCallers.as(TestCallers.user("search"), () -> callback.call("{}"));

        assertThat(calls).isEqualTo(1);
    }

    @Test
    void aHumanClientOutsideTheListIsRefusedBeforeTheCallAndAudited() {
        ToolCallback callback = gated(holding(1, List.of("other-client"), List.of("claude-code")));

        assertThatThrownBy(() -> TestCallers.as(TestCallers.user("search"), () -> callback.call("{}")))
                .isInstanceOf(SanitizedToolException.class).hasMessageContaining("\"error\":\"access_denied\"");

        assertThat(calls).isZero();
        assertThat(CapturedLogs.snapshot(auditLines).toString()).contains("\"event\":\"policy_decision\"").contains("\"reason\":\"policy_forbid\"");
    }

    @Test
    void anAgentIsCheckedAgainstTheAgentList() {
        ToolCallback allowedHuman = gated(holding(1, List.of("claude-code"), List.of()));
        ToolCallback allowedAgent = gated(holding(1, List.of(), List.of("claude-code")));

        assertThatThrownBy(() -> TestCallers.as(agent("claude-code"), () -> allowedHuman.call("{}")))
                .hasMessageContaining("access_denied");
        TestCallers.as(agent("claude-code"), () -> allowedAgent.call("{}"));

        assertThat(calls).isEqualTo(1);
    }

    @Test
    void withoutDataTheToolDoesNotRun() {
        ToolCallback callback = gated(new AdapterPolicyData());

        assertThatThrownBy(() -> TestCallers.as(TestCallers.user("search"), () -> callback.call("{}")))
                .isInstanceOf(SanitizedToolException.class);

        assertThat(calls).isZero();
    }
}
