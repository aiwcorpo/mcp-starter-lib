package pl.aiwcorpo.mcp.platform.manifest;

import io.modelcontextprotocol.server.McpSyncServer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import pl.aiwcorpo.mcp.platform.autoconfigure.McpPlatformProperties;
import pl.aiwcorpo.mcp.platform.autoconfigure.PlatformConfigurationGuard;
import pl.aiwcorpo.mcp.platform.guard.ToolRiskRegistry;
import org.springframework.core.env.Environment;
import pl.aiwcorpo.mcp.platform.observability.PlatformObservabilityAutoConfiguration;
import pl.aiwcorpo.mcp.platform.policy.ServerPolicies;

/** The C6 manifest: built and checked at startup, served at {@code GET /.well-known/mcp-manifest}. Not in the connector mode, whose manifests are per server and come from the application. */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnExpression("!'${aiwcorpo.mcp.platform.internal-jwt.receiver-mode:native}'.equalsIgnoreCase('connector')")
@EnableConfigurationProperties(McpPlatformProperties.class)
public class PlatformManifestAutoConfiguration {

    @Bean
    ManifestCheck manifestCheck(ObjectProvider<McpSyncServer> servers, McpPlatformProperties props, ToolRiskRegistry registry,
                          ObjectProvider<ServerPolicies> policies, Environment environment) {
        // From the profiles, like the wrapper's policy: a bean cannot relax the check of the manifest.
        return new ManifestCheck(servers, props, registry, policies,
                PlatformObservabilityAutoConfiguration.policyFor(environment).requireBoundedSchema(),
                PlatformConfigurationGuard.devstackProfile(environment));
    }

    @Bean
    ManifestEndpoint manifestEndpoint(ManifestCheck check) {
        return new ManifestEndpoint(check);
    }
}
