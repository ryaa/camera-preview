package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.os.SystemClock;
import android.view.View;
import androidx.camera.core.CameraState;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.ahm.capacitor.camera.preview.CameraXPreviewSession.Snapshot;
import com.ahm.capacitor.camera.preview.SessionRig.Report;
import org.junit.After;
import org.junit.Before;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.MethodSorters;

/**
 * What a session that has failed gives back to its host, and what it takes again when it shows
 * frames after all.
 *
 * <p>A failed session stays attached: a second start is still rejected, a stop still resolves. But
 * it shows nothing. Its container - on top of the page, taking the page's touches when the preview
 * was started with {@code enableZoom} - must not go on taking them, and the listener has to be
 * told, once and before the waiting call is rejected, so that the bridge can undo what the start
 * did to the host. What the bridge then does with the orientation and the background is decided by
 * {@link HostStatePolicy} and shown by its own tests and by the example-app runner; here the
 * session's half is shown: when it reports, how often, and where a touch goes.
 *
 * <p>The page is a stand-in for the WebView that records the touches and clicks it is given.
 */
@RunWith(AndroidJUnit4.class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class CameraXHostReleaseTest {

    /** A rectangle that starts neither at the left nor at the top and covers part of the parent. */
    private static final PreviewGeometry.Request OFFSET = new PreviewGeometry.Request(40, 100, 240, 320, 0);

    private SessionRig rig;

    @Before
    public void setUp() {
        rig = new SessionRig();
    }

    @After
    public void tearDown() {
        if (rig != null) {
            rig.close();
        }
    }

    /** Rear camera, the offset rectangle, base64. On top of the page with {@code toBack} false. */
    private static CameraXPreviewSession.Config config(boolean toBack, boolean enableZoom) {
        return new CameraXPreviewSession.Config(false, OFFSET, false, true, toBack, false, enableZoom);
    }

    private static LiveData<CameraState> cameraIn(int errorCode) {
        MutableLiveData<CameraState> state = new MutableLiveData<>();
        state.setValue(fatal(errorCode));
        return state;
    }

    private static CameraState fatal(int errorCode) {
        return CameraState.create(CameraState.Type.CLOSING, CameraState.StateError.create(errorCode));
    }

    /** @return the middle of the rectangle the preview has, or would have had, on the screen */
    private float[] middleOfTheRectangle() {
        final View container = rig.callOnMain(() -> rig.session.getContainer());
        rig.waitUntil("the container is laid out", 3_000L, () -> container.getWidth() > 0 && container.getHeight() > 0);
        int[] at = rig.onScreen(container);
        return new float[] { at[0] + at[2] / 2f, at[1] + at[3] / 2f };
    }

    /**
     * The listener was told about the failure once, by the session that is attached, and before
     * the call that waited was told anything.
     *
     * @param hostReportsBefore how many reports about the host there were before this failure
     * @param outcomesBefore how many call outcomes had been reported before this failure
     */
    private void assertReleasedOnce(int hostReportsBefore, int outcomesBefore) {
        assertEquals(rig.hostReports.toString(), hostReportsBefore + 1, rig.hostReports.size());
        Report released = rig.hostReports.get(hostReportsBefore);
        assertEquals(rig.hostReports.toString(), "previewFailed", released.type);
        assertEquals(
            "by the attached session, before the waiting call was rejected",
            "the attached session, after " + outcomesBefore + " call outcome(s)",
            released.detail
        );
        Snapshot snapshot = rig.snapshot();
        assertTrue(snapshot.hostReleased);
        assertFalse("the empty container takes no touch", snapshot.containerClickable);
    }

    /** A tap in the middle of the rectangle is the page's, not the preview's. */
    private void assertATapGoesToThePage(float[] middle) {
        int clicks = rig.activity.pageClicks;
        long focus = rig.snapshot().focusRequests;
        rig.tap(middle[0], middle[1]);
        assertEquals("a tap where the preview would be is the page's", clicks + 1, rig.activity.pageClicks);
        SystemClock.sleep(150L);
        assertEquals("and focuses nothing", focus, rig.snapshot().focusRequests);
    }

    /** A tap in the middle of the rectangle is the preview's, and the page under it is not clicked. */
    private void assertATapGoesToThePreview(float[] middle) {
        int clicks = rig.activity.pageClicks;
        final long focus = rig.snapshot().focusRequests;
        rig.tap(middle[0], middle[1]);
        rig.waitUntil("the tap focused", 2_000L, () -> rig.session.snapshot().focusRequests == focus + 1);
        assertEquals("the page under the preview was not clicked", clicks, rig.activity.pageClicks);
    }

    /**
     * The defect: with {@code enableZoom} and the preview on top of the page, a start that failed
     * left its empty, clickable container over the page until {@code stop()}, and the listener was
     * told nothing but the rejection.
     */
    @Test
    public void hr01_aStartThatFindsNoCameraGivesThePageItsTouchesBackBeforeTheCallIsRejectedAndARestartIsAnOrdinaryPreview() {
        rig.onMain(() -> rig.activity.addPage());
        rig.rearAvailable = false;
        rig.start(config(false, true));
        Report report = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "startError", report.type);
        assertEquals("failed to start the camera preview: no rear camera is available", report.detail);

        assertReleasedOnce(0, 0);
        Snapshot failed = rig.snapshot();
        assertEquals("the container is still there, on top, for the session that stays attached", 1, failed.containerIndex);
        float[] middle = middleOfTheRectangle();
        assertATapGoesToThePage(middle);
        // Not only a tap: a pinch there is the page's too, and zooms nothing.
        rig.pinch(middle[0], middle[1], 160f, 300f, 6);
        assertEquals(0L, rig.snapshot().zoomRequests);

        // The session stayed attached; a stop ends it, and it tells nobody anything any more.
        rig.stop();
        rig.expectNothing(500L);
        assertEquals("no report from a session that was closed", 1, rig.hostReports.size());
        assertEquals("the host's views are as they were", 1, (int) rig.callOnMain(() -> rig.activity.root().getChildCount()));

        // A new start on a device that has the camera: an ordinary preview, on top, taking its touches.
        rig.rearAvailable = null;
        rig.startAndAwaitReady(config(false, true));
        Snapshot restarted = rig.snapshot();
        assertFalse(restarted.hostReleased);
        assertTrue(restarted.containerClickable);
        assertEquals("nothing more was reported about the host", 1, rig.hostReports.size());
        assertATapGoesToThePreview(middle);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
    }

    /** Seam: the first frame's report is held, so that the start runs into its deadline. Takes the 10 s of that deadline. */
    @Test
    public void hr02_aStartThatShowsNoFrameInTimeReleasesTheHostAndThePreviewThatComesBackAfterAResumeTakesItsTouchesAgain() {
        rig.onMain(() -> rig.activity.addPage());
        rig.holdStreaming.set(1);
        rig.start(config(false, true));
        assertTrue("until it fails the container is the preview's", rig.snapshot().containerClickable);
        Report report = rig.next(GenerationEvidence.PREVIEW_READY_TIMEOUT_MS + 3_000L);
        assertEquals(rig.timeline(), "startError", report.type);
        assertEquals(CameraXPreviewSession.ERROR_TIMEOUT, report.detail);

        assertReleasedOnce(0, 0);
        float[] middle = middleOfTheRectangle();
        assertATapGoesToThePage(middle);

        // The frame that was held arrives now: the frame of a generation that was given up.
        rig.onMain(() -> rig.heldStreaming.get(0).run());
        rig.expectNothing(500L);
        assertTrue(rig.snapshot().hostReleased);
        assertEquals(1, rig.hostReports.size());

        // HOME and back: the session that stayed attached shows frames again.
        Snapshot failed = rig.snapshot();
        rig.pause();
        assertEquals("a pause reports nothing", 1, rig.hostReports.size());
        rig.resume();
        Snapshot recovered = rig.awaitReadyAfter(failed.generation);
        assertEquals(rig.hostReports.toString(), 2, rig.hostReports.size());
        assertEquals("previewRecovered", rig.hostReports.get(1).type);
        assertTrue(rig.hostReports.get(1).detail, rig.hostReports.get(1).detail.startsWith("the attached session"));
        assertFalse(recovered.hostReleased);
        assertTrue("the container is the preview's again", recovered.containerClickable);
        rig.expectNothing(300L);
        assertATapGoesToThePreview(middle);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);

        // HOME and back once more, with nothing wrong: nothing is reported.
        rig.pause();
        rig.resume();
        rig.awaitReadyAfter(recovered.generation);
        assertEquals(rig.hostReports.toString(), 2, rig.hostReports.size());
        rig.stop();
        assertEquals(2, rig.hostReports.size());
    }

    /** Seam: both use-case sets are refused at the bind. Both layering modes. */
    @Test
    public void hr03_aStartThatCannotBindReleasesTheHostWhetherThePreviewIsOnTopOfThePageOrUnderIt() {
        rig.onMain(() -> rig.activity.addPage());
        for (boolean toBack : new boolean[] { false, true }) {
            String label = toBack ? "under the page" : "on top of the page";
            rig.failI0 = true;
            rig.failI1 = true;
            int hostReportsBefore = rig.hostReports.size();
            int outcomesBefore = rig.reports.size();
            rig.start(config(toBack, true));
            Report report = rig.next(SessionRig.READY_TIMEOUT_MS);
            assertEquals(label + "\n" + rig.timeline(), "startError", report.type);
            assertEquals("failed to start the camera preview: IllegalArgumentException: test: I1 cannot be bound", report.detail);

            assertReleasedOnce(hostReportsBefore, outcomesBefore);
            assertEquals(label, toBack ? 0 : 1, rig.snapshot().containerIndex);
            float[] middle = middleOfTheRectangle();
            assertATapGoesToThePage(middle);
            rig.expectNothing(400L);
            assertEquals(label + ": once", hostReportsBefore + 1, rig.hostReports.size());
            rig.stop();

            // The same start with a camera that binds: the container is what the mode makes it.
            rig.failI0 = false;
            rig.failI1 = false;
            rig.startAndAwaitReady(config(toBack, true));
            Snapshot good = rig.snapshot();
            assertFalse(label, good.hostReleased);
            assertEquals(label + ": only on top of the page does the preview take touches", !toBack, good.containerClickable);
            assertEquals(label + ": nothing reported for a start that worked", hostReportsBefore + 1, rig.hostReports.size());
            rig.stop();
        }
    }

    /** Seam: the camera's state already carries a critical error when the first frame is reported. */
    @Test
    public void hr04_aCameraThatHasFailedCriticallyBeforeThePreviewIsReadyReleasesTheHostOnce() {
        rig.onMain(() -> rig.activity.addPage());
        rig.cameraStateOverride = rig.callOnMain(() -> cameraIn(CameraState.ERROR_CAMERA_FATAL_ERROR));
        rig.start(config(false, true));
        Report report = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "startError", report.type);
        assertEquals(
            CameraXPreviewSession.ERROR_START_PREFIX +
                CameraXPreviewSession.ERROR_CAMERA_CRITICAL +
                " (code " +
                CameraState.ERROR_CAMERA_FATAL_ERROR +
                ")",
            report.detail
        );
        assertReleasedOnce(0, 0);
        assertATapGoesToThePage(middleOfTheRectangle());
        // The frame that came with the failure, and whatever comes later, changes nothing.
        rig.expectNothing(1_500L);
        assertEquals(1, rig.hostReports.size());
        assertEquals(0, rig.hostReports("previewRecovered"));
        assertTrue(rig.snapshot().hostReleased);
    }

    /** Seam: the camera's state is the test's, and becomes a critical error while the preview runs. */
    @Test
    public void hr05_aCameraThatFailsWhileThePreviewRunsReleasesTheHostAndEachRecoveryAndEachNewFailureIsReportedOnce() {
        rig.onMain(() -> rig.activity.addPage());
        final MutableLiveData<CameraState> first = rig.callOnMain(() -> new MutableLiveData<CameraState>());
        rig.cameraStateOverride = first;
        rig.startAndAwaitReady(config(false, true));
        assertEquals("a preview that runs has reported nothing about the host", 0, rig.hostReports.size());
        float[] middle = middleOfTheRectangle();
        assertATapGoesToThePreview(middle);

        rig.onMain(() -> first.setValue(fatal(CameraState.ERROR_CAMERA_FATAL_ERROR)));
        rig.waitUntil("the session is marked failed", 2_000L, () -> rig.session.snapshot().failed);
        // No call waited: the only one who is told is the listener, about the host.
        rig.expectNothing(500L);
        assertReleasedOnce(0, 1);
        assertATapGoesToThePage(middle);

        // HOME and back, with a camera that works again.
        final MutableLiveData<CameraState> second = rig.callOnMain(() -> new MutableLiveData<CameraState>());
        rig.cameraStateOverride = second;
        Snapshot failed = rig.snapshot();
        rig.pause();
        rig.resume();
        Snapshot recovered = rig.awaitReadyAfter(failed.generation);
        assertEquals(rig.hostReports.toString(), 2, rig.hostReports.size());
        assertEquals("previewRecovered", rig.hostReports.get(1).type);
        assertFalse(recovered.hostReleased);
        assertTrue(recovered.containerClickable);
        assertATapGoesToThePreview(middle);

        // It fails again: the host is released again, once.
        rig.onMain(() -> second.setValue(fatal(CameraState.ERROR_CAMERA_DISABLED)));
        rig.waitUntil("the session is marked failed again", 2_000L, () -> rig.session.snapshot().failed);
        assertReleasedOnce(2, 1);
        assertATapGoesToThePage(middle);
        Report capture = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals("a capture on a failed session is refused, as it always was", "pictureError", capture.type);

        rig.stop();
        rig.expectNothing(300L);
        assertEquals("a stop reports nothing about the host", 3, rig.hostReports.size());
    }

    /**
     * None of these is a failed preview: a start whose call is rejected because the host went to
     * the background before the first frame, HOME and back, and a start that a camera switch
     * replaced. The session goes on, or comes back by itself, and keeps what it has of the host.
     */
    @Test
    public void hr06_aPauseBeforeTheFirstFrameHomeAndBackAndAStartReplacedByACameraSwitchReleaseNothing() {
        rig.onMain(() -> rig.activity.addPage());
        rig.holdStreaming.set(1);
        rig.start(config(false, true));
        rig.waitUntil("the first frame's report is held", SessionRig.READY_TIMEOUT_MS, () -> rig.heldStreaming.size() == 1);
        rig.pause();
        Report paused = rig.next(2_000L);
        assertEquals(rig.timeline(), "startError", paused.type);
        assertEquals(CameraXPreviewSession.ERROR_PAUSED_BEFORE_FIRST_FRAME, paused.detail);
        assertEquals("a pause is not a failed preview", 0, rig.hostReports.size());
        assertFalse(rig.snapshot().hostReleased);
        assertTrue("the container is what the start made it", rig.snapshot().containerClickable);

        rig.resume();
        rig.waitUntil("the preview comes by itself after the resume", SessionRig.READY_TIMEOUT_MS, () -> rig.session.snapshot().ready);
        assertEquals("and that is no recovery from a failure either", 0, rig.hostReports.size());
        float[] middle = middleOfTheRectangle();
        assertATapGoesToThePreview(middle);

        Snapshot ready = rig.snapshot();
        rig.pause();
        rig.resume();
        rig.awaitReadyAfter(ready.generation);
        assertEquals("HOME and back", 0, rig.hostReports.size());
        assertTrue(rig.snapshot().containerClickable);
        rig.stop();

        if (rig.lenses()[1] > 0) {
            final int held = rig.heldStreaming.size();
            rig.holdStreaming.set(1);
            rig.start(config(false, true));
            rig.waitUntil("the first frame's report is held", SessionRig.READY_TIMEOUT_MS, () -> rig.heldStreaming.size() == held + 1);
            // The bridge's gate refuses a flip before the preview is ready; the session, asked directly, replaces the start.
            rig.onMain(() -> rig.session.flip());
            Report replaced = rig.next(2_000L);
            assertEquals(rig.timeline(), "startError", replaced.type);
            assertEquals(CameraXPreviewSession.ERROR_REPLACED_BY_SWITCH, replaced.detail);
            assertEquals(rig.timeline(), "flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
            assertEquals("a start that a camera switch replaced is not a failed preview", 0, rig.hostReports.size());
            assertFalse(rig.snapshot().hostReleased);
            assertTrue(rig.snapshot().containerClickable);
            rig.stop();
        }
    }

    /** Seam: the camera's state is the test's, and becomes a critical error after the session has ended. */
    @Test
    public void hr07_aSessionThatWasStoppedOrDestroyedReportsNothingAboutTheHostWhateverItsCameraDoesLater() {
        for (boolean destroyed : new boolean[] { false, true }) {
            final MutableLiveData<CameraState> state = rig.callOnMain(() -> new MutableLiveData<CameraState>());
            rig.cameraStateOverride = state;
            rig.startAndAwaitReady(config(false, true));
            final CameraXPreviewSession ended = rig.session;
            if (destroyed) {
                rig.destroy();
            } else {
                rig.stop();
            }
            rig.onMain(() -> state.setValue(fatal(CameraState.ERROR_CAMERA_FATAL_ERROR)));
            rig.expectNothing(500L);
            assertEquals((destroyed ? "destroyed" : "stopped") + ": " + rig.hostReports, 0, rig.hostReports.size());
            assertFalse(rig.callOnMain(() -> ended.snapshot().hostReleased));
        }
    }

    /**
     * Seam: both use-case sets are refused at the bind - at the start, and again after HOME and
     * back. The second failure follows the first with no frame in between: the host has nothing
     * left to be given back, and nobody is told a second time.
     */
    @Test
    public void hr08_aPreviewThatFailsAgainBeforeItHasShownAFrameReleasesNothingASecondTimeAndComesBackOnce() {
        rig.onMain(() -> rig.activity.addPage());
        rig.failI0 = true;
        rig.failI1 = true;
        rig.start(config(false, true));
        Report report = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "startError", report.type);
        assertReleasedOnce(0, 0);
        float[] middle = middleOfTheRectangle();

        final Snapshot failed = rig.snapshot();
        rig.pause();
        rig.resume();
        rig.waitUntil("the session tried again and failed again", SessionRig.READY_TIMEOUT_MS, () -> {
            Snapshot now = rig.session.snapshot();
            return now.generation > failed.generation && now.failed;
        });
        rig.expectNothing(500L);
        assertEquals("one failure after the other, the host released once: " + rig.hostReports, 1, rig.hostReports.size());
        Snapshot failedAgain = rig.snapshot();
        assertTrue(failedAgain.hostReleased);
        assertFalse(failedAgain.containerClickable);
        assertATapGoesToThePage(middle);

        // HOME and back with a camera that can be bound: frames, and that is told once.
        rig.failI0 = false;
        rig.failI1 = false;
        rig.pause();
        rig.resume();
        Snapshot recovered = rig.awaitReadyAfter(failedAgain.generation);
        assertEquals(rig.hostReports.toString(), 2, rig.hostReports.size());
        assertEquals("previewRecovered", rig.hostReports.get(1).type);
        assertFalse(recovered.hostReleased);
        assertTrue(recovered.containerClickable);
        assertATapGoesToThePreview(middle);
        rig.stop();
        assertEquals(2, rig.hostReports.size());
    }
}
