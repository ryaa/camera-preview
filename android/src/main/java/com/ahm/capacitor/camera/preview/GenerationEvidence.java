package com.ahm.capacitor.camera.preview;

import com.ahm.capacitor.camera.preview.PreviewOperationRouter.Operation;
import java.util.ArrayDeque;

/**
 * Framework-free owner of the question "which preview is the current one, and whose call does its
 * first frame settle?".
 *
 * <p>Terms. A <em>binding generation</em> is one bind initiated by the plugin - for {@code start()},
 * {@code flip()}, a resume, a change of the preview rectangle or of the display rotation, the
 * fallback to the reduced use-case set, a larger still stream, or another source for samples -
 * together with the use-case instances created for it. A
 * <em>surface slot</em> is one surface request of a generation and the one view created to serve
 * it. Every slot has its own preview-session id in the {@link PreviewSessionCoordinator}, so an
 * event of an earlier slot can be told apart from an event of the current one.
 *
 * <p>What this class guarantees:
 *
 * <ul>
 *   <li>Readiness is announced once, and only for evidence that carries the token of the current
 *       slot. A replayed or delayed signal of an earlier slot or generation changes nothing.
 *   <li>A pending {@code start()} or {@code flip()} belongs to the operation, not to the session
 *       that was current when it was accepted. When the plugin itself replaces that session, the
 *       operation moves to the replacement ({@link PreviewOperationRouter#transfer(long, long)})
 *       in the same step that begins it, before any callback of the replacement can run.
 *   <li>The operation's deadline ({@link OperationDeadline}) is armed once at admission and is not
 *       touched by a transfer. When it expires, the session the operation is registered to
 *       <em>now</em> is the one that fails.
 *   <li>When nobody waits for a replacement, a recovery wait of the same length is armed instead;
 *       its expiry marks the session failed without settling anything.
 *   <li>More than {@link #MAX_SURFACE_REREQUESTS} further surface requests within
 *       {@link #REREQUEST_WINDOW_MS} fail the session, so a camera that keeps asking cannot make
 *       the plugin spin.
 *   <li>Pause, stop and destruction cancel a pending operation; they never transfer it.
 * </ul>
 *
 * <p>The class performs no Android or camera work. Each method returns what the caller has to do;
 * the caller runs every method on the main thread. Methods are synchronized so the state can also
 * be read from a test thread.
 */
class GenerationEvidence {

    static final long PREVIEW_READY_TIMEOUT_MS = 10_000L;
    static final int MAX_SURFACE_REREQUESTS = 3;
    static final long REREQUEST_WINDOW_MS = 10_000L;

    static final String ERROR_REPEATED_SURFACE_REQUESTS = "the camera requested a new preview surface repeatedly";

    /** Why a generation begins. */
    enum Reason {
        /** {@code start()} was accepted. */
        START,
        /** {@code flip()} was accepted and the other camera is being bound. */
        FLIP,
        /** The host resumed; nobody is waiting for this generation. */
        RESUME,
        /** The preview rectangle or the display rotation changed. */
        VIEWPORT,
        /** The preferred use-case set could not be bound; the reduced set is bound instead. */
        FALLBACK,
        /**
         * A capture asked for more pixels than the bound still stream can give; a larger still
         * stream is bound and the capture waits for it.
         */
        STILL_STREAM,
        /**
         * The analysis stream never delivered a frame to a sample that waited for one; the reduced
         * set is bound, and samples are taken from the preview view.
         */
        SAMPLE_SOURCE,
        /**
         * A recording was accepted on a ready preview: the use cases it needs are bound in place of
         * the idle ones. The recording's own deadline bounds the wait for their first frame, and
         * ends it by binding the idle use cases again - a recording that cannot begin does not
         * make the preview fail - so no recovery wait is armed for this generation.
         */
        RECORDING,
        /** A recording ended, whichever way: the idle use cases are bound again. */
        RECORDING_END;

        /** @return true when the plugin replaces a session for a reason the caller did not cause */
        boolean isInternalReplacement() {
            return this == VIEWPORT || this == FALLBACK || this == STILL_STREAM || this == SAMPLE_SOURCE || this == RECORDING_END;
        }
    }

    /**
     * The implementation mode of a slot's view. There is one value on purpose: every view is
     * {@code COMPATIBLE} (a {@code TextureView}), for every reason and for every further surface
     * request, because only then is "the view reports a frame" sufficient evidence by itself.
     */
    enum ViewMode {
        COMPATIBLE
    }

    /** Identity of one surface slot. An event is acted on only when its token is the current one. */
    static final class Token {

