package dev.getelements.elements.crossfire.protocol.v1;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Base64;
import java.util.Map;
import java.util.Optional;

/**
 * Minimal, unverified access to a host access key's claims.
 *
 * Parses the JWT payload (without signature verification — that is the host orchestration
 * strategy's job) solely to locate the match the key binds itself to, so the right strategy can
 * be resolved to do the verifying. A forged subject cannot get past the strategy's signature
 * check, so the unverified parse is safe.
 */
final class HostKeyJwt {

    private static final ObjectMapper mapper = new ObjectMapper();

    private HostKeyJwt() {
    }

    /**
     * Extracts the subject (the bound match ID) from a host access key, empty if the key is
     * malformed or carries no usable subject.
     */
    static Optional<String> subjectOf(final String hostKey) {
        if (hostKey == null || hostKey.isBlank()) {
            return Optional.empty();
        }
        try {
            final var parts = hostKey.split("\\.");
            if (parts.length != 3) {
                return Optional.empty();
            }
            final var claims = mapper.readValue(
                    Base64.getUrlDecoder().decode(parts[1]), Map.class);
            return claims.get("sub") instanceof String sub && !sub.isBlank()
                    ? Optional.of(sub)
                    : Optional.empty();
        } catch (final Exception e) {
            return Optional.empty();
        }
    }

}
