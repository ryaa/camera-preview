package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.annotation.SuppressLint;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.Window;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.MeteringPoint;
import androidx.camera.core.TorchState;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.ahm.capacitor.camera.preview.CameraXPreviewSession.Snapshot;
import com.ahm.capacitor.camera.preview.SessionRig.Handling;
import com.ahm.capacitor.camera.preview.SessionRig.Picture;
import com.ahm.capacitor.camera.preview.SessionRig.Report;
import com.ahm.capacitor.camera.preview.SessionRig.TorchRequest;
import com.ahm.capacitor.camera.preview.SessionRig.ZoomRequest;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.MethodSorters;

/**
 * The controls of a running preview: flash and torch, opacity, pinch to zoom and tap to focus, and
 * where the preview sits among the host's views.
 *
 * <p>What a camera has decides what can be shown with it. The first test logs what this device's
 * cameras say about themselves, and the tests that need a real flash unit or a lens that zooms are
 * skipped, by name, where there is none. Everything about order - which answer settles which call,
 * what a late answer does, what waits for what - is shown with seams that stand in for the camera's
 * answer; each of those tests says which seam it uses. A call that resolves is never taken as proof
 * that light was emitted or that a lens moved: no emulator can show that.
 *
 * <p>Touches are real ones: they are injected into the system's input pipeline and reach the
 * session the way a finger's do, through the window.
 */
