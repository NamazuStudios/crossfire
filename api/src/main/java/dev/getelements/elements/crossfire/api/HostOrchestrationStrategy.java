package dev.getelements.elements.crossfire.api;

import dev.getelements.elements.sdk.annotation.ElementPublic;
import dev.getelements.elements.sdk.annotation.ElementServiceExport;

import java.util.Optional;
import java.util.Set;

/**
 * Selects the host participant for a match's signaling state.
 *
 * Implementations are resolved per {@link dev.getelements.elements.sdk.model.application.MatchmakingApplicationConfiguration}
 * via an {@link dev.getelements.elements.sdk.model.application.ElementServiceReference} stored in the
 * configuration's {@code hostOrchestration} field. When no reference is configured, the bundled
 * peer-to-peer strategy (first connected participant, promotion on disconnect) is used.
 *
 * Implementations must be stateless with respect to a single match: they may be shared across
 * all matches of a configuration and are invoked while holding the match state's write lock, so
 * they must not block or perform I/O.
 */
@ElementPublic
@ElementServiceExport
public interface HostOrchestrationStrategy {

    /**
     * The well-known host constant: a reserved participant identity meaning "the authority of
     * this match" — whoever currently holds the host role. Deliberately zero-filled and outside
     * the real profile-id space (Elements profile ids are 24-hex ObjectIds, which are never
     * all-zero), so it can never collide with a real profile.
     *
     * Signals addressed to this id are delivered to the connection currently holding the host
     * role; signals originating from an orchestrated (non-profile) host connection carry this id
     * as their originator. A match has at most one live host connection: a new connection under
     * this identity displaces the previous one.
     */
    String HOST_PROFILE_ID = "000000000000000000000000";

    /**
     * Selects the host profile ID from the set of currently connected participants.
     *
     * Called both for initial host assignment (when no host is currently assigned, typically as
     * the first participant connects) and for reassignment after the current host has
     * disconnected.
     *
     * @param matchId the ID of the match
     * @param connectedProfiles profile IDs of the participants considered connected; the order
     *                          is stable and reflects connection order where the caller can
     *                          provide it (a linked set)
     * @param currentHost the profile ID of the current host, or empty if none is assigned
     * @return the profile ID to designate as host, or empty if no host should be assigned
     */
    Optional<String> selectHost(
            String matchId,
            Set<String> connectedProfiles,
            Optional<String> currentHost);

    /**
     * Verifies a host access key presented at a HOST_KEY handshake, for the given match.
     *
     * Host access keys are signed credentials issued by a match's host orchestrator (typically
     * JWTs bound to the match). Verification is entirely the strategy's responsibility —
     * signature, expiry, and match binding — because only the strategy knows how its keys were
     * issued.
     *
     * The default implementation rejects every key: peer-to-peer hosting never admits
     * orchestrated hosts, and only strategies that issue keys should accept them.
     *
     * @param matchId the ID of the match the key is presented against
     * @param hostKey the presented key material
     * @return true if the key is valid for this match and the bearer may connect as the host
     */
    default boolean verifyHostKey(String matchId, String hostKey) {
        return false;
    }

    /**
     * Notifies the strategy that the orchestrated host's connection for a match was vacated (the
     * host connection dropped). Called only when the vacated connection held the well-known host
     * identity ({@code HOST_PROFILE_ID}); peer-host vacancies are handled by ordinary
     * reassignment via {@link #selectHost}.
     *
     * The strategy may re-issue keys, promote a peer, or leave the match hostless. Called while
     * holding the match state's write lock; must not block or perform I/O.
     *
     * @param matchId the ID of the match whose host connection dropped
     */
    default void onHostVacancy(String matchId) { }

}
