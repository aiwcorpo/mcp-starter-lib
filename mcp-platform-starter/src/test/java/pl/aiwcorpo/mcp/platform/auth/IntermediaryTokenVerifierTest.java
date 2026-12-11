package pl.aiwcorpo.mcp.platform.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** What the contract vectors (ES256 only) leave open: other algorithms, an array {@code aud}, {@code nbf}, and how the JWKS is fetched. */
class IntermediaryTokenVerifierTest {

    private static final String ISSUER = "https://intermediary.corp.local";
    private static final String AUDIENCE = "mcp-jira";
    private static final Instant NOW = Instant.parse("2026-10-26T12:00:10Z");

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final RSAKey rsa = key("idp-rsa");
    private final AtomicInteger fetches = new AtomicInteger();

    private static RSAKey key(String kid) {
        try {
            return new RSAKeyGenerator(2048).keyID(kid).generate();
        } catch (com.nimbusds.jose.JOSEException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private IntermediaryTokenVerifier verifier(Set<JWSAlgorithm> algorithms, RSAKey... published) {
        String jwks = new JWKSet(List.of(published)).toString();
        return new IntermediaryTokenVerifier(ISSUER, AUDIENCE, algorithms, () -> {
            fetches.incrementAndGet();
            return jwks;
        }, clock, Duration.ofMinutes(10), Duration.ofHours(1), Duration.ofSeconds(30));
    }

    private String token(RSAKey signer, JWSAlgorithm alg, String claims) throws Exception {
        JWSObject jws = new JWSObject(new JWSHeader.Builder(alg).keyID(signer.getKeyID()).build(), new Payload(claims));
        jws.sign(new RSASSASigner(signer));
        return "Bearer " + jws.serialize();
    }

    private static String claims(String aud, long exp, String extra) {
        return "{\"iss\":\"" + ISSUER + "\",\"aud\":" + aud + ",\"exp\":" + exp + extra + "}";
    }

    private static String reason(Throwable ex) {
        return ((InternalJwtRejectedException) ex).reason().code();
    }

    @Test
    void anRs256TokenWithAnAudienceArrayPasses() throws Exception {
        long exp = NOW.getEpochSecond() + 300;
        verifier(IntermediaryTokenVerifier.DEFAULT_ALGORITHMS, rsa)
                .verify(List.of(token(rsa, JWSAlgorithm.RS256, claims("[\"other\",\"mcp-jira\"]", exp, ""))));
    }

    @Test
    void anAlgorithmOutsideTheConfiguredSetIsInvalid() throws Exception {
        String token = token(rsa, JWSAlgorithm.RS256, claims("\"mcp-jira\"", NOW.getEpochSecond() + 300, ""));

        assertThatThrownBy(() -> verifier(Set.of(JWSAlgorithm.ES256), rsa).verify(List.of(token)))
                .extracting(IntermediaryTokenVerifierTest::reason).isEqualTo("intermediary_token_invalid");
    }

    @Test
    void aTokenWithoutExpOrNotYetValidBeyondTheToleranceIsInvalid() throws Exception {
        IntermediaryTokenVerifier verifier = verifier(IntermediaryTokenVerifier.DEFAULT_ALGORITHMS, rsa);
        String withoutExp = token(rsa, JWSAlgorithm.RS256, "{\"iss\":\"" + ISSUER + "\",\"aud\":\"mcp-jira\"}");
        String future = token(rsa, JWSAlgorithm.RS256,
                claims("\"mcp-jira\"", NOW.getEpochSecond() + 300, ",\"nbf\":" + (NOW.getEpochSecond() + 31)));
        String edge = token(rsa, JWSAlgorithm.RS256,
                claims("\"mcp-jira\"", NOW.getEpochSecond() + 300, ",\"nbf\":" + (NOW.getEpochSecond() + 30)));

        assertThatThrownBy(() -> verifier.verify(List.of(withoutExp))).extracting(IntermediaryTokenVerifierTest::reason)
                .isEqualTo("intermediary_token_invalid");
        assertThatThrownBy(() -> verifier.verify(List.of(future))).extracting(IntermediaryTokenVerifierTest::reason)
                .isEqualTo("intermediary_token_invalid");
        verifier.verify(List.of(edge));
    }

    @Test
    void severalAuthorizationHeadersOrAnotherSchemeAreInvalidAndNoHeaderIsMissing() throws Exception {
        IntermediaryTokenVerifier verifier = verifier(IntermediaryTokenVerifier.DEFAULT_ALGORITHMS, rsa);
        String good = token(rsa, JWSAlgorithm.RS256, claims("\"mcp-jira\"", NOW.getEpochSecond() + 300, ""));

        assertThatThrownBy(() -> verifier.verify(List.of(good, good))).extracting(IntermediaryTokenVerifierTest::reason)
                .isEqualTo("intermediary_token_invalid");
        assertThatThrownBy(() -> verifier.verify(List.of("Basic dXNlcjpwYXNz"))).extracting(IntermediaryTokenVerifierTest::reason)
                .isEqualTo("intermediary_token_invalid");
        assertThatThrownBy(() -> verifier.verify(List.of())).extracting(IntermediaryTokenVerifierTest::reason)
                .isEqualTo("intermediary_token_missing");
    }

    @Test
    void theJwksIsFetchedOnceAndAnUnknownKidFetchesItAgainAtMostOncePerInterval() throws Exception {
        IntermediaryTokenVerifier verifier = verifier(IntermediaryTokenVerifier.DEFAULT_ALGORITHMS, rsa);
        String good = token(rsa, JWSAlgorithm.RS256, claims("\"mcp-jira\"", NOW.getEpochSecond() + 300, ""));
        String unknown = token(key("idp-other"), JWSAlgorithm.RS256, claims("\"mcp-jira\"", NOW.getEpochSecond() + 300, ""));

        verifier.verify(List.of(good));
        verifier.verify(List.of(good));
        assertThat(fetches).hasValue(1);

        assertThatThrownBy(() -> verifier.verify(List.of(unknown))).extracting(IntermediaryTokenVerifierTest::reason)
                .isEqualTo("intermediary_token_invalid");
        assertThatThrownBy(() -> verifier.verify(List.of(unknown))).extracting(IntermediaryTokenVerifierTest::reason)
                .isEqualTo("intermediary_token_invalid");
        assertThat(fetches).as("the clock is fixed: the minimum interval has not passed").hasValue(1);
    }

    @Test
    void anUnreachableIssuerWithoutACachedCopyIsAnInfrastructureFailure() throws Exception {
        IntermediaryTokenVerifier verifier = new IntermediaryTokenVerifier(ISSUER, AUDIENCE,
                IntermediaryTokenVerifier.DEFAULT_ALGORITHMS, () -> {
                    throw new java.io.IOException("down");
                }, clock, Duration.ofMinutes(10), Duration.ofHours(1), Duration.ofSeconds(30));
        String good = token(rsa, JWSAlgorithm.RS256, claims("\"mcp-jira\"", NOW.getEpochSecond() + 300, ""));

        assertThatThrownBy(() -> verifier.verify(List.of(good))).isInstanceOf(InternalJwtRejectedException.class)
                .extracting(IntermediaryTokenVerifierTest::reason).isEqualTo("jwks_unavailable");
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void aCopyOlderThanMaxStaleStopsVerifyingWhenTheIssuerCannotBeReached() throws Exception {
        MutableClock moving = new MutableClock(NOW);
        String jwks = new JWKSet(List.of(rsa.toPublicJWK())).toString();
        AtomicInteger calls = new AtomicInteger();
        IntermediaryTokenVerifier verifier = new IntermediaryTokenVerifier(ISSUER, AUDIENCE,
                IntermediaryTokenVerifier.DEFAULT_ALGORITHMS, () -> {
                    if (calls.incrementAndGet() > 1) {
                        throw new java.io.IOException("down");
                    }
                    return jwks;
                }, moving, Duration.ofMinutes(10), Duration.ofHours(1), Duration.ofSeconds(30));
        String good = token(rsa, JWSAlgorithm.RS256, claims("\"mcp-jira\"", NOW.getEpochSecond() + 7200, ""));

        verifier.verify(List.of(good));
        moving.advance(Duration.ofMinutes(30));
        verifier.verify(List.of(good));
        moving.advance(Duration.ofMinutes(31));

        assertThatThrownBy(() -> verifier.verify(List.of(good))).isInstanceOf(InternalJwtRejectedException.class)
                .extracting(IntermediaryTokenVerifierTest::reason).isEqualTo("jwks_unavailable");
    }

    @Test
    void aKeyPublishedForEncryptionOrForAnotherAlgorithmDoesNotVerify() throws Exception {
        RSAKey forEncryption = new RSAKeyGenerator(2048).keyID("idp-enc").keyUse(com.nimbusds.jose.jwk.KeyUse.ENCRYPTION).generate();
        RSAKey forAnotherAlgorithm = new RSAKeyGenerator(2048).keyID("idp-ps").algorithm(JWSAlgorithm.PS256).generate();
        IntermediaryTokenVerifier verifier = verifier(IntermediaryTokenVerifier.DEFAULT_ALGORITHMS,
                forEncryption.toPublicJWK(), forAnotherAlgorithm.toPublicJWK());
        long exp = NOW.getEpochSecond() + 300;

        assertThatThrownBy(() -> verifier.verify(List.of(token(forEncryption, JWSAlgorithm.RS256, claims("\"mcp-jira\"", exp, "")))))
                .extracting(IntermediaryTokenVerifierTest::reason).isEqualTo("intermediary_token_invalid");
        assertThatThrownBy(() -> verifier.verify(List.of(token(forAnotherAlgorithm, JWSAlgorithm.RS256, claims("\"mcp-jira\"", exp, "")))))
                .extracting(IntermediaryTokenVerifierTest::reason).isEqualTo("intermediary_token_invalid");
        verifier.verify(List.of(token(forAnotherAlgorithm, JWSAlgorithm.PS256, claims("\"mcp-jira\"", exp, ""))));
    }
}
