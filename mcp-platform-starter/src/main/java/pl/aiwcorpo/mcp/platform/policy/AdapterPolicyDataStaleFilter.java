package pl.aiwcorpo.mcp.platform.policy;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.OptionalLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;
import pl.aiwcorpo.mcp.platform.auth.CallerContext;
import pl.aiwcorpo.mcp.platform.auth.InternalJwtFilter;

/**
 * The door of {@code tools/call} at the sidecar of an adapter: no policy data, or data older than the {@code prv} of the token, is
 * {@code 409 policy_data_stale}, as at a native server, so that the gateway pushes and repeats the call once. The refusal of a client is
 * not decided here but where the tool runs, so that it is a C10 {@code access_denied} with an audit event ({@code AuditingToolCallback}).
 */
final class AdapterPolicyDataStaleFilter extends OncePerRequestFilter implements Ordered {

    private static final Logger LOG = LoggerFactory.getLogger(AdapterPolicyDataStaleFilter.class);

    static final int ORDER = InternalJwtFilter.ORDER + 1;

    static final String STALE = "policy_data_stale";

    private final AdapterPolicyData data;

    AdapterPolicyDataStaleFilter(AdapterPolicyData data) {
        this.data = data;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        CallerContext caller = CallerContext.current().orElse(null);
        if (caller == null || caller.tool() == null) {
            chain.doFilter(request, response);
            return;
        }
        OptionalLong required = caller.policyRevision() > 0 ? OptionalLong.of(caller.policyRevision()) : OptionalLong.empty();
        if (!STALE.equals(data.decide(required, "tools/call", caller.client(), Optional.ofNullable(caller.principalType())).reason())) {
            chain.doFilter(request, response);
            return;
        }
        OptionalLong held = data.revision();
        LOG.info("event=policy_data_stale held={} required={}", held.isPresent() ? held.getAsLong() : "none", caller.policyRevision());
        response.setStatus(HttpServletResponse.SC_CONFLICT);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"error\":\"" + STALE + "\",\"heldRevision\":"
                + (held.isPresent() ? Long.toString(held.getAsLong()) : "null")
                + ",\"requiredRevision\":" + caller.policyRevision() + "}");
    }
}
