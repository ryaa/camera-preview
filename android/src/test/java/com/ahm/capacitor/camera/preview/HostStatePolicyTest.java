package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** What a start changes about its host, and what its end puts back. */
public class HostStatePolicyTest {

    private static final int UNSPECIFIED = -1;
    private static final int PORTRAIT = 1;
    private static final int LOCKED = 14;

    private static final HostStatePolicy.ColorParser PARSER = (color) -> {
        if (!color.startsWith("#")) {
            throw new IllegalArgumentException("not a colour: " + color);
        }
        return (int) Long.parseLong(color.substring(1), 16);
    };

    @Test
    public void aLockIsUndoneWhenItsSessionEndsAndOnlyThen() {
        HostStatePolicy policy = new HostStatePolicy();
        assertFalse(policy.hasSession());
        assertTrue("apply the lock", policy.onStartAdmitted(PORTRAIT, true, LOCKED));
        assertTrue(policy.hasSession());

        assertEquals("back to what the activity asked for before", PORTRAIT, policy.orientationToRestore(LOCKED));
        assertFalse(policy.hasSession());
        assertEquals("once", HostStatePolicy.LEAVE_AS_IT_IS, policy.orientationToRestore(PORTRAIT));
    }

    /**
     * The defect: the orientation was saved by every start() before it was admitted. A second start()
     * that was rejected as "camera already started" saved the lock of the first as the value to go
     * back to, and stop() then left the host locked.
     */
    @Test
    public void aStartThatIsRejectedDoesNotTouchWhatTheRunningSessionSaved() {
        HostStatePolicy policy = new HostStatePolicy();
        policy.onStartAdmitted(UNSPECIFIED, true, LOCKED);
        // The duplicate start: rejected before admission, so the policy is not told. The activity asks for LOCKED now.
        assertEquals("the stop of the running session restores the original", UNSPECIFIED, policy.orientationToRestore(LOCKED));
    }

    @Test
    public void aStopWithNothingRunningAsksForNothing() {
        HostStatePolicy policy = new HostStatePolicy();
        assertEquals(HostStatePolicy.LEAVE_AS_IT_IS, policy.orientationToRestore(PORTRAIT));
        policy.onStartAdmitted(UNSPECIFIED, true, LOCKED);
        policy.orientationToRestore(LOCKED);
        // The host chooses an orientation of its own afterwards; a redundant stop() must not undo it.
        assertEquals(HostStatePolicy.LEAVE_AS_IT_IS, policy.orientationToRestore(PORTRAIT));
        assertEquals(HostStatePolicy.LEAVE_AS_IT_IS, policy.orientationToRestore(LOCKED));
    }

    @Test
    public void aStartWithoutALockChangesNothingAndPutsNothingBack() {
        HostStatePolicy policy = new HostStatePolicy();
        assertFalse(policy.onStartAdmitted(PORTRAIT, false, LOCKED));
        assertEquals(HostStatePolicy.LEAVE_AS_IT_IS, policy.orientationToRestore(PORTRAIT));

        // The host changed its orientation while the preview ran: it is the host's.
        policy.onStartAdmitted(PORTRAIT, false, LOCKED);
        assertEquals(HostStatePolicy.LEAVE_AS_IT_IS, policy.orientationToRestore(UNSPECIFIED));
    }

    @Test
    public void anOrientationTheHostChoseWhileThePreviewWasLockedStays() {
        HostStatePolicy policy = new HostStatePolicy();
        policy.onStartAdmitted(UNSPECIFIED, true, LOCKED);
        assertEquals(
            "the activity asks for portrait now, not for the lock",
            HostStatePolicy.LEAVE_AS_IT_IS,
            policy.orientationToRestore(PORTRAIT)
        );
        assertFalse(policy.hasSession());
    }

    @Test
    public void everySessionSavesItsOwnValue() {
        HostStatePolicy policy = new HostStatePolicy();
        policy.onStartAdmitted(UNSPECIFIED, true, LOCKED);
        assertEquals(UNSPECIFIED, policy.orientationToRestore(LOCKED));
        policy.onStartAdmitted(PORTRAIT, true, LOCKED);
        assertEquals(PORTRAIT, policy.orientationToRestore(LOCKED));
        // A lock on an activity that was locked already: nothing to put back.
        policy.onStartAdmitted(LOCKED, true, LOCKED);
        assertEquals(HostStatePolicy.LEAVE_AS_IT_IS, policy.orientationToRestore(LOCKED));
    }

