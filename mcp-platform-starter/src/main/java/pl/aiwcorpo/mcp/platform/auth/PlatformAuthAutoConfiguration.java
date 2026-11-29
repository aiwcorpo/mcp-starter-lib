package pl.aiwcorpo.mcp.platform.auth;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import pl.aiwcorpo.mcp.platform.autoconfigure.McpPlatformProperties;
import pl.aiwcorpo.mcp.platform.autoconfigure.PlatformConfigurationGuard;
import pl.aiwcorpo.mcp.platform.connector.ConnectorPolicyData;
import pl.aiwcorpo.mcp.platform.connector.ConnectorRegistry;
import org.springframework.core.env.Environment;
import pl.aiwcorpo.mcp.platform.observability.AuditLogger;

/**
 * The internal JWT (C2): gateway keys, {@code jti} store (in memory, or Redis when {@code MCP_REDIS_HOST} is set), verifier and
 * {@link InternalJwtFilter}. Always on;
 * there is no switch that serves requests without it. The key source ({@link GatewayKeys}) and the {@code jti}
 * store ({@link JtiReplayStore}) are {@code @ConditionalOnMissingBean} extension points; the verifier and the
 * filter are not, because replacing them replaces the check itself ({@code ForeignToolPolicyCheck} refuses
 * such a bean).
 */
@AutoConfiguration
@EnableConfigurationProperties(McpPlatformProperties.class)
public class PlatformAuthAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    GatewayKeys gatewayKeys(McpPlatformProperties props, ObjectProvider<PlatformConfigurationGuard> guard) {
        guard.getIfAvailable();    // the guard first: it refuses a configuration before any key is fetched
        McpPlatformProperties.InternalJwt jwt = props.getInternalJwt();
        URI uri = URI.create(jwt.getJwksUri() == null ? "" : jwt.getJwksUri());
        // The JWKS is public https of the platform: the trust is the JVM's own.
        return new JwksGatewayKeys(new HttpJwksFetcher(uri, null, jwt.getJwksConnectTimeout(), jwt.getJwksReadTimeout()),
                Clock.systemUTC(), jwt.getJwksCacheTtl(), jwt.getJwksMaxStale(), jwt.getJwksRefreshMinInterval());
    }

    @Bean
    @ConditionalOnMissingBean
    JtiReplayStore jtiReplayStore(McpPlatformProperties props, ObjectProvider<StringRedisTemplate> redis,
                                  ObjectProvider<PlatformConfigurationGuard> guard, Environment environment) {
        guard.getIfAvailable();    // the guard first
        if (!redisReplayStore(props, environment)) {
            return new InMemoryJtiReplayStore(Clock.systemUTC());
        }
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            throw new IllegalStateException("internal-jwt.replay-store=redis needs Redis (spring.data.redis.*)");
        }
        return new RedisJtiReplayStore(template, props.getInternalJwt().getReceiverMode() == ReceiverMode.CONNECTOR ? "connector" : props.getServerId(),
                Clock.systemUTC());
    }

    /** Redis only when asked for: an explicit {@code replay-store=redis}, or without a choice a configured {@code MCP_REDIS_HOST}. */
    static boolean redisReplayStore(McpPlatformProperties props, Environment environment) {
        McpPlatformProperties.ReplayStore chosen = props.getInternalJwt().getReplayStore();
        if (chosen != null) {
            return chosen == McpPlatformProperties.ReplayStore.REDIS;
        }
        String host = environment.getProperty("spring.data.redis.host");
        return host != null && !host.isBlank();
    }

    @Bean
    InternalJwtVerifier internalJwtVerifier(McpPlatformProperties props, ObjectProvider<GatewayKeys> keysProvider,
                                            ObjectProvider<JtiReplayStore> replayStoreProvider,
                                            ObjectProvider<PlatformConfigurationGuard> guard,
                                            Environment environment, ObjectProvider<MeterRegistry> meters) {
        // The guard before the keys and the replay store are resolved, so that a server's own GatewayKeys or JtiReplayStore
        // (extension points) is created after the refusal too, not only the platform's. The guard is absent only in a Spring
        // test context that leaves the platform out on purpose (PlatformPresenceCheck refuses its absence everywhere else).
        guard.getIfAvailable();
        GatewayKeys keys = keysProvider.getObject();
        JtiReplayStore replayStore = replayStoreProvider.getObject();
        McpPlatformProperties.InternalJwt jwt = props.getInternalJwt();
        return new InternalJwtVerifier(
                new InternalJwtVerifier.Settings(jwt.getIssuer(), props.getServerId(), jwt.getClockSkew(),
                        jwt.getMaxLifetime(), jwt.isAllowTestKeys(),
                        PlatformConfigurationGuard.devstackProfile(environment), jwt.getReceiverMode()),
                keys, replayStore, Clock.systemUTC(), meters.getIfAvailable());
    }

    /** The policy data of the servers of a connector, kept by the filter and read by the application's gate. */
    @Bean
    @ConditionalOnProperty(prefix = "aiwcorpo.mcp.platform.internal-jwt", name = "receiver-mode", havingValue = "connector")
    ConnectorPolicyData connectorPolicyData() {
        return new ConnectorPolicyData();
    }

    @Bean
    InternalJwtFilter internalJwtFilter(McpPlatformProperties props, InternalJwtVerifier verifier, AuditLogger audit,
                                        ObjectProvider<MeterRegistry> meters, ObjectProvider<ConnectorRegistry> connectors,
                                        ObjectProvider<ConnectorPolicyData> connectorPolicyData) {
        MissingTokenEventLimiter missingTokenEvents = new MissingTokenEventLimiter(
                props.getInternalJwt().getMissingTokenEventsPerSecond(), System::nanoTime,
                meters.getIfAvailable(SimpleMeterRegistry::new));
        boolean connector = props.getInternalJwt().getReceiverMode() == ReceiverMode.CONNECTOR;
        ConnectorRegistry registry = connector ? connectors.getIfAvailable() : null;
        if (connector && registry == null) {
            throw new IllegalStateException("receiver-mode: connector needs a ConnectorRegistry bean: the application holds the "
                    + "configuration, the manifest and the state of the connection of every server it fronts");
        }
        return new InternalJwtFilter(verifier, props.getInternalJwt().getUnauthenticatedPaths(),
                props.getInternalJwt().getMaxRequestBody().toBytes(), audit, missingTokenEvents,
                props.getInternalJwt().getHeader(), intermediaryVerifier(props.getInternalJwt().getIntermediary()),
                registry, connector ? connectorPolicyData.getObject() : null);
    }

    /** {@code null} while {@code intermediary.issuer} is unset; the guard has refused any other incomplete setting by then. */
    private static IntermediaryTokenVerifier intermediaryVerifier(McpPlatformProperties.Intermediary settings) {
        if (!settings.isEnabled()) {
            return null;
        }
        HttpJwksFetcher fetcher = new HttpJwksFetcher(URI.create(settings.getJwksUri()), null, settings.getJwksConnectTimeout(),
                settings.getJwksReadTimeout());
        java.util.Set<com.nimbusds.jose.JWSAlgorithm> algorithms = settings.getAlgorithms().stream()
                .map(com.nimbusds.jose.JWSAlgorithm::parse).collect(java.util.stream.Collectors.toSet());
        return new IntermediaryTokenVerifier(settings.getIssuer(), settings.getAudience(), algorithms, fetcher::fetch,
                Clock.systemUTC(), settings.getJwksCacheTtl(), settings.getJwksMaxStale(), settings.getJwksRefreshMinInterval());
    }
}
