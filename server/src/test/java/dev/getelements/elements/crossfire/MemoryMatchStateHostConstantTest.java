package dev.getelements.elements.crossfire;

import dev.getelements.elements.crossfire.api.HostOrchestrationStrategy;
import dev.getelements.elements.crossfire.api.model.ProtocolMessage;
import dev.getelements.elements.crossfire.api.model.ProtocolMessageType;
import dev.getelements.elements.crossfire.api.model.error.DuplicateConnectionException;
import dev.getelements.elements.crossfire.api.model.signal.HostBroadcastSignal;
import dev.getelements.elements.crossfire.api.model.signal.SignalLifecycle;
import dev.getelements.elements.crossfire.api.model.signal.StringRelayDirectSignal;
import dev.getelements.elements.crossfire.service.MemoryMatchState;
import dev.getelements.elements.crossfire.service.PeerToPeerHostOrchestrationStrategy;
import dev.getelements.elements.sdk.Subscription;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

/**
 * Pure unit tests for the profileless-host identity in {@link MemoryMatchState}: the well-known
 * host constant (HOST_PROFILE_ID) as an orchestrated host's participant identity — broadcast
 * content, displacement (one live host connection per match), addressing (signals to the
 * constant reach the host connection), and the vacancy hook. Requires no database.
 */
public class MemoryMatchStateHostConstantTest {

    private static final String MATCH_ID = "host-constant-test-match";
    private static final String HOST = HostOrchestrationStrategy.HOST_PROFILE_ID;
    private static final String ALICE = "111111111111111111111111";
    private static final String BOB = "222222222222222222222222";

    private MemoryMatchState state;

    private final Map<String, List<ProtocolMessage>> inboxes = new ConcurrentHashMap<>();

    private VacancyCountingStrategy strategy = new VacancyCountingStrategy();

    static class VacancyCountingStrategy extends PeerToPeerHostOrchestrationStrategy {

        final AtomicInteger vacancyCalls = new AtomicInteger();

        @Override
        public void onHostVacancy(final String matchId) {
            vacancyCalls.incrementAndGet();
        }

    }

    private record Connection(List<ProtocolMessage> inbox, List<Throwable> errors, Subscription subscription) {}

    @BeforeMethod
    public void setUp() {
        strategy = new VacancyCountingStrategy();
        inboxes.clear();
        state = new MemoryMatchState(new MemoryMatchState.Parameters(
                MATCH_ID,
                256,
                strategy,
                match -> {},
                match -> {}
        ));
    }

    private Connection connect(final String profileId) {
        final var inbox = new CopyOnWriteArrayList<ProtocolMessage>();
        final var errors = new CopyOnWriteArrayList<Throwable>();
        inboxes.put(profileId, inbox);
        final var subscription = state.connect(profileId, inbox::add, errors::add);
        return new Connection(inbox, errors, subscription);
    }

    private Optional<ProtocolMessage> latest(final List<ProtocolMessage> inbox, final ProtocolMessageType type) {
        return inbox.stream().filter(m -> m.getType() == type).reduce((a, b) -> b);
    }

    @Test
    public void orchestratedHostBroadcastCarriesTheConstant() {
        connect(HOST);
        final var hostSignal = latest(inboxes.get(HOST), ProtocolMessageType.HOST)
                .map(s -> (HostBroadcastSignal) s).orElseThrow();
        assertEquals(hostSignal.getProfileId(), HOST,
                "An orchestrated host's HOST broadcast must carry the well-known constant.");
    }

    @Test
    public void peerHostBroadcastCarriesTheProfileId() {
        connect(ALICE);
        final var hostSignal = latest(inboxes.get(ALICE), ProtocolMessageType.HOST)
                .map(s -> (HostBroadcastSignal) s).orElseThrow();
        assertEquals(hostSignal.getProfileId(), ALICE,
                "A peer host's HOST broadcast keeps the bare profile id (unchanged wire behavior).");
    }

    @Test
    public void newHostConnectionDisplacesThePriorHostConnection() {
        final var first = connect(HOST);
        connect(HOST);

        // The displaced connection is told via its typed error (one live host connection).
        assertTrue(first.errors().stream().anyMatch(e -> e instanceof DuplicateConnectionException),
                "The prior host connection must receive DuplicateConnectionException when displaced.");

        // The surviving connection holds the host role.
        final var hostSignal = latest(inboxes.get(HOST), ProtocolMessageType.HOST)
                .map(s -> (HostBroadcastSignal) s).orElseThrow();
        assertEquals(hostSignal.getProfileId(), HOST);
    }

    @Test
    public void signalsAddressedToTheConstantReachTheHostConnection() {
        connect(HOST);
        connect(ALICE);

        final var direct = new StringRelayDirectSignal();
        direct.setProfileId(ALICE);
        direct.setRecipientProfileId(HOST);
        direct.setLifecycle(SignalLifecycle.ONCE);
        state.send(direct);

        final var received = latest(inboxes.get(HOST), ProtocolMessageType.STRING_RELAY);
        assertNotNull(received.orElse(null),
                "A signal addressed to the well-known constant must be delivered to the host connection.");
    }

    @Test
    public void vacancyHookFiresWhenTheOrchestratedHostConnectionDrops() {
        connect(HOST);
        connect(ALICE);

        inboxes.get(HOST).clear();
        // Unsubscribe the host connection (its subscription is the current one).
        // A fresh connect displaced nothing; grab the live subscription by reconnecting.
        final var hostConnection = connect(HOST);
        hostConnection.subscription().unsubscribe();

        assertEquals(strategy.vacancyCalls.get(), 1,
                "Dropping the orchestrated host connection must fire onHostVacancy exactly once.");

        // Peer-to-peer promotion still ran: ALICE (connected before the drop) is promoted.
        final var hostSignal = latest(inboxes.get(ALICE), ProtocolMessageType.HOST)
                .map(s -> (HostBroadcastSignal) s).orElseThrow();
        assertEquals(hostSignal.getProfileId(), ALICE);
    }

    @Test
    public void peerHostVacancyDoesNotFireTheHook() {
        connect(ALICE);
        connect(BOB);

        // Disconnect ALICE's subscription: reconnect to obtain it, then unsubscribe.
        final var aliceConnection = connect(ALICE);
        aliceConnection.subscription().unsubscribe();

        assertEquals(strategy.vacancyCalls.get(), 0,
                "Peer-host vacancies are ordinary reassignments — the hook must not fire.");
    }

}
