package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.ahm.capacitor.camera.preview.GenerationEvidence.Cancellation;
import com.ahm.capacitor.camera.preview.GenerationEvidence.Generation;
import com.ahm.capacitor.camera.preview.GenerationEvidence.Reason;
import com.ahm.capacitor.camera.preview.GenerationEvidence.Settlement;
import com.ahm.capacitor.camera.preview.GenerationEvidence.SlotDecision;
import com.ahm.capacitor.camera.preview.GenerationEvidence.Token;
import com.ahm.capacitor.camera.preview.PreviewOperationRouter.Operation;
import org.junit.Before;
import org.junit.Test;

/**
 * Readiness owned by the current binding generation, and operation ownership across replacement
 * (design revision 3, D.2 and D.6). The real coordinator, router and deadline are used; only the
 * clock is a fake. Test ids: GEN-U01, U02, U04 to U11, and the binding half of BND-U01 / BND-U02.
 */
public class GenerationEvidenceTest {

    private static final String TIMEOUT_MESSAGE = "camera preview did not deliver a first frame within 10000ms";

    private static final class FakeClock implements OperationDeadline.Clock {

        long now = 1_000_000L;

        @Override
        public long nowMs() {
            return now;
        }

        void advance(long ms) {
            now += ms;
        }
    }

    private FakeClock clock;
    private PreviewSessionCoordinator coordinator;
    private PreviewOperationRouter router;
    private OperationDeadline deadline;
    private GenerationEvidence evidence;

    @Before
    public void setUp() {
        clock = new FakeClock();
        coordinator = new PreviewSessionCoordinator();
        router = new PreviewOperationRouter();
        deadline = new OperationDeadline(clock, GenerationEvidence.PREVIEW_READY_TIMEOUT_MS);
        evidence = new GenerationEvidence(coordinator, router, deadline, clock);
    }

    /** Begins a generation and takes it to "bound, waiting for a first frame". */
    private Generation bind(Reason reason) {
        Generation generation = evidence.beginGeneration(reason);
        evidence.onCameraAvailable(generation.generation);
        evidence.onContainerLaidOut(generation.generation);
        evidence.onBinding(generation.generation);
        evidence.onBound(generation.generation);
        return generation;
    }

    private Token firstSlot(Generation generation) {
        SlotDecision decision = evidence.onSurfaceRequested(generation.generation);
        assertTrue(decision.accepted);
        assertFalse(decision.replacesPreviousSlot);
        return decision.token;
    }

    /** start() accepted, bound, first slot created, not streaming yet. */
    private Token pendingStart() {
        evidence.admit(OperationDeadline.Kind.START);
        return firstSlot(bind(Reason.START));
    }

    /** A ready session with nothing pending. */
    private Token readySession() {
        Token token = pendingStart();
        assertEquals(Settlement.START, evidence.onStreaming(token));
        return token;
    }

    /** flip() accepted on a ready session, bound, first slot created, not streaming yet. */
    private Token pendingFlip() {
        readySession();
        evidence.admit(OperationDeadline.Kind.FLIP);
        return firstSlot(bind(Reason.FLIP));
    }

    // ------------------------------------------------------------------ the two inputs of a bind

    @Test
    public void theBindWaitsForBothTheCameraAndTheLaidOutContainerInEitherOrder() {
        Generation generation = evidence.beginGeneration(Reason.START);
        assertFalse(evidence.onCameraAvailable(generation.generation));
        assertTrue(evidence.onContainerLaidOut(generation.generation));

        Generation next = evidence.beginGeneration(Reason.VIEWPORT);
        assertFalse(evidence.onContainerLaidOut(next.generation));
        assertTrue(evidence.onCameraAvailable(next.generation));
        assertFalse("inputs of a generation that was replaced are ignored", evidence.onCameraAvailable(generation.generation));
    }

    // ------------------------------------------------------------------ GEN-U04: readiness once

    @Test
    public void streamingOnTheCurrentSlotResolvesTheStartOnce() {
        Token token = pendingStart();
        assertFalse(evidence.isReady());

        assertEquals(Settlement.START, evidence.onStreaming(token));

        assertTrue(evidence.isReady());
        assertFalse(deadline.isArmed(OperationDeadline.Kind.START));
        assertEquals("a second report on the same slot announces nothing", Settlement.IGNORED, evidence.onStreaming(token));
        assertTrue(evidence.isReady());
    }

    @Test
    public void bindingAloneIsNotReadiness() {
        evidence.admit(OperationDeadline.Kind.START);
        Generation generation = bind(Reason.START);

        assertFalse("bound, no surface request yet", evidence.isReady());
        firstSlot(generation);
        assertFalse("a view exists, no frame yet", evidence.isReady());
        assertTrue(router.isStartPending());
    }

    @Test
    public void readinessWithNobodyWaitingSettlesNothing() {
        readySession();
        evidence.pause();

        Token resumed = firstSlot(bind(Reason.RESUME));

        assertEquals(Settlement.NONE, evidence.onStreaming(resumed));
        assertTrue(evidence.isReady());
    }