    @Test
    public void theWebViewGetsTheConfiguredColourBackAndWhiteWhenThereIsNoneOrItCannotBeRead() {
        assertEquals(0xFF112233, HostStatePolicy.backgroundAfterPreview("#FF112233", PARSER));
        assertEquals(0xFFFFFFFF, HostStatePolicy.backgroundAfterPreview(null, PARSER));
        assertEquals(0xFFFFFFFF, HostStatePolicy.backgroundAfterPreview("", PARSER));
        assertEquals(0xFFFFFFFF, HostStatePolicy.backgroundAfterPreview("   ", PARSER));
        assertEquals("not a colour: white, as always", 0xFFFFFFFF, HostStatePolicy.backgroundAfterPreview("teal-ish", PARSER));
        assertEquals(0xFFFFFFFF, HostStatePolicy.backgroundAfterPreview("#FF112233", null));
        assertEquals(0xFFFFFFFF, HostStatePolicy.FALLBACK_BACKGROUND);
    }

    @Test
    public void aDestroyedHostHasNothingPutBackAndNothingRememberedForTheNextOne() {
        HostStatePolicy policy = new HostStatePolicy();
        policy.onStartAdmitted(PORTRAIT, true, LOCKED);

        policy.onHostDestroyed();

        assertFalse(policy.hasSession());
        assertEquals(
            "the activity that comes after is not asked for what the one before it had",
            HostStatePolicy.LEAVE_AS_IT_IS,
            policy.orientationToRestore(LOCKED)
        );
    }

    // ------------------------------------------------------------------ a preview that failed, and one that came back

    private static final int LANDSCAPE = 0;

    private static void assertChange(
        String message,
        int orientation,
        HostStatePolicy.Background background,
        HostStatePolicy.Change change
    ) {
        assertEquals(message + ": orientation of " + change, orientation, change.orientation);
        assertEquals(message + ": background of " + change, background, change.background);
    }

    private static void assertNothing(String message, HostStatePolicy.Change change) {
        assertChange(message, HostStatePolicy.LEAVE_AS_IT_IS, HostStatePolicy.Background.LEAVE, change);
    }

    /** An admitted start as the bridge makes it: the lock, then the transparent WebView. */
    private static HostStatePolicy started(int before, boolean lock) {
        HostStatePolicy policy = new HostStatePolicy();
        policy.onStartAdmitted(before, lock, LOCKED);
        policy.onBackgroundCleared();
        return policy;
    }

    @Test
    public void aSessionThatEndsGivesBackTheBackgroundItClearedAndOnlyThat() {
        assertChange("a stop", PORTRAIT, HostStatePolicy.Background.RESTORE, started(PORTRAIT, true).onSessionEnded(LOCKED));

        HostStatePolicy early = new HostStatePolicy();
        early.onStartAdmitted(PORTRAIT, true, LOCKED);
        // The start failed before the WebView was touched: the lock is undone, the background is not "restored".
        assertChange("a start that failed at once", PORTRAIT, HostStatePolicy.Background.LEAVE, early.onSessionEnded(LOCKED));

        HostStatePolicy none = new HostStatePolicy();
        none.onBackgroundCleared();
        assertNothing("nothing was admitted", none.onSessionEnded(PORTRAIT));
    }

    /**
     * The defect: a start that failed left its session attached - as it must, so that a second start
     * is rejected and a stop resolves - and with it the lock and the transparent WebView, until a
     * stop that the page has no reason to call.
     */
    @Test
    public void aPreviewThatFailedGivesTheHostItsOrientationAndItsBackgroundBackAtOnceAndTheSessionStays() {
        HostStatePolicy policy = started(UNSPECIFIED, true);

        assertChange("at the failure", UNSPECIFIED, HostStatePolicy.Background.RESTORE, policy.onPreviewFailed(LOCKED));
        assertTrue("the session is still the one a second start is rejected for", policy.hasSession());
        assertTrue(policy.isReleased());
        assertNothing("told twice for one failure", policy.onPreviewFailed(UNSPECIFIED));
        assertNothing("or with the lock somehow back", policy.onPreviewFailed(LOCKED));
    }

