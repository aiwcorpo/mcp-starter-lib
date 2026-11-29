package pl.aiwcorpo.mcp.platform.connector;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits.Budget;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits.Scope;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits.ServerLimits;

class ConnectorAdmissionTest {

    private static final ServerLimits TWO_CALLS = new ServerLimits(2, 65_536);

    @Test
    void aSlowServerFillsOnlyItsOwnPlaces() {
        ConnectorAdmission admission = new ConnectorAdmission(new Budget(10, 1_000_000));
        ConnectorAdmission.Attempt first = admission.tryAcquire("mcp-slow", TWO_CALLS);
        ConnectorAdmission.Attempt second = admission.tryAcquire("mcp-slow", TWO_CALLS);

        assertThat(first.admitted()).isTrue();
        assertThat(second.admitted()).isTrue();
        assertThat(admission.tryAcquire("mcp-slow", TWO_CALLS).refusedAt()).contains(Scope.SERVER);
        assertThat(admission.tryAcquire("mcp-other", TWO_CALLS).admitted()).isTrue();
    }

    @Test
    void closingAPermitGivesTheCountAndTheBytesBack() {
        ConnectorAdmission admission = new ConnectorAdmission(new Budget(1, 1_000_000));
        ConnectorAdmission.Attempt taken = admission.tryAcquire("mcp-a", TWO_CALLS);

        assertThat(admission.tryAcquire("mcp-b", TWO_CALLS).refusedAt()).contains(Scope.GLOBAL_COUNT);
        taken.permit().close();
        taken.permit().close();

        assertThat(admission.inFlight()).isZero();
        assertThat(admission.inFlight("mcp-a")).isZero();
        assertThat(admission.reservedBytes()).isZero();
        assertThat(admission.tryAcquire("mcp-b", TWO_CALLS).admitted()).isTrue();
    }

    @Test
    void reservedBytesThatAreNegativeOrWouldOverflowAreARefusal() {
        Budget budget = new Budget(10, Long.MAX_VALUE);
        ServerLimits limits = new ServerLimits(2, 65_536);

        assertThat(ConnectorLimits.admit(0, 0, -1, limits, budget).refusedAt()).isEqualTo(Scope.GLOBAL_BYTES);
        assertThat(ConnectorLimits.admit(0, 0, Long.MAX_VALUE, limits, budget).refusedAt()).isEqualTo(Scope.GLOBAL_BYTES);
        assertThat(ConnectorLimits.admit(0, 0, 0, limits, budget).admitted()).isTrue();
    }

    @Test
    void theReservedBytesStopTheNextOperation() {
        ConnectorAdmission admission = new ConnectorAdmission(new Budget(10, 100_000));

        assertThat(admission.tryAcquire("mcp-a", TWO_CALLS).admitted()).isTrue();
        assertThat(admission.tryAcquire("mcp-b", TWO_CALLS).refusedAt()).contains(Scope.GLOBAL_BYTES);
    }

    @Test
    void parallelCallersNeverTakeMoreThanTheProcessBudget() throws Exception {
        int callers = 200;
        ConnectorAdmission admission = new ConnectorAdmission(new Budget(5, 1_000_000));
        ServerLimits wide = new ServerLimits(64, 65_536);
        AtomicInteger admitted = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        List<ConnectorAdmission.Permit> held = java.util.Collections.synchronizedList(new ArrayList<>());
        try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
            for (int i = 0; i < callers; i++) {
                String server = "mcp-" + (i % 7);
                pool.submit(() -> {
                    start.await();
                    ConnectorAdmission.Attempt attempt = admission.tryAcquire(server, wide);
                    if (attempt.admitted()) {
                        admitted.incrementAndGet();
                        held.add(attempt.permit());
                    }
                    return null;
                });
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        }

        assertThat(admitted.get()).isEqualTo(5);
        assertThat(admission.inFlight()).isEqualTo(5);
        held.forEach(ConnectorAdmission.Permit::close);
        assertThat(admission.inFlight()).isZero();
    }

    @Test
    void limitsOutsideTheSchemaAreRefused() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ServerLimits(65, 65_536)).isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ServerLimits(1, -1)).isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ServerLimits(1, 16_777_217L)).isInstanceOf(IllegalArgumentException.class);
    }
}
