package pl.aiwcorpo.mcp.platform.manifest;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import pl.aiwcorpo.mcp.manifest.DefinitionHash;
import pl.aiwcorpo.mcp.manifest.ManifestRules;
import pl.aiwcorpo.mcp.platform.auth.ReceiverMode;
import pl.aiwcorpo.mcp.platform.autoconfigure.McpPlatformProperties;
import pl.aiwcorpo.mcp.platform.guard.RiskLevel;
import pl.aiwcorpo.mcp.platform.guard.ToolRiskRegistry;
import pl.aiwcorpo.mcp.platform.policy.ServerPolicies;
import pl.aiwcorpo.mcp.platform.resource.ResourceBinding;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The C6 manifest of this server, built from what the server really publishes: the tool definitions of
 * {@code tools/list} (so the {@code definitionHash} the gateway pins is the hash of exactly what a client is shown), the
 * risk, action and {@code resourceRefs} the platform registered from the annotations, and the configuration in
 * {@code aiwcorpo.mcp.platform.manifest}, plus the {@code resourceTypes}, the {@code policies} fragment and the {@code policiesHash} of the
 * policies in the server's jar ({@link ServerPolicies}); an adapter has none of them. Before it is served it is checked against {@code server-manifest.schema.json}
 * and the semantic rules of mcp-manifest, the checks the gateway makes at registration; a manifest that fails them
 * stops the server, so a deployment never publishes a manifest the gateway would reject.
 */
public final class ManifestGenerator {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ManifestGenerator.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Schema MANIFEST_SCHEMA = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
            .getSchema(SchemaLocation.of("classpath:mcp-contracts/schemas/server-manifest.schema.json"));

    /**
     * The mcp-contracts version this build implements: the version of the mcp-contracts jar on the classpath without a snapshot or
     * qualifier suffix, so that a bump of the pom cannot leave it behind ({@code 8.1.0} when the jar carries no Maven metadata). The
     * manifest says it so that the gateway sends {@code resource}, {@code pty} and {@code act} only to a server that accepts them
     * (CC-258, CC-260); a manifest without it reads as 7.x or older.
     */
    public static final String CONTRACTS_VERSION = contractsVersion();

    private ManifestGenerator() {
    }

    private static String contractsVersion() {
        String fallback = "8.1.0";
        try (java.io.InputStream in = ManifestGenerator.class.getResourceAsStream(
                "/META-INF/maven/pl.aiwcorpo.mcp/mcp-contracts/pom.properties")) {
            if (in != null) {
                java.util.Properties properties = new java.util.Properties();
                properties.load(in);
                java.util.regex.Matcher release = java.util.regex.Pattern.compile("^\\d+\\.\\d+\\.\\d+")
                        .matcher(properties.getProperty("version", ""));
                if (release.find()) {
                    return release.group();
                }
            }
        } catch (java.io.IOException ex) {
            LOG.warn("event=contracts_version_unreadable fallback={}", fallback);
        }
        return fallback;
    }

    /**
     * @param policies the policies of the server's jar, whose declarations and fragment go into the manifest with their hash; {@code null}
     *                 for the {@code adapter} receiver mode, where the manifest has neither
     * @param published the tools as the MCP server lists them
     * @throws IllegalStateException when the manifest is not one the gateway would accept
     */
    public static String generate(McpPlatformProperties props, ToolRiskRegistry registry, List<McpSchema.Tool> published,
                                  ServerPolicies policies, boolean strict) {
        return generate(props, registry, published, policies, strict, false);
    }

    /**
     * @param devEnvironment true for a server of the {@code devstack} profile: the manifest says {@code "environment": "dev"} (CC-138), which a
     *                       gateway in production mode rejects ({@code environment_mismatch}). Otherwise the field is left out, which means production.
     */
    public static String generate(McpPlatformProperties props, ToolRiskRegistry registry, List<McpSchema.Tool> published,
                                  ServerPolicies policies, boolean strict, boolean devEnvironment) {
        boolean adapter = props.getInternalJwt().getReceiverMode() == ReceiverMode.ADAPTER;
        if (adapter != (policies == null)) {
            throw new IllegalStateException(adapter
                    ? "an adapter has no policies of the platform: its manifest carries neither resourceTypes nor policies"
                    : "a server built on the starter has policies (mcp/policies/): the manifest carries them and their hash");
        }
        ObjectNode manifest = JSON.createObjectNode();
        manifest.put("serverId", props.getServerId());
        manifest.put("version", props.getManifest().getVersion());
        manifest.put("system", props.system());
        manifest.put("contractsVersion", CONTRACTS_VERSION);
        String internalUrl = props.getManifest().getInternalUrl();
        if (internalUrl != null && !internalUrl.isBlank()) {
            manifest.put("internalUrl", internalUrl);
        }
        if (devEnvironment) {
            manifest.put("environment", "dev");
        }
        if (adapter) {
            manifest.put("source", "adapter");
        }
        ObjectNode credential = manifest.putObject("credential");
        credential.put("required", props.getManifest().isCredentialRequired());
        ArrayNode accepted = credential.putArray("acceptedTypes");
        props.getManifest().getAcceptedCredentialTypes().forEach(accepted::add);

        ArrayNode tools = JSON.createArrayNode();
        List<McpSchema.Tool> sorted = new ArrayList<>(published);
        sorted.sort((a, b) -> a.name().compareTo(b.name()));
        for (McpSchema.Tool tool : sorted) {
            tools.add(adapter ? adapterEntry(props, tool) : entry(props, registry, tool));
        }
        if (policies == null) {
            manifest.putArray("resourceTypes");
        } else {
            manifest.set("resourceTypes", JSON.readTree(policies.resourceTypesJson()));
            manifest.set("policies", policies.manifestPolicies());
            manifest.put("policiesHash", policies.policiesHash());
        }
        manifest.set("tools", tools);

        String text = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(manifest);
        check(text, strict);
        return text;
    }

