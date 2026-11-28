package dev.getelements.elements.crossfire.service;

import dev.getelements.elements.crossfire.api.model.ProtocolMessage;
import dev.getelements.elements.crossfire.api.model.error.DuplicateConnectionException;
import dev.getelements.elements.crossfire.api.model.error.MessageBufferOverrunException;
import dev.getelements.elements.crossfire.api.model.error.UnexpectedMessageException;
import dev.getelements.elements.crossfire.api.model.signal.*;
import dev.getelements.elements.sdk.ElementRegistry;
import dev.getelements.elements.sdk.Subscription;
import dev.getelements.elements.sdk.util.Monitor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static java.util.Objects.requireNonNull;

public class MemoryMatchState {

    private static final Logger logger = LoggerFactory.getLogger(MemoryMatchState.class);

    private MemoryMatchBacklog.SessionState host;

    private final MemoryMatchBacklog memoryMatchBacklog;

    private final Parameters parameters;

    public MemoryMatchState(final Parameters parameters) {
        this.parameters = parameters;
        this.memoryMatchBacklog = new MemoryMatchBacklog();
    }

    public void send(final DirectSignal signal) {
        switch (signal.getLifecycle()) {
            case ONCE -> memoryMatchBacklog.publish(signal);
            case SESSION, MATCH -> memoryMatchBacklog.publishAndPersist(signal);
            default -> throw new IllegalArgumentException("Unexpected value: " + signal.getLifecycle());
        }
    }

    public void send(final BroadcastSignal signal) {
        switch (signal.getLifecycle()) {
            case ONCE -> memoryMatchBacklog.publish(signal);
            case SESSION, MATCH -> memoryMatchBacklog.publishAndPersist(signal);
            default -> throw new IllegalArgumentException("Unexpected value: " + signal.getLifecycle());
        }
    }

    public Parameters getParameters() {
        return parameters;
    }

    public void error(final Throwable th) {
        memoryMatchBacklog.error(th);
    }

    public boolean join(final String profileId) {
        return memoryMatchBacklog.join(profileId);
    }

    public boolean leave(final String profileId) {
        return memoryMatchBacklog.leave(profileId);
    }

    public Subscription connect(
            final String profileId,
            final Consumer<ProtocolMessage> onMessage,
            final Consumer<Throwable> onError) {
        return memoryMatchBacklog.connect(
                profileId,
                onMessage,
                onError
        );
    }

    private class MemoryMatchBacklog {

        private final Lock read;

        private final Lock write;

        private final Map<String, SessionState> sessionStates = new TreeMap<>();

        private final BoundedList.Builder<Signal> backlogListBuilder = new BoundedList.Builder<>();

        public MemoryMatchBacklog() {
            final var lock = new ReentrantReadWriteLock();
            this.read = lock.readLock();
            this.write = lock.writeLock();
            backlogListBuilder
                    .maxSize(parameters.matchBacklogSize())
                    .sizeSupplier(this::size)
                    .exceptionSupplier(MessageBufferOverrunException::new);
        }

        private int size() {
            return sessionStates
                    .values()
                    .stream()
                    .mapToInt(SessionState::size)
                    .sum();
        }

        public void publish(final DirectSignal signal) {
            try (var mon = Monitor.enter(read)) {

                final var recipientState = sessionStates.get(signal.getRecipientProfileId());

                if (recipientState == null) {
                    logger.warn("Dropping ONCE direct signal: recipient {} has not joined match.",
                            signal.getRecipientProfileId());
                } else if (recipientState.getSubscriptionRecord() == null) {
                    logger.warn("Dropping ONCE direct signal: recipient {} joined but is not currently "
                            + "connected (no active subscription). Sender {}, match {}.",
                            signal.getRecipientProfileId(), signal.getProfileId(), parameters.matchId());
                } else {
                    recipientState.getSubscriptionRecord().onMessage(signal);
                }

            }
        }

        public void publish(final BroadcastSignal signal) {
            try (var mon = Monitor.enter(read)) {
                doPublish(signal);
            }
        }

        private void doPublish(final BroadcastSignal signal) {
            sessionStates
                    .values()
                    .stream()
                    .filter(s -> signal.isFor(s.getProfileId()))
                    .map(SessionState::getSubscriptionRecord)
                    .filter(Objects::nonNull)
                    .forEach(subscription -> subscription.onMessage(signal));
        }

        public void publishAndPersist(final DirectSignal signal) {
            try (var mon = Monitor.enter(write)) {

                final var backlog = sessionStates.computeIfAbsent(signal.getProfileId(), SessionState::new);
                backlog.append(signal);

                final var recipientState = sessionStates.get(signal.getRecipientProfileId());

                if (recipientState == null) {
                    // Persisted in the sender's outbox; the recipient will receive it on connect.
                    logger.debug("Recipient {} not joined for SIGNAL/MATCH direct signal; deferred to connect.",
                            signal.getRecipientProfileId());
                } else {
                    Optional.ofNullable(recipientState.getSubscriptionRecord())
                            .ifPresent(subscriptionRecord -> subscriptionRecord.onMessage(signal));
                }

            }
        }

