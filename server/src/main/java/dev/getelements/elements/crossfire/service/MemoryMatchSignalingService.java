package dev.getelements.elements.crossfire.service;

import dev.getelements.elements.crossfire.api.HostOrchestrationStrategy;
import dev.getelements.elements.crossfire.api.model.ProtocolMessage;
import dev.getelements.elements.crossfire.api.model.error.InvalidConfigurationException;
import dev.getelements.elements.crossfire.api.model.error.MatchDeletedException;
import dev.getelements.elements.crossfire.api.model.signal.BroadcastSignal;
import dev.getelements.elements.crossfire.api.model.signal.DirectSignal;
import dev.getelements.elements.sdk.ElementRegistrySupplier;
import dev.getelements.elements.sdk.Subscription;
import dev.getelements.elements.sdk.annotation.ElementDefaultAttribute;
import dev.getelements.elements.sdk.annotation.ElementEventConsumer;
import dev.getelements.elements.sdk.annotation.ElementServiceExport;
import dev.getelements.elements.sdk.annotation.ElementServiceReference;
import dev.getelements.elements.sdk.dao.MultiMatchDao;
import dev.getelements.elements.sdk.model.application.MatchmakingApplicationConfiguration;
import dev.getelements.elements.sdk.model.exception.ForbiddenException;
import dev.getelements.elements.sdk.model.exception.InvalidMultiMatchPhaseException;
import dev.getelements.elements.sdk.model.exception.MultiMatchNotFoundException;
import dev.getelements.elements.sdk.model.match.MultiMatch;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;

import static dev.getelements.elements.sdk.dao.MultiMatchDao.MULTI_MATCH_DELETED;
import static dev.getelements.elements.sdk.model.match.MultiMatchStatus.ENDED;

/**
 * The export lives HERE (on the implementation, in this element's scanned
 * classpath) rather than on the interface: the interface moved to the crossfire
 * API module so other Elements can see the type, and the annotation scanner
 * covers only this element's own classes — an @ElementServiceExport on the
 * interface (in the api jar) is invisible to it. Same pattern as
 * KeyedHostOrchestrationStrategy exporting the api's HostOrchestrationStrategy.
 */
@ElementServiceExport(MatchSignalingService.class)
public class MemoryMatchSignalingService implements MatchSignalingService {

    private static final Logger logger = LoggerFactory.getLogger(MemoryMatchSignalingService.class);

    @ElementDefaultAttribute("256")
    public static final String MAX_BACKLOG_SIZE = "elements.crossfire.match.signaling.max.backlog.size";

    private final ConcurrentMap<String, MemoryMatchState> matches = new ConcurrentHashMap<>();

    private int maxBacklogSize;

    private MultiMatchDao multiMatchDao;

    private HostOrchestrationStrategy defaultHostOrchestrationStrategy;

    @Override
    public Optional<String> findHost() {
        return Optional.empty();
    }

    @Override
    public void send(final String matchId, final BroadcastSignal signal) {

        logger.debug("__SIG_B__ match={} sender={} type={}",
                matchId, signal.getProfileId(), signal.getType());

        final var match = getSignalableMatch(matchId);
        final var profiles = getMongoMultiMatchDao().getProfiles(match.getId());

        final var exists = profiles
                .stream()
                .anyMatch(p -> p.getId().equals(signal.getProfileId()));

        // The orchestrated host is not a match profile — its signals originate from the
        // well-known host constant and are admitted by identity, not by roster membership.
        final var isHostIdentity = HostOrchestrationStrategy.HOST_PROFILE_ID.equals(signal.getProfileId());

        if (!exists && !isHostIdentity) {
            throw new ForbiddenException("Profile with id " + signal.getProfileId() + " does not exist");
        }

        matches.computeIfAbsent(match.getId(), id -> newMemoryMatchState(match))
               .send(signal);

    }

    @Override
    public void send(final String matchId, final DirectSignal signal) {

        logger.debug("__SIG_D__ match={} sender={} recipient={} type={}",
                matchId, signal.getProfileId(), signal.getRecipientProfileId(), signal.getType());

        final var match = getSignalableMatch(matchId);
        final var profiles = getMongoMultiMatchDao().getProfiles(match.getId());

        final var isHostIdentity = HostOrchestrationStrategy.HOST_PROFILE_ID.equals(signal.getProfileId());

        final var senderExists = profiles
                .stream()
                .anyMatch(p -> p.getId().equals(signal.getProfileId()));

        final var recipientExists = profiles
                .stream()
                .anyMatch(p -> p.getId().equals(signal.getRecipientProfileId()));

        final var recipientIsHostIdentity =
                HostOrchestrationStrategy.HOST_PROFILE_ID.equals(signal.getRecipientProfileId());

        if (!senderExists && !isHostIdentity) {
            throw new ForbiddenException("Profile with id " + signal.getProfileId() + " does not exist");
        } else if (!recipientExists && !recipientIsHostIdentity) {
            throw new ForbiddenException("Recipient profile with id " + signal.getRecipientProfileId() + " does not exist");
        }

        matches.computeIfAbsent(match.getId(), id -> newMemoryMatchState(match))
               .send(signal);

    }

