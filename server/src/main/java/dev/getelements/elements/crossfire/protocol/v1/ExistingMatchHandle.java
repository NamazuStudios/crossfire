package dev.getelements.elements.crossfire.protocol.v1;

import dev.getelements.elements.crossfire.api.HostOrchestrationStrategy;
import dev.getelements.elements.crossfire.api.MatchHandle;
import dev.getelements.elements.crossfire.api.MatchmakingAlgorithm;
import dev.getelements.elements.crossfire.api.MatchmakingRequest;
import dev.getelements.elements.crossfire.api.model.handshake.HandshakeResponse;
import dev.getelements.elements.crossfire.api.model.handshake.HostHandshakeRequest;
import dev.getelements.elements.crossfire.api.model.handshake.MatchedResponse;
import dev.getelements.elements.sdk.model.application.MatchmakingApplicationConfiguration;
import dev.getelements.elements.sdk.model.match.MultiMatch;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * A {@link MatchHandle} over a match that already exists — used by the HOST_KEY handshake path,
 * which does not run a matchmaking algorithm (the orchestrated host is never matched nor added
 * to the match's profile roster; it connects directly as the well-known host identity).
 *
 * Only the response and result accessors are meaningful; lifecycle operations are no-ops (the
 * host handshake performs no matchmaking to leave or cancel).
 */
class ExistingMatchHandle implements MatchHandle<HostHandshakeRequest> {

    private static final Logger logger = LoggerFactory.getLogger(ExistingMatchHandle.class);

    private final MultiMatch match;

    private final MatchmakingApplicationConfiguration configuration;

    ExistingMatchHandle(
            final MultiMatch match,
            final MatchmakingApplicationConfiguration configuration) {
        this.match = match;
        this.configuration = configuration;
    }

    @Override
    public HandshakeResponse newHandshakeResponse() {
        final var matched = new MatchedResponse();
        matched.setMatchId(match.getId());
        matched.setProfileId(HostOrchestrationStrategy.HOST_PROFILE_ID);
        return matched;
    }

    @Override
    public MatchmakingAlgorithm<?, ?> getAlgorithm() {
        // No matchmaking algorithm ran for the host handshake.
        return null;
    }

    @Override
    public void startMatching() {
        logger.warn("startMatching() on an existing match handle (host handshake) — ignored.");
    }

    @Override
    public void endMatch() {
        logger.warn("endMatch() on an existing match handle (host handshake) — ignored; use the END control or the service API.");
    }

    @Override
    public void openMatch() {
        logger.warn("openMatch() on an existing match handle (host handshake) — ignored.");
    }

    @Override
    public void closeMatch() {
        logger.warn("closeMatch() on an existing match handle (host handshake) — ignored.");
    }

    @Override
    public void leaveMatch() {
        logger.warn("leaveMatch() on an existing match handle (host handshake) — ignored.");
    }

    @Override
    public Optional<MultiMatch> findResult() {
        return Optional.of(match);
    }

    @Override
    public MatchmakingRequest<HostHandshakeRequest> getRequest() {
        // The host handshake performed no matchmaking; no request exists.
        return null;
    }

    MatchmakingApplicationConfiguration getConfiguration() {
        return configuration;
    }

}