    // ------------------------------------------------------------------ GEN-U05: mode rule

    @Test
    public void everySlotOfEveryGenerationIsCompatible() {
        for (Reason reason : Reason.values()) {
            for (int slot = 1; slot <= 4; slot++) {
                assertEquals(reason + " k" + slot, GenerationEvidence.ViewMode.COMPATIBLE, GenerationEvidence.viewModeFor(reason, slot));
            }
        }
        assertEquals("there is exactly one mode to choose from", 1, GenerationEvidence.ViewMode.values().length);
    }

    // ------------------------------------------------------------------ GEN-U01, GEN-U02

    @Test
    public void aStreamingSignalOfASlotThatIsNotCurrentIsIgnored() {
        Token first = pendingStart();
        SlotDecision second = evidence.onSurfaceRequested(first.generation);
        assertTrue(second.accepted);
        assertTrue(second.replacesPreviousSlot);

        // The replaced view's signal arrives - a replay, or simply late.
        assertEquals(Settlement.IGNORED, evidence.onStreaming(first));

        assertFalse(evidence.isReady());
        assertTrue("the start is still waiting, on the new slot", router.isStartPending());
        assertEquals(Settlement.START, evidence.onStreaming(second.token));
    }

    @Test
    public void eventsOfThePreviousGenerationChangeNothingOnceANewSlotExists() {
        Token old = readySession();
        evidence.admit(OperationDeadline.Kind.FLIP);
        Generation flipped = bind(Reason.FLIP);
        Token current = firstSlot(flipped);
        assertFalse(evidence.isReady());

        assertEquals("late STREAMING of generation g-1", Settlement.IGNORED, evidence.onStreaming(old));
        assertEquals("late failure of generation g-1", Settlement.IGNORED, evidence.onStartFailure(old.session));
        assertFalse("a stale recovery wake-up", evidence.onRecoveryExpired(old.session));
        assertFalse("a surface request of generation g-1 is refused", evidence.onSurfaceRequested(old.generation).accepted);
        assertFalse(evidence.markFailed(old.generation));

        assertFalse(evidence.isReady());
        assertTrue(router.isFlipPending());
        assertEquals(current, evidence.currentToken());
        assertEquals(Settlement.FLIP, evidence.onStreaming(current));
    }

    @Test
    public void aTokenWithTheRightGenerationButAnOldSessionIsNotCurrent() {
        Token first = pendingStart();
        SlotDecision second = evidence.onSurfaceRequested(first.generation);

        Token forged = new Token(second.token.generation, second.token.slot, first.session);

        assertFalse(evidence.isCurrent(forged));
        assertEquals(Settlement.IGNORED, evidence.onStreaming(forged));
        assertFalse(evidence.isCurrent(null));
    }

    // ------------------------------------------------------------------ GEN-U06: k > 1 with nobody waiting

    @Test
    public void aFurtherSurfaceRequestAfterReadinessWithdrawsItAndArmsTheRecoveryWait() {
        Token ready = readySession();

        SlotDecision decision = evidence.onSurfaceRequested(ready.generation);

        assertTrue(decision.accepted);
        assertTrue(decision.replacesPreviousSlot);
        assertEquals(Operation.NONE, decision.transferred);
        assertEquals(clock.now + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS, decision.recoveryExpiresAtMs);
        assertFalse("readiness is withdrawn until the new slot streams", evidence.isReady());
        assertNotEquals(ready.session, decision.token.session);

        assertEquals("the new slot streams: ready again, nothing to settle", Settlement.NONE, evidence.onStreaming(decision.token));
        assertTrue(evidence.isReady());
        assertEquals(0L, evidence.recoveryExpiresAtMs());
    }

    @Test
    public void theRecoveryWaitMarksTheSessionFailedWithoutSettlingAnything() {
        Token ready = readySession();
        SlotDecision decision = evidence.onSurfaceRequested(ready.generation);

        clock.advance(GenerationEvidence.PREVIEW_READY_TIMEOUT_MS - 1);
        assertFalse("not yet", evidence.onRecoveryExpired(decision.token.session));
        clock.advance(1);
        assertTrue(evidence.onRecoveryExpired(decision.token.session));

        assertFalse(evidence.isReady());
        assertEquals(PreviewSessionCoordinator.State.FAILED, coordinator.getState());
        assertFalse("fires once", evidence.onRecoveryExpired(decision.token.session));
        assertEquals("the slot can no longer become ready", Settlement.IGNORED, evidence.onStreaming(decision.token));
        assertFalse("a failed session accepts no further surface", evidence.onSurfaceRequested(ready.generation).accepted);
    }

