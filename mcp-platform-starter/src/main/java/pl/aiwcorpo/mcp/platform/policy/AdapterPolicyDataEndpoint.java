package pl.aiwcorpo.mcp.platform.policy;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import pl.aiwcorpo.mcp.platform.auth.CallerContext;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code POST /.well-known/mcp-policy-data} of the sidecar of an adapter. The gateway pushes to every server alike, but an adapter has
 * no policies of the platform to evaluate (the gateway decides for it and sends the classification in the token), so what is kept is
 * the highest revision and the two client lists ({@link AdapterPolicyData}), which the sidecar's gate reads. The answer is the one of C14, with {@code gate: ok} because there is no gate here to refuse.
 */
@RestController
public final class AdapterPolicyDataEndpoint {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final AdapterPolicyData held;

    AdapterPolicyDataEndpoint(AdapterPolicyData held) {
        this.held = held;
    }

    @PostMapping(path = "/.well-known/mcp-policy-data", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<String> push(@RequestBody byte[] body) {
        PolicyData offered;
        try {
            offered = PolicyData.parse(body);
        } catch (IllegalArgumentException ex) {
            return badRequest(ex.getMessage());
        }
        if (!PolicyDataEndpoint.revisionMatchesToken(offered.revision())) {
            return badRequest("the revision of the body differs from prv of the token");
        }
        AdapterPolicyData.Pushed pushed = held.accept(offered);
        ObjectNode answer = JSON.createObjectNode();
        answer.put("revision", pushed.revision());
        answer.put("accepted", pushed.accepted());
        answer.put("gate", "ok");
        return ResponseEntity.ok(answer.toString());
    }

    private static ResponseEntity<String> badRequest(String message) {
        ObjectNode error = JSON.createObjectNode();
        error.put("error", "invalid_request");
        error.put("message", message);
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(error.toString());
    }
}
