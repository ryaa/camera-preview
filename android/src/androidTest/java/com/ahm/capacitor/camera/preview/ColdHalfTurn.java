package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assume.assumeTrue;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import androidx.exifinterface.media.ExifInterface;
import com.ahm.capacitor.camera.preview.CameraXPreviewSession.Snapshot;
import com.ahm.capacitor.camera.preview.SessionRig.Picture;
import com.ahm.capacitor.camera.preview.SessionRig.Report;
import java.io.ByteArrayInputStream;

/**
 * What the two cold half-turn tests share: take the first pictures of the process with the display
 * in the orientation that needs a half turn, then find out - from pictures that need no turn at all
 * and therefore cannot be wrong in this respect - which way up the scene really is.
 */
final class ColdHalfTurn {

    static final String LOG_TAG = "CameraXSessionTest";

    private static final PreviewGeometry.Request FULL = new PreviewGeometry.Request(0, 0, 0, 0, 0);
    private static final int COLUMNS = 12;
    private static final int ROWS = 9;
    /** Two pictures of the same view differ by less than this on average, in levels of 0 to 255. */
    private static final double SAME = 8.0;
    /** The scene and its half-turned self have to differ by at least this, or the test could not tell them apart. */
    private static final double DISTINCT = 2.0 * SAME;
    /**
     * Three pictures of a scene that does not move, taken over more than a second, differ by less
     * than this. (A picture file as the camera gives 0.0 to 0.2; the emulator's moving scene gave
     * 1.8 to 6.9 between two captures.)
     */
    private static final double STILL = 1.0;

    static final class Observation {

        int sdk;
        String hardware;
        boolean front;
        int sensorDegrees;
        /** The first capture of the process: EXIF-preserving. */
        ImageTransform.FrameGeometry preservingGeometry;
        int preservingTag;
        String preservingSize;
        boolean preservingUpright;
        boolean preservingUpsideDown;
        double preservingDifferenceUpright;
        double preservingDifferenceUpsideDown;
        /** The second, still before any other rotation was seen: normalised. */
        ImageTransform.FrameGeometry normalisedGeometry;
        boolean normalisedUpright;
        boolean normalisedUpsideDown;
        double normalisedDifferenceUpright;
        double normalisedDifferenceUpsideDown;
        /** The camera's own bytes for the first capture. */
        String sourceSize;
        boolean sourceStatesOrientation;
        int sourceOrientationTag;
        boolean sourceInSensorOrder;
        boolean sourceTurned;
        double sceneAsymmetry;
        double sceneStability;

        String describe() {
            return (
                "sdk=" +
                sdk +
                " hardware=" +
                hardware +
                " lens=" +
                (front ? "front" : "rear") +
                " sensor=" +
                sensorDegrees +
                " | first capture (EXIF-preserving): " +
                preservingSize +
                " tag=" +
                preservingTag +
                " geometry=" +
                preservingGeometry.source +
                "/" +
                preservingGeometry.basis +
                " rotation=" +
                preservingGeometry.rotationDegrees +
                " upright=" +
                preservingUpright +
                " upsideDown=" +
                preservingUpsideDown +
                " difference[upright=" +
                round(preservingDifferenceUpright) +
                " upsideDown=" +
                round(preservingDifferenceUpsideDown) +
                "] | second capture (normalised): geometry=" +
                normalisedGeometry.source +
                "/" +
                normalisedGeometry.basis +
                " upright=" +
                normalisedUpright +
                " upsideDown=" +
                normalisedUpsideDown +
                " difference[upright=" +
                round(normalisedDifferenceUpright) +
                " upsideDown=" +
                round(normalisedDifferenceUpsideDown) +
                "] | camera's JPEG: " +
                sourceSize +
                " statesOrientation=" +
                sourceStatesOrientation +
                " tag=" +
                sourceOrientationTag +
                " inSensorOrder=" +
                sourceInSensorOrder +
                " turned=" +
                sourceTurned +
                " | scene: asymmetry=" +
                round(sceneAsymmetry) +
                " stability=" +
                round(sceneStability)
            );
        }

        private static String round(double value) {
            return String.valueOf(Math.round(value * 10.0) / 10.0);
        }
    }

    private ColdHalfTurn() {}

    static Observation observe(SessionRig rig) throws Exception {
        return observe(rig, false);
    }