    @Test
    public void moreThanThreeFurtherRequestsWithinTenSecondsFailTheSessionAndRejectTheWaitingStart() {
        Token token = pendingStart();
        for (int request = 1; request <= GenerationEvidence.MAX_SURFACE_REREQUESTS; request++) {
            clock.advance(100);
            SlotDecision decision = evidence.onSurfaceRequested(token.generation);
            assertTrue("re-request " + request + " is served", decision.accepted);
            assertEquals(Operation.START, decision.transferred);
        }

        clock.advance(100);
        SlotDecision fourth = evidence.onSurfaceRequested(token.generation);

        assertFalse(fourth.accepted);
        assertTrue(fourth.limitExceeded);
        assertEquals("the waiting start is the caller's to reject", Operation.START, fourth.failedOperation);
        assertFalse(router.isStartPending());
        assertFalse(deadline.isArmed(OperationDeadline.Kind.START));
        assertEquals(PreviewSessionCoordinator.State.FAILED, coordinator.getState());
        assertFalse(evidence.onSurfaceRequested(token.generation).accepted);
    }

    @Test
    public void theRequestLimitFailsAReadySessionWithoutAnOperationToReject() {
        Token ready = readySession();
        for (int request = 1; request <= GenerationEvidence.MAX_SURFACE_REREQUESTS; request++) {
            assertTrue(evidence.onSurfaceRequested(ready.generation).accepted);
        }

        SlotDecision fourth = evidence.onSurfaceRequested(ready.generation);

        assertTrue(fourth.limitExceeded);
        assertEquals(Operation.NONE, fourth.failedOperation);
        assertFalse(evidence.isReady());
    }

    @Test
    public void furtherRequestsSpreadOverMoreThanTheWindowDoNotFailTheSession() {
        Token ready = readySession();
        for (int request = 1; request <= 8; request++) {
            clock.advance(GenerationEvidence.REREQUEST_WINDOW_MS / 2);
            SlotDecision decision = evidence.onSurfaceRequested(ready.generation);
            assertTrue("request " + request, decision.accepted);
            assertEquals(Settlement.NONE, evidence.onStreaming(decision.token));
        }
        assertTrue(evidence.isReady());
    }

    // ------------------------------------------------------------------ GEN-U07: replacement before readiness

    @Test
    public void aSlotReplacedWhileStartIsPendingHandsTheStartToTheNewSession() {
        Token first = pendingStart();

        SlotDecision second = evidence.onSurfaceRequested(first.generation);

        assertEquals(Operation.START, second.transferred);
        assertEquals("nobody-is-waiting recovery is not armed: the start's own deadline runs", 0L, second.recoveryExpiresAtMs);
        assertEquals(second.token.session, router.getStartSession());
        assertTrue(deadline.isArmed(OperationDeadline.Kind.START));

        assertEquals(Settlement.START, evidence.onStreaming(second.token));
        assertEquals("once", Settlement.IGNORED, evidence.onStreaming(second.token));
        assertFalse(router.isStartPending());
    }

    // ------------------------------------------------------------------ GEN-U08: replacement during a flip

    @Test
    public void aSlotReplacedWhileFlipIsPendingHandsTheFlipToTheNewSession() {
        Token first = pendingFlip();
        assertEquals(CaptureCoordinator.ERROR_PREVIEW_NOT_READY, router.checkCanFlip(true, evidence.isReady(), true, false));

        SlotDecision second = evidence.onSurfaceRequested(first.generation);

        assertEquals(Operation.FLIP, second.transferred);
        assertEquals("the registration belongs to the new session", second.token.session, router.getFlipSession());
        assertTrue(router.isFlipPending());
        // A second flip is refused before and after the transfer, by the first check that fails:
        // readiness comes before the flip registration, and that order is not changed.
        assertEquals(CaptureCoordinator.ERROR_PREVIEW_NOT_READY, router.checkCanFlip(true, evidence.isReady(), true, false));
        assertEquals(PreviewOperationRouter.ERROR_FLIP_IN_PROGRESS, router.checkCanFlip(true, true, true, false));

        assertEquals(Settlement.FLIP, evidence.onStreaming(second.token));
        assertFalse(router.isFlipPending());
        assertNull("after the flip resolved another one may start", router.checkCanFlip(true, evidence.isReady(), true, false));
    }

    @Test
    public void aFlipConsumesAStartThatSomehowStillWaitsSoItCannotHang() {
        pendingStart();
        evidence.admit(OperationDeadline.Kind.FLIP);

        Generation flipped = evidence.beginGeneration(Reason.FLIP);

        assertTrue(flipped.staleStartConsumed);
        assertFalse(router.isStartPending());
        assertFalse(deadline.isArmed(OperationDeadline.Kind.START));
        assertEquals(flipped.session, router.getFlipSession());
    }

    // ------------------------------------------------------------------ GEN-U09 / BND-U01 / BND-U02

