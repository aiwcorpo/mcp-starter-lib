package pl.aiwcorpo.mcp.platform.observability;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import pl.aiwcorpo.mcp.manifest.PolicyDataGate;
import pl.aiwcorpo.mcp.platform.auth.CallerContext;
import pl.aiwcorpo.mcp.platform.autoconfigure.McpPlatformProperties;
import pl.aiwcorpo.mcp.platform.error.McpErrorMapper;
import pl.aiwcorpo.mcp.platform.error.SanitizedToolException;
import pl.aiwcorpo.mcp.platform.error.ToolErrorCode;
import pl.aiwcorpo.mcp.platform.guard.RiskLevel;
import pl.aiwcorpo.mcp.platform.input.ToolInputPolicy;
import pl.aiwcorpo.mcp.platform.input.ToolInputValidator;
import pl.aiwcorpo.mcp.platform.policy.AdapterPolicyData;
import pl.aiwcorpo.mcp.platform.guard.ToolRiskRegistry;
import pl.aiwcorpo.mcp.platform.resource.ResourceBinding;
import pl.aiwcorpo.mcp.platform.resource.ResourceContext;
import pl.aiwcorpo.mcp.platform.resource.ResourcePolicy;
import pl.aiwcorpo.mcp.platform.security.BackendCredential;
import pl.aiwcorpo.mcp.platform.security.CredentialContext;
import pl.aiwcorpo.mcp.platform.text.ToolResultRejectedException;
import pl.aiwcorpo.mcp.platform.text.ToolResultValidator;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wraps every tool the server exposes (applied by {@link ToolCallbackAuditPostProcessor}, servers do not wire
 * it). Per call:
 * <ol>
 *   <li><b>Binding.</b> The call runs only for a verified user caller whose internal JWT names this tool
 *       ({@code tool} claim). {@code InternalJwtFilter} already compared it with {@code params.name}; this
 *       repeats the check where the tool actually runs, so a transport path the filter did not classify, or
 *       a tool invoked without a request, is refused ({@code unauthenticated}) instead of running.</li>
 *   <li><b>Arguments.</b> Validated against the tool's {@code inputSchema} ({@link ToolInputValidator}); a
 *       violation is {@code invalid_argument} (C10) without the offending value. The MCP SDK's own validation
 *       is off because it answers before this class, with a text that is not C10 and no audit event.</li>
 *   <li><b>Policy.</b> {@code Action::"call"} on the tool and, for every {@code @ResourceRef} argument, the tool's action
 *       on every resource it names ({@link ResourcePolicy#authorizeCall}); a refusal is {@code access_denied} or
 *       {@code not_found_or_denied} and the tool does not run.</li>
 *   <li><b>Interceptors</b> ({@link ToolCallInterceptor}), then the tool.</li>
 *   <li><b>Result.</b> Elements of the result that are resources the caller may not see are removed
 *       ({@link ResourcePolicy#filterResult}). A result larger than {@code tools.max-result-size} is {@code internal_error} before it is
 *       parsed. A tool that publishes an {@code outputSchema} ({@code UntrustedText} in its result) has
 *       its result checked against it ({@link ToolResultValidator}) before the audit event is written; a
 *       mismatch is {@code internal_error} and {@code outcome=error}, not an SDK error after an {@code ok} event.</li>
 *   <li><b>Errors.</b> Whatever escapes is mapped by {@link McpErrorMapper}; only a
 *       {@link SanitizedToolException} carrying a C10 error object leaves this class. Spring AI puts an
 *       exception's message verbatim into the tool result, so an unmapped {@code RestClientException} would
 *       hand the model the backend URL and response body.</li>
 *   <li><b>Audit.</b> One {@code tool_call} event (C8) per call, refused calls included.</li>
 * </ol>
 * Registering the tool here also validates its risk flag, so an unflagged tool stops the server at startup.
 */
public final class AuditingToolCallback implements ToolCallback {

    private static final Logger LOG = LoggerFactory.getLogger(AuditingToolCallback.class);

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final Set<String> DENIAL_CODES = Set.of(ToolErrorCode.UNAUTHENTICATED.code(),
            ToolErrorCode.ACCESS_DENIED.code(), ToolErrorCode.NOT_FOUND_OR_DENIED.code(),
            ToolErrorCode.TOOL_DISABLED.code());

    private final ToolCallback delegate;
    private final AuditLogger auditLogger;
    private final McpErrorMapper errorMapper;
    private final List<ToolCallInterceptor> interceptors;
    private final RiskLevel risk;
    private final ToolInputValidator inputValidator;
    private final ToolResultValidator resultValidator;
    private final long maxResultBytes;
    private final ResourcePolicy resourcePolicy;
    private final List<ResourceBinding> resourceRefs;
    private final AdapterPolicyData adapterGate;

    /**
     * Not public: a wrapper built by a server would carry its own interceptors and input policy and then be taken
     * for the platform's. Only {@link ToolCallbackAuditPostProcessor} creates it, with the policy of the profile.
     */
    AuditingToolCallback(ToolCallback delegate, AuditLogger auditLogger, McpErrorMapper errorMapper,
                         ToolRiskRegistry registry, List<ToolCallInterceptor> interceptors) {
        this(delegate, auditLogger, errorMapper, registry, interceptors, ToolInputPolicy.STRICT,
                McpPlatformProperties.DEFAULT_MAX_RESULT_SIZE.toBytes(), null);
    }

    AuditingToolCallback(ToolCallback delegate, AuditLogger auditLogger, McpErrorMapper errorMapper,
                         ToolRiskRegistry registry, List<ToolCallInterceptor> interceptors,
                         ToolInputPolicy inputPolicy, long maxResultBytes) {
        this(delegate, auditLogger, errorMapper, registry, interceptors, inputPolicy, maxResultBytes, null);
    }

    /**
     * @param resourcePolicy the policy checks around the tool; {@code null} only in tests of the wrapper itself, the
     *                       platform's auto-configuration always supplies one ({@code PlatformPresenceCheck})
     */
    AuditingToolCallback(ToolCallback delegate, AuditLogger auditLogger, McpErrorMapper errorMapper,
                         ToolRiskRegistry registry, List<ToolCallInterceptor> interceptors,
                         ToolInputPolicy inputPolicy, long maxResultBytes, ResourcePolicy resourcePolicy) {
        this(delegate, auditLogger, errorMapper, registry, interceptors, inputPolicy, maxResultBytes, resourcePolicy, null);
    }

    /**
     * @param adapterGate the client check of the sidecar of an adapter, which has no {@code resourcePolicy}; {@code null} elsewhere
     */
    AuditingToolCallback(ToolCallback delegate, AuditLogger auditLogger, McpErrorMapper errorMapper,
                         ToolRiskRegistry registry, List<ToolCallInterceptor> interceptors,
                         ToolInputPolicy inputPolicy, long maxResultBytes, ResourcePolicy resourcePolicy,
                         AdapterPolicyData adapterGate) {
        this.adapterGate = adapterGate;
        this.maxResultBytes = maxResultBytes;
        this.resourcePolicy = resourcePolicy;
        this.delegate = delegate;
        this.auditLogger = auditLogger;
        this.errorMapper = errorMapper;
        this.interceptors = List.copyOf(interceptors);
        this.risk = registry.register(delegate);
        this.resourceRefs = registry.resourceRefsOf(delegate.getToolDefinition().name());
        this.inputValidator = ToolInputValidator.compile(delegate, inputPolicy);
        this.resultValidator = registry.outputSchemaOf(delegate.getToolDefinition().name())
                .map(schema -> ToolResultValidator.compile(delegate.getToolDefinition().name(), schema)).orElse(null);
    }

    /** The undecorated tool. */
    public ToolCallback getDelegate() {
        return delegate;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String toolInput) {
        return invoke(toolInput, delegate::call);
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        return invoke(toolInput, input -> delegate.call(input, toolContext));
    }

    private String invoke(String toolInput, UnaryOperator<String> tool) {
        String name = delegate.getToolDefinition().name();
        long start = System.nanoTime();
        Optional<CallerContext> bound = CallerContext.current()
                .filter(caller -> !caller.isService() && name.equals(caller.tool()));
        if (bound.isEmpty()) {
            SanitizedToolException refused = new SanitizedToolException(new McpErrorMapper.SafeError(
                    ToolErrorCode.UNAUTHENTICATED.code(), "The call was not authorized for this tool by the platform gateway."));
            audit(CallerContext.current().orElse(null), name, toolInput, refused.getCode(), start);
            throw refused;
        }
        CallerContext caller = bound.get();
        try (ResourceContext resources = ResourceContext.open(caller, name, arguments(toolInput))) {
            inputValidator.validate(toolInput);
            if (resourcePolicy != null) {
                resourcePolicy.authorizeCall();
            }
            if (adapterGate != null) {
                refuseClientOutsideTheLists(caller, name);
            }
            String result = chain(0, new ToolCallInterceptor.Invocation(name, risk, toolInput, caller),
                    authorizedOnly(resources, tool)).proceed(toolInput);
            checkSize(name, result);
            if (resourcePolicy != null) {
                result = resourcePolicy.filterResult(name, result);
            }
            if (resultValidator != null) {
                resultValidator.validate(result);
            }
            audit(caller, name, toolInput, null, start);
            return result;
        } catch (Exception ex) {
            McpErrorMapper.SafeError error = errorMapper.map(ex);
            try {
                audit(caller, name, toolInput, error.code(), start);
            } catch (RuntimeException auditFailed) {
                // The caller still gets the closed C10 code, never the audit writer's exception.
                LOG.error("event=tool_call_audit_failed tool={} exception={}", name, auditFailed.getClass().getName());
            }
            throw new SanitizedToolException(error);
        }
    }

    /** The sidecar of an adapter checks {@code azp} in code: a client outside the list that fits the token never reaches the foreign server. */
    private void refuseClientOutsideTheLists(CallerContext caller, String tool) {
        OptionalLong required = caller.policyRevision() > 0 ? OptionalLong.of(caller.policyRevision()) : OptionalLong.empty();
        PolicyDataGate.ClientDecision gate = adapterGate.decide(required, "tools/call", caller.client(),
                Optional.ofNullable(caller.principalType()));
        if (gate.allowed()) {
            return;
        }
        if (!"policy_forbid".equals(gate.reason())) {
            // Stale data is answered at the door; data that went stale after it (a push that raced the call) is refused as unauthenticated.
            throw new SanitizedToolException(new McpErrorMapper.SafeError(ToolErrorCode.UNAUTHENTICATED.code(),
                    "The call was not authorized for this tool by the platform gateway."));
        }
        auditLogger.policyDenied(caller, tool, risk, null, null, null, "policy_forbid", adapterGate.revision().orElse(0L),
                ToolErrorCode.ACCESS_DENIED.code());
        throw new SanitizedToolException(new McpErrorMapper.SafeError(ToolErrorCode.ACCESS_DENIED.code(),
                "You are not allowed to use this tool."));
    }

    /**
     * The tool runs only with the resource arguments the policy was asked about: an interceptor (server code) that
     * changes {@code issueKey} after the check would otherwise run the tool on a resource nobody evaluated.
     */
    private UnaryOperator<String> authorizedOnly(ResourceContext resources, UnaryOperator<String> tool) {
        if (resourcePolicy == null || resourceRefs.isEmpty()) {
            return tool;
        }
        return input -> {
            Map<String, Object> now = arguments(input);
            for (ResourceBinding binding : resourceRefs) {
                if (!java.util.Objects.equals(resources.arguments().get(binding.argument()), now.get(binding.argument()))) {
                    throw new IllegalStateException("an interceptor changed the resource argument '" + binding.argument()
                            + "' after the policy check; interceptors may not change resource identifiers");
                }
            }
            return tool.apply(input);
        };
    }

    /** The arguments as a map for the policy; the validator has judged them already, an unparsable text gives none. */
    private static Map<String, Object> arguments(String toolInput) {
        if (toolInput == null || toolInput.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode node = JSON.readTree(toolInput);
            return node.isObject() ? JSON.convertValue(node, new TypeReference<LinkedHashMap<String, Object>>() { })
                    : Map.of();
        } catch (JacksonException ex) {
            return Map.of();
        }
    }

    private void checkSize(String name, String result) {
        if (result == null || result.length() * 3L <= maxResultBytes) {
            return;
        }
        long bytes = result.length() > maxResultBytes ? result.length() : result.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > maxResultBytes) {
            throw new ToolResultRejectedException("The result of tool '" + name + "' is larger than the limit of "
                    + maxResultBytes + " bytes (aiwcorpo.mcp.platform.tools.max-result-size); return a page of results.");
        }
    }

    private ToolCallInterceptor.Next chain(int index, ToolCallInterceptor.Invocation invocation,
                                           UnaryOperator<String> tool) {
        if (index == interceptors.size()) {
            return tool::apply;
        }
        return arguments -> interceptors.get(index).intercept(
                new ToolCallInterceptor.Invocation(invocation.tool(), invocation.risk(), arguments, invocation.caller()),
                chain(index + 1, invocation, tool));
    }

    private void audit(CallerContext caller, String tool, String toolInput, String errorCode, long start) {
        String outcome = errorCode == null ? "ok" : DENIAL_CODES.contains(errorCode) ? "denied" : "error";
        long latencyMs = (System.nanoTime() - start) / 1_000_000L;
        long argsLength = toolInput == null ? 0 : toolInput.getBytes(StandardCharsets.UTF_8).length;
        String credentialType = CredentialContext.type().map(BackendCredential.Type::wireName).orElse(null);
        auditLogger.toolCall(caller, tool, risk, credentialType, outcome, errorCode, latencyMs, argsLength);
    }
}
