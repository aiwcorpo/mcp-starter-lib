package pl.aiwcorpo.mcp.platform.connector;

/**
 * The budget of a connector process: one process serves every foreign server, so a slow or hostile server must not take the threads or the
 * memory of the others. Two pure decisions, pinned by {@code test-vectors/connector-limits} of mcp-contracts: whether a configuration fits the
 * budget, and whether one more operation of a server has room. {@link ConnectorAdmission} applies the second to live counters.
 */
public final class ConnectorLimits {

    /** Defaults of {@code MCP_CONNECTOR_MAX_IN_FLIGHT} and {@code MCP_CONNECTOR_MAX_IN_FLIGHT_BYTES}. */
    public static final int DEFAULT_MAX_IN_FLIGHT = 64;
    public static final long DEFAULT_MAX_IN_FLIGHT_BYTES = 268_435_456L;

    private ConnectorLimits() {
    }

    /** The limits of one server ({@code ForeignLimits} of the configuration). */
    public record ServerLimits(int maxConcurrentCalls, long maxResponseBytes) {

        /** Ranges of {@code ForeignLimits} in the schema of the connector configuration. */
        public ServerLimits {
            if (maxConcurrentCalls < 1 || maxConcurrentCalls > 64) {
                throw new IllegalArgumentException("maxConcurrentCalls is 1..64");
            }
            if (maxResponseBytes < 65_536L || maxResponseBytes > 16_777_216L) {
                throw new IllegalArgumentException("maxResponseBytes is 65536..16777216");
            }
        }
    }

    /** The budget of the process. */
    public record Budget(int maxInFlight, long maxInFlightBytes) {

        public Budget {
            if (maxInFlight < 1 || maxInFlightBytes < 1) {
                throw new IllegalArgumentException("the budget of the connector must be positive");
            }
        }

        public static Budget defaults() {
            return new Budget(DEFAULT_MAX_IN_FLIGHT, DEFAULT_MAX_IN_FLIGHT_BYTES);
        }
    }

    /** Why a configuration is refused: 400 {@code config_rejected} with this reason. */
    public static final String LIMITS_OVER_BUDGET = "limits_over_budget";

    /** Where an operation found no room. */
    public enum Scope {
        SERVER, GLOBAL_COUNT, GLOBAL_BYTES
    }

    /** Audit reason of the connector for an operation that found no room. */
    public static final String AUDIT_REASON = "concurrency_limit";

    public record Admission(boolean admitted, Scope refusedAt) {

        static final Admission ADMITTED = new Admission(true, null);

        static Admission refused(Scope scope) {
            return new Admission(false, scope);
        }
    }

    /**
     * A configuration is refused when {@code maxConcurrentCalls * maxResponseBytes} is over half of the byte budget, so that no single server can
     * reserve more than half of it. Slots are not capped here: the vector {@code config-exactly-half-accepted} pins 64 calls as accepted.
     */
    public static boolean fitsBudget(ServerLimits limits, Budget budget) {
        long product;
        try {
            product = Math.multiplyExact((long) limits.maxConcurrentCalls(), limits.maxResponseBytes());
        } catch (ArithmeticException overflow) {
            return false;
        }
        return product <= budget.maxInFlightBytes() / 2.0;
    }

    /**
     * Room for one operation of a server: fewer than {@code maxConcurrentCalls} in flight for it, fewer than {@code maxInFlight} in the process,
     * and the bytes already reserved plus its {@code maxResponseBytes} inside {@code maxInFlightBytes}. Without room the foreign server is not
     * called ({@code upstream_unavailable}, audit reason {@value #AUDIT_REASON}).
     */
    public static Admission admit(int inFlightForServer, int inFlightTotal, long reservedBytes, ServerLimits limits, Budget budget) {
        if (inFlightForServer >= limits.maxConcurrentCalls()) {
            return Admission.refused(Scope.SERVER);
        }
        if (inFlightTotal >= budget.maxInFlight()) {
            return Admission.refused(Scope.GLOBAL_COUNT);
        }
        long wanted;
        try {
            wanted = Math.addExact(reservedBytes, limits.maxResponseBytes());
        } catch (ArithmeticException e) {
            return Admission.refused(Scope.GLOBAL_BYTES);
        }
        if (reservedBytes < 0 || wanted > budget.maxInFlightBytes()) {
            return Admission.refused(Scope.GLOBAL_BYTES);
        }
        return Admission.ADMITTED;
    }
}
