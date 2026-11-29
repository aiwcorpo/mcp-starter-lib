package pl.aiwcorpo.mcp.platform.manifest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class ManifestEndpointTest {

    @Test
    void theManifestIsNeverStoredByACache() {
        ManifestCheck check = mock(ManifestCheck.class);
        when(check.manifest()).thenReturn(Optional.of("{}"));

        var response = new ManifestEndpoint(check).manifest();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    }
}
