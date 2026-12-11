package pl.aiwcorpo.mcp.platform.connector;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits.Budget;
import pl.aiwcorpo.mcp.platform.connector.ConnectorLimits.ServerLimits;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Every vector of {@code connector-limits/} of mcp-contracts: the decision on a configuration and the admission of one operation. */
class ConnectorLimitsVectorsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int VECTORS = 8;

    record Vector(String name, JsonNode data) {
        @Override
        public String toString() {
            return name;
        }
    }

    static List<Vector> vectors() throws IOException {
        Resource[] resources = new PathMatchingResourcePatternResolver()
                .getResources("classpath*:mcp-contracts/test-vectors/connector-limits/*.json");
        List<Vector> vectors = new ArrayList<>();
        for (Resource resource : resources) {
            try (InputStream in = resource.getInputStream()) {
                vectors.add(new Vector(resource.getFilename(), JSON.readTree(in)));
            }
        }
        vectors.sort(Comparator.comparing(Vector::name));
        return vectors;
    }

    @Test
    void theWholeDirectoryIsRead() throws IOException {
        assertThat(vectors()).hasSize(VECTORS);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("vectors")
    void theDecisionIsTheOneOfTheVector(Vector vector) {
        JsonNode input = vector.data().get("input");
        JsonNode expected = vector.data().get("expected");
        ServerLimits limits = new ServerLimits(input.get("limits").get("maxConcurrentCalls").asInt(),
                input.get("limits").get("maxResponseBytes").asLong());
        Budget budget = new Budget(input.get("budget").get("maxInFlight").asInt(), input.get("budget").get("maxInFlightBytes").asLong());

        switch (vector.data().get("kind").asString()) {
            case "budget" -> assertThat(ConnectorLimits.fitsBudget(limits, budget)).isEqualTo(expected.get("accepted").asBoolean());
            case "admit" -> {
                ConnectorLimits.Admission admission = ConnectorLimits.admit(input.get("inFlightForServer").asInt(),
                        input.get("inFlightTotal").asInt(), input.get("reservedBytes").asLong(), limits, budget);
                assertThat(admission.admitted()).isEqualTo(expected.get("admitted").asBoolean());
                if (!admission.admitted()) {
                    assertThat(admission.refusedAt().name().toLowerCase().replace('_', '-')).isEqualTo(expected.get("scope").asString());
                    assertThat(ConnectorLimits.AUDIT_REASON).isEqualTo(expected.get("auditReason").asString());
                }
            }
            default -> throw new AssertionError("unknown kind in " + vector.name());
        }
    }
}