        public void publishAndPersist(final BroadcastSignal signal) {
            try (var mon = Monitor.enter(write)) {
                final var backlog = sessionStates.computeIfAbsent(signal.getProfileId(), SessionState::new);
                backlog.append(signal);
                doPublish(signal);
            }
        }

        public void error(final Throwable th) {
            try (var mon = Monitor.enter(read)) {
                sessionStates
                        .values()
                        .stream()
                        .map(SessionState::getSubscriptionRecord)
                        .filter(Objects::nonNull)
                        .forEach(subscription -> subscription.onError(th));
            }
        }

        public boolean join(final String profileId) {

            requireNonNull(profileId, "profileId cannot be null");

            try (final var mon = Monitor.enter(write)) {

                var state = sessionStates.get(profileId);

                if (state == null) {
                    state = new SessionState(profileId);
                    sessionStates.put(profileId, state);
                    return true;
                } else {
                    return false;
                }

            }

        }

        public Subscription connect(
                final String profileId,
                final Consumer<ProtocolMessage> onMessage,
                final Consumer<Throwable> onError) {

            requireNonNull(onError, "onError cannot be null");
            requireNonNull(onMessage, "onMessage cannot be null");
            requireNonNull(profileId, "profileId cannot be null");

            try (var mon = Monitor.enter(write)) {

                final var state = sessionStates.computeIfAbsent(profileId, SessionState::new);

                // We have to call this first here because it may clear out the existing session's backlog which would
                // immediately eliminate the connection message from the backlog. Since this is happening in the
                // exclusive lock, other clients trying to connect will be blocked until this is done so they will
                // either receive the old connection's backlog or the new connection's backlog but not a mix of both.

                state.disconnectExistingIfNecessary();

                final var connect = new ConnectBroadcastSignal();
                connect.setProfileId(profileId);
                state.append(connect);
                doPublish(connect);

                // This happens next in case the new subscription is the host. This ensures that the host signal will
                // be put into the queue as well when the call to "host" is made below.

                if (host == null) {
                    state.host();
                    host = state;
                }

                // Process the full backlog for this profile which includes the connection message we just added above
                // as well as the join message that was added when the profile first joined the match in this type's
                // constructor.

                final var backlog = sessionStates
                        .values()
                        .stream()
                        .flatMap(SessionState::stream)
                        .filter(s -> s.isFor(profileId))
                        .toList();

                backlog.forEach(onMessage);

                return state.subscribe(onMessage, onError);

            }

        }

        public boolean leave(final String profileId) {

            requireNonNull(profileId, "profileId cannot be null");

            try (var mon = Monitor.enter(write)) {
                if (sessionStates.remove(profileId) != null) {

                    // The remaining participants have no other way to learn that this
                    // participant left — without this signal their rosters never shrink
                    // (SIGNAL_LEAVE is specified by PROTOCOL.md but was never emitted).
                    // The leaver's own SessionState is already removed from the map, so
                    // doPublish cannot deliver the signal back to them.
                    if (!sessionStates.isEmpty()) {
                        final var leave = new LeaveBroadcastSignal();
                        leave.setProfileId(profileId);
                        doPublish(leave);
                    }

                    if (sessionStates.isEmpty()) {
                        getParameters().onAllParticipantsLeft().accept(MemoryMatchState.this);
                    }

                    return true;

                } else {
                    return false;
                }
            }

        }

        /**
         * Tracks all outgoing messages for a given profileId as well as the single active subscription. Depending on
         * the message's lifecycle, messages are stored in different outboxes. The outboxes are bounded lists that
         * ensure a single Match cannot consume memory indefinitely.
         **/
        private class SessionState {

            private final String profileId;

            private final List<Signal> match = backlogListBuilder.build();

            private final List<Signal> session = backlogListBuilder.build();

            private final AtomicReference<SubscriptionRecord> subscription = new AtomicReference<>();

            private SessionState(final String profileId) {
                this.profileId = requireNonNull(profileId, "profileId cannot be null");

                final var join = new JoinBroadcastSignal();
                join.setProfileId(profileId);
                append(join);
                doPublish(join);

            }

            public String getProfileId() {
                return profileId;
            }

            public int size() {
                return match.size() + session.size();
            }

            public Stream<Signal> stream() {
                return Stream.concat(match.stream(), session.stream());
            }

            public void append(final DirectSignal signal) {

                if (!profileId.equals(signal.getProfileId())) {
                    throw new UnexpectedMessageException("Outbound Direct Message Mismatch "
                            + profileId
                            + "(this queue) != "
                            + signal.getProfileId()
                            + "(signal sender)."
                    );
                } else if (profileId.equals(signal.getRecipientProfileId())) {
                    throw new UnexpectedMessageException("Cannot mirror messages. "
                            + signal.getRecipientProfileId() + " "
                            + "is attempting to send a signal to themselves."
                    );
                }

                switch(signal.getLifecycle()) {
                    case MATCH -> match.add(signal);
                    case SESSION -> session.add(signal);
                    default -> throw new IllegalArgumentException("Unexpected value: " + signal.getLifecycle());
                }

            }

