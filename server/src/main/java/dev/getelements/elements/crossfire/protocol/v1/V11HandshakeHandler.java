package dev.getelements.elements.crossfire.protocol.v1;

import dev.getelements.elements.crossfire.api.HostOrchestrationStrategy;
import dev.getelements.elements.crossfire.api.JoinCodeMatchmakingAlgorithm;
import dev.getelements.elements.crossfire.api.MatchmakingAlgorithm;
import dev.getelements.elements.crossfire.api.model.Version;
import dev.getelements.elements.crossfire.api.model.error.MatchDeletedException;
import dev.getelements.elements.crossfire.api.model.error.MultiMatchConfigurationNotFoundException;
import dev.getelements.elements.crossfire.api.model.error.UnexpectedMessageException;
import dev.getelements.elements.crossfire.api.model.handshake.CreateHandshakeRequest;
import dev.getelements.elements.crossfire.api.model.handshake.HandshakeRequest;
import dev.getelements.elements.crossfire.api.model.handshake.HostHandshakeRequest;
import dev.getelements.elements.crossfire.api.model.handshake.JoinCodeHandshakeRequest;
import dev.getelements.elements.crossfire.protocol.ProtocolMessageHandler;
import dev.getelements.elements.crossfire.service.HostOrchestrationStrategies;
import dev.getelements.elements.sdk.model.application.MatchmakingApplicationConfiguration;
import dev.getelements.elements.sdk.model.exception.ForbiddenException;
import dev.getelements.elements.sdk.model.match.MultiMatchStatus;
import dev.getelements.elements.sdk.model.profile.Profile;
import jakarta.inject.Inject;
import jakarta.websocket.Session;

import java.util.Optional;

public class V11HandshakeHandler extends V1HandshakeHandler {

    private JoinCodeMatchmakingAlgorithm joinCodeMatchmakingAlgorithm;

    private HostOrchestrationStrategy defaultHostOrchestrationStrategy;

    @Override
    protected V1HandshakeStateRecord initStateRecord() {
        return V1HandshakeStateRecord.create(Version.V_1_1);
    }

    @Override
    public void onMessage(
            final ProtocolMessageHandler handler,
            final Session session,
            final HandshakeRequest request) {
        final var type = request.getType();
        switch (type) {
            case CREATE -> onCreateMessage(handler, session, (CreateHandshakeRequest) request);
            case JOIN_CODE -> onJoinCodeMessage(handler, session, (JoinCodeHandshakeRequest) request);
            case HOST_KEY -> onHostKeyMessage(handler, session, (HostHandshakeRequest) request);
            default -> throw new UnexpectedMessageException("Unsupported handshake request type: " + request.getType());
        }
    }

