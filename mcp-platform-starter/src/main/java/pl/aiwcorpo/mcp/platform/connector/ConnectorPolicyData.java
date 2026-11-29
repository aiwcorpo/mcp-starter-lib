package pl.aiwcorpo.mcp.platform.connector;

import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import pl.aiwcorpo.mcp.manifest.PolicyDataGate;
import pl.aiwcorpo.mcp.platform.policy.PolicyData;

/**
 * The policy data of every server a receiver in connector mode fronts (CC-278): a revision, {@code allowedClients} and
 * {@code allowedAgentClients} per {@code serverId}, in memory. A foreign server has no policies, so there is no approved hash and the
 * {@code overrides} of a push are ignored; what is kept is what the gate needs ({@link PolicyDataGate#decideWithoutPolicies}).
 *
 * <p>The application calls {@link #forget} when it drops the configuration of a server, so that data of a removed server does not outlive it.
 */
public final class ConnectorPolicyData {

    private final ConcurrentHashMap<String, PolicyDataGate.ClientData> held = new ConcurrentHashMap<>();

    /** What the server holds after a push: the revision and whether this push replaced the data. */
    public record Pushed(long revision, boolean accepted) {
    }

    /** Replaces the data of the server only with a strictly higher revision. */
    public Pushed accept(String serverId, PolicyData offered) {
        AtomicBoolean replaced = new AtomicBoolean();
        PolicyDataGate.ClientData after = held.compute(serverId, (id, current) -> {
            OptionalLong heldRevision = current == null ? OptionalLong.empty() : OptionalLong.of(current.revision());
            if (!PolicyDataGate.acceptRevision(heldRevision, offered.revision())) {
                return current;
            }
            replaced.set(true);
            return new PolicyDataGate.ClientData(offered.revision(), offered.allowedClients(), offered.allowedAgentClients());
        });
        return new Pushed(after.revision(), replaced.get());
    }

    /** The revision held for the server, empty when it holds none. */
    public OptionalLong revision(String serverId) {
        PolicyDataGate.ClientData current = held.get(serverId);
        return current == null ? OptionalLong.empty() : OptionalLong.of(current.revision());
    }

    public void forget(String serverId) {
        held.remove(serverId);
    }

    /**
     * The gate of the connector for one request of the server: a configuration is held, the data is held and not older than {@code prv}, and
     * the client ({@code azp}, against the list that fits {@code pty}) is allowed. The reason of a refusal is
     * {@code config_missing}, {@code policy_data_stale} or {@code policy_forbid}. The refusal of a client is the application's to answer, in
     * the bytes of a native server (C10 {@code access_denied} for a tool, {@code -32602} for a read and a prompt).
     *
     * @param method {@code tools/call}, {@code resources/read} or {@code prompts/get}; any other method is not gated
     */
    public PolicyDataGate.ClientDecision decide(String serverId, boolean configHeld, OptionalLong prv, String method, String azp,
                                                Optional<String> pty) {
        PolicyDataGate.ClientData current = held.get(serverId);
        return PolicyDataGate.decideWithoutPolicies(true, configHeld, current, prv, method, azp, pty);
    }
}
