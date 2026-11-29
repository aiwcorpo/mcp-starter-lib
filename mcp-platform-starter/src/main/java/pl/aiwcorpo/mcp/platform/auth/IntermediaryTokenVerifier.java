package pl.aiwcorpo.mcp.platform.auth;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.crypto.factories.DefaultJWSVerifierFactory;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * The optional check of the token an intermediary puts in {@code Authorization: Bearer} next to the internal JWT, which travels in a
 * header of its own: signature by the JWKS of the intermediary's issuer, {@code iss} equal, {@code aud} containing the configured
 * audience, {@code exp} and {@code nbf} with a tolerance of 30 s. The token grants nothing: no claim of it reaches the caller context,
 * the policy or the audit event; it only shows that the request went through the intermediary.
 *
 * <p>Run after the internal JWT, so that a token of the wrong purpose stays {@code wrong_purpose}. A failure is one of
 * {@link InternalJwtRejection#INTERMEDIARY_TOKEN_MISSING} and {@link InternalJwtRejection#INTERMEDIARY_TOKEN_INVALID}, or
 * {@link InternalJwtRejection#JWKS_UNAVAILABLE} when the keys cannot be fetched.
 */
public final class IntermediaryTokenVerifier {

    /** The algorithms the contract allows for the token of an intermediary. */
    public static final Set<JWSAlgorithm> DEFAULT_ALGORITHMS = Set.of(JWSAlgorithm.RS256, JWSAlgorithm.PS256, JWSAlgorithm.ES256);

    private static final Duration SKEW = Duration.ofSeconds(30);
    private static final int MAX_TOKEN_LENGTH = 8 * 1024;

    /** Returns the JWKS document of the intermediary's issuer; any exception counts as unreachable. */
    @FunctionalInterface
    public interface JwksSource {
        String fetch() throws Exception;
    }

    private final String issuer;
    private final String audience;
    private final Set<JWSAlgorithm> algorithms;
    private final JwksSource jwks;
    private final Clock clock;
    private final DefaultJWSVerifierFactory verifiers = new DefaultJWSVerifierFactory();

    private record Cached(JWKSet keys, long fetchedAtMillis) {
    }

    private final Duration cacheTtl;
    private final Duration refreshMinInterval;
    private volatile Cached cached;
    private long lastAttemptMillis = Long.MIN_VALUE;

    public IntermediaryTokenVerifier(String issuer, String audience, Set<JWSAlgorithm> algorithms, JwksSource jwks, Clock clock,
                                     Duration cacheTtl, Duration refreshMinInterval) {
        this.issuer = issuer;
        this.audience = audience;
        this.algorithms = algorithms;
        this.jwks = jwks;
        this.clock = clock;
        this.cacheTtl = cacheTtl;
        this.refreshMinInterval = refreshMinInterval;
    }

    /**
     * @param authorization the values of the {@code Authorization} header of the request, none when the header is absent
     */
    public void verify(List<String> authorization) throws InternalJwtRejectedException {
        if (authorization.isEmpty()) {
            throw new InternalJwtRejectedException(InternalJwtRejection.INTERMEDIARY_TOKEN_MISSING);
        }
        String token = authorization.size() == 1 ? bearer(authorization.getFirst()) : null;
        if (token == null) {
            throw invalid();
        }
        JWSObject jws;
        try {
            jws = JWSObject.parse(token);
        } catch (ParseException ex) {
            throw invalid();
        }
        String kid = jws.getHeader().getKeyID();
        if (!algorithms.contains(jws.getHeader().getAlgorithm()) || kid == null) {
            throw invalid();
        }
        JWK key = find(kid);
        if (key == null || !signatureValid(jws, key)) {
            throw invalid();
        }
        JsonNode claims = StrictJson.parse(jws.getPayload().toBytes());
        if (claims == null || !claims.isObject() || !issuer.equals(text(claims, "iss")) || !hasAudience(claims.get("aud"))) {
            throw invalid();
        }
        long now = clock.instant().getEpochSecond();
        JsonNode exp = claims.get("exp");
        JsonNode nbf = claims.get("nbf");
        // A token without exp never expires; the contract names exp as checked, so its absence is a refusal.
        if (exp == null || !exp.canConvertToLong() || now > exp.asLong() + SKEW.toSeconds()) {
            throw invalid();
        }
        if (nbf != null && (!nbf.canConvertToLong() || nbf.asLong() > now + SKEW.toSeconds())) {
            throw invalid();
        }
    }

    private boolean signatureValid(JWSObject jws, JWK key) {
        try {
            java.security.Key publicKey = switch (key) {
                case RSAKey rsa -> rsa.toRSAPublicKey();
                case ECKey ec -> ec.toECPublicKey();
                default -> null;
            };
            return publicKey != null && jws.verify(verifiers.createJWSVerifier(jws.getHeader(), publicKey));
        } catch (JOSEException ex) {
            return false;
        }
    }

    private boolean hasAudience(JsonNode aud) {
        if (aud == null) {
            return false;
        }
        if (aud.isString()) {
            return audience.equals(aud.asString());
        }
        if (aud.isArray()) {
            for (JsonNode entry : aud) {
                if (entry.isString() && audience.equals(entry.asString())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The key with this {@code kid}. An unknown {@code kid} fetches the set again, at most once per {@code refreshMinInterval}, so that
     * a stream of random {@code kid}s does not become a stream of requests to the intermediary's issuer. Without any copy and without
     * a reachable issuer the request is refused with 503 like a gateway JWKS that cannot be fetched.
     */
    private synchronized JWK find(String kid) throws InternalJwtRejectedException {
        long now = clock.millis();
        Cached current = cached;
        if (current == null || now - current.fetchedAtMillis() > cacheTtl.toMillis()) {
            current = refresh(current, now);
        }
        JWK key = current.keys().getKeyByKeyId(kid);
        if (key == null) {
            key = refresh(current, now).keys().getKeyByKeyId(kid);
        }
        return key;
    }

    private Cached refresh(Cached seen, long now) throws InternalJwtRejectedException {
        if (lastAttemptMillis != Long.MIN_VALUE && now - lastAttemptMillis < refreshMinInterval.toMillis()) {
            return orUnavailable(seen, null);
        }
        lastAttemptMillis = now;
        try {
            cached = new Cached(JWKSet.parse(jwks.fetch()), now);
            return cached;
        } catch (Exception ex) {
            return orUnavailable(seen, ex);
        }
    }

    private static Cached orUnavailable(Cached seen, Exception cause) throws InternalJwtRejectedException {
        if (seen == null) {
            throw new InternalJwtRejectedException(InternalJwtRejection.JWKS_UNAVAILABLE, cause);
        }
        return seen;
    }

    private static String text(JsonNode claims, String name) {
        JsonNode node = claims.get(name);
        return node != null && node.isString() ? node.asString() : null;
    }

    private static String bearer(String header) {
        if (header.length() < 7 || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        String token = header.substring(7).trim();
        return token.isEmpty() || token.length() > MAX_TOKEN_LENGTH ? null : token;
    }

    private static InternalJwtRejectedException invalid() {
        return new InternalJwtRejectedException(InternalJwtRejection.INTERMEDIARY_TOKEN_INVALID);
    }
}
