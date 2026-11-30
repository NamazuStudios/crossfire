package dev.getelements.elements.crossfire.api.model.signal;

import dev.getelements.elements.crossfire.api.model.ProtocolMessageType;
import jakarta.validation.constraints.NotNull;

/**
 * A signal indicating that a participant has left the match (the {@code LEAVE}
 * control message). This signal is sent by the server to the remaining
 * participants; it is server-only.
 *
 * The lifecycle is {@code ONCE}: the leaver's per-participant outboxes are
 * removed together with their match state when they leave, so there is nothing
 * left to replay this signal from. Peers which are not connected at the moment
 * of the leave do not receive it (a reconnecting participant re-derives
 * presence from the live roster rather than from replayed leave signals).
 */
public class LeaveBroadcastSignal implements BroadcastSignal {

    @NotNull
    private String profileId;

    @Override
    public String getProfileId() {
        return profileId;
    }

    public void setProfileId(String profileId) {
        this.profileId = profileId;
    }

    @Override
    public SignalLifecycle getLifecycle() {
        return SignalLifecycle.ONCE;
    }

    @Override
    public boolean isServerOnly() {
        return true;
    }

    @Override
    public ProtocolMessageType getType() {
        return ProtocolMessageType.SIGNAL_LEAVE;
    }

}
