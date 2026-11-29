package pl.aiwcorpo.mcp.platform.auth;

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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Every vector of {@code test-vectors/header-name} of mcp-contracts that concerns the header of the internal JWT; the other uses (foreign server authentication, discovery) are not the starter's. */
class HeaderNamesVectorsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int EXPECTED_VECTORS = 14;

    record Vector(String name, JsonNode data) {
        @Override
        public String toString() {
            return name;
        }
    }

    static List<Vector> vectors() throws IOException {
        Resource[] resources = new PathMatchingResourcePatternResolver()
                .getResources("classpath*:mcp-contracts/test-vectors/header-name/*.json");
        List<Vector> vectors = new ArrayList<>();
        for (Resource resource : resources) {
            try (InputStream in = resource.getInputStream()) {
                JsonNode data = JSON.readTree(in);
                if ("jwt-header".equals(data.get("input").get("use").asString())) {
                    vectors.add(new Vector(resource.getFilename(), data));
                }
            }
        }
        vectors.sort(Comparator.comparing(Vector::name));
        return vectors;
    }

    @Test
    void everyVectorForTheJwtHeaderIsRead() throws IOException {
        assertThat(vectors()).hasSize(EXPECTED_VECTORS);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("vectors")
    void theRuleAgreesWithTheVector(Vector vector) {
        String name = vector.data().get("input").get("name").asString();
        boolean allowed = vector.data().get("expected").get("allowed").asBoolean();

        assertThat(HeaderNames.allowedForJwt(name)).isEqualTo(allowed);
    }
}