    /**
     * One failure is one release, however often it is reported: a second report finds the
     * orientation the first one put back, and must not be read as "the lock was no longer the
     * plugin's" - the preview that comes back takes its lock again.
     */
    @Test
    public void aFailureReportedTwiceIsStillOneAndThePreviewThatComesBackIsLockedAgain() {
        HostStatePolicy policy = started(UNSPECIFIED, true);
        assertChange("at the failure", UNSPECIFIED, HostStatePolicy.Background.RESTORE, policy.onPreviewFailed(LOCKED));
        assertNothing("the same failure, reported again", policy.onPreviewFailed(UNSPECIFIED));

        assertChange("frames again", LOCKED, HostStatePolicy.Background.TRANSPARENT, policy.onPreviewRecovered(UNSPECIFIED));
        assertChange("and its stop", UNSPECIFIED, HostStatePolicy.Background.RESTORE, policy.onSessionEnded(LOCKED));
    }

    @Test
    public void aStopAfterAFailedPreviewPutsNothingBackASecondTimeWhateverTheHostHasChosenSince() {
        HostStatePolicy policy = started(UNSPECIFIED, true);
        policy.onPreviewFailed(LOCKED);

        // The host has locked itself to landscape and painted its WebView meanwhile.
        assertNothing("the stop", policy.onSessionEnded(LANDSCAPE));
        assertFalse(policy.hasSession());

        // Even an orientation that happens to be the value of the plugin's lock is the host's now.
        HostStatePolicy again = started(UNSPECIFIED, true);
        again.onPreviewFailed(LOCKED);
        assertNothing("the host asked for LOCKED itself after the failure", again.onSessionEnded(LOCKED));
        assertNothing("a redundant stop", again.onSessionEnded(LOCKED));
    }

    @Test
    public void anOrientationTheHostChoseBeforeTheFailureStaysAtTheFailureAndWhenThePreviewComesBack() {
        HostStatePolicy policy = started(UNSPECIFIED, true);
        // While the preview was locked the host asked for portrait itself.
        assertChange(
            "the lock is not the plugin's to undo",
            HostStatePolicy.LEAVE_AS_IT_IS,
            HostStatePolicy.Background.RESTORE,
            policy.onPreviewFailed(PORTRAIT)
        );
        assertChange(
            "and not the plugin's to apply again",
            HostStatePolicy.LEAVE_AS_IT_IS,
            HostStatePolicy.Background.TRANSPARENT,
            policy.onPreviewRecovered(PORTRAIT)
        );
        assertChange(
            "nor to undo at the stop",
            HostStatePolicy.LEAVE_AS_IT_IS,
            HostStatePolicy.Background.RESTORE,
            policy.onSessionEnded(PORTRAIT)
        );
    }

    @Test
    public void aPreviewThatComesBackIsTransparentAndLockedAgainAndItsStopPutsBothBack() {
        HostStatePolicy policy = started(UNSPECIFIED, true);
        policy.onPreviewFailed(LOCKED);

        assertChange("frames again", LOCKED, HostStatePolicy.Background.TRANSPARENT, policy.onPreviewRecovered(UNSPECIFIED));
        assertFalse(policy.isReleased());
        assertNothing("told twice", policy.onPreviewRecovered(LOCKED));
        assertChange("the stop of the recovered preview", UNSPECIFIED, HostStatePolicy.Background.RESTORE, policy.onSessionEnded(LOCKED));
    }

