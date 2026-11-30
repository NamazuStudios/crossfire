package dev.getelements.elements.crossfire;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.getelements.elements.crossfire.service.KeyedHostOrchestrationStrategy;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.Map;

import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

/**
 * Verification matrix for {@link KeyedHostOrchestrationStrategy}: signature (HS256/RS256),
 * match binding (sub), role, expiry, and malformed-key handling.
 */
public class KeyedHostOrchestrationStrategyTest {

    private static final String MATCH_ID = "abc123match";
    private static final String OTHER_MATCH_ID = "zzz999match";
    private static final ObjectMapper mapper = new ObjectMapper();

    private KeyedHostOrchestrationStrategy strategy;

    @BeforeMethod
    public void setUp() {
        strategy = new KeyedHostOrchestrationStrategy();
    }

    private static String b64url(final byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] hs256Sign(final String signingInput, final byte[] secret) throws Exception {
        final var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return mac.doFinal(signingInput.getBytes(StandardCharsets.US_ASCII));
    }

    private static String hs256Token(final String matchId, final String role, final Long exp, final byte[] secret) throws Exception {
        final var header = b64url(mapper.writeValueAsBytes(Map.of("alg", "HS256")));
        final var claimsBuilder = new java.util.HashMap<String, Object>();
        claimsBuilder.put("sub", matchId);
        claimsBuilder.put("role", role);
        if (exp != null) claimsBuilder.put("exp", exp);
        final var claims = b64url(mapper.writeValueAsBytes(claimsBuilder));
        final var signature = b64url(hs256Sign(header + "." + claims, secret));
        return header + "." + claims + "." + signature;
    }

    private static String rs256Token(final String matchId, final KeyPair keyPair) throws Exception {
        final var header = b64url(mapper.writeValueAsBytes(Map.of("alg", "RS256")));
        final var claims = b64url(mapper.writeValueAsBytes(Map.of("sub", matchId, "role", "host", "exp", 4102444800L)));
        final var signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(keyPair.getPrivate());
        signature.update((header + "." + claims).getBytes(StandardCharsets.US_ASCII));
        return header + "." + claims + "." + b64url(signature.sign());
    }

    private static String pemFor(final KeyPair keyPair) {
        final var encoded = Base64.getMimeEncoder().encodeToString(keyPair.getPublic().getEncoded());
        return "-----BEGIN PUBLIC KEY-----\n" + encoded + "\n-----END PUBLIC KEY-----";
    }

    @Test
    public void validHs256KeyVerifies() throws Exception {
        strategy.setSecret(Base64.getEncoder().encodeToString("shared-secret".getBytes(StandardCharsets.UTF_8)));
        assertTrue(strategy.verifyHostKey(MATCH_ID,
                hs256Token(MATCH_ID, "host", 4102444800L, "shared-secret".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    public void wrongSecretFails() throws Exception {
        strategy.setSecret(Base64.getEncoder().encodeToString("other-secret".getBytes(StandardCharsets.UTF_8)));
        assertFalse(strategy.verifyHostKey(MATCH_ID,
                hs256Token(MATCH_ID, "host", 4102444800L, "shared-secret".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    public void expiredKeyFails() throws Exception {
        strategy.setSecret("shared-secret");
        assertFalse(strategy.verifyHostKey(MATCH_ID,
                hs256Token(MATCH_ID, "host", 1_600_000_000L, "shared-secret".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    public void keyBoundToAnotherMatchFails() throws Exception {
        strategy.setSecret("shared-secret");
        assertFalse(strategy.verifyHostKey(OTHER_MATCH_ID,
                hs256Token(MATCH_ID, "host", 4102444800L, "shared-secret".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    public void wrongRoleFails() throws Exception {
        strategy.setSecret("shared-secret");
        assertFalse(strategy.verifyHostKey(MATCH_ID,
                hs256Token(MATCH_ID, "player", 4102444800L, "shared-secret".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    public void malformedKeyFails() {
        strategy.setSecret("shared-secret");
        assertFalse(strategy.verifyHostKey(MATCH_ID, "not-a-jwt"));
        assertFalse(strategy.verifyHostKey(MATCH_ID, ""));
        assertFalse(strategy.verifyHostKey(MATCH_ID, null));
    }

    @Test
    public void noSecretConfiguredFails() throws Exception {
        strategy.setSecret("");
        strategy.setPublicKeyPem("");
        assertFalse(strategy.verifyHostKey(MATCH_ID,
                hs256Token(MATCH_ID, "host", 4102444800L, "shared-secret".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    public void validRs256KeyVerifies() throws Exception {
        final var keyPair = KeyPairGenerator.getInstance("RSA").genKeyPair();
        strategy.setPublicKeyPem(pemFor(keyPair));
        assertTrue(strategy.verifyHostKey(MATCH_ID, rs256Token(MATCH_ID, keyPair)));
    }

    @Test
    public void rs256KeyWithWrongKeyFails() throws Exception {
        final var signingPair = KeyPairGenerator.getInstance("RSA").genKeyPair();
        final var verifyingPair = KeyPairGenerator.getInstance("RSA").genKeyPair();
        strategy.setPublicKeyPem(pemFor(verifyingPair));
        assertFalse(strategy.verifyHostKey(MATCH_ID, rs256Token(MATCH_ID, signingPair)));
    }

}
