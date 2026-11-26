package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.ahm.capacitor.camera.preview.PreviewOperationRouter.Operation;
import org.junit.Test;

/**
 * {@link PreviewOperationRouter#transfer(long, long)}: a pending {@code start()} or {@code flip()}
 * follows the session that replaces the one it was waiting on (design revision 3, D.6; test ids
 * ROUTE-U01 to ROUTE-U05). The router's existing behaviour is covered by
 * {@link PreviewOperationRouterTest}, which is not changed.
 */
public class PreviewOperationRouterTransferTest {

    private static final long S1 = 11L;
    private static final long S2 = 12L;
    private static final long S3 = 13L;

    /** ROUTE-U01 */
    @Test
    public void transferMovesAPendingStartAndOnlyTheNewSessionSettlesIt() {
        PreviewOperationRouter router = new PreviewOperationRouter();
        router.awaitStart(S1);

        assertEquals(Operation.START, router.transfer(S1, S2));

        assertEquals(S2, router.getStartSession());
        assertEquals("an event of the replaced session settles nothing", Operation.NONE, router.settle(S1));
        assertTrue("the start is still pending after the stale event", router.isStartPending());
        assertEquals(Operation.START, router.settle(S2));
        assertEquals("exactly once", Operation.NONE, router.settle(S2));
        assertFalse(router.isStartPending());
    }

    /** ROUTE-U02 */
    @Test
    public void transferMovesAPendingFlipAndItStaysPendingThroughout() {
        PreviewOperationRouter router = new PreviewOperationRouter();
        router.awaitFlip(S1);
        assertTrue(router.isFlipPending());

        assertEquals(Operation.FLIP, router.transfer(S1, S2));

        assertTrue("a flip does not stop being pending because its session was replaced", router.isFlipPending());
        assertEquals(S2, router.getFlipSession());
        assertTrue(router.hasPendingOperationForSession(S2));
        assertFalse(router.hasPendingOperationForSession(S1));
        assertEquals(Operation.NONE, router.settle(S1));
        assertEquals(Operation.FLIP, router.settle(S2));
        assertEquals(Operation.NONE, router.settle(S2));
        assertFalse(router.isFlipPending());
    }

    /** ROUTE-U02: the admission answer keeps today's order of checks across a transfer. */
    @Test
    public void flipAdmissionKeepsItsPrecedenceAcrossATransfer() {
        PreviewOperationRouter router = new PreviewOperationRouter();
        router.awaitFlip(S1);
        router.transfer(S1, S2);

        // While the replacement has not streamed, readiness is false and is checked first.
        assertEquals(CaptureCoordinator.ERROR_PREVIEW_NOT_READY, router.checkCanFlip(true, false, true, false));
        // Only when every earlier check passes does the registration itself refuse the flip.
        assertEquals(PreviewOperationRouter.ERROR_FLIP_IN_PROGRESS, router.checkCanFlip(true, true, true, false));
        assertEquals(CaptureCoordinator.ERROR_NO_CAMERA, router.checkCanFlip(false, false, false, true));
        assertEquals(CaptureCoordinator.ERROR_NOT_RESUMED, router.checkCanFlip(true, false, false, true));
        assertEquals(CaptureCoordinator.ERROR_CAPTURE_IN_PROGRESS, router.checkCanFlip(true, true, true, true));

        router.settle(S2);
        assertNull(router.checkCanFlip(true, true, true, false));
    }

    /** ROUTE-U03 */
    @Test
    public void transferWithNothingToMoveChangesNothing() {
        PreviewOperationRouter router = new PreviewOperationRouter();

        assertEquals("nothing registered at all", Operation.NONE, router.transfer(S1, S2));

        router.awaitStart(S1);
        router.awaitFlip(S2);

        assertEquals("from a session nobody waits on", Operation.NONE, router.transfer(S3, 99L));
        assertEquals("from NO_SESSION", Operation.NONE, router.transfer(PreviewOperationRouter.NO_SESSION, S3));
        assertEquals("to NO_SESSION", Operation.NONE, router.transfer(S1, PreviewOperationRouter.NO_SESSION));
        assertEquals("onto the same id", Operation.NONE, router.transfer(S1, S1));

        assertEquals(S1, router.getStartSession());
        assertEquals(S2, router.getFlipSession());
        assertEquals(Operation.START, router.settle(S1));
        assertEquals(Operation.FLIP, router.settle(S2));
    }