            public void append(final BroadcastSignal signal) {

                if (!profileId.equals(signal.getProfileId())) {
                    throw new UnexpectedMessageException("Outbound Direct Message Mismatch "
                            + profileId + " (this queue) != "
                            + signal.getProfileId() + " (signal sender)."
                    );
                }

                switch(signal.getLifecycle()) {
                    case MATCH -> match.add(signal);
                    case SESSION -> session.add(signal);
                    default -> throw new IllegalArgumentException("Unexpected lifecycle value: " + signal.getLifecycle());
                }

            }

            public void host() {

                // Generates and buffers the signal in the appropriate outbox
                final var signal = new HostBroadcastSignal();
                signal.setProfileId(profileId);
                append(signal);

                // Informs the whole match that there is indeed a new host.
                doPublish(signal);

            }

            public SubscriptionRecord getSubscriptionRecord() {
                return subscription.get();
            }

            public Subscription subscribe(
                    final Consumer<ProtocolMessage> onMessage,
                    final Consumer<Throwable> onError) {

                requireNonNull(onError, "onError cannot be null");
                requireNonNull(onMessage, "onMessage cannot be null");

                final var updated = subscription.updateAndGet(existing -> {
                    if (existing == null) {

                        // The unsubscribe path is guarded by record identity (the
                        // compareAndSet in disconnectCleanly), so a late unsubscribe from
                        // a REPLACED connection (duplicate connect) cannot tear down the
                        // newer subscription's outbox or end the match.
                        final var reference = new AtomicReference<SubscriptionRecord>();
                        final var record = new SubscriptionRecord(
                                onMessage,
                                onError,
                                () -> disconnectCleanly(reference.get()));
                        reference.set(record);
                        return record;

                    } else {
                        throw new IllegalStateException("Subscription already exists. Did you forget to disconnect the old subscription first?");
                    }
                });

                return updated.subscription();

            }

            /**
             * Cleanly disconnects the given subscription and clears it from this session state. Clean disconnects
             * do not drive any sort of error of the existing subscription because we assume that the client is
             * explicitly disconnecting.
             *
             * Guarded by record identity: only the subscription which is still current may disconnect. A late
             * unsubscribe from a replaced connection (a duplicate connect for the same profile) must not clear
             * the newer subscription's outbox, emit disconnect signals, or tear down the match.
             */
            private void disconnectCleanly(final SubscriptionRecord expected) {

                // This is protected by the outer write lock because we essentially call it directly from the
                // calling code in MemoryMatchBacklog.connect() method as the subscription's onUnsubscribe handler.

                try (var mon = Monitor.enter(write)) {

                    if (!subscription.compareAndSet(expected, null)) {
                        logger.debug("Stale unsubscribe for profileId {} (replaced by a newer connection); ignoring.", profileId);
                        return;
                    }

                    session.clear();

                    // Peers have no other way to learn that this participant dropped —
                    // without this signal their rosters never shrink (DISCONNECT is
                    // specified by PROTOCOL.md but was never emitted). The disconnecting
                    // session's own subscription reference was cleared above, so
                    // doPublish cannot deliver the signal back to it. Skipped when no
                    // other live connection remains — the match is about to end and
                    // there is nobody left to tell.
                    final var hasConnections = sessionStates.values()
                            .stream()
                            .anyMatch(s -> s.subscription.get() != null);

                    if (hasConnections) {

                        final var disconnect = new DisconnectBroadcastSignal();
                        disconnect.setProfileId(profileId);
                        doPublish(disconnect);

                        reassignHostIfNecessary();

                    } else {
                        parameters.onAllParticipantsDisconnected()
                                .accept(MemoryMatchState.this);
                    }

                }

            }

            /**
             * Forcibly disconnects the existing subscription if one exists. This is used in scenarios where a new
             * connection for the same profileId is being established and we want to ensure that only one active
             * subscription exists at a time. This method drives an error to the existing subscription's onError
             * handler resets it for a new subscription to be established.
             */
            private void disconnectExistingIfNecessary() {

                final var existing = subscription.getAndSet(null);

                if (existing != null)
                    existing.onError(new DuplicateConnectionException());

            }

            /**
             * Re-assigns the host if the current host is this session state. This is called whenever a session state
             * is removed or its subscription is disconnected.
             */
            private void reassignHostIfNecessary() {

                // TODO: Host re-assignment needs to happen externally to this class so that we can implement features
                // TODO: like authoritative orchestration in the future.

                if (host == this) {

                    host = MemoryMatchBacklog.this.sessionStates
                            .values()
                            .stream()
                            .filter(s -> s != this && s.subscription.get() != null)
                            .findFirst()
                            .orElse(null);

                    if (host != null)
                        host.host();

                }

            }

        }

    }

    public record Parameters(
            String matchId,
            int matchBacklogSize,
            ElementRegistry registry,
            Consumer<MemoryMatchState> onAllParticipantsLeft,
            Consumer<MemoryMatchState> onAllParticipantsDisconnected) {}

}