    @Override
    public boolean join(final String matchId, final String profileId) {

        final var match = getSignalableMatch(matchId);
        final var profiles = getMongoMultiMatchDao().getProfiles(match.getId());

        final var exists = profiles
                .stream()
                .anyMatch(p -> p.getId().equals(profileId));

        if (!exists)
            throw new ForbiddenException("Profile " + profileId + " is not part of match " + matchId);

        return matches
                .computeIfAbsent(match.getId(), id -> newMemoryMatchState(match))
                .join(profileId);

    }

    @Override
    public Subscription connect(
            final String matchId,
            final String profileId,
            final Consumer<ProtocolMessage> onMessage,
            final Consumer<Throwable> onError) {

        final var match = getSignalableMatch(matchId);

        // The orchestrated host is not a match profile — it connects under the well-known host
        // constant and is admitted by identity (key verification happened at the handshake; the
        // in-process path is trusted Element code), not by roster membership.
        if (!HostOrchestrationStrategy.HOST_PROFILE_ID.equals(profileId)) {
            final var profiles = getMongoMultiMatchDao().getProfiles(match.getId());
            final var exists = profiles
                    .stream()
                    .anyMatch(p -> p.getId().equals(profileId));
            if (!exists)
                throw new ForbiddenException("Profile " + profileId + " is not part of match " + matchId);
        }

        return matches
                .computeIfAbsent(match.getId(), id -> newMemoryMatchState(match))
                .connect(profileId, onMessage, onError);

    }

    @Override
    public Subscription connectAsHost(
            final String matchId,
            final Consumer<ProtocolMessage> onMessage,
            final Consumer<Throwable> onError) {
        return connect(matchId, HostOrchestrationStrategy.HOST_PROFILE_ID, onMessage, onError);
    }

    private MultiMatch getSignalableMatch(final String matchId) {

        final var match = getMongoMultiMatchDao().getMultiMatch(matchId);

        if (ENDED.equals(match.getStatus())) {
            throw new MatchDeletedException("Match is not active: %s".formatted(matchId));
        }

        return match;

    }

    private MemoryMatchState newMemoryMatchState(final MultiMatch match) {

        final var strategy = resolveHostOrchestrationStrategy(match.getConfiguration());

        final var parameters = new MemoryMatchState.Parameters(
                match.getId(),
                getMaxBacklogSize(),
                strategy,
                this::onAllParticipantsLeft,
                this::onnAllParticipantsDisconnected
        );

        return new MemoryMatchState(parameters);
    }

    private HostOrchestrationStrategy resolveHostOrchestrationStrategy(
            final MatchmakingApplicationConfiguration configuration) {
        return HostOrchestrationStrategies.resolve(
                getClass(),
                (dev.getelements.elements.sdk.model.application.ElementServiceReference) hostOrchestrationOf(configuration),
                defaultHostOrchestrationStrategy);
    }