    /**
     * Handles a HOST_KEY handshake: the bearer connects as the match's orchestrated host — the
     * well-known host identity — with no profile and no user session.
     *
     * The key binds itself to a match (its subject). The match is located by that subject, the
     * match's own configured {@link HostOrchestrationStrategy} is resolved, and the strategy
     * verifies the key (signature, expiry, match binding) — the only authority that could have
     * issued keys for that match. On success the connection is established as the host identity,
     * displacing any prior host connection (a match has at most one live host connection).
     */
    private void onHostKeyMessage(final ProtocolMessageHandler handler,
                                  final Session session,
                                  final HostHandshakeRequest request) {

        final var matchIdOptional = HostKeyJwt.subjectOf(request.getHostKey());
        if (matchIdOptional.isEmpty()) {
            logger.warn("Host key handshake rejected: malformed key (no parseable subject).");
            throw new ForbiddenException("Invalid host key.");
        }

        final var match = getMultiMatchDao().getMultiMatch(matchIdOptional.get());

        if (MultiMatchStatus.ENDED.equals(match.getStatus())) {
            throw new MatchDeletedException("Match is not active: %s".formatted(match.getId()));
        }

        final var applicationConfiguration = match.getConfiguration();

        // Reflective for the same pre-3.9.2-runtime reason (and with the same
        // REMOVE-THIS-WHEN-THE-FLOOR-IS-3.9.2 note) as
        // MemoryMatchSignalingService.hostOrchestrationOf — see that method's doc
        // for the full rationale. Short version: the accessor does not exist on
        // older SDK models, and a hard call site is a NoSuchMethodError thrown
        // mid-invocation on this WebSocket handler's thread — a dead host socket
        // instead of an error. Here, unlike the signaling path, a method-less
        // runtime refuses outright: this is the HOST_KEY path, and no strategy
        // could ever be configured there to verify a key against.
        final Object hostOrchestrationReference;
        try {
            hostOrchestrationReference = applicationConfiguration
                    .getClass()
                    .getMethod("getHostOrchestration")
                    .invoke(applicationConfiguration);
        } catch (final NoSuchMethodException notOnThisRuntime) {
            throw new ForbiddenException("This runtime does not support the profileless host handshake.");
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException("Could not read hostOrchestration from the match configuration.", e);
        }

        final var strategy = HostOrchestrationStrategies.resolve(
                getClass(),
                (dev.getelements.elements.sdk.model.application.ElementServiceReference) hostOrchestrationReference,
                getDefaultHostOrchestrationStrategy());

        if (!strategy.verifyHostKey(match.getId(), request.getHostKey())) {
            logger.warn("Host key handshake rejected for match {}.", match.getId());
            throw new ForbiddenException("Invalid host key.");
        }

        logger.info("Host key accepted for match {}; connecting bearer as the host identity.", match.getId());

        final var hostProfile = new Profile();
        hostProfile.setId(HostOrchestrationStrategy.HOST_PROFILE_ID);

        final var authRecord = new ProtocolMessageHandler.AuthRecord(hostProfile, null);
        state.updateAndGet(s -> s.authenticating());
        state.updateAndGet(s -> s.authenticated(authRecord));

        handler.authenticated(authRecord);

        handler.matched(new ProtocolMessageHandler.MultiMatchRecord(
                new ExistingMatchHandle(match, applicationConfiguration),
                applicationConfiguration));

    }

    public HostOrchestrationStrategy getDefaultHostOrchestrationStrategy() {
        return defaultHostOrchestrationStrategy;
    }

    @Inject
    public void setDefaultHostOrchestrationStrategy(
            final HostOrchestrationStrategy defaultHostOrchestrationStrategy) {
        this.defaultHostOrchestrationStrategy = defaultHostOrchestrationStrategy;
    }

    private void onCreateMessage(final ProtocolMessageHandler handler,
                                 final Session session,
                                 final CreateHandshakeRequest request) {
        auth(handler, request, (auth) -> {

            final var application = auth.profile().getApplication();

            final var applicationConfiguration = getApplicationConfigurationDao().getApplicationConfiguration(
                    MatchmakingApplicationConfiguration.class,
                    application.getId(),
                    request.getConfiguration()
            );

            final var matchRequest = new V1MatchRequest<>(
                    handler,
                    state,
                    auth.profile(),
                    request,
                    applicationConfiguration
            );

            final var algorithm = getMatchmakingAlgorithm(
                    JoinCodeMatchmakingAlgorithm.class,
                    applicationConfiguration,
                    getJoinCodeMatchmakingAlgorithm()
            );

            final var pending = algorithm.initialize(matchRequest);
            startMatching(pending);

        });
    }

    private void onJoinCodeMessage(final ProtocolMessageHandler handler,
                                   final Session session,
                                   final JoinCodeHandshakeRequest request) {
            auth(handler, request, (auth) -> {

                final var match = getMultiMatchDao().getMultiMatchByJoinCode(request.getJoinCode());
                final var applicationConfiguration = match.getConfiguration();

                final var matchRequest = new V1MatchRequest<>(
                        handler,
                        state,
                        auth.profile(),
                        request,
                        applicationConfiguration
                );

                final var algorithm = getMatchmakingAlgorithm(
                        JoinCodeMatchmakingAlgorithm.class,
                        applicationConfiguration,
                        getJoinCodeMatchmakingAlgorithm()
                );

                final var pending = algorithm.resume(matchRequest);
                startMatching(pending);

        });
    }

    public JoinCodeMatchmakingAlgorithm getJoinCodeMatchmakingAlgorithm() {
        return joinCodeMatchmakingAlgorithm;
    }

    @Inject
    public void setJoinCodeMatchmakingAlgorithm(JoinCodeMatchmakingAlgorithm joinCodeMatchmakingAlgorithm) {
        this.joinCodeMatchmakingAlgorithm = joinCodeMatchmakingAlgorithm;
    }

}