    @Test
    public void theFallbackToTheReducedSetKeepsTheStartAndResolvesItOnItsOwnReadiness() {
        evidence.admit(OperationDeadline.Kind.START);
        final Generation preferred = bind(Reason.START);
        final Generation[] reduced = new Generation[1];

        BindLadder.Result result = BindLadder.bind(
            (configuration) -> {
                if (configuration == BindLadder.Configuration.I0) {
                    throw new IllegalArgumentException("No supported surface combination is found for camera device");
                }
                evidence.onBinding(reduced[0].generation);
                evidence.onBound(reduced[0].generation);
            },
            (from, to, reason) -> {
                reduced[0] = evidence.beginGeneration(Reason.FALLBACK);
                evidence.onCameraAvailable(reduced[0].generation);
                evidence.onContainerLaidOut(reduced[0].generation);
            }
        );

        assertEquals(BindLadder.Configuration.I1, result.bound);
        assertEquals(Operation.START, reduced[0].transferred);
        assertEquals(0L, reduced[0].recoveryExpiresAtMs);
        assertNotEquals(preferred.generation, reduced[0].generation);
        assertFalse("a request of the abandoned generation is refused", evidence.onSurfaceRequested(preferred.generation).accepted);

        Token token = firstSlot(reduced[0]);
        assertEquals("readiness of the reduced set comes from its own slot's view", Settlement.START, evidence.onStreaming(token));
        assertTrue(evidence.isReady());
    }

    @Test
    public void whenTheReducedSetCannotBeBoundEitherTheStartRejectsWithTheReason() {
        evidence.admit(OperationDeadline.Kind.START);
        bind(Reason.START);
        final Generation[] reduced = new Generation[1];

        BindLadder.Result result = BindLadder.bind(
            (configuration) -> {
                throw new IllegalArgumentException("no combination for " + configuration);
            },
            (from, to, reason) -> reduced[0] = evidence.beginGeneration(Reason.FALLBACK)
        );

        assertFalse(result.isBound());
        assertEquals("IllegalArgumentException: no combination for I1", result.failure);
        assertEquals(Settlement.START, evidence.onStartFailure(reduced[0].session));
        assertEquals("the failure is announced once", Settlement.IGNORED, evidence.onStartFailure(reduced[0].session));
        assertFalse(router.isStartPending());
        assertFalse(deadline.isArmed(OperationDeadline.Kind.START));
        assertFalse(evidence.isReady());
    }

    @Test
    public void aViewportRebindWhileStartIsPendingKeepsTheStart() {
        Token first = pendingStart();

        Generation rebound = bind(Reason.VIEWPORT);

        assertEquals(Operation.START, rebound.transferred);
        assertEquals(0L, rebound.recoveryExpiresAtMs);
        Token token = firstSlot(rebound);
        assertEquals(Settlement.IGNORED, evidence.onStreaming(first));
        assertEquals(Settlement.START, evidence.onStreaming(token));
    }

    @Test
    public void aViewportRebindOfAReadySessionArmsTheRecoveryWaitInstead() {
        readySession();

        Generation rebound = bind(Reason.VIEWPORT);

        assertEquals(Operation.NONE, rebound.transferred);
        assertEquals(clock.now + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS, rebound.recoveryExpiresAtMs);
        assertFalse(evidence.isReady());
        assertEquals(Settlement.NONE, evidence.onStreaming(firstSlot(rebound)));
        assertTrue(evidence.isReady());
    }

    /**
     * The two generations a session begins by itself for a capture or for samples - a larger still
     * stream, and the reduced set after an analysis stream that delivered nothing - are replacements
     * like a view-port rebind: readiness is withdrawn, nobody's start or flip is settled or lost,
     * and when nobody waits the generation gets the bounded wait whose expiry marks it failed. That
     * wait is what bounds a capture that is parked on such a generation.
     */
    @Test
    public void aGenerationForALargerStillStreamOrAnotherSampleSourceIsAReplacementWithABoundedWait() {
        for (Reason reason : new Reason[] { Reason.STILL_STREAM, Reason.SAMPLE_SOURCE }) {
            setUp();
            Token ready = readySession();

            Generation rebound = bind(reason);

            assertTrue(reason + " is a replacement the caller did not cause", reason.isInternalReplacement());
            assertEquals(reason.toString(), Operation.NONE, rebound.transferred);
            assertFalse(reason + ": no start is rejected for it", rebound.staleStartConsumed);
            assertEquals(reason.toString(), clock.now + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS, rebound.recoveryExpiresAtMs);
            assertFalse(reason + ": not ready until its own slot streams", evidence.isReady());
            assertEquals(reason + ": a frame of the generation before changes nothing", Settlement.IGNORED, evidence.onStreaming(ready));
            assertFalse(evidence.isReady());

            // Its own first frame makes the session ready again and settles nobody's call.
            Token token = firstSlot(rebound);
            assertEquals(reason.toString(), Settlement.NONE, evidence.onStreaming(token));
            assertTrue(evidence.isReady());
            assertEquals(reason + ": the wait is disarmed", 0L, evidence.recoveryExpiresAtMs());
        }
    }