    /**
     * Reads the configuration's host-orchestration reference reflectively: the
     * {@code getHostOrchestration()} accessor only exists on Elements 3.9.2+ SDK
     * models, and crossfire 1.1.7 can otherwise be deployed on an older runtime
     * (where a hard call site is a {@link NoSuchMethodError} that kills the
     * signaling join). On such runtimes there is no orchestration to resolve —
     * return null and fall back to the default peer-to-peer strategy.
     *
     * <p>WHY REFLECTION (and not, say, catching the linkage error): the reflective
     * lookup <em>prevents the linkage from ever being attempted</em>. A direct call
     * site fails with {@link NoSuchMethodError} — an {@link Error} from the JVM's
     * lazy linker, thrown mid-invocation on whatever thread made the call (on
     * 3.9.0 that was a Jetty WebSocket flusher, so guests saw a dead socket / 1011
     * instead of an error). {@code Class.getMethod()} instead throws the ordinary,
     * checked {@link NoSuchMethodException} <em>before</em> any invocation: we ask
     * whether this runtime has the method, and "no" is a predictable answer, not a
     * crash. Returning null on a method-less runtime is also semantically exact,
     * not a swallowed failure: a model without the field can never carry an
     * orchestration reference, so the default peer-to-peer host strategy is the
     * only correct answer there.</p>
     *
     * <p>The {@code (ElementServiceReference)} cast at the call site is the one
     * place the possibly-absent <em>type</em> is touched, deliberately: a
     * {@code checkcast} on a null operand always succeeds without resolving the
     * class (JVM spec carve-out), so a null from this method never triggers class
     * loading on runtimes lacking {@code ElementServiceReference} itself.</p>
     *
     * <p><strong>REMOVE THIS when the supported Elements floor reaches
     * 3.9.2-rc-7</strong> (or whichever release makes {@code hostOrchestration}
     * universal across deployments crossfire ships into): delete this method and
     * call {@code configuration.getHostOrchestration()} directly at the call
     * site, and let the compiler's NoSuchMethodError-if-skew be the loud, early
     * failure it was always meant to be. This compatibility shim is tracked as
     * temporary on purpose — do not build on it.</p>
     */
    private Object hostOrchestrationOf(final MatchmakingApplicationConfiguration configuration) {
        try {
            final var method = MatchmakingApplicationConfiguration.class.getMethod("getHostOrchestration");
            return method.invoke(configuration);
        } catch (final NoSuchMethodException notOnThisRuntime) {
            logger.debug("This runtime's SDK predates host orchestration - using the default host strategy.");
            return null;
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException("Could not read hostOrchestration from the match configuration.", e);
        }
    }

    private void endAndRemove(final String matchId) {
        try {

            final var match = getMongoMultiMatchDao().endMatch(matchId);

            if (matches.remove(match.getId()) == null) {
                logger.debug("Could not find MultiMatchState for ended MultiMatch {}.", matchId);
            }

        } catch (MultiMatchNotFoundException ex) {
            logger.debug("Could not end MultiMatch {} because it was not found.", matchId);
        } catch (InvalidMultiMatchPhaseException ex) {
            logger.debug("Could not end MultiMatch {} because it was in an invalid state: {}", matchId, ex.getActual());
        }
    }

    private void onAllParticipantsLeft(final MemoryMatchState memoryMatchState) {
        final var matchId = memoryMatchState.getParameters().matchId();
        logger.info("All participants left {}. Removing.", matchId);
        endAndRemove(matchId);
    }

    private void onnAllParticipantsDisconnected(final MemoryMatchState memoryMatchState) {
        final var matchId = memoryMatchState.getParameters().matchId();
        logger.info("All participants disconnected {}. Removing.", matchId);
        endAndRemove(matchId);
    }

    @Override
    public boolean leave(final String matchId, final String profileId) {
        final var state = matches.get(matchId);
        return state != null && state.leave(profileId);
    }

    @Override
    public void assignHost(final String matchId) {
        final var state = matches.get(matchId);
        if (state != null) {
            state.assignHost();
        }
    }

    @Override
    public void assignHost(final String matchId, final String profileId) {
        final var state = matches.get(matchId);
        if (state != null) {
            state.assignHost(profileId);
        }
    }

    public int getMaxBacklogSize() {
        return maxBacklogSize;
    }

    @Inject
    public void setMaxBacklogSize(@Named(MAX_BACKLOG_SIZE) int maxBacklogSize) {
        this.maxBacklogSize = maxBacklogSize;
    }

    public HostOrchestrationStrategy getDefaultHostOrchestrationStrategy() {
        return defaultHostOrchestrationStrategy;
    }

    @Inject
    public void setDefaultHostOrchestrationStrategy(
            final HostOrchestrationStrategy defaultHostOrchestrationStrategy) {
        this.defaultHostOrchestrationStrategy = defaultHostOrchestrationStrategy;
    }

    public MultiMatchDao getMongoMultiMatchDao() {
        return multiMatchDao;
    }

    @Inject
    public void setMongoMultiMatchDao(MultiMatchDao mongoMultiMatchDao) {
        this.multiMatchDao = mongoMultiMatchDao;
    }

    @ElementEventConsumer(value = MULTI_MATCH_DELETED, via = @ElementServiceReference(MatchSignalingService.class))
    public void onMatchDeleted(final MultiMatch multiMatch) {

        final var existing = matches.remove(multiMatch.getId());

        if (existing == null) {
            logger.debug("No match mailboxes for match {}", multiMatch.getId());
        } else {
            final var ex = new MatchDeletedException();
            existing.error(ex);
        }

    }

}