@RunWith(AndroidJUnit4.class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class CameraXControlsTest {

    private static final String LOG_TAG = "CameraXSessionTest";
    private static final PreviewGeometry.Request FULL = new PreviewGeometry.Request(0, 0, 0, 0, 0);
    /** A rectangle that starts neither at the left nor at the top and covers part of the parent. */
    private static final PreviewGeometry.Request OFFSET = new PreviewGeometry.Request(40, 100, 240, 320, 0);
    /** The BOSS811 preset: the whole width, no height given, a footer of 56 below the preview. */
    private static final PreviewGeometry.Request FOOTER = new PreviewGeometry.Request(0, 0, 0, 0, 56);
    private static final List<String> ALL_MODES = Arrays.asList("off", "auto", "on", "torch");
    private static final List<String> NO_MODES = Collections.emptyList();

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

    private static CameraXPreviewSession.Config config(
        boolean front,
        PreviewGeometry.Request rectangle,
        boolean toBack,
        boolean enableOpacity,
        boolean enableZoom
    ) {
        return new CameraXPreviewSession.Config(front, rectangle, false, true, toBack, enableOpacity, enableZoom);
    }

    // ------------------------------------------------------------------ what the device has, without any seam

    @Test
    public void ctl00_whatTheCamerasOfThisDeviceSayAboutFlashZoomAndFocus() throws Exception {
        int[] lenses = rig.lenses();
        for (boolean front : new boolean[] { false, true }) {
            if (lenses[front ? 1 : 0] == 0) {
                continue;
            }
            rig.startAndAwaitReady(config(front, FULL, false, false, true));
            Snapshot snapshot = rig.snapshot();
            Boolean unit = flashUnitOf(front);
            int[] view = rig.onScreen(rig.currentView);
            rig.tap(view[0] + view[2] / 2f, view[1] + view[3] / 2f);
            rig.waitUntil("the tap was seen", 2_000L, () -> rig.session.snapshot().focusRequests == 1);
            Snapshot tapped = rig.snapshot();
            Log.i(
                LOG_TAG,
                "CONTROLS ctl00 " +
                    (front ? "front" : "rear") +
                    ": flashUnit(camera2)=" +
                    unit +
                    " flashUnit(session)=" +
                    snapshot.flashUnit +
                    " modes=" +
                    rig.supportedFlashModes() +
                    " torchState=" +
                    snapshot.torchState +
                    " zoom=" +
                    snapshot.zoomRatio +
                    " range=" +
                    snapshot.zoomMin +
                    ".." +
                    snapshot.zoomMax +
                    " focusAtCentre=" +
                    tapped.focusOutcome +
                    " unsupported=" +
                    tapped.focusUnsupported
            );
            assertEquals("the session says what the camera says", unit, Boolean.valueOf(snapshot.flashUnit));
            assertEquals(snapshot.flashUnit ? ALL_MODES : NO_MODES, rig.supportedFlashModes());
            assertEquals("a session starts with the flash off", "off", snapshot.flashMode);
            assertEquals(ImageCapture.FLASH_MODE_OFF, snapshot.captureFlashMode);
            assertTrue(snapshot.zoomMin <= snapshot.zoomRatio && snapshot.zoomRatio <= snapshot.zoomMax);
            rig.stop();
        }
    }

    // ------------------------------------------------------------------ flash modes

    @Test
    public void fl01_theModesAreThoseOfTheLensInUseAndACameraSwitchStartsWithTheFlashOff() throws Exception {
        int[] lenses = rig.lenses();
        assumeTrue("this device has no rear camera", lenses[0] > 0);
        boolean rearUnit = Boolean.TRUE.equals(flashUnitOf(false));
        rig.startAndAwaitReady(config(false, FULL, false, false, false));
        assertEquals(rearUnit ? ALL_MODES : NO_MODES, rig.supportedFlashModes());
        if (rearUnit) {
            assertEquals("flash", rig.setFlashModeAndAwait("on").type);
            assertEquals("on", rig.snapshot().flashMode);
            assertEquals(ImageCapture.FLASH_MODE_ON, rig.snapshot().captureFlashMode);
        } else {
            assertRejectsEveryMode("the rear camera has no flash unit");
        }
        if (lenses[1] == 0) {
            return;
        }
        boolean frontUnit = Boolean.TRUE.equals(flashUnitOf(true));
        assertNull(rig.flip());
        // Between the two lenses the answer is already the one of the lens the switch goes to.
        assertEquals("asked while the switch is under way", frontUnit ? ALL_MODES : NO_MODES, rig.supportedFlashModes());
        assertEquals("flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
        Snapshot front = rig.snapshot();
        assertTrue(front.front);
        assertEquals("the other lens starts with the flash off", "off", front.flashMode);
        assertEquals(ImageCapture.FLASH_MODE_OFF, front.captureFlashMode);
        assertEquals(frontUnit, front.flashUnit);
        assertEquals(frontUnit ? ALL_MODES : NO_MODES, rig.supportedFlashModes());
        if (!frontUnit) {
            assertRejectsEveryMode("the front camera has no flash unit");
        }
        assertNull(rig.flip());
        assertEquals("flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
        Snapshot back = rig.snapshot();
        assertEquals("and back on the first lens nothing comes back by itself", "off", back.flashMode);
        assertEquals(ImageCapture.FLASH_MODE_OFF, back.captureFlashMode);
        assertEquals(rearUnit ? ALL_MODES : NO_MODES, rig.supportedFlashModes());
        Log.i(LOG_TAG, "CONTROLS fl01: rear flashUnit=" + rearUnit + " front flashUnit=" + frontUnit);
    }

    private void assertRejectsEveryMode(String label) {
        for (String mode : new String[] { "off", "auto", "on", "torch", "red-eye" }) {
            Report refused = rig.setFlashModeAndAwait(mode);
            assertEquals(label + ": " + mode, "flashError", refused.type);
            assertEquals(label, "Flash mode not recognised: " + mode, refused.detail);
        }
        assertEquals("off", rig.snapshot().flashMode);
        assertEquals(ImageCapture.FLASH_MODE_OFF, rig.snapshot().captureFlashMode);
        assertTrue(label + ": the camera was not asked for anything: " + rig.torchRequests, rig.torchRequests.isEmpty());
    }

    /** Seam: the lens is said to have a flash unit. A still mode is a setting of the still use case; no light is involved. */
    @Test
    public void fl02_aStillModeIsSetOnTheStillUseCaseAtOnceStaysAcrossARebindAndAPauseAndANewSessionStartsWithoutIt() throws Exception {
        rig.flashUnitOverride = true;
        rig.startAndAwaitReady(config(false, FULL, false, false, false));
        String[] modes = { "auto", "on", "off", "auto" };
        int[] expected = {
            ImageCapture.FLASH_MODE_AUTO,
            ImageCapture.FLASH_MODE_ON,
            ImageCapture.FLASH_MODE_OFF,
            ImageCapture.FLASH_MODE_AUTO
        };
        for (int index = 0; index < modes.length; index++) {
            assertEquals(modes[index], "flash", rig.setFlashModeAndAwait(modes[index]).type);
            Snapshot snapshot = rig.snapshot();
            assertEquals(modes[index], snapshot.flashMode);
            assertEquals(modes[index], expected[index], snapshot.captureFlashMode);
        }
        assertEquals("the same mode again resolves and changes nothing", "flash", rig.setFlashModeAndAwait("auto").type);
        assertTrue("no still mode asks the camera for the torch: " + rig.torchRequests, rig.torchRequests.isEmpty());

        for (String unknown : new String[] { "red-eye", "strobe", "ON", " on", "flash" }) {
            Report refused = rig.setFlashModeAndAwait(unknown);
            assertEquals(unknown, "flashError", refused.type);
            assertEquals("Flash mode not recognised: " + unknown, refused.detail);
        }
        assertEquals("auto", rig.snapshot().flashMode);

        Snapshot before = rig.snapshot();
        rig.rotationOverride = before.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        Snapshot rebound = rig.awaitReadyAfter(before.generation);
        assertEquals("the still use case of the new generation has the mode", ImageCapture.FLASH_MODE_AUTO, rebound.captureFlashMode);
        assertEquals("auto", rebound.flashMode);

        rig.pause();
        rig.resume();
        Snapshot resumed = rig.awaitReadyAfter(rebound.generation);
        assertEquals(ImageCapture.FLASH_MODE_AUTO, resumed.captureFlashMode);
        assertEquals("auto", resumed.flashMode);

        rig.stop();
        rig.startAndAwaitReady(config(false, FULL, false, false, false));
        assertEquals("a new session starts with the flash off", "off", rig.snapshot().flashMode);
        assertEquals(ImageCapture.FLASH_MODE_OFF, rig.snapshot().captureFlashMode);
        assertEquals("one outcome per call", modes.length + 1 + 5, rig.flashReports.size());
    }

    /** No seam: the camera's own torch. Skipped on a device whose rear camera has no flash unit. */
    @Test
    public void fl03_theTorchOfARealCameraIsLitWhenTheCallResolvesComesBackAfterARebindAndAResumeAndGoesOutWithTheMode() throws Exception {
        assumeTrue("the rear camera of this device has no flash unit", Boolean.TRUE.equals(flashUnitOf(false)));
        rig.startAndAwaitReady(config(false, FULL, false, false, false));
        assertEquals(TorchState.OFF, rig.snapshot().torchState);

        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        Snapshot lit = rig.snapshot();
        assertEquals("torch", lit.flashMode);
        assertEquals("the camera reports its torch on when the call has resolved", TorchState.ON, lit.torchState);
        assertEquals("with the torch lit the still is not flashed on top", ImageCapture.FLASH_MODE_OFF, lit.captureFlashMode);

        Report picture = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals(rig.timeline(), "picture", picture.type);
        assertEquals("the torch stays lit through a still", TorchState.ON, rig.snapshot().torchState);

        rig.rotationOverride = lit.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        Snapshot rebound = rig.awaitReadyAfter(lit.generation);
        rig.waitUntil("the torch is lit again on the new generation", 4_000L, () -> rig.session.snapshot().torchState == TorchState.ON);
        assertTrue(rig.timeline(), rig.indexOfStep("torch restored on g" + rebound.generation, 0) >= 0);
        assertEquals("torch", rig.snapshot().flashMode);

        rig.pause();
        rig.resume();
        Snapshot resumed = rig.awaitReadyAfter(rebound.generation);
        rig.waitUntil("the torch is lit again after a resume", 4_000L, () -> rig.session.snapshot().torchState == TorchState.ON);
        assertTrue(rig.timeline(), rig.indexOfStep("torch restored on g" + resumed.generation, 0) >= 0);

        assertEquals("flash", rig.setFlashModeAndAwait("on").type);
        Snapshot on = rig.snapshot();
        assertEquals("on", on.flashMode);
        assertEquals("the torch is out when the call that leaves it has resolved", TorchState.OFF, on.torchState);
        assertEquals(ImageCapture.FLASH_MODE_ON, on.captureFlashMode);
        // A still with the flash asked for, and one with the flash left to the camera: both are
        // delivered. Whether light was emitted is not something this can show.
        assertEquals(rig.timeline(), "picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals("flash", rig.setFlashModeAndAwait("auto").type);
        assertEquals(ImageCapture.FLASH_MODE_AUTO, rig.snapshot().captureFlashMode);
        assertEquals(rig.timeline(), "picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals(TorchState.OFF, rig.snapshot().torchState);

        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        assertEquals(TorchState.ON, rig.snapshot().torchState);
        assertEquals("flash", rig.setFlashModeAndAwait("off").type);
        assertEquals(TorchState.OFF, rig.snapshot().torchState);
        assertEquals("off", rig.snapshot().flashMode);

        // A camera switch with the torch lit: nothing is lit on the way back.
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        if (rig.lenses()[1] > 0) {
            assertNull(rig.flip());
            assertEquals("flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
            assertEquals("off", rig.snapshot().flashMode);
            assertNull(rig.flip());
            assertEquals("flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
            SystemClock.sleep(500L);
            assertEquals("off", rig.snapshot().flashMode);
            assertEquals("nothing relights the torch of a lens that was left", TorchState.OFF, rig.snapshot().torchState);
            assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        }
        int requests = rig.torchRequests.size();
        rig.stop();
        assertTrue("a stop asks for the torch to be put out: " + rig.torchRequests, rig.torchRequests.size() > requests);
        assertFalse(rig.torchRequests.get(rig.torchRequests.size() - 1).on);
        Log.i(LOG_TAG, "CONTROLS fl03: torch requests to the camera " + rig.torchRequests);
    }

    /** Seam: the lens is said to have no flash unit. */
    @Test
    public void fl04_aLensWithoutAFlashUnitHasNoModesAndRejectsEveryRequestWithoutAskingTheCamera() throws Exception {
        rig.flashUnitOverride = false;
        rig.startAndAwaitReady(config(false, FULL, false, false, false));
        assertEquals(NO_MODES, rig.supportedFlashModes());
        assertFalse(rig.snapshot().flashUnit);
        assertRejectsEveryMode("a lens without a flash unit");
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
    }

    /** Seam: the torch requests are answered by the test - with a failure, then with success. */
    @Test
    public void fl05_aTorchTheCameraRefusesRejectsTheCallLeavesTheModeAndNothingLitAndTheNextCallWorks() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.FAIL;
        rig.startAndAwaitReady(config(false, FULL, false, false, false));
        assertEquals("flash", rig.setFlashModeAndAwait("on").type);

        Report refused = rig.setFlashModeAndAwait("torch");
        assertEquals("flashError", refused.type);
        assertTrue(refused.detail, refused.detail.startsWith("failed to set flash mode: "));
        Snapshot after = rig.snapshot();
        assertEquals("the mode is what it was", "on", after.flashMode);
        assertEquals(ImageCapture.FLASH_MODE_ON, after.captureFlashMode);
        assertFalse(after.flashChangePending);
        assertEquals("the request, and one to make sure nothing stays lit: " + rig.torchRequests, 2, rig.torchRequests.size());
        assertTrue(rig.torchRequests.get(0).on);
        assertFalse(rig.torchRequests.get(1).on);
        rig.assertNoFlashOutcomeWithin(400L);

        rig.torchHandling = Handling.SUCCEED;
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        assertEquals("torch", rig.snapshot().flashMode);
        assertEquals(ImageCapture.FLASH_MODE_OFF, rig.snapshot().captureFlashMode);

        // Leaving the torch fails: it is still the mode, and it can be left again.
        rig.torchHandling = Handling.FAIL;
        Report stuck = rig.setFlashModeAndAwait("off");
        assertEquals("flashError", stuck.type);
        assertEquals("torch", rig.snapshot().flashMode);
        rig.torchHandling = Handling.SUCCEED;
        assertEquals("flash", rig.setFlashModeAndAwait("off").type);
        assertEquals("off", rig.snapshot().flashMode);
        assertEquals("one outcome per call", 5, rig.flashReports.size());
    }

    /** Seam: the torch request is held by the test and answered when the test says so. */
    @Test
    public void fl06_whileTheCameraHasNotAnsweredEveryOtherRequestIsRefusedAndTheAnswerSettlesTheFirstCallOnce() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.HOLD;
        rig.startAndAwaitReady(config(false, FULL, false, false, false));

        rig.setFlashMode("torch");
        rig.waitUntil("the camera was asked", 2_000L, () -> rig.torchRequests.size() == 1);
        assertTrue(rig.snapshot().flashChangePending);
        assertEquals("not the mode before the camera says so", "off", rig.snapshot().flashMode);
        rig.assertNoFlashOutcomeWithin(300L);

        for (String second : new String[] { "on", "off", "auto", "torch" }) {
            Report refused = rig.setFlashModeAndAwait(second);
            assertEquals(second, "flashError", refused.type);
            assertEquals(second, "A flash mode change is already in progress", refused.detail);
        }
        assertEquals("Flash mode not recognised: strobe", rig.setFlashModeAndAwait("strobe").detail);
        assertEquals("nothing else was asked of the camera: " + rig.torchRequests, 1, rig.torchRequests.size());

        rig.torchRequests.get(0).answer.succeed(null);
        assertEquals("flash", rig.nextFlash(2_000L).type);
        assertEquals("torch", rig.snapshot().flashMode);
        assertFalse(rig.snapshot().flashChangePending);
        rig.assertNoFlashOutcomeWithin(400L);
        assertEquals("one outcome per call", 6, rig.flashReports.size());
    }

    private enum Interruption {
        FLIP,
        PAUSE,
        REBIND,
        DESTROY,
        STOP,
        FAILURE
    }

    /** Seam: the torch request is held, and answered only after the session has moved on. */
    private void aTorchAnswerThatComesAfter(Interruption interruption, String expected) throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.HOLD;
        rig.startAndAwaitReady(config(false, FULL, false, false, false));
        assertEquals("flash", rig.setFlashModeAndAwait("auto").type);
        rig.setFlashMode("torch");
        rig.waitUntil("the camera was asked", 2_000L, () -> rig.torchRequests.size() == 1);
        TorchRequest held = rig.torchRequests.get(0);
        Snapshot before = rig.snapshot();
        // Whatever the session asks from here on is answered at once and recorded.
        rig.torchHandling = Handling.SUCCEED;

        boolean alive = true;
        switch (interruption) {
            case FLIP:
                assumeTrue("this device has one camera", rig.lenses()[1] > 0);
                assertNull(rig.flip());
                break;
            case PAUSE:
                rig.pause();
                break;
            case REBIND:
                rig.rotationOverride = before.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
                rig.onMain(() -> rig.session.requestGeometryCheck());
                break;
            case DESTROY:
                rig.destroy();
                alive = false;
                break;
            case STOP:
                rig.stop();
                alive = false;
                break;
            default:
                // A camera that reports a fatal error.
                androidx.lifecycle.MutableLiveData<androidx.camera.core.CameraState> state = new androidx.lifecycle.MutableLiveData<>();
                rig.cameraStateOverride = state;
                rig.stop();
                rig.torchRequests.clear();
                rig.flashReports.clear();
                rig.torchHandling = Handling.HOLD;
                rig.startAndAwaitReady(config(false, FULL, false, false, false));
                rig.setFlashMode("torch");
                rig.waitUntil("the camera was asked", 2_000L, () -> rig.torchRequests.size() == 1);
                held = rig.torchRequests.get(0);
                rig.torchHandling = Handling.SUCCEED;
                rig.onMain(() ->
                    state.setValue(
                        androidx.camera.core.CameraState.create(
                            androidx.camera.core.CameraState.Type.CLOSING,
                            androidx.camera.core.CameraState.StateError.create(androidx.camera.core.CameraState.ERROR_CAMERA_FATAL_ERROR)
                        )
                    )
                );
                break;
        }
        if (expected != null) {
            Report told = rig.nextFlash(2_000L);
            assertEquals(interruption + ": " + told, "flashError", told.type);
            assertEquals(interruption.toString(), expected, told.detail);
        } else {
            // A stop answers the call in the bridge, before it closes the session.
            rig.assertNoFlashOutcomeWithin(300L);
        }

        held.answer.succeed(null);
        rig.assertNoFlashOutcomeWithin(500L);

        if (alive && interruption != Interruption.FAILURE) {
            if (interruption == Interruption.PAUSE) {
                rig.resume();
            }
            if (interruption == Interruption.FLIP) {
                assertEquals("flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
            } else {
                rig.awaitReadyAfter(before.generation);
            }
            SystemClock.sleep(300L);
            Snapshot after = rig.snapshot();
            assertEquals(
                interruption + ": the mode is the one before the request that was interrupted, or off on another lens",
                interruption == Interruption.FLIP ? "off" : "auto",
                after.flashMode
            );
            assertFalse(after.flashChangePending);
        }
        for (int index = 1; index < rig.torchRequests.size(); index++) {
            assertFalse(
                interruption + ": nothing lights the torch after the interruption: " + rig.torchRequests,
                rig.torchRequests.get(index).on
            );
        }
        assertTrue(
            interruption + ": the torch that may have been lit is asked to go out: " + rig.torchRequests,
            rig.torchRequests.size() >= 2 || interruption == Interruption.FAILURE
        );
    }

    @Test
    public void fl07_aCameraSwitchDuringATorchRequestRejectsItOnceAndTheLateAnswerLightsNothing() throws Exception {
        aTorchAnswerThatComesAfter(Interruption.FLIP, CameraXPreviewSession.ERROR_SWITCHED_BEFORE_FLASH);
    }

    @Test
    public void fl07_aPauseDuringATorchRequestRejectsItOnceAndTheLateAnswerLightsNothing() throws Exception {
        aTorchAnswerThatComesAfter(Interruption.PAUSE, CameraXPreviewSession.ERROR_PAUSED_BEFORE_FLASH);
    }

    @Test
    public void fl07_aRebindDuringATorchRequestRejectsItOnceAndTheLateAnswerLightsNothing() throws Exception {
        aTorchAnswerThatComesAfter(Interruption.REBIND, CameraXPreviewSession.ERROR_RESTARTED_BEFORE_FLASH);
    }

    @Test
    public void fl07_aDestroyedHostDuringATorchRequestRejectsItOnceAndTheLateAnswerDoesNothing() throws Exception {
        aTorchAnswerThatComesAfter(Interruption.DESTROY, CameraXPreviewSession.ERROR_DESTROYED_BEFORE_FLASH);
    }

    @Test
    public void fl07_aStopDuringATorchRequestLeavesTheAnswerToTheBridgeAndTheLateAnswerDoesNothing() throws Exception {
        aTorchAnswerThatComesAfter(Interruption.STOP, null);
    }

    @Test
    public void fl07_aCameraFailureDuringATorchRequestRejectsItOnceAndTheLateAnswerDoesNothing() throws Exception {
        aTorchAnswerThatComesAfter(Interruption.FAILURE, CameraXPreviewSession.ERROR_FAILED_BEFORE_FLASH);
    }

    /** Seams: the torch request is never answered, and the wait for it is 400 ms instead of 5 s. */
    @Test
    public void fl08_aTorchRequestTheCameraNeverAnswersIsRejectedWhenItsBoundedWaitRunsOut() throws Exception {
        assertEquals("the wait of a real session", 5_000L, CameraXPreviewSession.FLASH_CHANGE_TIMEOUT_MS);
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.HOLD;
        rig.flashTimeoutMs = 400L;
        rig.startAndAwaitReady(config(false, FULL, false, false, false));

        long asked = SystemClock.uptimeMillis();
        rig.setFlashMode("torch");
        Report timedOut = rig.nextFlash(3_000L);
        assertEquals("flashError", timedOut.type);
        assertEquals("failed to set flash mode: the camera did not confirm the change within 400ms", timedOut.detail);
        long waited = timedOut.atMs - asked;
        assertTrue("not before the bound: " + waited, waited >= 400L);
        assertTrue("and not long after it: " + waited, waited < 2_000L);
        assertEquals("off", rig.snapshot().flashMode);
        assertEquals("the request, and one to put out what may have been lit: " + rig.torchRequests, 2, rig.torchRequests.size());
        assertFalse(rig.torchRequests.get(1).on);

        rig.torchRequests.get(0).answer.succeed(null);
        rig.assertNoFlashOutcomeWithin(500L);
        assertEquals("a late answer does not make it the mode", "off", rig.snapshot().flashMode);

        rig.torchHandling = Handling.SUCCEED;
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
    }

    /** Seam: the torch request is held. The capture is a real one. */
    private void aCaptureDuringATorchRequestWaitsForTheAnswer(boolean torchSucceeds) throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.HOLD;
        rig.startAndAwaitReady(config(false, FULL, false, false, false));
        rig.setFlashMode("torch");
        rig.waitUntil("the camera was asked", 2_000L, () -> rig.torchRequests.size() == 1);

        rig.capture(StillCaptureOptions.of(null, null, null));
        rig.waitUntil("the capture waits", 2_000L, () -> rig.session.snapshot().captureWaitsForFlash);
        rig.expectNothing(600L);
        assertNotNull("a camera switch is refused while a capture waits", rig.flip());
        rig.capture(StillCaptureOptions.of(null, null, null));
        Report second = rig.next(2_000L);
        assertEquals("pictureError", second.type);
        assertEquals(CaptureCoordinator.ERROR_CAPTURE_IN_PROGRESS, second.detail);

        rig.torchHandling = Handling.SUCCEED;
        if (torchSucceeds) {
            rig.torchRequests.get(0).answer.succeed(null);
        } else {
            rig.torchRequests.get(0).answer.fail(new IllegalStateException("no torch today"));
        }
        Report flash = rig.nextFlash(2_000L);
        assertEquals(torchSucceeds ? "flash" : "flashError", flash.type);
        Report picture = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "picture", picture.type);
        assertTrue("the flash call is answered before the picture is taken", flash.atMs <= picture.atMs);
        assertEquals(torchSucceeds ? "torch" : "off", rig.snapshot().flashMode);
        assertFalse(rig.snapshot().captureWaitsForFlash);
        assertTrue(rig.timeline(), rig.indexOfStep("capture continues after the flash mode change", 0) >= 0);
        rig.expectNothing(400L);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
    }

    @Test
    public void fl09_aCaptureAskedForDuringATorchRequestWaitsForTheAnswerAndIsThenTaken() throws Exception {
        aCaptureDuringATorchRequestWaitsForTheAnswer(true);
    }

    @Test
    public void fl09_theSameWhenTheTorchRequestFailsThePictureIsTakenWithTheModeThatIsInForce() throws Exception {
        aCaptureDuringATorchRequestWaitsForTheAnswer(false);
    }

    /** Seams: the capture is held on its way by the test; the lens is said to have a flash unit; torch requests are answered at once. */
    @Test
    public void fl10_whileAStillIsBeingTakenTheModeCannotBeChangedAndAskingForTheModeInForceResolves() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        rig.startAndAwaitReady(config(false, FULL, false, false, false));
        assertEquals("flash", rig.setFlashModeAndAwait("auto").type);

        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        rig.atSourceJpeg = () -> {
            reached.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        };
        rig.capture(StillCaptureOptions.of(null, null, null));
        assertTrue("the capture is under way", reached.await(10, TimeUnit.SECONDS));
        rig.atSourceJpeg = null;

        assertEquals("the mode in force", "flash", rig.setFlashModeAndAwait("auto").type);
        for (String other : new String[] { "off", "on", "torch" }) {
            Report refused = rig.setFlashModeAndAwait(other);
            assertEquals(other, "flashError", refused.type);
            assertEquals(other, "flash mode cannot be changed while a capture is in progress", refused.detail);
        }
        assertEquals("auto", rig.snapshot().flashMode);
        assertEquals(ImageCapture.FLASH_MODE_AUTO, rig.snapshot().captureFlashMode);
        assertTrue("the camera was asked for nothing: " + rig.torchRequests, rig.torchRequests.isEmpty());

        release.countDown();
        assertEquals("picture", rig.next(SessionRig.READY_TIMEOUT_MS).type);
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        assertEquals("torch", rig.snapshot().flashMode);
    }

    // ------------------------------------------------------------------ a parked capture and the controls of its generation

    /**
     * Seams: the session starts on the smallest still stream, so that a larger one exists to move
     * to; the lens is said to have a flash unit and to zoom; torch and zoom requests are answered
     * by the test, those of the new generation when the test says so.
     */
    @Test
    public void fl11_aCaptureThatWaitsForALargerStillStreamIsNotTakenBeforeTorchAndZoomAreBackOnIt() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        aLensThatZooms();
        Snapshot started = startOnTheSmallestStillStream(config(false, FULL, false, false, true));
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        pinchOnThePreview(200f, 360f);
        rig.waitUntil("the pinch asked for a zoom ratio", 2_000L, () -> !rig.zoomRequests.isEmpty());
        float remembered = rig.snapshot().zoomRemembered;
        assertTrue("zoomed in: " + remembered, remembered > started.zoomMin + 0.2f);

        int torchBefore = rig.torchRequests.size();
        int zoomBefore = rig.zoomRequests.size();
        long shutterBefore = rig.snapshot().shutterCalls;
        rig.torchHandling = Handling.HOLD;
        rig.zoomHandling = Handling.HOLD;
        int[] box = requestBeyond(started);
        long asked = SystemClock.uptimeMillis();
        rig.capture(StillCaptureOptions.of(null, box[0], box[1]));
        final Snapshot next = rig.awaitReadyAfter(started.generation);
        assertEquals(GenerationEvidence.Reason.STILL_STREAM, next.reason);

        rig.waitUntil(
            "torch and zoom were asked of the new generation",
            2_000L,
            () -> rig.torchRequests.size() == torchBefore + 1 && rig.zoomRequests.size() == zoomBefore + 1
        );
        TorchRequest torch = rig.torchRequests.get(torchBefore);
        ZoomRequest zoom = rig.zoomRequests.get(zoomBefore);
        assertTrue(torch.on);
        assertEquals("the ratio of the generation before", remembered, zoom.ratio, 0.001f);
        assertTrue("the new generation shows frames", rig.ready());
        Snapshot waiting = rig.snapshot();
        assertTrue(waiting.captureParked);
        assertTrue(waiting.controlsRestoring);
        assertEquals("the torch is the mode the session selected", "torch", waiting.flashMode);
        assertEquals("and this camera has not confirmed it yet", "RESTORING", waiting.torchLight);
        rig.expectNothing(700L);
        assertEquals("no shutter while it waits", shutterBefore, rig.snapshot().shutterCalls);
        assertTrue(rig.timeline(), rig.indexOfStep("capture on g" + next.generation + " waits for the zoom torch to be restored", 0) >= 0);

        zoom.answer.succeed(null);
        rig.expectNothing(500L);
        assertTrue("still waiting for the torch", rig.snapshot().captureParked);

        torch.answer.succeed(null);
        Report picture = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "picture", picture.type);
        assertTrue(
            "within the bound it was given when it was accepted",
            picture.atMs - asked < GenerationEvidence.PREVIEW_READY_TIMEOUT_MS
        );
        int zoomRestored = rig.indexOfStep("zoom restored on g" + next.generation, 0);
        int torchRestored = rig.indexOfStep("torch restored on g" + next.generation, 0);
        int resumed = rig.indexOfStep("capture resumed on g" + next.generation, 0);
        assertTrue(rig.timeline(), zoomRestored >= 0 && torchRestored > zoomRestored && resumed > torchRestored);
        assertEquals("torch", rig.snapshot().flashMode);
        assertEquals("CONFIRMED", rig.snapshot().torchLight);
        assertFalse(rig.snapshot().controlsRestoring);
        assertEquals("one shutter call for the one picture", shutterBefore + 1, rig.snapshot().shutterCalls);
    }

    /**
     * Seams: as above; the zoom request of the new generation succeeds and its torch request then
     * fails. The picture was asked for in the light of a torch the session had confirmed: it is not
     * taken without it.
     */
    @Test
    public void fl11_aCaptureWhoseTorchCannotBeLitAgainOnTheLargerStreamIsRejectedOnceWithoutAShutterCallAndARetryWorks() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        aLensThatZooms();
        Snapshot started = startOnTheSmallestStillStream(config(false, FULL, false, false, true));
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        pinchOnThePreview(200f, 360f);
        rig.waitUntil("the pinch asked for a zoom ratio", 2_000L, () -> !rig.zoomRequests.isEmpty());

        int torchBefore = rig.torchRequests.size();
        int zoomBefore = rig.zoomRequests.size();
        long shutterBefore = rig.snapshot().shutterCalls;
        List<String> filesBefore = rig.pluginFiles();
        rig.torchHandling = Handling.HOLD;
        rig.zoomHandling = Handling.HOLD;
        int[] box = requestBeyond(started);
        long asked = SystemClock.uptimeMillis();
        rig.capture(StillCaptureOptions.of(null, box[0], box[1]));
        final Snapshot next = rig.awaitReadyAfter(started.generation);
        rig.waitUntil(
            "torch and zoom were asked of the new generation",
            2_000L,
            () -> rig.torchRequests.size() == torchBefore + 1 && rig.zoomRequests.size() == zoomBefore + 1
        );
        TorchRequest torch = rig.torchRequests.get(torchBefore);
        ZoomRequest zoom = rig.zoomRequests.get(zoomBefore);

        zoom.answer.succeed(null);
        rig.expectNothing(400L);
        assertTrue("still waiting for the torch", rig.snapshot().captureParked);

        // Whatever the session asks of the camera from here on is answered at once and recorded.
        rig.torchHandling = Handling.SUCCEED;
        rig.zoomHandling = Handling.SUCCEED;
        torch.answer.fail(new IllegalStateException("no torch today"));
        Report refused = rig.next(3_000L);
        assertEquals(rig.timeline(), "pictureError", refused.type);
        assertEquals(CameraXPreviewSession.ERROR_TORCH_NOT_RESTORED, refused.detail);
        assertTrue(
            "well inside the bound it was given: " + (refused.atMs - asked),
            refused.atMs - asked < GenerationEvidence.PREVIEW_READY_TIMEOUT_MS
        );
        rig.expectNothing(700L);
        rig.assertNoFlashOutcomeWithin(100L);

        Snapshot after = rig.snapshot();
        assertEquals("the shutter was not pressed for it", shutterBefore, after.shutterCalls);
        assertEquals("and nothing was written", filesBefore, rig.pluginFiles());
        assertFalse(after.captureParked);
        assertFalse(after.controlsRestoring);
        assertEquals("the mode says what is the case", "off", after.flashMode);
        assertEquals(ImageCapture.FLASH_MODE_OFF, after.captureFlashMode);
        assertEquals("UNCONFIRMED", after.torchLight);
        assertEquals("the new generation stays, and the session is usable", next.generation, after.generation);
        assertTrue(after.ready);
        assertFalse("what may have been lit is asked to go out: " + rig.torchRequests, rig.lastTorchRequest().on);
        assertTrue(rig.timeline(), rig.indexOfStep("zoom restored on g" + next.generation, 0) >= 0);
        assertTrue(rig.timeline(), rig.indexOfStep("torch not restored on g" + next.generation, 0) >= 0);
        assertTrue(rig.timeline(), rig.indexOfStep("capture resumed on g" + next.generation, 0) < 0);

        // The explicit retry: the same request, taken with the mode that is in force now.
        Report retried = rig.captureAndAwait(StillCaptureOptions.of(null, box[0], box[1]));
        assertEquals(rig.timeline(), "picture", retried.type);
        assertEquals("one shutter call, for the retry", shutterBefore + 1, rig.snapshot().shutterCalls);
        assertEquals("on the generation that is there", next.generation, rig.snapshot().generation);
        // And the torch can be asked for again.
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        assertEquals("torch", rig.snapshot().flashMode);
        assertEquals("CONFIRMED", rig.snapshot().torchLight);
    }

    /** Seams: as above; the zoom request of the new generation fails. */
    @Test
    public void fl12_aCaptureWhoseZoomCannotBeRestoredOnTheLargerStreamIsRejectedOnceAndTheSessionStaysUsable() throws Exception {
        aLensThatZooms();
        Snapshot started = startOnTheSmallestStillStream(config(false, FULL, false, false, true));
        pinchOnThePreview(200f, 360f);
        rig.waitUntil("the pinch asked for a zoom ratio", 2_000L, () -> !rig.zoomRequests.isEmpty());

        rig.zoomHandling = Handling.FAIL;
        long shutterBefore = rig.snapshot().shutterCalls;
        int[] box = requestBeyond(started);
        rig.capture(StillCaptureOptions.of(null, box[0], box[1]));
        Report refused = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "pictureError", refused.type);
        assertEquals(CameraXPreviewSession.ERROR_ZOOM_NOT_RESTORED, refused.detail);
        rig.expectNothing(500L);

        Snapshot after = rig.snapshot();
        assertFalse(after.captureParked);
        assertEquals("the shutter was not pressed for it", shutterBefore, after.shutterCalls);
        assertEquals("what is remembered is what is in force", after.zoomRatio, after.zoomRemembered, 0.001f);
        rig.zoomHandling = Handling.CAMERA;
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
    }

    /**
     * Seams: as above; the zoom request of the new generation is never answered, and the bound of
     * the restoration itself (5 s from the first frame) is put out of the way, so that what ends
     * the wait is the bound the call was given when it was accepted. Takes the 10 s of that bound.
     */
    @Test
    public void fl13_aCaptureWhoseControlsAreNeverAnsweredIsRejectedAtTheBoundItWasGivenWhenItWasAccepted() throws Exception {
        rig.controlsRestoreTimeoutMs = 30_000L;
        aLensThatZooms();
        Snapshot started = startOnTheSmallestStillStream(config(false, FULL, false, false, true));
        pinchOnThePreview(200f, 360f);
        rig.waitUntil("the pinch asked for a zoom ratio", 2_000L, () -> !rig.zoomRequests.isEmpty());

        rig.zoomHandling = Handling.HOLD;
        long shutterBefore = rig.snapshot().shutterCalls;
        int[] box = requestBeyond(started);
        long asked = SystemClock.uptimeMillis();
        rig.capture(StillCaptureOptions.of(null, box[0], box[1]));
        Snapshot next = rig.awaitReadyAfter(started.generation);
        assertTrue(next.captureParked);
        Report refused = rig.next(GenerationEvidence.PREVIEW_READY_TIMEOUT_MS + 3_000L);
        assertEquals(rig.timeline(), "pictureError", refused.type);
        assertEquals(CameraXPreviewSession.ERROR_FAILED_BEFORE_CAPTURE, refused.detail);
        long waited = refused.atMs - asked;
        assertTrue("not before the bound: " + waited, waited >= GenerationEvidence.PREVIEW_READY_TIMEOUT_MS);
        assertTrue("and at it, not at a later one: " + waited, waited < GenerationEvidence.PREVIEW_READY_TIMEOUT_MS + 1_500L);

        // The answer that comes after it takes no picture.
        rig.zoomRequests.get(rig.zoomRequests.size() - 1).answer.succeed(null);
        rig.expectNothing(600L);
        assertEquals("the shutter was never pressed for it", shutterBefore, rig.snapshot().shutterCalls);
    }

    // ------------------------------------------------------------------ a camera that is bound again, and what it is brought back to

    /** When the rebind of {@link #aTorchThatIsBeingLitAgain} or {@link #aZoomThatIsBeingBroughtBack} was asked for, and when its generation was seen ready. */
    private long reboundAskedAtMs;
    private long reboundSeenAtMs;

    /** A turn of the display: the camera is bound again for a new view port. */
    private void turn(Snapshot before) {
        rig.rotationOverride = before.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
        rig.onMain(() -> rig.session.requestGeometryCheck());
    }

    /**
     * Seams: the lens is said to have a flash unit; torch requests are answered by the test. The
     * torch is lit and confirmed, then the camera is bound again - by a turn, or by a pause and a
     * resume - and the request that would light it again is held.
     *
     * @return the snapshot of the new generation, which shows frames
     */
    private Snapshot aTorchThatIsBeingLitAgain(boolean byResume, CameraXPreviewSession.Config config) {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        rig.startAndAwaitReady(config);
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        Snapshot before = rig.snapshot();
        assertEquals("CONFIRMED", before.torchLight);
        rig.torchHandling = Handling.HOLD;
        reboundAskedAtMs = SystemClock.uptimeMillis();
        if (byResume) {
            rig.pause();
            rig.resume();
        } else {
            turn(before);
        }
        Snapshot next = rig.awaitReadyAfter(before.generation);
        reboundSeenAtMs = SystemClock.uptimeMillis();
        rig.waitUntil("the new generation was asked to light the torch again", 2_000L, () -> {
            TorchRequest last = rig.lastTorchRequest();
            return last != null && last.on && last.answer != null && rig.session.snapshot().controlsRestoring;
        });
        Snapshot restoring = rig.snapshot();
        assertEquals("the torch is the mode the session selected", "torch", restoring.flashMode);
        assertEquals("and the camera that is bound now has not confirmed it", "RESTORING", restoring.torchLight);
        assertFalse("a restoration is nobody's call", restoring.flashChangePending);
        assertTrue(rig.timeline(), rig.indexOfStep("torch restore requested on g" + next.generation, 0) >= 0);
        return next;
    }

    /**
     * Seams: the request that would light the torch again is never answered, and the wait for it
     * is 1.5 s from the first frame instead of 5 s.
     */
    @Test
    public void fl14_aTorchTheCameraNeverLightsAgainAfterATurnEndsAtItsBoundAndWhatTheCameraSaysLaterCountsForNothing() throws Exception {
        assertEquals("the wait of a real session", 5_000L, CameraXPreviewSession.CONTROLS_RESTORE_TIMEOUT_MS);
        rig.controlsRestoreTimeoutMs = 1_500L;
        final Snapshot next = aTorchThatIsBeingLitAgain(false, config(false, FULL, false, false, false));
        final TorchRequest restore = rig.lastTorchRequest();
        final int asked = rig.torchRequests.size();

        // A torch call now is not answered from the mode. It waits for the restoration.
        rig.setFlashMode("torch");
        rig.assertNoFlashOutcomeWithin(250L);
        assertTrue(rig.snapshot().flashChangePending);
        assertEquals("the camera is not asked a second time: " + rig.torchRequests, asked, rig.torchRequests.size());
        // A repeated call and a conflicting one are told the truth: a change is under way.
        for (String second : new String[] { "torch", "off", "auto" }) {
            Report refused = rig.setFlashModeAndAwait(second);
            assertEquals(second, "flashError", refused.type);
            assertEquals(second, "A flash mode change is already in progress", refused.detail);
        }

        Report timedOut = rig.nextFlash(5_000L);
        assertEquals("flashError", timedOut.type);
        assertEquals("failed to set flash mode: the camera did not answer within 1500ms", timedOut.detail);
        assertTrue("not before the bound: " + (timedOut.atMs - reboundAskedAtMs), timedOut.atMs - reboundAskedAtMs >= 1_500L);
        assertTrue("and not long after it: " + (timedOut.atMs - reboundSeenAtMs), timedOut.atMs - reboundSeenAtMs < 1_500L + 1_500L);
        rig.assertNoFlashOutcomeWithin(300L);

        Snapshot after = rig.snapshot();
        assertEquals("a torch that is not lit is not the mode", "off", after.flashMode);
        assertEquals("UNCONFIRMED", after.torchLight);
        assertFalse(after.flashChangePending);
        assertFalse(after.controlsRestoring);
        assertEquals(
            "one request more - what may yet be lit is asked to go out: " + rig.torchRequests,
            asked + 1,
            rig.torchRequests.size()
        );
        assertFalse(rig.lastTorchRequest().on);
        assertTrue(rig.timeline(), rig.indexOfStep("torch not restored on g" + next.generation, 0) >= 0);

        // The camera lights it after all. Nobody is told, and nothing is confirmed by it.
        restore.answer.succeed(null);
        rig.assertNoFlashOutcomeWithin(500L);
        assertEquals("off", rig.snapshot().flashMode);
        assertEquals("UNCONFIRMED", rig.snapshot().torchLight);
        assertTrue(rig.timeline(), rig.indexOfStep("torch restored on g" + next.generation, 0) < 0);

        // Recovery. Off is the mode already - and still the camera is asked, because a torch may be lit.
        rig.torchHandling = Handling.SUCCEED;
        int before = rig.torchRequests.size();
        assertEquals("flash", rig.setFlashModeAndAwait("off").type);
        assertEquals(rig.torchRequests.toString(), before + 1, rig.torchRequests.size());
        assertFalse(rig.lastTorchRequest().on);
        assertEquals("CONFIRMED", rig.snapshot().torchLight);
        assertEquals("and the retry", "flash", rig.setFlashModeAndAwait("torch").type);
        assertTrue(rig.lastTorchRequest().on);
        assertEquals("torch", rig.snapshot().flashMode);
        assertEquals("CONFIRMED", rig.snapshot().torchLight);
        assertEquals("one outcome per call", 7, rig.flashReports.size());
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
    }

    /** Seams: as above; the request that lights the torch again is held and then answered with success. */
    private void aCaptureAndFlashCallsWhileTheTorchIsBeingLitAgain(boolean byResume) throws Exception {
        final Snapshot next = aTorchThatIsBeingLitAgain(byResume, config(false, FULL, false, false, false));
        final TorchRequest restore = rig.lastTorchRequest();
        final int asked = rig.torchRequests.size();
        final long shutterBefore = rig.snapshot().shutterCalls;

        // An ordinary picture: no larger stream, nothing in flight. It is not taken before the torch is back.
        long pressed = SystemClock.uptimeMillis();
        rig.capture(StillCaptureOptions.of(null, null, null));
        rig.waitUntil("the capture waits for the torch", 2_000L, () -> rig.session.snapshot().captureWaitsForControls);
        rig.expectNothing(400L);
        Snapshot waiting = rig.snapshot();
        assertTrue(waiting.captureParked);
        assertFalse(waiting.captureWaitsForFlash);
        assertEquals("no shutter yet", shutterBefore, waiting.shutterCalls);
        assertEquals("and no new generation for it", next.generation, waiting.generation);
        assertTrue(rig.timeline(), rig.indexOfStep("capture parked on g" + next.generation + " until the torch is restored", 0) >= 0);
        rig.capture(StillCaptureOptions.of(null, null, null));
        Report second = rig.next(2_000L);
        assertEquals("pictureError", second.type);
        assertEquals(CaptureCoordinator.ERROR_CAPTURE_IN_PROGRESS, second.detail);

        // While a picture waits, the mode it waits for cannot be changed under it ...
        Report off = rig.setFlashModeAndAwait("off");
        assertEquals("flashError", off.type);
        assertEquals("flash mode cannot be changed while a capture is in progress", off.detail);
        // ... a torch call waits with it, and every call after that is told that one is open.
        rig.setFlashMode("torch");
        rig.assertNoFlashOutcomeWithin(200L);
        for (String again : new String[] { "torch", "off" }) {
            Report refused = rig.setFlashModeAndAwait(again);
            assertEquals(again, "flashError", refused.type);
            assertEquals(again, "A flash mode change is already in progress", refused.detail);
        }
        assertEquals("none of this asked the camera for anything: " + rig.torchRequests, asked, rig.torchRequests.size());
        assertEquals("torch", rig.snapshot().flashMode);
        assertEquals(shutterBefore, rig.snapshot().shutterCalls);

        restore.answer.succeed(null);
        Report flash = rig.nextFlash(2_000L);
        assertEquals("the torch call resolves when the torch is lit", "flash", flash.type);
        Report picture = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "picture", picture.type);
        assertTrue("the flash call is answered before the picture is taken", flash.atMs <= picture.atMs);
        assertTrue("within the bound the capture was given", picture.atMs - pressed < GenerationEvidence.PREVIEW_READY_TIMEOUT_MS);
        Snapshot after = rig.snapshot();
        assertEquals("one shutter call", shutterBefore + 1, after.shutterCalls);
        assertEquals("torch", after.flashMode);
        assertEquals("CONFIRMED", after.torchLight);
        assertFalse(after.captureParked);
        int restored = rig.indexOfStep("torch restored on g" + next.generation, 0);
        int resumed = rig.indexOfStep("capture resumed on g" + next.generation, 0);
        assertTrue(rig.timeline(), restored >= 0 && resumed > restored);
        rig.expectNothing(400L);
        rig.assertNoFlashOutcomeWithin(100L);

        // Confirmed: the torch is answered from the mode again, and off puts it out.
        rig.torchHandling = Handling.SUCCEED;
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        assertEquals("nothing to ask the camera for: " + rig.torchRequests, asked, rig.torchRequests.size());
        assertEquals("flash", rig.setFlashModeAndAwait("off").type);
        assertEquals("off", rig.snapshot().flashMode);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
    }

    @Test
    public void fl15_afterATurnAPictureAndATorchCallWaitForTheTorchToBeLitAgainAndRepeatedAndConflictingCallsAreToldSo() throws Exception {
        aCaptureAndFlashCallsWhileTheTorchIsBeingLitAgain(false);
    }

    @Test
    public void fl15_theSameAfterAPauseAndAResume() throws Exception {
        aCaptureAndFlashCallsWhileTheTorchIsBeingLitAgain(true);
    }

    /** Seams: as above; the request that lights the torch again fails while an ordinary capture waits for it. */
    @Test
    public void fl16_aPictureAskedForWhileTheTorchIsBeingLitAgainIsRejectedOnceWithoutAShutterCallWhenItCannotBeAndARetryWorks()
        throws Exception {
        final Snapshot next = aTorchThatIsBeingLitAgain(true, config(false, FULL, false, false, false));
        final TorchRequest restore = rig.lastTorchRequest();
        final long shutterBefore = rig.snapshot().shutterCalls;
        List<String> filesBefore = rig.pluginFiles();

        rig.capture(StillCaptureOptions.of(null, null, null));
        rig.waitUntil("the capture waits for the torch", 2_000L, () -> rig.session.snapshot().captureWaitsForControls);
        rig.torchHandling = Handling.SUCCEED;
        restore.answer.fail(new IllegalStateException("no torch today"));

        Report refused = rig.next(3_000L);
        assertEquals(rig.timeline(), "pictureError", refused.type);
        assertEquals(CameraXPreviewSession.ERROR_TORCH_NOT_RESTORED_AFTER_REBIND, refused.detail);
        rig.expectNothing(600L);
        rig.assertNoFlashOutcomeWithin(100L);
        Snapshot after = rig.snapshot();
        assertEquals("the shutter was not pressed for it", shutterBefore, after.shutterCalls);
        assertEquals("and nothing was written", filesBefore, rig.pluginFiles());
        assertEquals("off", after.flashMode);
        assertEquals("UNCONFIRMED", after.torchLight);
        assertFalse(after.captureParked);
        assertTrue(after.ready);
        assertEquals(next.generation, after.generation);
        assertFalse("what may have been lit is asked to go out: " + rig.torchRequests, rig.lastTorchRequest().on);

        assertEquals(
            "the retry is taken, with the mode in force",
            "picture",
            rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type
        );
        assertEquals(shutterBefore + 1, rig.snapshot().shutterCalls);
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        assertEquals("CONFIRMED", rig.snapshot().torchLight);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals(shutterBefore + 2, rig.snapshot().shutterCalls);
    }

    /** Seams: as above; the wait for the torch to be lit again is 900 ms from the first frame. */
    @Test
    public void fl17_anotherModeWhileTheTorchIsBeingLitAgainTakesTheRestorationsPlaceInsteadOfBeingToldNotReady() throws Exception {
        rig.controlsRestoreTimeoutMs = 900L;
        final Snapshot next = aTorchThatIsBeingLitAgain(false, config(false, FULL, false, false, false));
        final TorchRequest restore = rig.lastTorchRequest();
        final int asked = rig.torchRequests.size();

        rig.setFlashMode("off");
        rig.waitUntil("the camera was asked to put the torch out", 2_000L, () -> rig.torchRequests.size() == asked + 1);
        final TorchRequest off = rig.lastTorchRequest();
        assertFalse(off.on);
        rig.assertNoFlashOutcomeWithin(200L);
        Snapshot during = rig.snapshot();
        assertTrue(during.flashChangePending);
        assertFalse("the restoration is over", during.controlsRestoring);
        assertEquals("the torch is the mode until the camera has put it out", "torch", during.flashMode);
        assertTrue(rig.timeline(), rig.indexOfStep("torch restore abandoned on g" + next.generation, 0) >= 0);

        // The camera drops the request it was given first, or carries it out: either answer is stale.
        restore.answer.succeed(null);
        rig.assertNoFlashOutcomeWithin(300L);
        assertTrue(rig.snapshot().flashChangePending);
        assertTrue(rig.timeline(), rig.indexOfStep("torch restored on g" + next.generation, 0) < 0);

        off.answer.succeed(null);
        assertEquals("flash", rig.nextFlash(2_000L).type);
        Snapshot after = rig.snapshot();
        assertEquals("off", after.flashMode);
        assertEquals("CONFIRMED", after.torchLight);
        assertFalse(after.flashChangePending);

        // The bound of the restoration that was given up passes: it ends nothing and changes nothing.
        SystemClock.sleep(1_100L);
        rig.assertNoFlashOutcomeWithin(100L);
        assertTrue(rig.timeline(), rig.indexOfStep("torch not restored on g" + next.generation, 0) < 0);
        assertEquals("off", rig.snapshot().flashMode);
        assertEquals("CONFIRMED", rig.snapshot().torchLight);
        assertEquals("one request to the camera in all of this: " + rig.torchRequests, asked + 1, rig.torchRequests.size());
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals("one outcome per call", 2, rig.flashReports.size());
    }

    /**
     * Seams: as above; the camera refuses to put the torch out. The call is told so, once. The
     * torch stays the mode that was selected - a change that did not succeed selects nothing -
     * but nobody knows what the light does: nothing is answered from that mode, a picture is
     * still a picture, and both ways out ask the camera.
     */
    @Test
    public void fl17_aModeThatTakesTheRestorationsPlaceAndIsRefusedLeavesTheTorchSelectedButUnconfirmedAndEveryWayOutWorks()
        throws Exception {
        final Snapshot next = aTorchThatIsBeingLitAgain(false, config(false, FULL, false, false, false));
        final TorchRequest restore = rig.lastTorchRequest();
        final int asked = rig.torchRequests.size();

        rig.setFlashMode("off");
        rig.waitUntil("the camera was asked to put the torch out", 2_000L, () -> rig.torchRequests.size() == asked + 1);
        final TorchRequest off = rig.lastTorchRequest();
        assertFalse(off.on);
        rig.torchHandling = Handling.SUCCEED;
        off.answer.fail(new IllegalStateException("no answer today"));
        Report refused = rig.nextFlash(2_000L);
        assertEquals("flashError", refused.type);
        assertTrue(refused.detail, refused.detail.startsWith("failed to set flash mode: "));
        Snapshot after = rig.snapshot();
        assertEquals("torch", after.flashMode);
        assertEquals("UNCONFIRMED", after.torchLight);
        assertFalse(after.flashChangePending);
        assertFalse("and no restoration is under way any more", after.controlsRestoring);

        // The restoration that was replaced is answered late: it confirms nothing.
        restore.answer.succeed(null);
        rig.assertNoFlashOutcomeWithin(300L);
        assertEquals("UNCONFIRMED", rig.snapshot().torchLight);
        assertTrue(rig.timeline(), rig.indexOfStep("torch restored on g" + next.generation, 0) < 0);

        final long shutterBefore = rig.snapshot().shutterCalls;
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals(shutterBefore + 1, rig.snapshot().shutterCalls);

        int before = rig.torchRequests.size();
        assertEquals("the torch is the mode, and still the camera is asked", "flash", rig.setFlashModeAndAwait("torch").type);
        assertEquals(rig.torchRequests.toString(), before + 1, rig.torchRequests.size());
        assertTrue(rig.lastTorchRequest().on);
        assertEquals("CONFIRMED", rig.snapshot().torchLight);
        assertEquals("flash", rig.setFlashModeAndAwait("off").type);
        assertFalse(rig.lastTorchRequest().on);
        assertEquals("off", rig.snapshot().flashMode);
        assertEquals("CONFIRMED", rig.snapshot().torchLight);
        assertEquals("one outcome per call", 4, rig.flashReports.size());
    }

    /** Seams: torch requests are answered by the test; the wait for an answer is 400 ms instead of 5 s. */
    @Test
    public void fl18_afterAnOffThatRanOutOfTimeTheModeThatWasKeptConfirmsNothingAndBothWaysOutWork() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        rig.flashTimeoutMs = 400L;
        rig.startAndAwaitReady(config(false, FULL, false, false, false));
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);

        rig.torchHandling = Handling.HOLD;
        rig.setFlashMode("off");
        Report timedOut = rig.nextFlash(3_000L);
        assertEquals("flashError", timedOut.type);
        assertEquals("failed to set flash mode: the camera did not confirm the change within 400ms", timedOut.detail);
        final TorchRequest off = rig.lastTorchRequest();
        assertFalse(off.on);
        Snapshot kept = rig.snapshot();
        assertEquals("an explicit change that did not succeed leaves the mode", "torch", kept.flashMode);
        assertEquals("but what the light does now, nobody knows", "UNCONFIRMED", kept.torchLight);

        // The camera puts the torch out after all. The call was told it failed; nobody is told anything now.
        off.answer.succeed(null);
        rig.assertNoFlashOutcomeWithin(400L);
        assertEquals("torch", rig.snapshot().flashMode);
        assertEquals("UNCONFIRMED", rig.snapshot().torchLight);

        // "torch" is the recorded mode. It is not answered from the record: the camera is asked.
        rig.torchHandling = Handling.SUCCEED;
        int asked = rig.torchRequests.size();
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        assertEquals("the camera was asked to light it: " + rig.torchRequests, asked + 1, rig.torchRequests.size());
        assertTrue(rig.lastTorchRequest().on);
        assertEquals("CONFIRMED", rig.snapshot().torchLight);
        assertEquals("confirmed, a repeated call asks for nothing", "flash", rig.setFlashModeAndAwait("torch").type);
        assertEquals(asked + 1, rig.torchRequests.size());

        // The other way out: off runs out of time again, and off again works.
        rig.torchHandling = Handling.HOLD;
        rig.setFlashMode("off");
        assertEquals("flashError", rig.nextFlash(3_000L).type);
        // With the light unknown a picture is still a picture: there is no restoration to wait for.
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        rig.torchHandling = Handling.SUCCEED;
        asked = rig.torchRequests.size();
        assertEquals("flash", rig.setFlashModeAndAwait("off").type);
        assertEquals(rig.torchRequests.toString(), asked + 1, rig.torchRequests.size());
        assertFalse(rig.lastTorchRequest().on);
        assertEquals("off", rig.snapshot().flashMode);
        assertEquals("CONFIRMED", rig.snapshot().torchLight);
        assertEquals("one outcome per call", 6, rig.flashReports.size());
    }

    /**
     * Seams: as above; the wait for the torch to be lit again is 2 s from the first frame. A torch
     * call waits for the restoration, and - where the interruption allows one - a capture, when the
     * session moves on. The restoration is then answered, late, and its bound passes.
     */
    private void aRestorationThatIsCutOffBy(Interruption interruption) throws Exception {
        if (interruption == Interruption.FLIP) {
            assumeTrue("this device has one camera", rig.lenses()[1] > 0);
        }
        rig.controlsRestoreTimeoutMs = 2_000L;
        final androidx.lifecycle.MutableLiveData<androidx.camera.core.CameraState> state = new androidx.lifecycle.MutableLiveData<>();
        if (interruption == Interruption.FAILURE) {
            rig.cameraStateOverride = state;
        }
        final Snapshot old = aTorchThatIsBeingLitAgain(false, config(false, FULL, false, false, false));
        final TorchRequest restore = rig.lastTorchRequest();
        final boolean withCapture = interruption != Interruption.FLIP && interruption != Interruption.REBIND;
        rig.setFlashMode("torch");
        rig.waitUntil("the torch call waits", 2_000L, () -> rig.session.snapshot().flashChangePending);
        if (withCapture) {
            // A camera switch and a turn wait for a capture; the others end it.
            rig.capture(StillCaptureOptions.of(null, null, null));
            rig.waitUntil("the capture waits for the torch", 2_000L, () -> rig.session.snapshot().captureWaitsForControls);
        }
        final long shutterBefore = rig.snapshot().shutterCalls;
        // Whatever the session asks of the camera from here on is answered at once and recorded.
        rig.torchHandling = Handling.SUCCEED;
        final int asked = rig.torchRequests.size();

        String flashExpected;
        String captureExpected = null;
        boolean alive = true;
        switch (interruption) {
            case FLIP:
                assertNull(rig.flip());
                flashExpected = CameraXPreviewSession.ERROR_SWITCHED_BEFORE_FLASH;
                break;
            case PAUSE:
                rig.pause();
                flashExpected = CameraXPreviewSession.ERROR_PAUSED_BEFORE_FLASH;
                captureExpected = CameraXPreviewSession.ERROR_PAUSED_BEFORE_CAPTURE;
                break;
            case REBIND:
                turn(old);
                flashExpected = CameraXPreviewSession.ERROR_RESTARTED_BEFORE_FLASH;
                break;
            case DESTROY:
                rig.destroy();
                alive = false;
                flashExpected = CameraXPreviewSession.ERROR_DESTROYED_BEFORE_FLASH;
                captureExpected = CameraXPreviewSession.ERROR_DESTROYED_BEFORE_CAPTURE;
                break;
            case STOP:
                // A stop answers both calls in the bridge, before it closes the session.
                rig.stop();
                alive = false;
                flashExpected = null;
                break;
            default:
                rig.onMain(() ->
                    state.setValue(
                        androidx.camera.core.CameraState.create(
                            androidx.camera.core.CameraState.Type.CLOSING,
                            androidx.camera.core.CameraState.StateError.create(androidx.camera.core.CameraState.ERROR_CAMERA_FATAL_ERROR)
                        )
                    )
                );
                flashExpected = CameraXPreviewSession.ERROR_FAILED_BEFORE_FLASH;
                captureExpected = CameraXPreviewSession.ERROR_FAILED_BEFORE_CAPTURE;
                break;
        }
        if (captureExpected != null) {
            Report picture = rig.next(2_000L);
            assertEquals(interruption + ": " + picture, "pictureError", picture.type);
            assertEquals(interruption.toString(), captureExpected, picture.detail);
        }
        if (flashExpected != null) {
            Report told = rig.nextFlash(2_000L);
            assertEquals(interruption + ": " + told, "flashError", told.type);
            assertEquals(interruption.toString(), flashExpected, told.detail);
        }

        if (interruption == Interruption.PAUSE || interruption == Interruption.STOP || interruption == Interruption.DESTROY) {
            // The camera is let go while its answer to "light the torch" is still open: before
            // that it is asked to put out what the request may yet light.
            rig.waitUntil(interruption + ": the camera was asked for something more", 2_000L, () -> rig.torchRequests.size() > asked);
            for (int index = asked; index < rig.torchRequests.size(); index++) {
                assertFalse(
                    interruption + ": the torch is asked to go out, never on: " + rig.torchRequests,
                    rig.torchRequests.get(index).on
                );
            }
        }

        // The camera answers the restoration of the generation that is gone, and that restoration's bound passes.
        restore.answer.succeed(null);
        SystemClock.sleep(2_300L);
        rig.assertNoFlashOutcomeWithin(200L);
        assertTrue(
            interruption + ": the restoration ended with its generation, unanswered and without running out of time\n" + rig.timeline(),
            rig.indexOfStep("torch restored on g" + old.generation, 0) < 0 &&
                rig.indexOfStep("torch not restored on g" + old.generation, 0) < 0
        );
        if (!alive) {
            rig.expectNothing(300L);
            return;
        }
        switch (interruption) {
            case PAUSE:
            case REBIND:
                if (interruption == Interruption.PAUSE) {
                    assertEquals("the mode stays: a resume lights the torch again", "torch", rig.snapshot().flashMode);
                    rig.resume();
                }
                final Snapshot next = rig.awaitReadyAfter(old.generation);
                rig.waitUntil(
                    interruption + ": the torch is lit again on the new generation, by a restoration of its own",
                    3_000L,
                    () -> rig.indexOfStep("torch restored on g" + next.generation, 0) >= 0
                );
                assertEquals("torch", rig.snapshot().flashMode);
                assertEquals("CONFIRMED", rig.snapshot().torchLight);
                assertTrue(rig.torchRequests.toString(), rig.lastTorchRequest().on);
                break;
            case FLIP:
                assertEquals("flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
                assertEquals("the other lens starts with the flash off", "off", rig.snapshot().flashMode);
                assertEquals("CONFIRMED", rig.snapshot().torchLight);
                for (int index = asked; index < rig.torchRequests.size(); index++) {
                    assertFalse("nothing lights a torch after the switch: " + rig.torchRequests, rig.torchRequests.get(index).on);
                }
                break;
            default:
                assertTrue(rig.snapshot().failed);
                for (int index = asked; index < rig.torchRequests.size(); index++) {
                    assertFalse("nothing lights a torch after the failure: " + rig.torchRequests, rig.torchRequests.get(index).on);
                }
                break;
        }
        assertFalse(rig.snapshot().flashChangePending);
        assertFalse(rig.snapshot().captureParked);
        assertEquals(interruption + ": no shutter call for a capture that was ended", shutterBefore, rig.snapshot().shutterCalls);
        rig.expectNothing(300L);
        rig.assertNoFlashOutcomeWithin(100L);
    }

    @Test
    public void fl19_aCameraSwitchWhileTheTorchIsBeingLitAgainEndsTheWaitingCallOnceAndTheLateAnswerLightsNothing() throws Exception {
        aRestorationThatIsCutOffBy(Interruption.FLIP);
    }

    @Test
    public void fl19_aPauseWhileTheTorchIsBeingLitAgainEndsTheWaitingCallAndCaptureOnceAndTheResumeLightsItAgain() throws Exception {
        aRestorationThatIsCutOffBy(Interruption.PAUSE);
    }

    @Test
    public void fl19_aTurnWhileTheTorchIsBeingLitAgainEndsTheWaitingCallOnceAndTheNewGenerationLightsItAgain() throws Exception {
        aRestorationThatIsCutOffBy(Interruption.REBIND);
    }

    @Test
    public void fl19_aDestroyedHostWhileTheTorchIsBeingLitAgainEndsTheWaitingCallAndCaptureOnceAndTheLateAnswerDoesNothing()
        throws Exception {
        aRestorationThatIsCutOffBy(Interruption.DESTROY);
    }

    @Test
    public void fl19_aStopWhileTheTorchIsBeingLitAgainLeavesTheAnswersToTheBridgeAndTheLateAnswerDoesNothing() throws Exception {
        aRestorationThatIsCutOffBy(Interruption.STOP);
    }

    @Test
    public void fl19_aCameraFailureWhileTheTorchIsBeingLitAgainEndsTheWaitingCallAndCaptureOnceAndTheLateAnswerDoesNothing()
        throws Exception {
        aRestorationThatIsCutOffBy(Interruption.FAILURE);
    }

    /**
     * Seams: the lens is said to zoom and its requests are answered by the test. The preview is
     * zoomed in, then the camera is bound again by a turn, and the request that would bring the
     * zoom back is held.
     *
     * @return the snapshot of the new generation, which shows frames
     */
    private Snapshot aZoomThatIsBeingBroughtBack() {
        aLensThatZooms();
        rig.startAndAwaitReady(config(false, FULL, false, false, true));
        pinchOnThePreview(200f, 360f);
        rig.waitUntil("the pinch asked for a zoom ratio", 2_000L, () -> !rig.zoomRequests.isEmpty());
        Snapshot before = rig.snapshot();
        assertTrue("zoomed in: " + before.zoomRemembered, before.zoomRemembered > 1.2f);
        rig.zoomHandling = Handling.HOLD;
        final int asked = rig.zoomRequests.size();
        reboundAskedAtMs = SystemClock.uptimeMillis();
        turn(before);
        Snapshot next = rig.awaitReadyAfter(before.generation);
        reboundSeenAtMs = SystemClock.uptimeMillis();
        rig.waitUntil(
            "the new generation was asked for the zoom of the one before it",
            2_000L,
            () -> rig.zoomRequests.size() == asked + 1 && rig.session.snapshot().controlsRestoring
        );
        assertEquals(before.zoomRemembered, rig.zoomRequests.get(asked).ratio, 0.001f);
        return next;
    }

    @Test
    public void fl20_aPictureAskedForWhileTheZoomIsBeingBroughtBackAfterATurnWaitsForItAndIsThenTaken() throws Exception {
        final Snapshot next = aZoomThatIsBeingBroughtBack();
        final ZoomRequest zoom = rig.zoomRequests.get(rig.zoomRequests.size() - 1);
        final long shutterBefore = rig.snapshot().shutterCalls;

        rig.capture(StillCaptureOptions.of(null, null, null));
        rig.waitUntil("the capture waits for the zoom", 2_000L, () -> rig.session.snapshot().captureWaitsForControls);
        rig.expectNothing(500L);
        assertEquals("no shutter yet", shutterBefore, rig.snapshot().shutterCalls);
        assertTrue(rig.timeline(), rig.indexOfStep("capture parked on g" + next.generation + " until the zoom is restored", 0) >= 0);

        zoom.answer.succeed(null);
        Report picture = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "picture", picture.type);
        assertEquals(shutterBefore + 1, rig.snapshot().shutterCalls);
        int restored = rig.indexOfStep("zoom restored on g" + next.generation, 0);
        int resumed = rig.indexOfStep("capture resumed on g" + next.generation, 0);
        assertTrue(rig.timeline(), restored >= 0 && resumed > restored);
        assertFalse(rig.snapshot().controlsRestoring);
    }

    /** Seams: as above; the zoom request of the new generation is never answered, and the wait for it is 1.2 s from the first frame. */
    @Test
    public void fl20_aZoomTheCameraNeverBringsBackEndsAtItsBoundRejectsThePictureThatWaitedOnceAndTheLateAnswerDoesNothing()
        throws Exception {
        rig.controlsRestoreTimeoutMs = 1_200L;
        final Snapshot next = aZoomThatIsBeingBroughtBack();
        final ZoomRequest zoom = rig.zoomRequests.get(rig.zoomRequests.size() - 1);
        final long shutterBefore = rig.snapshot().shutterCalls;

        rig.capture(StillCaptureOptions.of(null, null, null));
        Report refused = rig.next(5_000L);
        assertEquals(rig.timeline(), "pictureError", refused.type);
        assertEquals(CameraXPreviewSession.ERROR_ZOOM_NOT_RESTORED_AFTER_REBIND, refused.detail);
        assertTrue("not before the bound: " + (refused.atMs - reboundAskedAtMs), refused.atMs - reboundAskedAtMs >= 1_200L);
        assertTrue("and not long after it: " + (refused.atMs - reboundSeenAtMs), refused.atMs - reboundSeenAtMs < 1_200L + 1_500L);
        rig.expectNothing(500L);
        Snapshot after = rig.snapshot();
        assertEquals("the shutter was not pressed for it", shutterBefore, after.shutterCalls);
        assertFalse(after.captureParked);
        assertFalse(after.controlsRestoring);
        assertEquals("what is remembered is what is in force", after.zoomRatio, after.zoomRemembered, 0.001f);
        assertTrue(rig.timeline(), rig.indexOfStep("zoom not restored on g" + next.generation, 0) >= 0);

        zoom.answer.succeed(null);
        rig.expectNothing(500L);
        assertTrue("the late answer restores nothing\n" + rig.timeline(), rig.indexOfStep("zoom restored on g" + next.generation, 0) < 0);

        rig.zoomHandling = Handling.SUCCEED;
        assertEquals("the retry is taken", "picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals(shutterBefore + 1, rig.snapshot().shutterCalls);
        int asked = rig.zoomRequests.size();
        pinchOnThePreview(200f, 320f);
        assertTrue("and the preview zooms again: " + rig.zoomRequests, rig.zoomRequests.size() > asked);
    }

    /**
     * Seams: the lens is said to have a flash unit and to zoom; torch and zoom requests are
     * answered by the test. The torch is lit and the preview zoomed in, then a turn binds the
     * camera again, and both requests of the new generation - light the torch again, bring the
     * zoom back - are held.
     *
     * @return the snapshot of the new generation, which shows frames
     */
    private Snapshot aTorchAndAZoomThatAreBeingBroughtBack() {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        aLensThatZooms();
        rig.startAndAwaitReady(config(false, FULL, false, false, true));
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        pinchOnThePreview(200f, 360f);
        rig.waitUntil("the pinch asked for a zoom ratio", 2_000L, () -> !rig.zoomRequests.isEmpty());
        Snapshot before = rig.snapshot();
        assertEquals("CONFIRMED", before.torchLight);
        assertTrue("zoomed in: " + before.zoomRemembered, before.zoomRemembered > 1.2f);
        rig.torchHandling = Handling.HOLD;
        rig.zoomHandling = Handling.HOLD;
        final int zoomAsked = rig.zoomRequests.size();
        turn(before);
        Snapshot next = rig.awaitReadyAfter(before.generation);
        rig.waitUntil("the new generation was asked for the torch and the zoom of the one before it", 2_000L, () -> {
            TorchRequest last = rig.lastTorchRequest();
            return (
                last != null &&
                last.on &&
                last.answer != null &&
                rig.zoomRequests.size() == zoomAsked + 1 &&
                rig.session.snapshot().controlsRestoring
            );
        });
        assertEquals("RESTORING", rig.snapshot().torchLight);
        return next;
    }

    /**
     * A picture that waits is rejected for what could not be brought back while it waited. One
     * that is asked for afterwards was asked for with what is in force then: it waits for what is
     * still open, and is taken.
     */
    @Test
    public void fl22_aPictureAskedForAfterTheTorchCouldNotBeLitAgainWaitsForTheZoomOnlyAndIsTakenWithTheModeInForce() throws Exception {
        final Snapshot next = aTorchAndAZoomThatAreBeingBroughtBack();
        final TorchRequest restore = rig.lastTorchRequest();
        final ZoomRequest zoom = rig.zoomRequests.get(rig.zoomRequests.size() - 1);
        final long shutterBefore = rig.snapshot().shutterCalls;

        rig.torchHandling = Handling.SUCCEED;
        restore.answer.fail(new IllegalStateException("no torch today"));
        rig.waitUntil("the torch was given up", 2_000L, () -> "off".equals(rig.session.snapshot().flashMode));
        Snapshot givenUp = rig.snapshot();
        assertEquals("UNCONFIRMED", givenUp.torchLight);
        assertTrue("the zoom is still open", givenUp.controlsRestoring);
        rig.assertNoFlashOutcomeWithin(100L);

        rig.capture(StillCaptureOptions.of(null, null, null));
        rig.waitUntil("the capture waits for the zoom", 2_000L, () -> rig.session.snapshot().captureWaitsForControls);
        rig.expectNothing(400L);
        assertEquals("no shutter yet", shutterBefore, rig.snapshot().shutterCalls);

        zoom.answer.succeed(null);
        Report picture = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals("asked for with the mode off, and taken with it\n" + rig.timeline(), "picture", picture.type);
        Snapshot after = rig.snapshot();
        assertEquals(shutterBefore + 1, after.shutterCalls);
        assertEquals("off", after.flashMode);
        assertEquals(next.generation, after.generation);
        assertFalse(after.captureParked);
        rig.expectNothing(300L);
    }

    @Test
    public void fl22_aTorchChosenAgainAfterItCouldNotBeLitAgainIsTheLightOfThePictureThatThenWaitsForTheZoom() throws Exception {
        aTorchAndAZoomThatAreBeingBroughtBack();
        final TorchRequest restore = rig.lastTorchRequest();
        final ZoomRequest zoom = rig.zoomRequests.get(rig.zoomRequests.size() - 1);
        final long shutterBefore = rig.snapshot().shutterCalls;

        rig.torchHandling = Handling.SUCCEED;
        restore.answer.fail(new IllegalStateException("no torch today"));
        rig.waitUntil("the torch was given up", 2_000L, () -> "off".equals(rig.session.snapshot().flashMode));
        assertEquals(
            "the page chooses the torch again, and this time the camera lights it",
            "flash",
            rig.setFlashModeAndAwait("torch").type
        );
        assertEquals("CONFIRMED", rig.snapshot().torchLight);
        assertTrue(rig.torchRequests.toString(), rig.lastTorchRequest().on);

        rig.capture(StillCaptureOptions.of(null, null, null));
        rig.waitUntil("the capture waits for the zoom", 2_000L, () -> rig.session.snapshot().captureWaitsForControls);
        zoom.answer.succeed(null);
        Report picture = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals("the torch it was asked for with is lit\n" + rig.timeline(), "picture", picture.type);
        Snapshot after = rig.snapshot();
        assertEquals(shutterBefore + 1, after.shutterCalls);
        assertEquals("torch", after.flashMode);
        assertEquals("CONFIRMED", after.torchLight);
        assertTrue("and nothing put it out: " + rig.torchRequests, rig.lastTorchRequest().on);
    }

    @Test
    public void fl22_aPictureAskedForAfterTheZoomCouldNotBeBroughtBackWaitsForTheTorchOnlyAndIsTaken() throws Exception {
        final Snapshot next = aTorchAndAZoomThatAreBeingBroughtBack();
        final TorchRequest restore = rig.lastTorchRequest();
        final ZoomRequest zoom = rig.zoomRequests.get(rig.zoomRequests.size() - 1);
        final long shutterBefore = rig.snapshot().shutterCalls;

        zoom.answer.fail(new IllegalStateException("no zoom today"));
        rig.waitUntil("the zoom was given up", 2_000L, () -> rig.indexOfStep("zoom not restored on g" + next.generation, 0) >= 0);
        Snapshot givenUp = rig.snapshot();
        assertEquals("what is remembered is what is in force", givenUp.zoomRatio, givenUp.zoomRemembered, 0.001f);
        assertTrue("the torch is still open", givenUp.controlsRestoring);

        rig.capture(StillCaptureOptions.of(null, null, null));
        rig.waitUntil("the capture waits for the torch", 2_000L, () -> rig.session.snapshot().captureWaitsForControls);
        rig.expectNothing(400L);
        assertEquals("no shutter yet", shutterBefore, rig.snapshot().shutterCalls);

        restore.answer.succeed(null);
        Report picture = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals("framed at the zoom that is in force, and taken at it\n" + rig.timeline(), "picture", picture.type);
        Snapshot after = rig.snapshot();
        assertEquals(shutterBefore + 1, after.shutterCalls);
        assertEquals("torch", after.flashMode);
        assertEquals("CONFIRMED", after.torchLight);
        assertFalse(after.captureParked);
    }

    /** The other side of the three above: a picture that was already waiting when the torch failed. */
    @Test
    public void fl22_aPictureThatWaitedForBothWhenTheTorchCouldNotBeLitAgainIsStillRejectedOnceTheZoomIsBack() throws Exception {
        aTorchAndAZoomThatAreBeingBroughtBack();
        final TorchRequest restore = rig.lastTorchRequest();
        final ZoomRequest zoom = rig.zoomRequests.get(rig.zoomRequests.size() - 1);
        final long shutterBefore = rig.snapshot().shutterCalls;

        rig.capture(StillCaptureOptions.of(null, null, null));
        rig.waitUntil("the capture waits for the torch and the zoom", 2_000L, () -> rig.session.snapshot().captureWaitsForControls);
        rig.torchHandling = Handling.SUCCEED;
        restore.answer.fail(new IllegalStateException("no torch today"));
        rig.waitUntil("the torch was given up", 2_000L, () -> "off".equals(rig.session.snapshot().flashMode));
        rig.expectNothing(400L);
        assertTrue("it still waits, for the zoom", rig.snapshot().captureWaitsForControls);

        zoom.answer.succeed(null);
        Report refused = rig.next(3_000L);
        assertEquals(rig.timeline(), "pictureError", refused.type);
        assertEquals(CameraXPreviewSession.ERROR_TORCH_NOT_RESTORED_AFTER_REBIND, refused.detail);
        assertEquals("the shutter was not pressed for it", shutterBefore, rig.snapshot().shutterCalls);
        rig.expectNothing(400L);

        assertEquals(
            "the retry is taken, with the mode in force",
            "picture",
            rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type
        );
        assertEquals(shutterBefore + 1, rig.snapshot().shutterCalls);
    }

    // ------------------------------------------------------------------ a picture that waits for a flash mode change, and the zoom it was asked for with

    /** The zoom request that would bring the ratio back, and the torch request of the flash call, both held by the test. */
    private ZoomRequest heldZoom;
    private TorchRequest heldTorch;
    private long shutterBeforeThePicture;
    private List<String> filesBeforeThePicture;
    private long pictureAskedAtMs;
    private StillCaptureOptions pictureAskedFor;

    private static void assumeALargerStillStreamThanTheOneOf(Snapshot snapshot) {
        assertNotNull(snapshot.stillSizesOnOffer);
        long bound = (long) snapshot.captureCrop.width() * snapshot.captureCrop.height();
        long largest = 0;
        for (int[] size : snapshot.stillSizesOnOffer) {
            int[] usable = StillStreamSelection.usablePart(
                size,
                snapshot.captureRotationDegrees,
                snapshot.rectangleWidth,
                snapshot.rectangleHeight
            );
            largest = Math.max(largest, (long) usable[0] * usable[1]);
        }
        assumeTrue("this camera offers no still stream that shows more than " + snapshot.captureResolution, largest > bound);
    }

    /**
     * Seams: the lens is said to have a flash unit and to zoom; torch and zoom requests are
     * answered by the test. The preview is zoomed in and a turn binds the camera again; the request
     * that would bring the zoom back is held, and the new generation shows frames. Then the torch
     * is asked for - that request is held as well - and, while both are open, a picture.
     *
     * @param larger the picture asks for more than the bound still stream gives (the session starts
     *        on the smallest one, so that a larger one exists)
     * @return the snapshot of the generation that was bound again, on which the picture waits
     */
    private Snapshot aPictureAskedForDuringAFlashChangeWhileTheZoomIsBeingBroughtBack(boolean larger) {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.HOLD;
        rig.smallestStillStreamByDefault = larger;
        final Snapshot next = aZoomThatIsBeingBroughtBack();
        heldZoom = rig.zoomRequests.get(rig.zoomRequests.size() - 1);
        Snapshot bound = rig.snapshot();
        if (larger) {
            assumeALargerStillStreamThanTheOneOf(bound);
        }
        shutterBeforeThePicture = bound.shutterCalls;
        filesBeforeThePicture = rig.pluginFiles();

        final int torchAsked = rig.torchRequests.size();
        rig.setFlashMode("torch");
        rig.waitUntil("the camera was asked for the torch", 2_000L, () -> rig.torchRequests.size() == torchAsked + 1);
        heldTorch = rig.torchRequests.get(torchAsked);
        assertTrue(heldTorch.on);
        int[] box = larger ? requestBeyond(bound) : null;
        pictureAskedFor = larger ? StillCaptureOptions.of(null, box[0], box[1]) : StillCaptureOptions.of(null, null, null);
        pictureAskedAtMs = SystemClock.uptimeMillis();
        rig.capture(pictureAskedFor);
        rig.waitUntil("the capture waits for the flash mode change", 2_000L, () -> rig.session.snapshot().captureWaitsForFlash);
        Snapshot waiting = rig.snapshot();
        assertTrue("the zoom is still being brought back\n" + rig.timeline(), waiting.controlsRestoring);
        assertEquals("on the generation that was bound again", next.generation, waiting.generation);
        assertEquals("no shutter yet", shutterBeforeThePicture, waiting.shutterCalls);
        return next;
    }

    /**
     * The picture was asked for while the zoom was being brought back. Whichever of the two the
     * camera answers first - the flash call, or the zoom with a failure or with nothing at all -
     * the picture is rejected, once, for the zoom; the flash call has its own answer.
     *
     * @param zoomEndsFirst the zoom is given up while the picture still waits for the flash call;
     *        otherwise the flash call is answered first and the zoom is given up after it
     * @param byTimeout the zoom is never answered and its bounded wait runs out, instead of the
     *        camera refusing it; the answer the camera gives after that is a success
     */
    private void aPictureWhoseZoomIsLostWhileItWaitsIsRejectedOnce(boolean zoomEndsFirst, boolean byTimeout, boolean larger)
        throws Exception {
        if (byTimeout) {
            // From the first frame of the generation that was bound again; long enough for the
            // picture to be asked for before it runs out, which is asserted below.
            rig.controlsRestoreTimeoutMs = 3_000L;
            rig.flashTimeoutMs = 30_000L;
        }
        final Snapshot next = aPictureAskedForDuringAFlashChangeWhileTheZoomIsBeingBroughtBack(larger);
        final String givenUp = "zoom not restored on g" + next.generation;
        // Whatever the session asks of the camera from here on is answered at once and recorded.
        rig.torchHandling = Handling.SUCCEED;
        rig.zoomHandling = Handling.SUCCEED;

        if (zoomEndsFirst) {
            if (!byTimeout) {
                heldZoom.answer.fail(new IllegalStateException("no zoom today"));
            }
            rig.waitUntil("the zoom was given up", 6_000L, () -> rig.indexOfStep(givenUp, 0) >= 0);
            int parked = rig.indexOfStep("capture waits for the flash mode change", 0);
            assertTrue(
                "the picture was asked for before the zoom was given up\n" + rig.timeline(),
                parked >= 0 && parked < rig.indexOfStep(givenUp, 0)
            );
            rig.expectNothing(400L);
            rig.assertNoFlashOutcomeWithin(100L);
            assertTrue("the picture still waits, for the answer to the flash call", rig.snapshot().captureWaitsForFlash);
            heldTorch.answer.succeed(null);
        } else {
            heldTorch.answer.succeed(null);
            rig.waitUntil("the capture waits for the zoom now", 2_000L, () -> rig.session.snapshot().captureWaitsForControls);
            if (!byTimeout) {
                heldZoom.answer.fail(new IllegalStateException("no zoom today"));
            }
        }

        Report flash = rig.nextFlash(6_000L);
        assertEquals("the flash call has its own answer", "flash", flash.type);
        Report refused = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "pictureError", refused.type);
        assertEquals("whichever answered first", CameraXPreviewSession.ERROR_ZOOM_NOT_RESTORED_AFTER_REBIND, refused.detail);
        assertTrue("the flash call was answered before the picture was rejected", flash.atMs <= refused.atMs);
        assertTrue(
            "inside the bound the picture was given when it was asked for: " + (refused.atMs - pictureAskedAtMs),
            refused.atMs - pictureAskedAtMs < GenerationEvidence.PREVIEW_READY_TIMEOUT_MS
        );
        rig.expectNothing(700L);
        rig.assertNoFlashOutcomeWithin(100L);

        Snapshot after = rig.snapshot();
        assertEquals("the shutter was not pressed for it", shutterBeforeThePicture, after.shutterCalls);
        assertEquals("and nothing was written", filesBeforeThePicture, rig.pluginFiles());
        assertFalse(after.captureParked);
        assertFalse(after.controlsRestoring);
        assertEquals("no generation was begun for it", next.generation, after.generation);
        assertTrue(after.ready);
        assertEquals("the torch that was asked for is the mode", "torch", after.flashMode);
        assertEquals("CONFIRMED", after.torchLight);
        assertEquals("what is remembered is what is in force", after.zoomRatio, after.zoomRemembered, 0.001f);
        assertTrue(rig.timeline(), rig.indexOfStep(givenUp, 0) >= 0);

        if (byTimeout) {
            heldZoom.answer.succeed(null);
            rig.expectNothing(500L);
            assertTrue(
                "the late answer restores nothing\n" + rig.timeline(),
                rig.indexOfStep("zoom restored on g" + next.generation, 0) < 0
            );
            assertEquals("and takes no picture", shutterBeforeThePicture, rig.snapshot().shutterCalls);
        }

        // The explicit retry: the same request, taken at the ratio that is in force now.
        Report retried = rig.captureAndAwait(pictureAskedFor);
        assertEquals(rig.timeline(), "picture", retried.type);
        assertEquals("one shutter call, for the retry", shutterBeforeThePicture + 1, rig.snapshot().shutterCalls);
        // And nothing of the rejected call is left for the calls after it.
        assertEquals("flash", rig.setFlashModeAndAwait("off").type);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals(shutterBeforeThePicture + 2, rig.snapshot().shutterCalls);
        rig.expectNothing(300L);
    }

    @Test
    public void fl23_aPictureThatWaitsForAFlashChangeIsRejectedOnceWhenTheZoomItWasAskedWithIsGivenUpBeforeTheFlashAnswers()
        throws Exception {
        aPictureWhoseZoomIsLostWhileItWaitsIsRejectedOnce(true, false, false);
    }

    @Test
    public void fl23_theSameRejectionWhenTheFlashAnswersFirstAndTheZoomIsGivenUpAfterIt() throws Exception {
        aPictureWhoseZoomIsLostWhileItWaitsIsRejectedOnce(false, false, false);
    }

    /** Seams: as above; the zoom is never answered, and the wait for it is 3 s from the first frame. */
    @Test
    public void fl23_theSameRejectionWhenTheZoomRunsOutOfTimeBeforeTheFlashAnswersAndItsLateAnswerDoesNothing() throws Exception {
        aPictureWhoseZoomIsLostWhileItWaitsIsRejectedOnce(true, true, false);
    }

    /** Seams: as above; the flash call is answered first, and the zoom then runs out of its 3 s. */
    @Test
    public void fl23_theSameRejectionWhenTheFlashAnswersFirstAndTheZoomThenRunsOutOfTimeAndItsLateAnswerDoesNothing() throws Exception {
        aPictureWhoseZoomIsLostWhileItWaitsIsRejectedOnce(false, true, false);
    }

    /** Seams: as above, on the smallest still stream; the picture asks for more than that stream gives. */
    @Test
    public void fl23_theSameRejectionForAPictureThatAsksForALargerStillStreamAndNoCameraIsBoundForIt() throws Exception {
        aPictureWhoseZoomIsLostWhileItWaitsIsRejectedOnce(true, false, true);
    }

    private void aPictureThatWaitedForTheFlashAndTheZoomIsTakenOnce(boolean zoomAnswersFirst) throws Exception {
        final Snapshot next = aPictureAskedForDuringAFlashChangeWhileTheZoomIsBeingBroughtBack(false);
        rig.torchHandling = Handling.SUCCEED;
        rig.zoomHandling = Handling.SUCCEED;
        if (zoomAnswersFirst) {
            heldZoom.answer.succeed(null);
            rig.waitUntil("the zoom is back", 2_000L, () -> rig.indexOfStep("zoom restored on g" + next.generation, 0) >= 0);
            rig.expectNothing(400L);
            assertTrue("the picture still waits, for the answer to the flash call", rig.snapshot().captureWaitsForFlash);
            heldTorch.answer.succeed(null);
        } else {
            heldTorch.answer.succeed(null);
            rig.waitUntil("the capture waits for the zoom now", 2_000L, () -> rig.session.snapshot().captureWaitsForControls);
            rig.expectNothing(400L);
            assertEquals("no shutter while the zoom is open", shutterBeforeThePicture, rig.snapshot().shutterCalls);
            heldZoom.answer.succeed(null);
        }
        Report flash = rig.nextFlash(3_000L);
        assertEquals("flash", flash.type);
        Report picture = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "picture", picture.type);
        assertTrue("the flash call is answered before the picture is taken", flash.atMs <= picture.atMs);
        rig.expectNothing(500L);
        Snapshot after = rig.snapshot();
        assertEquals("one shutter call for the one picture", shutterBeforeThePicture + 1, after.shutterCalls);
        assertEquals("torch", after.flashMode);
        assertEquals("CONFIRMED", after.torchLight);
        assertEquals(next.generation, after.generation);
        assertFalse(after.captureParked);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals(shutterBeforeThePicture + 2, rig.snapshot().shutterCalls);
    }

    @Test
    public void fl23_whenTheZoomComesBackAndThenTheFlashAnswersThePictureThatWaitedForBothIsTakenOnce() throws Exception {
        aPictureThatWaitedForTheFlashAndTheZoomIsTakenOnce(true);
    }

    @Test
    public void fl23_whenTheFlashAnswersAndThenTheZoomComesBackThePictureThatWaitedForBothIsTakenOnce() throws Exception {
        aPictureThatWaitedForTheFlashAndTheZoomIsTakenOnce(false);
    }

    /**
     * The other side: a zoom that was given up before the picture was asked for is not what the
     * picture was asked with. Seams: as above; the zoom request fails before the flash call and
     * the picture are made.
     */
    @Test
    public void fl23_aZoomThatWasGivenUpBeforeThePictureWasAskedForDoesNotRejectThePictureThatThenWaitsForAFlashChange() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.HOLD;
        final Snapshot next = aZoomThatIsBeingBroughtBack();
        final ZoomRequest zoom = rig.zoomRequests.get(rig.zoomRequests.size() - 1);
        final long shutterBefore = rig.snapshot().shutterCalls;
        rig.zoomHandling = Handling.SUCCEED;
        zoom.answer.fail(new IllegalStateException("no zoom today"));
        rig.waitUntil("the zoom was given up", 2_000L, () -> rig.indexOfStep("zoom not restored on g" + next.generation, 0) >= 0);
        assertFalse(rig.snapshot().controlsRestoring);

        final int torchAsked = rig.torchRequests.size();
        rig.setFlashMode("torch");
        rig.waitUntil("the camera was asked for the torch", 2_000L, () -> rig.torchRequests.size() == torchAsked + 1);
        rig.capture(StillCaptureOptions.of(null, null, null));
        rig.waitUntil("the capture waits for the flash mode change", 2_000L, () -> rig.session.snapshot().captureWaitsForFlash);
        rig.torchHandling = Handling.SUCCEED;
        rig.torchRequests.get(torchAsked).answer.succeed(null);
        assertEquals("flash", rig.nextFlash(3_000L).type);
        Report picture = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals("asked for at the ratio in force, and taken at it\n" + rig.timeline(), "picture", picture.type);
        assertEquals(shutterBefore + 1, rig.snapshot().shutterCalls);
        rig.expectNothing(300L);
    }

    /**
     * Seams: as above, on the smallest still stream. Zoom and flash both come; the picture then
     * needs a larger still stream, and the camera that is bound for it is brought back to the
     * torch and to the zoom before the picture is taken, once.
     */
    @Test
    public void fl23_aLargerPictureThatWaitedForTheFlashAndTheZoomIsTakenOnceOnTheLargerStreamWithBothBroughtBackThere() throws Exception {
        final Snapshot next = aPictureAskedForDuringAFlashChangeWhileTheZoomIsBeingBroughtBack(true);
        rig.torchHandling = Handling.SUCCEED;
        rig.zoomHandling = Handling.SUCCEED;
        heldZoom.answer.succeed(null);
        rig.waitUntil("the zoom is back", 2_000L, () -> rig.indexOfStep("zoom restored on g" + next.generation, 0) >= 0);
        heldTorch.answer.succeed(null);
        assertEquals("flash", rig.nextFlash(3_000L).type);
        Report picture = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "picture", picture.type);
        Snapshot after = rig.snapshot();
        assertEquals(GenerationEvidence.Reason.STILL_STREAM, after.reason);
        assertTrue("a generation was begun for the larger stream", after.generation > next.generation);
        assertEquals("one shutter call for the one picture", shutterBeforeThePicture + 1, after.shutterCalls);
        assertEquals("torch", after.flashMode);
        assertEquals("CONFIRMED", after.torchLight);
        int torchRestored = rig.indexOfStep("torch restored on g" + after.generation, 0);
        int zoomRestored = rig.indexOfStep("zoom restored on g" + after.generation, 0);
        int resumed = rig.indexOfStep("capture resumed on g" + after.generation, 0);
        assertTrue(rig.timeline(), torchRestored >= 0 && zoomRestored >= 0 && resumed > torchRestored && resumed > zoomRestored);
        assertTrue(
            "inside the one bound it was given when it was asked for",
            picture.atMs - pictureAskedAtMs < GenerationEvidence.PREVIEW_READY_TIMEOUT_MS
        );
        rig.expectNothing(400L);
    }

    /** Seams: as above; the camera that is bound for the larger stream refuses the zoom. */
    @Test
    public void fl23_aLargerPictureThatWaitedForTheFlashIsRejectedOnceWhenItsZoomCannotBeBroughtBackOnTheLargerStream() throws Exception {
        final Snapshot next = aPictureAskedForDuringAFlashChangeWhileTheZoomIsBeingBroughtBack(true);
        rig.torchHandling = Handling.SUCCEED;
        heldZoom.answer.succeed(null);
        rig.waitUntil("the zoom is back", 2_000L, () -> rig.indexOfStep("zoom restored on g" + next.generation, 0) >= 0);
        rig.zoomHandling = Handling.FAIL;
        heldTorch.answer.succeed(null);
        assertEquals("flash", rig.nextFlash(3_000L).type);
        Report refused = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "pictureError", refused.type);
        assertEquals(CameraXPreviewSession.ERROR_ZOOM_NOT_RESTORED, refused.detail);
        rig.expectNothing(700L);
        Snapshot after = rig.snapshot();
        assertEquals("the shutter was not pressed for it", shutterBeforeThePicture, after.shutterCalls);
        assertEquals("and nothing was written", filesBeforeThePicture, rig.pluginFiles());
        assertFalse(after.captureParked);
        assertTrue(after.ready);
        rig.zoomHandling = Handling.SUCCEED;
        assertEquals("picture", rig.captureAndAwait(pictureAskedFor).type);
        assertEquals(shutterBeforeThePicture + 1, rig.snapshot().shutterCalls);
    }

    /**
     * Seams: as above; the flash call is answered after 3 s, the zoom never, and the bound of the
     * restoration itself is put out of the way. The picture has one bound, the one it was given
     * when it was asked for: the second wait does not give it another. Takes the 10 s of that bound.
     */
    @Test
    public void fl23_aPictureThatWaitsForTheFlashAndThenForTheZoomIsRejectedAtTheOneBoundItWasGivenWhenItWasAskedFor() throws Exception {
        rig.controlsRestoreTimeoutMs = 30_000L;
        rig.flashTimeoutMs = 30_000L;
        aPictureAskedForDuringAFlashChangeWhileTheZoomIsBeingBroughtBack(false);
        SystemClock.sleep(3_000L);
        heldTorch.answer.succeed(null);
        assertEquals("flash", rig.nextFlash(3_000L).type);
        rig.waitUntil("the capture waits for the zoom now", 2_000L, () -> rig.session.snapshot().captureWaitsForControls);
        Report refused = rig.next(GenerationEvidence.PREVIEW_READY_TIMEOUT_MS + 3_000L);
        assertEquals(rig.timeline(), "pictureError", refused.type);
        assertEquals(CameraXPreviewSession.ERROR_FAILED_BEFORE_CAPTURE, refused.detail);
        long waited = refused.atMs - pictureAskedAtMs;
        assertTrue("not before the bound: " + waited, waited >= GenerationEvidence.PREVIEW_READY_TIMEOUT_MS);
        assertTrue("and at it, not at a later one: " + waited, waited < GenerationEvidence.PREVIEW_READY_TIMEOUT_MS + 1_500L);
        heldZoom.answer.succeed(null);
        rig.expectNothing(600L);
        assertEquals("the shutter was never pressed for it", shutterBeforeThePicture, rig.snapshot().shutterCalls);
    }

    // ------------------------------------------------------------------ a torch the camera of the larger stream cannot light at all

    /**
     * Seams: the session starts on the smallest still stream; the lens is said to have a flash
     * unit, and its torch requests are answered at once. The torch is lit and confirmed. Then a
     * picture asks for a larger still stream, and the camera that is bound for it - the same lens
     * - says that it has no flash unit, or cannot be asked. Nothing is requested of it, so no
     * answer will ever fail: the picture, which was asked for in the light of the torch, is
     * rejected all the same, once, before the shutter.
     *
     * @param unreadable the question whether the camera has a flash unit throws, instead of being answered with no
     */
    private void aTorchTheCameraOfTheLargerStreamCannotLightRejectsThePictureOnce(boolean unreadable) throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        Snapshot started = startOnTheSmallestStillStream(config(false, FULL, false, false, false));
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        assertEquals("CONFIRMED", rig.snapshot().torchLight);
        final int torchBefore = rig.torchRequests.size();
        final long shutterBefore = rig.snapshot().shutterCalls;
        final List<String> filesBefore = rig.pluginFiles();

        if (unreadable) {
            rig.flashUnitFailure = new IllegalStateException("the camera of this test cannot be asked");
        } else {
            rig.flashUnitOverride = false;
        }
        int[] box = requestBeyond(started);
        rig.capture(StillCaptureOptions.of(null, box[0], box[1]));
        Report refused = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "pictureError", refused.type);
        assertEquals(CameraXPreviewSession.ERROR_TORCH_NOT_RESTORED, refused.detail);
        rig.expectNothing(700L);
        rig.assertNoFlashOutcomeWithin(100L);

        Snapshot after = rig.snapshot();
        assertEquals("the shutter was not pressed for it", shutterBefore, after.shutterCalls);
        assertEquals("and nothing was written", filesBefore, rig.pluginFiles());
        assertFalse(after.captureParked);
        assertFalse(after.controlsRestoring);
        assertTrue("the generation of the larger stream stays, and the session is usable", after.ready);
        assertEquals(GenerationEvidence.Reason.STILL_STREAM, after.reason);
        assertTrue(after.generation > started.generation);
        assertEquals("the mode says what is the case", "off", after.flashMode);
        assertEquals(ImageCapture.FLASH_MODE_OFF, after.captureFlashMode);
        assertFalse(after.flashUnit);
        List<TorchRequest> asked = new ArrayList<>(rig.torchRequests);
        for (TorchRequest request : asked.subList(torchBefore, asked.size())) {
            assertFalse("the camera was not asked to light anything: " + asked, request.on);
        }
        assertTrue(rig.timeline(), rig.indexOfStep("torch not restored on g" + after.generation, 0) >= 0);
        assertTrue(rig.timeline(), rig.indexOfStep("capture resumed on g" + after.generation, 0) < 0);

        // A fresh picture is asked for with the mode that is in force now, and is taken.
        Report fresh = rig.captureAndAwait(StillCaptureOptions.of(null, box[0], box[1]));
        assertEquals(rig.timeline(), "picture", fresh.type);
        assertEquals("one shutter call, for the fresh picture", shutterBefore + 1, rig.snapshot().shutterCalls);

        // And the next camera that is bound, which says it has a flash unit again, gets everything back.
        rig.flashUnitFailure = null;
        rig.flashUnitOverride = true;
        Snapshot before = rig.snapshot();
        turn(before);
        Snapshot recovered = rig.awaitReadyAfter(before.generation);
        assertEquals("nothing comes back by itself", "off", recovered.flashMode);
        assertEquals(ALL_MODES, rig.supportedFlashModes());
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        assertEquals("torch", rig.snapshot().flashMode);
        assertEquals("CONFIRMED", rig.snapshot().torchLight);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals(shutterBefore + 2, rig.snapshot().shutterCalls);
        rig.expectNothing(300L);
    }

    @Test
    public void fl24_aPictureAskedForInTheLightOfATorchIsRejectedOnceWhenTheCameraOfItsLargerStreamSaysItHasNoFlashUnit() throws Exception {
        aTorchTheCameraOfTheLargerStreamCannotLightRejectsThePictureOnce(false);
    }

    @Test
    public void fl24_theSameWhenTheCameraOfTheLargerStreamCannotBeAskedWhetherItHasAFlashUnit() throws Exception {
        aTorchTheCameraOfTheLargerStreamCannotLightRejectsThePictureOnce(true);
    }

    /**
     * Seams: as above; the torch request of the flash call is held. The picture is asked for while
     * the torch call is open, waits for its answer, and then needs the larger still stream: the
     * torch that call lit is the mode in force, and the camera of the larger stream cannot light it.
     */
    @Test
    public void fl24_theSameForAPictureThatWaitedForTheTorchCallFirstAndThenNeedsTheLargerStream() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.HOLD;
        Snapshot started = startOnTheSmallestStillStream(config(false, FULL, false, false, false));
        final long shutterBefore = started.shutterCalls;
        final List<String> filesBefore = rig.pluginFiles();
        rig.setFlashMode("torch");
        rig.waitUntil("the camera was asked for the torch", 2_000L, () -> rig.torchRequests.size() == 1);
        int[] box = requestBeyond(started);
        rig.capture(StillCaptureOptions.of(null, box[0], box[1]));
        rig.waitUntil("the capture waits for the flash mode change", 2_000L, () -> rig.session.snapshot().captureWaitsForFlash);

        rig.flashUnitOverride = false;
        rig.torchHandling = Handling.SUCCEED;
        rig.torchRequests.get(0).answer.succeed(null);
        assertEquals("the torch call has its own answer", "flash", rig.nextFlash(3_000L).type);
        Report refused = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "pictureError", refused.type);
        assertEquals(CameraXPreviewSession.ERROR_TORCH_NOT_RESTORED, refused.detail);
        rig.expectNothing(700L);
        Snapshot after = rig.snapshot();
        assertEquals("the shutter was not pressed for it", shutterBefore, after.shutterCalls);
        assertEquals("and nothing was written", filesBefore, rig.pluginFiles());
        assertFalse(after.captureParked);
        assertTrue(after.ready);
        assertEquals("off", after.flashMode);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, box[0], box[1])).type);
        assertEquals(shutterBefore + 1, rig.snapshot().shutterCalls);
    }

    /** Seam: the lens is said to have no flash unit, from the start. It never had a mode, so it has lost none. */
    @Test
    public void fl24_aLensThatNeverHadAFlashUnitHasLostNothingAndItsLargerPictureIsTaken() throws Exception {
        rig.flashUnitOverride = false;
        Snapshot started = startOnTheSmallestStillStream(config(false, FULL, false, false, false));
        assertEquals(NO_MODES, rig.supportedFlashModes());
        assertRejectsEveryMode("a lens without a flash unit");
        long shutterBefore = rig.snapshot().shutterCalls;
        int[] box = requestBeyond(started);
        Report picture = rig.captureAndAwait(StillCaptureOptions.of(null, box[0], box[1]));
        assertEquals(rig.timeline(), "picture", picture.type);
        Snapshot after = rig.snapshot();
        assertEquals(GenerationEvidence.Reason.STILL_STREAM, after.reason);
        assertEquals(shutterBefore + 1, after.shutterCalls);
        assertEquals("off", after.flashMode);
        assertTrue(rig.timeline(), rig.indexOfStep("torch not restored", 0) < 0);
        assertRejectsEveryMode("still a lens without a flash unit");
    }

    /**
     * Seams: the lens is said to have a flash unit, and then, for the camera a turn binds, not to
     * have one; torch requests are answered at once. A torch that is lost while no picture waits
     * rejects nothing: the picture that is asked for afterwards is asked for with the mode off.
     * And a camera switch, which ends the mode on purpose, is not a loss at all.
     */
    @Test
    public void fl24_aTorchThatIsLostWhileNoPictureWaitsAndTheOffOfACameraSwitchRejectNoPictureThatIsAskedForLater() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        rig.startAndAwaitReady(config(false, FULL, false, false, false));
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        Snapshot lit = rig.snapshot();
        long shutterBefore = lit.shutterCalls;

        rig.flashUnitOverride = false;
        turn(lit);
        Snapshot turned = rig.awaitReadyAfter(lit.generation);
        assertEquals("the mode says what is the case", "off", turned.flashMode);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals(shutterBefore + 1, rig.snapshot().shutterCalls);

        rig.flashUnitOverride = true;
        turn(turned);
        Snapshot again = rig.awaitReadyAfter(turned.generation);
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        if (rig.lenses()[1] == 0) {
            // No second camera to switch to.
            return;
        }
        assertNull(rig.flip());
        assertEquals("flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
        Snapshot other = rig.snapshot();
        assertTrue(other.generation > again.generation);
        assertEquals("the other lens starts with the flash off", "off", other.flashMode);
        assertTrue(
            "and that is no torch that could not be lit again\n" + rig.timeline(),
            rig.indexOfStep("torch not restored on g" + other.generation, 0) < 0
        );
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals(shutterBefore + 2, rig.snapshot().shutterCalls);
    }

    /** No seam: the camera's own torch. Skipped on a device whose rear camera has no flash unit. */
    @Test
    public void fl21_onARealCameraATorchCallAndAPictureAtTheFirstFrameAfterATurnAndAResumeGetTheTorchThatIsLitAgain() throws Exception {
        assumeTrue("the rear camera of this device has no flash unit", Boolean.TRUE.equals(flashUnitOf(false)));
        rig.startAndAwaitReady(config(false, FULL, false, false, false));
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        Snapshot lit = rig.snapshot();
        assertEquals(TorchState.ON, lit.torchState);

        // A turn, and at the first frame of the new generation a torch call: it resolves when the torch is lit, not before.
        turn(lit);
        Snapshot rebound = rig.awaitReadyAfter(lit.generation);
        boolean wasRestoring = rebound.controlsRestoring;
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        Snapshot confirmed = rig.snapshot();
        assertEquals("resolved means lit", TorchState.ON, confirmed.torchState);
        assertEquals("CONFIRMED", confirmed.torchLight);
        assertTrue(rig.timeline(), rig.indexOfStep("torch restored on g" + rebound.generation, 0) >= 0);

        // A pause and a resume, and at the first frame a picture: it is taken with the torch lit again.
        rig.pause();
        rig.resume();
        Snapshot resumed = rig.awaitReadyAfter(rebound.generation);
        boolean wasRestoringAgain = resumed.controlsRestoring;
        long shutterBefore = resumed.shutterCalls;
        Report picture = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals(rig.timeline(), "picture", picture.type);
        int restored = rig.indexOfStep("torch restored on g" + resumed.generation, 0);
        int waited = rig.indexOfStep("capture resumed on g" + resumed.generation, 0);
        assertTrue("the torch was lit again\n" + rig.timeline(), restored >= 0);
        assertTrue("and a picture that had to wait for it was taken after it\n" + rig.timeline(), waited < 0 || waited > restored);
        assertEquals(TorchState.ON, rig.snapshot().torchState);
        assertEquals("CONFIRMED", rig.snapshot().torchLight);
        assertEquals(shutterBefore + 1, rig.snapshot().shutterCalls);
        Log.i(
            LOG_TAG,
            "CONTROLS fl21: the torch call after the turn " +
                (wasRestoring ? "found the restoration under way" : "found the torch lit already") +
                "; the picture after the resume " +
                (waited >= 0
                    ? "waited for the torch"
                    : wasRestoringAgain
                        ? "was asked for during the restoration"
                        : "found the torch lit already")
        );

        assertEquals("flash", rig.setFlashModeAndAwait("off").type);
        assertEquals(TorchState.OFF, rig.snapshot().torchState);
    }

    // ------------------------------------------------------------------ opacity

    @Test
    public void op01_withEnableOpacityTheAlphaIsThePreviewViewsOwnAndEveryViewThatReplacesItStartsWithIt() throws Exception {
        rig.startAndAwaitReady(config(false, FULL, false, true, false));
        assertEquals(1f, rig.snapshot().viewAlpha, 0f);
        for (float alpha : new float[] { 0f, 0.5f, 1f, 0.25f }) {
            assertTrue(rig.setOpacity(alpha));
            Snapshot snapshot = rig.snapshot();
            assertEquals(alpha, snapshot.viewAlpha, 0f);
            assertEquals(alpha, snapshot.opacity, 0f);
        }
        assertEquals("the container is not dimmed", 1f, rig.callOnMain(() -> rig.session.getContainer().getAlpha()), 0f);
        assertEquals("nor is the host", 1f, rig.callOnMain(() -> rig.activity.root().getAlpha()), 0f);

        Snapshot before = rig.snapshot();
        rig.rotationOverride = before.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        Snapshot rebound = rig.awaitReadyAfter(before.generation);
        assertEquals("the view of the new generation", 0.25f, rebound.viewAlpha, 0f);

        if (rig.lenses()[1] > 0) {
            assertNull(rig.flip());
            assertEquals("flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
            assertEquals("the view of the other lens", 0.25f, rig.snapshot().viewAlpha, 0f);
        }
        Snapshot paused = rig.snapshot();
        rig.pause();
        rig.resume();
        assertEquals("after a resume", 0.25f, rig.awaitReadyAfter(paused.generation).viewAlpha, 0f);

        rig.stop();
        rig.startAndAwaitReady(config(false, FULL, false, true, false));
        assertEquals("a new session starts opaque", 1f, rig.snapshot().viewAlpha, 0f);
        assertEquals(1f, rig.snapshot().opacity, 0f);
    }

    @Test
    public void op02_withoutEnableOpacityNothingChanges() throws Exception {
        rig.startAndAwaitReady(config(false, FULL, false, false, false));
        for (float alpha : new float[] { 0f, 0.3f, 1f }) {
            assertFalse(rig.setOpacity(alpha));
            assertEquals(1f, rig.snapshot().viewAlpha, 0f);
        }
        Snapshot before = rig.snapshot();
        rig.rotationOverride = before.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        assertEquals(1f, rig.awaitReadyAfter(before.generation).viewAlpha, 0f);
    }

    @Test
    public void op03_aPreviewNobodyCanSeeStillDeliversFramesBecomesReadyAgainAndComesBack() throws Exception {
        rig.startAndAwaitReady(config(false, FULL, false, true, false));
        assertTrue(rig.setOpacity(0f));
        assertEquals("sample", rig.sampleAndAwait(85).type);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);

        // A view that is created invisible has to show its first frame like any other.
        Snapshot before = rig.snapshot();
        rig.rotationOverride = before.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        Snapshot rebound = rig.awaitReadyAfter(before.generation);
        assertEquals(0f, rebound.viewAlpha, 0f);
        assertTrue(rebound.ready);
        if (rig.lenses()[1] > 0) {
            assertNull(rig.flip());
            assertEquals("a camera switch with an invisible preview", "flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
            assertEquals(0f, rig.snapshot().viewAlpha, 0f);
        }
        Snapshot paused = rig.snapshot();
        rig.pause();
        rig.resume();
        assertTrue(rig.awaitReadyAfter(paused.generation).ready);
        assertEquals("sample", rig.sampleAndAwait(85).type);

        assertTrue(rig.setOpacity(1f));
        assertEquals(1f, rig.snapshot().viewAlpha, 0f);
        assertTrue("the view shows the camera again", SessionRig.showsContent(rig.previewBitmap()));
    }

    /** Seam: the preferred use-case set fails to bind, so the sample is the picture of the preview view. */
    @Test
    public void op04_theSampleTakenFromThePreviewViewIsNotDimmedByItsOpacity() throws Exception {
        rig.failI0 = true;
        rig.startAndAwaitReady(config(false, FULL, false, true, false));
        assertEquals(BindLadder.Configuration.I1, rig.snapshot().configuration);
        boolean stationary = sceneIsStationary();
        Bitmap opaque = sampleBitmap();
        assertTrue(SessionRig.showsContent(opaque));
        double[] differences = new double[2];
        float[] alphas = { 0f, 0.5f };
        for (int index = 0; index < alphas.length; index++) {
            assertTrue(rig.setOpacity(alphas[index]));
            Bitmap dimmed = sampleBitmap();
            assertEquals(opaque.getWidth(), dimmed.getWidth());
            assertEquals(opaque.getHeight(), dimmed.getHeight());
            assertTrue("alpha " + alphas[index] + ": the sample shows the camera", SessionRig.showsContent(dimmed));
            differences[index] = SessionRig.difference(SessionRig.signature(opaque, 8, 8), SessionRig.signature(dimmed, 8, 8));
            if (stationary) {
                assertTrue(
                    "alpha " + alphas[index] + ": the same picture as with an opaque preview, off by " + differences[index],
                    differences[index] < 6.0
                );
            }
        }
        assertTrue(rig.setOpacity(1f));
        Log.i(
            LOG_TAG,
            "CONTROLS op04: sample from the preview view at alpha 0 and 0.5 differs from the opaque one by " +
                differences[0] +
                " and " +
                differences[1] +
                " levels; scene stationary=" +
                stationary
        );
    }

    @Test
    public void op05_aStillAndASampleAreTheSamePicturesWhateverTheOpacityOfThePreview() throws Exception {
        rig.startAndAwaitReady(config(false, OFFSET, false, true, false));
        boolean stationary = sceneIsStationary();
        Picture opaqueStill = picture(StillCaptureOptions.of(null, null, null));
        Bitmap opaqueSample = sampleBitmap();
        assertTrue(rig.setOpacity(0.2f));
        Picture dimmedStill = picture(StillCaptureOptions.of(null, null, null));
        Bitmap dimmedSample = sampleBitmap();
        assertEquals(opaqueStill.encodedWidth, dimmedStill.encodedWidth);
        assertEquals(opaqueStill.encodedHeight, dimmedStill.encodedHeight);
        assertEquals(opaqueStill.exifOrientation, dimmedStill.exifOrientation);
        assertEquals(opaqueSample.getWidth(), dimmedSample.getWidth());
        assertEquals(opaqueSample.getHeight(), dimmedSample.getHeight());
        double still = SessionRig.difference(
            SessionRig.signature(SessionRig.displayed(opaqueStill), 8, 8),
            SessionRig.signature(SessionRig.displayed(dimmedStill), 8, 8)
        );
        double sample = SessionRig.difference(SessionRig.signature(opaqueSample, 8, 8), SessionRig.signature(dimmedSample, 8, 8));
        if (stationary) {
            assertTrue("the still is not dimmed: off by " + still, still < 6.0);
            assertTrue("the sample is not dimmed: off by " + sample, sample < 6.0);
        }
        Log.i(
            LOG_TAG,
            "CONTROLS op05: at alpha 0.2 the still differs by " +
                still +
                " and the sample by " +
                sample +
                " levels; scene stationary=" +
                stationary
        );
    }

    // ------------------------------------------------------------------ pinch and tap

    @Test
    public void gs01_withoutEnableZoomNoTouchIsLookedAtAndThePreviewTakesNone() throws Exception {
        final Window.Callback original = rig.callOnMain(() -> rig.activity.getWindow().getCallback());
        aLensThatZooms();
        rig.startAndAwaitReady(config(false, OFFSET, false, false, false));
        Snapshot snapshot = rig.snapshot();
        assertFalse(snapshot.gesturesEnabled);
        assertFalse(snapshot.touchObserverInFront);
        assertFalse(snapshot.containerClickable);
        assertSame("the window's callback is not touched", original, rig.callOnMain(() -> rig.activity.getWindow().getCallback()));
        float[] centre = centreOfThePreview();
        rig.pinch(centre[0], centre[1], 200f, 420f, 8);
        rig.tap(centre[0], centre[1]);
        SystemClock.sleep(300L);
        Snapshot after = rig.snapshot();
        assertEquals(0L, after.zoomRequests);
        assertEquals(0L, after.focusRequests);
        assertTrue(rig.zoomRequests.isEmpty());
        assertTrue(rig.focusActions.isEmpty());
        assertEquals(snapshot.zoomRatio, after.zoomRatio, 0f);
    }

    /**
     * On a lens that zooms: no seam, and the ratio is the one the camera reports. On a lens that
     * does not (the log says which): the lens is said to zoom from 1 to 8 and its requests are
     * answered without reaching the camera, and the ratio is the one the session asked for.
     */
    @Test
    public void gs02_aPinchZoomsInProportionToTheFingersStepByStepAndStopsAtTheEndsOfTheLensRange() throws Exception {
        rig.startAndAwaitReady(config(false, FULL, false, false, true));
        Snapshot probe = rig.snapshot();
        assertTrue(probe.gesturesEnabled);
        assertTrue(probe.touchObserverInFront);
        final boolean real = probe.zoomMax - probe.zoomMin > 0.5f;
        if (!real) {
            aLensThatZooms();
        }
        final Snapshot before = rig.snapshot();

        // The system smooths the path of a finger between two frames, so the distance it reports
        // for the last step can be a few pixels more or less than the one that was injected: the
        // ratios are compared with a twentieth to spare.
        final float doubled = ZoomPolicy.clamp(before.zoomRatio * 2f, before.zoomMin, before.zoomMax);
        pinchOnThePreview(200f, 400f);
        rig.waitUntil(
            "the ratio the fingers asked for",
            3_000L,
            () -> Math.abs(zoomOf(rig.session.snapshot(), real) - doubled) < doubled * 0.05f
        );
        List<ZoomRequest> requests = new ArrayList<>(rig.zoomRequests);
        assertTrue("several steps, not one jump: " + requests, requests.size() >= 3);
        float last = before.zoomRatio;
        for (ZoomRequest request : requests) {
            assertTrue("each step further in: " + requests, request.ratio >= last - 0.001f);
            assertTrue("inside the range: " + requests, request.ratio >= before.zoomMin && request.ratio <= before.zoomMax);
            last = request.ratio;
        }
        assertEquals("the last step is where the fingers stopped", doubled, last, doubled * 0.05f);
        assertEquals("and that is what is remembered", last, rig.snapshot().zoomRemembered, 0.001f);

        // A second pinch goes on from where the first one stopped: three quarters as far apart is three quarters of the ratio.
        pinchOnThePreview(400f, 300f);
        final float threeQuarters = ZoomPolicy.clamp(last * 0.75f, before.zoomMin, before.zoomMax);
        rig.waitUntil(
            "three quarters of it",
            3_000L,
            () -> Math.abs(zoomOf(rig.session.snapshot(), real) - threeQuarters) < threeQuarters * 0.05f
        );

        // Together to a tenth of the distance: the wide end.
        pinchOnThePreview(600f, 60f);
        rig.waitUntil("the wide end", 3_000L, () -> Math.abs(zoomOf(rig.session.snapshot(), real) - before.zoomMin) < 0.01f);

        // Apart, again and again: the long end, never beyond.
        for (int attempt = 0; attempt < 8 && zoomOf(rig.snapshot(), real) < before.zoomMax - 0.01f; attempt++) {
            pinchOnThePreview(100f, 800f);
            SystemClock.sleep(200L);
        }
        rig.waitUntil("the long end", 3_000L, () -> Math.abs(zoomOf(rig.session.snapshot(), real) - before.zoomMax) < 0.01f);
        for (ZoomRequest request : new ArrayList<>(rig.zoomRequests)) {
            assertTrue("no request outside the range: " + request, request.ratio >= before.zoomMin && request.ratio <= before.zoomMax);
        }
        int atTheEnd = rig.zoomRequests.size();
        pinchOnThePreview(100f, 800f);
        assertEquals("at the long end a pinch asks for nothing more", atTheEnd, rig.zoomRequests.size());
        assertEquals("no pinch is a tap", 0L, rig.snapshot().focusRequests);

        assertEquals("the preview is usable", "sample", rig.sampleAndAwait(85).type);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        Log.i(
            LOG_TAG,
            "CONTROLS gs02: " +
                (real ? "the camera's own zoom" : "SEAM (this lens does not zoom: " + probe.zoomMin + ".." + probe.zoomMax + ")") +
                ", range " +
                before.zoomMin +
                ".." +
                before.zoomMax +
                ", first pinch 200->400 px asked for " +
                requests +
                ", " +
                rig.zoomRequests.size() +
                " requests in all"
        );
    }

    @SuppressLint("RestrictedApi")
    @Test
    public void gs03_aTapFocusesAtThePointOfThePreviewViewThatWasTouchedOnBothLenses() throws Exception {
        int[] lenses = rig.lenses();
        float[][] fractions = { { 0.5f, 0.5f }, { 0.25f, 0.3f }, { 0.75f, 0.7f } };
        float[][][] points = new float[2][][];
        for (boolean front : new boolean[] { false, true }) {
            if (lenses[front ? 1 : 0] == 0) {
                continue;
            }
            rig.focusActions.clear();
            rig.startAndAwaitReady(config(front, OFFSET, false, false, true));
            int[] view = rig.onScreen(rig.currentView);
            assertTrue("the rectangle starts neither at the left nor at the top: " + Arrays.toString(view), view[0] > 0 && view[1] > 0);
            float[][] seen = new float[fractions.length][];
            for (int index = 0; index < fractions.length; index++) {
                final long expected = index + 1;
                float x = view[0] + fractions[index][0] * view[2];
                float y = view[1] + fractions[index][1] * view[3];
                rig.tap(x, y);
                rig.waitUntil("the tap asked for focus", 2_000L, () -> rig.session.snapshot().focusRequests == expected);
                Snapshot snapshot = rig.snapshot();
                assertEquals("in the view's own pixels, across", fractions[index][0] * view[2], snapshot.focusX, 1.5f);
                assertEquals("in the view's own pixels, down", fractions[index][1] * view[3], snapshot.focusY, 1.5f);
                if (snapshot.focusUnsupported == 0) {
                    assertEquals(rig.focusActions.toString(), index + 1, rig.focusActions.size());
                    FocusMeteringAction action = rig.focusActions.get(index);
                    assertEquals("one point to focus on", 1, action.getMeteringPointsAf().size());
                    assertEquals("and to expose for", 1, action.getMeteringPointsAe().size());
                    assertEquals("the white balance is left alone", 0, action.getMeteringPointsAwb().size());
                    MeteringPoint point = action.getMeteringPointsAf().get(0);
                    seen[index] = new float[] { point.getX(), point.getY() };
                }
            }
            assertEquals("no tap is a pinch", 0L, rig.snapshot().zoomRequests);
            rig.waitUntil("the camera answered the last tap, one way or the other", 8_000L, () -> {
                String outcome = rig.session.snapshot().focusOutcome;
                return outcome != null && !"requested".equals(outcome);
            });
            Log.i(
                LOG_TAG,
                "CONTROLS gs03 " +
                    (front ? "front" : "rear") +
                    ": view " +
                    Arrays.toString(view) +
                    " taps at " +
                    Arrays.deepToString(fractions) +
                    " -> metering points " +
                    Arrays.deepToString(seen) +
                    " last outcome=" +
                    rig.snapshot().focusOutcome +
                    " unsupported=" +
                    rig.snapshot().focusUnsupported
            );
            if (seen[0] != null && seen[1] != null && seen[2] != null) {
                assertEquals("the middle of the view is the middle of what the camera sees", 0.5f, seen[0][0], 0.03f);
                assertEquals(0.5f, seen[0][1], 0.03f);
                assertEquals("two taps opposite each other are opposite each other for the camera", 1f, seen[1][0] + seen[2][0], 0.04f);
                assertEquals(1f, seen[1][1] + seen[2][1], 0.04f);
                assertTrue("and neither is the middle", Math.abs(seen[1][0] - 0.5f) > 0.05f && Math.abs(seen[1][1] - 0.5f) > 0.05f);
                points[front ? 1 : 0] = seen;
            }
            assertEquals("the preview is usable", "sample", rig.sampleAndAwait(85).type);
            assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
            rig.stop();
        }
        if (points[0] != null && points[1] != null) {
            // The front camera's preview is a mirror image: the same place on the screen is, for the
            // camera, the same place in one direction and the opposite one in the other. Mirrored
            // once - not at all would keep both, twice would turn both.
            boolean firstTurns = (points[0][1][0] - 0.5f) * (points[1][1][0] - 0.5f) < 0f;
            boolean secondTurns = (points[0][1][1] - 0.5f) * (points[1][1][1] - 0.5f) < 0f;
            assertTrue(
                "rear " + Arrays.toString(points[0][1]) + " front " + Arrays.toString(points[1][1]) + ": mirrored in exactly one direction",
                firstTurns != secondTurns
            );
        }
    }

    @Test
    public void gs04_aPinchADragALongPressAndACancelledTouchAreNotTaps() throws Exception {
        aLensThatZooms();
        rig.startAndAwaitReady(config(false, FULL, false, false, true));
        float[] centre = centreOfThePreview();
        rig.pinch(centre[0], centre[1], 200f, 320f, 6);
        rig.pinch(centre[0], centre[1], 320f, 200f, 6);
        rig.drag(centre[0], centre[1], centre[0] + 220f, centre[1] + 180f, 8);
        rig.drag(centre[0], centre[1], centre[0], centre[1] - 300f, 8);
        rig.press(centre[0], centre[1], 900L);
        rig.touchAndCancel(centre[0], centre[1]);
        SystemClock.sleep(300L);
        assertEquals("none of them asked for focus", 0L, rig.snapshot().focusRequests);
        assertTrue(rig.focusActions.isEmpty());
        int zoomRequests = rig.zoomRequests.size();
        assertTrue("the pinches were pinches: " + rig.zoomRequests, zoomRequests > 0);
        // One finger moving, however far, is not two.
        rig.drag(centre[0] - 150f, centre[1], centre[0] + 150f, centre[1], 8);
        assertEquals("a drag asks for no zoom", zoomRequests, rig.zoomRequests.size());

        rig.tap(centre[0], centre[1]);
        rig.waitUntil("a tap after all of that is a tap", 2_000L, () -> rig.session.snapshot().focusRequests == 1);
    }

    /** Seam: the lens is said to zoom, so that a pinch that is taken would be seen. */
    @Test
    public void gs05_touchesOutsideThePreviewAndInTheFooterBelowItDoNothing() throws Exception {
        aLensThatZooms();
        for (PreviewGeometry.Request rectangle : new PreviewGeometry.Request[] { OFFSET, FOOTER }) {
            String label = rectangle == FOOTER ? "footer preset" : "offset rectangle";
            rig.zoomRequests.clear();
            rig.startAndAwaitReady(config(false, rectangle, true, false, true));
            int[] view = rig.onScreen(rig.currentView);
            int[] parent = rig.onScreen(rig.activity.root());
            int[] safe = rig.safeArea();
            int bottom = view[1] + view[3];
            assertTrue(
                label + ": there is room below the preview: " + Arrays.toString(view) + " in " + Arrays.toString(parent),
                bottom < parent[1] + parent[3] - 20
            );
            if (rectangle == FOOTER) {
                assertEquals(label + ": the footer is 56 below the preview", Math.round(56 * density()), parent[1] + parent[3] - bottom, 2);
                assertEquals(label + ": the whole width", parent[2], view[2]);
            }
            // In the footer, as near to the preview as a finger gets without being on it.
            float below = Math.min(bottom + 14f, safe[3] - 4f);
            assertTrue(label + ": the footer can be touched: " + Arrays.toString(safe), below > bottom + 2f);
            float across = view[0] + view[2] / 2f;
            rig.tap(across, below);
            rig.pinch(across, below, 200f, 420f, 6);
            if (view[1] > safe[1] + 20) {
                rig.tap(across, (safe[1] + view[1]) / 2f);
            }
            if (view[0] > safe[0] + 20) {
                rig.tap((safe[0] + view[0]) / 2f, view[1] + view[3] / 2f);
            }
            // Begun below the preview and lifted on it: not a touch of the preview's either.
            rig.drag(across, below, across, bottom - 40f, 6);
            SystemClock.sleep(300L);
            Snapshot outside = rig.snapshot();
            assertEquals(label + ": no focus", 0L, outside.focusRequests);
            assertEquals(label + ": no zoom", 0L, outside.zoomRequests);
            assertTrue(rig.zoomRequests.isEmpty());

            rig.tap(across, bottom - 6f);
            rig.waitUntil(label + ": a tap just inside the lower edge is one", 2_000L, () -> rig.session.snapshot().focusRequests == 1);
            assertEquals(label + ": at the place that was touched", view[3] - 6f, rig.snapshot().focusY, 1.5f);
            rig.pinch(across, view[1] + view[3] / 2f, 200f, 420f, 6);
            assertFalse(label + ": and a pinch on the preview is one", rig.zoomRequests.isEmpty());
            Log.i(
                LOG_TAG,
                "CONTROLS gs05 " +
                    label +
                    ": preview " +
                    Arrays.toString(view) +
                    " in parent " +
                    Arrays.toString(parent) +
                    ", touchable " +
                    Arrays.toString(safe)
            );
            rig.stop();
        }
    }

    /** Seams: the lens is said not to zoom; the camera is said to have no focus for the point, and then to fail when asked. */
    @Test
    public void gs06_aLensThatDoesNotZoomAndACameraThatCannotFocusLeaveThePreviewAsItIs() throws Exception {
        rig.zoomRangeOverride = new float[] { 1f, 1f };
        rig.focusSupportedOverride = false;
        rig.startAndAwaitReady(config(false, FULL, false, false, true));
        float[] centre = centreOfThePreview();
        rig.pinch(centre[0], centre[1], 200f, 520f, 8);
        rig.pinch(centre[0], centre[1], 520f, 120f, 8);
        SystemClock.sleep(200L);
        assertTrue("a fixed lens is asked for nothing: " + rig.zoomRequests, rig.zoomRequests.isEmpty());
        assertEquals(0L, rig.snapshot().zoomRequests);

        rig.tap(centre[0], centre[1]);
        rig.waitUntil("the tap was seen", 2_000L, () -> rig.session.snapshot().focusRequests == 1);
        Snapshot unsupported = rig.snapshot();
        assertEquals(1L, unsupported.focusUnsupported);
        assertEquals("unsupported", unsupported.focusOutcome);
        assertTrue("the camera was not asked: " + rig.focusActions, rig.focusActions.isEmpty());

        rig.focusSupportedOverride = true;
        rig.focusHandling = Handling.FAIL;
        rig.tap(centre[0], centre[1]);
        rig.waitUntil("the failure was taken", 2_000L, () -> "failed".equals(rig.session.snapshot().focusOutcome));
        assertEquals(1, rig.focusActions.size());

        assertEquals("the preview is usable", "sample", rig.sampleAndAwait(85).type);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertTrue(rig.ready());
    }

    // ------------------------------------------------------------------ the preview among the host's views

    @Test
    public void gs07_underThePageThePageGetsEveryTouchAndBackAndThePreviewStillZoomsAndFocuses() throws Exception {
        final Window.Callback original = rig.callOnMain(() -> rig.activity.getWindow().getCallback());
        final View page = rig.callOnMain(() -> rig.activity.addPage());
        aLensThatZooms();
        rig.startAndAwaitReady(config(false, OFFSET, true, false, true));
        Snapshot snapshot = rig.snapshot();
        assertEquals("the preview is right under the page", 0, snapshot.containerIndex);
        assertEquals(1, (int) rig.callOnMain(() -> rig.activity.root().indexOfChild(page)));
        assertFalse("under the page the preview takes no touch", snapshot.containerClickable);
        assertTrue(snapshot.touchObserverInFront);
        float[] centre = centreOfThePreview();

        rig.tap(centre[0], centre[1]);
        rig.waitUntil("the tap focused", 2_000L, () -> rig.session.snapshot().focusRequests == 1);
        assertEquals("and the page was clicked", 1, rig.activity.pageClicks);
        assertEquals(Arrays.asList(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), new ArrayList<>(rig.activity.pageTouches));

        rig.activity.pageTouches.clear();
        rig.pinch(centre[0], centre[1], 200f, 400f, 6);
        List<Integer> seen = new ArrayList<>(rig.activity.pageTouches);
        assertEquals("the page saw the whole gesture: " + seen, MotionEvent.ACTION_DOWN, (int) seen.get(0));
        assertEquals(seen.toString(), MotionEvent.ACTION_POINTER_DOWN, (int) seen.get(1));
        assertEquals(seen.toString(), MotionEvent.ACTION_POINTER_UP, (int) seen.get(seen.size() - 2));
        assertEquals(seen.toString(), MotionEvent.ACTION_UP, (int) seen.get(seen.size() - 1));
        assertEquals(seen.toString(), 6, Collections.frequency(seen, MotionEvent.ACTION_MOVE));
        assertTrue("and the preview zoomed", rig.snapshot().zoomRequests > 0);
        assertEquals("a pinch is no tap", 1L, rig.snapshot().focusRequests);

        // What the page makes of a gesture is the page's business; from here on its clicks are counted anew.
        int clicks = rig.activity.pageClicks;
        int[] safe = rig.safeArea();
        rig.tap(safe[2] - 12f, safe[3] - 12f);
        assertEquals("a tap beside the preview is the page's alone", clicks + 1, rig.activity.pageClicks);
        assertEquals(1L, rig.snapshot().focusRequests);

        rig.pressBack();
        assertEquals("BACK reaches the host", 1, rig.activity.backPresses);
        assertFalse("nothing of the preview has the focus", rig.callOnMain(() -> rig.session.getContainer().hasFocus()));
        assertFalse(rig.callOnMain(() -> rig.session.getContainer().isFocusable() && rig.session.getContainer().isFocusableInTouchMode()));

        rig.stop();
        assertSame(
            "the window's callback is the one that was there",
            original,
            rig.callOnMain(() -> rig.activity.getWindow().getCallback())
        );
        assertEquals("and the host's views are as they were", 1, (int) rig.callOnMain(() -> rig.activity.root().getChildCount()));
        assertSame(page, rig.callOnMain(() -> rig.activity.root().getChildAt(0)));
        rig.tap(centre[0], centre[1]);
        assertEquals("the page still gets its touches", clicks + 2, rig.activity.pageClicks);
    }

    @Test
    public void gs08_onTopOfThePageATouchOnThePreviewIsThePreviewsAndWithoutEnableZoomItIsThePages() throws Exception {
        final View page = rig.callOnMain(() -> rig.activity.addPage());
        rig.startAndAwaitReady(config(false, OFFSET, false, false, true));
        Snapshot snapshot = rig.snapshot();
        assertEquals("the preview is over the page", 1, snapshot.containerIndex);
        assertTrue(snapshot.containerClickable);
        float[] centre = centreOfThePreview();

        rig.tap(centre[0], centre[1]);
        rig.waitUntil("the tap focused", 2_000L, () -> rig.session.snapshot().focusRequests == 1);
        assertEquals("the page under the preview was not clicked", 0, rig.activity.pageClicks);

        int[] safe = rig.safeArea();
        rig.tap(safe[2] - 12f, safe[3] - 12f);
        assertEquals("beside the preview the page is clicked", 1, rig.activity.pageClicks);
        assertEquals(1L, rig.snapshot().focusRequests);

        rig.pressBack();
        assertEquals("BACK reaches the host", 1, rig.activity.backPresses);
        assertFalse(rig.callOnMain(() -> rig.session.getContainer().hasFocus()));

        rig.stop();
        assertEquals(1, (int) rig.callOnMain(() -> rig.activity.root().getChildCount()));
        rig.startAndAwaitReady(config(false, OFFSET, false, false, false));
        assertFalse(rig.snapshot().containerClickable);
        rig.tap(centre[0], centre[1]);
        assertEquals("without enableZoom a touch on the preview goes through to the page", 2, rig.activity.pageClicks);
        assertSame(page, rig.callOnMain(() -> rig.activity.root().getChildAt(0)));
    }

    @Test
    public void gs09_theWindowsCallbackIsPutBackAfterEverySessionAndOneThatWasWrappedMeanwhileIsLeftAlone() throws Exception {
        final Window window = rig.activity.getWindow();
        final Window.Callback original = rig.callOnMain(window::getCallback);
        for (int round = 0; round < 4; round++) {
            rig.startAndAwaitReady(config(false, FULL, round % 2 == 0, false, true));
            Window.Callback during = rig.callOnMain(window::getCallback);
            assertTrue(during instanceof PreviewTouchObserver);
            rig.stop();
            assertSame("round " + round, original, rig.callOnMain(window::getCallback));
        }

        rig.startAndAwaitReady(config(false, FULL, true, false, true));
        final PreviewTouchObserver ours = (PreviewTouchObserver) rig.callOnMain(window::getCallback);
        // Somebody else stands in front of it while the preview runs.
        final Window.Callback outer = (Window.Callback) Proxy.newProxyInstance(
            Window.Callback.class.getClassLoader(),
            new Class<?>[] { Window.Callback.class },
            (proxy, method, arguments) -> method.invoke(ours, arguments)
        );
        rig.onMain(() -> window.setCallback(outer));
        float[] centre = centreOfThePreview();
        rig.tap(centre[0], centre[1]);
        rig.waitUntil("touches still arrive through the other one", 2_000L, () -> rig.session.snapshot().focusRequests == 1);

        rig.stop();
        assertSame("what the other one put there is not taken away", outer, rig.callOnMain(window::getCallback));
        assertFalse("and ours shows nothing to anybody any more", ours.isObserving());
        rig.tap(centre[0], centre[1]);
        rig.pressBack();
        assertEquals("the host still gets what it got", 1, rig.activity.backPresses);

        rig.startAndAwaitReady(config(false, FULL, true, false, true));
        rig.tap(centre[0], centre[1]);
        rig.waitUntil("a new session sees touches again", 2_000L, () -> rig.session.snapshot().focusRequests == 1);
        rig.stop();
        rig.onMain(() -> window.setCallback(original));
    }

    // ------------------------------------------------------------------ a pinch that stays a pinch, and only on the preview that is there

    private static void assertNoStepLargerThan(String label, float from, List<ZoomRequest> requests, float most) {
        float last = from;
        for (ZoomRequest request : requests) {
            assertTrue(
                label + ": a jump from " + last + " to " + request.ratio + " in " + requests,
                Math.abs(request.ratio - last) <= most
            );
            last = request.ratio;
        }
    }

    /**
     * Seam: the lens is said to zoom from 1 to 8 and its requests are answered without reaching the
     * camera. The fingers are placed by the test, step by step: together until they are closer
     * than two fingers can be told apart, and apart again.
     *
     * <p>The defect: closer than 24 px the policy answered with the ratio the pinch had begun at,
     * so a pinch that had gone from 4x down to 1x jumped back to 4x when the fingers met.
     */
    @Test
    public void gs10_aPinchThatClosesBelowTheSmallestDistanceStaysWhereItGotToAndComesBackFromThereWithoutAJump() throws Exception {
        aLensThatZooms();
        rig.startAndAwaitReady(config(false, FULL, false, false, true));
        final float[] centre = centreOfThePreview();
        // To about 4x first, so that the pinch below begins away from both ends of the range.
        rig.pinch(centre[0], centre[1], 100f, 400f, 10);
        rig.waitUntil("zoomed to about 4x", 3_000L, () -> Math.abs(rig.session.snapshot().zoomRemembered - 4f) < 0.3f);
        final float start = rig.snapshot().zoomRemembered;
        rig.zoomRequests.clear();

        SessionRig.TwoFingers fingers = rig.twoFingers().landAround(centre[0], centre[1], 200f);
        for (float span : new float[] { 170f, 140f, 110f, 80f, 60f, 40f }) {
            fingers.spanTo(centre[0], centre[1], span);
        }
        List<ZoomRequest> closing = new ArrayList<>(rig.zoomRequests);
        assertTrue("the pinch zoomed out step by step: " + closing, closing.size() >= 4);
        float last = start;
        for (ZoomRequest request : closing) {
            assertTrue("each step further out: " + closing, request.ratio <= last + 0.001f);
            last = request.ratio;
        }
        assertNoStepLargerThan("together", start, closing, start * 0.3f);
        assertEquals("a fifth of the distance is the wide end of this lens", 1f, last, 0.001f);
        assertEquals(1f, rig.snapshot().zoomRemembered, 0.001f);

        // Closer than two fingers can be told apart: nothing is asked for, and what was reached stays.
        for (float span : new float[] { 14f, 9f, 6f, 9f, 14f }) {
            fingers.spanTo(centre[0], centre[1], span);
        }
        assertEquals("no request while the distance says nothing: " + rig.zoomRequests, closing.size(), rig.zoomRequests.size());
        assertEquals("the zoom stays where the pinch brought it", 1f, rig.snapshot().zoomRemembered, 0.001f);

        // Apart again: on from where the fingers are, in proportion to where the pinch began.
        for (float span : new float[] { 40f, 70f, 100f, 130f, 160f, 200f, 230f, 260f, 300f }) {
            fingers.spanTo(centre[0], centre[1], span);
        }
        fingers.lift();
        List<ZoomRequest> all = new ArrayList<>(rig.zoomRequests);
        List<ZoomRequest> opening = all.subList(closing.size(), all.size());
        assertTrue("the pinch zoomed in again step by step: " + opening, opening.size() >= 5);
        assertTrue("from the wide end, not from where the pinch began: " + opening, opening.get(0).ratio < start * 0.6f);
        last = 1f;
        for (ZoomRequest request : opening) {
            assertTrue("each step further in: " + opening, request.ratio >= last - 0.001f);
            last = request.ratio;
        }
        assertNoStepLargerThan("apart", 1f, opening, start * 0.3f);
        assertEquals("one and a half times the distance is one and a half times the ratio", start * 1.5f, last, start * 1.5f * 0.01f);
        assertEquals(last, rig.snapshot().zoomRemembered, 0.001f);
        SystemClock.sleep(200L);
        assertEquals("no pinch is a tap, and lifting the fingers is none either", 0L, rig.snapshot().focusRequests);
        assertTrue(rig.focusActions.isEmpty());
        Log.i(LOG_TAG, "CONTROLS gs10: from " + start + " together " + closing + " apart " + opening);
    }

    /** Seam: the lens is said to zoom from 0.5 to 4 - an ultra-wide lens behind the same camera - and its requests are answered by the test. */
    @Test
    public void gs11_onALensWhoseRangeBeginsBelowOneAPinchGoesDownToItAndBackThroughOneWithoutAJump() throws Exception {
        rig.zoomRangeOverride = new float[] { 0.5f, 4f };
        rig.zoomHandling = Handling.SUCCEED;
        rig.startAndAwaitReady(config(false, FULL, false, false, true));
        Snapshot before = rig.snapshot();
        assertEquals(0.5f, before.zoomMin, 0f);
        assertEquals("the camera's own ratio to begin with", 1f, before.zoomRatio, 0.001f);
        final float[] centre = centreOfThePreview();

        SessionRig.TwoFingers fingers = rig.twoFingers().landAround(centre[0], centre[1], 300f);
        for (float span : new float[] { 270f, 240f, 210f, 180f, 150f, 120f }) {
            fingers.spanTo(centre[0], centre[1], span);
        }
        List<ZoomRequest> closing = new ArrayList<>(rig.zoomRequests);
        assertTrue("below one, step by step: " + closing, closing.size() >= 4);
        float last = 1f;
        for (ZoomRequest request : closing) {
            assertTrue("each step further out: " + closing, request.ratio <= last + 0.001f);
            assertTrue("never below the lens's smallest ratio: " + closing, request.ratio >= 0.5f - 0.001f);
            last = request.ratio;
        }
        assertEquals("half the distance and less is the smallest ratio, which is below one", 0.5f, last, 0.001f);
        assertNoStepLargerThan("together", 1f, closing, 0.2f);

        for (float span : new float[] { 14f, 8f, 14f }) {
            fingers.spanTo(centre[0], centre[1], span);
        }
        assertEquals("no request while the distance says nothing: " + rig.zoomRequests, closing.size(), rig.zoomRequests.size());
        assertEquals(0.5f, rig.snapshot().zoomRemembered, 0.001f);

        for (float span : new float[] { 120f, 180f, 240f, 300f, 360f, 420f, 480f, 540f, 600f }) {
            fingers.spanTo(centre[0], centre[1], span);
        }
        fingers.lift();
        List<ZoomRequest> all = new ArrayList<>(rig.zoomRequests);
        List<ZoomRequest> opening = all.subList(closing.size(), all.size());
        assertTrue("in again step by step: " + opening, opening.size() >= 5);
        last = 0.5f;
        boolean belowOne = false;
        boolean aboveOne = false;
        for (ZoomRequest request : opening) {
            assertTrue("each step further in: " + opening, request.ratio >= last - 0.001f);
            belowOne |= request.ratio < 0.95f;
            aboveOne |= request.ratio > 1.05f;
            last = request.ratio;
        }
        assertTrue("through one, from below it to above it: " + opening, belowOne && aboveOne);
        assertNoStepLargerThan("apart", 0.5f, opening, 0.35f);
        assertEquals("twice the distance is twice the ratio", 2f, last, 0.1f);
        SystemClock.sleep(200L);
        assertEquals("lifting the fingers focuses nothing", 0L, rig.snapshot().focusRequests);
        Log.i(LOG_TAG, "CONTROLS gs11: range 0.5..4, together " + closing + " apart " + opening);
    }

    /**
     * Seam: the lens is said to zoom, so that a pinch that is taken would be seen. The preview is
     * under the page, which is given every touch.
     *
     * <p>The defect: only the first finger was looked at. A second finger in the footer below the
     * preview, or beside an offset preview, made a pinch with it.
     */
    @Test
    public void gs12_aSecondFingerInTheFooterOrBesideAnOffsetPreviewDrivesNoZoomAndThePageStillGetsTheWholeGesture() throws Exception {
        aLensThatZooms();
        rig.onMain(() -> rig.activity.addPage());
        for (PreviewGeometry.Request rectangle : new PreviewGeometry.Request[] { OFFSET, FOOTER }) {
            String label = rectangle == FOOTER ? "footer preset" : "offset rectangle";
            rig.zoomRequests.clear();
            rig.startAndAwaitReady(config(false, rectangle, true, false, true));
            int[] view = rig.onScreen(rig.currentView);
            int[] safe = rig.safeArea();
            int bottom = view[1] + view[3];
            float across = view[0] + view[2] / 2f;
            float onThePreview = bottom - 70f;
            float below = Math.min(bottom + 14f, safe[3] - 4f);
            assertTrue(
                label + ": there is room below the preview: " + Arrays.toString(view) + " in " + Arrays.toString(safe),
                below > bottom + 2f
            );

            // One finger on the preview and staying there; the other lands below it and moves away and back.
            rig.activity.pageTouches.clear();
            SessionRig.TwoFingers fingers = rig.twoFingers().land(across - 90f, onThePreview, across + 40f, below);
            for (float further : new float[] { 80f, 130f, 180f, 110f, 50f }) {
                fingers.moveTo(across - 90f, onThePreview, across + further, below);
            }
            fingers.lift();
            SystemClock.sleep(250L);
            Snapshot outside = rig.snapshot();
            assertEquals(label + ": a finger below the preview makes no pinch: " + rig.zoomRequests, 0L, outside.zoomRequests);
            assertTrue(rig.zoomRequests.isEmpty());
            assertEquals(label + ": and two fingers are no tap", 0L, outside.focusRequests);
            List<Integer> seen = new ArrayList<>(rig.activity.pageTouches);
            assertTrue(label + ": the page saw the gesture: " + seen, seen.size() >= 6);
            assertEquals(seen.toString(), MotionEvent.ACTION_DOWN, (int) seen.get(0));
            assertEquals(seen.toString(), MotionEvent.ACTION_POINTER_DOWN, (int) seen.get(1));
            assertEquals(seen.toString(), MotionEvent.ACTION_POINTER_UP, (int) seen.get(seen.size() - 2));
            assertEquals(seen.toString(), MotionEvent.ACTION_UP, (int) seen.get(seen.size() - 1));
            assertTrue(seen.toString(), Collections.frequency(seen, MotionEvent.ACTION_MOVE) >= 5);

            if (rectangle == OFFSET) {
                // Beside the rectangle, at the height of its middle.
                int right = view[0] + view[2];
                assertTrue(
                    label + ": there is room beside the preview: " + Arrays.toString(view) + " in " + Arrays.toString(safe),
                    right + 70 < safe[2]
                );
                float middle = view[1] + view[3] / 2f;
                SessionRig.TwoFingers beside = rig.twoFingers().land(across, middle, right + 20f, middle);
                for (float further : new float[] { 40f, 60f, 30f }) {
                    beside.moveTo(across, middle, right + further, middle);
                }
                beside.lift();
                SystemClock.sleep(250L);
                assertEquals(label + ": a finger beside the preview makes no pinch: " + rig.zoomRequests, 0L, rig.snapshot().zoomRequests);
                assertEquals(0L, rig.snapshot().focusRequests);
            }

            // Both fingers on the preview: a pinch, as before. And one finger: a tap.
            rig.pinch(across, view[1] + view[3] / 2f, 200f, 420f, 6);
            assertFalse(label + ": two fingers on the preview are a pinch", rig.zoomRequests.isEmpty());
            rig.tap(across, onThePreview);
            rig.waitUntil(label + ": and one is a tap", 2_000L, () -> rig.session.snapshot().focusRequests == 1);
            rig.stop();
        }
    }

    /** The camera asks for another surface: the generation stays, its preview view is replaced. */
    private Snapshot replaceTheView(final Snapshot before) {
        final int requests = rig.surfaceRequests.size();
        assertTrue(rig.callOnMain(() -> rig.surfaceRequests.get(requests - 1).invalidate()));
        rig.waitUntil("the view that replaces the first shows frames", SessionRig.READY_TIMEOUT_MS, () -> {
            Snapshot snapshot = rig.session.snapshot();
            return snapshot.ready && snapshot.slot > before.slot;
        });
        Snapshot after = rig.snapshot();
        assertEquals("the same generation", before.generation, after.generation);
        return after;
    }

    /**
     * Seam: the lens is said to zoom. The camera is made to ask for another surface in the middle
     * of a gesture, which replaces the preview view inside the same generation.
     *
     * <p>The defect: a gesture was ended only with its generation. A finger put down on a view that
     * was then replaced tapped on its replacement, and a pinch went on zooming.
     */
    @Test
    public void gs13_aGestureBegunOnAViewThatWasReplacedDoesNothingOnItsReplacementAndANewGestureThereWorks() throws Exception {
        aLensThatZooms();
        rig.startAndAwaitReady(config(false, FULL, false, false, true));
        final float[] centre = centreOfThePreview();
        final Snapshot first = rig.snapshot();

        // One finger down on the first view, the view is replaced, the finger lifts - a tap by its own times.
        long down = rig.fingerDown(centre[0], centre[1]);
        final Snapshot second = replaceTheView(first);
        rig.fingerUp(down, 60L, centre[0], centre[1]);
        SystemClock.sleep(300L);
        assertEquals("the finger that lifts was put down on a view that is gone", 0L, rig.snapshot().focusRequests);
        assertTrue(rig.focusActions.isEmpty());

        // Two fingers apart on the second view, the view is replaced, the fingers go on: nothing more from them.
        SessionRig.TwoFingers fingers = rig.twoFingers().landAround(centre[0], centre[1], 200f);
        fingers.spanTo(centre[0], centre[1], 240f);
        fingers.spanTo(centre[0], centre[1], 280f);
        rig.waitUntil("the pinch zoomed", 2_000L, () -> !rig.zoomRequests.isEmpty());
        final int asked = rig.zoomRequests.size();
        final float reached = rig.snapshot().zoomRemembered;
        final Snapshot third = replaceTheView(second);
        fingers.spanTo(centre[0], centre[1], 340f);
        fingers.spanTo(centre[0], centre[1], 420f);
        fingers.lift();
        SystemClock.sleep(250L);
        assertEquals("the rest of the pinch asked for nothing: " + rig.zoomRequests, asked, rig.zoomRequests.size());
        assertEquals("the zoom is where it was when the view went", reached, rig.snapshot().zoomRemembered, 0.001f);
        assertEquals(0L, rig.snapshot().focusRequests);
        assertEquals(first.generation, third.generation);

        // A gesture that begins on the view that is there is a gesture.
        rig.pinch(centre[0], centre[1], 200f, 300f, 6);
        assertTrue("a new pinch zooms: " + rig.zoomRequests, rig.zoomRequests.size() > asked);
        rig.tap(centre[0], centre[1]);
        rig.waitUntil("and a new tap focuses", 2_000L, () -> rig.session.snapshot().focusRequests == 1);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
    }

    // ------------------------------------------------------------------ zoom across generations

    /**
     * On a lens that zooms: no seam until the range is narrowed, and the ratio is the one the camera
     * reports. On a lens that does not (the log says which): the lens is said to zoom from 1 to 8
     * and its requests are answered without reaching the camera; what is shown then is what each
     * new generation is asked for.
     */
    @Test
    public void zm01_theZoomStaysAcrossARebindAndAResumeIsKeptInsideTheRangeAndIsNotCarriedToTheOtherLens() throws Exception {
        rig.startAndAwaitReady(config(false, FULL, false, false, true));
        Snapshot probe = rig.snapshot();
        final boolean real = probe.zoomMax - probe.zoomMin > 1.2f;
        if (!real) {
            aLensThatZooms();
        }
        Snapshot before = rig.snapshot();
        pinchOnThePreview(200f, 400f);
        rig.waitUntil("zoomed", 3_000L, () -> zoomOf(rig.session.snapshot(), real) > before.zoomRatio * 1.6f);
        SystemClock.sleep(300L);
        // Where the fingers stopped, as the system reported them.
        final float zoomed = rig.snapshot().zoomRemembered;
        assertEquals(zoomed, zoomOf(rig.snapshot(), real), 0.05f);

        int requests = rig.zoomRequests.size();
        rig.rotationOverride = before.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        Snapshot rebound = rig.awaitReadyAfter(before.generation);
        rig.waitUntil("the new generation has the ratio", 3_000L, () -> Math.abs(zoomOf(rig.session.snapshot(), real) - zoomed) < 0.05f);
        assertTrue(rig.timeline(), rig.indexOfStep("zoom restored on g" + rebound.generation, 0) >= 0);
        assertEquals("asked for once: " + rig.zoomRequests, requests + 1, rig.zoomRequests.size());
        assertEquals(zoomed, rig.zoomRequests.get(requests).ratio, 0.001f);

        rig.pause();
        rig.resume();
        Snapshot resumed = rig.awaitReadyAfter(rebound.generation);
        rig.waitUntil("after a resume too", 3_000L, () -> rig.indexOfStep("zoom restored on g" + resumed.generation, 0) >= 0);
        assertEquals(zoomed, zoomOf(rig.snapshot(), real), 0.05f);
        assertEquals(requests + 2, rig.zoomRequests.size());

        // Seam: the lens is said to reach less far from now on.
        final float narrower = (before.zoomMin + zoomed) / 2f;
        rig.zoomRangeOverride = new float[] { before.zoomMin, narrower };
        rig.rotationOverride = resumed.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        Snapshot clamped = rig.awaitReadyAfter(resumed.generation);
        rig.waitUntil("kept inside the range", 3_000L, () -> rig.indexOfStep("zoom restored on g" + clamped.generation, 0) >= 0);
        assertEquals(narrower, rig.snapshot().zoomRemembered, 0.001f);
        assertEquals(narrower, rig.zoomRequests.get(rig.zoomRequests.size() - 1).ratio, 0.001f);
        assertEquals(narrower, zoomOf(rig.snapshot(), real), 0.05f);
        rig.zoomRangeOverride = real ? null : new float[] { 1f, 8f };

        if (rig.lenses()[1] > 0) {
            assertNull(rig.flip());
            assertEquals("flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
            SystemClock.sleep(400L);
            Snapshot front = rig.snapshot();
            assertTrue("nothing is remembered for the other lens", Float.isNaN(front.zoomRemembered));
            int afterTheSwitch = rig.zoomRequests.size();
            assertEquals("the other lens was asked for nothing: " + rig.zoomRequests, requests + 3, afterTheSwitch);
            assertNull(rig.flip());
            assertEquals("flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
            SystemClock.sleep(400L);
            assertEquals("and nothing comes back on the first one: " + rig.zoomRequests, afterTheSwitch, rig.zoomRequests.size());
            if (real) {
                assertEquals("the camera is where a newly opened one is", before.zoomRatio, rig.snapshot().zoomRatio, 0.01f);
            }
        }
        Log.i(
            LOG_TAG,
            "CONTROLS zm01: " +
                (real ? "the camera's own zoom" : "SEAM (this lens does not zoom: " + probe.zoomMin + ".." + probe.zoomMax + ")") +
                ", zoom " +
                zoomed +
                " kept across g" +
                before.generation +
                " -> g" +
                rebound.generation +
                " -> g" +
                resumed.generation +
                ", then " +
                narrower +
                " on g" +
                clamped.generation +
                "; requests " +
                rig.zoomRequests
        );
    }

    /** Seam: the session starts on the smallest still stream, so that a larger one exists to move to. */
    @Test
    public void zm02_aZoomedPictureThatNeedsALargerStillStreamShowsWhatThePreviewShowedWhenTheShutterWasPressed() throws Exception {
        Snapshot started = startOnTheSmallestStillStream(config(false, FULL, false, false, true));
        assumeTrue("this lens does not zoom: " + started.zoomMin + ".." + started.zoomMax, started.zoomMax - started.zoomMin > 1.2f);
        boolean stationary = sceneIsStationary();
        Bitmap wide = sampleBitmap();
        pinchOnThePreview(200f, 400f);
        rig.waitUntil("zoomed", 3_000L, () -> rig.session.snapshot().zoomRatio > started.zoomRatio * 1.6f);
        SystemClock.sleep(500L);
        // Where the fingers stopped, as the system reported them.
        final float zoomed = rig.snapshot().zoomRemembered;
        assertEquals(zoomed, rig.snapshot().zoomRatio, 0.05f);
        Bitmap framed = sampleBitmap();

        int[] box = requestBeyond(started);
        Picture large = picture(StillCaptureOptions.of(null, box[0], box[1]));
        Snapshot upgraded = rig.snapshot();
        assertTrue("a larger still stream was bound", upgraded.generation > started.generation);
        assertEquals(GenerationEvidence.Reason.STILL_STREAM, upgraded.reason);
        assertEquals("the zoom of the generation before", zoomed, upgraded.zoomRatio, 0.05f);
        int restored = rig.indexOfStep("zoom restored on g" + upgraded.generation, 0);
        int resumed = rig.indexOfStep("capture resumed on g" + upgraded.generation, 0);
        assertTrue("the zoom was back before the picture was taken\n" + rig.timeline(), restored >= 0 && resumed > restored);
        assertTrue(large.pixels() > (long) started.captureCrop.width() * started.captureCrop.height());
        Bitmap replacement = sampleBitmap();

        Picture repeat = picture(StillCaptureOptions.of(null, box[0], box[1]));
        assertEquals("the repeat binds nothing", upgraded.generation, rig.snapshot().generation);
        Picture byDefault = picture(StillCaptureOptions.of(null, null, null));
        assertEquals(upgraded.generation, rig.snapshot().generation);
        assertEquals(zoomed, rig.snapshot().zoomRatio, 0.05f);

        int[] framedSignature = SessionRig.signature(framed, 8, 8);
        int[] wideSignature = SessionRig.signature(wide, 8, 8);
        double zoomIsReal = SessionRig.difference(framedSignature, SessionRig.signature(middle(wide, started.zoomRatio / zoomed), 8, 8));
        double largeToFramed = SessionRig.difference(SessionRig.signature(SessionRig.displayed(large), 8, 8), framedSignature);
        double largeToWide = SessionRig.difference(SessionRig.signature(SessionRig.displayed(large), 8, 8), wideSignature);
        double replacementToFramed = SessionRig.difference(SessionRig.signature(replacement, 8, 8), framedSignature);
        double repeatToFramed = SessionRig.difference(SessionRig.signature(SessionRig.displayed(repeat), 8, 8), framedSignature);
        double defaultToFramed = SessionRig.difference(SessionRig.signature(SessionRig.displayed(byDefault), 8, 8), framedSignature);
        double framedToWide = SessionRig.difference(framedSignature, wideSignature);
        Log.i(
            LOG_TAG,
            "CONTROLS zm02: zoom " +
                started.zoomRatio +
                " -> " +
                zoomed +
                ", still stream " +
                started.captureResolution +
                " -> " +
                upgraded.captureResolution +
                " (g" +
                started.generation +
                " -> g" +
                upgraded.generation +
                "), pictures large=" +
                large +
                " repeat=" +
                repeat +
                " default=" +
                byDefault +
                "; scene stationary=" +
                stationary +
                "; differences in levels: zoomed preview vs middle of the wide one " +
                zoomIsReal +
                ", zoomed vs wide preview " +
                framedToWide +
                ", large picture vs zoomed preview " +
                largeToFramed +
                " (vs wide " +
                largeToWide +
                "), replacement preview vs zoomed preview " +
                replacementToFramed +
                ", repeat " +
                repeatToFramed +
                ", default " +
                defaultToFramed
        );
        if (framedToWide > 12.0) {
            // The scene has detail enough for a zoomed and an unzoomed view of it to differ. A scene
            // that moves between two pictures adds a few levels to every comparison; it is given
            // more room, and still has to be far nearer to what was framed than to the wide view.
            double share = stationary ? 0.5 : 0.75;
            assertTrue("the zoomed preview is the middle of the wide one: " + zoomIsReal, zoomIsReal < framedToWide * share);
            assertTrue(
                "the picture is what was framed: " + largeToFramed + " (the wide view: " + largeToWide + ")",
                largeToFramed < largeToWide * share
            );
            assertTrue("the preview that replaced it shows the same: " + replacementToFramed, replacementToFramed < framedToWide * share);
            assertTrue("the repeat too: " + repeatToFramed, repeatToFramed < framedToWide * share);
            assertTrue("and the picture without dimensions: " + defaultToFramed, defaultToFramed < framedToWide * share);
        }
    }

    /** Seams: the capture is held on its way by the test; the lens is said to zoom, so that a pinch that is taken would be seen. */
    @Test
    public void zm03_betweenTheShutterAndThePictureNoPinchAndNoTapChangesWhatWasFramed() throws Exception {
        aLensThatZooms();
        rig.startAndAwaitReady(config(false, FULL, false, false, true));
        float[] centre = centreOfThePreview();
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        rig.atSourceJpeg = () -> {
            reached.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        };
        rig.capture(StillCaptureOptions.of(null, null, null));
        assertTrue("the capture is under way", reached.await(10, TimeUnit.SECONDS));
        rig.atSourceJpeg = null;

        rig.pinch(centre[0], centre[1], 200f, 420f, 6);
        rig.tap(centre[0], centre[1]);
        SystemClock.sleep(200L);
        assertTrue("no zoom request while a still is being taken: " + rig.zoomRequests, rig.zoomRequests.isEmpty());
        assertEquals("and no focus request", 0L, rig.snapshot().focusRequests);

        release.countDown();
        assertEquals("picture", rig.next(SessionRig.READY_TIMEOUT_MS).type);
        rig.tap(centre[0], centre[1]);
        rig.waitUntil("afterwards a tap is a tap again", 2_000L, () -> rig.session.snapshot().focusRequests == 1);
        rig.pinch(centre[0], centre[1], 200f, 420f, 6);
        assertFalse("and a pinch a pinch", rig.zoomRequests.isEmpty());
    }

    // ------------------------------------------------------------------ helpers

    /** @return whether the camera2 API says the first camera of that facing has a flash unit; null when there is none */
    private Boolean flashUnitOf(boolean front) throws Exception {
        CameraManager manager = (CameraManager) rig.activity.getSystemService(android.content.Context.CAMERA_SERVICE);
        int wanted = front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == wanted) {
                return Boolean.TRUE.equals(characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
            }
        }
        return null;
    }

    // BEGIN zoom-state seam test (uses a seam the first correction's session does not have: left out of the build that shows the regressions failing there)
    /**
     * Seam: the camera gives no zoom state. The session works with such a camera as with a lens
     * that does not zoom, and that stays so. What it logs when a pinch ends - the line the example
     * app's checks read the zoom range from - says that the range is not known, and does not say
     * 1.0..1.0, which is what a lens says that has measured itself and does not zoom. The second
     * half is that lens: the camera's own zoom state, and a range that is said to be 1..1.
     */
    @Test
    public void zm04_aCameraThatGivesNoZoomStateIsLoggedWithAnUnknownRangeAndALensThatReportsAFixedRangeWithThatRange() throws Exception {
        rig.zoomStateMissing = true;
        rig.startAndAwaitReady(config(false, FULL, false, false, true));
        final Snapshot unknown = rig.snapshot();
        assertFalse("1..1 is what the session works with, not what the lens said", unknown.zoomRangeMeasured);
        assertEquals("the range the session works with is unchanged", 1f, unknown.zoomMin, 0f);
        assertEquals(1f, unknown.zoomMax, 0f);
        pinchOnThePreview(200f, 360f);
        rig.waitUntil("the pinch ended", 2_000L, () -> rig.indexOfStep("pinch ended on g" + unknown.generation, 0) >= 0);
        assertTrue("nothing is asked of a camera whose range is not known: " + rig.zoomRequests, rig.zoomRequests.isEmpty());
        assertTrue(
            rig.timeline(),
            rig.indexOfStep(
                    "pinch ended on g" +
                        unknown.generation +
                        ": zoom ratio=1.0 range=unknown requests=0 (the camera reported no zoom state)",
                    0
                ) >=
                0
        );
        assertTrue("and not as a lens that measured 1..1\n" + rig.timeline(), rig.indexOfStep("range=1.0..1.0", 0) < 0);

        rig.zoomStateMissing = false;
        rig.zoomRangeOverride = new float[] { 1f, 1f };
        Snapshot fixed = rig.snapshot();
        assertTrue("the camera's own zoom state is there", fixed.zoomRangeMeasured);
        final int before = rig.indexOfStep("pinch ended on g", 0);
        pinchOnThePreview(200f, 360f);
        rig.waitUntil("the second pinch ended", 2_000L, () -> rig.indexOfStep("pinch ended on g", before + 1) >= 0);
        assertTrue(rig.timeline(), rig.indexOfStep("range=1.0..1.0 requests=0 (this lens does not zoom)", before + 1) >= 0);
        assertTrue(rig.zoomRequests.toString(), rig.zoomRequests.isEmpty());
    }

    // END zoom-state seam test

    /**
     * Seam: the lens is said to zoom from 1 to 8, and its zoom requests are answered at once
     * without reaching the camera. What a test shows with it is what the session asks for and when.
     */
    private void aLensThatZooms() {
        rig.zoomRangeOverride = new float[] { 1f, 8f };
        rig.zoomHandling = Handling.SUCCEED;
    }

    /** @return the ratio the camera reports, or - with the seam above - the one the session last asked for */
    private static float zoomOf(Snapshot snapshot, boolean real) {
        if (real) {
            return snapshot.zoomRatio;
        }
        return Float.isNaN(snapshot.zoomRemembered) ? snapshot.zoomRatio : snapshot.zoomRemembered;
    }

    private float density() {
        return rig.activity.getResources().getDisplayMetrics().density;
    }

    private float[] centreOfThePreview() {
        int[] view = rig.onScreen(rig.currentView);
        return new float[] { view[0] + view[2] / 2f, view[1] + view[3] / 2f };
    }

    /** Two fingers in the middle of the preview, moved from one distance to another in ten steps. */
    private void pinchOnThePreview(float fromSpan, float toSpan) {
        float[] centre = centreOfThePreview();
        rig.pinch(centre[0], centre[1], fromSpan, toSpan, 10);
    }

    private Snapshot startOnTheSmallestStillStream(CameraXPreviewSession.Config config) {
        rig.smallestStillStreamByDefault = true;
        rig.startAndAwaitReady(config);
        Snapshot snapshot = rig.snapshot();
        assertNotNull(snapshot.stillSizesOnOffer);
        long bound = (long) snapshot.captureCrop.width() * snapshot.captureCrop.height();
        long largest = 0;
        for (int[] size : snapshot.stillSizesOnOffer) {
            int[] usable = StillStreamSelection.usablePart(
                size,
                snapshot.captureRotationDegrees,
                snapshot.rectangleWidth,
                snapshot.rectangleHeight
            );
            largest = Math.max(largest, (long) usable[0] * usable[1]);
        }
        assumeTrue("this camera offers no still stream that shows more than " + snapshot.captureResolution, largest > bound);
        return snapshot;
    }

    /** A request the bound stream cannot serve: twice its visible part in both directions, as a box. */
    private static int[] requestBeyond(Snapshot snapshot) {
        int longEdge = Math.max(snapshot.captureCrop.width(), snapshot.captureCrop.height());
        int shortEdge = Math.min(snapshot.captureCrop.width(), snapshot.captureCrop.height());
        return new int[] { longEdge * 2, shortEdge * 2 };
    }

    private Picture picture(StillCaptureOptions options) throws Exception {
        Report report = rig.captureAndAwait(options);
        assertEquals(rig.timeline(), "picture", report.type);
        return SessionRig.read(report.detail, false);
    }

    private Bitmap sampleBitmap() {
        Report report = rig.sampleAndAwait(90);
        assertEquals(rig.timeline(), "sample", report.type);
        byte[] bytes = Base64.decode(report.detail, Base64.NO_WRAP);
        Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        assertNotNull(bitmap);
        return bitmap;
    }

    /** Two samples a moment apart show the same when the camera looks at something that does not move. */
    private boolean sceneIsStationary() {
        Bitmap first = sampleBitmap();
        SystemClock.sleep(400L);
        Bitmap second = sampleBitmap();
        return SessionRig.difference(SessionRig.signature(first, 8, 8), SessionRig.signature(second, 8, 8)) < 2.0;
    }

    /** @return the middle part of a bitmap: {@code fraction} of its width and of its height */
    private static Bitmap middle(Bitmap bitmap, float fraction) {
        int width = Math.max(8, Math.round(bitmap.getWidth() * fraction));
        int height = Math.max(8, Math.round(bitmap.getHeight() * fraction));
        return Bitmap.createBitmap(bitmap, (bitmap.getWidth() - width) / 2, (bitmap.getHeight() - height) / 2, width, height);
    }
}
