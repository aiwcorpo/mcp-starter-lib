package pl.aiwcorpo.mcp.platform.policy;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import pl.aiwcorpo.mcp.platform.auth.TestCallers;

class AdapterPolicyDataStaleFilterTest {

    private final AdapterPolicyData data = new AdapterPolicyData();
    private final AdapterPolicyDataStaleFilter filter = new AdapterPolicyDataStaleFilter(data);

    private MockHttpServletResponse call(pl.aiwcorpo.mcp.platform.auth.CallerContext caller, MockFilterChain chain) {
        MockHttpServletResponse response = new MockHttpServletResponse();
        TestCallers.as(caller, () -> {
            try {
                filter.doFilter(new MockHttpServletRequest("POST", "/mcp"), response, chain);
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
            return null;
        });
        return response;
    }

    @Test
    void aToolCallWithoutDataIsStaleAtTheDoor() throws Exception {
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletResponse response = call(TestCallers.user("search"), chain);

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo("{\"error\":\"policy_data_stale\",\"heldRevision\":null,\"requiredRevision\":1}");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void dataAsNewAsTheTokenLetsTheCallThrough() {
        data.accept(new PolicyData(1, Optional.empty(), "[]", List.of("claude-code"), List.of()));
        MockFilterChain chain = new MockFilterChain();

        call(TestCallers.user("search"), chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void aClientOutsideTheListIsNotTheDoorsToRefuse() {
        data.accept(new PolicyData(1, Optional.empty(), "[]", List.of("other-client"), List.of()));
        MockFilterChain chain = new MockFilterChain();

        call(TestCallers.user("search"), chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void aRequestWithoutAToolIsNotGated() {
        MockFilterChain chain = new MockFilterChain();

        call(TestCallers.service(), chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void onlyAHigherRevisionReplacesTheData() {
        assertThat(data.accept(new PolicyData(5, Optional.empty(), "[]", List.of("a"), List.of()))).isEqualTo(new AdapterPolicyData.Pushed(5, true));
        assertThat(data.accept(new PolicyData(5, Optional.empty(), "[]", List.of("b"), List.of()))).isEqualTo(new AdapterPolicyData.Pushed(5, false));
        assertThat(data.accept(new PolicyData(2, Optional.empty(), "[]", List.of("b"), List.of()))).isEqualTo(new AdapterPolicyData.Pushed(5, false));
    }
}