    /** The entry of a tool of an adapter (CC-193): not classified, no resource references; the administrator classifies it at approval. */
    private static ObjectNode adapterEntry(McpPlatformProperties props, McpSchema.Tool tool) {
        ObjectNode entry = JSON.createObjectNode();
        entry.put("name", tool.name());
        entry.putArray("resourceRefs");
        JsonNode definition = JSON.valueToTree(tool);
        entry.set("definition", definition);
        entry.put("definitionHash", DefinitionHash.compute(definition.toString(), entry.toString(), props.system(),
                credentialOf(props).toString()));
        return entry;
    }

    private static ObjectNode entry(McpPlatformProperties props, ToolRiskRegistry registry, McpSchema.Tool tool) {
        String name = tool.name();
        RiskLevel risk = registry.riskOf(name).orElseThrow(() -> new IllegalStateException(
                "tool '" + name + "' is listed but was never registered with a risk"));
        String title = registry.titleOf(name).orElseThrow();
        if (!title.equals(tool.title())) {
            throw new IllegalStateException("tool '" + name + "': the published title differs from @ToolTitle");
        }
        McpSchema.ToolAnnotations annotations = tool.annotations();
        if (annotations == null || !Boolean.valueOf(risk == RiskLevel.READ_ONLY).equals(annotations.readOnlyHint())
                || !Boolean.valueOf(risk == RiskLevel.DESTRUCTIVE).equals(annotations.destructiveHint())) {
            throw new IllegalStateException("tool '" + name + "': readOnlyHint/destructiveHint of tools/list do not match "
                    + "the risk " + risk.name() + " (a DESTRUCTIVE tool must be published as destructive)");
        }
        ObjectNode entry = JSON.createObjectNode();
        entry.put("name", name);
        entry.put("risk", risk.name());
        entry.put("action", registry.actionOf(name).orElseThrow().wireName());
        registry.additionalGroupOf(name).ifPresent(group -> entry.put("additionalGroup", group));
        ArrayNode refs = entry.putArray("resourceRefs");
        for (ResourceBinding binding : registry.resourceRefsOf(name)) {
            ObjectNode ref = refs.addObject();
            ref.put("argument", binding.argument());
            ref.put("type", binding.type());
        }
        JsonNode definition = JSON.valueToTree(tool);
        entry.set("definition", definition);
        entry.put("definitionHash", DefinitionHash.compute(definition.toString(), entry.toString(), props.system(),
                credentialOf(props).toString()));
        return entry;
    }

    private static ObjectNode credentialOf(McpPlatformProperties props) {
        ObjectNode credential = JSON.createObjectNode();
        credential.put("required", props.getManifest().isCredentialRequired());
        ArrayNode accepted = credential.putArray("acceptedTypes");
        props.getManifest().getAcceptedCredentialTypes().forEach(accepted::add);
        return credential;
    }

    /** The checks of the gateway at registration: the JSON Schema of C6, then the semantic rules. */
    public static void check(String manifestJson, boolean strict) {
        List<Error> errors = MANIFEST_SCHEMA.validate(JSON.readTree(manifestJson));
        List<String> violations = ManifestRules.violations(manifestJson);
        if (errors.isEmpty() && violations.isEmpty()) {
            return;
        }
        String problem = errors.isEmpty()
                ? "The manifest of this server violates the manifest rules " + violations
                        + " (README of mcp-contracts, 'Manifest semantic rules'): the gateway would reject it"
                : "The manifest of this server does not match server-manifest.schema.json: "
                        + errors.stream().map(Error::toString).limit(5).toList();
        if (strict) {
            throw new IllegalStateException(problem);
        }
        LOG.warn("event=manifest_rejected_by_rules detail=\"{}\" profile=dev", problem.replace('"', '\''));
    }

    /** For tests: the rules over an existing manifest. */
    public static Map<String, Object> describe(String manifestJson) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("violations", ManifestRules.violations(manifestJson));
        return result;
    }
}