    /**
     * @param front which camera to use. The front camera's preview and normalised pictures are
     *        mirror images, its EXIF-preserving pictures are not; each mode is therefore compared
     *        with a reference taken in the same mode.
     */
    static Observation observe(SessionRig rig, boolean front) throws Exception {
        assumeTrue(
            "this must be the first capture of the process; run this class alone",
            SessionRig.CAPTURES_IN_PROCESS.get() == 0 && CameraXPreviewSession.learnedCameraOrientationHandling().isEmpty()
        );
        assumeTrue("this device has no " + (front ? "front" : "rear") + " camera", rig.lenses()[front ? 1 : 0] > 0);
        Observation observation = new Observation();
        observation.sdk = Build.VERSION.SDK_INT;
        observation.hardware = Build.HARDWARE;
        observation.front = front;
        observation.sensorDegrees = sensorDegrees(rig, front);
        int halfTurn = displayRotationFor(observation.sensorDegrees, 180, front);
        int noTurn = displayRotationFor(observation.sensorDegrees, 0, front);

        // 1. The very first capture: the display in the orientation that needs a half turn, EXIF-preserving.
        rig.rotationOverride = halfTurn;
        rig.startAndAwaitReady(SessionRig.config(front, FULL, false, true));
        Snapshot snapshot = rig.snapshot();
        assertEquals("the still stream needs a half turn", 180, snapshot.captureRotationDegrees);
        Report first = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals(rig.timeline(), "picture", first.type);
        Picture preserving = SessionRig.read(first.detail, false);
        byte[] source = rig.lastSourceJpeg;
        assertNotNull(source);
        observation.preservingGeometry = rig.lastGeometry;
        assertNotNull("the first capture's geometry was reported", observation.preservingGeometry);
        observation.preservingTag = preserving.exifOrientation;
        observation.preservingSize = preserving.encodedWidth + "x" + preserving.encodedHeight;
        rig.stop();

        // 2. The second: the same orientation, normalised. Still nothing but half turns were seen.
        rig.startAndAwaitReady(SessionRig.config(front, FULL, false, false));
        assertEquals(180, rig.snapshot().captureRotationDegrees);
        Report second = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals(rig.timeline(), "picture", second.type);
        Picture normalised = SessionRig.read(second.detail, false);
        observation.normalisedGeometry = rig.lastGeometry;
        assertNotNull(observation.normalisedGeometry);
        rig.stop();

        // 3. The reference: a display rotation for which the frame needs no turn. Whatever the
        //    camera does with a requested orientation, there is nothing to do here, so this picture
        //    shows the scene as the sensor has it - which is upright for that display rotation.
        //    One reference in each mode: for the front camera the two differ by a mirroring.
        rig.rotationOverride = noTurn;
        rig.startAndAwaitReady(SessionRig.config(front, FULL, false, false));
        assertEquals("the reference needs no turn", 0, rig.snapshot().captureRotationDegrees);
        Report third = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals(rig.timeline(), "picture", third.type);
        Picture reference = SessionRig.read(third.detail, false);
        byte[] referenceSource = rig.lastSourceJpeg;
        SystemClock.sleep(700L);
        Report fourth = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals(rig.timeline(), "picture", fourth.type);
        Picture referenceAgain = SessionRig.read(fourth.detail, false);
        SystemClock.sleep(700L);
        Report fifth = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals(rig.timeline(), "picture", fifth.type);
        Picture referenceThird = SessionRig.read(fifth.detail, false);
        rig.stop();
        rig.startAndAwaitReady(SessionRig.config(front, FULL, false, true));
        assertEquals(0, rig.snapshot().captureRotationDegrees);
        Report sixth = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals(rig.timeline(), "picture", sixth.type);
        Picture preservingReference = SessionRig.read(sixth.detail, false);
        rig.stop();

        // What the camera itself delivered for the first capture. This is recorded whatever the
        // scene is: it needs no stationary picture.
        ExifInterface exif = new ExifInterface(new ByteArrayInputStream(source));
        // The EXIF library reports 0 ("undefined") for a JPEG that carries no orientation tag.
        observation.sourceOrientationTag = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED);
        observation.sourceStatesOrientation = observation.sourceOrientationTag != ExifInterface.ORIENTATION_UNDEFINED;
        Bitmap sourceBitmap = BitmapFactory.decodeByteArray(source, 0, source.length);
        Bitmap referenceBitmap = BitmapFactory.decodeByteArray(referenceSource, 0, referenceSource.length);
        assertNotNull(sourceBitmap);
        assertNotNull(referenceBitmap);
        observation.sourceSize = sourceBitmap.getWidth() + "x" + sourceBitmap.getHeight();
        Log.i(
            LOG_TAG,
            "COLD-HALF-TURN camera: sdk=" +
                observation.sdk +
                " hardware=" +
                observation.hardware +
                " lens=" +
                (front ? "front" : "rear") +
                " sensor=" +
                observation.sensorDegrees +
                " JPEG " +
                observation.sourceSize +
                " statesOrientation=" +
                observation.sourceStatesOrientation +
                " tag=" +
                observation.sourceOrientationTag +
                " | first capture read as " +
                observation.preservingGeometry.source +
                "/" +
                observation.preservingGeometry.basis +
                " rotation=" +
                observation.preservingGeometry.rotationDegrees +
                " output tag=" +
                observation.preservingTag +
                " | second capture read as " +
                observation.normalisedGeometry.source +
                "/" +
                observation.normalisedGeometry.basis
        );

