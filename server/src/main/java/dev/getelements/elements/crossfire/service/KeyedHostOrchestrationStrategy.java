package dev.getelements.elements.crossfire.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.getelements.elements.crossfire.api.HostOrchestrationStrategy;
import dev.getelements.elements.sdk.annotation.ElementDefaultAttribute;
import dev.getelements.elements.sdk.annotation.ElementServiceExport;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The keyed {@link HostOrchestrationStrategy}: admits orchestrated, profileless host connections
 * authenticated by host access keys — short-lived signed JWTs issued by the game's host
 * orchestrator (typically the game's own Element, which issues keys to whatever endpoint should
 * act as the match's authority, including none at all when the orchestrator hosts server-side
 * via {@link MatchSignalingService#connectAsHost}).
 *
 * <h3>Key format</h3>
 * A compact JWS: base64url(header).base64url(claims).base64url(signature).
 * Supported algorithms: <b>HS256</b> (shared secret) and <b>RS256</b> (RSA public key).
 * Required claims: {@code sub} (the match ID the key is valid for), {@code role} ("host"),
 * and {@code exp} (epoch seconds). A key is valid for exactly one match — presenting it against
 * any other match fails verification.
 *
 * <h3>Configuration (Element attributes)</h3>
 * <ul>
 *   <li>{@link #SECRET} — HS256 shared secret (Base64 or raw).</li>
 *   <li>{@link #PUBLIC_KEY_PEM} — RS256 public key, PEM (X.509 SubjectPublicKeyInfo).</li>
 *   <li>At least one must be configured; a strategy with neither rejects every key.</li>
 * </ul>
 *
 * Referenced from a matchmaking application configuration as
 * {@code hostOrchestration = {elementName: "crossfire", serviceName: "KEYED"}}.
 *
 * Vacancy policy: the default implementation only logs. Orchestrators that re-issue keys or
 * promote peers subclass/override {@link #onHostVacancy(String)}.
 */
@ElementServiceExport(value = HostOrchestrationStrategy.class, name = KeyedHostOrchestrationStrategy.NAME)
public class KeyedHostOrchestrationStrategy implements HostOrchestrationStrategy {

    public static final String NAME = "KEYED";

    /**
     * Attribute holding the HS256 shared secret. May be raw or Base64 (Base64 is detected by
     * decoding to printable bytes that round-trip).
     */
    @ElementDefaultAttribute("")
    public static final String SECRET = "elements.crossfire.host.key.secret";

    /**
     * Attribute holding the RS256 public key in PEM (X.509 SubjectPublicKeyInfo) form.
     */
    @ElementDefaultAttribute("")
    public static final String PUBLIC_KEY_PEM = "elements.crossfire.host.key.public-key";

    private static final Logger logger = LoggerFactory.getLogger(KeyedHostOrchestrationStrategy.class);

    private static final ObjectMapper mapper = new ObjectMapper();

    private String secret;

    private String publicKeyPem;

    @Override
    public Optional<String> selectHost(
            final String matchId,
            final Set<String> connectedProfiles,
            final Optional<String> currentHost) {

        // Keyed hosting does not change peer-to-peer host selection among PROFILE participants:
        // the orchestrated host joins through the HOST_KEY handshake (or connectAsHost), not
        // through strategy selection. Fall back to the standard peer-to-peer behavior.
        if (currentHost.isPresent() && connectedProfiles.contains(currentHost.get())) {
            return currentHost;
        }

        return connectedProfiles.stream().findFirst();

    }

    @Override
    public boolean verifyHostKey(final String matchId, final String hostKey) {

        if (hostKey == null || hostKey.isBlank()) {
            return false;
        }

        try {

            final var parts = hostKey.split("\\.");
            if (parts.length != 3) {
                return false;
            }

            final var header = mapper.readValue(decode(parts[0]), Map.class);
            final var claims = mapper.readValue(decode(parts[1]), Map.class);

            final var signatureValid = switch (String.valueOf(header.get("alg"))) {
                case "HS256" -> verifyHmac(parts, secretBytes());
                case "RS256" -> verifyRsa(parts);
                default -> false;
            };

            if (!signatureValid) {
                logger.warn("Host key rejected: bad signature.");
                return false;
            }

            if (!matchId.equals(claims.get("sub"))) {
                logger.warn("Host key rejected: bound to match {}, presented for match {}.", claims.get("sub"), matchId);
                return false;
            }

            if (!"host".equals(claims.get("role"))) {
                logger.warn("Host key rejected: role claim is not 'host'.");
                return false;
            }

            if (claims.get("exp") instanceof Number exp && exp.longValue() <= nowEpochSeconds()) {
                logger.warn("Host key rejected: expired.");
                return false;
            }

            return true;

        } catch (final Exception e) {
            logger.warn("Host key verification failed: {}", e.getMessage());
            return false;
        }

    }

    @Override
    public void onHostVacancy(final String matchId) {
        // Default: log and leave the match hostless. Orchestrators that re-issue keys or
        // promote peers subclass this strategy and override.
        logger.warn("Orchestrated host connection for match {} was vacated; no host is assigned.", matchId);
    }

    private long nowEpochSeconds() {
        return System.currentTimeMillis() / 1000;
    }

    private boolean verifyHmac(final String[] parts, final byte[] secretBytes) throws Exception {
        final var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secretBytes, "HmacSHA256"));
        final var expected = mac.doFinal((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        final var presented = Base64.getUrlDecoder().decode(parts[2]);
        return java.security.MessageDigest.isEqual(expected, presented);
    }

    private boolean verifyRsa(final String[] parts) throws Exception {
        final var pem = getPublicKeyPem()
                .replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s", "");
        final var keyBytes = Base64.getMimeDecoder().decode(pem);
        final var keyFactory = KeyFactory.getInstance("RSA");
        final var publicKey = keyFactory.generatePublic(new X509EncodedKeySpec(keyBytes));
        final var signature = Signature.getInstance("SHA256withRSA");
        signature.initVerify(publicKey);
        signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        return signature.verify(Base64.getUrlDecoder().decode(parts[2]));
    }

    private byte[] secretBytes() {
        final var s = getSecret();
        if (s == null || s.isBlank()) {
            throw new IllegalStateException("No host key secret configured (" + SECRET + ").");
        }
        // Prefer Base64 when the value decodes cleanly; treat it as raw otherwise.
        try {
            return Base64.getDecoder().decode(s);
        } catch (final IllegalArgumentException raw) {
            return s.getBytes(StandardCharsets.UTF_8);
        }
    }

    private byte[] decode(final String segment) {
        return Base64.getUrlDecoder().decode(segment);
    }

    public String getSecret() {
        return secret;
    }

    @Inject
    public void setSecret(@Named(SECRET) final String secret) {
        this.secret = secret;
    }

    public String getPublicKeyPem() {
        return publicKeyPem;
    }

    @Inject
    public void setPublicKeyPem(@Named(PUBLIC_KEY_PEM) final String publicKeyPem) {
        this.publicKeyPem = publicKeyPem;
    }

}
