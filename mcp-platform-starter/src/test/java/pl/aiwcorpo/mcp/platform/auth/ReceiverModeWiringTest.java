package pl.aiwcorpo.mcp.platform.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import pl.aiwcorpo.mcp.platform.connector.ConnectorPolicyData;
import pl.aiwcorpo.mcp.platform.connector.ConnectorRegistry;
import pl.aiwcorpo.mcp.platform.observability.AuditLogger;

/** The beans each receiver mode starts with: a missing bean or a filter that lost its place fails here and not at the first request. */
class ReceiverModeWiringTest {

    private static final ConnectorRegistry REGISTRY = new ConnectorRegistry() {
        @Override
        public boolean configHeld(String serverId) {
            return false;
        }

        @Override
        public boolean connectionApproved(String serverId) {
            return false;
        }

        @Override
        public Optional<String> manifest(String serverId) {
            return Optional.empty();
        }

        @Override
        public Answer acceptConfig(String serverId, long tokenRevision, byte[] body) {
            return new Answer(400, null);
        }

        @Override
        public Answer removeConfig(String serverId, long tokenRevision) {
            return new Answer(204, null);
        }
    };

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(PlatformAuthAutoConfiguration.class))
            .withBean(GatewayKeys.class, () -> kid -> Optional.empty())
            .withBean(AuditLogger.class, () -> new AuditLogger("audit-test", "test"));

    @Test
    void connectorModeStartsWithItsRegistryAndKeepsThePolicyDataAndTheFilterOrder() {
        runner.withBean(ConnectorRegistry.class, () -> REGISTRY)
                .withPropertyValues("aiwcorpo.mcp.platform.internal-jwt.receiver-mode=connector",
                        "aiwcorpo.mcp.platform.internal-jwt.issuer=https://gw.test")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(ConnectorPolicyData.class);
                    assertThat(context.getBean(InternalJwtFilter.class).getOrder()).isEqualTo(InternalJwtFilter.ORDER);
                });
    }

    @Test
    void connectorModeWithoutARegistryStopsTheServer() {
        runner.withPropertyValues("aiwcorpo.mcp.platform.internal-jwt.receiver-mode=connector",
                        "aiwcorpo.mcp.platform.internal-jwt.issuer=https://gw.test")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void adapterModeStartsWithoutConnectorBeans() {
        runner.withPropertyValues("aiwcorpo.mcp.platform.internal-jwt.receiver-mode=adapter",
                        "aiwcorpo.mcp.platform.internal-jwt.issuer=https://gw.test")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(ConnectorPolicyData.class);
                    assertThat(context).hasSingleBean(InternalJwtFilter.class);
                });
    }
}
