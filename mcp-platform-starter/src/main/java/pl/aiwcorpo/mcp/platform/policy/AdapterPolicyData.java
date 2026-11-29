package pl.aiwcorpo.mcp.platform.policy;

import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;
import pl.aiwcorpo.mcp.manifest.PolicyDataGate;

/**
 * The policy data of the sidecar of an adapter: the revision and the two client lists the gateway pushed. The sidecar has no policies to
 * evaluate, so the gate is the one of {@link PolicyDataGate#decideWithoutPolicies}: data held and not older than {@code prv}, then the client
 * ({@code azp}) against the list that fits {@code pty}. Overrides of a push are ignored.
 */
public final class AdapterPolicyData {

    private final AtomicReference<PolicyDataGate.ClientData> held = new AtomicReference<>();

    /** What the sidecar holds after a push, and whether this push replaced the data. */
    public record Pushed(long revision, boolean accepted) {
    }

    /** Replaces the data only with a strictly higher revision. */
    public Pushed accept(PolicyData offered) {
        boolean[] replaced = new boolean[1];
        PolicyDataGate.ClientData after = held.updateAndGet(current -> {
            replaced[0] = false;
            OptionalLong heldRevision = current == null ? OptionalLong.empty() : OptionalLong.of(current.revision());
            if (!PolicyDataGate.acceptRevision(heldRevision, offered.revision())) {
                return current;
            }
            replaced[0] = true;
            return new PolicyDataGate.ClientData(offered.revision(), offered.allowedClients(), offered.allowedAgentClients());
        });
        return new Pushed(after.revision(), replaced[0]);
    }

    public OptionalLong revision() {
        PolicyDataGate.ClientData current = held.get();
        return current == null ? OptionalLong.empty() : OptionalLong.of(current.revision());
    }

    /**
     * @param prv    {@code prv} of the token, empty for a gateway without policy data
     * @param method {@code tools/call}; the sidecar gates no other method
     * @return the decision, with reason {@code policy_data_stale} or {@code policy_forbid} when refused
     */
    public PolicyDataGate.ClientDecision decide(OptionalLong prv, String method, String azp, Optional<String> pty) {
        return PolicyDataGate.decideWithoutPolicies(false, true, held.get(), prv, method, azp, pty);
    }
}
