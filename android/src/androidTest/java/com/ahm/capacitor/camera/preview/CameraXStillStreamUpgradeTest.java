package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.graphics.Bitmap;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import androidx.camera.core.CameraState;
import androidx.camera.view.PreviewView;
import androidx.lifecycle.MutableLiveData;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.ahm.capacitor.camera.preview.CameraXPreviewSession.Snapshot;
import com.ahm.capacitor.camera.preview.SessionRig.Picture;
import com.ahm.capacitor.camera.preview.SessionRig.Report;
import java.util.ArrayList;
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
 * The larger still stream a capture with both dimensions can make a session bind (the on-demand
 * upgrade; SIZE-E06 in its final form at this level, and every way the wait for it can end).
 *
 * <p>Which sizes a camera offers decides what can be shown with it. Two seams make the tests say the
 * same on every camera with more than one still size. To have a larger stream to move to, a session
 * is started with the <em>smallest</em> still stream as its default - a stand-in for a camera whose
 * default stream is small; everything the camera really offers stays on offer, and the stream the
 * session moves to is a real one. To have nothing to move to, the sizes on offer are cut down to
 * one. Both are named where they are used. What the device's own default and largest streams are is
 * logged by the first test.
 */
@RunWith(AndroidJUnit4.class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class CameraXStillStreamUpgradeTest {

    private static final String LOG_TAG = "CameraXSessionTest";
    private static final PreviewGeometry.Request FULL = new PreviewGeometry.Request(0, 0, 0, 0, 0);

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

    // ------------------------------------------------------------------ what the device has, without any seam

    @Test
    public void upg00_theDevicesOwnStillStreamsAndWhatALargeRequestDoesWithThem() throws Exception {
        int[] lenses = rig.lenses();
        for (boolean front : new boolean[] { false, true }) {
            if (lenses[front ? 1 : 0] == 0) {
                continue;
            }
            // The whole parent, a square, and an upright rectangle of exactly 3:4. On an upright
            // display a 4:3 stream shows all of itself in the last one, so on a camera with a 4:3
            // size above the ceiling the large picture exceeds the ceiling and the capture without
            // dimensions after it is scaled.
            PreviewGeometry.Request[] rectangles = {
                FULL,
                new PreviewGeometry.Request(20, 60, 200, 200, 0),
                new PreviewGeometry.Request(20, 60, 180, 240, 0)
            };
            for (PreviewGeometry.Request rectangle : rectangles) {
                rig.startAndAwaitReady(SessionRig.config(front, rectangle, false, false));
                Snapshot before = rig.snapshot();
                assertNotNull(before.stillSizesOnOffer);
                assertEquals("no requirement at the start", 0, before.stillRequirementLong);
                Picture byDefault = picture(StillCaptureOptions.of(null, null, null));
                assertTrue(byDefault.pixels() < StillSizePolicy.DEFAULT_PIXEL_BUDGET);

                Picture large = picture(StillCaptureOptions.of(null, 8000, 6000));
                Snapshot after = rig.snapshot();
                Picture repeat = picture(StillCaptureOptions.of(null, 8000, 6000));
                Snapshot afterRepeat = rig.snapshot();
                Picture defaultAfter = picture(StillCaptureOptions.of(null, null, null));

                boolean rebound = after.generation != before.generation;
                Log.i(
                    LOG_TAG,
                    "UPGRADE own streams: lens=" +
                        (front ? "front" : "rear") +
                        " R=" +
                        before.rectangleWidth +
                        "x" +
                        before.rectangleHeight +
                        " sizes on offer " +
                        describe(before.stillSizesOnOffer) +
                        " | default stream " +
                        before.captureResolution +
                        " crop " +
                        before.captureCrop +
                        " -> capture({}) " +
                        size(byDefault) +
                        " | capture({8000, 6000}): " +
                        (rebound
                            ? "rebound once to " + after.captureResolution + " crop " + after.captureCrop
                            : "no rebind (no stream gives more)") +
                        " -> " +
                        size(large) +
                        " | repeat -> " +
                        size(repeat) +
                        ", generations " +
                        before.generation +
                        " / " +
                        after.generation +
                        " / " +
                        afterRepeat.generation +
                        " | capture({}) afterwards " +
                        size(defaultAfter)
                );

                assertEquals("the requirement is recorded either way", 8000, after.stillRequirementLong);
                assertEquals(6000, after.stillRequirementShort);
                assertTrue("at most one rebind", after.generation - before.generation <= 1);
                assertEquals("the repeat never rebinds", after.generation, afterRepeat.generation);
                assertEquals(size(large), size(repeat));
                assertTrue("never smaller than the default picture", large.pixels() >= byDefault.pixels());
                double wanted = (double) before.rectangleWidth / before.rectangleHeight;
                assertEquals("the framing of the rectangle", wanted, (double) large.encodedWidth / large.encodedHeight, wanted * 0.02);
                // Nothing this camera has holds 8000 x 6000: the picture is the whole visible part.
                int[] visible = PreviewGeometry.bufferSizeInDisplayAxes(
                    after.captureCrop.width(),
                    after.captureCrop.height(),
                    after.captureRotationDegrees
                );
                assertEquals("the whole visible part of the bound stream", visible[0] + "x" + visible[1], size(large));
                assertTrue(
                    "a capture without both dimensions stays under the ceiling: " + defaultAfter,
                    defaultAfter.pixels() < StillSizePolicy.DEFAULT_PIXEL_BUDGET
                );
                assertEquals(wanted, (double) defaultAfter.encodedWidth / defaultAfter.encodedHeight, wanted * 0.02);
                if ((long) visible[0] * visible[1] >= StillSizePolicy.DEFAULT_PIXEL_BUDGET) {
                    // The visible part of the stream that is bound now is over the ceiling: the
                    // large picture is all of it, and the default picture is that part scaled down.
                    StillSizePolicy.Result scaled = StillSizePolicy.compute(visible[0], visible[1], 0, 0);
                    assertTrue("no ceiling for the explicit request: " + large, large.pixels() >= StillSizePolicy.DEFAULT_PIXEL_BUDGET);
                    assertEquals("scaled to just under the ceiling", scaled.width + "x" + scaled.height, size(defaultAfter));
                    Log.i(
                        LOG_TAG,
                        "UPGRADE over the ceiling: lens=" +
                            (front ? "front" : "rear") +
                            " R=" +
                            before.rectangleWidth +
                            "x" +
                            before.rectangleHeight +
                            " large picture " +
                            size(large) +
                            " (" +
                            large.pixels() +
                            " px), capture({}) afterwards " +
                            size(defaultAfter) +
                            " (" +
                            defaultAfter.pixels() +
                            " px, ceiling " +
                            StillSizePolicy.DEFAULT_PIXEL_BUDGET +
                            ")"
                    );
                }
                rig.stop();
            }
        }
    }

    // ------------------------------------------------------------------ how the camera fills streams of different shapes

    /** How a camera's 16:9 frame and its 4:3 frame relate, measured from the frames themselves. */
    static final class StreamShapes {

        /** The name of the relation that fits best, and how well it fits (0 to 255, lower is closer). */
        String best = "not measured";
        double bestDifference = Double.MAX_VALUE;
        /** True when one frame is the centred part of the other, as on a sensor that honours the platform's contract. */
        boolean centred;
        String description = "not measured";
    }

    /**
     * Takes one full frame from a 16:9 still stream and one from a 4:3 still stream of the same
     * camera and finds out how they relate. The platform requires that streams of different shapes
     * are centred crops of the same picture; the camera library's view port relies on that when a
     * still stream has another shape than the preview stream. A camera that fills its streams
     * another way - by stretching, or by cropping from an edge - shows another region in a still of
     * another shape than in the preview, and there is nothing a client of the camera can do about
     * it.
     */
    private StreamShapes measureStreamShapes(boolean front) throws Exception {
        StreamShapes shapes = new StreamShapes();
        Bitmap[] frames = new Bitmap[2];
        String[] sizes = new String[2];
        int index = 0;
        for (final int[] shape : new int[][] { { 16, 9 }, { 4, 3 } }) {
            rig.smallestStillStreamByDefault = false;
            // Seam: only the largest size of this shape is on offer.
            rig.stillSizes = (offered) -> {
                int[] largest = null;
                for (int[] size : offered) {
                    boolean ofShape = (long) size[0] * shape[1] == (long) size[1] * shape[0];
                    if (ofShape && (largest == null || (long) size[0] * size[1] > (long) largest[0] * largest[1])) {
                        largest = size;
                    }
                }
                List<int[]> only = new ArrayList<>();
                if (largest != null) {
                    only.add(largest);
                }
                return only;
            };
            rig.startAndAwaitReady(SessionRig.config(front, FULL, false, true));
            Snapshot snapshot = rig.snapshot();
            boolean bound =
                (long) snapshot.captureResolution.getWidth() * shape[1] == (long) snapshot.captureResolution.getHeight() * shape[0];
            Report report = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
            byte[] frame = rig.lastSourceJpeg;
            rig.stop();
            rig.stillSizes = null;
            if (!bound || !"picture".equals(report.type) || frame == null) {
                shapes.description =
                    "this camera has no still size of the shape " +
                    shape[0] +
                    ":" +
                    shape[1] +
                    " (bound " +
                    snapshot.captureResolution +
                    ")";
                return shapes;
            }
            frames[index] = android.graphics.BitmapFactory.decodeByteArray(frame, 0, frame.length);
            sizes[index] = frames[index].getWidth() + "x" + frames[index].getHeight();
            index++;
        }
        Bitmap wide = frames[0];
        Bitmap four = frames[1];
        // The frames as the camera delivered them. A camera may deliver them turned; both then are.
        boolean upright = wide.getHeight() > wide.getWidth();
        int[] seenWide = SessionRig.signature(wide, 12, 9);
        int[] seenFour = SessionRig.signature(four, 12, 9);

        // Relation A: the 16:9 frame is a band of the 4:3 frame (the sensor is 4:3 or squarer).
        int band = upright ? (four.getHeight() * 9) / 16 : (four.getWidth() * 9) / 16;
        int spare = (upright ? four.getWidth() : four.getHeight()) - band;
        // Relation B: the 4:3 frame is a part of the 16:9 frame (the sensor is 16:9 or wider).
        int part = upright ? (wide.getWidth() * 4) / 3 : (wide.getHeight() * 4) / 3;
        int rest = (upright ? wide.getHeight() : wide.getWidth()) - part;
        String[] names = {
            "the 16:9 frame is the centred band of the 4:3 frame",
            "the 16:9 frame is the band at the first edge of the 4:3 frame",
            "the 16:9 frame is the band at the last edge of the 4:3 frame",
            "the 4:3 frame is the centred part of the 16:9 frame",
            "the 4:3 frame is the part at the first edge of the 16:9 frame",
            "the 4:3 frame is the part at the last edge of the 16:9 frame",
            "both frames show the same picture, stretched to their shapes"
        };
        double[] differences = new double[names.length];
        for (int relation = 0; relation < 3; relation++) {
            int offset = relation == 0 ? spare / 2 : relation == 1 ? 0 : spare;
            Bitmap cut = upright
                ? Bitmap.createBitmap(four, offset, 0, band, four.getHeight())
                : Bitmap.createBitmap(four, 0, offset, four.getWidth(), band);
            differences[relation] =
                spare >= 0 && band > 0 ? SessionRig.difference(seenWide, SessionRig.signature(cut, 12, 9)) : Double.MAX_VALUE;
        }
        for (int relation = 0; relation < 3; relation++) {
            int offset = relation == 0 ? rest / 2 : relation == 1 ? 0 : rest;
            boolean possible = rest >= 0 && part > 0;
            Bitmap cut = !possible
                ? null
                : upright
                    ? Bitmap.createBitmap(wide, 0, offset, wide.getWidth(), part)
                    : Bitmap.createBitmap(wide, offset, 0, part, wide.getHeight());
            differences[3 + relation] = possible ? SessionRig.difference(seenFour, SessionRig.signature(cut, 12, 9)) : Double.MAX_VALUE;
        }
        differences[6] = SessionRig.difference(seenWide, seenFour);

        StringBuilder all = new StringBuilder();
        for (int relation = 0; relation < names.length; relation++) {
            if (differences[relation] < shapes.bestDifference) {
                shapes.bestDifference = differences[relation];
                shapes.best = names[relation];
                shapes.centred = relation == 0 || relation == 3;
            }
            all
                .append(names[relation])
                .append(": ")
                .append(
                    differences[relation] == Double.MAX_VALUE
                        ? "impossible"
                        : String.valueOf(Math.round(differences[relation] * 10.0) / 10.0)
                )
                .append("; ");
        }
        // A relation counts only when it fits as well as two pictures of the same view do.
        shapes.centred = shapes.centred && shapes.bestDifference < 8.0;
        shapes.description =
            "lens=" + (front ? "front" : "rear") + " frames " + sizes[0] + " and " + sizes[1] + " | " + all + "best: " + shapes.best;
        return shapes;
    }

    /** A measurement that is reported: what the camera does decides what can be compared on it. */
    @Test
    public void upg00_shapes_howThisCameraFillsStreamsOfDifferentShapes() throws Exception {
        int[] lenses = rig.lenses();
        for (boolean front : new boolean[] { false, true }) {
            if (lenses[front ? 1 : 0] == 0) {
                continue;
            }
            StreamShapes shapes = measureStreamShapes(front);
            Log.i(
                LOG_TAG,
                "STREAM-SHAPES " +
                    shapes.description +
                    " | centred crops of one picture, as the platform requires: " +
                    shapes.centred +
                    (shapes.centred
                        ? ""
                        : " -> on this camera a still stream of another shape than the preview stream does not show the preview's region; what such a still shows is not compared with the preview here")
            );
        }
    }

    // ------------------------------------------------------------------ SIZE-E06, final form

    @Test
    public void upg01_aLargeRequestBindsTheSmallestSufficientStreamOnceWaitsForItAndTheRepeatReusesIt() throws Exception {
        StreamShapes shapes = measureStreamShapes(false);
        Snapshot before = startOnTheSmallestStillStream(false, false, false);
        Picture defaultBefore = picture(StillCaptureOptions.of(null, null, null));
        // What the user sees at the moment of asking for more: the composition the rebind has to keep.
        Bitmap previewBeforeTheRequest = rig.previewBitmap();
        assertNotNull(previewBeforeTheRequest);
        int[] shownBefore = SessionRig.signature(previewBeforeTheRequest, 12, 9);
        int[] box = requestBeyond(before);
        int[] expectedStream = expectedStream(before, box);
        int stepsBefore = rig.steps.size();

        Report first = rig.captureAndAwait(StillCaptureOptions.of(null, box[0], box[1]));
        assertEquals(rig.timeline(), "picture", first.type);
        Picture large = SessionRig.read(first.detail, false);
        Snapshot upgraded = rig.snapshot();

        // One new generation, for this reason, with the stream the rule names.
        assertEquals("exactly one rebind\n" + rig.timeline(), before.generation + 1, upgraded.generation);
        assertEquals(GenerationEvidence.Reason.STILL_STREAM, upgraded.reason);
        assertEquals(expectedStream[0] + "x" + expectedStream[1], upgraded.captureResolution.toString());
        assertEquals(box[0], upgraded.stillRequirementLong);
        assertEquals(box[1], upgraded.stillRequirementShort);
        assertEquals("this generation was bound for the requirement", box[0], upgraded.boundRequirementLong);
        assertFalse(upgraded.captureParked);

        // The order of events: parked, bound, ready, resumed - and not ready in between.
        int parked = rig.indexOfStep("capture parked for g" + upgraded.generation, stepsBefore);
        int ready = rig.indexOfStep("ready g" + upgraded.generation, stepsBefore);
        int resumed = rig.indexOfStep("capture resumed on g" + upgraded.generation, stepsBefore);
        assertTrue(rig.timeline(), parked >= 0 && ready > parked && resumed > ready);
        for (int index = parked; index < ready; index++) {
            assertFalse("isCameraStarted() is false during the upgrade: " + rig.steps.get(index), rig.steps.get(index).ready);
        }

        // The picture: inside the box, the rectangle's framing, the size the rule gives, and more than before.
        int[] visible = PreviewGeometry.bufferSizeInDisplayAxes(
            upgraded.captureCrop.width(),
            upgraded.captureCrop.height(),
            upgraded.captureRotationDegrees
        );
        StillSizePolicy.Result planned = StillSizePolicy.compute(visible[0], visible[1], box[0], box[1]);
        assertEquals(planned.width + "x" + planned.height, size(large));
        assertTrue("inside the box: " + large, Math.max(large.encodedWidth, large.encodedHeight) <= box[0]);
        assertTrue("inside the box: " + large, Math.min(large.encodedWidth, large.encodedHeight) <= box[1]);
        double wanted = (double) before.rectangleWidth / before.rectangleHeight;
        assertEquals("the framing of the rectangle", wanted, (double) large.encodedWidth / large.encodedHeight, wanted * 0.02);
        assertTrue(
            "more pixels than the session gave before: " + large + " after " + defaultBefore,
            large.pixels() > defaultBefore.pixels()
        );
        if (planned.pixels() >= StillSizePolicy.DEFAULT_PIXEL_BUDGET) {
            assertTrue("no ceiling applies to an explicit request", large.pixels() >= StillSizePolicy.DEFAULT_PIXEL_BUDGET);
        }

        // The repeat is served by the stream that is bound.
        Picture repeat = picture(StillCaptureOptions.of(null, box[0], box[1]));
        Snapshot afterRepeat = rig.snapshot();
        assertEquals("the repeat does not rebind", upgraded.generation, afterRepeat.generation);
        assertEquals(size(large), size(repeat));
        // The same numbers the other way round are the same request.
        Picture turned = picture(StillCaptureOptions.of(null, box[1], box[0]));
        assertEquals(upgraded.generation, rig.snapshot().generation);
        assertEquals(size(large), size(turned));

        // A capture without both dimensions stays under the ceiling, also on the larger stream.
        Picture defaultAfter = picture(StillCaptureOptions.of(null, null, null));
        Picture oneDimension = picture(StillCaptureOptions.of(null, box[0], null));
        assertTrue("under the ceiling: " + defaultAfter, defaultAfter.pixels() < StillSizePolicy.DEFAULT_PIXEL_BUDGET);
        assertEquals("one dimension alone is no request", size(defaultAfter), size(oneDimension));
        assertEquals(wanted, (double) defaultAfter.encodedWidth / defaultAfter.encodedHeight, wanted * 0.02);
        StillSizePolicy.Result plannedDefault = StillSizePolicy.compute(visible[0], visible[1], 0, 0);
        assertEquals(plannedDefault.width + "x" + plannedDefault.height, size(defaultAfter));
        assertEquals(upgraded.generation, rig.snapshot().generation);

        // What it shows: the larger stream - of whatever shape - gives the same view as before, not
        // a wider or a shifted one. Asserted when the scene stands still and is not symmetric.
        int[] seenBefore = SessionRig.signature(SessionRig.displayed(defaultBefore), 12, 9);
        int[] seenLarge = SessionRig.signature(SessionRig.displayed(large), 12, 9);
        double stability = SessionRig.difference(seenLarge, SessionRig.signature(SessionRig.displayed(repeat), 12, 9));
        double asymmetry = SessionRig.difference(
            seenLarge,
            SessionRig.signature(CameraXSampleTest.mirrored(SessionRig.displayed(large)), 12, 9)
        );
        double toBefore = SessionRig.difference(seenBefore, seenLarge);
        double toDefaultAfter = SessionRig.difference(seenLarge, SessionRig.signature(SessionRig.displayed(defaultAfter), 12, 9));
        Bitmap preview = rig.previewBitmap();
        int[] shownAfter = SessionRig.signature(preview, 12, 9);
        double toPreview = SessionRig.difference(seenLarge, shownAfter);
        // The preview before the request against the settled preview after the rebind: the same
        // view of the scene, or the rebind moved what the user had framed.
        double previewAcrossTheRebind = SessionRig.difference(shownBefore, shownAfter);
        boolean comparable = stability < 1.5 && asymmetry > 16.0;
        // The still streams of this test can have another shape than the preview stream. Whether
        // such a still shows the preview's region is the camera's doing; see measureStreamShapes.
        boolean sameShapeAsPreview =
            sameShape(upgraded.captureResolution, upgraded.previewResolution) &&
            sameShape(before.captureResolution, before.previewResolution);
        boolean comparableWithPreview = comparable && (sameShapeAsPreview || shapes.centred);
        Log.i(
            LOG_TAG,
            "UPGRADE-CONTENT upg01 still streams " +
                before.captureResolution +
                " -> " +
                upgraded.captureResolution +
                " next to the preview stream " +
                upgraded.previewResolution +
                "; camera: " +
                shapes.best +
                " (" +
                (Math.round(shapes.bestDifference * 10.0) / 10.0) +
                "); compared with the preview: " +
                comparableWithPreview +
                " stability=" +
                stability +
                " asymmetry=" +
                asymmetry +
                " large~default before=" +
                toBefore +
                " large~default afterwards=" +
                toDefaultAfter +
                " large~preview=" +
                toPreview +
                " preview before the request~preview after the rebind=" +
                previewAcrossTheRebind +
                " asserted=" +
                comparable
        );
        if (comparable) {
            assertTrue(
                "the preview shows after the rebind what it showed before the request (difference " + previewAcrossTheRebind + ")",
                previewAcrossTheRebind < 4.0
            );
            assertTrue("the larger picture shows what the default picture showed (difference " + toBefore + ")", toBefore < 8.0);
            assertTrue("and what the default picture shows afterwards (difference " + toDefaultAfter + ")", toDefaultAfter < 8.0);
        }
        if (comparableWithPreview) {
            assertTrue("and what the preview shows (difference " + toPreview + ")", toPreview < 12.0);
        }

        Log.i(
            LOG_TAG,
            "UPGRADE upg01 [default order forced to smallest first]: sizes on offer " +
                describe(before.stillSizesOnOffer) +
                " | started on " +
                before.captureResolution +
                " crop " +
                before.captureCrop +
                ", capture({}) " +
                size(defaultBefore) +
                " | request " +
                box[0] +
                "x" +
                box[1] +
                " -> g" +
                before.generation +
                " to g" +
                upgraded.generation +
                " on " +
                upgraded.captureResolution +
                " crop " +
                upgraded.captureCrop +
                ", picture " +
                size(large) +
                " (" +
                large.pixels() +
                " px) | repeat " +
                size(repeat) +
                " on g" +
                afterRepeat.generation +
                " | capture({}) afterwards " +
                size(defaultAfter) +
                " (" +
                defaultAfter.pixels() +
                " px)"
        );
    }

    @Test
    public void upg02_whenTheCameraHasNoLargerStreamNothingIsReboundAndThePictureIsTheVisiblePart() throws Exception {
        // Seam: the camera offers exactly one still size - the one a default session binds.
        rig.stillSizes = (offered) -> StillStreamSelection.underBudgetFirst(offered).subList(0, 1);
        rig.startAndAwaitReady(SessionRig.config(false, FULL, false, false));
        Snapshot before = rig.snapshot();
        assertEquals(1, before.stillSizesOnOffer.size());
        Picture byDefault = picture(StillCaptureOptions.of(null, null, null));
        int stepsBefore = rig.steps.size();

        Picture large = picture(StillCaptureOptions.of(null, 8000, 6000));

        Snapshot after = rig.snapshot();
        assertEquals("no rebind: the preview was not interrupted\n" + rig.timeline(), before.generation, after.generation);
        assertEquals(-1, rig.indexOfStep("capture parked", stepsBefore));
        assertTrue(after.ready);
        assertEquals("the requirement is kept all the same", 8000, after.stillRequirementLong);
        int[] visible = PreviewGeometry.bufferSizeInDisplayAxes(
            after.captureCrop.width(),
            after.captureCrop.height(),
            after.captureRotationDegrees
        );
        assertEquals("the picture is the whole visible part, reported as it is", visible[0] + "x" + visible[1], size(large));
        assertEquals("which is what the default capture of this stream gives", size(byDefault), size(large));

        // Again, and after a new generation that was bound for the requirement: still no rebind.
        picture(StillCaptureOptions.of(null, 8000, 6000));
        assertEquals(before.generation, rig.snapshot().generation);
        rig.pause();
        rig.resume();
        Snapshot resumed = rig.awaitReadyAfter(before.generation);
        assertEquals(8000, resumed.boundRequirementLong);
        Picture afterResume = picture(StillCaptureOptions.of(null, 8000, 6000));
        assertEquals(resumed.generation, rig.snapshot().generation);
        assertEquals(size(large), size(afterResume));
    }

    @Test
    public void upg03_theRequirementStaysForTheSessionAcrossPauseAndFlipAndANewSessionStartsWithoutIt() throws Exception {
        Snapshot before = startOnTheSmallestStillStream(false, false, false);
        int[] box = requestBeyond(before);
        int[] expectedStream = expectedStream(before, box);
        Picture large = picture(StillCaptureOptions.of(null, box[0], box[1]));
        Snapshot upgraded = rig.snapshot();
        assertEquals(before.generation + 1, upgraded.generation);

        // Pause and resume: the new generation binds for the requirement by itself.
        rig.pause();
        rig.resume();
        Snapshot resumed = rig.awaitReadyAfter(upgraded.generation);
        assertEquals(GenerationEvidence.Reason.RESUME, resumed.reason);
        assertEquals(box[0], resumed.boundRequirementLong);
        assertEquals(expectedStream[0] + "x" + expectedStream[1], resumed.captureResolution.toString());
        Picture afterResume = picture(StillCaptureOptions.of(null, box[0], box[1]));
        assertEquals("served without another rebind", resumed.generation, rig.snapshot().generation);
        assertEquals(size(large), size(afterResume));
        assertTrue(picture(StillCaptureOptions.of(null, null, null)).pixels() < StillSizePolicy.DEFAULT_PIXEL_BUDGET);

        // A turn of the display: the same.
        rig.rotationOverride = resumed.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_180 : Surface.ROTATION_0;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        Snapshot turned = rig.awaitReadyAfter(resumed.generation);
        assertEquals(GenerationEvidence.Reason.VIEWPORT, turned.reason);
        assertEquals(box[0], turned.boundRequirementLong);
        assertEquals(expectedStream[0] + "x" + expectedStream[1], turned.captureResolution.toString());

        // The other camera: bound for the same requirement, with whatever that camera has.
        int[] lenses = rig.lenses();
        if (lenses[0] > 0 && lenses[1] > 0) {
            assertNull(rig.flip());
            assertEquals(rig.timeline(), "flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
            Snapshot flipped = rig.snapshot();
            assertEquals(box[0], flipped.boundRequirementLong);
            Picture onTheOtherCamera = picture(StillCaptureOptions.of(null, box[0], box[1]));
            assertEquals("no rebind on the camera that was bound for the requirement", flipped.generation, rig.snapshot().generation);
            assertTrue(Math.max(onTheOtherCamera.encodedWidth, onTheOtherCamera.encodedHeight) <= box[0]);
            assertTrue(picture(StillCaptureOptions.of(null, null, null)).pixels() < StillSizePolicy.DEFAULT_PIXEL_BUDGET);
        } else {
            Log.w(LOG_TAG, "UPGRADE upg03: the flip leg was not run, cameras rear=" + lenses[0] + " front=" + lenses[1]);
        }

        // stop() and start(): a new session knows nothing of it.
        rig.stop();
        rig.rotationOverride = null;
        rig.startAndAwaitReady(SessionRig.config(false, FULL, false, false));
        Snapshot fresh = rig.snapshot();
        assertEquals(0, fresh.stillRequirementLong);
        assertEquals(0, fresh.boundRequirementLong);
        assertEquals("the default stream again", before.captureResolution, fresh.captureResolution);
    }

    // ------------------------------------------------------------------ every way the wait can end

    @Test
    public void upg04_aPauseAStopOrADestroyedHostDuringTheWaitEndsTheCallOnceAndALateFirstFrameChangesNothing() throws Exception {
        for (String ending : new String[] { "pause", "stop", "destroy" }) {
            Snapshot before = startOnTheSmallestStillStream(false, true, true);
            int[] box = requestBeyond(before);
            List<String> filesBefore = rig.pluginFiles();
            int reportsBefore = rig.reports.size();

            // The first frame of the generation with the larger stream is held: the call stays parked.
            rig.holdStreaming.set(1);
            rig.capture(StillCaptureOptions.of(null, box[0], box[1]));
            rig.waitUntil(ending + ": the larger stream is bound and its first frame is held", 8_000L, () -> rig.heldStreaming.size() == 1);
            Snapshot parked = rig.snapshot();
            assertTrue(ending, parked.captureParked);
            assertFalse(ending + ": not ready during the wait", parked.ready);
            assertEquals(ending, before.generation + 1, parked.generation);
            assertEquals(ending + ": nothing reported yet", reportsBefore, rig.reports.size());

            int expectedReports = reportsBefore;
            if ("pause".equals(ending)) {
                rig.pause();
                Report rejection = rig.next(2_000L);
                assertEquals("pictureError", rejection.type);
                assertEquals(CameraXPreviewSession.ERROR_PAUSED_BEFORE_CAPTURE, rejection.detail);
                expectedReports++;
                assertFalse(rig.snapshot().captureParked);
            } else if ("stop".equals(ending)) {
                // stop() has rejected the call at the bridge; the session reports nothing.
                rig.stop();
            } else {
                rig.destroy();
                Report rejection = rig.next(2_000L);
                assertEquals("pictureError", rejection.type);
                assertEquals(CameraXPreviewSession.ERROR_DESTROYED_BEFORE_CAPTURE, rejection.detail);
                expectedReports++;
            }

            // The held first frame arrives late: it must not start the capture, nor announce anything.
            rig.onMain(() -> rig.heldStreaming.get(0).run());
            rig.expectNothing(1_000L);
            assertEquals(ending + ": one outcome at most\n" + rig.timeline(), expectedReports, rig.reports.size());
            assertEquals(ending + ": nothing was written", filesBefore, rig.pluginFiles());
            rig.heldStreaming.clear();

            if ("pause".equals(ending)) {
                // After the resume the session is usable, and bound for the requirement it kept.
                rig.resume();
                Snapshot resumed = rig.awaitReadyAfter(parked.generation);
                assertEquals(box[0], resumed.boundRequirementLong);
                Report picture = rig.captureAndAwait(StillCaptureOptions.of(null, box[0], box[1]));
                assertEquals(rig.timeline(), "picture", picture.type);
                assertEquals("without another rebind", resumed.generation, rig.snapshot().generation);
                assertTrue(new java.io.File(picture.detail).delete());
                rig.stop();
            }
        }
    }

    @Test
    public void upg05_whenTheLargerStreamCannotBeBoundTheCallIsRejectedOnceAndWhenOnlyThePreferredSetFailsItFollowsTheReducedSet()
        throws Exception {
        // Nothing can be bound.
        Snapshot before = startOnTheSmallestStillStream(false, false, false);
        int[] box = requestBeyond(before);
        int reportsBefore = rig.reports.size();
        rig.failI0 = true;
        rig.failI1 = true;
        long asked = SystemClock.uptimeMillis();
        Report rejection = rig.captureAndAwait(StillCaptureOptions.of(null, box[0], box[1]));
        assertEquals(rig.timeline(), "pictureError", rejection.type);
        assertEquals(CameraXPreviewSession.ERROR_FAILED_BEFORE_CAPTURE, rejection.detail);
        // By the failed bind itself. The call's own bound gives the same message ten seconds later.
        long took = rejection.atMs - asked;
        assertTrue("the failed bind rejects the waiting call at once (" + took + " ms)\n" + rig.timeline(), took < 3_000L);
        Snapshot failed = rig.snapshot();
        assertFalse(failed.ready);
        assertTrue(failed.failed);
        assertFalse(failed.captureParked);
        rig.expectNothing(800L);
        assertEquals("one rejection, nothing else", reportsBefore + 1, rig.reports.size());

        // A failed preview refuses a capture with a reason; a pause and a resume bring it back.
        Report refused = rig.captureAndAwait(StillCaptureOptions.of(null, box[0], box[1]));
        assertEquals("pictureError", refused.type);
        rig.failI0 = false;
        rig.failI1 = false;
        rig.pause();
        rig.resume();
        Snapshot resumed = rig.awaitReadyAfter(failed.generation);
        assertEquals(box[0], resumed.boundRequirementLong);
        assertEquals(rig.timeline(), "picture", rig.captureAndAwait(StillCaptureOptions.of(null, box[0], box[1])).type);
        assertEquals(resumed.generation, rig.snapshot().generation);
        rig.stop();

        // Only the preferred set fails: the reduced set is the second step of the same bind.
        before = startOnTheSmallestStillStream(false, false, false);
        box = requestBeyond(before);
        rig.failI0 = true;
        Report followed = rig.captureAndAwait(StillCaptureOptions.of(null, box[0], box[1]));
        assertEquals("the call follows the reduced set\n" + rig.timeline(), "picture", followed.type);
        Snapshot reduced = rig.snapshot();
        assertEquals(BindLadder.Configuration.I1, reduced.configuration);
        assertEquals(GenerationEvidence.Reason.FALLBACK, reduced.reason);
        assertEquals("the larger-stream generation and its reduced set", before.generation + 2, reduced.generation);
        assertEquals(box[0], reduced.boundRequirementLong);
        Picture large = SessionRig.read(followed.detail, false);
        assertTrue(Math.max(large.encodedWidth, large.encodedHeight) <= box[0]);
        rig.failI0 = false;
    }

    @Test
    public void upg06_duringTheWaitASecondCaptureAFlipAndASampleAreRefusedAndATurnOfTheDisplayWaits() throws Exception {
        Snapshot before = startOnTheSmallestStillStream(false, false, false);
        int[] box = requestBeyond(before);
        rig.holdStreaming.set(1);
        rig.capture(StillCaptureOptions.of(null, box[0], box[1]));
        rig.waitUntil("the larger stream is bound and its first frame is held", 8_000L, () -> rig.heldStreaming.size() == 1);
        Snapshot parked = rig.snapshot();
        assertTrue(parked.captureParked);
        int reportsBefore = rig.reports.size();

        // A second capture: refused like any second capture; the waiting one is untouched.
        rig.capture(StillCaptureOptions.of(null, null, null));
        Report second = rig.next(1_000L);
        assertEquals("pictureError", second.type);
        assertEquals(CaptureCoordinator.ERROR_CAPTURE_IN_PROGRESS, second.detail);
        assertTrue(rig.snapshot().captureParked);

        // A flip: the gate refuses it, as during any rebind.
        assertEquals(CaptureCoordinator.ERROR_PREVIEW_NOT_READY, rig.flip());

        // A sample: refused, as during any rebind.
        Report sample = rig.sampleAndAwait(85);
        assertEquals("sampleError", sample.type);
        assertEquals(CaptureCoordinator.ERROR_PREVIEW_NOT_READY, sample.detail);

        // A turn of the display: it waits for the capture, like for any capture in flight.
        rig.rotationOverride = parked.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        rig.waitUntil("the change is noted as deferred", 3_000L, () -> rig.indexOfStep("view port change deferred", 0) >= 0);
        assertEquals("nothing replaced the generation the call waits for", parked.generation, rig.snapshot().generation);
        assertTrue(rig.snapshot().captureParked);
        assertEquals(reportsBefore + 1, rig.reports.size());

        // The first frame arrives: the call is admitted and delivers one picture.
        rig.onMain(() -> rig.heldStreaming.get(0).run());
        Report picture = rig.next(15_000L);
        assertEquals(rig.timeline(), "picture", picture.type);
        Picture large = SessionRig.read(picture.detail, false);
        double wanted = (double) parked.rectangleWidth / parked.rectangleHeight;
        assertEquals(
            "with the geometry of the generation it waited for",
            wanted,
            (double) large.encodedWidth / large.encodedHeight,
            wanted * 0.02
        );

        // And then the turn is applied, on a generation bound for the requirement.
        Snapshot turned = rig.awaitReadyAfter(parked.generation);
        assertEquals(GenerationEvidence.Reason.VIEWPORT, turned.reason);
        assertEquals(box[0], turned.boundRequirementLong);
        rig.expectNothing(500L);
        assertEquals("one refusal and one picture", reportsBefore + 2, rig.reports.size());
    }

    @Test
    public void upg07_aFirstFrameOfAnOlderGenerationDoesNotStartTheWaitingCapture() throws Exception {
        Snapshot before = startOnTheSmallestStillStream(false, false, false);
        final GenerationEvidence.Token old = rig.slotTokens.get(rig.slotTokens.size() - 1);
        assertEquals(before.generation, old.generation);
        int[] box = requestBeyond(before);
        rig.holdStreaming.set(1);
        int reportsBefore = rig.reports.size();
        rig.capture(StillCaptureOptions.of(null, box[0], box[1]));
        rig.waitUntil("the larger stream is bound and its first frame is held", 8_000L, () -> rig.heldStreaming.size() == 1);

        // A stream state of the generation that was replaced, delivered now.
        rig.onMain(() -> rig.session.onStreamState(old, PreviewView.StreamState.STREAMING));
        rig.expectNothing(600L);
        Snapshot still = rig.snapshot();
        assertTrue("still waiting\n" + rig.timeline(), still.captureParked);
        assertFalse(still.ready);
        assertEquals(reportsBefore, rig.reports.size());

        rig.onMain(() -> rig.heldStreaming.get(0).run());
        assertEquals(rig.timeline(), "picture", rig.next(15_000L).type);
        rig.expectNothing(400L);
        assertEquals(reportsBefore + 1, rig.reports.size());
    }

    @Test
    public void upg08_aSampleInFlightWhenTheLargerStreamIsBoundSettlesOnceAndTheNextSampleIsUsable() throws Exception {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        rig.atSampleEncode = () -> {
            if (reached.getCount() == 0) {
                return;
            }
            reached.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        };
        Snapshot before = startOnTheSmallestStillStream(false, false, false);
        int[] box = requestBeyond(before);

        rig.sample(85);
        assertTrue(rig.timeline(), reached.await(5, TimeUnit.SECONDS));
        Report picture = rig.captureAndAwait(StillCaptureOptions.of(null, box[0], box[1]));
        assertEquals(rig.timeline(), "picture", picture.type);

        Report interrupted = rig.nextSample(1_000L);
        assertEquals("sampleError", interrupted.type);
        assertEquals(CameraXPreviewSession.ERROR_RESTARTED_BEFORE_SAMPLE, interrupted.detail);
        assertTrue("the sample was settled before the picture was", interrupted.atMs <= rig.reports.get(rig.reports.size() - 1).atMs);

        release.countDown();
        rig.expectNoSample(800L);
        assertEquals("one outcome for the interrupted sample", 1, rig.sampleReports.size());

        Report next = rig.sampleAndAwait(85);
        assertEquals(rig.timeline(), "sample", next.type);
        assertEquals("from the generation with the larger still stream", before.generation + 1, rig.lastSampleStats.generation);
        assertEquals("analysis", rig.lastSampleStats.source);
    }

    @Test
    public void upg09_aLargerStreamThatNeverShowsAFrameRejectsTheCallWhenItsBoundedWaitRunsOut() throws Exception {
        Snapshot before = startOnTheSmallestStillStream(false, false, false);
        int[] box = requestBeyond(before);
        rig.holdStreaming.set(1);
        int reportsBefore = rig.reports.size();
        long parkedAt = SystemClock.uptimeMillis();
        rig.capture(StillCaptureOptions.of(null, box[0], box[1]));
        rig.waitUntil("the larger stream is bound and its first frame is held", 8_000L, () -> rig.heldStreaming.size() == 1);

        Report rejection = rig.next(GenerationEvidence.PREVIEW_READY_TIMEOUT_MS + 3_000L);
        long waited = rejection.atMs - parkedAt;
        assertEquals(rig.timeline(), "pictureError", rejection.type);
        assertEquals(CameraXPreviewSession.ERROR_FAILED_BEFORE_CAPTURE, rejection.detail);
        assertTrue(
            "after the wait of a generation nobody else waits for, " + waited + " ms",
            waited >= GenerationEvidence.PREVIEW_READY_TIMEOUT_MS - 100L && waited <= GenerationEvidence.PREVIEW_READY_TIMEOUT_MS + 1_500L
        );
        Snapshot failed = rig.snapshot();
        assertTrue(failed.failed);
        assertFalse(failed.captureParked);

        // The frame that comes after that revives nothing and starts nothing.
        rig.onMain(() -> rig.heldStreaming.get(0).run());
        rig.expectNothing(800L);
        assertEquals(reportsBefore + 1, rig.reports.size());
        assertFalse(rig.ready());
    }

    /**
     * The wait has one bound, measured from the moment the call was parked. A camera that asks for
     * another preview surface during the wait gives the generation a new wait of its own; the
     * capture's bound does not move with it.
     */
    @Test
    public void upg09_theBoundOfTheWaitIsNotMovedByAnotherSurfaceRequest() throws Exception {
        Snapshot before = startOnTheSmallestStillStream(false, false, false);
        int[] box = requestBeyond(before);
        rig.holdStreaming.set(2);
        int reportsBefore = rig.reports.size();
        long parkedAt = SystemClock.uptimeMillis();
        rig.capture(StillCaptureOptions.of(null, box[0], box[1]));
        rig.waitUntil("the larger stream is bound and its first frame is held", 8_000L, () -> rig.heldStreaming.size() == 1);

        // Half-way through the wait the camera asks for another surface; its first frame is held too.
        SystemClock.sleep(Math.max(0L, parkedAt + 5_000L - SystemClock.uptimeMillis()));
        final int requests = rig.surfaceRequests.size();
        assertTrue(rig.callOnMain(() -> rig.surfaceRequests.get(requests - 1).invalidate()));
        rig.waitUntil("the replacement slot exists and its first frame is held", 5_000L, () -> rig.heldStreaming.size() == 2);
        Snapshot replaced = rig.snapshot();
        assertTrue("still waiting, on the same generation", replaced.captureParked);
        assertEquals(before.generation + 1, replaced.generation);
        assertEquals(2, replaced.slot);
        assertEquals(reportsBefore, rig.reports.size());

        Report rejection = rig.next(GenerationEvidence.PREVIEW_READY_TIMEOUT_MS);
        long waited = rejection.atMs - parkedAt;
        assertEquals(rig.timeline(), "pictureError", rejection.type);
        assertEquals(CameraXPreviewSession.ERROR_FAILED_BEFORE_CAPTURE, rejection.detail);
        assertTrue(
            "ten seconds after the call was parked, not ten seconds after the second surface request: " + waited + " ms",
            waited >= GenerationEvidence.PREVIEW_READY_TIMEOUT_MS - 100L && waited <= GenerationEvidence.PREVIEW_READY_TIMEOUT_MS + 1_500L
        );
        assertTrue(rig.indexOfStep("parked capture reached its deadline", 0) >= 0);
        Snapshot afterDeadline = rig.snapshot();
        assertFalse(afterDeadline.captureParked);
        assertFalse("the generation has its own wait still; the capture's bound does not fail the session", afterDeadline.failed);

        // The replacement's first frame arrives after all: the preview is ready, and no capture starts.
        rig.onMain(() -> rig.heldStreaming.get(1).run());
        rig.waitUntil("the preview is ready on the replacement slot", 3_000L, () -> rig.session.isPreviewReady());
        rig.expectNothing(800L);
        assertEquals("one rejection, nothing else\n" + rig.timeline(), reportsBefore + 1, rig.reports.size());

        // And the session is usable: the request is served by the stream that is bound now.
        Report picture = rig.captureAndAwait(StillCaptureOptions.of(null, box[0], box[1]));
        assertEquals(rig.timeline(), "picture", picture.type);
        assertEquals("without another rebind", replaced.generation, rig.snapshot().generation);
    }

    @Test
    public void upg10_aCameraThatHasFailedWhenTheLargerStreamShowsItsFirstFrameRejectsTheCallOnce() throws Exception {
        final MutableLiveData<CameraState> cameraState = rig.callOnMain(() -> {
            MutableLiveData<CameraState> state = new MutableLiveData<>();
            state.setValue(CameraState.create(CameraState.Type.OPEN));
            return state;
        });
        rig.cameraStateOverride = cameraState;
        Snapshot before = startOnTheSmallestStillStream(false, false, false);
        int[] box = requestBeyond(before);
        rig.holdStreaming.set(1);
        int reportsBefore = rig.reports.size();
        rig.capture(StillCaptureOptions.of(null, box[0], box[1]));
        rig.waitUntil("the larger stream is bound and its first frame is held", 8_000L, () -> rig.heldStreaming.size() == 1);

        // The camera fails critically while the call waits; the generation's first frame comes after.
        rig.onMain(() ->
            cameraState.setValue(
                CameraState.create(CameraState.Type.CLOSING, CameraState.StateError.create(CameraState.ERROR_CAMERA_FATAL_ERROR))
            )
        );
        rig.expectNothing(300L);
        rig.onMain(() -> rig.heldStreaming.get(0).run());
        Report rejection = rig.next(2_000L);
        assertEquals(rig.timeline(), "pictureError", rejection.type);
        assertEquals(CameraXPreviewSession.ERROR_FAILED_BEFORE_CAPTURE, rejection.detail);
        rig.expectNothing(800L);
        assertEquals(reportsBefore + 1, rig.reports.size());
        assertFalse(rig.ready());
        assertFalse(rig.snapshot().captureParked);
    }

    // ------------------------------------------------------------------ several requests of different shapes

    /**
     * Two requests of different shapes, each more than the stream bound at the time can serve. The
     * stream chosen after the second serves both - and is the smallest that does. The first version
     * kept one box around the two, the longer edge of the one and the shorter of the other, and
     * chose a stream for that: on every camera this test runs on, a larger one.
     */
    @Test
    public void upg12_twoRequestsOfDifferentShapesBindTheSmallestStreamThatServesBothNotOneForTheBoxAroundThem() throws Exception {
        Snapshot before = startOnTheSmallestStillStream(false, false, false);
        final List<int[]> sizes = before.stillSizesOnOffer;
        final int rotation = before.captureRotationDegrees;
        final int width = before.rectangleWidth;
        final int height = before.rectangleHeight;
        // The usable parts on offer, smallest first, one per pixel count.
        List<int[]> levels = new ArrayList<>();
        for (int[] size : StillStreamSelection.order(sizes, rotation, width, height, 1, 1)) {
            int[] usable = StillStreamSelection.usablePart(size, rotation, width, height);
            long pixels = (long) usable[0] * usable[1];
            boolean known = false;
            for (int[] level : levels) {
                known |= (long) level[0] * level[1] == pixels;
            }
            if (!known && pixels > (long) before.captureCrop.width() * before.captureCrop.height()) {
                levels.add(usable);
            }
        }
        assumeTrue("this camera has fewer than three still streams above its smallest: " + describe(sizes), levels.size() >= 3);
        int[] one = levels.get(0);
        int[] two = levels.get(1);
        // A: very long and flat - it can use just under the first level. B: a square just under the second level's long edge.
        final int[] a = { Math.max(one[0], one[1]) * 4, Math.min(one[0], one[1]) - 2 };
        final int[] b = { Math.max(two[0], two[1]) - 4, Math.max(two[0], two[1]) - 4 };
        // What is expected is worked out here, from the two requests and the sizes alone - not
        // with the class that keeps the session's requirement.
        int[] streamForA = smallestThatServes(sizes, rotation, width, height, a);
        int[] streamForBoth = smallestThatServes(sizes, rotation, width, height, a, b);
        final String both = a[0] >= b[0] ? a[0] + "x" + a[1] + "+" + b[0] + "x" + b[1] : b[0] + "x" + b[1] + "+" + a[0] + "x" + a[1];
        final int[][] boxes = a[0] >= b[0] ? new int[][] { a, b } : new int[][] { b, a };
        int[] streamForTheBoxAround = StillStreamSelection.order(
            sizes,
            rotation,
            width,
            height,
            Math.max(a[0], b[0]),
            Math.max(a[1], b[1])
        ).get(0);
        String plan =
            "sizes " +
            describe(sizes) +
            " A=" +
            a[0] +
            "x" +
            a[1] +
            " -> " +
            streamForA[0] +
            "x" +
            streamForA[1] +
            ", B=" +
            b[0] +
            "x" +
            b[1] +
            " -> both " +
            streamForBoth[0] +
            "x" +
            streamForBoth[1] +
            ", the box around them -> " +
            streamForTheBoxAround[0] +
            "x" +
            streamForTheBoxAround[1];
        Log.i(LOG_TAG, "UPGRADE upg12 " + plan);
        assumeTrue(
            "on this camera and rectangle the two rules choose the same stream: " + plan,
            (long) streamForTheBoxAround[0] * streamForTheBoxAround[1] > (long) streamForBoth[0] * streamForBoth[1]
        );
        assertFalse(plan, StillSizePolicy.isCovered(before.captureCrop.width(), before.captureCrop.height(), a[0], a[1]));

        // A: one rebind, to the smallest stream that serves it.
        Picture forA = picture(StillCaptureOptions.of(null, a[0], a[1]));
        Snapshot afterA = rig.snapshot();
        assertEquals(plan, before.generation + 1, afterA.generation);
        assertEquals(
            plan,
            streamForA[0] + "x" + streamForA[1],
            afterA.captureResolution.getWidth() + "x" + afterA.captureResolution.getHeight()
        );
        assertEquals(a[0] + "x" + a[1], afterA.stillRequirement);
        assertTrue(plan + " " + size(forA), Math.min(forA.encodedWidth, forA.encodedHeight) <= a[1]);
        assertFalse(
            "B needs more than that stream shows: " + plan,
            StillSizePolicy.isCovered(afterA.captureCrop.width(), afterA.captureCrop.height(), b[0], b[1])
        );

        // B: one more rebind, to the smallest stream that serves both - not to the one for the box around them.
        Picture forB = picture(StillCaptureOptions.of(null, b[0], b[1]));
        Snapshot afterB = rig.snapshot();
        assertEquals(plan, before.generation + 2, afterB.generation);
        assertEquals(
            plan,
            streamForBoth[0] + "x" + streamForBoth[1],
            afterB.captureResolution.getWidth() + "x" + afterB.captureResolution.getHeight()
        );
        assertEquals(both, afterB.stillRequirement);
        assertEquals(afterB.stillRequirement, afterB.boundRequirement);
        assertTrue(
            "served in full: " + plan,
            StillSizePolicy.isCovered(afterB.captureCrop.width(), afterB.captureCrop.height(), a[0], a[1])
        );
        assertTrue(
            "served in full: " + plan,
            StillSizePolicy.isCovered(afterB.captureCrop.width(), afterB.captureCrop.height(), b[0], b[1])
        );
        assertTrue(plan + " " + size(forB), Math.max(forB.encodedWidth, forB.encodedHeight) <= b[0]);

        // Repeats of either, either way round, bind nothing; a capture without dimensions stays under the ceiling.
        Picture againA = picture(StillCaptureOptions.of(null, a[0], a[1]));
        assertTrue(plan + " " + size(againA), Math.min(againA.encodedWidth, againA.encodedHeight) <= a[1]);
        assertTrue(plan + " " + size(againA), Math.max(againA.encodedWidth, againA.encodedHeight) <= a[0]);
        assertEquals("the same stream gives the same picture", size(forB), size(picture(StillCaptureOptions.of(null, b[0], b[1]))));
        assertEquals("either way round", size(againA), size(picture(StillCaptureOptions.of(null, a[1], a[0]))));
        Picture byDefault = picture(StillCaptureOptions.of(null, null, null));
        assertTrue(size(byDefault), (long) byDefault.encodedWidth * byDefault.encodedHeight < StillSizePolicy.DEFAULT_PIXEL_BUDGET);
        assertEquals("no rebind for any of them", afterB.generation, rig.snapshot().generation);

        // A turn of the display: the same requests, fitted to the rectangle as it is then.
        rig.rotationOverride = Surface.ROTATION_90;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        Snapshot turned = rig.awaitReadyAfter(afterB.generation);
        assertEquals(afterB.stillRequirement, turned.stillRequirement);
        assertEquals(afterB.stillRequirement, turned.boundRequirement);
        int[] afterTheTurn = smallestThatServes(
            turned.stillSizesOnOffer,
            turned.captureRotationDegrees,
            turned.rectangleWidth,
            turned.rectangleHeight,
            boxes
        );
        assertEquals(
            afterTheTurn[0] + "x" + afterTheTurn[1],
            turned.captureResolution.getWidth() + "x" + turned.captureResolution.getHeight()
        );

        // A new session knows nothing of it.
        rig.stop();
        rig.smallestStillStreamByDefault = true;
        rig.startAndAwaitReady(SessionRig.config(false, FULL, false, false));
        Snapshot again = rig.snapshot();
        assertEquals("0x0", again.stillRequirement);
        assertEquals("0x0", again.boundRequirement);
        assertEquals(before.captureResolution, again.captureResolution);
    }

    // ------------------------------------------------------------------ the bound of the wait, on the way to readiness

    /**
     * The larger stream becomes ready after the call's bound, and that readiness is handled before
     * the bound's own wake-up: the main thread was busy across the bound, and the first frame was
     * queued ahead of the wake-up. The call is rejected as the wake-up would have rejected it. No
     * picture is taken, nothing is written, and the preview that became ready stays.
     *
     * @param replaceSurface the camera asks for another surface half-way through the wait; what
     *        becomes ready late is that replacement
     * @param fallBack the preferred use-case set cannot be bound for the larger stream; what
     *        becomes ready late is the reduced set
     */
    private void readinessAfterTheBoundDoesNotTakeThePicture(boolean replaceSurface, boolean fallBack) throws Exception {
        Snapshot before = startOnTheSmallestStillStream(false, true, false);
        int[] box = requestBeyond(before);
        List<String> filesBefore = rig.pluginFiles();
        rig.holdStreaming.set(replaceSurface ? 2 : 1);
        rig.failI0 = fallBack;
        int reportsBefore = rig.reports.size();
        long parkedAt = SystemClock.uptimeMillis();
        rig.capture(StillCaptureOptions.of(null, box[0], box[1]));
        rig.waitUntil("the larger stream is bound and its first frame is held", 8_000L, () -> rig.heldStreaming.size() == 1);
        if (replaceSurface) {
            SystemClock.sleep(Math.max(0L, parkedAt + 5_000L - SystemClock.uptimeMillis()));
            final int requests = rig.surfaceRequests.size();
            assertTrue(rig.callOnMain(() -> rig.surfaceRequests.get(requests - 1).invalidate()));
            rig.waitUntil("the replacement slot exists and its first frame is held", 4_000L, () -> rig.heldStreaming.size() == 2);
        }
        Snapshot waiting = rig.snapshot();
        assertTrue(waiting.captureParked);
        assertEquals(before.generation + (fallBack ? 2 : 1), waiting.generation);
        assertEquals(fallBack ? BindLadder.Configuration.I1 : BindLadder.Configuration.I0, waiting.configuration);
        final Runnable firstFrame = rig.heldStreaming.get(rig.heldStreaming.size() - 1);

        // Half a second before the bound the main thread becomes busy for a second. The first
        // frame is queued behind that: ahead of the bound's wake-up in the queue, after the bound
        // in time.
        android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        SystemClock.sleep(Math.max(0L, parkedAt + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS - 500L - SystemClock.uptimeMillis()));
        final CountDownLatch busy = new CountDownLatch(1);
        main.post(() -> {
            busy.countDown();
            SystemClock.sleep(1_000L);
        });
        assertTrue(busy.await(2, TimeUnit.SECONDS));
        assertTrue("queued before the bound", SystemClock.uptimeMillis() < parkedAt + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS - 100L);
        main.post(firstFrame);

        Report rejection = rig.next(5_000L);
        long waited = rejection.atMs - parkedAt;
        assertEquals(rig.timeline(), "pictureError", rejection.type);
        assertEquals(CameraXPreviewSession.ERROR_FAILED_BEFORE_CAPTURE, rejection.detail);
        assertTrue("after the bound: " + waited + " ms", waited >= GenerationEvidence.PREVIEW_READY_TIMEOUT_MS);
        assertTrue(rig.indexOfStep("parked capture reached its deadline", 0) >= 0);
        assertEquals("the call was not resumed\n" + rig.timeline(), -1, rig.indexOfStep("capture resumed", 0));

        // No late shutter, no file, no second outcome; and the preview that became ready is there.
        rig.expectNothing(2_000L);
        assertEquals("one rejection, nothing else\n" + rig.timeline(), reportsBefore + 1, rig.reports.size());
        assertEquals(filesBefore, rig.pluginFiles());
        Snapshot after = rig.snapshot();
        assertTrue(rig.timeline(), after.ready);
        assertFalse(after.failed);
        assertFalse(after.captureParked);
        assertEquals(waiting.generation, after.generation);

        // The next capture is served by the stream that is bound now.
        rig.failI0 = false;
        Report picture = rig.captureAndAwait(StillCaptureOptions.of(null, box[0], box[1]));
        assertEquals(rig.timeline(), "picture", picture.type);
        assertEquals("without another rebind", after.generation, rig.snapshot().generation);
        assertEquals("one file, the picture just taken", filesBefore.size() + 1, rig.pluginFiles().size());
    }

    @Test
    public void upg13_aLargerStreamThatIsReadyAfterTheBoundButBeforeItsWakeUpRunsDoesNotTakeThePicture() throws Exception {
        readinessAfterTheBoundDoesNotTakeThePicture(false, false);
    }

    @Test
    public void upg13_theSameWhenWhatBecomesReadyLateIsAReplacedSurface() throws Exception {
        readinessAfterTheBoundDoesNotTakeThePicture(true, false);
    }

    @Test
    public void upg13_theSameWhenWhatBecomesReadyLateIsTheReducedSet() throws Exception {
        readinessAfterTheBoundDoesNotTakeThePicture(false, true);
    }

    /**
     * Just in time: the larger stream is ready a second before the bound. The call is admitted
     * then, and the bound is over for it: nothing rejects the capture when the ten seconds pass,
     * whether its picture has arrived by then or - as on the emulators, where a still takes about a
     * second and a half - not yet.
     */
    @Test
    public void upg14_aLargerStreamThatIsReadyJustBeforeTheBoundTakesThePictureAndTheBoundDoesNotEndTheCapture() throws Exception {
        Snapshot before = startOnTheSmallestStillStream(false, false, false);
        int[] box = requestBeyond(before);
        rig.holdStreaming.set(1);
        int reportsBefore = rig.reports.size();
        long parkedAt = SystemClock.uptimeMillis();
        rig.capture(StillCaptureOptions.of(null, box[0], box[1]));
        rig.waitUntil("the larger stream is bound and its first frame is held", 8_000L, () -> rig.heldStreaming.size() == 1);

        SystemClock.sleep(Math.max(0L, parkedAt + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS - 1_000L - SystemClock.uptimeMillis()));
        long releasedAt = SystemClock.uptimeMillis();
        assertTrue(releasedAt < parkedAt + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS - 300L);
        rig.onMain(() -> rig.heldStreaming.get(0).run());
        Report picture = rig.next(8_000L);
        assertEquals(rig.timeline(), "picture", picture.type);
        assertTrue(rig.indexOfStep("capture resumed", 0) >= 0);
        Log.i(
            LOG_TAG,
            "UPGRADE upg14 ready " +
                (releasedAt - parkedAt) +
                " ms after parking, picture " +
                (picture.atMs - parkedAt) +
                " ms after parking"
        );

        // Past the bound: nothing more is reported, and nothing was rejected.
        SystemClock.sleep(Math.max(0L, parkedAt + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS + 700L - SystemClock.uptimeMillis()));
        rig.expectNothing(500L);
        assertEquals(reportsBefore + 1, rig.reports.size());
        assertEquals(-1, rig.indexOfStep("parked capture reached its deadline", 0));
        assertEquals(before.generation + 1, rig.snapshot().generation);
    }

    // ------------------------------------------------------------------ what CameraX keeps

    /**
     * CameraX keeps the configuration of a use case reachable after the use case has been unbound,
     * and the still stream's resolution filter is part of it. A filter that led back to its session
     * kept ended sessions in memory: found on API 24, where the process of these tests ran out of
     * its 48 MB. While its generation is bound the filter reaches the session's seams - that is how
     * the tests of this class limit what a camera offers; once the generation has ended it must
     * lead to nothing of the session.
     */
    @Test
    public void upg11_theStillStreamsFilterLeadsToNothingOfTheSessionOnceItsGenerationHasEnded() throws Exception {
        rig.startAndAwaitReady(SessionRig.defaults());
        Snapshot first = rig.snapshot();
        CameraXPreviewSession.StillStreamFilter ofTheFirst = rig.callOnMain(() -> rig.session.currentStillFilter());
        assertNotNull(ofTheFirst);
        assertNotNull("the filter is where the camera's sizes are kept", ofTheFirst.sizesOnOffer());
        assertEquals(first.stillSizesOnOffer.size(), ofTheFirst.sizesOnOffer().size());
        assertFalse(ofTheFirst.isDetached());

        // A turn of the display replaces the generation; the session goes on.
        rig.rotationOverride = Surface.ROTATION_90;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        Snapshot second = rig.awaitReadyAfter(first.generation);
        CameraXPreviewSession.StillStreamFilter ofTheSecond = rig.callOnMain(() -> rig.session.currentStillFilter());
        assertTrue(second.generation > first.generation);
        assertTrue("another generation, another filter", ofTheSecond != ofTheFirst);
        assertTrue(ofTheFirst.isDetached());
        assertEquals(
            "what the replaced generation's filter still leads to",
            new ArrayList<String>(),
            SessionRig.sessionObjectsReachableFrom(ofTheFirst)
        );
        assertNotNull("it keeps what the camera offered", ofTheFirst.sizesOnOffer());
        assertFalse(ofTheSecond.isDetached());

        rig.stop();
        assertTrue(ofTheSecond.isDetached());
        assertEquals(
            "what the stopped session's filter still leads to",
            new ArrayList<String>(),
            SessionRig.sessionObjectsReachableFrom(ofTheSecond)
        );
    }

    // ------------------------------------------------------------------ framing across shapes (measured)

    /** The still sizes of a camera that stand in for those of a phone in {@link #upg15_framing_whatALargerStillStreamOfAnotherShapeDoesToTheView}. */
    private static final class StandIns {

        /** The 16:9 size, as 3840x2160. */
        int[] wide;
        /** A 4:3 size with more pixels, as 4000x3000. */
        int[] four;
        /** The 4:3 size a session starts on, too small for the request. */
        int[] start;
        /** A 4:3 size that serves the request with fewer pixels than the 16:9 size, as 3264x2448; null when there is none. */
        int[] smaller;
    }

    private static boolean ofShape(int[] size, int across, int down) {
        return (long) size[0] * down == (long) size[1] * across;
    }

    private static long pixels(int[] size) {
        return (long) size[0] * size[1];
    }

    private static StandIns standIns(List<int[]> offered) {
        StandIns best = null;
        for (int[] wide : offered) {
            if (!ofShape(wide, 16, 9) || (best != null && pixels(wide) < pixels(best.wide))) {
                continue;
            }
            StandIns found = new StandIns();
            found.wide = wide;
            for (int[] size : offered) {
                if (!ofShape(size, 4, 3)) {
                    continue;
                }
                if (pixels(size) > pixels(wide)) {
                    found.four = found.four == null || pixels(size) < pixels(found.four) ? size : found.four;
                } else if (size[1] * 27L >= wide[1] * 25L) {
                    found.smaller = found.smaller == null || pixels(size) < pixels(found.smaller) ? size : found.smaller;
                } else if (size[1] * 6L < wide[1] * 5L) {
                    found.start = found.start == null || pixels(size) > pixels(found.start) ? size : found.start;
                }
            }
            if (found.four != null && found.start != null) {
                best = found;
            }
        }
        return best;
    }

    /** Which part of {@code before} looks like {@code after}: a size, a place, and how well it fits. */
    private static String partThatFits(Bitmap before, Bitmap after) {
        int[] wanted = SessionRig.signature(after, 12, 9);
        String best = "";
        double difference = Double.MAX_VALUE;
        String[] places = { "first edge", "middle", "last edge" };
        for (int percent = 100; percent >= 50; percent -= 5) {
            int width = Math.max(12, (before.getWidth() * percent) / 100);
            int height = Math.max(12, (before.getHeight() * percent) / 100);
            for (int across = 0; across < 3; across++) {
                for (int down = 0; down < 3; down++) {
                    Bitmap cut = Bitmap.createBitmap(
                        before,
                        ((before.getWidth() - width) * across) / 2,
                        ((before.getHeight() - height) * down) / 2,
                        width,
                        height
                    );
                    double found = SessionRig.difference(wanted, SessionRig.signature(cut, 12, 9));
                    // The first of equals: the whole picture before any part of it.
                    if (found < difference - 0.05) {
                        difference = found;
                        best = percent == 100 ? "all of it" : percent + "% (across: " + places[across] + ", down: " + places[down] + ")";
                    }
                }
            }
        }
        return best + " fits " + tenth(difference);
    }

    private static double tenth(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private static double difference(Bitmap first, Bitmap second) {
        return SessionRig.difference(SessionRig.signature(first, 12, 9), SessionRig.signature(second, 12, 9));
    }

    /** The visible part of the preview stream, in thousandths of the stream's width and height. */
    private static int[] seenOfThePreviewStream(Snapshot snapshot) {
        return new int[] {
            Math.round((1000f * snapshot.previewCrop.width()) / snapshot.previewResolution.getWidth()),
            Math.round((1000f * snapshot.previewCrop.height()) / snapshot.previewResolution.getHeight())
        };
    }

    /**
     * One session on {@code offered}, one request that needs a larger stream, and what the preview,
     * the picture and the next picture without dimensions show before and after.
     *
     * @param keepsTheView whether the view has to stay as it is; when false, what happens is only reported
     */
    private void measureFraming(
        String label,
        boolean front,
        PreviewGeometry.Request rectangle,
        final List<int[]> offered,
        int[] request,
        int[] expected,
        boolean keepsTheView
    ) throws Exception {
        rig.smallestStillStreamByDefault = true;
        rig.stillSizes = (all) -> new ArrayList<>(offered);
        rig.startAndAwaitReady(SessionRig.config(front, rectangle, false, false));
        Snapshot before = rig.snapshot();
        Bitmap previewAtFirst = rig.previewBitmap();
        Picture defaultBefore = picture(StillCaptureOptions.of(null, null, null));
        Bitmap previewBefore = rig.previewBitmap();
        List<int[]> order = StillStreamSelection.order(
            before.stillSizesOnOffer,
            before.captureRotationDegrees,
            before.rectangleWidth,
            before.rectangleHeight,
            request[0],
            request[1]
        );

        Picture large = picture(StillCaptureOptions.of(null, request[0], request[1]));
        Snapshot after = rig.snapshot();
        Bitmap previewAfter = rig.previewBitmap();
        Picture defaultAfter = picture(StillCaptureOptions.of(null, null, null));
        Picture repeat = picture(StillCaptureOptions.of(null, null, null));
        Bitmap previewAtLast = rig.previewBitmap();
        rig.stop();
        rig.stillSizes = null;
        rig.smallestStillStreamByDefault = false;

        int[] seenBefore = seenOfThePreviewStream(before);
        int[] seenAfter = seenOfThePreviewStream(after);
        boolean samePreviewStream = before.previewResolution.equals(after.previewResolution);
        boolean sameView = samePreviewStream && Math.abs(seenBefore[0] - seenAfter[0]) <= 5 && Math.abs(seenBefore[1] - seenAfter[1]) <= 5;
        Bitmap shownBefore = SessionRig.displayed(defaultBefore);
        Bitmap shownLarge = SessionRig.displayed(large);
        Bitmap shownAfter = SessionRig.displayed(defaultAfter);
        // Pictures say something about framing only when the scene itself stands still, for as long as
        // the comparison takes: the preview before the rebind over one capture, and after it over two.
        // Some emulated cameras show a moving scene; for them the crops are what is compared.
        boolean comparable =
            difference(previewAtFirst, previewBefore) < 0.5 &&
            difference(previewAfter, previewAtLast) < 0.5 &&
            difference(shownAfter, SessionRig.displayed(repeat)) < 1.5 &&
            difference(shownLarge, CameraXSampleTest.mirrored(shownLarge)) > 16.0;
        double previewMoved = difference(previewBefore, previewAfter);
        Log.i(
            LOG_TAG,
            "FRAMING " +
                label +
                " lens=" +
                (front ? "front" : "rear") +
                " R=" +
                before.rectangleWidth +
                "x" +
                before.rectangleHeight +
                " request " +
                request[0] +
                "x" +
                request[1] +
                " | candidate order " +
                describe(order) +
                " | bound still " +
                before.captureResolution +
                " crop " +
                before.captureCrop +
                " -> " +
                after.captureResolution +
                " crop " +
                after.captureCrop +
                " | bound preview " +
                before.previewResolution +
                " crop " +
                before.previewCrop +
                " -> " +
                after.previewResolution +
                " crop " +
                after.previewCrop +
                " | seen of the preview stream, per mille " +
                seenBefore[0] +
                "x" +
                seenBefore[1] +
                " -> " +
                seenAfter[0] +
                "x" +
                seenAfter[1] +
                " | view kept: " +
                sameView +
                " | pictures " +
                size(defaultBefore) +
                ", " +
                size(large) +
                ", " +
                size(defaultAfter) +
                " | a scene that stands still and is not symmetric: " +
                comparable +
                " | difference preview~rebound preview " +
                tenth(previewMoved) +
                ", rebound preview~picture " +
                tenth(difference(previewAfter, shownLarge)) +
                ", picture~next default " +
                tenth(difference(shownLarge, shownAfter)) +
                ", default before~next default " +
                tenth(difference(shownBefore, shownAfter)) +
                " | part of the old preview that is the new one: " +
                partThatFits(previewBefore, previewAfter) +
                " | part of the old default picture that is the new one: " +
                partThatFits(shownBefore, shownAfter)
        );

        assertEquals("the first of the order", expected[0] + "x" + expected[1], order.get(0)[0] + "x" + order.get(0)[1]);
        assertEquals("one rebind\n" + rig.timeline(), before.generation + 1, after.generation);
        assertEquals(
            "the stream that is bound is the first of the order",
            expected[0] + "x" + expected[1],
            after.captureResolution.toString()
        );
        double wanted = (double) before.rectangleWidth / before.rectangleHeight;
        assertEquals("the shape of the rectangle", wanted, (double) large.encodedWidth / large.encodedHeight, wanted * 0.02);
        assertTrue("what was asked for: " + large, large.pixels() > defaultBefore.pixels());
        if (comparable) {
            double toNext = difference(shownLarge, shownAfter);
            assertTrue("the next default picture shows what the picture showed (difference " + toNext + ")", toNext < 8.0);
        }
        if (keepsTheView) {
            assertTrue(label + ": the preview stream shows the same part of the scene", sameView);
            assertTrue(label + ": and looks the same (difference " + previewMoved + ")", !comparable || previewMoved < 4.0);
        }
    }

    /**
     * Seams: a session starts on the smallest still size, and only the named sizes are on offer.
     * They are the camera's own and stand in for 4000x3000, 3840x2160 and 3264x2448; the requests
     * have the same relation to them as 2400x1800 and 2000x2000 to those.
     *
     * <p>What a 16:9 still does next to a 4:3 preview is reported, not asserted: the order of the
     * sizes is under review, and this is the measurement the review needs. What has to keep the
     * view - a still of the preview's own shape, and a 4:3 still next to a 16:9 preview - is
     * asserted. How the camera fills its streams is logged with it: a camera that does not take
     * them from the middle of its sensor shows another region in a still of another shape, which is
     * that camera's doing.
     */
    @Test
    public void upg15_framing_whatALargerStillStreamOfAnotherShapeDoesToTheView() throws Exception {
        PreviewGeometry.Request upright = new PreviewGeometry.Request(20, 60, 180, 240, 0);
        PreviewGeometry.Request square = new PreviewGeometry.Request(20, 60, 200, 200, 0);
        int[] lenses = rig.lenses();
        boolean measured = false;
        for (boolean front : new boolean[] { false, true }) {
            if (lenses[front ? 1 : 0] == 0) {
                continue;
            }
            Log.i(LOG_TAG, "FRAMING camera: " + measureStreamShapes(front).description);
            rig.startAndAwaitReady(SessionRig.config(front, upright, false, false));
            StandIns sizes = standIns(rig.snapshot().stillSizesOnOffer);
            String all = describe(rig.snapshot().stillSizesOnOffer);
            rig.stop();
            if (sizes == null) {
                Log.i(LOG_TAG, "FRAMING not testable on lens=" + (front ? "front" : "rear") + ": no stand-ins among " + all);
                continue;
            }
            measured = true;
            int high = sizes.wide[1];
            int[] fourByThree = { (high * 10) / 9, (high * 5) / 6 };
            int[] equal = { (high * 25) / 27, (high * 25) / 27 };
            List<int[]> mixed = java.util.Arrays.asList(sizes.start, sizes.four, sizes.wide);
            List<int[]> own = java.util.Arrays.asList(sizes.start, sizes.four);
            measureFraming("16:9 still, 4:3 preview, 3:4 rectangle", front, upright, mixed, fourByThree, sizes.wide, false);
            measureFraming("control: 4:3 still, 4:3 preview, 3:4 rectangle", front, upright, own, fourByThree, sizes.four, true);
            measureFraming("16:9 still, 4:3 preview, square rectangle", front, square, mixed, equal, sizes.wide, false);
            measureFraming("control: 4:3 still, 4:3 preview, square rectangle", front, square, own, equal, sizes.four, true);
            measureFraming("4:3 still, 16:9 preview, whole parent", front, FULL, own, new int[] { sizes.four[0], high }, sizes.four, true);
            if (sizes.smaller != null) {
                List<int[]> four = java.util.Arrays.asList(sizes.start, sizes.four, sizes.wide, sizes.smaller);
                measureFraming("a smaller 4:3 still is on offer, 3:4 rectangle", front, upright, four, fourByThree, sizes.smaller, true);
                measureFraming("a smaller 4:3 still is on offer, square rectangle", front, square, four, equal, sizes.smaller, true);
            } else {
                Log.i(
                    LOG_TAG,
                    "FRAMING not testable on lens=" +
                        (front ? "front" : "rear") +
                        ": no 4:3 size serves the request with fewer pixels than " +
                        sizes.wide[0] +
                        "x" +
                        sizes.wide[1] +
                        " among " +
                        all
                );
            }
        }
        assumeTrue("no camera of this device has the still sizes", measured);
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Starts a session whose default still stream is the smallest the camera offers (seam), with
     * everything the camera offers still on offer, and skips the test on a camera that has nothing
     * larger to move to.
     */
    private Snapshot startOnTheSmallestStillStream(boolean front, boolean storeToFile, boolean exifPreserving) {
        rig.smallestStillStreamByDefault = true;
        rig.startAndAwaitReady(SessionRig.config(front, FULL, storeToFile, exifPreserving));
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
        assumeTrue(
            "this camera offers no still stream that can be counted on for more than " +
                snapshot.captureResolution +
                " shows: " +
                describe(snapshot.stillSizesOnOffer),
            largest > bound
        );
        return snapshot;
    }

    /**
     * @return the size with the fewest pixels whose usable part serves each of {@code requests} in
     *         full; when none does, the size whose usable part is the largest
     */
    private static int[] smallestThatServes(List<int[]> sizes, int rotation, int width, int height, int[]... requests) {
        int[] smallest = null;
        int[] most = null;
        long mostPixels = -1;
        for (int[] size : sizes) {
            int[] usable = StillStreamSelection.usablePart(size, rotation, width, height);
            boolean serves = true;
            for (int[] request : requests) {
                serves &= StillSizePolicy.isCovered(usable[0], usable[1], request[0], request[1]);
            }
            if (serves && (smallest == null || (long) size[0] * size[1] < (long) smallest[0] * smallest[1])) {
                smallest = size;
            }
            if ((long) usable[0] * usable[1] > mostPixels) {
                mostPixels = (long) usable[0] * usable[1];
                most = size;
            }
        }
        return smallest != null ? smallest : most;
    }

    /** A request the bound stream cannot serve: twice its visible part in both directions, as a box. */
    private static int[] requestBeyond(Snapshot snapshot) {
        int longEdge = Math.max(snapshot.captureCrop.width(), snapshot.captureCrop.height());
        int shortEdge = Math.min(snapshot.captureCrop.width(), snapshot.captureCrop.height());
        return new int[] { longEdge * 2, shortEdge * 2 };
    }

    /** The stream the rule names for that request on this camera and rectangle. */
    private static int[] expectedStream(Snapshot snapshot, int[] box) {
        return StillStreamSelection.order(
            snapshot.stillSizesOnOffer,
            snapshot.captureRotationDegrees,
            snapshot.rectangleWidth,
            snapshot.rectangleHeight,
            box[0],
            box[1]
        ).get(0);
    }

    private Picture picture(StillCaptureOptions options) throws Exception {
        Report report = rig.captureAndAwait(options);
        assertEquals(rig.timeline(), "picture", report.type);
        return SessionRig.read(report.detail, false);
    }

    private static boolean sameShape(android.util.Size first, android.util.Size second) {
        return (
            first != null && second != null && (long) first.getWidth() * second.getHeight() == (long) first.getHeight() * second.getWidth()
        );
    }

    private static String size(Picture picture) {
        return picture.encodedWidth + "x" + picture.encodedHeight;
    }

    private static String describe(List<int[]> sizes) {
        List<String> names = new ArrayList<>();
        for (int[] size : sizes) {
            names.add(size[0] + "x" + size[1]);
        }
        return names.toString();
    }
}
