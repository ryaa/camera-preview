package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import androidx.camera.core.CameraState;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.view.PreviewView;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.ahm.capacitor.camera.preview.CameraXPreviewSession.Snapshot;
import com.ahm.capacitor.camera.preview.SessionRig.Report;
import com.ahm.capacitor.camera.preview.SessionRig.Step;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.MethodSorters;

/**
 * The camera session against real CameraX, hosted in a bare activity: no Capacitor bridge and no
 * WebView are involved. Test names begin with the gate they belong to.
 *
 * <p>What these tests can show is what the session reported and when. That each call is settled
 * exactly once is established by the JVM tests of the pure classes; here only "reported once, and
 * nothing more for a while" is observed.
 */
@RunWith(AndroidJUnit4.class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class CameraXPreviewSessionTest {

    private static final String LOG_TAG = "CameraXSessionTest";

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

    // ------------------------------------------------------------------ GEN-I01 … GEN-I08

    @Test
    public void genI01_startIsAnnouncedOnceAndTheSlotsStreamStateStartsIdle() {
        rig.start(SessionRig.defaults());
        assertFalse("not ready while starting", rig.ready());

        Report report = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "started", report.type);
        assertTrue("ready at the moment the start was announced", report.readyThen);
        rig.expectNothing(1_500L);
        assertEquals("announced once", 1, rig.count("started"));

        assertEquals("one surface request, one slot", 1, rig.slotTokens.size());
        assertEquals("nothing had written to the slot's stream state", PreviewView.StreamState.IDLE, rig.initialStates.get(0));

        Snapshot snapshot = rig.snapshot();
        assertTrue(snapshot.ready);
        assertEquals(BindLadder.Configuration.I0, snapshot.configuration);
        assertEquals(PreviewView.ImplementationMode.COMPATIBLE, snapshot.viewMode);
        assertEquals(1, snapshot.slot);
        assertEquals(1, snapshot.containerChildren);
        assertNotNull("the analysis stream is bound", snapshot.analysisResolution);

        int ready = rig.indexOfStep("ready g", 0);
        assertTrue(rig.timeline(), ready > 0);
        for (int index = 0; index < ready; index++) {
            assertFalse("not ready before the first frame: " + rig.steps.get(index), rig.steps.get(index).ready);
        }
    }

    @Test
    public void genI02_rapidFlipsAllSettleAndTheLastGenerationIsTheReadyOne() {
        int[] lenses = rig.lenses();
        assumeTrue("needs a rear and a front camera, found rear=" + lenses[0] + " front=" + lenses[1], lenses[0] > 0 && lenses[1] > 0);
        rig.startAndAwaitReady(SessionRig.defaults());

        // Ten flips, each issued before the previous one can be ready. The gate admits the first;
        // the others are refused at once with the reason the gate has always given.
        int accepted = 0;
        List<String> refusals = new ArrayList<>();
        for (int index = 0; index < 10; index++) {
            String refusal = rig.flip();
            if (refusal == null) {
                accepted++;
            } else {
                refusals.add(refusal);
            }
            SystemClock.sleep(30L);
        }
        assertTrue("at least the first flip was admitted", accepted >= 1);
        for (String refusal : refusals) {
            assertEquals(CaptureCoordinator.ERROR_PREVIEW_NOT_READY, refusal);
        }
        for (int index = 0; index < accepted; index++) {
            assertEquals(rig.timeline(), "flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
        }

        // Ten more, each issued the moment the previous one resolved.
        for (int index = 0; index < 10; index++) {
            assertNull("flip " + index + " admitted", rig.flip());
            Report report = rig.next(SessionRig.READY_TIMEOUT_MS);
            assertEquals(rig.timeline(), "flipped", report.type);
            assertTrue(report.readyThen);
            accepted++;
        }

        rig.expectNothing(800L);
        assertEquals("one outcome per admitted flip", accepted, rig.count("flipped"));
        assertEquals(0, rig.count("flipError"));

        Snapshot last = rig.snapshot();
        assertTrue(last.ready);
        assertEquals(GenerationEvidence.Reason.FLIP, last.reason);
        assertEquals("the lens after " + accepted + " flips", accepted % 2 == 1, last.front);
        assertEquals(1, last.containerChildren);
        assertTrue("the preview shows camera content", SessionRig.showsContent(rig.previewBitmap()));
    }

    @Test
    public void genI03_aViewPortRebindIsNotReadyUntilItsOwnSlotStreams() {
        rig.startAndAwaitReady(SessionRig.defaults());

        // A change of the rectangle's shape.
        Snapshot before = rig.snapshot();
        int mark = rig.steps.size();
        resizeContainer(before.rectangleWidth, (before.rectangleWidth * 2) / 3);
        Snapshot resized = rig.awaitReadyAfter(before.generation);
        assertEquals(GenerationEvidence.Reason.VIEWPORT, resized.reason);
        assertRebindOrder(before, resized, mark);
        assertEquals((before.rectangleWidth * 2) / 3, resized.rectangleHeight);

        // A change of the display rotation alone.
        mark = rig.steps.size();
        rig.rotationOverride = Surface.ROTATION_90;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        Snapshot turned = rig.awaitReadyAfter(resized.generation);
        assertEquals(GenerationEvidence.Reason.VIEWPORT, turned.reason);
        assertRebindOrder(resized, turned, mark);
        assertEquals(Surface.ROTATION_90, turned.viewPortRotation);

        rig.expectNothing(500L);
        assertEquals("nobody was waiting, so nothing was reported", 1, rig.reports.size());
    }

    private void assertRebindOrder(Snapshot before, Snapshot after, int mark) {
        int retired = rig.indexOfStep("retired g" + before.generation, mark);
        int begun = rig.indexOfStep("generation g" + after.generation + " VIEWPORT", mark);
        int bound = rig.indexOfStep("bound g" + after.generation, mark);
        int slot = rig.indexOfStep("slot g" + after.generation + ".1 ", mark);
        int ready = rig.indexOfStep("ready g" + after.generation + ".1 ", mark);
        String timeline = rig.timeline();
        assertTrue(timeline, retired >= 0 && begun >= 0 && bound >= 0 && slot >= 0 && ready >= 0);
        assertTrue("old generation retired before the new one is bound\n" + timeline, retired < bound);
        assertTrue(timeline, begun < bound && bound < slot && slot < ready);
        for (int index = Math.min(retired, begun); index < ready; index++) {
            assertFalse("not ready during the rebind: " + rig.steps.get(index), rig.steps.get(index).ready);
        }
        assertTrue(rig.steps.get(ready).ready);
    }

    @Test
    public void genI04_pauseAndResumeTenTimesIsNeverReadyBeforeTheResumedFirstFrame() {
        rig.startAndAwaitReady(SessionRig.defaults());

        for (int cycle = 1; cycle <= 10; cycle++) {
            Snapshot before = rig.snapshot();
            int mark = rig.steps.size();

            rig.pause();
            assertFalse("cycle " + cycle + ": not ready while paused", rig.ready());
            if (cycle % 2 == 1) {
                SystemClock.sleep(150L);
            }
            rig.resume();

            Snapshot after = rig.awaitReadyAfter(before.generation);
            assertEquals(GenerationEvidence.Reason.RESUME, after.reason);
            int ready = rig.indexOfStep("ready g" + after.generation, mark);
            assertTrue(rig.timeline(), ready > mark);
            for (int index = mark; index < ready; index++) {
                assertFalse("cycle " + cycle + ": " + rig.steps.get(index), rig.steps.get(index).ready);
            }
            assertEquals(1, after.containerChildren);
        }

        rig.expectNothing(500L);
        assertEquals("only the start was ever reported", 1, rig.reports.size());
    }

    @Test
    public void genI05_aSecondSurfaceRequestAfterReadinessGetsANewViewAndReadinessDipsAndReturns() {
        rig.startAndAwaitReady(SessionRig.defaults());
        final Snapshot before = rig.snapshot();
        int mark = rig.steps.size();

        // Tells CameraX that the surface it was given is no longer valid: it asks again.
        assertTrue(rig.callOnMain(() -> rig.surfaceRequests.get(0).invalidate()));

        rig.waitUntil("a second slot of the same generation is ready", SessionRig.READY_TIMEOUT_MS, () -> {
            Snapshot snapshot = rig.session.snapshot();
            return snapshot.generation == before.generation && snapshot.slot == 2 && snapshot.ready;
        });

        int created = rig.indexOfStep("slot g" + before.generation + ".2 ", mark);
        int ready = rig.indexOfStep("ready g" + before.generation + ".2 ", mark);
        assertTrue(rig.timeline(), created >= 0 && ready > created);
        assertFalse("readiness was withdrawn when the new slot appeared", rig.steps.get(created).ready);

        assertEquals("a new view per request", 2, rig.slotTokens.size());
        assertEquals(PreviewView.StreamState.IDLE, rig.initialStates.get(1));
        assertNotEquals("a new preview session", rig.slotTokens.get(0).session, rig.slotTokens.get(1).session);
        assertEquals(1, rig.snapshot().containerChildren);
        assertEquals(1, rig.retiredSources.size());
        assertFalse(hasObservers(rig.retiredSources.get(0)));

        rig.expectNothing(500L);
        assertEquals("nothing was waiting, nothing was settled", 1, rig.reports.size());
    }

    @Test
    public void genI06_aStreamingOfAnOldGenerationDeliveredAfterTheNewBindChangesNothing() {
        rig.holdStreaming.set(1);
        rig.start(SessionRig.defaults());
        rig.waitUntil("the first slot's STREAMING is being held back", SessionRig.READY_TIMEOUT_MS, () -> rig.heldStreaming.size() == 1);
        assertFalse(rig.ready());
        assertEquals("start() is still waiting", 0, rig.reports.size());
        GenerationEvidence.Token old = rig.heldStreamingTokens.get(0);

        // A new bind while the call waits: the rectangle changes shape.
        Snapshot before = rig.snapshot();
        resizeContainer(before.rectangleWidth, (before.rectangleWidth * 2) / 3);

        Report report = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "started", report.type);
        Snapshot after = rig.snapshot();
        assertTrue("resolved by a newer generation", after.generation > old.generation);
        assertEquals(GenerationEvidence.Reason.VIEWPORT, after.reason);

        // Now the old generation's STREAMING arrives.
        rig.onMain(rig.heldStreaming.get(0));
        rig.expectNothing(800L);
        assertEquals(1, rig.count("started"));
        assertTrue(rig.ready());
        assertEquals(after.generation, rig.snapshot().generation);
        assertTrue(rig.timeline(), rig.indexOfStep("STREAMING of " + old + " ignored", 0) >= 0);
    }

    @Test
    public void genI07_theViewShowsCameraContentAtTheMomentStartIsAnnounced() {
        final AtomicReference<Bitmap> shot = new AtomicReference<>();
        // Runs on the main thread inside the announcement itself.
        rig.atStarted.set(() -> shot.set(rig.currentView.getBitmap()));

        rig.start(SessionRig.defaults());
        assertEquals(rig.timeline(), "started", rig.next(SessionRig.READY_TIMEOUT_MS).type);

        assertNotNull("the view had a frame to copy", shot.get());
        assertTrue("and the frame is not blank", SessionRig.showsContent(shot.get()));
    }

    @Test
    public void genI08_afterTwentyGenerationsThereIsOneViewAndNoRetiredObserver() {
        final float density = rig.activity.getResources().getDisplayMetrics().density;
        final int shortEdge = (int) (200 * density);
        final int longEdge = (int) (300 * density);
        rig.startAndAwaitReady(SessionRig.config(false, new PreviewGeometry.Request(0, 0, 200, 300, 0), false, true));
        long firstGeneration = rig.snapshot().generation;

        boolean tall = true;
        for (int index = 1; index <= 20; index++) {
            Snapshot before = rig.snapshot();
            switch (index % 3) {
                case 0:
                    rig.pause();
                    rig.resume();
                    break;
                case 1:
                    tall = !tall;
                    resizeContainer(tall ? shortEdge : longEdge, tall ? longEdge : shortEdge);
                    break;
                default:
                    rig.rotationOverride = before.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
                    rig.onMain(() -> rig.session.requestGeometryCheck());
                    break;
            }
            rig.awaitReadyAfter(before.generation);
        }

        Snapshot end = rig.snapshot();
        assertTrue("twenty generations later", end.generation >= firstGeneration + 20);
        assertEquals("one view in the container", 1, end.containerChildren);
        assertTrue(rig.slotTokens.size() >= 21);
        assertEquals("every slot but the current one was retired", rig.slotTokens.size() - 1, rig.retiredSources.size());
        for (LiveData<PreviewView.StreamState> source : rig.retiredSources) {
            assertFalse("a retired stream-state source still has an observer", hasObservers(source));
        }
        assertEquals("only the start was ever reported", 1, rig.reports.size());
    }

    // ------------------------------------------------------------------ GEN-I09 … GEN-I11: a waiting call across a replacement

    @Test
    public void genI09_aSecondSurfaceRequestBeforeTheFirstStreamedStillResolvesStart() {
        rig.holdSurfaceRequests.set(1);
        rig.start(SessionRig.defaults());
        rig.waitUntil("the first surface request is held", SessionRig.READY_TIMEOUT_MS, () -> rig.heldForwards.size() == 1);
        final GenerationEvidence.Token first = rig.surfaceTokens.get(0);
        SystemClock.sleep(300L);
        assertFalse(rig.ready());
        assertEquals("start() is still waiting", 0, rig.reports.size());

        // The first request is never served; CameraX is made to ask again.
        assertTrue(rig.callOnMain(() -> rig.surfaceRequests.get(0).invalidate()));

        Report report = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "started", report.type);
        long elapsed = report.atMs - rig.startCalledAtMs;
        assertTrue("well inside the 10 s deadline: " + elapsed + " ms", elapsed < 6_000L);

        Snapshot snapshot = rig.snapshot();
        assertEquals("the same generation", first.generation, snapshot.generation);
        assertEquals("its second slot", 2, snapshot.slot);
        assertNotEquals("under a new preview session", first.session, snapshot.session);

        // A late event of the first slot.
        rig.onMain(() -> rig.session.onStreamState(first, PreviewView.StreamState.STREAMING));
        rig.expectNothing(800L);
        assertEquals(1, rig.count("started"));
        assertTrue(rig.ready());
        assertEquals(2, rig.snapshot().slot);
    }

    @Test
    public void genI10_aSecondSurfaceRequestDuringAPendingFlipStillResolvesTheFlip() {
        int[] lenses = rig.lenses();
        assumeTrue("needs a rear and a front camera, found rear=" + lenses[0] + " front=" + lenses[1], lenses[0] > 0 && lenses[1] > 0);
        rig.startAndAwaitReady(SessionRig.defaults());

        final int requestsBefore = rig.surfaceRequests.size();
        rig.holdSurfaceRequests.set(1);
        assertNull(rig.flip());
        rig.waitUntil(
            "the flip generation's first surface request is held",
            SessionRig.READY_TIMEOUT_MS,
            () -> rig.heldForwards.size() == 1
        );
        final GenerationEvidence.Token first = rig.surfaceTokens.get(requestsBefore);

        // A second flip is refused, with the reason the gate's order of checks gives for this state.
        assertEquals(CaptureCoordinator.ERROR_PREVIEW_NOT_READY, rig.flip());

        assertTrue(rig.callOnMain(() -> rig.surfaceRequests.get(requestsBefore).invalidate()));

        Report report = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "flipped", report.type);
        Snapshot snapshot = rig.snapshot();
        assertEquals(first.generation, snapshot.generation);
        assertEquals(2, snapshot.slot);
        assertTrue(snapshot.front);

        rig.onMain(() -> rig.session.onStreamState(first, PreviewView.StreamState.STREAMING));
        rig.expectNothing(800L);
        assertEquals(1, rig.count("flipped"));
        assertEquals(0, rig.count("flipError"));
        assertNull("the next flip is admitted again", rig.callOnMain(() -> rig.session.checkCanFlip()));
    }

    @Test
    public void genI11_aReplacementLateInTheBudgetDoesNotExtendTheDeadline() {
        // No surface request is ever served, so no slot can stream.
        rig.holdSurfaceRequests.set(100);
        rig.start(SessionRig.defaults());
        rig.waitUntil("the first surface request is held", SessionRig.READY_TIMEOUT_MS, () -> rig.heldForwards.size() == 1);

        // Seven seconds into the ten the call has, the slot is replaced.
        SystemClock.sleep(Math.max(0L, rig.startCalledAtMs + 7_000L - SystemClock.uptimeMillis()));
        assertEquals("still waiting", 0, rig.reports.size());
        assertTrue(rig.callOnMain(() -> rig.surfaceRequests.get(0).invalidate()));
        rig.waitUntil("the replacement's surface request is held", 2_500L, () -> rig.heldForwards.size() == 2);
        assertEquals(2, rig.snapshot().slot);

        Report report = rig.next(5_000L);
        assertEquals(rig.timeline(), "startError", report.type);
        assertEquals(CameraXPreviewSession.ERROR_TIMEOUT, report.detail);
        long elapsed = report.atMs - rig.startCalledAtMs;
        // Ten seconds from acceptance. Tolerance: 50 ms early for the few milliseconds between
        // taking the test's timestamp and the acceptance; 800 ms late for a busy main thread.
        assertTrue("rejected " + elapsed + " ms after start() was called", elapsed >= 9_950L && elapsed <= 10_800L);

        assertFalse(rig.ready());
        assertTrue(rig.snapshot().failed);
        rig.expectNothing(1_500L);
        assertEquals(1, rig.reports.size());
    }

    // ------------------------------------------------------------------ GEN: a camera that has failed, and a frame that is late

    private static LiveData<CameraState> cameraIn(int errorCode) {
        MutableLiveData<CameraState> state = new MutableLiveData<>();
        state.setValue(CameraState.create(CameraState.Type.CLOSING, CameraState.StateError.create(errorCode)));
        return state;
    }

    /**
     * The camera's state already carries a critical error when the first frame is reported. The
     * observer that watches the camera is told so the moment it is attached; start() must then be
     * rejected, once, and must not be resolved by that same frame.
     */
    @Test
    public void genI12_aCriticalCameraStateAlreadyThereAtTheFirstFrameRejectsStartOnce() {
        rig.cameraStateOverride = rig.callOnMain(() -> cameraIn(CameraState.ERROR_CAMERA_FATAL_ERROR));
        rig.start(SessionRig.defaults());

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
        assertFalse("not ready when it was rejected", report.readyThen);
        assertFalse(rig.ready());
        assertTrue(rig.snapshot().failed);

        // The frame that came with the failure resolves nothing, and neither does anything later.
        rig.expectNothing(2_000L);
        assertEquals(rig.timeline(), 1, rig.reports.size());
        assertEquals(0, rig.count("started"));
        assertTrue("the frame was seen and discarded\n" + rig.timeline(), rig.indexOfStep("discarded: the camera had failed", 0) >= 0);
    }

    @Test
    public void genI13_aCriticalCameraStateAlreadyThereAtTheFirstFrameOfAFlipRejectsTheFlipOnce() {
        assumeTrue("needs a camera on each side", rig.lenses()[0] > 0 && rig.lenses()[1] > 0);
        rig.startAndAwaitReady(SessionRig.defaults());
        Snapshot before = rig.snapshot();

        // From here on every newly watched camera is one that has already failed.
        rig.cameraStateOverride = rig.callOnMain(() -> cameraIn(CameraState.ERROR_CAMERA_DISABLED));
        assertNull(rig.flip());

        Report report = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "flipError", report.type);
        assertEquals(
            CameraXPreviewSession.ERROR_START_PREFIX +
                CameraXPreviewSession.ERROR_CAMERA_CRITICAL +
                " (code " +
                CameraState.ERROR_CAMERA_DISABLED +
                ")",
            report.detail
        );
        assertFalse(report.readyThen);
        assertFalse(rig.ready());
        assertTrue(rig.snapshot().generation > before.generation);

        rig.expectNothing(2_000L);
        assertEquals("started, then the one rejection of the flip\n" + rig.timeline(), 2, rig.reports.size());
        assertEquals(0, rig.count("flipped"));
    }

    /** The control: an error the camera can recover from fails nothing. */
    @Test
    public void genI14_aRecoverableCameraErrorAtTheFirstFrameDoesNotRejectStart() {
        rig.cameraStateOverride = rig.callOnMain(() -> cameraIn(CameraState.ERROR_CAMERA_IN_USE));
        rig.start(SessionRig.defaults());

        Report report = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "started", report.type);
        assertTrue(rig.ready());
        rig.expectNothing(800L);
    }

    /**
     * Holds the report of the first frame back until the pending call's ten seconds are over, then
     * runs it on the main thread while that thread is still busy - so the deadline's own wake-up,
     * due twenty milliseconds earlier, is waiting behind it in the queue. The frame must not
     * resolve the call.
     */
    private Report deliverTheFirstFrameTwentyMillisecondsLate(final long acceptedAtMs) {
        // acceptedAtMs is taken right after the call returned, so it is not earlier than the moment
        // the deadline was armed: twenty milliseconds after it plus ten seconds is late for certain.
        rig.waitUntil("the first frame's report is held", SessionRig.READY_TIMEOUT_MS, () -> rig.heldStreaming.size() == 1);
        final long[] handledAt = { 0L };
        // Posted a little before the deadline; it then keeps the main thread until 20 ms after it.
        SystemClock.sleep(Math.max(0L, acceptedAtMs + 9_700L - SystemClock.uptimeMillis()));
        rig.onMain(() -> {
            long late = acceptedAtMs + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS + 20L;
            while (SystemClock.uptimeMillis() < late) {
                SystemClock.sleep(2L);
            }
            handledAt[0] = SystemClock.uptimeMillis();
            rig.heldStreaming.get(0).run();
        });
        Report report = rig.next(3_000L);
        Log.i(LOG_TAG, "LATE-FRAME handled " + (handledAt[0] - acceptedAtMs) + " ms after the call; reported " + report);
        assertTrue("the frame was handled after the deadline", handledAt[0] - acceptedAtMs >= GenerationEvidence.PREVIEW_READY_TIMEOUT_MS);
        // The outcome was reported from inside the frame's own handling, not by the wake-up later.
        assertTrue("reported while the frame was handled: " + (report.atMs - handledAt[0]) + " ms", report.atMs - handledAt[0] <= 60L);
        return report;
    }

    @Test
    public void genI15_aFirstFrameHandledAfterTheDeadlineRejectsStartAlthoughTheWakeUpHasNotRun() {
        rig.holdStreaming.set(1);
        rig.start(SessionRig.defaults());

        Report report = deliverTheFirstFrameTwentyMillisecondsLate(rig.startReturnedAtMs);

        assertEquals(rig.timeline(), "startError", report.type);
        assertEquals(CameraXPreviewSession.ERROR_TIMEOUT, report.detail);
        assertFalse(rig.ready());
        assertTrue(rig.snapshot().failed);
        assertTrue(rig.timeline(), rig.indexOfStep("arrived after the deadline", 0) >= 0);
        rig.expectNothing(1_500L);
        assertEquals("one rejection and nothing else\n" + rig.timeline(), 1, rig.reports.size());
    }

    @Test
    public void genI16_aFirstFrameHandledAfterTheDeadlineRejectsAFlipAlthoughTheWakeUpHasNotRun() {
        assumeTrue("needs a camera on each side", rig.lenses()[0] > 0 && rig.lenses()[1] > 0);
        rig.startAndAwaitReady(SessionRig.defaults());

        rig.holdStreaming.set(1);
        final long[] acceptedAt = { 0L };
        rig.onMain(() -> {
            assertNull(rig.session.checkCanFlip());
            rig.session.flip();
            acceptedAt[0] = SystemClock.uptimeMillis();
        });

        Report report = deliverTheFirstFrameTwentyMillisecondsLate(acceptedAt[0]);

        assertEquals(rig.timeline(), "flipError", report.type);
        assertEquals(CameraXPreviewSession.ERROR_TIMEOUT, report.detail);
        assertFalse(rig.ready());
        rig.expectNothing(1_500L);
        assertEquals("started, then the one rejection of the flip\n" + rig.timeline(), 2, rig.reports.size());
        assertEquals(0, rig.count("flipped"));
    }

    // ------------------------------------------------------------------ ONE: a device with one camera, and one that cannot say

    @Test
    public void oneI01_aDeviceWithOnlyARearCameraStartsItsRearCamera() {
        rig.frontAvailable = false;
        rig.startAndAwaitReady(SessionRig.defaults());

        assertTrue(rig.ready());
        assertFalse(rig.snapshot().front);
    }

    /**
     * The Camera1 backend fell back to whichever camera had id 0. This backend does not open a
     * camera other than the one that was asked for: start() is rejected and says why.
     */
    @Test
    public void oneI02_startingACameraTheDeviceDoesNotHaveRejectsAndDoesNotFallBackToTheOther() {
        rig.frontAvailable = false;
        rig.start(SessionRig.config(true, new PreviewGeometry.Request(0, 0, 0, 0, 0), false, true));

        Report report = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "startError", report.type);
        assertEquals("failed to start the camera preview: no front camera is available", report.detail);
        assertFalse(rig.ready());
        assertEquals("nothing was bound", 0, rig.bindAttempts.size());
        rig.expectNothing(1_200L);
        assertEquals(1, rig.reports.size());

        // The other way round as well.
        rig.stop();
        rig.frontAvailable = null;
        rig.rearAvailable = false;
        rig.start(SessionRig.defaults());
        Report rear = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals("startError", rear.type);
        assertEquals("failed to start the camera preview: no rear camera is available", rear.detail);
    }

    /** flip() on a device with one camera has always resolved without switching anything. */
    @Test
    public void oneI03_flipOnADeviceWithOneCameraResolvesAndLeavesThePreviewAsItIs() {
        rig.frontAvailable = false;
        rig.startAndAwaitReady(SessionRig.defaults());
        Snapshot before = rig.snapshot();

        assertNull(rig.flip());

        Report report = rig.next(2_000L);
        assertEquals(rig.timeline(), "flipped", report.type);
        assertTrue("still ready when it was reported", report.readyThen);
        Snapshot after = rig.snapshot();
        assertEquals("no new generation", before.generation, after.generation);
        assertFalse(after.front);
        assertTrue(rig.ready());
        rig.expectNothing(800L);

        // The session is as usable as before.
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
    }

    /** A device that cannot say which cameras it has is not a device without that camera. */
    @Test
    public void oneI04_aFailedAvailabilityQueryRejectsStartWithItsOwnReason() {
        rig.lensQueryFailure = new IllegalStateException("test: the camera service did not answer");
        rig.start(SessionRig.defaults());

        Report report = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "startError", report.type);
        assertEquals(
            "failed to start the camera preview: could not query the rear camera: IllegalStateException: test: the camera service did not answer",
            report.detail
        );
        assertFalse("not the message of a missing camera", report.detail.contains("is available"));
        assertFalse(rig.ready());
        rig.expectNothing(1_200L);
        assertEquals(1, rig.reports.size());
    }

    /**
     * The same during a flip: the session does not take "could not ask" for "there is no other
     * camera" and resolve. It throws to the plugin class, which rejects the call with
     * "failed to flip camera"; the preview stays as it is.
     */
    @Test
    public void oneI05_aFailedAvailabilityQueryDuringAFlipIsAnErrorAndNotASilentSuccess() {
        rig.startAndAwaitReady(SessionRig.defaults());
        Snapshot before = rig.snapshot();
        rig.lensQueryFailure = new IllegalStateException("test: the camera service did not answer");

        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        rig.onMain(() -> {
            assertNull(rig.session.checkCanFlip());
            try {
                rig.session.flip();
            } catch (RuntimeException exception) {
                thrown.set(exception);
            }
        });

        assertNotNull("flip() threw", thrown.get());
        assertTrue(thrown.get() instanceof IllegalStateException);
        assertEquals(
            "could not query the front camera: IllegalStateException: test: the camera service did not answer",
            thrown.get().getMessage()
        );
        rig.expectNothing(1_000L);
        assertEquals("nothing was resolved\n" + rig.timeline(), 0, rig.count("flipped"));
        assertEquals(before.generation, rig.snapshot().generation);
        assertTrue("the preview is untouched", rig.ready());

        // Once the device answers again, the flip works.
        rig.lensQueryFailure = null;
        if (rig.lenses()[1] > 0) {
            assertNull(rig.flip());
            assertEquals("flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
        }
    }

    /**
     * The same on a device that really has no front camera - nothing is simulated here: the answers
     * come from the device. Runs only where that is the case (an emulator started with one camera,
     * for instance); elsewhere it is skipped.
     */
    @Test
    public void oneI06_onADeviceThatReallyHasNoFrontCameraStartRejectsAndFlipResolvesWithoutSwitching() {
        int[] lenses = rig.lenses();
        assumeTrue(
            "needs a device with a rear camera and no front camera; this one has " + Arrays.toString(lenses),
            lenses[0] > 0 && lenses[1] == 0
        );

        rig.start(SessionRig.config(true, new PreviewGeometry.Request(0, 0, 0, 0, 0), false, true));
        Report front = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "startError", front.type);
        assertEquals("failed to start the camera preview: no front camera is available", front.detail);
        assertEquals("nothing was bound", 0, rig.bindAttempts.size());
        rig.expectNothing(1_000L);
        rig.stop();

        rig.startAndAwaitReady(SessionRig.defaults());
        Snapshot before = rig.snapshot();
        assertNull(rig.flip());
        Report flip = rig.next(2_000L);
        assertEquals(rig.timeline(), "flipped", flip.type);
        assertEquals("no new generation", before.generation, rig.snapshot().generation);
        assertFalse(rig.snapshot().front);
        assertTrue(rig.ready());
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        Log.i(
            LOG_TAG,
            "ONE-CAMERA device with lenses " + Arrays.toString(lenses) + ": start(front) rejected, flip resolved without switching"
        );
    }

    // ------------------------------------------------------------------ BND: the bind ladder

    @Test
    public void bndI01_theAnalysisSelectorKeepsSmallerSizesAndTheCamerasOfferVgaOrSmaller() throws Exception {
        for (boolean wide : new boolean[] { true, false }) {
            ResolutionSelector selector = CameraXPreviewSession.analysisSelector(wide);
            assertNull("no filter: every smaller size stays a candidate", selector.getResolutionFilter());
            ResolutionStrategy strategy = selector.getResolutionStrategy();
            assertNotNull(strategy);
            assertEquals(ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER, strategy.getFallbackRule());
            assertEquals(wide ? new Size(1280, 720) : new Size(1280, 960), strategy.getBoundSize());
        }

        CameraManager manager = (CameraManager) rig.activity.getSystemService(android.content.Context.CAMERA_SERVICE);
        String[] ids = manager.getCameraIdList();
        assertTrue("the device has a camera", ids.length > 0);
        for (String id : ids) {
            StreamConfigurationMap map = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            assertNotNull(map);
            Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
            assertNotNull(sizes);
            boolean small = false;
            for (Size size : sizes) {
                small = small || (long) size.getWidth() * size.getHeight() <= 640L * 480L;
            }
            Log.i(LOG_TAG, "BND-I01 camera " + id + " YUV_420_888 sizes " + Arrays.toString(sizes));
            assertTrue("camera " + id + " offers a YUV size of 640x480 or smaller: " + Arrays.toString(sizes), small);
        }

        // And on this device the preferred set binds with an analysis stream within the bound.
        rig.startAndAwaitReady(SessionRig.defaults());
        Snapshot snapshot = rig.snapshot();
        assertEquals(BindLadder.Configuration.I0, snapshot.configuration);
        assertNotNull(snapshot.analysisResolution);
        assertTrue(
            "analysis stream " + snapshot.analysisResolution,
            (long) snapshot.analysisResolution.getWidth() * snapshot.analysisResolution.getHeight() <= 1280L * 960L
        );
    }

    @Test
    public void bndI04_whenThePreferredSetCannotBeBoundTheReducedSetServesEverything() throws Exception {
        rig.failI0 = true;
        rig.startAndAwaitReady(SessionRig.defaults());

        Snapshot snapshot = rig.snapshot();
        assertTrue("isCameraStarted() would be true", snapshot.ready);
        assertEquals(BindLadder.Configuration.I1, snapshot.configuration);
        assertEquals(GenerationEvidence.Reason.FALLBACK, snapshot.reason);
        assertNull("no analysis stream in the reduced set", snapshot.analysisResolution);
        assertEquals(PreviewView.ImplementationMode.COMPATIBLE, snapshot.viewMode);
        assertEquals(Arrays.asList(BindLadder.Configuration.I0, BindLadder.Configuration.I1), new ArrayList<>(rig.bindAttempts));

        Report picture = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals(rig.timeline(), "picture", picture.type);
        assertMatchesRectangle(SessionRig.read(picture.detail, false), snapshot);

        int[] lenses = rig.lenses();
        if (lenses[0] > 0 && lenses[1] > 0) {
            assertNull(rig.flip());
            assertEquals(rig.timeline(), "flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
            Snapshot flipped = rig.snapshot();
            assertTrue(flipped.ready && flipped.front);
            assertEquals(BindLadder.Configuration.I1, flipped.configuration);
            assertEquals("the ladder ran again from the top", 4, rig.bindAttempts.size());
            assertEquals(BindLadder.Configuration.I0, rig.bindAttempts.get(2));
        } else {
            Log.w(LOG_TAG, "BND-I04: the flip leg was not run, cameras rear=" + lenses[0] + " front=" + lenses[1]);
        }

        int attempts = rig.bindAttempts.size();
        Snapshot before = rig.snapshot();
        rig.pause();
        rig.resume();
        Snapshot resumed = rig.awaitReadyAfter(before.generation);
        assertEquals(BindLadder.Configuration.I1, resumed.configuration);
        assertEquals("and again after the resume", attempts + 2, rig.bindAttempts.size());
        assertEquals(BindLadder.Configuration.I0, rig.bindAttempts.get(attempts));

        Report again = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals("picture", again.type);
    }

    @Test
    public void bndI05_whenNothingCanBeBoundStartRejectsWithTheReasonAndNothingHangs() {
        rig.failI0 = true;
        rig.failI1 = true;
        rig.start(SessionRig.defaults());

        Report report = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(rig.timeline(), "startError", report.type);
        assertEquals("failed to start the camera preview: IllegalArgumentException: test: I1 cannot be bound", report.detail);
        assertFalse(rig.ready());
        assertTrue(rig.snapshot().failed);

        // A capture now is refused, once, instead of waiting for a camera that is not there.
        Report capture = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals("pictureError", capture.type);
        assertEquals(CaptureCoordinator.ERROR_NO_CAMERA, capture.detail);
        rig.expectNothing(1_000L);
    }

    // ------------------------------------------------------------------ GEO-E02 and the axis regression

    @Test
    public void geoE02_aTurnOfTheDisplayWithAnUnchangedRectangleBeginsANewGeneration() {
        // A fixed-size square: a turn of the device leaves its dimensions and its aspect alone.
        rig.startAndAwaitReady(SessionRig.config(false, new PreviewGeometry.Request(20, 40, 200, 200, 0), false, true));
        Snapshot before = rig.snapshot();
        assertEquals(before.rectangleWidth, before.rectangleHeight);
        int initialRotation = before.viewPortRotation;
        assertEquals(initialRotation, before.previewTargetRotation);
        assertEquals(initialRotation, before.captureTargetRotation);
        assertEquals(initialRotation, before.analysisTargetRotation);

        int turnedRotation = initialRotation == Surface.ROTATION_90 ? Surface.ROTATION_0 : Surface.ROTATION_90;
        rig.rotationOverride = turnedRotation;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        Snapshot after = rig.awaitReadyAfter(before.generation);

        assertEquals(GenerationEvidence.Reason.VIEWPORT, after.reason);
        assertEquals("the rectangle did not change", before.rectangleWidth, after.rectangleWidth);
        assertEquals(before.rectangleHeight, after.rectangleHeight);
        assertEquals("the view port carries the new rotation", turnedRotation, after.viewPortRotation);
        assertEquals("preview", turnedRotation, after.previewTargetRotation);
        assertEquals("still", turnedRotation, after.captureTargetRotation);
        assertEquals("analysis", turnedRotation, after.analysisTargetRotation);
        assertNotEquals("the frame rotation follows", before.captureRotationDegrees, after.captureRotationDegrees);

        // No change, no new generation.
        rig.onMain(() -> rig.session.requestGeometryCheck());
        SystemClock.sleep(400L);
        assertEquals(after.generation, rig.snapshot().generation);
    }

    /**
     * The rectangle rule on a configuration change, applied to a container that sits in its parent:
     * the recorded Camera1 rule, kept as it is - including what it does to a wide rectangle.
     */
    @Test
    public void geoD19_aConfigurationChangeExchangesTheSidesByTheRecordedRuleAndRebinds() {
        final float density = rig.activity.getResources().getDisplayMetrics().density;
        final int px200 = (int) (200 * density);
        final int px300 = (int) (300 * density);

        // A tall rectangle: its sides are exchanged in landscape and come back in portrait.
        rig.startAndAwaitReady(SessionRig.config(false, new PreviewGeometry.Request(20, 40, 200, 300, 0), false, true));
        Snapshot tall = rig.snapshot();
        assertEquals(px200 + "x" + px300, tall.rectangleWidth + "x" + tall.rectangleHeight);

        Snapshot landscape = changeOrientation(tall, android.content.res.Configuration.ORIENTATION_LANDSCAPE, true);
        assertEquals(px300 + "x" + px200, landscape.rectangleWidth + "x" + landscape.rectangleHeight);
        assertEquals("the origin stays", (int) (20 * density) + "," + (int) (40 * density), containerOrigin());

        Snapshot portrait = changeOrientation(landscape, android.content.res.Configuration.ORIENTATION_PORTRAIT, true);
        assertEquals(px200 + "x" + px300, portrait.rectangleWidth + "x" + portrait.rectangleHeight);
        rig.stop();

        // A wide rectangle: left alone in landscape, and exchanged on the way back to portrait.
        // That is the recorded rule's known defect; it is preserved here, not corrected.
        rig.startAndAwaitReady(SessionRig.config(false, new PreviewGeometry.Request(20, 40, 300, 200, 0), false, true));
        Snapshot wide = rig.snapshot();
        Snapshot wideInLandscape = changeOrientation(wide, android.content.res.Configuration.ORIENTATION_LANDSCAPE, false);
        assertEquals(px300 + "x" + px200, wideInLandscape.rectangleWidth + "x" + wideInLandscape.rectangleHeight);
        Snapshot wideBack = changeOrientation(wideInLandscape, android.content.res.Configuration.ORIENTATION_PORTRAIT, true);
        assertEquals(
            "300 x 200 dp comes back as 200 x 300 dp",
            px200 + "x" + px300,
            wideBack.rectangleWidth + "x" + wideBack.rectangleHeight
        );
        rig.stop();

        // The footer rectangle follows its parent until the first exchange, then has a fixed size.
        rig.startAndAwaitReady(SessionRig.config(false, new PreviewGeometry.Request(0, 0, 0, 0, 56), false, true));
        Snapshot footer = rig.snapshot();
        assertEquals(rig.activity.root().getHeight() - (int) (56 * density), footer.rectangleHeight);
        Snapshot footerInLandscape = changeOrientation(footer, android.content.res.Configuration.ORIENTATION_LANDSCAPE, true);
        assertEquals(
            footer.rectangleHeight + "x" + footer.rectangleWidth,
            footerInLandscape.rectangleWidth + "x" + footerInLandscape.rectangleHeight
        );

        assertEquals("nobody was waiting, so nothing but the three starts was reported", 3, rig.reports.size());
    }

    /**
     * Delivers a configuration change to the session, as the host activity does.
     *
     * @param expectRebind whether the rectangle's shape changes, so that a new generation follows
     */
    private Snapshot changeOrientation(final Snapshot before, final int orientation, boolean expectRebind) {
        rig.onMain(() -> {
            android.content.res.Configuration configuration = new android.content.res.Configuration(
                rig.activity.getResources().getConfiguration()
            );
            configuration.orientation = orientation;
            rig.session.onConfigurationChanged(configuration);
        });
        if (expectRebind) {
            Snapshot after = rig.awaitReadyAfter(before.generation);
            assertEquals(GenerationEvidence.Reason.VIEWPORT, after.reason);
            return after;
        }
        SystemClock.sleep(500L);
        Snapshot after = rig.snapshot();
        assertEquals("no rebind when nothing changed", before.generation, after.generation);
        assertTrue(after.ready);
        return after;
    }

    private String containerOrigin() {
        return rig.callOnMain(() -> {
            View container = rig.session.getContainer();
            return container.getLeft() + "," + container.getTop();
        });
    }

    /**
     * The intent of the consumer patch on the old Camera1 preview-size selection, as a regression
     * for this backend: for non-square rectangles, both lenses and every display rotation, the
     * region each stream contributes has the rectangle's shape once its axes are expressed in
     * display axes - and the picture that comes out has it too. An exchange of axes done twice, or
     * not at all, gives the reciprocal shape and fails here.
     */
    @Test
    public void patch_theVisibleRegionAndThePictureMatchTheRectangleAtEveryRotationForBothLenses() throws Exception {
        int[] lenses = rig.lenses();
        float density = rig.activity.getResources().getDisplayMetrics().density;
        PreviewGeometry.Request[] rectangles = {
            new PreviewGeometry.Request(0, 0, 0, 0, 0), // the whole parent: tall
            new PreviewGeometry.Request(0, 0, 0, 0, 56), // tall, with room for a footer
            new PreviewGeometry.Request(20, 60, 300, 200, 0), // wide
            new PreviewGeometry.Request(20, 60, 160, 280, 0) // tall and small
        };
        int[] rotations = { Surface.ROTATION_0, Surface.ROTATION_90, Surface.ROTATION_180, Surface.ROTATION_270 };

        int checked = 0;
        for (boolean front : new boolean[] { false, true }) {
            if (lenses[front ? 1 : 0] == 0) {
                Log.w(LOG_TAG, "PATCH: no " + (front ? "front" : "rear") + " camera on this device; that lens was not run");
                continue;
            }
            for (PreviewGeometry.Request rectangle : rectangles) {
                rig.rotationOverride = rotations[0];
                rig.startAndAwaitReady(SessionRig.config(front, rectangle, false, true));
                for (int rotation : rotations) {
                    Snapshot snapshot = rig.snapshot();
                    if (snapshot.viewPortRotation != rotation) {
                        rig.rotationOverride = rotation;
                        rig.onMain(() -> rig.session.requestGeometryCheck());
                        snapshot = rig.awaitReadyAfter(snapshot.generation);
                    }
                    assertEquals(rotation, snapshot.viewPortRotation);

                    int displayDegrees = PreviewGeometry.surfaceRotationToDegrees(rotation);
                    int expectedDegrees = PreviewGeometry.relativeRotationDegrees(snapshot.sensorRotationDegrees, displayDegrees, front);
                    assertEquals("frame rotation of the still stream", expectedDegrees, snapshot.captureRotationDegrees);

                    String label =
                        (front ? "front" : "rear") +
                        " R=" +
                        snapshot.rectangleWidth +
                        "x" +
                        snapshot.rectangleHeight +
                        " display=" +
                        displayDegrees +
                        " frame=" +
                        expectedDegrees;
                    assertRegionHasRectangleShape(label + " still", snapshot.captureCrop, snapshot.captureRotationDegrees, snapshot);
                    assertRegionHasRectangleShape(label + " preview", snapshot.previewCrop, snapshot.previewRotationDegrees, snapshot);
                    assertRegionHasRectangleShape(label + " analysis", snapshot.analysisCrop, snapshot.captureRotationDegrees, snapshot);
                    assertPreviewFamilyFollowsTheRectangle(label, snapshot, front);

                    Report picture = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
                    assertEquals(label + "\n" + rig.timeline(), "picture", picture.type);
                    SessionRig.Picture read = SessionRig.read(picture.detail, false);
                    assertMatchesRectangle(read, snapshot);
                    rig.assertPreservingOrientation(label, snapshot, read);

                    Log.i(
                        LOG_TAG,
                        "PATCH " +
                            label +
                            " density=" +
                            density +
                            " sensor=" +
                            snapshot.sensorRotationDegrees +
                            " preview=" +
                            snapshot.previewResolution +
                            " previewCrop=" +
                            snapshot.previewCrop +
                            " still=" +
                            snapshot.captureResolution +
                            " stillCrop=" +
                            snapshot.captureCrop +
                            " analysis=" +
                            snapshot.analysisResolution +
                            " analysisCrop=" +
                            snapshot.analysisCrop +
                            " configuration=" +
                            snapshot.configuration +
                            " picture=" +
                            read
                    );
                    checked++;
                }
                rig.stop();
            }
        }
        assertTrue("at least one lens was checked", checked >= rectangles.length * rotations.length);
    }

    /**
     * The preview stream belongs to the aspect family of the rectangle whenever the camera offers a
     * preview size of that family - not to 4:3 regardless of the view.
     */
    private void assertPreviewFamilyFollowsTheRectangle(String label, Snapshot snapshot, boolean front) throws Exception {
        boolean wide = PreviewGeometry.isWideFamily(snapshot.rectangleWidth, snapshot.rectangleHeight);
        double family = wide ? 16.0 / 9.0 : 4.0 / 3.0;
        CameraManager manager = (CameraManager) rig.activity.getSystemService(android.content.Context.CAMERA_SERVICE);
        boolean offered = false;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || (facing == CameraCharacteristics.LENS_FACING_FRONT) != front) {
                continue;
            }
            StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            for (Size size : map.getOutputSizes(android.graphics.SurfaceTexture.class)) {
                boolean inFamily = Math.abs((double) size.getWidth() / size.getHeight() - family) < 0.02;
                boolean withinPreviewBound = (long) size.getWidth() * size.getHeight() <= 1920L * 1080L;
                offered = offered || (inFamily && withinPreviewBound && size.getWidth() >= 640);
            }
            break;
        }
        if (!offered) {
            Log.w(
                LOG_TAG,
                "PATCH " + label + ": the camera offers no preview size of the " + (wide ? "16:9" : "4:3") + " family; not asserted"
            );
            return;
        }
        double preview = (double) snapshot.previewResolution.getWidth() / snapshot.previewResolution.getHeight();
        assertEquals(
            label + ": preview stream " + snapshot.previewResolution + " for a " + (wide ? "16:9" : "4:3") + "-family rectangle",
            family,
            preview,
            0.02
        );
    }

    private static void assertRegionHasRectangleShape(String label, Rect crop, int rotationDegrees, Snapshot snapshot) {
        assertNotNull(label + ": crop", crop);
        int[] displayed = PreviewGeometry.bufferSizeInDisplayAxes(crop.width(), crop.height(), rotationDegrees);
        double shape = (double) displayed[0] / displayed[1];
        double wanted = (double) snapshot.rectangleWidth / snapshot.rectangleHeight;
        // Two per cent: a crop is cut in whole buffer pixels, and small streams have few of them.
        assertEquals(label + ": crop " + crop + " turned by " + rotationDegrees, wanted, shape, wanted * 0.02);
    }

    private static void assertMatchesRectangle(SessionRig.Picture picture, Snapshot snapshot) {
        double shape = (double) picture.displayedWidth() / picture.displayedHeight();
        double wanted = (double) snapshot.rectangleWidth / snapshot.rectangleHeight;
        assertEquals(
            "picture " + picture + " for R " + snapshot.rectangleWidth + "x" + snapshot.rectangleHeight,
            wanted,
            shape,
            wanted * 0.02
        );
        assertTrue("under the default ceiling: " + picture, picture.pixels() < StillSizePolicy.DEFAULT_PIXEL_BUDGET);
    }

    // ------------------------------------------------------------------ helpers

    private void resizeContainer(final int width, final int height) {
        rig.onMain(() -> {
            View container = rig.session.getContainer();
            ViewGroup.LayoutParams params = container.getLayoutParams();
            params.width = width;
            params.height = height;
            container.setLayoutParams(params);
        });
    }

    private boolean hasObservers(final LiveData<PreviewView.StreamState> source) {
        return rig.callOnMain(source::hasObservers);
    }
}