        final long generation;
        final int slot;
        final long session;

        Token(long generation, int slot, long session) {
            this.generation = generation;
            this.slot = slot;
            this.session = session;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Token)) {
                return false;
            }
            Token that = (Token) other;
            return generation == that.generation && slot == that.slot && session == that.session;
        }

        @Override
        public int hashCode() {
            return (int) (((generation * 31) + slot) * 31 + session);
        }

        @Override
        public String toString() {
            return "(g" + generation + ", k" + slot + ", s" + session + ")";
        }
    }

    /** What beginning a generation did. */
    static final class Generation {

        final long generation;
        final long session;
        final Reason reason;
        /** The operation that followed an internal replacement, or {@link Operation#NONE}. */
        final Operation transferred;
        /** FLIP only: a start that was still waiting was consumed and must now be rejected. */
        final boolean staleStartConsumed;
        /** When the recovery wait armed for this generation expires, or 0 when none was armed. */
        final long recoveryExpiresAtMs;

        Generation(
            long generation,
            long session,
            Reason reason,
            Operation transferred,
            boolean staleStartConsumed,
            long recoveryExpiresAtMs
        ) {
            this.generation = generation;
            this.session = session;
            this.reason = reason;
            this.transferred = transferred;
            this.staleStartConsumed = staleStartConsumed;
            this.recoveryExpiresAtMs = recoveryExpiresAtMs;
        }
    }

    /** What to do with a surface request. */
    static final class SlotDecision {

        /** False: refuse the request ({@code willNotProvideSurface()}) and create nothing. */
        final boolean accepted;
        /** Identity of the slot to create; null when refused. */
        final Token token;
        /** True when an earlier slot of the same generation is replaced and must be retired. */
        final boolean replacesPreviousSlot;
        /** The operation that followed the replacement, or {@link Operation#NONE}. */
        final Operation transferred;
        final long recoveryExpiresAtMs;
        /** True when the request exceeded the limit and the session was failed instead. */
        final boolean limitExceeded;
        /** With {@link #limitExceeded}: the operation to reject, or {@link Operation#NONE}. */
        final Operation failedOperation;

        private SlotDecision(
            boolean accepted,
            Token token,
            boolean replacesPreviousSlot,
            Operation transferred,
            long recoveryExpiresAtMs,
            boolean limitExceeded,
            Operation failedOperation
        ) {
            this.accepted = accepted;
            this.token = token;
            this.replacesPreviousSlot = replacesPreviousSlot;
            this.transferred = transferred;
            this.recoveryExpiresAtMs = recoveryExpiresAtMs;
            this.limitExceeded = limitExceeded;
            this.failedOperation = failedOperation;
        }

        static SlotDecision refused() {
            return new SlotDecision(false, null, false, Operation.NONE, 0L, false, Operation.NONE);
        }
    }

    /** The outcome of an event that can settle a waiting operation. */
    enum Settlement {
        /** Stale, duplicate or not applicable: do nothing at all. */
        IGNORED,
        /** The event applied and nobody was waiting for it. */
        NONE,
        /** The event applied and settles the pending {@code start()}. */
        START,
        /** The event applied and settles the pending {@code flip()}. */
        FLIP,
        /**
         * The frame arrived after the deadline of the pending {@code start()} had passed: the call
         * is to be rejected with the timeout message, and the session has failed.
         */
        START_TIMED_OUT,
        /** The same for the pending {@code flip()}. */
        FLIP_TIMED_OUT
    }

    /** What a pause, stop or destruction leaves for the caller to reject. */
    static final class Cancellation {

        /** The operation whose start-up failed because its own session was torn down. */
        final Operation failedStartup;
        /** A flip that was still registered after that, to be rejected by the sweep. */
        final boolean sweptFlip;
        /** A start that was still registered after that, to be rejected by the sweep. */
        final boolean sweptStart;

        Cancellation(Operation failedStartup, boolean sweptFlip, boolean sweptStart) {
            this.failedStartup = failedStartup;
            this.sweptFlip = sweptFlip;
            this.sweptStart = sweptStart;
        }
    }

    private final PreviewSessionCoordinator coordinator;
    private final PreviewOperationRouter router;
    private final OperationDeadline deadline;
    private final OperationDeadline.Clock clock;
    private final ArrayDeque<Long> rerequestTimes = new ArrayDeque<>();

    private long generation = 0L;
    private Reason reason;
    private int slot = 0;
    private long recoverySession = PreviewOperationRouter.NO_SESSION;
    private long recoveryExpiresAtMs = 0L;
    private boolean shutDown = false;

    GenerationEvidence(
        PreviewSessionCoordinator coordinator,
        PreviewOperationRouter router,
        OperationDeadline deadline,
        OperationDeadline.Clock clock
    ) {
        this.coordinator = coordinator;
        this.router = router;
        this.deadline = deadline;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ operations

    /** Records that {@code start()} or {@code flip()} was accepted now; its deadline starts here. */
    synchronized OperationDeadline.Entry admit(OperationDeadline.Kind kind) {
        return deadline.admit(kind);
    }

    // ------------------------------------------------------------------ generations

    /**
     * Begins a generation: a new preview-session id, no slot yet. For an internal replacement the
     * waiting operation, if there is one, is moved to the new session here.
     */
    synchronized Generation beginGeneration(Reason why) {
        if (shutDown) {
            throw new IllegalStateException("the session was shut down");
        }
        long previous = coordinator.getSessionId();
        long next = coordinator.beginSession();
        generation++;
        reason = why;
        slot = 0;
        rerequestTimes.clear();
        disarmRecovery();

        Operation transferred = Operation.NONE;
        boolean staleStart = false;
        switch (why) {
            case START:
                router.awaitStart(next);
                break;
            case FLIP:
                // The flip gate requires a ready preview, so a start should never still be waiting
                // here. If one is, its session is gone and it must not hang.
                staleStart = router.consumeStart();
                if (staleStart) {
                    deadline.cancel(OperationDeadline.Kind.START);
                }
                router.awaitFlip(next);
                break;
            case RESUME:
                break;
            default:
                transferred = router.transfer(previous, next);
                break;
        }

        long recovery = 0L;
        if (why == Reason.RESUME || (why.isInternalReplacement() && transferred == Operation.NONE)) {
            recovery = armRecovery(next);
        }
        return new Generation(generation, next, why, transferred, staleStart, recovery);
    }

    /** @return true when the caller must bind now: the camera and the laid-out container both exist */
    synchronized boolean onCameraAvailable(long forGeneration) {
        return forGeneration == generation && !shutDown && coordinator.onCameraAttached();
    }

    /** @return true when the caller must bind now */
    synchronized boolean onContainerLaidOut(long forGeneration) {
        return forGeneration == generation && !shutDown && coordinator.onOutputAvailable();
    }

    /** To be called immediately before the bind of {@code forGeneration}. */
    synchronized void onBinding(long forGeneration) {
        if (forGeneration == generation && !shutDown) {
            coordinator.onPreviewStarting();
        }
    }

    /** To be called when the bind returned without throwing. Not readiness: a frame is still owed. */
    synchronized void onBound(long forGeneration) {
        if (forGeneration == generation && !shutDown) {
            coordinator.onPreviewStarted();
        }
    }

    // ------------------------------------------------------------------ surface slots

    /**
     * Decides what to do with a surface request of {@code forGeneration}. The first request of a
     * generation uses the session the generation began with. Every further one replaces the slot:
     * a new session, readiness withdrawn, a waiting operation moved to it.
     */
    synchronized SlotDecision onSurfaceRequested(long forGeneration) {
        if (shutDown || forGeneration != generation) {
            return SlotDecision.refused();
        }
        if (coordinator.getState() == PreviewSessionCoordinator.State.FAILED) {
            return SlotDecision.refused();
        }

        if (slot == 0) {
            slot = 1;
            return new SlotDecision(true, currentToken(), false, Operation.NONE, recoveryExpiresAtMs, false, Operation.NONE);
        }

        long now = clock.nowMs();
        while (!rerequestTimes.isEmpty() && now - rerequestTimes.peekFirst() >= REREQUEST_WINDOW_MS) {
            rerequestTimes.removeFirst();
        }
        rerequestTimes.addLast(now);
        if (rerequestTimes.size() > MAX_SURFACE_REREQUESTS) {
            long session = coordinator.getSessionId();
            Operation failed = Operation.NONE;
            if (coordinator.onStartFailure(session)) {
                failed = settle(session);
            } else {
                coordinator.markFailed(session);
            }
            disarmRecovery();
            return new SlotDecision(false, null, false, Operation.NONE, 0L, true, failed);
        }

        long previous = coordinator.getSessionId();
        long next = coordinator.beginSession();
        // The camera and the container are unchanged; only the surface is new. Bring the new
        // session to "bound, waiting for a first frame" so that this slot's evidence can settle it.
        coordinator.onCameraAttached();
        coordinator.onOutputAvailable();
        coordinator.onPreviewStarting();
        coordinator.onPreviewStarted();

        Operation transferred = router.transfer(previous, next);
        long recovery = 0L;
        disarmRecovery();
        if (transferred == Operation.NONE) {
            recovery = armRecovery(next);
        }
        slot++;
        return new SlotDecision(true, currentToken(), true, transferred, recovery, false, Operation.NONE);
    }

    // ------------------------------------------------------------------ evidence and failures

    /**
     * The view of the slot identified by {@code token} reported that it is drawing camera frames.
     *
     * @return what the readiness settles; {@link Settlement#IGNORED} for a token that is not the
     *         current slot's, and for a second report on the same slot;
     *         {@link Settlement#START_TIMED_OUT} or {@link Settlement#FLIP_TIMED_OUT} when the
     *         waiting call's deadline had already passed
     */
    synchronized Settlement onStreaming(Token token) {
        if (!isCurrent(token)) {
            return Settlement.IGNORED;
        }
        // The deadline of a waiting call is a point in time, not a place in the queue: a frame that
        // is handled after that point does not resolve the call, even when the timer's own wake-up
        // has not run yet. The call is settled here as timed out, and the wake-up then finds nothing.
        OperationDeadline.Kind waiting = null;
        if (router.getFlipSession() == token.session) {
            waiting = OperationDeadline.Kind.FLIP;
        } else if (router.getStartSession() == token.session) {
            waiting = OperationDeadline.Kind.START;
        }
        if (waiting != null) {
            OperationDeadline.Entry entry = deadline.get(waiting);
            if (entry != null && deadline.isExpired(entry)) {
                Settlement expired = onOperationDeadline(entry);
                if (expired == Settlement.START) {
                    return Settlement.START_TIMED_OUT;
                }
                if (expired == Settlement.FLIP) {
                    return Settlement.FLIP_TIMED_OUT;
                }
                return Settlement.IGNORED;
            }
        }
        if (!coordinator.onFirstFrame(token.session)) {
            return Settlement.IGNORED;
        }
        disarmRecovery();
        return toSettlement(settle(token.session));
    }

    /**
     * A step of the start-up of {@code session} failed (the camera is missing, the bind threw).
     *
     * @return the operation to reject; {@link Settlement#IGNORED} for a session that is not the
     *         current one or whose outcome was already announced
     */
    synchronized Settlement onStartFailure(long session) {
        if (shutDown || !coordinator.onStartFailure(session)) {
            return Settlement.IGNORED;
        }
        if (recoverySession == session) {
            disarmRecovery();
        }
        return toSettlement(settle(session));
    }

    /**
     * The wake-up scheduled for {@code entry} fired.
     *
     * @return the operation to reject with the timeout message, or {@link Settlement#IGNORED} when
     *         the entry is no longer armed or has not expired yet
     */
    synchronized Settlement onOperationDeadline(OperationDeadline.Entry entry) {
        if (shutDown || !deadline.isExpired(entry)) {
            return Settlement.IGNORED;
        }
        deadline.cancel(entry.kind);
        long session = entry.kind == OperationDeadline.Kind.START ? router.getStartSession() : router.getFlipSession();
        if (session == PreviewOperationRouter.NO_SESSION) {
            return Settlement.IGNORED;
        }
        // The session the operation is registered to now is the one that fails - not the one that
        // was current when the call was accepted.
        coordinator.onTimeout(session);
        if (recoverySession == session) {
            disarmRecovery();
        }
        Operation operation = router.settle(session);
        return toSettlement(operation);
    }

    /**
     * The recovery wait armed for {@code session} ran out.
     *
     * @return true when the session was marked failed; nothing is settled either way
     */
    synchronized boolean onRecoveryExpired(long session) {
        if (shutDown || session == PreviewOperationRouter.NO_SESSION || recoverySession != session) {
            return false;
        }
        if (clock.nowMs() < recoveryExpiresAtMs) {
            return false;
        }
        disarmRecovery();
        if (coordinator.getSessionId() != session || coordinator.isReady()) {
            return false;
        }
        coordinator.markFailed(session);
        return true;
    }

    /**
     * Marks the current session unusable after it had become ready - a fatal camera error, for
     * instance. Nothing is settled: the start call was settled long ago.
     *
     * @return true when {@code forGeneration} is the current generation and was marked
     */
    synchronized boolean markFailed(long forGeneration) {
        if (shutDown || forGeneration != generation) {
            return false;
        }
        coordinator.markFailed(coordinator.getSessionId());
        disarmRecovery();
        return true;
    }

    // ------------------------------------------------------------------ lifecycle

    /**
     * The host paused. The current generation ends; a start or flip that never reached its first
     * frame is the caller's to reject, and nothing may stay pending.
     */
    synchronized Cancellation pause() {
        long session = coordinator.getSessionId();
        coordinator.onCameraDetached();

        Operation failedStartup = Operation.NONE;
        // Only a session that still owns a pending operation has a failure to report. Readiness
        // cannot decide this: a start that resolved long ago must not be reported as failed.
        if (router.hasPendingOperationForSession(session) && coordinator.onStartFailure(session)) {
            failedStartup = settle(session);
        }
        Cancellation cancellation = sweep(failedStartup);
        invalidateGeneration();
        return cancellation;
    }

    /** {@code stop()} or destruction: everything ends, and no further generation may begin. */
    synchronized Cancellation shutDown() {
        Cancellation cancellation = sweep(Operation.NONE);
        coordinator.onCameraDetached();
        invalidateGeneration();
        shutDown = true;
        return cancellation;
    }

    private Cancellation sweep(Operation failedStartup) {
        boolean flip = router.consumeFlip();
        boolean start = router.consumeStart();
        deadline.cancelAll();
        disarmRecovery();
        return new Cancellation(failedStartup, flip, start);
    }

    private void invalidateGeneration() {
        // Every callback created for the generation that just ended carries its number and is
        // dropped from now on.
        generation++;
        slot = 0;
        rerequestTimes.clear();
    }

    // ------------------------------------------------------------------ queries

    synchronized boolean isReady() {
        return !shutDown && coordinator.isReady();
    }

    /**
     * @return true when the current session failed and stays failed until the host resumes or the
     *         preview is stopped and started again; no internal replacement may revive it
     */
    synchronized boolean isFailed() {
        return !shutDown && coordinator.getState() == PreviewSessionCoordinator.State.FAILED;
    }

    synchronized long currentGeneration() {
        return generation;
    }

    synchronized boolean isCurrentGeneration(long candidate) {
        return !shutDown && candidate == generation;
    }

    synchronized long currentSession() {
        return coordinator.getSessionId();
    }

    synchronized int currentSlot() {
        return slot;
    }

    /** @return the token of the current slot, or null before the first surface request */
    synchronized Token currentToken() {
        if (slot == 0) {
            return null;
        }
        return new Token(generation, slot, coordinator.getSessionId());
    }

    synchronized boolean isCurrent(Token token) {
        return (
            !shutDown &&
            token != null &&
            slot != 0 &&
            token.generation == generation &&
            token.slot == slot &&
            token.session == coordinator.getSessionId()
        );
    }

    synchronized boolean isShutDown() {
        return shutDown;
    }

    synchronized long recoveryExpiresAtMs() {
        return recoveryExpiresAtMs;
    }

    synchronized long recoverySession() {
        return recoverySession;
    }

    /** The mode of the view created for slot {@code slotIndex} of a generation begun for {@code why}. */
    static ViewMode viewModeFor(Reason why, int slotIndex) {
        return ViewMode.COMPATIBLE;
    }

    // ------------------------------------------------------------------ internals

    private Operation settle(long session) {
        Operation operation = router.settle(session);
        if (operation == Operation.START) {
            deadline.cancel(OperationDeadline.Kind.START);
        } else if (operation == Operation.FLIP) {
            deadline.cancel(OperationDeadline.Kind.FLIP);
        }
        return operation;
    }

    private static Settlement toSettlement(Operation operation) {
        switch (operation) {
            case START:
                return Settlement.START;
            case FLIP:
                return Settlement.FLIP;
            default:
                return Settlement.NONE;
        }
    }

    private long armRecovery(long session) {
        recoverySession = session;
        recoveryExpiresAtMs = clock.nowMs() + PREVIEW_READY_TIMEOUT_MS;
        return recoveryExpiresAtMs;
    }

    private void disarmRecovery() {
        recoverySession = PreviewOperationRouter.NO_SESSION;
        recoveryExpiresAtMs = 0L;
    }

    @Override
    public synchronized String toString() {
        return (
            "GenerationEvidence{g" +
            generation +
            ", k" +
            slot +
            ", reason=" +
            reason +
            ", " +
            coordinator +
            ", " +
            router +
            ", " +
            deadline +
            ", recovery=" +
            (recoverySession == PreviewOperationRouter.NO_SESSION ? "none" : "s" + recoverySession + "@" + recoveryExpiresAtMs) +
            "}"
        );
    }
}
