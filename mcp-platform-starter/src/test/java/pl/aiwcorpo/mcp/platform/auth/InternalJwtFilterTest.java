package pl.aiwcorpo.mcp.platform.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The filter around the verifier: what it reads from the request and how it refuses. Uses the contract's
 * {@code valid.json} vector (a {@code tools/call} of {@code get_issue}) with the vector's clock.
 */
class InternalJwtFilterTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final JsonNode vector = JSON.readTree(read("jwt/valid.json"));
    private final String token = vector.get("token").asString();
    private final String rid = vector.get("request").get("xRequestId").asString();
    private final Clock clock = Clock.fixed(Instant.parse(vector.get("verifier").get("now").asString()), ZoneOffset.UTC);

    private InternalJwtFilter filter(JtiReplayStore store, GatewayKeys keys) {
        InternalJwtVerifier verifier = new InternalJwtVerifier(new InternalJwtVerifier.Settings(
                "https://mcp-gateway.internal", "mcp-jira", Duration.ofSeconds(30), Duration.ofSeconds(60), true),
                keys, store, clock);
        return new InternalJwtFilter(verifier, List.of("/actuator/health", "/actuator/health/liveness"), 1024);
    }

    private InternalJwtFilter filter() {
        return filter(new InMemoryJtiReplayStore(clock), JwksGatewayKeys.of(read("keys/test-gateway-jwks.json")));
    }

    private MockHttpServletRequest toolCall(String body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.setServletPath("/mcp");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        request.setContentType("application/json");
        request.addHeader("Authorization", "Bearer " + token);
        request.addHeader("X-Request-Id", rid);
        return request;
    }

    private static final String GET_ISSUE =
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"get_issue\",\"arguments\":{}}}";

    @Test
    void aValidCallReachesTheEndpointWithTheCallerBoundAndTheSameBody() throws Exception {
        AtomicReference<CallerContext> seen = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        MockFilterChain chain = new MockFilterChain(new jakarta.servlet.http.HttpServlet() {
            @Override
            protected void service(jakarta.servlet.http.HttpServletRequest req, jakarta.servlet.http.HttpServletResponse res)
                    throws java.io.IOException {
                seen.set(CallerContext.current().orElse(null));
                body.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            }
        });

        filter().doFilter(toolCall(GET_ISSUE), new MockHttpServletResponse(), chain);

        assertThat(seen.get()).isNotNull();
        assertThat(seen.get().tool()).isEqualTo("get_issue");
        assertThat(seen.get().username()).isEqualTo("jkowalski");
        assertThat(body.get()).isEqualTo(GET_ISSUE);
        assertThat(CallerContext.current()).as("cleared after the request").isEmpty();
    }

    @Test
    void aBatchIsRefused() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter().doFilter(toolCall("[" + GET_ISSUE + "]"), response, chain);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void duplicateKeysCannotSmuggleAnotherToolName() throws Exception {
        String smuggled = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"get_issue\",\"name\":\"delete_issue\",\"arguments\":{}}}";
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter().doFilter(toolCall(smuggled), response, chain);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void anOversizedBodyIsRefusedBeforeVerification() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter().doFilter(toolCall("{\"pad\":\"" + "x".repeat(2000) + "\"}"), response, chain);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(chain.getRequest()).isNull();
    }

    /** Counts the body bytes the filter consumes. */
    private static final class CountingRequest extends MockHttpServletRequest {

        long read;

        CountingRequest(String body) {
            super("POST", "/mcp");
            setServletPath("/mcp");
            setContent(body.getBytes(StandardCharsets.UTF_8));
            setContentType("application/json");
            addHeader("Authorization", "Bearer x");
        }

        @Override
        public jakarta.servlet.ServletInputStream getInputStream() {
            jakarta.servlet.ServletInputStream in = super.getInputStream();
            return new jakarta.servlet.ServletInputStream() {
                @Override
                public int read() throws java.io.IOException {
                    int b = in.read();
                    read += b < 0 ? 0 : 1;
                    return b;
                }

                @Override
                public int read(byte[] buffer, int offset, int length) throws java.io.IOException {
                    int n = in.read(buffer, offset, length);
                    read += Math.max(n, 0);
                    return n;
                }

                @Override
                public boolean isFinished() {
                    return in.isFinished();
                }

                @Override
                public boolean isReady() {
                    return in.isReady();
                }

                @Override
                public void setReadListener(jakarta.servlet.ReadListener listener) {
                    in.setReadListener(listener);
                }
            };
        }
    }

    @Test
    void anUnusableTokenIsRefusedBeforeTheBodyIsReadOrParsed() throws Exception {
        InternalJwtVerifier verifier = new InternalJwtVerifier(new InternalJwtVerifier.Settings(
                "https://mcp-gateway.internal", "mcp-jira", Duration.ofSeconds(30), Duration.ofSeconds(60), true),
                JwksGatewayKeys.of(read("keys/test-gateway-jwks.json")), new InMemoryJtiReplayStore(clock), clock);
        InternalJwtFilter filter = new InternalJwtFilter(verifier, List.of("/actuator/health"), 4L * 1024 * 1024);

        CountingRequest large = new CountingRequest("{\"a\":[" + "[],".repeat(350_000) + "[]]}");
        MockHttpServletResponse largeResponse = new MockHttpServletResponse();
        filter.doFilter(large, largeResponse, new MockFilterChain());
        assertThat(largeResponse.getStatus()).isEqualTo(401);
        assertThat(large.read).isZero();

        CountingRequest notAnObject = new CountingRequest("[]");
        MockHttpServletResponse notAnObjectResponse = new MockHttpServletResponse();
        filter.doFilter(notAnObject, notAnObjectResponse, new MockFilterChain());
        assertThat(notAnObjectResponse.getStatus()).isEqualTo(401);
        assertThat(notAnObject.read).isZero();
    }

    @Test
    void aTokenThatExpiresWhileTheBodyIsReadIsRefused() throws Exception {
        Instant now = clock.instant();
        Instant[] current = {now};
        Clock moving = new Clock() {
            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return current[0];
            }
        };
        InternalJwtVerifier verifier = new InternalJwtVerifier(new InternalJwtVerifier.Settings(
                "https://mcp-gateway.internal", "mcp-jira", Duration.ofSeconds(30), Duration.ofSeconds(60), true),
                JwksGatewayKeys.of(read("keys/test-gateway-jwks.json")), new InMemoryJtiReplayStore(moving), moving);
        InternalJwtFilter filter = new InternalJwtFilter(verifier, List.of("/actuator/health"), 1024);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp") {
            @Override
            public jakarta.servlet.ServletInputStream getInputStream() {
                // A slow body: the clock passes exp + skew while it is read.
                current[0] = now.plus(Duration.ofHours(1));
                return super.getInputStream();
            }
        };
        request.setServletPath("/mcp");
        request.setContent(GET_ISSUE.getBytes(StandardCharsets.UTF_8));
        request.setContentType("application/json");
        request.addHeader("Authorization", "Bearer " + token);
        request.addHeader("X-Request-Id", rid);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void aDecodedPathCannotForgeOrSplitTheRejectionLogLine() throws Exception {
        ch.qos.logback.classic.Logger filterLog =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(InternalJwtFilter.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> warnings =
                new ch.qos.logback.core.read.ListAppender<>();
        warnings.start();
        filterLog.addAppender(warnings);
        try {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp%22%20kind=tool_call%0aFORGED");
            request.setServletPath("/mcp\" kind=tool_call\nFORGED");
            MockHttpServletResponse response = new MockHttpServletResponse();

            filter().doFilter(request, response, new MockFilterChain());

            assertThat(response.getStatus()).isEqualTo(401);
            String line = pl.aiwcorpo.mcp.platform.CapturedLogs.snapshot(warnings).stream()
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .filter(message -> message.contains("internal_jwt_rejected")).findFirst().orElseThrow();
            assertThat(line).doesNotContain("\n").endsWith("path=\"/mcp' kind=tool_call'FORGED\" kind=-");
        } finally {
            filterLog.detachAppender(warnings);
        }
    }

    @Test
    void twoAuthorizationHeadersAreRefused() throws Exception {
        MockHttpServletRequest request = toolCall(GET_ISSUE);
        request.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    void anUnreachableJtiStoreRefusesWith503() throws Exception {
        JtiReplayStore down = (jti, until) -> {
            throw new JtiReplayStore.StoreUnavailableException("down", null);
        };
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter(down, JwksGatewayKeys.of(read("keys/test-gateway-jwks.json")))
                .doFilter(toolCall(GET_ISSUE), response, chain);

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsString()).contains("upstream_unavailable");
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    void anUnreachableJwksRefusesWith503() throws Exception {
        GatewayKeys down = new JwksGatewayKeys(() -> {
            throw new java.io.IOException("connection refused");
        }, clock, Duration.ofMinutes(10), Duration.ofHours(1), Duration.ofSeconds(30));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter(new InMemoryJtiReplayStore(clock), down).doFilter(toolCall(GET_ISSUE), response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(503);
    }

    @Test
    void onlyExactHealthPathsAreExempt() throws Exception {
        for (String[] uriAndServletPath : new String[][] {
                {"/actuator/health", "/actuator/health"},
                {"/actuator/health/liveness", "/actuator/health/liveness"}}) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", uriAndServletPath[0]);
            request.setServletPath(uriAndServletPath[1]);
            MockFilterChain chain = new MockFilterChain();
            filter().doFilter(request, new MockHttpServletResponse(), chain);
            assertThat(chain.getRequest()).as(uriAndServletPath[0]).isNotNull();
        }
        // Raw URIs the container may normalize to another path are never exempt, whatever they resolve to.
        for (String[] uriAndServletPath : new String[][] {
                {"/actuator/health/..;/mcp", "/mcp"},
                {"/actuator/health;x", "/actuator/health"},
                {"/actuator/%68ealth", "/actuator/health"},
                {"//actuator/health", "/actuator/health"},
                {"/actuator/health/", "/actuator/health/"},
                {"/actuator/health/other", "/actuator/health/other"},
                {"/ACTUATOR/health", "/ACTUATOR/health"}}) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", uriAndServletPath[0]);
            request.setServletPath(uriAndServletPath[1]);
            MockHttpServletResponse response = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter().doFilter(request, response, chain);
            assertThat(chain.getRequest()).as(uriAndServletPath[0]).isNull();
            assertThat(response.getStatus()).as(uriAndServletPath[0]).isEqualTo(401);
        }
    }

    @Test
    void patternsAreNotAcceptedAsUnauthenticatedPaths() {
        assertThatThrownBy(() -> new InternalJwtFilter(null, List.of("/actuator/**"), 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private InternalJwtFilter behindAnIntermediary() throws Exception {
        JsonNode settings = JSON.readTree(read("jwt/valid-intermediary-token.json")).get("verifier");
        InternalJwtVerifier verifier = InternalJwtVectorsTest.verifierFor(settings);
        return new InternalJwtFilter(verifier, List.of("/actuator/health"), 1024 * 1024, null,
                new MissingTokenEventLimiter(MissingTokenEventLimiter.DEFAULT_PER_SECOND, System::nanoTime,
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                "X-Gateway-Token", InternalJwtVectorsTest.intermediaryFor(settings));
    }

    @Test
    void theManifestBehindAnIntermediaryIsOpenAndIgnoresTheTokenThatArrivesInAuthorization() throws Exception {
        for (String authorization : new String[] {null, "Bearer not-a-jwt", "Basic dXNlcjpwYXNz"}) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/.well-known/mcp-manifest");
            request.setServletPath("/.well-known/mcp-manifest");
            if (authorization != null) {
                request.addHeader("Authorization", authorization);
            }
            MockFilterChain chain = new MockFilterChain();
            MockHttpServletResponse response = new MockHttpServletResponse();

            behindAnIntermediary().doFilter(request, response, chain);

            assertThat(chain.getRequest()).as(String.valueOf(authorization)).isNotNull();
            assertThat(response.getStatus()).isEqualTo(200);
        }
    }

    @Test
    void withACustomHeaderAnInternalJwtInAuthorizationIsNeverTaken() throws Exception {
        MockHttpServletRequest request = toolCall(GET_ISSUE);
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();

        behindAnIntermediary().doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(response.getContentAsString()).as("refused for want of a token in the custom header, before the intermediary check")
                .contains("\"reason\":\"missing_token\"");
    }

    private MockHttpServletRequest intermediaryCall(JsonNode vector, String intermediaryAuthorization) {
        MockHttpServletRequest request = toolCall(GET_ISSUE);
        request.removeHeader("Authorization");
        request.removeHeader("X-Request-Id");
        request.addHeader("X-Request-Id", vector.get("request").get("xRequestId").asString());
        request.addHeader("X-Gateway-Token", vector.get("token").asString());
        request.addHeader("Authorization", intermediaryAuthorization);
        return request;
    }

    @Test
    void behindAnIntermediaryTheMcpEndpointNamesTheReasonOfEveryRefusal() throws Exception {
        JsonNode vector = JSON.readTree(read("jwt/valid-intermediary-token.json"));
        String intermediaryToken = "Bearer " + vector.get("request").get("intermediaryToken").asString();

        MockHttpServletResponse invalid = new MockHttpServletResponse();
        behindAnIntermediary().doFilter(intermediaryCall(vector, "Bearer not-a-jwt"), invalid, new MockFilterChain());
        InternalJwtFilter filter = behindAnIntermediary();
        MockHttpServletResponse accepted = new MockHttpServletResponse();
        MockFilterChain acceptedChain = new MockFilterChain();
        filter.doFilter(intermediaryCall(vector, intermediaryToken), accepted, acceptedChain);
        MockHttpServletResponse replayed = new MockHttpServletResponse();
        filter.doFilter(intermediaryCall(vector, intermediaryToken), replayed, new MockFilterChain());

        assertThat(invalid.getStatus()).isEqualTo(401);
        assertThat(invalid.getContentAsString()).contains("\"reason\":\"intermediary_token_invalid\"");
        assertThat(acceptedChain.getRequest()).isNotNull();
        assertThat(replayed.getStatus()).isEqualTo(401);
        assertThat(replayed.getContentAsString()).contains("\"reason\":\"replayed_jti\"");
    }

    @Test
    void withTheDefaultHeaderTheMcpEndpointKeepsTheReasonOutOfTheBody() throws Exception {
        MockHttpServletRequest request = toolCall(GET_ISSUE);
        request.removeHeader("Authorization");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).doesNotContain("reason");
    }

    @Test
    void theCustomHeaderIsMatchedWithoutRegardToCase() throws Exception {
        JsonNode valid = JSON.readTree(read("jwt/custom-header-valid.json"));
        MockHttpServletRequest request = toolCall(GET_ISSUE);
        request.removeHeader("Authorization");
        request.addHeader("x-gateway-token", valid.get("token").asString());
        request.removeHeader("X-Request-Id");
        request.addHeader("X-Request-Id", valid.get("request").get("xRequestId").asString());
        InternalJwtVerifier verifier = InternalJwtVectorsTest.verifierFor(valid.get("verifier"));
        InternalJwtFilter filter = new InternalJwtFilter(verifier, List.of("/actuator/health"), 1024 * 1024, null,
                new MissingTokenEventLimiter(MissingTokenEventLimiter.DEFAULT_PER_SECOND, System::nanoTime,
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
                "X-Gateway-Token", null);
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).isNotNull();
    }

    @Test
    void aHeaderThatTheContractsReserveOrTwoTokensInOneHeaderStopTheConstruction() throws Exception {
        JsonNode settings = JSON.readTree(read("jwt/valid-intermediary-token.json")).get("verifier");
        InternalJwtVerifier verifier = InternalJwtVectorsTest.verifierFor(settings);
        MissingTokenEventLimiter limiter = new MissingTokenEventLimiter(MissingTokenEventLimiter.DEFAULT_PER_SECOND,
                System::nanoTime, new io.micrometer.core.instrument.simple.SimpleMeterRegistry());

        assertThatThrownBy(() -> new InternalJwtFilter(verifier, List.of(), 1, null, limiter, "Cookie", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new InternalJwtFilter(verifier, List.of(), 1, null, limiter, "Authorization",
                InternalJwtVectorsTest.intermediaryFor(settings))).isInstanceOf(IllegalArgumentException.class);
    }

    static String read(String path) {
        try {
            return InternalJwtVectorsTest.read("mcp-contracts/test-vectors/" + path);
        } catch (java.io.IOException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