    @Test
    public void aPreviewThatComesBackDoesNotLockOverADecisionTheHostMadeAfterTheFailure() {
        HostStatePolicy policy = started(UNSPECIFIED, true);
        policy.onPreviewFailed(LOCKED);

        // After the failure the host asked for landscape.
        assertChange(
            "the host's newer choice stays",
            HostStatePolicy.LEAVE_AS_IT_IS,
            HostStatePolicy.Background.TRANSPARENT,
            policy.onPreviewRecovered(LANDSCAPE)
        );
        assertChange(
            "and the stop leaves it too",
            HostStatePolicy.LEAVE_AS_IT_IS,
            HostStatePolicy.Background.RESTORE,
            policy.onSessionEnded(LANDSCAPE)
        );

        // Without a lock there is none to apply again.
        HostStatePolicy unlocked = started(PORTRAIT, false);
        assertChange(
            "no lock, only the background",
            HostStatePolicy.LEAVE_AS_IT_IS,
            HostStatePolicy.Background.RESTORE,
            unlocked.onPreviewFailed(PORTRAIT)
        );
        assertChange(
            "and back",
            HostStatePolicy.LEAVE_AS_IT_IS,
            HostStatePolicy.Background.TRANSPARENT,
            unlocked.onPreviewRecovered(PORTRAIT)
        );
    }

    @Test
    public void aPreviewThatFailsAgainAfterItCameBackGivesTheHostItsOwnBackAgain() {
        HostStatePolicy policy = started(PORTRAIT, true);
        policy.onPreviewFailed(LOCKED);
        policy.onPreviewRecovered(PORTRAIT);

        assertChange("the second failure", PORTRAIT, HostStatePolicy.Background.RESTORE, policy.onPreviewFailed(LOCKED));
        assertNothing("and its stop", policy.onSessionEnded(PORTRAIT));
    }

    @Test
    public void whatIsNotAFailedPreviewChangesNothing() {
        // No session: a callback of a session that is gone.
        HostStatePolicy none = new HostStatePolicy();
        assertNothing("no session, failed", none.onPreviewFailed(LOCKED));
        assertNothing("no session, recovered", none.onPreviewRecovered(LOCKED));

        // A session that never failed: a pause before the first frame, HOME and back, a start that a camera switch replaced.
        HostStatePolicy running = started(UNSPECIFIED, true);
        assertNothing("recovered without a failure", running.onPreviewRecovered(LOCKED));
        assertFalse(running.isReleased());
        assertChange("its stop is the ordinary one", UNSPECIFIED, HostStatePolicy.Background.RESTORE, running.onSessionEnded(LOCKED));

        // After the session has ended, and after the host was destroyed.
        assertNothing("after the stop", running.onPreviewFailed(LOCKED));
        HostStatePolicy destroyed = started(UNSPECIFIED, true);
        destroyed.onPreviewFailed(LOCKED);
        destroyed.onHostDestroyed();
        assertNothing("after the host is gone", destroyed.onPreviewRecovered(UNSPECIFIED));
        assertNothing(destroyed.toString(), destroyed.onSessionEnded(UNSPECIFIED));
    }

    @Test
    public void theNextStartBeginsWithNothingOfAFailedOneBeforeIt() {
        HostStatePolicy policy = started(UNSPECIFIED, true);
        policy.onPreviewFailed(LOCKED);
        policy.onSessionEnded(UNSPECIFIED);

        policy.onStartAdmitted(PORTRAIT, true, LOCKED);
        assertFalse(policy.isReleased());
        policy.onBackgroundCleared();
        assertChange("an ordinary stop", PORTRAIT, HostStatePolicy.Background.RESTORE, policy.onSessionEnded(LOCKED));
    }

    @Test
    public void anOpacityIsAnAlphaBetweenNoneAndFullAndFullWhenItIsMissing() {
        assertEquals(0f, HostStatePolicy.alphaFor(0f), 0f);
        assertEquals(0.5f, HostStatePolicy.alphaFor(0.5f), 0f);
        assertEquals(1f, HostStatePolicy.alphaFor(1f), 0f);
        assertEquals("the default of the API", 1f, HostStatePolicy.alphaFor(null), 0f);
        assertEquals(1f, HostStatePolicy.alphaFor(Float.NaN), 0f);
        assertEquals(1f, HostStatePolicy.alphaFor(7f), 0f);
        assertEquals(0f, HostStatePolicy.alphaFor(-0.3f), 0f);
        assertEquals(1f, HostStatePolicy.alphaFor(Float.POSITIVE_INFINITY), 0f);
        assertEquals(0f, HostStatePolicy.alphaFor(Float.NEGATIVE_INFINITY), 0f);
    }
}