        int[] upright = SessionRig.signature(SessionRig.turned(SessionRig.displayed(reference), 180), COLUMNS, ROWS);
        int[] upsideDown = SessionRig.signature(SessionRig.displayed(reference), COLUMNS, ROWS);
        int[] again = SessionRig.signature(SessionRig.displayed(referenceAgain), COLUMNS, ROWS);
        int[] againLater = SessionRig.signature(SessionRig.displayed(referenceThird), COLUMNS, ROWS);
        int[] preservingUpright = SessionRig.signature(SessionRig.turned(SessionRig.displayed(preservingReference), 180), COLUMNS, ROWS);
        int[] preservingUpsideDown = SessionRig.signature(SessionRig.displayed(preservingReference), COLUMNS, ROWS);
        // The largest difference between any two of the three reference pictures.
        observation.sceneStability = Math.max(
            SessionRig.difference(upsideDown, again),
            Math.max(SessionRig.difference(upsideDown, againLater), SessionRig.difference(again, againLater))
        );
        observation.sceneAsymmetry = Math.min(
            SessionRig.difference(upright, upsideDown),
            SessionRig.difference(preservingUpright, preservingUpsideDown)
        );
        Log.i(LOG_TAG, "COLD-HALF-TURN scene: stability=" + observation.sceneStability + " asymmetry=" + observation.sceneAsymmetry);
        assumeTrue(
            "the camera's picture moves (three captures differ by up to " + observation.sceneStability + "); use a stationary scene",
            observation.sceneStability < STILL
        );
        assumeTrue(
            "the camera's picture looks the same upside down (difference " + observation.sceneAsymmetry + "); use an asymmetric scene",
            observation.sceneAsymmetry > DISTINCT
        );

        // The view of a display turned by half a turn is the reference's view turned by half a turn.
        int[] preservingSeen = SessionRig.signature(SessionRig.displayed(preserving), COLUMNS, ROWS);
        observation.preservingDifferenceUpright = SessionRig.difference(preservingSeen, preservingUpright);
        observation.preservingDifferenceUpsideDown = SessionRig.difference(preservingSeen, preservingUpsideDown);
        observation.preservingUpright = observation.preservingDifferenceUpright < SAME;
        observation.preservingUpsideDown = observation.preservingDifferenceUpsideDown < SAME;
        int[] normalisedSeen = SessionRig.signature(SessionRig.displayed(normalised), COLUMNS, ROWS);
        observation.normalisedDifferenceUpright = SessionRig.difference(normalisedSeen, upright);
        observation.normalisedDifferenceUpsideDown = SessionRig.difference(normalisedSeen, upsideDown);
        observation.normalisedUpright = observation.normalisedDifferenceUpright < SAME;
        observation.normalisedUpsideDown = observation.normalisedDifferenceUpsideDown < SAME;

        // The camera's own pixels for the first capture, against its untouched frame.
        int[] delivered = SessionRig.signature(sourceBitmap, COLUMNS, ROWS);
        observation.sourceInSensorOrder = SessionRig.difference(delivered, SessionRig.signature(referenceBitmap, COLUMNS, ROWS)) < SAME;
        observation.sourceTurned =
            SessionRig.difference(delivered, SessionRig.signature(SessionRig.turned(referenceBitmap, 180), COLUMNS, ROWS)) < SAME;

        Log.i(LOG_TAG, "COLD-HALF-TURN " + observation.describe());
        return observation;
    }

    private static int sensorDegrees(SessionRig rig, boolean front) throws Exception {
        CameraManager manager = (CameraManager) rig.activity.getSystemService(android.content.Context.CAMERA_SERVICE);
        int wanted = front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            Integer orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            if (facing != null && facing == wanted && orientation != null) {
                return orientation;
            }
        }
        throw new AssertionError("no " + (front ? "front" : "rear") + " camera");
    }

    /** @return the {@code Surface.ROTATION_*} for which a frame of that camera needs {@code frameDegrees} of turning */
    private static int displayRotationFor(int sensorDegrees, int frameDegrees, boolean front) {
        int[] rotations = { Surface.ROTATION_0, Surface.ROTATION_90, Surface.ROTATION_180, Surface.ROTATION_270 };
        for (int rotation : rotations) {
            int display = PreviewGeometry.surfaceRotationToDegrees(rotation);
            if (PreviewGeometry.relativeRotationDegrees(sensorDegrees, display, front) == frameDegrees) {
                return rotation;
            }
        }
        throw new AssertionError("no display rotation gives a frame rotation of " + frameDegrees);
    }
}
