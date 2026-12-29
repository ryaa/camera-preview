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
import androidx.exifinterface.media.ExifInterface;
import androidx.lifecycle.MutableLiveData;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.ahm.capacitor.camera.preview.CameraXPreviewSession.Snapshot;
import com.ahm.capacitor.camera.preview.SessionRig.Picture;
import com.ahm.capacitor.camera.preview.SessionRig.Report;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.MethodSorters;

/**
 * Still capture through the session, with the device's real camera, in a bare activity. The picture
 * content is whatever the camera sees; what is checked is its shape, size, metadata, and what is
 * left on disk on every way out - including the failures, which are injected at the storage steps.
 */
@RunWith(AndroidJUnit4.class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class CameraXStillCaptureTest {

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

    /** Storage steps that can stop at a chosen point until the test lets them go on, or fail there. */
    private static final class GateIo extends StillImageProcessor.Io {

        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile boolean holdAfterPictureIsOnDisk;
        volatile boolean holdAfterEncode;
        volatile IOException failWrite;
        volatile IOException failMetadata;
        volatile IOException failRead;
        volatile boolean failBase64WithOutOfMemory;
        /** Ids handed out, in this order, before real ones: a way to make a file name collide. */
        final List<String> forcedIds = Collections.synchronizedList(new ArrayList<String>());
        final List<String> idsHandedOut = Collections.synchronizedList(new ArrayList<String>());

        @Override
        String newId(int length) {
            String id = forcedIds.isEmpty() ? super.newId(length) : forcedIds.remove(0);
            idsHandedOut.add(id);
            return id;
        }

        private void hold() {
            reached.countDown();
            try {
                if (!release.await(20, TimeUnit.SECONDS)) {
                    throw new AssertionError("the test never released the gate");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        void writeJpeg(Bitmap bitmap, int quality, File target) throws IOException {
            if (failWrite != null) {
                // A partial file, as a full disk leaves one.
                FileOutputStream out = new FileOutputStream(target);
                out.write(new byte[] { (byte) 0xFF, (byte) 0xD8 });
                out.close();
                throw failWrite;
            }
            super.writeJpeg(bitmap, quality, target);
        }

        @Override
        void writeMetadata(byte[] sourceJpeg, File target, int exifOrientation, int width, int height) throws IOException {
            if (failMetadata != null) {
                throw failMetadata;
            }
            super.writeMetadata(sourceJpeg, target, exifOrientation, width, height);
            if (holdAfterPictureIsOnDisk) {
                hold();
            }
        }

        @Override
        byte[] encodeJpeg(Bitmap bitmap, int quality) throws IOException {
            byte[] encoded = super.encodeJpeg(bitmap, quality);
            if (holdAfterEncode) {
                hold();
            }
            return encoded;
        }

        @Override
        void writeBytes(byte[] bytes, File target) throws IOException {
            if (failWrite != null) {
                FileOutputStream out = new FileOutputStream(target);
                out.write(bytes, 0, 2);
                out.close();
                throw failWrite;
            }
            super.writeBytes(bytes, target);
            if (holdAfterPictureIsOnDisk) {
                hold();
            }
        }

        @Override
        byte[] readBytes(File file) throws IOException {
            if (failRead != null) {
                throw failRead;
            }
            return super.readBytes(file);
        }

        @Override
        String toBase64(byte[] bytes) {
            if (failBase64WithOutOfMemory) {
                throw new OutOfMemoryError("test");
            }
            return super.toBase64(bytes);
        }
    }

    // ------------------------------------------------------------------ the picture and the rectangle

    @Test
    public void capture01_everyModeReturnsThePictureOfTheRectangleUnderTheCeiling() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            for (boolean storeToFile : new boolean[] { false, true }) {
                String label = "exifPreserving=" + exifPreserving + " storeToFile=" + storeToFile;
                List<String> filesBefore = rig.pluginFiles();
                rig.startAndAwaitReady(SessionRig.config(false, FULL, storeToFile, exifPreserving));
                Snapshot snapshot = rig.snapshot();

                Report report = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
                assertEquals(label + "\n" + rig.timeline(), "picture", report.type);
                Picture picture = SessionRig.read(report.detail, storeToFile);
                Log.i(LOG_TAG, "CAPTURE " + label + " " + snapshot + " picture=" + picture);

                double wanted = (double) snapshot.rectangleWidth / snapshot.rectangleHeight;
                assertEquals(
                    label + ": shape of " + picture,
                    wanted,
                    (double) picture.displayedWidth() / picture.displayedHeight(),
                    wanted * 0.01
                );
                assertTrue(label + ": " + picture, picture.pixels() < StillSizePolicy.DEFAULT_PIXEL_BUDGET);

                if (exifPreserving) {
                    assertTrue(label, picture.hasExif);
                    rig.assertPreservingOrientation(label, snapshot, picture);
                    ExifInterface exif = new ExifInterface(new ByteArrayInputStream(picture.bytes));
                    assertEquals(String.valueOf(picture.encodedWidth), exif.getAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION));
                    assertEquals(String.valueOf(picture.encodedHeight), exif.getAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION));
                    assertFalse(label + ": no thumbnail", exif.hasThumbnail());
                } else {
                    assertFalse(label + ": no EXIF segment at all", picture.hasExif);
                }

                List<String> filesAfter = rig.pluginFiles();
                if (storeToFile) {
                    File result = new File(report.detail);
                    assertTrue(result.isFile());
                    assertTrue(result.getName(), result.getName().matches("cpcp_capture_[0-9a-f]{8}\\.jpg"));
                    assertEquals(label + ": exactly the result file was added", filesBefore.size() + 1, filesAfter.size());
                } else {
                    assertEquals(label + ": a base64 capture leaves no file", filesBefore, filesAfter);
                }
                rig.stop();
            }
        }
    }

    @Test
    public void capture02_sizeArgumentsFitInsideTheBoxAndOneAloneMeansNone() throws Exception {
        rig.startAndAwaitReady(SessionRig.config(false, FULL, false, false));
        Snapshot snapshot = rig.snapshot();
        double wanted = (double) snapshot.rectangleWidth / snapshot.rectangleHeight;

        Picture none = SessionRig.read(picture(StillCaptureOptions.of(null, null, null)), false);
        Picture widthOnly = SessionRig.read(picture(StillCaptureOptions.of(null, 640, null)), false);
        Picture heightOnly = SessionRig.read(picture(StillCaptureOptions.of(null, null, 480)), false);
        assertEquals(none.encodedWidth + "x" + none.encodedHeight, widthOnly.encodedWidth + "x" + widthOnly.encodedHeight);
        assertEquals(none.encodedWidth + "x" + none.encodedHeight, heightOnly.encodedWidth + "x" + heightOnly.encodedHeight);

        Picture landscapeRequest = SessionRig.read(picture(StillCaptureOptions.of(null, 640, 480)), false);
        Picture portraitRequest = SessionRig.read(picture(StillCaptureOptions.of(null, 480, 640)), false);
        assertEquals(
            "the same numbers either way round",
            landscapeRequest.encodedWidth + "x" + landscapeRequest.encodedHeight,
            portraitRequest.encodedWidth + "x" + portraitRequest.encodedHeight
        );
        int longEdge = Math.max(landscapeRequest.encodedWidth, landscapeRequest.encodedHeight);
        int shortEdge = Math.min(landscapeRequest.encodedWidth, landscapeRequest.encodedHeight);
        assertTrue("fits the box: " + landscapeRequest, longEdge <= 640 && shortEdge <= 480);
        assertTrue("and touches it: " + landscapeRequest, longEdge == 640 || shortEdge == 480);
        assertEquals(
            "the framing is the rectangle's",
            wanted,
            (double) landscapeRequest.encodedWidth / landscapeRequest.encodedHeight,
            wanted * 0.02
        );

        // Larger than anything this camera has: never upscaled, never beyond the box, the framing
        // of the rectangle - and no smaller than the picture the session gave before. Whether a
        // larger still stream is bound for it, and what follows from that, is the subject of
        // CameraXStillStreamUpgradeTest.
        Picture oversize = SessionRig.read(picture(StillCaptureOptions.of(null, 8000, 6000)), false);
        assertTrue("never beyond the box: " + oversize, Math.max(oversize.encodedWidth, oversize.encodedHeight) <= 8000);
        assertTrue("never beyond the box: " + oversize, Math.min(oversize.encodedWidth, oversize.encodedHeight) <= 6000);
        assertTrue("no smaller than before: " + oversize + " after " + none, oversize.pixels() >= none.pixels());
        assertEquals("the framing is the rectangle's", wanted, (double) oversize.encodedWidth / oversize.encodedHeight, wanted * 0.02);
    }

    @Test
    public void capture03_aSecondCaptureWhileOneIsInFlightIsRefusedAndTheFirstCompletes() throws Exception {
        GateIo io = new GateIo();
        io.holdAfterEncode = true;
        rig.io = io;
        rig.startAndAwaitReady(SessionRig.config(false, FULL, false, false));

        rig.capture(StillCaptureOptions.of(null, null, null));
        assertTrue(io.reached.await(10, TimeUnit.SECONDS));
        rig.capture(StillCaptureOptions.of(null, null, null));
        Report refused = rig.next(2_000L);
        assertEquals("pictureError", refused.type);
        assertEquals(CaptureCoordinator.ERROR_CAPTURE_IN_PROGRESS, refused.detail);

        io.release.countDown();
        Report first = rig.next(10_000L);
        assertEquals("picture", first.type);
        rig.expectNothing(500L);
    }

    @Test
    public void capture04_aTurnOfTheDisplayDuringACaptureIsAppliedAfterIt() throws Exception {
        GateIo io = new GateIo();
        io.holdAfterEncode = true;
        rig.io = io;
        rig.startAndAwaitReady(SessionRig.config(false, FULL, false, false));
        Snapshot before = rig.snapshot();

        rig.capture(StillCaptureOptions.of(null, null, null));
        assertTrue(io.reached.await(10, TimeUnit.SECONDS));

        rig.rotationOverride = before.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        rig.waitUntil("the change is noted as deferred", 3_000L, () -> rig.indexOfStep("view port change deferred", 0) >= 0);
        assertEquals("no rebind while the capture is in flight", before.generation, rig.snapshot().generation);
        assertTrue(rig.ready());

        io.release.countDown();
        Report report = rig.next(10_000L);
        assertEquals(rig.timeline(), "picture", report.type);
        Picture picture = SessionRig.read(report.detail, false);
        double wanted = (double) before.rectangleWidth / before.rectangleHeight;
        assertEquals(
            "the picture has the geometry it was accepted with",
            wanted,
            (double) picture.encodedWidth / picture.encodedHeight,
            wanted * 0.01
        );

        Snapshot after = rig.awaitReadyAfter(before.generation);
        assertEquals(GenerationEvidence.Reason.VIEWPORT, after.reason);
        assertEquals((int) rig.rotationOverride, after.viewPortRotation);
    }

    // ------------------------------------------------------------------ META-E02, META-I01 … META-I04

    @Test
    public void metaE02_theTagsTheCameraWroteSurviveInTheOutput() throws Exception {
        rig.startAndAwaitReady(SessionRig.config(false, FULL, true, true));
        Report report = rig.captureAndAwait(StillCaptureOptions.of(90, null, null));
        assertEquals(rig.timeline(), "picture", report.type);

        byte[] sourceBytes = rig.lastSourceJpeg;
        assertNotNull("the test hook kept the camera's bytes", sourceBytes);
        ExifInterface source = new ExifInterface(new ByteArrayInputStream(sourceBytes));
        Picture picture = SessionRig.read(report.detail, true);
        ExifInterface output = new ExifInterface(new ByteArrayInputStream(picture.bytes));

        int present = 0;
        StringBuilder carried = new StringBuilder();
        for (String tag : ExifPolicy.copiedTags()) {
            String original = source.getAttribute(tag);
            if (original != null) {
                SessionRig.assertSameTagValue(tag, original, output.getAttribute(tag));
                carried.append(tag).append('=').append(original).append("; ");
                present++;
            } else {
                assertNull("not invented: " + tag, output.getAttribute(tag));
            }
        }
        Log.i(LOG_TAG, "META-E02 the camera supplied " + present + " listed tag(s): " + carried);
        assertEquals(String.valueOf(picture.encodedWidth), output.getAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION));
        assertEquals(String.valueOf(picture.encodedHeight), output.getAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION));
        rig.assertPreservingOrientation("META-E02", rig.snapshot(), picture);
        assertFalse(output.hasThumbnail());
        assertNull(output.getAttribute(ExifInterface.TAG_MAKER_NOTE));
    }

    @Test
    public void metaI01_aCaptureAbortedByAPauseWhileItsPictureIsProcessedLeavesNoFile() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            for (boolean storeToFile : new boolean[] { false, true }) {
                if (!exifPreserving && !storeToFile) {
                    continue; // this combination never writes a file; it is covered by capture03
                }
                String label = "exifPreserving=" + exifPreserving + " storeToFile=" + storeToFile;
                List<String> filesBefore = rig.pluginFiles();
                GateIo io = new GateIo();
                io.holdAfterPictureIsOnDisk = true;
                rig.io = io;
                rig.startAndAwaitReady(SessionRig.config(false, FULL, storeToFile, exifPreserving));

                rig.capture(StillCaptureOptions.of(null, null, null));
                assertTrue(label + ": the picture is on disk", io.reached.await(10, TimeUnit.SECONDS));
                assertEquals(label + ": a file exists while it is being processed", filesBefore.size() + 1, rig.pluginFiles().size());

                rig.pause();
                Report report = rig.next(2_000L);
                assertEquals(label, "pictureError", report.type);
                assertEquals(label, CameraXPreviewSession.ERROR_PAUSED_BEFORE_CAPTURE, report.detail);

                io.release.countDown();
                awaitFiles(label, filesBefore);
                rig.expectNothing(800L);
                rig.stop();
            }
        }
    }

    @Test
    public void metaI01_aCaptureAbortedByStopWhileItsPictureIsProcessedLeavesNoFileAndReportsNothing() throws Exception {
        List<String> filesBefore = rig.pluginFiles();
        GateIo io = new GateIo();
        io.holdAfterPictureIsOnDisk = true;
        rig.io = io;
        rig.startAndAwaitReady(SessionRig.config(false, FULL, true, true));

        rig.capture(StillCaptureOptions.of(null, null, null));
        assertTrue(io.reached.await(10, TimeUnit.SECONDS));

        // stop() rejects the pending call itself, with its own message, before it closes the session.
        rig.stop();
        io.release.countDown();
        awaitFiles("after stop()", filesBefore);
        rig.expectNothing(800L);
    }

    // ------------------------------------------------------------------ OWN: a picture belongs to its capture until it is delivered

    /** How a capture is ended in the ownership tests. */
    private enum Ending {
        STOP,
        DESTROY,
        PAUSE
    }

    /**
     * The order the review asked for: the still thread has finished the picture - the file is
     * complete - and has handed the outcome to the main thread; the main thread has not looked at
     * it yet, and what it runs first is a stop, a destroyed host or a pause that was already under
     * way. The call must be settled once, with a rejection, and the picture nobody receives must
     * not stay on disk; a picture returned earlier must not be touched.
     */
    private void endAfterTheDeliveryWasPostedAndBeforeItIsProcessed(final Ending ending, boolean exifPreserving) throws Exception {
        String label = ending + " exifPreserving=" + exifPreserving;
        final GateIo io = new GateIo();
        rig.io = io;
        rig.startAndAwaitReady(SessionRig.config(false, FULL, true, exifPreserving));

        // An earlier capture that succeeded: its file is the caller's now.
        Report earlier = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals(label + "\n" + rig.timeline(), "picture", earlier.type);
        File earlierFile = new File(earlier.detail);
        byte[] earlierBytes = SessionRig.readFile(earlierFile);
        assertTrue(earlierBytes.length > 0);
        List<String> filesBefore = rig.pluginFiles();
        int reportsBefore = rig.reports.size();

        io.holdAfterPictureIsOnDisk = true;
        final CountDownLatch posted = new CountDownLatch(1);
        rig.deliveryPosted = posted;
        rig.capture(StillCaptureOptions.of(null, null, null));
        assertTrue(label + ": the picture is on disk", io.reached.await(10, TimeUnit.SECONDS));
        assertEquals(label + ": the new picture's file exists", filesBefore.size() + 1, rig.pluginFiles().size());

        final boolean[] postedInTime = { false };
        final List<String> filesAtTheEnding = new ArrayList<>();
        final CameraXPreviewSession session = rig.session;
        rig.onMain(() -> {
            // The main thread is held here. The still thread goes on, finds its capture still
            // active, keeps the file and posts the delivery - behind this very block.
            io.release.countDown();
            try {
                postedInTime[0] = posted.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            filesAtTheEnding.addAll(rig.pluginFiles());
            switch (ending) {
                case STOP:
                    session.close(false);
                    break;
                case DESTROY:
                    session.close(true);
                    break;
                default:
                    session.onHostPause();
                    break;
            }
        });
        assertTrue(label + ": the delivery was posted before the session was ended", postedInTime[0]);
        assertEquals(
            label + ": the finished picture was on disk when the session was ended",
            filesBefore.size() + 1,
            filesAtTheEnding.size()
        );

        // Whatever is still in the main thread's queue - the posted delivery - runs now.
        rig.instrumentation.waitForIdleSync();
        SystemClock.sleep(600L);
        rig.instrumentation.waitForIdleSync();

        if (ending == Ending.STOP) {
            // stop() rejects the pending call itself, in the plugin class, before it closes the
            // session: the session reports nothing - above all, no picture.
            rig.expectNothing(900L);
            assertEquals(label + ": the session reports nothing after stop()", reportsBefore, rig.reports.size());
        } else {
            Report rejection = rig.next(2_000L);
            assertEquals(label + "\n" + rig.timeline(), "pictureError", rejection.type);
            assertEquals(
                label,
                ending == Ending.DESTROY
                    ? CameraXPreviewSession.ERROR_DESTROYED_BEFORE_CAPTURE
                    : CameraXPreviewSession.ERROR_PAUSED_BEFORE_CAPTURE,
                rejection.detail
            );
            // And nothing follows: no success after the rejection, no second rejection.
            rig.expectNothing(900L);
            assertEquals(label + ": exactly one outcome", reportsBefore + 1, rig.reports.size());
        }
        assertEquals(label + ": the undelivered picture is gone and nothing else changed", filesBefore, rig.pluginFiles());
        assertTrue(label + ": the earlier picture is still there", earlierFile.isFile());
        assertTrue(label + ": and is unchanged", Arrays.equals(earlierBytes, SessionRig.readFile(earlierFile)));

        assertTrue(earlierFile.delete());
        if (ending == Ending.PAUSE) {
            rig.stop();
        } else {
            rig.session = null;
        }
        rig.io = null;
        rig.deliveryPosted = null;
    }

    @Test
    public void own01_aStopBetweenThePostedDeliveryAndItsProcessingLeavesNoFileAndNoLateResult() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            endAfterTheDeliveryWasPostedAndBeforeItIsProcessed(Ending.STOP, exifPreserving);
        }
    }

    @Test
    public void own02_aDestroyedHostBetweenThePostedDeliveryAndItsProcessingRejectsOnceAndLeavesNoFile() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            endAfterTheDeliveryWasPostedAndBeforeItIsProcessed(Ending.DESTROY, exifPreserving);
        }
    }

    @Test
    public void own03_aPauseBetweenThePostedDeliveryAndItsProcessingRejectsOnceAndLeavesNoFile() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            endAfterTheDeliveryWasPostedAndBeforeItIsProcessed(Ending.PAUSE, exifPreserving);
        }
    }

    /**
     * Eight hexadecimal digits can repeat. A capture whose first name is the name of a picture
     * that was returned earlier must take another name: the earlier picture is neither overwritten
     * by the new one nor removed when the new capture fails or is aborted.
     */
    @Test
    public void own04_aNameThatCollidesWithAnEarlierPictureIsNeverWrittenToNorRemoved() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            String label = "exifPreserving=" + exifPreserving;
            GateIo io = new GateIo();
            rig.io = io;
            rig.startAndAwaitReady(SessionRig.config(false, FULL, true, exifPreserving));

            Report first = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
            assertEquals(label + "\n" + rig.timeline(), "picture", first.type);
            File firstFile = new File(first.detail);
            byte[] firstBytes = SessionRig.readFile(firstFile);
            String takenId = firstFile.getName().substring(StillImageProcessor.RESULT_PREFIX.length(), firstFile.getName().length() - 4);
            assertTrue(takenId, takenId.matches("[0-9a-f]{8}"));

            // The next capture is handed the taken id first.
            io.forcedIds.add(takenId);
            io.idsHandedOut.clear();
            Report second = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
            assertEquals(label + "\n" + rig.timeline(), "picture", second.type);
            File secondFile = new File(second.detail);
            assertEquals(label + ": the taken id was offered and another one was drawn", 2, io.idsHandedOut.size());
            assertNotNull(secondFile.getName());
            assertFalse(label + ": the second picture has its own name", secondFile.equals(firstFile));
            assertTrue(
                label + ": named as before: " + secondFile.getName(),
                secondFile.getName().matches("cpcp_capture_[0-9a-f]{8}\\.jpg")
            );
            assertTrue(label + ": the first picture is unchanged", Arrays.equals(firstBytes, SessionRig.readFile(firstFile)));
            assertTrue(secondFile.isFile());

            // A capture that collides and then fails: its clean-up must not remove the first picture.
            io.forcedIds.add(takenId);
            io.failWrite = new IOException("No space left on device");
            Report failed = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
            assertEquals(label, "pictureError", failed.type);
            io.failWrite = null;
            assertTrue(label + ": the first picture survives a failed capture that drew its name", firstFile.isFile());
            assertTrue(label, Arrays.equals(firstBytes, SessionRig.readFile(firstFile)));

            // A capture that collides and is then aborted while its picture is on disk.
            List<String> filesBeforeAbort = rig.pluginFiles();
            GateIo holding = new GateIo();
            holding.forcedIds.add(takenId);
            holding.holdAfterPictureIsOnDisk = true;
            rig.io = holding;
            rig.stop();
            rig.startAndAwaitReady(SessionRig.config(false, FULL, true, exifPreserving));
            rig.capture(StillCaptureOptions.of(null, null, null));
            assertTrue(holding.reached.await(10, TimeUnit.SECONDS));
            rig.pause();
            Report aborted = rig.next(2_000L);
            assertEquals(label, CameraXPreviewSession.ERROR_PAUSED_BEFORE_CAPTURE, aborted.detail);
            holding.release.countDown();
            awaitFiles(label + ": after the aborted capture", filesBeforeAbort);
            assertTrue(label + ": the first picture survives an aborted capture that drew its name", firstFile.isFile());
            assertTrue(label, Arrays.equals(firstBytes, SessionRig.readFile(firstFile)));

            rig.stop();
            assertTrue(firstFile.delete());
            assertTrue(secondFile.delete());
            rig.io = null;
        }
    }

    /**
     * A ready preview accepts a capture. The camera then asks for a new surface, which makes the
     * session "not ready" until that surface shows a frame - and in that interval the camera fails
     * critically. The failure arrives as a failed start-up of the replacement; the capture in
     * flight belongs to the same generation and must be rejected with it, once, instead of being
     * delivered as a success from a preview that has failed.
     */
    @Test
    public void own05_aCriticalErrorWhileASurfaceIsBeingReplacedRejectsTheCaptureInFlightOnce() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            String label = "exifPreserving=" + exifPreserving;
            final MutableLiveData<CameraState> cameraState = rig.callOnMain(() -> {
                MutableLiveData<CameraState> state = new MutableLiveData<>();
                state.setValue(CameraState.create(CameraState.Type.OPEN));
                return state;
            });
            rig.cameraStateOverride = cameraState;
            GateIo io = new GateIo();
            rig.io = io;
            rig.startAndAwaitReady(SessionRig.config(false, FULL, true, exifPreserving));

            Report earlier = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
            assertEquals(label + "\n" + rig.timeline(), "picture", earlier.type);
            File earlierFile = new File(earlier.detail);
            byte[] earlierBytes = SessionRig.readFile(earlierFile);
            List<String> filesBefore = rig.pluginFiles();
            int reportsBefore = rig.reports.size();

            // The capture is accepted while the preview is ready, and its delivery is held.
            io.holdAfterPictureIsOnDisk = true;
            rig.capture(StillCaptureOptions.of(null, null, null));
            assertTrue(label + ": the picture is on disk", io.reached.await(10, TimeUnit.SECONDS));
            assertEquals(label, filesBefore.size() + 1, rig.pluginFiles().size());

            // The camera asks for a new surface; its first frame is held back, so the session
            // stays not ready.
            final Snapshot before = rig.snapshot();
            rig.holdStreaming.set(1);
            final int requests = rig.surfaceRequests.size();
            assertTrue(rig.callOnMain(() -> rig.surfaceRequests.get(requests - 1).invalidate()));
            rig.waitUntil("the replacement slot exists and its first frame is held", 5_000L, () -> rig.heldStreaming.size() == 1);
            assertFalse(label + ": not ready while the surface is being replaced", rig.ready());
            assertEquals(label + ": the same generation", before.generation, rig.snapshot().generation);
            assertEquals(label + ": nothing was reported for the replacement itself", reportsBefore, rig.reports.size());

            // The critical error arrives before the replacement has shown a frame.
            rig.onMain(() ->
                cameraState.setValue(
                    CameraState.create(CameraState.Type.CLOSING, CameraState.StateError.create(CameraState.ERROR_CAMERA_FATAL_ERROR))
                )
            );
            Report rejection = rig.next(2_000L);
            assertEquals(label + "\n" + rig.timeline(), "pictureError", rejection.type);
            assertEquals(label, CameraXPreviewSession.ERROR_FAILED_BEFORE_CAPTURE, rejection.detail);
            assertFalse(rig.ready());
            assertTrue(label + ": the preview has failed", rig.snapshot().failed);

            // Now the held delivery is let go, and the held first frame as well.
            io.release.countDown();
            awaitFiles(label + ": the undelivered picture", filesBefore);
            rig.onMain(() -> rig.heldStreaming.get(0).run());
            rig.expectNothing(1_200L);
            assertEquals(label + ": one rejection and nothing else\n" + rig.timeline(), reportsBefore + 1, rig.reports.size());
            assertFalse(label + ": the late frame does not revive the failed preview", rig.ready());
            assertTrue(label + ": the earlier picture is untouched", Arrays.equals(earlierBytes, SessionRig.readFile(earlierFile)));

            rig.stop();
            rig.heldStreaming.clear();
            rig.cameraStateOverride = null;
            rig.io = null;
            assertTrue(earlierFile.delete());
        }
    }

    /**
     * The control for the test above, and the other half of its requirement: a critical error of a
     * camera that the session has already given back - an older generation - changes nothing. The
     * preview stays ready and a capture in flight completes.
     */
    @Test
    public void own05_control_aCriticalErrorOfAnOlderGenerationSettlesNothing() throws Exception {
        final MutableLiveData<CameraState> first = rig.callOnMain(() -> {
            MutableLiveData<CameraState> state = new MutableLiveData<>();
            state.setValue(CameraState.create(CameraState.Type.OPEN));
            return state;
        });
        rig.cameraStateOverride = first;
        GateIo io = new GateIo();
        io.holdAfterEncode = true;
        rig.io = io;
        rig.startAndAwaitReady(SessionRig.config(false, FULL, false, false));
        Snapshot before = rig.snapshot();

        // A new generation, watched through another state source.
        rig.cameraStateOverride = rig.callOnMain(() -> {
            MutableLiveData<CameraState> state = new MutableLiveData<>();
            state.setValue(CameraState.create(CameraState.Type.OPEN));
            return state;
        });
        rig.rotationOverride = before.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        Snapshot after = rig.awaitReadyAfter(before.generation);
        assertFalse("the old generation's camera is no longer watched", rig.callOnMain(first::hasObservers));

        rig.capture(StillCaptureOptions.of(null, null, null));
        assertTrue(io.reached.await(10, TimeUnit.SECONDS));
        rig.onMain(() ->
            first.setValue(
                CameraState.create(CameraState.Type.CLOSING, CameraState.StateError.create(CameraState.ERROR_CAMERA_FATAL_ERROR))
            )
        );
        rig.expectNothing(800L);
        assertTrue(rig.ready());
        assertEquals(after.generation, rig.snapshot().generation);

        io.release.countDown();
        assertEquals(rig.timeline(), "picture", rig.next(10_000L).type);
    }

    /**
     * The generation that accepted a capture is retired while the still thread works on the
     * camera's image, at each of the two places that matter:
     *
     * <ul>
     *   <li>after the image has been taken over and before it is processed;
     *   <li>after it has been processed - the frame's rotation is decided and the picture is
     *       written - and immediately before what the frame showed about the camera is remembered.
     * </ul>
     *
     * The still thread must not look at the retired generation: it has no camera any more. The
     * capture is settled once, its picture is not kept, and what the frame showed about the camera
     * is filed under the camera that took it - never under a camera that does not exist, which is
     * what reading the retired generation produced ("rear/-1").
     *
     * <p>Whether a frame shows anything depends on the camera: one that records the orientation
     * in its JPEG proves nothing by a frame's size, and then nothing is remembered at all. The
     * emulator cameras of API 24 and 25 do not record it; there the second place is where the
     * entry is made.
     */
    @Test
    public void own06_aGenerationRetiredBetweenTheImageAndItsProcessingSettlesOnceAndLearnsNothingWrong() throws Exception {
        for (final boolean beforeLearning : new boolean[] { false, true }) {
            for (final Ending ending : new Ending[] { Ending.PAUSE, Ending.DESTROY }) {
                retireWhileTheStillThreadWorks(ending, beforeLearning);
            }
        }
    }

    private void retireWhileTheStillThreadWorks(final Ending ending, final boolean beforeLearning) throws Exception {
        String label = "retired by " + ending + (beforeLearning ? " after processing, before learning" : " before processing");
        rig.startAndAwaitReady(SessionRig.config(false, FULL, true, true));
        Snapshot snapshot = rig.snapshot();
        // The key under which this camera is filed: its lens direction and sensor orientation.
        String ownKey = "rear/" + snapshot.sensorRotationDegrees;

        Report earlier = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals(label + "\n" + rig.timeline(), "picture", earlier.type);
        File earlierFile = new File(earlier.detail);
        byte[] earlierBytes = SessionRig.readFile(earlierFile);
        List<String> filesBefore = rig.pluginFiles();
        int reportsBefore = rig.reports.size();

        // Nothing is known about any camera from here on: whatever is in the memory afterwards
        // was put there by the capture under test.
        CameraXPreviewSession.forgetCameraOrientationHandling();
        rig.lastGeometry = null;

        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch goOn = new CountDownLatch(1);
        final CountDownLatch posted = new CountDownLatch(1);
        rig.deliveryPosted = posted;
        Runnable hold = () -> {
            reached.countDown();
            try {
                goOn.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        };
        if (beforeLearning) {
            rig.atFrameGeometry = hold;
        } else {
            rig.atSourceJpeg = hold;
        }
        rig.capture(StillCaptureOptions.of(null, null, null));
        assertTrue(label + ": the still thread got as far as intended", reached.await(10, TimeUnit.SECONDS));
        rig.atFrameGeometry = null;
        rig.atSourceJpeg = null;
        if (beforeLearning) {
            assertEquals(label + ": the picture has been written by now", filesBefore.size() + 1, rig.pluginFiles().size());
        }

        // The generation is retired now: its camera and use cases are cleared on the main thread.
        final CameraXPreviewSession session = rig.session;
        rig.onMain(() -> {
            if (ending == Ending.DESTROY) {
                session.close(true);
            } else {
                session.onHostPause();
            }
        });
        Report rejection = rig.next(2_000L);
        assertEquals(label + "\n" + rig.timeline(), "pictureError", rejection.type);
        assertEquals(
            label,
            ending == Ending.DESTROY
                ? CameraXPreviewSession.ERROR_DESTROYED_BEFORE_CAPTURE
                : CameraXPreviewSession.ERROR_PAUSED_BEFORE_CAPTURE,
            rejection.detail
        );

        // The still thread goes on with the image of a generation that no longer has a camera.
        goOn.countDown();
        assertTrue(label + ": the still thread finished and handed its outcome over", posted.await(10, TimeUnit.SECONDS));
        rig.instrumentation.waitForIdleSync();
        rig.expectNothing(900L);

        assertEquals(label + ": exactly one outcome", reportsBefore + 1, rig.reports.size());
        assertEquals(label + ": no picture was kept", filesBefore, rig.pluginFiles());
        assertTrue(label, Arrays.equals(earlierBytes, SessionRig.readFile(earlierFile)));

        // What the frame proved - nothing when it was never processed, or when this camera's
        // frames prove nothing - is in the memory under this camera's own key, and nothing else is.
        ImageTransform.FrameGeometry geometry = rig.lastGeometry;
        ImageTransform.OrientationHandling proved = geometry != null ? geometry.proved : ImageTransform.OrientationHandling.UNKNOWN;
        Map<String, ImageTransform.OrientationHandling> expected = new HashMap<>();
        if (proved != ImageTransform.OrientationHandling.UNKNOWN) {
            expected.put(ownKey, proved);
        }
        Map<String, ImageTransform.OrientationHandling> learned = CameraXPreviewSession.learnedCameraOrientationHandling();
        Log.i(LOG_TAG, "OWN-06 " + label + ": camera key " + ownKey + ", frame proved " + proved + ", remembered " + learned);
        if (beforeLearning) {
            assertTrue(label + ": the frame was processed", geometry != null);
        } else {
            assertTrue(label + ": the frame was never processed", geometry == null);
        }
        assertEquals(label + ": what is remembered about cameras after the capture", expected, learned);

        if (ending == Ending.DESTROY) {
            rig.session = null;
        } else {
            // The session is as usable as before: the still thread is alive and takes the next picture.
            rig.resume();
            rig.waitUntil("ready again after the resume", SessionRig.READY_TIMEOUT_MS, () -> rig.session.isPreviewReady());
            Report next = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
            assertEquals(label + "\n" + rig.timeline(), "picture", next.type);
            assertTrue(new File(next.detail).delete());
            rig.stop();
        }
        rig.deliveryPosted = null;
        assertTrue(earlierFile.delete());
    }

    /**
     * The same moment - processed, not yet remembered - with another camera bound by the time the
     * still thread goes on: the capture is rejected by a pause, the host resumes, and the camera
     * is switched to the front one while the rejected capture's worker is still busy. What the
     * rear camera's frame showed is filed under the rear camera. Nothing is filed under the camera
     * that is bound now.
     */
    @Test
    public void own06_aCaptureThatOutlivesASwitchOfCamerasTeachesNothingAboutTheCameraBoundNow() throws Exception {
        int[] lenses = rig.lenses();
        assumeTrue("needs a rear and a front camera, found rear=" + lenses[0] + " front=" + lenses[1], lenses[0] > 0 && lenses[1] > 0);
        rig.startAndAwaitReady(SessionRig.config(false, FULL, true, true));
        String rearKey = "rear/" + rig.snapshot().sensorRotationDegrees;
        List<String> filesBefore = rig.pluginFiles();

        CameraXPreviewSession.forgetCameraOrientationHandling();
        rig.lastGeometry = null;
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch goOn = new CountDownLatch(1);
        final CountDownLatch posted = new CountDownLatch(1);
        rig.deliveryPosted = posted;
        rig.atFrameGeometry = () -> {
            reached.countDown();
            try {
                goOn.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        };
        rig.capture(StillCaptureOptions.of(null, null, null));
        assertTrue("the still thread has processed the frame", reached.await(10, TimeUnit.SECONDS));
        rig.atFrameGeometry = null;
        ImageTransform.OrientationHandling proved = rig.lastGeometry.proved;

        // Paused: the capture is rejected and the rear camera is given back.
        rig.onMain(() -> rig.session.onHostPause());
        Report rejection = rig.next(2_000L);
        assertEquals(rig.timeline(), "pictureError", rejection.type);
        assertEquals(CameraXPreviewSession.ERROR_PAUSED_BEFORE_CAPTURE, rejection.detail);

        // Resumed and switched: the front camera is bound and shows frames.
        rig.resume();
        rig.waitUntil("ready again after the resume", SessionRig.READY_TIMEOUT_MS, () -> rig.session.isPreviewReady());
        assertNull(rig.timeline(), rig.flip());
        assertEquals(rig.timeline(), "flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
        Snapshot bound = rig.snapshot();
        assertTrue("the front camera is bound now", bound.front);
        String frontKey = "front/" + bound.sensorRotationDegrees;
        assertEquals(
            "nothing is known about any camera yet",
            new HashMap<String, ImageTransform.OrientationHandling>(),
            CameraXPreviewSession.learnedCameraOrientationHandling()
        );

        // Only now does the worker of the rear camera's capture go on.
        int reportsBefore = rig.reports.size();
        goOn.countDown();
        assertTrue("the still thread finished and handed its outcome over", posted.await(10, TimeUnit.SECONDS));
        rig.instrumentation.waitForIdleSync();
        rig.expectNothing(900L);
        assertEquals("nothing more is reported for the rejected capture\n" + rig.timeline(), reportsBefore, rig.reports.size());
        assertEquals("its picture was not kept", filesBefore, rig.pluginFiles());

        Map<String, ImageTransform.OrientationHandling> expected = new HashMap<>();
        if (proved != ImageTransform.OrientationHandling.UNKNOWN) {
            expected.put(rearKey, proved);
        }
        Map<String, ImageTransform.OrientationHandling> learned = CameraXPreviewSession.learnedCameraOrientationHandling();
        Log.i(
            LOG_TAG,
            "OWN-06 switched to the front camera before learning: the capture's camera " +
                rearKey +
                ", bound now " +
                frontKey +
                ", frame proved " +
                proved +
                ", remembered " +
                learned
        );
        assertFalse("something was filed under the camera that is bound now: " + learned, learned.containsKey(frontKey));
        assertEquals("what is remembered about cameras after the capture", expected, learned);

        rig.deliveryPosted = null;
        rig.stop();
    }

    /**
     * Through the session, with the file id of an aborted capture handed out again: the picture
     * that was removed leaves its name free, the next capture takes that very name, and nothing the
     * aborted capture still had on its way removes the new picture.
     */
    @Test
    public void own07_theNameOfAnAbortedPictureCanBeTakenAgainAndTheNewPictureStays() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            String label = "exifPreserving=" + exifPreserving;
            List<String> filesAtStart = rig.pluginFiles();
            final GateIo io = new GateIo();
            io.holdAfterPictureIsOnDisk = true;
            rig.io = io;
            rig.startAndAwaitReady(SessionRig.config(false, FULL, true, exifPreserving));

            final CountDownLatch posted = new CountDownLatch(1);
            rig.deliveryPosted = posted;
            rig.capture(StillCaptureOptions.of(null, null, null));
            assertTrue(io.reached.await(10, TimeUnit.SECONDS));
            String abortedId = io.idsHandedOut.get(io.idsHandedOut.size() - 1);
            File name = new File(rig.pictures(), StillImageProcessor.RESULT_PREFIX + abortedId + StillImageProcessor.SUFFIX);
            assertTrue(label + ": the picture that will be aborted is on disk", name.isFile());

            // stop() between the posted delivery and its processing, as in own01.
            final CameraXPreviewSession session = rig.session;
            rig.onMain(() -> {
                io.release.countDown();
                try {
                    posted.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
                session.close(false);
            });
            rig.session = null;
            assertFalse(label + ": the aborted picture is gone", name.exists());

            // The next capture is handed the same id. The aborted capture's delivery may still be in the queue.
            GateIo again = new GateIo();
            again.forcedIds.add(abortedId);
            rig.io = again;
            rig.deliveryPosted = null;
            rig.startAndAwaitReady(SessionRig.config(false, FULL, true, exifPreserving));
            Report report = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
            assertEquals(label + "\n" + rig.timeline(), "picture", report.type);
            assertEquals(label + ": the new picture has the reused name", name.getAbsolutePath(), report.detail);
            byte[] delivered = SessionRig.readFile(name);
            Picture picture = SessionRig.read(report.detail, true);
            assertTrue(label + ": it is a whole picture: " + picture, picture.encodedWidth > 0 && picture.bytes.length > 1_000);

            rig.instrumentation.waitForIdleSync();
            SystemClock.sleep(800L);
            rig.instrumentation.waitForIdleSync();
            rig.stop();
            assertTrue(label + ": the new picture is still there after everything has run", name.isFile());
            assertTrue(label + ": and unchanged", Arrays.equals(delivered, SessionRig.readFile(name)));
            assertTrue(name.delete());
            assertEquals(label, filesAtStart, rig.pluginFiles());
            rig.io = null;
        }
    }

    /** What somebody else does to a finished picture that waits for its delivery. */
    private enum Damage {
        NONE,
        REMOVED,
        EMPTIED,
        CUT_SHORT,
        REPLACED_BY_ANOTHER_FILE_OF_THE_SAME_LENGTH
    }

    private static final String ERROR_FILE_CHANGED =
        "failed to take picture: the picture file was removed or changed before it was delivered";

    private static void write(File file, byte[] bytes) throws IOException {
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(bytes);
        } finally {
            out.close();
        }
    }

    /** @return what the file holds afterwards, or null when there is none */
    private static byte[] damage(File picture, Damage how) throws IOException {
        byte[] whole = SessionRig.readFile(picture);
        switch (how) {
            case REMOVED:
                assertTrue(picture.delete());
                return null;
            case EMPTIED:
                write(picture, new byte[0]);
                return new byte[0];
            case CUT_SHORT:
                write(picture, Arrays.copyOf(whole, whole.length / 2));
                return Arrays.copyOf(whole, whole.length / 2);
            case REPLACED_BY_ANOTHER_FILE_OF_THE_SAME_LENGTH:
                // Both files exist at once, so they cannot have the same number.
                byte[] others = new byte[whole.length];
                Arrays.fill(others, (byte) 7);
                File other = new File(picture.getParentFile(), "somebody-elses.bin");
                write(other, others);
                assertTrue(other.renameTo(picture));
                return others;
            default:
                return whole;
        }
    }

    /**
     * Takes a picture and does something to its file at the one moment nobody looks after it: the
     * still thread has finished it and posted the delivery, and the main thread has not got there.
     *
     * @return the file
     */
    private File captureAndMeetTheFileBeforeItsDelivery(GateIo io, final Damage how, final byte[][] left) throws Exception {
        List<String> before = rig.pluginFiles();
        final CountDownLatch posted = new CountDownLatch(1);
        rig.deliveryPosted = posted;
        final boolean[] postedInTime = { false };
        final Exception[] failure = new Exception[1];
        final File[] picture = new File[1];
        rig.capture(StillCaptureOptions.of(null, null, null));
        assertTrue(how + ": the picture is on disk", io.reached.await(10, TimeUnit.SECONDS));
        picture[0] = new File(
            rig.pictures(),
            StillImageProcessor.RESULT_PREFIX + io.idsHandedOut.get(io.idsHandedOut.size() - 1) + StillImageProcessor.SUFFIX
        );
        assertFalse(before.contains(picture[0].getName()));
        rig.onMain(() -> {
            // The main thread is held here; the delivery is posted behind this very block.
            io.release.countDown();
            try {
                postedInTime[0] = posted.await(10, TimeUnit.SECONDS);
                left[0] = damage(picture[0], how);
            } catch (Exception exception) {
                failure[0] = exception;
            }
        });
        rig.deliveryPosted = null;
        assertNull(failure[0]);
        assertTrue(how + ": the delivery was posted before the file was touched", postedInTime[0]);
        return picture[0];
    }

    /**
     * A stored picture is looked at once more when it is delivered: a path is not handed out for a
     * file that is gone, empty, shorter than it was finished, or another one. The call is told
     * once, what has the name now is left alone, and the next picture is taken as if nothing had
     * happened.
     */
    @Test
    public void own08_aStoredPictureThatWasRemovedOrChangedBeforeItsDeliveryIsRejectedOnceAndLeftAsItIs() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            for (Damage how : Damage.values()) {
                if (how == Damage.NONE) {
                    continue;
                }
                String label = how + " exifPreserving=" + exifPreserving;
                GateIo io = new GateIo();
                io.holdAfterPictureIsOnDisk = true;
                rig.io = io;
                rig.startAndAwaitReady(SessionRig.config(false, FULL, true, exifPreserving));
                int reportsBefore = rig.reports.size();

                byte[][] left = new byte[1][];
                File picture = captureAndMeetTheFileBeforeItsDelivery(io, how, left);
                Report rejection = rig.next(5_000L);
                assertEquals(label + "\n" + rig.timeline(), "pictureError", rejection.type);
                assertEquals(label, ERROR_FILE_CHANGED, rejection.detail);
                rig.expectNothing(600L);
                assertEquals(label + ": told once", reportsBefore + 1, rig.reports.size());

                io.holdAfterPictureIsOnDisk = false;
                Report next = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
                assertEquals(label + ": the next picture\n" + rig.timeline(), "picture", next.type);
                assertTrue(label, SessionRig.read(next.detail, true).encodedWidth > 0);
                rig.stop();
                SystemClock.sleep(300L);
                if (left[0] == null) {
                    assertFalse(label + ": it is not made again", picture.exists());
                } else {
                    assertTrue(label + ": what has the name now is left alone", Arrays.equals(left[0], SessionRig.readFile(picture)));
                    assertTrue(picture.delete());
                }
                assertTrue(new File(next.detail).delete());
                rig.io = null;
            }
        }
    }

    /** The same moment with nothing done to the file: the picture is delivered whole, and stays after the session. */
    @Test
    public void own09_aStoredPictureThatIsIntactAtItsDeliveryIsTheCallersFromThenOn() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            String label = "exifPreserving=" + exifPreserving;
            GateIo io = new GateIo();
            io.holdAfterPictureIsOnDisk = true;
            rig.io = io;
            rig.startAndAwaitReady(SessionRig.config(false, FULL, true, exifPreserving));
            byte[][] left = new byte[1][];
            File picture = captureAndMeetTheFileBeforeItsDelivery(io, Damage.NONE, left);
            Report report = rig.next(5_000L);
            assertEquals(label + "\n" + rig.timeline(), "picture", report.type);
            assertEquals(label, picture.getAbsolutePath(), report.detail);
            rig.expectNothing(400L);
            rig.stop();
            SystemClock.sleep(300L);
            assertTrue(label + ": unchanged after the stop", Arrays.equals(left[0], SessionRig.readFile(picture)));
            assertTrue(picture.delete());
            rig.io = null;
        }
    }

    /** A base64 result has no file: what happens to the directory while it waits for its delivery is nothing to it. */
    @Test
    public void own10_aBase64ResultDoesNotDependOnAnyFileAtItsDelivery() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            String label = "exifPreserving=" + exifPreserving;
            List<String> filesBefore = rig.pluginFiles();
            rig.startAndAwaitReady(SessionRig.config(false, FULL, false, exifPreserving));
            final CountDownLatch posted = new CountDownLatch(1);
            rig.deliveryPosted = posted;
            final CountDownLatch reached = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            rig.atSourceJpeg = () -> {
                rig.atSourceJpeg = null;
                reached.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            };
            final boolean[] postedInTime = { false };
            final List<String> files = new ArrayList<>();
            rig.capture(StillCaptureOptions.of(null, null, null));
            assertTrue(label, reached.await(10, TimeUnit.SECONDS));
            rig.onMain(() -> {
                release.countDown();
                try {
                    postedInTime[0] = posted.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
                files.addAll(rig.pluginFiles());
            });
            rig.deliveryPosted = null;
            assertTrue(label, postedInTime[0]);
            assertEquals(label + ": no file waits with it", filesBefore, files);
            Report report = rig.next(5_000L);
            assertEquals(label + "\n" + rig.timeline(), "picture", report.type);
            assertTrue(label, SessionRig.read(report.detail, false).encodedWidth > 0);
            rig.stop();
        }
    }

    @Test
    public void metaI02_aFailureToWriteThePictureRejectsAndLeavesNoPartialFile() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            List<String> filesBefore = rig.pluginFiles();
            GateIo io = new GateIo();
            io.failWrite = new IOException("No space left on device");
            rig.io = io;
            rig.startAndAwaitReady(SessionRig.config(false, FULL, true, exifPreserving));

            Report report = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
            assertEquals("pictureError", report.type);
            assertEquals("failed to take picture: IOException: No space left on device", report.detail);
            assertEquals("exifPreserving=" + exifPreserving, filesBefore, rig.pluginFiles());

            // The session is still usable.
            io.failWrite = null;
            assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
            rig.stop();
        }
    }

    @Test
    public void metaI03_aFailureToWriteTheMetadataRejectsAndReturnsNoPicture() throws Exception {
        for (boolean storeToFile : new boolean[] { false, true }) {
            List<String> filesBefore = rig.pluginFiles();
            GateIo io = new GateIo();
            io.failMetadata = new IOException("saveAttributes failed");
            rig.io = io;
            rig.startAndAwaitReady(SessionRig.config(false, FULL, storeToFile, true));

            Report report = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
            assertEquals("pictureError", report.type);
            assertEquals("failed to take picture: could not write image metadata", report.detail);
            assertEquals("storeToFile=" + storeToFile, filesBefore, rig.pluginFiles());
            rig.expectNothing(500L);
            rig.stop();
        }
    }

    @Test
    public void metaI04_readBackAndBase64FailuresRejectAndTheTemporaryFileIsRemoved() throws Exception {
        List<String> filesBefore = rig.pluginFiles();

        GateIo unreadable = new GateIo();
        unreadable.failRead = new IOException("read failed");
        rig.io = unreadable;
        rig.startAndAwaitReady(SessionRig.config(false, FULL, false, true));
        Report readFailure = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals("pictureError", readFailure.type);
        assertEquals("failed to take picture: IOException: read failed", readFailure.detail);
        assertEquals(filesBefore, rig.pluginFiles());
        rig.stop();

        GateIo tooLarge = new GateIo();
        tooLarge.failBase64WithOutOfMemory = true;
        rig.io = tooLarge;
        rig.startAndAwaitReady(SessionRig.config(false, FULL, false, true));
        Report memory = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals("pictureError", memory.type);
        assertEquals("Picture too large (memory)", memory.detail);
        assertEquals(filesBefore, rig.pluginFiles());
        rig.stop();
    }

    @Test
    public void metaI04_control_temporaryFilesLeftByAKilledProcessAreRemovedAtStartAndResultsAreKept() throws Exception {
        File cache = rig.pictures();
        File abandoned = new File(cache, "cpcp_tmp_00112233445566ff.jpg");
        File result = new File(cache, "cpcp_capture_00aa11bb.jpg");
        File unrelated = new File(cache, "session_test_unrelated.jpg");
        for (File file : new File[] { abandoned, result, unrelated }) {
            FileOutputStream out = new FileOutputStream(file);
            out.write(1);
            out.close();
        }

        rig.startAndAwaitReady(SessionRig.defaults());
        long deadline = SystemClock.uptimeMillis() + 3_000L;
        while (abandoned.exists() && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50L);
        }

        boolean abandonedLeft = abandoned.exists();
        boolean resultKept = result.exists();
        boolean unrelatedKept = unrelated.exists();
        // The test's own files; the plugin never removes these two.
        result.delete();
        unrelated.delete();

        assertFalse("the abandoned temporary file is gone", abandonedLeft);
        assertTrue("a result file is not touched", resultKept);
        assertTrue("nor is anything else", unrelatedKept);
    }

    // ------------------------------------------------------------------ helpers

    private String picture(StillCaptureOptions options) {
        Report report = rig.captureAndAwait(options);
        assertEquals(rig.timeline(), "picture", report.type);
        return report.detail;
    }

    private void awaitFiles(String label, List<String> expected) {
        long deadline = SystemClock.uptimeMillis() + 5_000L;
        List<String> now = rig.pluginFiles();
        while (!now.equals(expected) && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50L);
            now = rig.pluginFiles();
        }
        assertEquals(label + ": files left behind " + Arrays.toString(now.toArray()), expected, now);
    }
}
