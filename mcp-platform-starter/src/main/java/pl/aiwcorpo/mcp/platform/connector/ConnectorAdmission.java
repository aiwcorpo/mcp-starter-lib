package pl.aiwcorpo.mcp.platform.connector;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits.Budget;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits.ServerLimits;

/**
 * The live counters behind {@link ConnectorLimits#admit}: operations in flight per server, in the process, and the bytes they reserved. An
 * operation (a call, a read, a prompt, a catalog build) takes a {@link Permit} before the foreign server is called and closes it when the answer
 * is done, whatever the outcome.
 *
 * <p>The decision and the counters change under one lock, so two operations cannot both take the last place.
 */
public final class ConnectorAdmission {

    private final Budget budget;
    private final Map<String, Integer> inFlightByServer = new HashMap<>();
    private int inFlightTotal;
    private long reservedBytes;

    public ConnectorAdmission(Budget budget) {
        this.budget = budget;
    }

    /** A place taken; closing it twice gives it back once. */
    public final class Permit implements AutoCloseable {

        private final String serverId;
        private final long bytes;
        private boolean open = true;

        private Permit(String serverId, long bytes) {
            this.serverId = serverId;
            this.bytes = bytes;
        }

        @Override
        public void close() {
            synchronized (ConnectorAdmission.this) {
                if (!open) {
                    return;
                }
                open = false;
                inFlightTotal--;
                reservedBytes -= bytes;
                inFlightByServer.merge(serverId, -1, Integer::sum);
                inFlightByServer.remove(serverId, 0);
            }
        }
    }

    /** The result of {@link #tryAcquire}: a permit, or the scope at which there was no room. */
    public record Attempt(Optional<ConnectorLimits.Scope> refusedAt, Permit permit) {

        public boolean admitted() {
            return permit != null;
        }
    }

    public synchronized Attempt tryAcquire(String serverId, ServerLimits limits) {
        ConnectorLimits.Admission decision = ConnectorLimits.admit(inFlightByServer.getOrDefault(serverId, 0), inFlightTotal,
                reservedBytes, limits, budget);
        if (!decision.admitted()) {
            return new Attempt(Optional.of(decision.refusedAt()), null);
        }
        inFlightTotal++;
        reservedBytes += limits.maxResponseBytes();
        inFlightByServer.merge(serverId, 1, Integer::sum);
        return new Attempt(Optional.empty(), new Permit(serverId, limits.maxResponseBytes()));
    }

    public synchronized int inFlight() {
        return inFlightTotal;
    }

    public synchronized int inFlight(String serverId) {
        return inFlightByServer.getOrDefault(serverId, 0);
    }

    public synchronized long reservedBytes() {
        return reservedBytes;
    }
}