    /**
     * The two generations of a recording. The one it is bound on is nobody's start or flip and
     * arms no wait of the session: the recording's own deadline bounds it, and when that runs out
     * the idle use cases are bound again - a recording that cannot start must not fail the
     * preview. The one that brings the idle use cases back is a replacement like any other, with
     * the bounded wait whose expiry marks the session failed.
     */
    @Test
    public void theGenerationOfARecordingArmsNoSessionWaitAndTheOneThatEndsItDoes() {
        Token ready = readySession();

        Generation recording = bind(Reason.RECORDING);
        assertFalse("the recording's own deadline bounds it", Reason.RECORDING.isInternalReplacement());
        assertEquals(Operation.NONE, recording.transferred);
        assertFalse(recording.staleStartConsumed);
        assertEquals("no recovery wait: its expiry would fail the preview", 0L, recording.recoveryExpiresAtMs);
        assertEquals(0L, evidence.recoveryExpiresAtMs());
        assertFalse("not ready until its own slot streams", evidence.isReady());
        assertEquals(Settlement.IGNORED, evidence.onStreaming(ready));
        Token recordingSlot = firstSlot(recording);
        assertEquals("its first frame settles nobody's call", Settlement.NONE, evidence.onStreaming(recordingSlot));
        assertTrue(evidence.isReady());

        Generation idle = bind(Reason.RECORDING_END);
        assertTrue(Reason.RECORDING_END.isInternalReplacement());
        assertEquals(Operation.NONE, idle.transferred);
        assertEquals(clock.now + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS, idle.recoveryExpiresAtMs);
        assertFalse(evidence.isReady());
        assertEquals("a frame of the recording's generation changes nothing", Settlement.IGNORED, evidence.onStreaming(recordingSlot));
        assertEquals(Settlement.NONE, evidence.onStreaming(firstSlot(idle)));
        assertTrue(evidence.isReady());
        assertEquals("the wait is disarmed", 0L, evidence.recoveryExpiresAtMs());
    }

    @Test
    public void aLargerStillStreamThatNeverShowsAFrameFailsTheSessionWhenItsWaitRunsOut() {
        readySession();
        Generation rebound = bind(Reason.STILL_STREAM);
        firstSlot(rebound);

        clock.now = rebound.recoveryExpiresAtMs - 1;
        assertFalse("not before the wait has run out", evidence.onRecoveryExpired(rebound.session));
        clock.now = rebound.recoveryExpiresAtMs;
        assertTrue(evidence.onRecoveryExpired(rebound.session));

        assertTrue(evidence.isFailed());
        assertFalse(evidence.isReady());
        assertFalse("once", evidence.onRecoveryExpired(rebound.session));
    }

    @Test
    public void aStartThatIsStillWaitingFollowsAGenerationBegunForALargerStillStream() {
        // A capture is only admitted on a ready preview, so no start can be waiting when one asks
        // for a larger still stream. Should a start be waiting all the same, it is not lost.
        Token first = pendingStart();

        Generation rebound = bind(Reason.STILL_STREAM);

        assertEquals(Operation.START, rebound.transferred);
        assertEquals(0L, rebound.recoveryExpiresAtMs);
        assertEquals(Settlement.IGNORED, evidence.onStreaming(first));
        assertEquals(Settlement.START, evidence.onStreaming(firstSlot(rebound)));
    }

    // ------------------------------------------------------------------ GEN-U10: stale completion

    @Test
    public void afterATransferEventsOfTheOldSessionSettleNothingAndDoNotFailTheNewOne() {
        Token first = pendingStart();
        SlotDecision second = evidence.onSurfaceRequested(first.generation);

        assertEquals("late readiness", Settlement.IGNORED, evidence.onStreaming(first));
        // The case that matters most: the old surface request completing as "not provided".
        assertEquals("late failure", Settlement.IGNORED, evidence.onStartFailure(first.session));
        assertFalse("late recovery wake-up", evidence.onRecoveryExpired(first.session));

        assertNotEquals(PreviewSessionCoordinator.State.FAILED, coordinator.getState());
        assertTrue(router.isStartPending());
        assertTrue(deadline.isArmed(OperationDeadline.Kind.START));
        assertEquals(Settlement.START, evidence.onStreaming(second.token));
    }

    @Test
    public void afterAPauseACompletionFromAnySessionSettlesNothing() {
        Token first = pendingStart();
        SlotDecision second = evidence.onSurfaceRequested(first.generation);

        Cancellation cancellation = evidence.pause();

        assertEquals("the pending start is rejected by the pause", Operation.START, cancellation.failedStartup);
        assertFalse(cancellation.sweptStart);
        assertFalse(cancellation.sweptFlip);
        assertEquals(Settlement.IGNORED, evidence.onStreaming(first));
        assertEquals(Settlement.IGNORED, evidence.onStreaming(second.token));
        assertEquals(Settlement.IGNORED, evidence.onStartFailure(second.token.session));
        assertFalse(evidence.isReady());
        assertFalse(router.isStartPending());
        assertFalse(deadline.isArmed(OperationDeadline.Kind.START));
    }

    @Test
    public void aPauseOfAReadySessionReportsNoStartupFailure() {
        readySession();

        Cancellation cancellation = evidence.pause();

        assertEquals("a start that resolved long ago is not reported as failed", Operation.NONE, cancellation.failedStartup);
        assertFalse(cancellation.sweptStart);
        assertFalse(evidence.isReady());
    }

