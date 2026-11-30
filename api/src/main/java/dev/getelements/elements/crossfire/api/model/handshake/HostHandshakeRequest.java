package dev.getelements.elements.crossfire.api.model.handshake;

import dev.getelements.elements.crossfire.api.model.ProtocolMessageType;
import dev.getelements.elements.crossfire.api.model.Version;
import dev.getelements.elements.sdk.annotation.ElementPublic;
import jakarta.validation.constraints.NotNull;

/**
 * A handshake request connecting the bearer as a match's orchestrated host, authenticated by a
 * host access key issued by the match's host orchestrator (see
 * {@link dev.getelements.elements.crossfire.api.HostOrchestrationStrategy}).
 *
 * No profile and no user session are involved: on successful verification the connection is
 * established as the well-known host identity
 * ({@link dev.getelements.elements.crossfire.api.HostOrchestrationStrategy#HOST_PROFILE_ID}) for
 * the match the key was issued for. A match has at most one live host connection; a new
 * HOST_KEY handshake displaces the previous host connection.
 */
@ElementPublic
public class HostHandshakeRequest implements HandshakeRequest {

    @NotNull
    private Version version;

    @NotNull
    private String hostKey;

    @Override
    public ProtocolMessageType getType() {
        return ProtocolMessageType.HOST_KEY;
    }

    @Override
    public Version getVersion() {
        return version;
    }

    public void setVersion(Version version) {
        this.version = version;
    }

    /**
     * The host access key — a signed credential issued by the match's host orchestrator and
     * bound to the match it authorizes. Verification is delegated to the match's configured
     * {@link dev.getelements.elements.crossfire.api.HostOrchestrationStrategy}.
     */
    public String getHostKey() {
        return hostKey;
    }

    public void setHostKey(String hostKey) {
        this.hostKey = hostKey;
    }

    @Override
    public String getProfileId() {
        // The orchestrated host is not a profile: the connection is established under the
        // well-known host constant instead.
        return null;
    }

    @Override
    public String getSessionKey() {
        // The host access key replaces the user-session credential for orchestrated hosts.
        return null;
    }

}
