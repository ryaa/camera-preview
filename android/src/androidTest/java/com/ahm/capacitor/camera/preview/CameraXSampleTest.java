package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import androidx.camera.core.CameraState;
import androidx.lifecycle.MutableLiveData;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.ahm.capacitor.camera.preview.CameraXPreviewSession.SampleStats;
import com.ahm.capacitor.camera.preview.CameraXPreviewSession.Snapshot;
import com.ahm.capacitor.camera.preview.SessionRig.Picture;
import com.ahm.capacitor.camera.preview.SessionRig.Report;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.MethodSorters;

/**
 * {@code captureSample()} through the session, with the device's real camera, in a bare activity
 * (SMP-I01 to SMP-I06, Q-E02 at this level, BND-I02, BND-I03, the session side of BND-U03, and the
 * sample part of GEO-E01).
 *
 * <p>Orders of events that a camera produces only rarely by itself are forced through the rig's
 * seams: frames of the analysis stream are withheld, and an encode is held by a latch. What the
 * camera shows is whatever it sees. Shapes, sizes and outcomes are always asserted; comparisons of
 * what a sample shows with what a still and the preview show are asserted when the scene stands
 * still and is not symmetric - a picture file as the emulator's camera - and are otherwise logged
 * as not asserted.
 */
@RunWith(AndroidJUnit4.class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class CameraXSampleTest {

    private static final String LOG_TAG = "CameraXSessionTest";
    private static final PreviewGeometry.Request FULL = new PreviewGeometry.Request(0, 0, 0, 0, 0);
    /** The preview of the consumer application: the whole parent, with room for a footer. */
    private static final PreviewGeometry.Request FOOTER = new PreviewGeometry.Request(0, 0, 0, 0, 56);
    private static final PreviewGeometry.Request WIDE = new PreviewGeometry.Request(20, 60, 300, 200, 0);
    private static final PreviewGeometry.Request SQUARE = new PreviewGeometry.Request(20, 60, 200, 200, 0);

    private static final int COLUMNS = 12;
    private static final int ROWS = 9;
    /** Two pictures of the same view differ by less than this on average, in levels of 0 to 255. */
    private static final double SAME = 8.0;
    /** A picture and its mirror image, or its turned self, have to differ by at least this to be told apart. */
    private static final double DISTINCT = 2.0 * SAME;
    /**
     * A picture of a camera stream and a copy of what the preview view shows of the same scene
     * differ by less than this. The view's picture has been through the graphics processor's own
     * colour conversion and scaling, which shifts every colour a little (measured: 5.6 to 7.0 on
     * the emulator, where two pictures of camera streams differ by 0.2 to 0.3).
     */
    private static final double SAME_AS_VIEW = 12.0;
    /**
     * A sample and a still of the same scene differ by less than this. The two come from different
     * streams of the camera. Measured in the final runs: 0.2 to 0.3 on the emulator images of API 26
     * and later, where the JPEG stream and the analysis stream agree; 6.1 to 7.0 on those of API 24
     * and 25, whose JPEG stream renders the colours a little differently from the other two streams
     * (there the sample and the preview agree to 1.0). A mirror image differs by 17 or more.
     */
    private static final double SAME_AS_STILL = 12.0;
    /** Two samples of a scene that does not move differ by less than this. */
    private static final double STILL = 1.5;

    /** Tolerance of a deadline measured through the main thread of an emulator, in milliseconds. */
    private static final long DEADLINE_TOLERANCE_MS = 400L;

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

    // ------------------------------------------------------------------ what a sample is

    @Test
    public void smp00_aSampleIsTheVisibleRegionUprightAndUnmirroredForEveryRectangleAndBothLenses() throws Exception {
        int[] lenses = rig.lenses();
        PreviewGeometry.Request[] rectangles = { FULL, FOOTER, WIDE, SQUARE };
        int checked = 0;
        int contentAsserted = 0;
        for (boolean front : new boolean[] { false, true }) {
            if (lenses[front ? 1 : 0] == 0) {
                Log.w(LOG_TAG, "SAMPLE: no " + (front ? "front" : "rear") + " camera on this device; that lens was not run");
                continue;
            }
            for (PreviewGeometry.Request rectangle : rectangles) {
                // storeToFile is on for half of them: a sample is base64 whatever it says.
                boolean storeToFile = rectangle == FOOTER || rectangle == SQUARE;
                rig.startAndAwaitReady(SessionRig.config(front, rectangle, storeToFile, true));
                Snapshot snapshot = rig.snapshot();
                String label = (front ? "front" : "rear") + " R=" + snapshot.rectangleWidth + "x" + snapshot.rectangleHeight;
                assertEquals(label, BindLadder.Configuration.I0, snapshot.configuration);
                List<String> filesBefore = rig.pluginFiles();

                Report report = rig.sampleAndAwait(85);
                assertEquals(label + "\n" + rig.timeline(), "sample", report.type);
                Picture sample = SessionRig.read(report.detail, false);
                SampleStats stats = rig.lastSampleStats;
                assertNotNull(stats);
                Log.i(LOG_TAG, "SAMPLE " + label + " storeToFile=" + storeToFile + " " + snapshot + " sample=" + sample + " " + stats);

                assertFalse(label + ": a sample carries no EXIF", sample.hasExif);
                assertEquals(label + ": a sample writes no file", filesBefore, rig.pluginFiles());
                assertEquals(label, "analysis", stats.source);
                assertFalse(label + ": never mirrored", stats.mirroredBack);

                // The visible region of the analysis stream, turned upright.
                assertNotNull(snapshot.analysisCrop);
                int[] displayed = PreviewGeometry.bufferSizeInDisplayAxes(
                    snapshot.analysisCrop.width(),
                    snapshot.analysisCrop.height(),
                    snapshot.captureRotationDegrees
                );
                assertEquals(label + ": width of " + sample, displayed[0], sample.encodedWidth);
                assertEquals(label + ": height of " + sample, displayed[1], sample.encodedHeight);
                double wanted = (double) snapshot.rectangleWidth / snapshot.rectangleHeight;
                assertEquals(label + ": shape of " + sample, wanted, (double) sample.encodedWidth / sample.encodedHeight, wanted * 0.02);

                if (compareWithStillAndPreview(label, front, storeToFile, sample)) {
                    contentAsserted++;
                }
                checked++;
                rig.stop();
            }
        }
        Log.i(
            LOG_TAG,
            "SAMPLE-CONTENT smp00: sessions checked=" +
                checked +
                " content asserted in=" +
                contentAsserted +
                " of them with a still that was no witness=" +
                stillsThatWereNoWitness
        );
        assertTrue("at least one lens was checked", checked >= rectangles.length);
    }

    /**
     * Compares one sample with what the preview shows and with a still of the same session.
     *
     * <p>The preview is the reference: a sample has to show what the view shows, which for a front
     * camera is the view's mirror image. An EXIF-preserving still as displayed is a second witness
     * of the same - upright, and not mirrored for either camera - on every camera whose JPEG stream
     * shows the scene the way its other streams do. One camera is known not to, see
     * {@link #isTheFrontCameraOfAnOldEmulatorImage}; there the still is no witness, what was
     * measured is logged, and the comparison with the preview stands alone.
     *
     * @return true when the scene allowed the comparison and it was asserted
     */
    private boolean compareWithStillAndPreview(String label, boolean front, boolean stillIsFile, Picture sample) throws Exception {
        Report again = rig.sampleAndAwait(85);
        assertEquals(label, "sample", again.type);
        // Each picture is reduced to its signature and let go at once, and a mirror image is taken
        // of the signature: before API 26 the pixels live on the Java heap, 48 MB on the emulator
        // images, and a full-screen preview alone is 7 MB of it.
        int[] seen = signatureOf(SessionRig.displayed(sample));
        double stability = SessionRig.difference(seen, signatureOf(SessionRig.displayed(SessionRig.read(again.detail, false))));
        double asymmetry = SessionRig.difference(seen, mirrored(seen));

        Report still = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals(label + "\n" + rig.timeline(), "picture", still.type);
        Bitmap stillBitmap = SessionRig.displayed(SessionRig.read(still.detail, stillIsFile));
        int[] stillSeen = SessionRig.signature(stillBitmap, COLUMNS, ROWS);
        Bitmap stillSmall = small(stillBitmap);
        stillBitmap.recycle();
        Bitmap preview = rig.previewBitmap();
        assertNotNull(label + ": the preview shows a frame", preview);
        int[] asShown = signatureOf(preview);
        int[] shown = front ? mirrored(asShown) : asShown;

        double toStill = SessionRig.difference(seen, stillSeen);
        double toStillMirrored = SessionRig.difference(seen, mirrored(stillSeen));
        double toPreview = SessionRig.difference(seen, shown);
        double toPreviewAsShown = SessionRig.difference(seen, asShown);
        boolean comparable = stability < STILL && asymmetry > DISTINCT;
        boolean stillAgrees = toStill < SAME_AS_STILL && toStillMirrored > SAME_AS_STILL;
        // Only when the still is not the sample: which turn or mirror image of it would be, and
        // whether the still shows what its own preview shows.
        Closest closest = comparable && !stillAgrees ? closestTurn(stillSmall, seen) : null;
        double stillToPreview = SessionRig.difference(stillSeen, shown);
        Log.i(
            LOG_TAG,
            "SAMPLE-CONTENT " +
                label +
                " stability=" +
                round(stability) +
                " asymmetry=" +
                round(asymmetry) +
                " sample~still=" +
                round(toStill) +
                " sample~mirror(still)=" +
                round(toStillMirrored) +
                " sample~preview" +
                (front ? "(unmirrored)" : "") +
                "=" +
                round(toPreview) +
                " sample~preview(as shown)=" +
                round(toPreviewAsShown) +
                " still~preview" +
                (front ? "(unmirrored)" : "") +
                "=" +
                round(stillToPreview) +
                " asserted=" +
                comparable +
                (closest != null ? " | the still is not the sample; " + closest : "")
        );
        if (!comparable) {
            return false;
        }
        assertTrue(label + ": the sample shows what the preview shows (difference " + toPreview + ")", toPreview < SAME_AS_VIEW);
        if (front) {
            assertTrue(
                label + ": the preview of a front camera is mirrored, the sample is not (difference " + toPreviewAsShown + ")",
                toPreviewAsShown > SAME_AS_VIEW
            );
        }
        if (stillAgrees) {
            return true;
        }
        String measured =
            "sample~still " +
            round(toStill) +
            ", sample~mirror(still) " +
            round(toStillMirrored) +
            ", still~preview " +
            round(stillToPreview) +
            "; " +
            closest;
        assertTrue(
            label + ": the sample does not show what the still shows, and this is not the camera known for it: " + measured,
            isTheFrontCameraOfAnOldEmulatorImage(front)
        );
        assertEquals(
            label + ": on that camera the still is the sample " + OLD_EMULATOR_FRONT_STILL + ", and nothing else: " + measured,
            OLD_EMULATOR_FRONT_STILL,
            closest.name
        );
        assertTrue(label + ": " + measured, closest.difference < SAME_AS_STILL);
        stillsThatWereNoWitness++;
        Log.w(LOG_TAG, "SAMPLE-CONTENT " + label + " STILL-NO-WITNESS (front camera of an emulator image older than API 26): " + measured);
        return true;
    }

    /**
     * What the still of {@link #isTheFrontCameraOfAnOldEmulatorImage} is, next to a sample of the same
     * session: upside down, and nothing else. Measured on API 25 and API 24: difference 6.3 to 7.0
     * for the still turned by 180 degrees - what a rear still differs by on the same images - against
     * 23 to 45 for each of the seven other turns and mirror images.
     */
    private static final String OLD_EMULATOR_FRONT_STILL = "turned by 180";

    /** How many comparisons of this test took the still for no witness; logged with the test's totals. */
    private int stillsThatWereNoWitness;

    /**
     * The front camera of the emulator images of API 24 and 25, given a picture file as its scene.
     * Its JPEG stream shows the scene upside down next to its own preview and analysis streams. Both
     * cameras of such an image are given the same picture, report the same sensor orientation (90)
     * and deliver the same JPEG byte for byte (247 294 bytes in the run that found this), while the
     * frames of the front camera's other two streams differ from the rear camera's. Nothing the
     * camera reports tells its JPEG stream from the rear camera's, so the plugin turns both stills
     * alike, and the front one comes out upside down next to its preview. A physical device, and an
     * emulator image of API 26 or later, is not this camera: there the still has to agree with the
     * sample, and this test fails when it does not.
     */
    private static boolean isTheFrontCameraOfAnOldEmulatorImage(boolean front) {
        boolean emulator = "ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE);
        return front && emulator && Build.VERSION.SDK_INT < Build.VERSION_CODES.O;
    }

    private static final class Closest {

        final String name;
        final double difference;
        final String all;

        Closest(String name, double difference, String all) {
            this.name = name;
            this.difference = difference;
            this.all = all;
        }

        @Override
        public String toString() {
            return "closest to the sample: the still " + name + " (difference " + round(difference) + "); all eight: " + all;
        }
    }

    /** @return the signature of a picture that is not needed afterwards */
    private static int[] signatureOf(Bitmap bitmap) {
        int[] signature = SessionRig.signature(bitmap, COLUMNS, ROWS);
        bitmap.recycle();
        return signature;
    }

    /**
     * @return the signature of the mirror image of the picture {@code signature} describes: the
     *         cells of every row in the opposite order
     */
    private static int[] mirrored(int[] signature) {
        int[] mirror = new int[signature.length];
        for (int row = 0; row < ROWS; row++) {
            for (int column = 0; column < COLUMNS; column++) {
                System.arraycopy(signature, (row * COLUMNS + column) * 3, mirror, (row * COLUMNS + (COLUMNS - 1 - column)) * 3, 3);
            }
        }
        return mirror;
    }

    /** @return a copy of the picture no longer than 320 pixels, enough for a signature and cheap to turn */
    private static Bitmap small(Bitmap bitmap) {
        float scale = 320f / Math.max(bitmap.getWidth(), bitmap.getHeight());
        if (scale >= 1f) {
            return bitmap.copy(Bitmap.Config.ARGB_8888, false);
        }
        return Bitmap.createScaledBitmap(
            bitmap,
            Math.max(1, Math.round(bitmap.getWidth() * scale)),
            Math.max(1, Math.round(bitmap.getHeight() * scale)),
            true
        );
    }

    /**
     * @param still a small copy of the still, see {@link #small}
     * @return which of the still's four turns, mirrored or not, is nearest to the signature given
     */
    private static Closest closestTurn(Bitmap still, int[] seen) {
        String name = null;
        double least = Double.MAX_VALUE;
        StringBuilder all = new StringBuilder();
        for (int degrees : new int[] { 0, 90, 180, 270 }) {
            Bitmap turned = SessionRig.turned(still, degrees);
            for (boolean mirror : new boolean[] { false, true }) {
                String candidate = (degrees == 0 ? "as it is" : "turned by " + degrees) + (mirror ? ", then mirrored" : "");
                double difference = SessionRig.difference(seen, SessionRig.signature(mirror ? mirrored(turned) : turned, COLUMNS, ROWS));
                all.append(all.length() > 0 ? ", " : "").append(candidate).append(' ').append(round(difference));
                if (difference < least) {
                    least = difference;
                    name = candidate;
                }
            }
        }
        return new Closest(name, least, all.toString());
    }

    /** The sample part of GEO-E01, at this level: a turn of the display turns the sample as it turns the still. */
    @Test
    public void smp00_geo_theSampleFollowsEveryDisplayRotationLikeTheStillForFixedSizeRectangles() throws Exception {
        int[] lenses = rig.lenses();
        int[] rotations = { Surface.ROTATION_0, Surface.ROTATION_90, Surface.ROTATION_180, Surface.ROTATION_270 };
        int checked = 0;
        int contentAsserted = 0;
        for (boolean front : new boolean[] { false, true }) {
            if (lenses[front ? 1 : 0] == 0) {
                Log.w(LOG_TAG, "SAMPLE-GEO: no " + (front ? "front" : "rear") + " camera on this device; that lens was not run");
                continue;
            }
            for (PreviewGeometry.Request rectangle : new PreviewGeometry.Request[] { WIDE, SQUARE }) {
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
                    assertEquals("the analysis stream follows the turn", rotation, snapshot.analysisTargetRotation);
                    String label =
                        (front ? "front" : "rear") +
                        " R=" +
                        snapshot.rectangleWidth +
                        "x" +
                        snapshot.rectangleHeight +
                        " display=" +
                        PreviewGeometry.surfaceRotationToDegrees(rotation) +
                        " frame=" +
                        snapshot.captureRotationDegrees;

                    Report report = rig.sampleAndAwait(85);
                    assertEquals(label + "\n" + rig.timeline(), "sample", report.type);
                    Picture sample = SessionRig.read(report.detail, false);
                    SampleStats stats = rig.lastSampleStats;
                    assertEquals(
                        label + ": the frame is turned by what the stream says",
                        snapshot.captureRotationDegrees,
                        stats.rotationDegrees
                    );
                    double wanted = (double) snapshot.rectangleWidth / snapshot.rectangleHeight;
                    assertEquals(
                        label + ": shape of " + sample,
                        wanted,
                        (double) sample.encodedWidth / sample.encodedHeight,
                        wanted * 0.02
                    );
                    Log.i(LOG_TAG, "SAMPLE-GEO " + label + " sample=" + sample + " " + stats);
                    if (compareWithStillAndPreview(label, front, false, sample)) {
                        contentAsserted++;
                    }
                    checked++;
                }
                rig.stop();
            }
        }
        Log.i(
            LOG_TAG,
            "SAMPLE-CONTENT smp00_geo: rotations checked=" +
                checked +
                " content asserted in=" +
                contentAsserted +
                " of them with a still that was no witness=" +
                stillsThatWereNoWitness
        );
        assertTrue("at least one lens was checked", checked >= 2 * rotations.length);
    }

    // ------------------------------------------------------------------ Q-E02 at this level

    @Test
    public void smp00_quality_changesTheBytesAndTheTablesNotTheDimensions() throws Exception {
        rig.startAndAwaitReady(SessionRig.defaults());

        Picture low = sample(20);
        Picture high = sample(100);
        Picture lowAgain = sample(20);
        Picture byDefault = sample(StillCaptureOptions.DEFAULT_QUALITY);
        Picture zero = sample(0);

        String sizes = "20: " + low + ", 100: " + high + ", 20 again: " + lowAgain + ", 85: " + byDefault + ", 0: " + zero;
        Log.i(LOG_TAG, "SAMPLE-QUALITY " + sizes);
        for (Picture picture : new Picture[] { high, lowAgain, byDefault, zero }) {
            assertEquals(sizes, low.encodedWidth, picture.encodedWidth);
            assertEquals(sizes, low.encodedHeight, picture.encodedHeight);
        }
        assertTrue(sizes, low.bytes.length < byDefault.bytes.length);
        assertTrue(sizes, byDefault.bytes.length < high.bytes.length);
        assertTrue("quality 0 is valid and smaller still: " + sizes, zero.bytes.length <= low.bytes.length);

        int[] tableLow = luminanceTable(low.bytes);
        int[] tableHigh = luminanceTable(high.bytes);
        assertFalse("the quantisation tables of 20 and 100 differ", Arrays.equals(tableLow, tableHigh));
        assertTrue(
            "the third sample's table is the first's: nothing sticks from the call between",
            Arrays.equals(tableLow, luminanceTable(lowAgain.bytes))
        );
    }

    // ------------------------------------------------------------------ SMP-I01

    @Test
    public void smpI01_twoSamplesInOneTurnTheSecondIsRefusedAndTheFirstCompletes() throws Exception {
        rig.startAndAwaitReady(SessionRig.defaults());

        rig.onMain(() -> {
            rig.session.takeSample(85);
            rig.session.takeSample(85);
        });

        Report refused = rig.nextSample(1_000L);
        assertEquals(rig.timeline(), "sampleError", refused.type);
        assertEquals("A capture sample is already in progress", refused.detail);
        Report first = rig.nextSample(6_000L);
        assertEquals(rig.timeline(), "sample", first.type);
        SessionRig.read(first.detail, false);
        rig.expectNoSample(500L);
        assertEquals(2, rig.sampleReports.size());
    }

    @Test
    public void smpI01_aSampleAndACaptureTogetherBothResolve() throws Exception {
        rig.startAndAwaitReady(SessionRig.defaults());

        rig.onMain(() -> {
            rig.session.takePicture(StillCaptureOptions.of(null, null, null));
            rig.session.takeSample(85);
        });

        assertEquals(rig.timeline(), "sample", rig.nextSample(6_000L).type);
        assertEquals(rig.timeline(), "picture", rig.next(15_000L).type);
        rig.expectNoSample(300L);
        rig.expectNothing(300L);
    }

    @Test
    public void smpI01_aSampleBeforeThePreviewIsReadyIsRefusedWithTheMessageItAlwaysHad() {
        rig.holdStreaming.set(1);
        rig.start(SessionRig.defaults());
        rig.waitUntil("the first frame is held", 8_000L, () -> rig.heldStreaming.size() == 1);

        Report refused = rig.sampleAndAwait(85);

        assertEquals("sampleError", refused.type);
        assertEquals("camera preview is not ready", refused.detail);
        Snapshot snapshot = rig.snapshot();
        assertFalse("nothing was installed for a call that was refused", snapshot.analyzerInstalled);

        rig.onMain(() -> rig.heldStreaming.get(0).run());
        assertEquals("started", rig.next(SessionRig.READY_TIMEOUT_MS).type);
        assertEquals("sample", rig.sampleAndAwait(85).type);
    }

    // ------------------------------------------------------------------ readiness does not depend on samples

    @Test
    public void smpI01_thePreviewBecomesReadyWithoutAnyAnalysisFrameAndWithNoAnalyzer() {
        // An analysis stream that would deliver nothing at all.
        rig.withholdAnalysisFrames = true;

        rig.startAndAwaitReady(SessionRig.defaults());

        Snapshot snapshot = rig.snapshot();
        assertTrue(snapshot.ready);
        assertEquals(BindLadder.Configuration.I0, snapshot.configuration);
        assertFalse("no analyzer until a sample is asked for", snapshot.analyzerInstalled);
        assertFalse(snapshot.analysisFrameSeen);
        assertEquals("the stream delivered nothing because nothing asked it to", 0, rig.analysisFramesOffered.get());

        // Pause and resume, flip: the same.
        Snapshot before = snapshot;
        rig.pause();
        rig.resume();
        Snapshot resumed = rig.awaitReadyAfter(before.generation);
        assertFalse(resumed.analyzerInstalled);
        assertEquals(0, rig.analysisFramesOffered.get());
    }

    // ------------------------------------------------------------------ SMP-I02

    /** Holds the first encode that reaches it until the test lets it go. */
    private static final class EncodeGate implements Runnable {

        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger encodes = new AtomicInteger();
        /** Which encode to hold: 1 for the first. */
        final int hold;

        EncodeGate(int hold) {
            this.hold = hold;
        }

        @Override
        public void run() {
            if (encodes.incrementAndGet() != hold) {
                return;
            }
            reached.countDown();
            try {
                if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new AssertionError("the test never released the encode");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    public void smpI02_anAbortedSamplesHeldEncodeNeverSettlesTheSampleAfterThePauseAndResume() throws Exception {
        EncodeGate gate = new EncodeGate(1);
        rig.atSampleEncode = gate;
        rig.startAndAwaitReady(SessionRig.defaults());
        Snapshot first = rig.snapshot();

        // A: a frame is claimed, and its encode is held.
        rig.sample(85);
        assertTrue(rig.timeline(), gate.reached.await(5, TimeUnit.SECONDS));

        rig.pause();
        Report a = rig.nextSample(2_000L);
        assertEquals("sampleError", a.type);
        assertEquals(CameraXPreviewSession.ERROR_PAUSED_BEFORE_SAMPLE, a.detail);

        rig.resume();
        Snapshot resumed = rig.awaitReadyAfter(first.generation);
        assertFalse("a new generation has a new analyzer, not installed yet", resumed.analyzerInstalled);

        // B, while A's encode is still held on the thread of A's generation.
        Report b = rig.sampleAndAwait(85);
        assertEquals("B resolves with a frame of its own generation\n" + rig.timeline(), "sample", b.type);
        SessionRig.read(b.detail, false);
        assertEquals(resumed.generation, rig.lastSampleStats.generation);

        // A's encode finishes late.
        gate.release.countDown();
        rig.expectNoSample(1_000L);
        assertEquals("one rejection for A, one sample for B, nothing else\n" + rig.timeline(), 2, rig.sampleReports.size());
        assertEquals("and the session can sample again", "sample", rig.sampleAndAwait(85).type);
    }

    // ------------------------------------------------------------------ SMP-I03

    @Test
    public void smpI03_stopWhileASampleIsProcessedReportsNothingAndDestroyRejectsOnce() throws Exception {
        // stop(): the bridge has rejected the call itself, so the session reports nothing - not
        // then, and not when the encode finishes.
        EncodeGate stopGate = new EncodeGate(1);
        rig.atSampleEncode = stopGate;
        rig.startAndAwaitReady(SessionRig.defaults());
        rig.sample(85);
        assertTrue(stopGate.reached.await(5, TimeUnit.SECONDS));
        rig.stop();
        rig.expectNoSample(400L);
        stopGate.release.countDown();
        rig.expectNoSample(800L);
        assertEquals(rig.timeline(), 0, rig.sampleReports.size());

        // A destroyed host: one rejection.
        EncodeGate destroyGate = new EncodeGate(1);
        rig.atSampleEncode = destroyGate;
        rig.startAndAwaitReady(SessionRig.defaults());
        rig.sample(85);
        assertTrue(destroyGate.reached.await(5, TimeUnit.SECONDS));
        rig.destroy();
        Report rejection = rig.nextSample(2_000L);
        assertEquals("sampleError", rejection.type);
        assertEquals(CameraXPreviewSession.ERROR_DESTROYED_BEFORE_SAMPLE, rejection.detail);
        destroyGate.release.countDown();
        rig.expectNoSample(800L);
        assertEquals(1, rig.sampleReports.size());
    }

    // ------------------------------------------------------------------ SMP-I04

    @Test
    public void smpI04_noFrameRejectsAtTheDeadlineAndAHeldEncodeRejectsAsNotCompletedAtTheSameDeadline() throws Exception {
        // No frame, on a stream that has delivered before: the first sample is served normally.
        rig.startAndAwaitReady(SessionRig.defaults());
        assertEquals("sample", rig.sampleAndAwait(85).type);
        Snapshot before = rig.snapshot();
        assertTrue(before.analysisFrameSeen);

        rig.withholdAnalysisFrames = true;
        long admitted = SystemClock.uptimeMillis();
        rig.sample(85);
        Report noFrame = rig.nextSample(4_000L);
        long took = noFrame.atMs - admitted;
        assertEquals("sampleError", noFrame.type);
        assertEquals("captureSample did not receive a frame within 2000ms", noFrame.detail);
        assertTrue("rejected at the deadline, after " + took + " ms", took >= 2_000L && took <= 2_000L + DEADLINE_TOLERANCE_MS);
        assertEquals(
            "a stream that had delivered a frame before is stalled, not dead: no rebind",
            before.generation,
            rig.snapshot().generation
        );
        assertEquals(BindLadder.Configuration.I0, rig.snapshot().configuration);

        // Frames again: the next sample is served by the same generation.
        rig.withholdAnalysisFrames = false;
        assertEquals(rig.timeline(), "sample", rig.sampleAndAwait(85).type);
        assertEquals("analysis", rig.lastSampleStats.source);

        // An encode that does not finish: the same deadline, the other message.
        EncodeGate gate = new EncodeGate(1);
        rig.atSampleEncode = gate;
        admitted = SystemClock.uptimeMillis();
        rig.sample(85);
        assertTrue(gate.reached.await(5, TimeUnit.SECONDS));
        Report notCompleted = rig.nextSample(4_000L);
        took = notCompleted.atMs - admitted;
        assertEquals("sampleError", notCompleted.type);
        assertEquals("captureSample did not complete within 2000ms", notCompleted.detail);
        assertTrue("rejected at the deadline, after " + took + " ms", took >= 2_000L && took <= 2_000L + DEADLINE_TOLERANCE_MS);
        assertEquals("a slow encode does not change the source of samples", before.generation, rig.snapshot().generation);

        // The late result changes nothing, and the session samples again.
        gate.release.countDown();
        rig.expectNoSample(800L);
        assertEquals(rig.timeline(), "sample", rig.sampleAndAwait(85).type);
        assertEquals("analysis", rig.lastSampleStats.source);
        assertEquals(before.generation, rig.snapshot().generation);
    }

    // ------------------------------------------------------------------ the deadline against a busy main thread

    /**
     * The main thread is busy when the sample's deadline passes. That delays the deadline's wake-up
     * and the stream's frames alike - the camera library hands every frame over through the main
     * thread - and when the main thread is free again, a frame that was queued before the wake-up
     * is handled first: after the deadline, and before the code that knows it. That frame is not
     * in time. It is not copied or encoded, the call is rejected for not having received a frame,
     * and the stream - which did not deliver by the deadline - is given up for the preview view,
     * once.
     *
     * <p>The order is arranged with two tasks on the main thread, both queued before the deadline:
     * one that keeps it busy across the deadline, and a second, shorter one behind the frames that
     * queue up meanwhile, which gives the sample thread time to finish with the first of them
     * before the wake-up runs.
     */
    @Test
    public void smpI10_aFrameThatArrivesAfterTheDeadlineButBeforeItsDelayedWakeUpIsNotClaimed() throws Exception {
        rig.withholdAnalysisFrames = true;
        rig.startAndAwaitReady(SessionRig.defaults());
        Snapshot first = rig.snapshot();
        assertEquals(BindLadder.Configuration.I0, first.configuration);
        final AtomicInteger encodes = new AtomicInteger();
        rig.atSampleEncode = encodes::incrementAndGet;
        android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());

        long admitted = SystemClock.uptimeMillis();
        rig.sample(85);
        // Busy from 300 ms before the deadline until 600 ms after it.
        SystemClock.sleep(Math.max(0L, admitted + SampleRequestTracker.DEADLINE_MS - 300L - SystemClock.uptimeMillis()));
        final CountDownLatch busy = new CountDownLatch(1);
        main.post(() -> {
            busy.countDown();
            SystemClock.sleep(900L);
        });
        assertTrue(busy.await(2, TimeUnit.SECONDS));
        // Queued 100 ms before the deadline, behind the frames that have queued up by then and
        // ahead of the wake-up: the pause in which the sample thread deals with the first frame.
        SystemClock.sleep(Math.max(0L, admitted + SampleRequestTracker.DEADLINE_MS - 100L - SystemClock.uptimeMillis()));
        assertTrue("queued before the deadline", SystemClock.uptimeMillis() < admitted + SampleRequestTracker.DEADLINE_MS - 20L);
        main.post(() -> SystemClock.sleep(300L));
        // From 150 ms after the deadline the camera's frames are let through - the first frames
        // this stream delivers to the session at all.
        SystemClock.sleep(Math.max(0L, admitted + SampleRequestTracker.DEADLINE_MS + 150L - SystemClock.uptimeMillis()));
        final int offered = rig.analysisFramesOffered.get();
        rig.withholdAnalysisFrames = false;

        Report rejected = rig.nextSample(4_000L);
        long took = rejected.atMs - admitted;
        assertEquals("sampleError", rejected.type);
        assertEquals(
            "no frame arrived in time; after " + took + " ms\n" + rig.timeline(),
            "captureSample did not receive a frame within 2000ms",
            rejected.detail
        );
        assertTrue("the wake-up was late, as arranged: " + took + " ms", took >= SampleRequestTracker.DEADLINE_MS + 400L);
        assertTrue("a frame reached the analyzer after the deadline and before the rejection", rig.analysisFramesOffered.get() > offered);
        assertEquals("the late frame was not encoded", 0, encodes.get());
        assertTrue(rig.indexOfStep("sample deadline expired: NO_FRAME_EVER", 0) >= 0);

        // The stream did not deliver by the deadline: the reduced set, one generation later.
        Snapshot switched = rig.awaitReadyAfter(first.generation);
        assertEquals(BindLadder.Configuration.I1, switched.configuration);
        assertEquals(GenerationEvidence.Reason.SAMPLE_SOURCE, switched.reason);
        assertEquals(first.generation + 1, switched.generation);
        rig.expectNoSample(500L);
        assertEquals("one outcome for the one call", 1, rig.sampleReports.size());

        Report next = rig.sampleAndAwait(85);
        assertEquals(rig.timeline(), "sample", next.type);
        assertEquals("view", rig.lastSampleStats.source);
        assertEquals("and no further rebind", switched.generation, rig.snapshot().generation);
    }

    // ------------------------------------------------------------------ the view's copy when the encoder does not come back

    /**
     * The reduced set, and an encoder that stops. Every later sample copies the view, waits for the
     * sample thread and is rejected at its deadline. Its copy is recycled at that moment - not when
     * the thread comes back - so what is held is the one picture under the encoder, and one that
     * waits at most.
     */
    @Test
    public void smpI09_aStuckEncoderHoldsOneCopyOfTheViewHoweverManySamplesFollowAndTheSessionSamplesAgain() throws Exception {
        EncodeGate gate = new EncodeGate(1);
        rig.atSampleEncode = gate;
        rig.failI0 = true;
        rig.startAndAwaitReady(SessionRig.config(false, FOOTER, false, true));
        Snapshot started = rig.snapshot();
        assertEquals(BindLadder.Configuration.I1, started.configuration);
        assertEquals(0, started.viewPicturesOwned);

        // The first sample reaches the encoder, which does not return.
        rig.sample(85);
        assertTrue(gate.reached.await(5, TimeUnit.SECONDS));
        assertEquals("under the encoder", 1, rig.snapshot().viewPicturesOwned);
        Report first = rig.nextSample(4_000L);
        assertEquals("captureSample did not complete within 2000ms", first.detail);
        assertEquals("a picture is never recycled under the encoder that reads it", 1, rig.snapshot().viewPicturesOwned);

        // Three more while the thread is stuck.
        for (int retry = 1; retry <= 3; retry++) {
            long admitted = SystemClock.uptimeMillis();
            rig.sample(85);
            assertEquals("retry " + retry + ": the one being encoded and the one that waits", 2, rig.snapshot().viewPicturesOwned);
            Report rejected = rig.nextSample(4_000L);
            long took = rejected.atMs - admitted;
            assertEquals("retry " + retry, "sampleError", rejected.type);
            assertEquals("retry " + retry, "captureSample did not complete within 2000ms", rejected.detail);
            assertTrue(
                "retry " + retry + ": at its deadline, after " + took + " ms",
                took >= 2_000L && took <= 2_000L + DEADLINE_TOLERANCE_MS
            );
            assertEquals(
                "retry " + retry + ": its copy is given up at the deadline, while the thread is still stuck",
                1,
                rig.snapshot().viewPicturesOwned
            );
        }
        Snapshot stuck = rig.snapshot();
        assertEquals("never more than two at once", 2, stuck.mostViewPicturesOwned);
        assertEquals(4, stuck.viewPicturesEver);
        assertEquals(started.generation, stuck.generation);

        // A copy that waits when its generation ends is given up with it, and the call is ended once.
        rig.sample(85);
        assertEquals(2, rig.snapshot().viewPicturesOwned);
        rig.rotationOverride = Surface.ROTATION_90;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        Report interrupted = rig.nextSample(4_000L);
        assertEquals("sampleError", interrupted.type);
        assertEquals("camera preview was restarted before the capture sample completed", interrupted.detail);
        Snapshot rebound = rig.awaitReadyAfter(stuck.generation);
        assertEquals(BindLadder.Configuration.I1, rebound.configuration);
        assertEquals("only the one under the old generation's encoder is left", 1, rebound.viewPicturesOwned);
        assertEquals(2, rebound.mostViewPicturesOwned);

        // The new generation has a thread of its own: it samples while the old one is still stuck.
        Report served = rig.sampleAndAwait(85);
        assertEquals(rig.timeline(), "sample", served.type);
        Picture picture = SessionRig.read(served.detail, false);
        assertEquals("view", rig.lastSampleStats.source);
        assertTrue(picture.encodedWidth > 0 && picture.encodedHeight > 0);
        assertEquals(1, rig.snapshot().viewPicturesOwned);

        // The stuck encoder comes back: it recycles its own picture, and nothing is reported for it.
        int outcomes = rig.sampleReports.size();
        gate.release.countDown();
        rig.waitUntil(
            "the picture that was under the encoder is recycled by it",
            3_000L,
            () -> rig.session.snapshot().viewPicturesOwned == 0
        );
        rig.expectNoSample(600L);
        assertEquals("four timeouts, one interruption, one sample; nothing for the stale result", 6, outcomes);
        assertEquals(outcomes, rig.sampleReports.size());
        assertEquals(6, rig.snapshot().viewPicturesEver);
        assertEquals(2, rig.snapshot().mostViewPicturesOwned);
        assertEquals(rig.timeline(), "sample", rig.sampleAndAwait(85).type);
        assertEquals(0, rig.snapshot().viewPicturesOwned);
    }

    // ------------------------------------------------------------------ BND-U03 in the session, BND-I02

    @Test
    public void bndU03_aDeadlineOnAStreamThatNeverDeliveredRejectsThatCallAndLaterSamplesComeFromThePreviewView() throws Exception {
        rig.withholdAnalysisFrames = true;
        rig.startAndAwaitReady(SessionRig.defaults());
        Snapshot first = rig.snapshot();
        assertEquals(BindLadder.Configuration.I0, first.configuration);

        long admitted = SystemClock.uptimeMillis();
        rig.sample(85);
        Report rejected = rig.nextSample(4_000L);
        assertEquals("sampleError", rejected.type);
        assertEquals("captureSample did not receive a frame within 2000ms", rejected.detail);
        long took = rejected.atMs - admitted;
        assertTrue("after " + took + " ms", took >= 2_000L && took <= 2_000L + DEADLINE_TOLERANCE_MS);

        // The session has begun a generation with the reduced set, by itself.
        Snapshot reduced = rig.awaitReadyAfter(first.generation);
        assertEquals(rig.timeline(), GenerationEvidence.Reason.SAMPLE_SOURCE, reduced.reason);
        assertEquals(BindLadder.Configuration.I1, reduced.configuration);
        assertNull(reduced.analysisResolution);
        assertEquals(
            "the preferred set is not tried again for it",
            BindLadder.Configuration.I1,
            rig.bindAttempts.get(rig.bindAttempts.size() - 1)
        );
        assertEquals("one attempt for the first generation, one for this", 2, rig.bindAttempts.size());
        assertEquals("nobody's start or flip was touched", 1, rig.reports.size());

        // Later samples work, from the view.
        Report served = rig.sampleAndAwait(85);
        assertEquals(rig.timeline(), "sample", served.type);
        Picture sample = SessionRig.read(served.detail, false);
        assertEquals("view", rig.lastSampleStats.source);
        assertEquals("the resolution of the rectangle", reduced.rectangleWidth, sample.encodedWidth);
        assertEquals(reduced.rectangleHeight, sample.encodedHeight);

        // The next generation tries the analysis stream again.
        rig.withholdAnalysisFrames = false;
        rig.pause();
        rig.resume();
        Snapshot resumed = rig.awaitReadyAfter(reduced.generation);
        assertEquals(BindLadder.Configuration.I0, resumed.configuration);
        assertEquals("sample", rig.sampleAndAwait(85).type);
        assertEquals("analysis", rig.lastSampleStats.source);
    }

    /**
     * No frame within the deadline says "this stream is dead" only when the camera was otherwise
     * working. A capture can hold the other streams back while it runs, so a wait that a capture
     * overlapped decides nothing: the call is rejected, the generation stays.
     */
    @Test
    public void bndU03_noVerdictAboutTheStreamIsDrawnFromAWaitThatACaptureOverlapped() throws Exception {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        rig.atSourceJpeg = () -> {
            reached.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        };
        rig.withholdAnalysisFrames = true;
        rig.startAndAwaitReady(SessionRig.defaults());
        Snapshot first = rig.snapshot();

        // A capture that is still in flight when the sample's deadline passes.
        rig.sample(85);
        rig.capture(StillCaptureOptions.of(null, null, null));
        assertTrue(reached.await(10, TimeUnit.SECONDS));
        Report rejected = rig.nextSample(4_000L);
        assertEquals("captureSample did not receive a frame within 2000ms", rejected.detail);
        rig.waitUntil(
            "the session notes that it keeps its source",
            2_000L,
            () -> rig.indexOfStep("sample source kept: a capture was in flight", 0) >= 0
        );
        release.countDown();
        assertEquals(rig.timeline(), "picture", rig.next(10_000L).type);
        SystemClock.sleep(400L);
        Snapshot afterCapture = rig.snapshot();
        assertEquals("nothing was rebound, during the capture or after it", first.generation, afterCapture.generation);
        assertEquals(BindLadder.Configuration.I0, afterCapture.configuration);
        assertTrue(afterCapture.ready);

        // A capture that begins and ends while the sample waits.
        rig.atSourceJpeg = null;
        int keptBefore = countSteps("sample source kept: a capture was in flight");
        rig.sample(85);
        assertEquals(rig.timeline(), "picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        Report second = rig.nextSample(4_000L);
        assertEquals("captureSample did not receive a frame within 2000ms", second.detail);
        rig.waitUntil("kept again", 2_000L, () -> countSteps("sample source kept: a capture was in flight") == keptBefore + 1);
        assertEquals(first.generation, rig.snapshot().generation);

        // The same wait with no capture anywhere near it decides.
        rig.sample(85);
        Report third = rig.nextSample(4_000L);
        assertEquals("captureSample did not receive a frame within 2000ms", third.detail);
        Snapshot reduced = rig.awaitReadyAfter(first.generation);
        assertEquals(rig.timeline(), GenerationEvidence.Reason.SAMPLE_SOURCE, reduced.reason);
        assertEquals(BindLadder.Configuration.I1, reduced.configuration);
        assertEquals("sample", rig.sampleAndAwait(85).type);
    }

    /** The same when the preview itself is not streaming: the whole camera is away, not one stream. */
    @Test
    public void bndU03_noVerdictAboutTheStreamIsDrawnWhileThePreviewItselfIsNotStreaming() throws Exception {
        rig.withholdAnalysisFrames = true;
        rig.startAndAwaitReady(SessionRig.defaults());
        Snapshot first = rig.snapshot();

        // Seam: the view reports that it is not drawing camera frames, as while the camera is being reopened.
        rig.previewStreamingOverride = Boolean.FALSE;
        rig.sample(85);
        Report rejected = rig.nextSample(4_000L);
        assertEquals("sampleError", rejected.type);
        assertEquals("captureSample did not receive a frame within 2000ms", rejected.detail);
        rig.waitUntil(
            "the session notes that it keeps its source",
            2_000L,
            () -> rig.indexOfStep("sample source kept: the preview is not streaming", 0) >= 0
        );
        SystemClock.sleep(400L);
        Snapshot kept = rig.snapshot();
        assertEquals("nothing was rebound", first.generation, kept.generation);
        assertEquals(BindLadder.Configuration.I0, kept.configuration);

        // The preview streams again and the analysis stream still delivers nothing: now it decides.
        rig.previewStreamingOverride = null;
        rig.sample(85);
        assertEquals("captureSample did not receive a frame within 2000ms", rig.nextSample(4_000L).detail);
        Snapshot reduced = rig.awaitReadyAfter(first.generation);
        assertEquals(GenerationEvidence.Reason.SAMPLE_SOURCE, reduced.reason);
        assertEquals(BindLadder.Configuration.I1, reduced.configuration);
    }

    @Test
    public void bndI02_inTheReducedSetASampleIsWhatThePreviewShowsAndTheFrontCamerasIsNotMirrored() throws Exception {
        int[] lenses = rig.lenses();
        int contentAsserted = 0;
        int checked = 0;
        for (boolean front : new boolean[] { false, true }) {
            if (lenses[front ? 1 : 0] == 0) {
                Log.w(LOG_TAG, "BND-I02: no " + (front ? "front" : "rear") + " camera on this device; that lens was not run");
                continue;
            }
            for (PreviewGeometry.Request rectangle : new PreviewGeometry.Request[] { FOOTER, WIDE }) {
                // The reference: the same rectangle with the analysis stream.
                rig.failI0 = false;
                rig.startAndAwaitReady(SessionRig.config(front, rectangle, false, true));
                Picture reference = sample(85);
                rig.stop();

                // Forced: the preferred set cannot be bound.
                rig.failI0 = true;
                rig.startAndAwaitReady(SessionRig.config(front, rectangle, true, true));
                Snapshot snapshot = rig.snapshot();
                assertEquals(BindLadder.Configuration.I1, snapshot.configuration);
                String label = (front ? "front" : "rear") + " R=" + snapshot.rectangleWidth + "x" + snapshot.rectangleHeight;
                List<String> filesBefore = rig.pluginFiles();

                Report report = rig.sampleAndAwait(85);
                assertEquals(label + "\n" + rig.timeline(), "sample", report.type);
                Picture sample = SessionRig.read(report.detail, false);
                SampleStats stats = rig.lastSampleStats;
                Log.i(LOG_TAG, "BND-I02 " + label + " sample=" + sample + " " + stats + " reference=" + reference);
                assertEquals(label, "view", stats.source);
                assertEquals(label + ": the front camera's view is mirrored, so its sample is turned back", front, stats.mirroredBack);
                assertFalse(label, sample.hasExif);
                assertEquals(label + ": base64 whatever storeToFile says; no file", filesBefore, rig.pluginFiles());
                assertEquals(label + ": the resolution of the rectangle", snapshot.rectangleWidth, sample.encodedWidth);
                assertEquals(label, snapshot.rectangleHeight, sample.encodedHeight);

                // What it shows: the sample of the analysis stream, and the preview.
                Bitmap seen = SessionRig.displayed(sample);
                int[] signature = SessionRig.signature(seen, COLUMNS, ROWS);
                Bitmap referenceBitmap = SessionRig.displayed(reference);
                double toReference = SessionRig.difference(signature, SessionRig.signature(referenceBitmap, COLUMNS, ROWS));
                double toReferenceMirrored = SessionRig.difference(
                    signature,
                    SessionRig.signature(mirrored(referenceBitmap), COLUMNS, ROWS)
                );
                Bitmap preview = rig.previewBitmap();
                double toPreviewAsShown = SessionRig.difference(signature, SessionRig.signature(preview, COLUMNS, ROWS));
                double asymmetry = SessionRig.difference(signature, SessionRig.signature(mirrored(seen), COLUMNS, ROWS));
                double stability = SessionRig.difference(signature, SessionRig.signature(SessionRig.displayed(sample(85)), COLUMNS, ROWS));
                boolean comparable = stability < STILL && asymmetry > DISTINCT;
                Log.i(
                    LOG_TAG,
                    "SAMPLE-CONTENT BND-I02 " +
                        label +
                        " stability=" +
                        round(stability) +
                        " asymmetry=" +
                        round(asymmetry) +
                        " view sample~analysis sample=" +
                        round(toReference) +
                        " ~mirror(analysis sample)=" +
                        round(toReferenceMirrored) +
                        " ~preview(as shown)=" +
                        round(toPreviewAsShown) +
                        " asserted=" +
                        comparable
                );
                if (comparable) {
                    assertTrue(
                        label + ": the same picture as the analysis stream gives (difference " + toReference + ")",
                        toReference < SAME_AS_VIEW
                    );
                    assertTrue(
                        label + ": and not its mirror image (difference " + toReferenceMirrored + ")",
                        toReferenceMirrored > SAME_AS_VIEW
                    );
                    if (front) {
                        assertTrue(
                            label + ": the view itself is the mirror image (difference " + toPreviewAsShown + ")",
                            toPreviewAsShown > SAME_AS_VIEW
                        );
                    } else {
                        assertTrue(
                            label + ": the view itself shows the same (difference " + toPreviewAsShown + ")",
                            toPreviewAsShown < SAME
                        );
                    }
                    contentAsserted++;
                }
                checked++;
                rig.stop();
            }
        }
        rig.failI0 = false;
        Log.i(LOG_TAG, "SAMPLE-CONTENT bndI02: sessions checked=" + checked + " content asserted in=" + contentAsserted);
        assertTrue(checked >= 2);
    }

    /** A measurement, not a gate: what a sample from the preview view costs at a full-screen rectangle. */
    @Test
    public void bndI03_theCostOfASampleFromThePreviewViewAtAFullScreenRectangle() throws Exception {
        // Where the encode runs: never on the main thread.
        final List<String> encodeThreads = Collections.synchronizedList(new ArrayList<String>());
        rig.atSampleEncode = () ->
            encodeThreads.add(
                Thread.currentThread().getName() + (android.os.Looper.myLooper() == android.os.Looper.getMainLooper() ? " (main)" : "")
            );
        rig.failI0 = true;
        rig.startAndAwaitReady(SessionRig.config(false, FOOTER, false, true));
        Snapshot snapshot = rig.snapshot();
        assertEquals(BindLadder.Configuration.I1, snapshot.configuration);

        List<Long> copy = new ArrayList<>();
        List<Long> encode = new ArrayList<>();
        List<Long> total = new ArrayList<>();
        int bytes = 0;
        for (int index = 0; index < 12; index++) {
            Picture sample = sample(85);
            SampleStats stats = rig.lastSampleStats;
            copy.add(stats.frameMs);
            encode.add(stats.encodeMs);
            total.add(stats.totalMs);
            bytes = sample.bytes.length;
            SystemClock.sleep(150L);
        }
        Log.i(
            LOG_TAG,
            "BND-I03 view sample at R=" +
                snapshot.rectangleWidth +
                "x" +
                snapshot.rectangleHeight +
                " (" +
                ((long) snapshot.rectangleWidth * snapshot.rectangleHeight) +
                " px), preview stream " +
                snapshot.previewResolution +
                ": main-thread copy ms " +
                copy +
                " median " +
                median(copy) +
                "; encode ms (sample thread) " +
                encode +
                " median " +
                median(encode) +
                "; admission to delivery ms " +
                total +
                " median " +
                median(total) +
                "; last JPEG " +
                bytes +
                " bytes"
        );
        assertTrue("every call resolved inside its deadline", Collections.max(total) < SampleRequestTracker.DEADLINE_MS);
        assertEquals(12, encodeThreads.size());
        for (String thread : encodeThreads) {
            assertEquals(
                "the picture is copied on the main thread and encoded on the generation's sample thread",
                "camera-preview-sample-g" + snapshot.generation,
                thread
            );
        }
    }

    // ------------------------------------------------------------------ SMP-I05

    @Test
    public void smpI05_fiveSamplesASecondForAMinuteAllResolveAndTheImageQueueNeverOverflows() throws Exception {
        // The outcome of each of the 300 is kept, its picture is not: see SessionRig.keepSamplePictures.
        rig.keepSamplePictures = false;
        rig.startAndAwaitReady(SessionRig.defaults());
        String marker = "SMP-I05 begins " + SystemClock.uptimeMillis();
        Log.i(LOG_TAG, marker);

        long started = SystemClock.uptimeMillis();
        int resolved = 0;
        long slowest = 0L;
        List<Long> totals = new ArrayList<>();
        for (int index = 0; index < 300; index++) {
            long due = started + index * 200L;
            long wait = due - SystemClock.uptimeMillis();
            if (wait > 0) {
                SystemClock.sleep(wait);
            }
            Report report = rig.sampleAndAwait(85);
            assertEquals("sample " + index + "\n" + rig.timeline(), "sample", report.type);
            assertTrue("sample " + index + " is a JPEG: " + report.detail, report.detail.startsWith(SessionRig.JPEG_NOT_KEPT));
            resolved++;
            totals.add(rig.lastSampleStats.totalMs);
            slowest = Math.max(slowest, rig.lastSampleStats.totalMs);
        }
        long elapsed = SystemClock.uptimeMillis() - started;
        Snapshot snapshot = rig.snapshot();

        // The device log since the marker: a camera client that does not give its images back
        // makes the image reader complain.
        SessionRig.LogCount warnings = rig.countInDeviceLogSince(marker, "maxImages", "Unable to acquire a buffer item", "Too many images");
        int overflows = warnings.lines;
        Log.i(
            LOG_TAG,
            "SMP-I05 resolved=" +
                resolved +
                " of 300 in " +
                elapsed +
                " ms (" +
                (Math.round((resolved * 10_000.0) / elapsed) / 10.0) +
                " per second); admission to delivery: median " +
                median(totals) +
                " ms, slowest " +
                slowest +
                " ms; image-queue warnings in the device log: " +
                overflows +
                " (marker found: " +
                warnings.markerFound +
                "); one analyzer for all of them: generation " +
                snapshot.generation
        );
        assertEquals(300, resolved);
        assertEquals("image-queue warnings in the device log", 0, overflows);
        assertTrue("the stream stayed active between the samples", snapshot.analyzerInstalled);
        assertEquals("300 samples, 300 outcomes", 300, rig.sampleReports.size());
    }

    // ------------------------------------------------------------------ SMP-I06

    /** A measurement with one gate: a sample that has to start the analysis stream resolves within 500 ms. */
    @Test
    public void smpI06_admissionToFrameTimeForASampleThatStartsTheStreamAndForOneInsideTheWindow() throws Exception {
        List<Long> coldFrame = new ArrayList<>();
        List<Long> coldTotal = new ArrayList<>();
        List<Long> warmFrame = new ArrayList<>();
        List<Long> warmTotal = new ArrayList<>();
        for (int round = 0; round < 5; round++) {
            rig.startAndAwaitReady(SessionRig.defaults());
            sample(85);
            SampleStats cold = rig.lastSampleStats;
            assertTrue("the first sample of a generation installs the analyzer", cold.analyzerInstalledForIt);
            coldFrame.add(cold.frameMs);
            coldTotal.add(cold.totalMs);
            for (int index = 0; index < 3; index++) {
                SystemClock.sleep(120L);
                sample(85);
                SampleStats warm = rig.lastSampleStats;
                assertFalse(warm.analyzerInstalledForIt);
                warmFrame.add(warm.frameMs);
                warmTotal.add(warm.totalMs);
            }
            rig.stop();
        }
        Log.i(
            LOG_TAG,
            "SMP-I06 a sample that starts the stream: admission to frame ms " +
                coldFrame +
                " median " +
                median(coldFrame) +
                ", admission to delivery ms " +
                coldTotal +
                " median " +
                median(coldTotal) +
                " | inside the window: admission to frame ms " +
                warmFrame +
                " median " +
                median(warmFrame) +
                ", admission to delivery ms " +
                warmTotal +
                " median " +
                median(warmTotal)
        );
        assertTrue(
            "a sample that starts the stream resolves within 500 ms (median of five: " + median(coldTotal) + " ms, all: " + coldTotal + ")",
            median(coldTotal) <= 500L
        );
    }

    // ------------------------------------------------------------------ idle release, immediate resampling

    @Test
    public void smpI07_theAnalyzerStaysForASampleInsideTheWindowAndIsReleasedOnlyAfterTheStreamHasBeenIdle() throws Exception {
        rig.startAndAwaitReady(SessionRig.defaults());
        Snapshot started = rig.snapshot();
        assertFalse(started.analyzerInstalled);

        // A installs the analyzer; B, immediately after, finds it there.
        sample(85);
        assertTrue(rig.lastSampleStats.analyzerInstalledForIt);
        long aSettledAt = rig.sampleReports.get(0).atMs;
        sample(85);
        assertFalse("an immediate second sample does not install anything", rig.lastSampleStats.analyzerInstalledForIt);
        long bSettledAt = rig.sampleReports.get(1).atMs;
        assertTrue(rig.snapshot().analyzerInstalled);
        int installs = countSteps("analyzer installed");
        assertEquals(1, installs);

        // C is admitted shortly before the release scheduled after B is due, and its encode is
        // held across that moment: the release must find the stream busy and do nothing.
        EncodeGate gate = new EncodeGate(1);
        rig.atSampleEncode = gate;
        long due = bSettledAt + SampleRequestTracker.IDLE_RELEASE_MS;
        SystemClock.sleep(Math.max(0L, due - 350L - SystemClock.uptimeMillis()));
        rig.sample(85);
        assertTrue(rig.timeline(), gate.reached.await(2, TimeUnit.SECONDS));
        SystemClock.sleep(Math.max(0L, due + 300L - SystemClock.uptimeMillis()));
        assertTrue(
            "the analyzer is still installed although the release of B was due\n" + rig.timeline(),
            rig.snapshot().analyzerInstalled
        );
        assertEquals(0, countSteps("analyzer released"));
        gate.release.countDown();
        Report c = rig.nextSample(3_000L);
        assertEquals(rig.timeline(), "sample", c.type);
        rig.atSampleEncode = null;

        // Nothing after C: its release is honoured, once, about three seconds later.
        long cSettledAt = c.atMs;
        rig.waitUntil("the analyzer is released", SampleRequestTracker.IDLE_RELEASE_MS + 1_500L, () ->
            !rig.session.snapshot().analyzerInstalled
        );
        long releasedAfter = SystemClock.uptimeMillis() - cSettledAt;
        assertTrue(
            "released after the idle window, not before: " + releasedAfter + " ms",
            releasedAfter >= SampleRequestTracker.IDLE_RELEASE_MS - 50L
        );
        assertEquals(1, countSteps("analyzer released"));
        assertTrue("the preview is untouched by all this", rig.ready());
        assertEquals(started.generation, rig.snapshot().generation);
        int framesAtRelease = rig.analysisFramesOffered.get();
        SystemClock.sleep(600L);
        assertTrue(
            "a released stream delivers nothing more (" + (rig.analysisFramesOffered.get() - framesAtRelease) + " frames since)",
            rig.analysisFramesOffered.get() - framesAtRelease <= 1
        );

        // The next sample installs it again and is served.
        sample(85);
        assertTrue(rig.lastSampleStats.analyzerInstalledForIt);
        assertEquals(2, countSteps("analyzer installed"));
        Log.i(
            LOG_TAG,
            "SMP-I07 A settled at " +
                aSettledAt +
                ", B at " +
                bSettledAt +
                ", C (held across B's release) at " +
                cSettledAt +
                "; analyzer released " +
                releasedAfter +
                " ms after C; reinstalled for the next sample, which took " +
                rig.lastSampleStats.totalMs +
                " ms"
        );
    }

    // ------------------------------------------------------------------ interruptions

    @Test
    public void smpI08_aSampleInterruptedByAFlipSettlesOnceAndTheNextSampleIsUsable() throws Exception {
        int[] lenses = rig.lenses();
        assumeTrue("needs a rear and a front camera; this device has " + lenses[0] + " and " + lenses[1], lenses[0] > 0 && lenses[1] > 0);
        EncodeGate gate = new EncodeGate(1);
        rig.atSampleEncode = gate;
        rig.startAndAwaitReady(SessionRig.defaults());

        rig.sample(85);
        assertTrue(gate.reached.await(5, TimeUnit.SECONDS));
        assertNull("a sample does not hold a flip back", rig.flip());
        Report rejection = rig.nextSample(2_000L);
        assertEquals("sampleError", rejection.type);
        assertEquals(CameraXPreviewSession.ERROR_SWITCHED_BEFORE_SAMPLE, rejection.detail);
        assertEquals(rig.timeline(), "flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);

        gate.release.countDown();
        rig.expectNoSample(800L);
        assertEquals(1, rig.sampleReports.size());
        Report next = rig.sampleAndAwait(85);
        assertEquals(rig.timeline(), "sample", next.type);
        assertTrue("from the camera that is bound now", rig.lastSampleStats.front);
    }

    @Test
    public void smpI08_aSampleInterruptedByARebindOrAFailedCameraSettlesOnceAndTheNextSampleIsUsable() throws Exception {
        // A turn of the display: the view port is rebound.
        EncodeGate gate = new EncodeGate(1);
        rig.atSampleEncode = gate;
        rig.startAndAwaitReady(SessionRig.defaults());
        Snapshot before = rig.snapshot();
        rig.sample(85);
        assertTrue(gate.reached.await(5, TimeUnit.SECONDS));
        rig.rotationOverride = before.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        Report rebound = rig.nextSample(3_000L);
        assertEquals("sampleError", rebound.type);
        assertEquals(CameraXPreviewSession.ERROR_RESTARTED_BEFORE_SAMPLE, rebound.detail);
        Snapshot after = rig.awaitReadyAfter(before.generation);
        assertEquals(GenerationEvidence.Reason.VIEWPORT, after.reason);
        gate.release.countDown();
        rig.expectNoSample(800L);
        assertEquals(1, rig.sampleReports.size());
        assertEquals(rig.timeline(), "sample", rig.sampleAndAwait(85).type);
        rig.stop();
        rig.rotationOverride = null;

        // A critical camera error on a ready preview.
        final MutableLiveData<CameraState> cameraState = rig.callOnMain(() -> {
            MutableLiveData<CameraState> state = new MutableLiveData<>();
            state.setValue(CameraState.create(CameraState.Type.OPEN));
            return state;
        });
        rig.cameraStateOverride = cameraState;
        EncodeGate second = new EncodeGate(1);
        rig.atSampleEncode = second;
        rig.startAndAwaitReady(SessionRig.defaults());
        Snapshot healthy = rig.snapshot();
        int samplesBefore = rig.sampleReports.size();
        rig.sample(85);
        assertTrue(second.reached.await(5, TimeUnit.SECONDS));
        rig.onMain(() ->
            cameraState.setValue(
                CameraState.create(CameraState.Type.CLOSING, CameraState.StateError.create(CameraState.ERROR_CAMERA_FATAL_ERROR))
            )
        );
        Report failed = rig.nextSample(2_000L);
        assertEquals("sampleError", failed.type);
        assertEquals(CameraXPreviewSession.ERROR_FAILED_BEFORE_SAMPLE, failed.detail);
        assertTrue(rig.snapshot().failed);
        second.release.countDown();
        rig.expectNoSample(800L);
        assertEquals(samplesBefore + 1, rig.sampleReports.size());

        // A failed preview refuses a sample with a reason; after a pause and a resume it works again.
        Report refused = rig.sampleAndAwait(85);
        assertEquals("sampleError", refused.type);
        assertEquals("camera preview is not ready", refused.detail);
        rig.cameraStateOverride = null;
        rig.pause();
        rig.resume();
        rig.awaitReadyAfter(healthy.generation);
        assertEquals(rig.timeline(), "sample", rig.sampleAndAwait(85).type);
    }

    // ------------------------------------------------------------------ helpers

    private Picture sample(int quality) throws Exception {
        Report report = rig.sampleAndAwait(quality);
        assertEquals(rig.timeline(), "sample", report.type);
        return SessionRig.read(report.detail, false);
    }

    private int countSteps(String text) {
        int count = 0;
        int from = 0;
        while (true) {
            int index = rig.indexOfStep(text, from);
            if (index < 0) {
                return count;
            }
            count++;
            from = index + 1;
        }
    }

    static Bitmap mirrored(Bitmap bitmap) {
        Matrix matrix = new Matrix();
        matrix.setScale(-1f, 1f);
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, false);
    }

    private static long median(List<Long> values) {
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        return sorted.get(sorted.size() / 2);
    }

    private static String round(double value) {
        return String.valueOf(Math.round(value * 10.0) / 10.0);
    }

    /** The first quantisation table (the luminance table) of a JPEG, in the order it is stored. */
    static int[] luminanceTable(byte[] jpeg) {
        int offset = 2;
        while (offset + 4 <= jpeg.length) {
            if ((jpeg[offset] & 0xFF) != 0xFF) {
                break;
            }
            int marker = jpeg[offset + 1] & 0xFF;
            int length = ((jpeg[offset + 2] & 0xFF) << 8) | (jpeg[offset + 3] & 0xFF);
            if (marker == 0xDB) {
                int position = offset + 4;
                int end = offset + 2 + length;
                while (position < end) {
                    int info = jpeg[position] & 0xFF;
                    int precision = info >> 4;
                    int id = info & 0x0F;
                    int entry = precision == 0 ? 1 : 2;
                    if (id == 0) {
                        int[] table = new int[64];
                        for (int index = 0; index < 64; index++) {
                            int at = position + 1 + index * entry;
                            table[index] = entry == 1 ? jpeg[at] & 0xFF : ((jpeg[at] & 0xFF) << 8) | (jpeg[at + 1] & 0xFF);
                        }
                        return table;
                    }
                    position += 1 + 64 * entry;
                }
            }
            if (marker == 0xDA) {
                break;
            }
            offset += 2 + length;
        }
        throw new AssertionError("no luminance quantisation table found");
    }
}