    @Test
    public void aPauseRejectsAPendingFlipOnce() {
        Token token = pendingFlip();

        Cancellation cancellation = evidence.pause();

        assertEquals(Operation.FLIP, cancellation.failedStartup);
        assertFalse(cancellation.sweptFlip);
        assertEquals(Settlement.IGNORED, evidence.onStreaming(token));
        assertFalse(router.isFlipPending());
        Cancellation again = evidence.pause();
        assertEquals(Operation.NONE, again.failedStartup);
        assertFalse(again.sweptFlip);
    }

    @Test
    public void afterShutDownNothingSettlesAndNoGenerationBegins() {
        Token token = pendingStart();

        Cancellation cancellation = evidence.shutDown();

        assertTrue("the start is the caller's to reject", cancellation.sweptStart);
        assertEquals(Settlement.IGNORED, evidence.onStreaming(token));
        assertEquals(Settlement.IGNORED, evidence.onStartFailure(token.session));
        assertFalse(evidence.onSurfaceRequested(token.generation).accepted);
        assertFalse(evidence.isReady());
        assertTrue(evidence.isShutDown());
        try {
            evidence.beginGeneration(Reason.RESUME);
            throw new AssertionError("a generation began after shut down");
        } catch (IllegalStateException expected) {
            assertNotNull(expected.getMessage());
        }
    }

    @Test
    public void afterTheDeadlineConsumedTheOperationACompletionSettlesNothing() {
        Token token = pendingStart();
        OperationDeadline.Entry entry = deadline.get(OperationDeadline.Kind.START);
        clock.advance(GenerationEvidence.PREVIEW_READY_TIMEOUT_MS);

        assertEquals(Settlement.START, evidence.onOperationDeadline(entry));

        assertEquals(Settlement.IGNORED, evidence.onStreaming(token));
        assertEquals(Settlement.IGNORED, evidence.onStartFailure(token.session));
        assertEquals(Settlement.IGNORED, evidence.onOperationDeadline(entry));
        assertFalse(evidence.isReady());
    }

    // ------------------------------------------------------------------ GEN-U11: the deadline is not extended

    @Test
    public void aTransferLateInTheBudgetDoesNotExtendTheDeadline() {
        long accepted = clock.now;
        Token first = pendingStart();
        OperationDeadline.Entry entry = deadline.get(OperationDeadline.Kind.START);

        clock.advance(9_000);
        SlotDecision second = evidence.onSurfaceRequested(first.generation);
        assertEquals(Operation.START, second.transferred);
        assertEquals("the expiry did not move", accepted + 10_000, deadline.get(OperationDeadline.Kind.START).expiresAtMs);
        assertEquals(1_000, deadline.remainingMs(entry));

        clock.advance(999);
        assertEquals("one millisecond early", Settlement.IGNORED, evidence.onOperationDeadline(entry));
        assertTrue(router.isStartPending());

        clock.advance(1);
        assertEquals("ten seconds after acceptance, not nineteen", Settlement.START, evidence.onOperationDeadline(entry));
        assertEquals(
            "the session the start was registered to now is the one that failed",
            PreviewSessionCoordinator.State.FAILED,
            coordinator.getState()
        );
        assertEquals(second.token.session, coordinator.getSessionId());
        assertFalse(router.isStartPending());
        assertEquals(TIMEOUT_MESSAGE, "camera preview did not deliver a first frame within " + deadline.getBudgetMs() + "ms");
    }

    @Test
    public void readinessShortlyBeforeTheDeadlineResolvesTheCallAndDisarmsIt() {
        Token first = pendingStart();
        OperationDeadline.Entry entry = deadline.get(OperationDeadline.Kind.START);
        clock.advance(9_000);
        SlotDecision second = evidence.onSurfaceRequested(first.generation);

        clock.advance(500);
        assertEquals(Settlement.START, evidence.onStreaming(second.token));

        assertFalse(deadline.isArmed(OperationDeadline.Kind.START));
        clock.advance(10_000);
        assertEquals("the wake-up finds nothing to do", Settlement.IGNORED, evidence.onOperationDeadline(entry));
        assertTrue(evidence.isReady());
    }

    @Test
    public void twoTransfersDoNotMoveTheExpiry() {
        long accepted = clock.now;
        Token first = pendingStart();
        OperationDeadline.Entry entry = deadline.get(OperationDeadline.Kind.START);

        clock.advance(3_000);
        evidence.onSurfaceRequested(first.generation);
        clock.advance(3_000);
        Generation rebound = bind(Reason.VIEWPORT);
        assertEquals(Operation.START, rebound.transferred);

        assertTrue(deadline.owns(entry));
        assertEquals(accepted + 10_000, entry.expiresAtMs);
        clock.advance(4_000);
        assertEquals(Settlement.START, evidence.onOperationDeadline(entry));
        assertEquals("the latest session is the one that failed", rebound.session, coordinator.getSessionId());
        assertEquals(PreviewSessionCoordinator.State.FAILED, coordinator.getState());
    }

