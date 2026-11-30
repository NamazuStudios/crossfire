package dev.getelements.elements.crossfire;

import dev.getelements.elements.crossfire.api.model.ProtocolMessage;
import dev.getelements.elements.crossfire.api.model.ProtocolMessageType;
import dev.getelements.elements.crossfire.api.model.signal.BroadcastSignal;
import dev.getelements.elements.crossfire.service.MemoryMatchState;
import dev.getelements.elements.crossfire.service.PeerToPeerHostOrchestrationStrategy;
import dev.getelements.elements.sdk.Subscription;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

/**
 * Pure unit tests for the leave/disconnect signal emissions in
 * {@link MemoryMatchState}. PROTOCOL.md specifies SIGNAL_LEAVE and DISCONNECT,
 * but the server never emitted them — peers' rosters could never shrink. These
 * tests pin the new behavior; they require no database (the match state is
 * in-memory) and so run without the Docker-backed TestServer harness.
 */
public class MemoryMatchStateSignalsTest {

    private static final String MATCH_ID = "test-match-id";

    private MemoryMatchState state;

    private final List<MemoryMatchState> allLeft = new ArrayList<>();

    private final List<MemoryMatchState> allDisconnected = new ArrayList<>();

    private final Map<String, List<ProtocolMessage>> inboxes = new ConcurrentHashMap<>();

    private final Map<String, Subscription> subscriptions = new ConcurrentHashMap<>();

    @BeforeMethod
    public void setUp() {
        allLeft.clear();
        allDisconnected.clear();
        inboxes.clear();
        subscriptions.clear();
        state = new MemoryMatchState(new MemoryMatchState.Parameters(
                MATCH_ID,
                256,
                new PeerToPeerHostOrchestrationStrategy(),
                match -> allLeft.add(match),
                match -> allDisconnected.add(match)
        ));
    }

    private List<ProtocolMessage> connect(final String profileId) {
        final var inbox = new CopyOnWriteArrayList<ProtocolMessage>();
        inboxes.put(profileId, inbox);
        subscriptions.put(profileId, state.connect(
                profileId,
                inbox::add,
                error -> {}
        ));
        return inbox;
    }

    private List<ProtocolMessageType> types(final List<ProtocolMessage> inbox) {
        return inbox.stream().map(m -> ((BroadcastSignal) m).getType()).toList();
    }

    @Test
    public void testLeaveEmitsSignalLeaveToRemainingParticipants() {

        final var a = connect("a");
        final var b = connect("b");

        // Drain the connect/backlog traffic.
        a.clear();
        b.clear();

        assertTrue(state.leave("b"));

        // The remaining participant learns of the leave...
        assertEquals(types(a), List.of(ProtocolMessageType.SIGNAL_LEAVE));
        assertEquals(((BroadcastSignal) a.get(0)).getProfileId(), "b");

        // ...and the leaver does not receive their own leave (their state was
        // removed before publishing).
        assertEquals(types(b), List.of());

        // One participant remains — the match is not over.
        assertEquals(allLeft.size(), 0);
        assertEquals(allDisconnected.size(), 0);

    }

    @Test
    public void testLeaveOfNeverConnectedParticipantStillEmitsSignalLeave() {

        final var a = connect("a");
        a.clear();

        // join() without a connect() — the handshake-joined window.
        assertTrue(state.join("b"));
        assertTrue(state.leave("b"));

        // a saw the join (published at SessionState construction) and the leave.
        assertEquals(types(a), List.of(ProtocolMessageType.SIGNAL_JOIN, ProtocolMessageType.SIGNAL_LEAVE));

    }

    @Test
    public void testCleanDisconnectEmitsDisconnectSignalToRemainingParticipants() {

        final var a = connect("a");
        final var b = connect("b");

        a.clear();
        b.clear();

        subscriptions.get("b").unsubscribe();

        // The remaining participant learns of the disconnect...
        assertEquals(types(a), List.of(ProtocolMessageType.DISCONNECT));
        assertEquals(((BroadcastSignal) a.get(0)).getProfileId(), "b");

        // ...the match is not ended — a is still connected (may reconnect).
        assertEquals(allDisconnected.size(), 0);
        assertEquals(allLeft.size(), 0);

    }

    @Test
    public void testLastCleanDisconnectEndsMatchWithoutSignals() {

        final var a = connect("a");
        a.clear();

        subscriptions.get("a").unsubscribe();

        // Nobody remains — the match ends. No signals asserted: there is no
        // subscriber left to receive them.
        assertEquals(allDisconnected.size(), 1);
        assertEquals(allLeft.size(), 0);

    }

    @Test
    public void testStaleUnsubscribeAfterDuplicateConnectIsIgnored() {

        final var a = connect("a");
        final var b = connect("b");

        a.clear();
        b.clear();

        // Duplicate connect for the same profile: the old subscription is
        // replaced by a newer one for the same profileId.
        final var replacedSubscription = subscriptions.get("b");
        connect("b");
        a.clear();
        b.clear();

        // The REPLACED connection closes late — its unsubscribe must not emit a
        // disconnect signal (b is still connected through the newer
        // subscription), clear the newer outbox, or end the match.
        replacedSubscription.unsubscribe();

        assertEquals(types(a), List.of());
        assertEquals(allDisconnected.size(), 0);
        assertEquals(allLeft.size(), 0);

    }

    @Test
    public void testLeaveOfLastParticipantEndsMatch() {

        final var a = connect("a");
        final var b = connect("b");

        a.clear();
        b.clear();

        assertTrue(state.leave("b"));
        assertTrue(state.leave("a"));

        // All participants left — the match ends.
        assertEquals(allLeft.size(), 1);
        assertEquals(allDisconnected.size(), 0);

    }

    @Test
    public void testSignalLeaveIsServerOnlyAndOnce() throws Exception {
        final var leave = new dev.getelements.elements.crossfire.api.model.signal.LeaveBroadcastSignal();
        leave.setProfileId("a");
        assertTrue(leave.isServerOnly());
        assertNotNull(leave.getLifecycle());
        // Live-only: the leaver's outboxes are removed with their state, so there
        // is nothing to replay a MATCH-lifecycle leave signal from.
        assertEquals(leave.getLifecycle(), dev.getelements.elements.crossfire.api.model.signal.SignalLifecycle.ONCE);
        assertEquals(leave.getType(), ProtocolMessageType.SIGNAL_LEAVE);
    }

}