    /** ROUTE-U03: NO_SESSION as the source must not be mistaken for "the empty registration". */
    @Test
    public void transferFromNoSessionDoesNotInventARegistration() {
        PreviewOperationRouter router = new PreviewOperationRouter();

        assertEquals(Operation.NONE, router.transfer(PreviewOperationRouter.NO_SESSION, S1));

        assertFalse(router.isStartPending());
        assertFalse(router.isFlipPending());
        assertEquals(Operation.NONE, router.settle(S1));
    }

    /** ROUTE-U04 */
    @Test
    public void aConsumedOperationCannotBeTransferredOrSettledLater() {
        PreviewOperationRouter router = new PreviewOperationRouter();
        router.awaitStart(S1);
        assertTrue(router.consumeStart());

        assertEquals(Operation.NONE, router.transfer(S1, S2));
        assertEquals(Operation.NONE, router.settle(S1));
        assertEquals(Operation.NONE, router.settle(S2));

        router.awaitFlip(S1);
        assertTrue(router.consumeFlip());

        assertEquals(Operation.NONE, router.transfer(S1, S3));
        assertEquals(Operation.NONE, router.settle(S3));
        assertFalse(router.isFlipPending());
    }

    /** ROUTE-U04: a transferred operation is still consumed by a lifecycle sweep, once. */
    @Test
    public void aTransferredOperationIsConsumedByTheLifecycleSweepOnce() {
        PreviewOperationRouter router = new PreviewOperationRouter();
        router.awaitStart(S1);
        router.transfer(S1, S2);

        assertTrue(router.consumeStart());
        assertFalse(router.consumeStart());
        assertEquals("a completion after the cancellation settles nothing", Operation.NONE, router.settle(S2));
        assertEquals(Operation.NONE, router.settle(S1));
    }

    /** ROUTE-U05 */
    @Test
    public void aChainOfReplacementsLeavesOnlyTheLastSessionAbleToSettle() {
        PreviewOperationRouter router = new PreviewOperationRouter();
        router.awaitStart(S1);

        assertEquals(Operation.START, router.transfer(S1, S2));
        assertEquals(Operation.START, router.transfer(S2, S3));
        assertEquals("the first session was left two replacements ago", Operation.NONE, router.transfer(S1, 99L));

        assertEquals(Operation.NONE, router.settle(S1));
        assertEquals(Operation.NONE, router.settle(S2));
        assertEquals(Operation.START, router.settle(S3));
    }

    /** ROUTE-U05 */
    @Test
    public void aStartAndAFlipOnDifferentSessionsMoveIndependently() {
        PreviewOperationRouter router = new PreviewOperationRouter();
        router.awaitStart(S1);
        router.awaitFlip(S2);

        assertEquals(Operation.FLIP, router.transfer(S2, S3));

        assertEquals("the start did not move", S1, router.getStartSession());
        assertEquals(S3, router.getFlipSession());

        assertEquals(Operation.START, router.transfer(S1, 21L));
        assertEquals(21L, router.getStartSession());
        assertEquals("the flip did not move again", S3, router.getFlipSession());

        assertEquals(Operation.FLIP, router.settle(S3));
        assertEquals(Operation.START, router.settle(21L));
    }

    /** ROUTE-U05: when one session carries both registrations the flip moves first, as in settle(). */
    @Test
    public void whenOneSessionCarriesBothRegistrationsTheFlipMovesFirst() {
        PreviewOperationRouter router = new PreviewOperationRouter();
        router.awaitStart(S1);
        router.awaitFlip(S1);

        assertEquals(Operation.FLIP, router.transfer(S1, S2));
        assertEquals(Operation.START, router.transfer(S1, S2));

        assertEquals(Operation.FLIP, router.settle(S2));
        assertEquals(Operation.START, router.settle(S2));
    }
}