    @Test
    public void aFlipDeadlineFailsTheFlipAndLeavesNoRegistration() {
        Token token = pendingFlip();
        OperationDeadline.Entry entry = deadline.get(OperationDeadline.Kind.FLIP);
        clock.advance(GenerationEvidence.PREVIEW_READY_TIMEOUT_MS);

        assertEquals(Settlement.FLIP, evidence.onOperationDeadline(entry));

        assertFalse(router.isFlipPending());
        assertEquals(Settlement.IGNORED, evidence.onStreaming(token));
        assertFalse(evidence.isReady());
    }

    @Test
    public void aDeadlineWakeUpForAnOperationThatWasCancelledDoesNothing() {
        pendingStart();
        OperationDeadline.Entry entry = deadline.get(OperationDeadline.Kind.START);
        evidence.pause();
        clock.advance(GenerationEvidence.PREVIEW_READY_TIMEOUT_MS);

        assertEquals(Settlement.IGNORED, evidence.onOperationDeadline(entry));
    }

    // ------------------------------------------------------------------ the deadline against the order of the queue

    /**
     * The wake-up of the deadline and the report of a frame are two entries in the same queue. A
     * frame that is handled after the deadline - twenty milliseconds late here, with the wake-up
     * still waiting behind it - must not resolve the call.
     */
    @Test
    public void aFrameHandledAfterTheDeadlineRejectsTheStartAlthoughTheWakeUpHasNotRunYet() {
        Token token = pendingStart();
        OperationDeadline.Entry entry = deadline.get(OperationDeadline.Kind.START);
        clock.advance(10_020);

        assertEquals(Settlement.START_TIMED_OUT, evidence.onStreaming(token));

        assertFalse("a late frame is not readiness", evidence.isReady());
        assertEquals(PreviewSessionCoordinator.State.FAILED, coordinator.getState());
        assertFalse(router.isStartPending());
        assertFalse(deadline.isArmed(OperationDeadline.Kind.START));
        assertEquals("the wake-up then finds nothing: one rejection only", Settlement.IGNORED, evidence.onOperationDeadline(entry));
        assertEquals("and no later frame resolves anything", Settlement.IGNORED, evidence.onStreaming(token));
        assertFalse(evidence.isReady());
    }

    @Test
    public void aFrameHandledAfterTheDeadlineRejectsTheFlipAlthoughTheWakeUpHasNotRunYet() {
        Token token = pendingFlip();
        OperationDeadline.Entry entry = deadline.get(OperationDeadline.Kind.FLIP);
        clock.advance(10_020);

        assertEquals(Settlement.FLIP_TIMED_OUT, evidence.onStreaming(token));

        assertFalse(evidence.isReady());
        assertEquals(PreviewSessionCoordinator.State.FAILED, coordinator.getState());
        assertFalse(router.isFlipPending());
        assertFalse(deadline.isArmed(OperationDeadline.Kind.FLIP));
        assertEquals(Settlement.IGNORED, evidence.onOperationDeadline(entry));
        assertEquals(Settlement.IGNORED, evidence.onStreaming(token));
    }

    /** The last millisecond inside the budget resolves; the first one outside does not. */
    @Test
    public void theDeadlineIsTheSameInstantForAFrameAsForTheWakeUp() {
        Token onTime = pendingStart();
        clock.advance(GenerationEvidence.PREVIEW_READY_TIMEOUT_MS - 1);
        assertEquals(Settlement.START, evidence.onStreaming(onTime));
        assertTrue(evidence.isReady());

        setUp();
        Token atTheDeadline = pendingStart();
        OperationDeadline.Entry entry = deadline.get(OperationDeadline.Kind.START);
        clock.advance(GenerationEvidence.PREVIEW_READY_TIMEOUT_MS);
        assertTrue("the wake-up would fire at this instant", deadline.isExpired(entry));
        assertEquals(Settlement.START_TIMED_OUT, evidence.onStreaming(atTheDeadline));
        assertFalse(evidence.isReady());
    }

    /**
     * The call was carried to a replacement slot nine seconds in. A frame of that slot inside the
     * original ten seconds resolves the call; one after them does not - the replacement neither
     * shortened nor extended the deadline.
     */
    @Test
    public void afterAnInternalReplacementAFrameOnTimeResolvesAndALateOneRejects() {
        Token first = pendingStart();
        clock.advance(9_000);
        SlotDecision replacement = evidence.onSurfaceRequested(first.generation);
        assertEquals(Operation.START, replacement.transferred);
        clock.advance(980);
        assertEquals("9,980 ms after acceptance", Settlement.START, evidence.onStreaming(replacement.token));
        assertTrue(evidence.isReady());

        setUp();
        long accepted = clock.now;
        first = pendingStart();
        OperationDeadline.Entry entry = deadline.get(OperationDeadline.Kind.START);
        clock.advance(9_000);
        replacement = evidence.onSurfaceRequested(first.generation);
        assertEquals(Operation.START, replacement.transferred);
        clock.advance(1_020);
        assertEquals("10,020 ms after acceptance", accepted + 10_020, clock.now);
        assertEquals(Settlement.START_TIMED_OUT, evidence.onStreaming(replacement.token));
        assertFalse(evidence.isReady());
        assertEquals(
            "the session the start was registered to now is the one that failed",
            replacement.token.session,
            coordinator.getSessionId()
        );
        assertEquals(PreviewSessionCoordinator.State.FAILED, coordinator.getState());
        assertFalse(router.isStartPending());
        assertEquals(Settlement.IGNORED, evidence.onOperationDeadline(entry));
        assertEquals(TIMEOUT_MESSAGE, "camera preview did not deliver a first frame within " + deadline.getBudgetMs() + "ms");
    }

    /** The same through a whole new generation - a rebind for a changed view port - late in the budget. */
    @Test
    public void afterARebindAFrameOnTimeResolvesAndALateOneRejects() {
        pendingStart();
        clock.advance(6_000);
        Generation rebound = bind(Reason.VIEWPORT);
        assertEquals(Operation.START, rebound.transferred);
        Token slot = firstSlot(rebound);
        clock.advance(3_999);
        assertEquals(Settlement.START, evidence.onStreaming(slot));

        setUp();
        pendingStart();
        OperationDeadline.Entry entry = deadline.get(OperationDeadline.Kind.START);
        clock.advance(6_000);
        rebound = bind(Reason.VIEWPORT);
        slot = firstSlot(rebound);
        clock.advance(4_020);
        assertEquals(Settlement.START_TIMED_OUT, evidence.onStreaming(slot));
        assertEquals(rebound.session, coordinator.getSessionId());
        assertEquals(PreviewSessionCoordinator.State.FAILED, coordinator.getState());
        assertEquals(Settlement.IGNORED, evidence.onOperationDeadline(entry));
    }

    /** A flip carried to a replacement slot keeps the flip's own deadline in the same way. */
    @Test
    public void aLateFrameAfterAReplacementRejectsAFlipToo() {
        Token first = pendingFlip();
        clock.advance(9_500);
        SlotDecision replacement = evidence.onSurfaceRequested(first.generation);
        assertEquals(Operation.FLIP, replacement.transferred);
        clock.advance(520);

        assertEquals(Settlement.FLIP_TIMED_OUT, evidence.onStreaming(replacement.token));

        assertFalse(router.isFlipPending());
        assertFalse(evidence.isReady());
    }

    /** With no call waiting there is no deadline to miss: a frame is readiness whenever it comes. */
    @Test
    public void aFrameLongAfterAnEarlierCallsDeadlineIsReadinessWhenNobodyIsWaiting() {
        readySession();
        evidence.pause();
        Generation resumed = bind(Reason.RESUME);
        Token slot = firstSlot(resumed);
        clock.advance(GenerationEvidence.PREVIEW_READY_TIMEOUT_MS + 5_000);

        assertEquals(Settlement.NONE, evidence.onStreaming(slot));
        assertTrue(evidence.isReady());
    }

    /** A frame of a slot that is no longer current is ignored before any deadline is looked at. */
    @Test
    public void aLateFrameOfAStaleSlotSettlesNothingAndLeavesTheDeadlineToTheWakeUp() {
        Token first = pendingStart();
        OperationDeadline.Entry entry = deadline.get(OperationDeadline.Kind.START);
        SlotDecision replacement = evidence.onSurfaceRequested(first.generation);
        clock.advance(10_020);

        assertEquals(Settlement.IGNORED, evidence.onStreaming(first));

        assertTrue("the start is still the wake-up's to reject", router.isStartPending());
        assertEquals(Settlement.START, evidence.onOperationDeadline(entry));
        assertEquals(Settlement.IGNORED, evidence.onStreaming(replacement.token));
    }

    // ------------------------------------------------------------------ after readiness

    @Test
    public void aFatalCameraErrorAfterReadinessMarksTheSessionFailedWithoutSettling() {
        Token ready = readySession();

        assertTrue(evidence.markFailed(ready.generation));

        assertFalse(evidence.isReady());
        assertEquals(PreviewSessionCoordinator.State.FAILED, coordinator.getState());
        assertFalse(router.isStartPending());
    }

    @Test
    public void aResumeBeginsAFreshGenerationThatBecomesReadyWithoutAStartCall() {
        Token before = readySession();
        evidence.pause();
        assertFalse(evidence.isReady());

        Generation resumed = bind(Reason.RESUME);

        assertEquals(clock.now + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS, resumed.recoveryExpiresAtMs);
        assertFalse("nothing is registered for a resume", router.isStartPending());
        assertEquals(Settlement.IGNORED, evidence.onStreaming(before));
        assertFalse("no value survives from before the pause", evidence.isReady());
        assertEquals(Settlement.NONE, evidence.onStreaming(firstSlot(resumed)));
        assertTrue(evidence.isReady());
    }
}
