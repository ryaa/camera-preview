package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.ahm.capacitor.camera.preview.ImageTransform.Region;
import org.junit.Test;

/**
 * Axis handling between a camera buffer and a view, for every display rotation and both lens
 * directions.
 *
 * <p>This is the regression for the intent of the consumer patch on the old Camera1
 * {@code getOptimalPreviewSize}: there, with the display turned by 90 or 270 degrees, the buffer's
 * height was compared with the view's height although the two lie on different axes. Everything the
 * new backend derives from a buffer and a view goes through the functions tested here, which
 * exchange the axes exactly once and only for a quarter turn.
 *
 * <p>Three different rotations appear and are kept apart: the sensor orientation (fixed), the
 * display rotation (a {@code Surface.ROTATION_*} constant, not degrees) and the rotation degrees of
 * a frame (derived from the other two).
 */
public class PreviewSizeAxisTest {

    private static final int SENSOR_REAR = 90;
    private static final int SENSOR_FRONT = 270;

    @Test
    public void surfaceRotationConstantsAreNotDegrees() {
        assertEquals(0, PreviewGeometry.surfaceRotationToDegrees(0));
        assertEquals(90, PreviewGeometry.surfaceRotationToDegrees(1));
        assertEquals(180, PreviewGeometry.surfaceRotationToDegrees(2));
        assertEquals(270, PreviewGeometry.surfaceRotationToDegrees(3));
    }

    @Test(expected = IllegalArgumentException.class)
    public void degreesPassedWhereAConstantIsExpectedAreRefused() {
        PreviewGeometry.surfaceRotationToDegrees(90);
    }

    @Test
    public void theFrameRotationOfAPhoneWhoseSensorIsTurnedRelativeToItsDisplay() {
        // Rear sensor at 90 degrees: display rotation 0 / 90 / 180 / 270 -> frame rotation.
        assertEquals(90, PreviewGeometry.relativeRotationDegrees(SENSOR_REAR, 0, false));
        assertEquals(0, PreviewGeometry.relativeRotationDegrees(SENSOR_REAR, 90, false));
        assertEquals(270, PreviewGeometry.relativeRotationDegrees(SENSOR_REAR, 180, false));
        assertEquals(180, PreviewGeometry.relativeRotationDegrees(SENSOR_REAR, 270, false));
        // Front sensor at 270 degrees.
        assertEquals(270, PreviewGeometry.relativeRotationDegrees(SENSOR_FRONT, 0, true));
        assertEquals(0, PreviewGeometry.relativeRotationDegrees(SENSOR_FRONT, 90, true));
        assertEquals(90, PreviewGeometry.relativeRotationDegrees(SENSOR_FRONT, 180, true));
        assertEquals(180, PreviewGeometry.relativeRotationDegrees(SENSOR_FRONT, 270, true));
    }

    @Test
    public void aTabletWhoseSensorIsNotTurnedNeedsNoExchangeInItsNaturalOrientation() {
        assertEquals(0, PreviewGeometry.relativeRotationDegrees(0, 0, false));
        assertEquals(270, PreviewGeometry.relativeRotationDegrees(0, 90, false));
        assertEquals(90, PreviewGeometry.relativeRotationDegrees(0, 90, true));
    }

    @Test
    public void aBufferIsComparedWithAViewOnlyAfterItsAxesAreExpressedInDisplayAxes() {
        // 1280x720 buffer of a phone held upright: on the display it is 720 wide and 1280 tall.
        int[] upright = PreviewGeometry.bufferSizeInDisplayAxes(1280, 720, 90);
        assertEquals(720, upright[0]);
        assertEquals(1280, upright[1]);
        // Held in landscape the buffer needs no turn.
        int[] landscape = PreviewGeometry.bufferSizeInDisplayAxes(1280, 720, 0);
        assertEquals(1280, landscape[0]);
        assertEquals(720, landscape[1]);
        // Upside down is still not a quarter turn.
        assertEquals(1280, PreviewGeometry.bufferSizeInDisplayAxes(1280, 720, 180)[0]);
        assertEquals(720, PreviewGeometry.bufferSizeInDisplayAxes(1280, 720, 270)[0]);
    }

    /**
     * The mistake of the old selection, shown on numbers: for a 1080x1920 view on a display at 90
     * degrees it looked for a buffer whose height is near 1920, while a buffer's height lies along
     * the view's width (1080). Expressed in consistent axes the target is 1080.
     */
    @Test
    public void theTargetForABuffersHeightIsTheViewsExtentAlongThatAxis() {
        int viewWidth = 1080;
        int viewHeight = 1920;
        for (int rotation : new int[] { 90, 270 }) {
            int[] viewInBufferAxes = PreviewGeometry.bufferSizeInDisplayAxes(viewWidth, viewHeight, rotation);
            assertEquals("the buffer's height runs along the view's width", viewWidth, viewInBufferAxes[1]);
            assertNotEquals(viewHeight, viewInBufferAxes[1]);
        }
        for (int rotation : new int[] { 0, 180 }) {
            assertEquals(viewHeight, PreviewGeometry.bufferSizeInDisplayAxes(viewWidth, viewHeight, rotation)[1]);
        }
    }

    @Test
    public void theVisibleRegionIsRightForEveryDisplayRotationLensAndNonSquareView() {
        int[][] views = { { 1080, 2053 }, { 2053, 1080 }, { 825, 550 }, { 440, 770 } };
        int[][] buffers = { { 1920, 1080 }, { 1600, 1200 }, { 1280, 720 } };
        for (boolean front : new boolean[] { false, true }) {
            int sensor = front ? SENSOR_FRONT : SENSOR_REAR;
            for (int surfaceRotation = 0; surfaceRotation <= 3; surfaceRotation++) {
                int display = PreviewGeometry.surfaceRotationToDegrees(surfaceRotation);
                int rotation = PreviewGeometry.relativeRotationDegrees(sensor, display, front);
                for (int[] buffer : buffers) {
                    for (int[] view : views) {
                        Region crop = ImageTransform.fillCenterCrop(buffer[0], buffer[1], rotation, view[0], view[1]);
                        int[] displayed = PreviewGeometry.bufferSizeInDisplayAxes(crop.width(), crop.height(), rotation);
                        String label =
                            (front ? "front" : "rear") +
                            " display " +
                            display +
                            " frame " +
                            rotation +
                            " buffer " +
                            buffer[0] +
                            "x" +
                            buffer[1] +
                            " view " +
                            view[0] +
                            "x" +
                            view[1];

                        assertEquals(label, (double) view[0] / view[1], (double) displayed[0] / displayed[1], (0.01 * view[0]) / view[1]);
                        // If the axes had been exchanged twice, or not at all, the crop would have
                        // the reciprocal aspect; for a non-square view the two are far apart.
                        assertNotEquals(label, (double) view[1] / view[0], (double) displayed[0] / displayed[1], 0.05);
                    }
                }
            }
        }
    }

    @Test
    public void logicalSizesAreNotBufferSizes() {
        // A 300 x 200 dp rectangle at 440 dpi is 825 x 550 physical pixels. Neither number is a
        // camera buffer size; only its shape reaches the camera, as the view port's aspect.
        int width = PreviewGeometry.dpToPx(300, 2.75f);
        int height = PreviewGeometry.dpToPx(200, 2.75f);
        Region crop = ImageTransform.fillCenterCrop(1600, 1200, 90, width, height);

        assertEquals("the stream family is chosen from the shape", false, PreviewGeometry.isWideFamily(width, height));
        assertTrue("the crop is cut from the buffer, in buffer pixels", crop.width() <= 1600 && crop.height() <= 1200);
        assertEquals(1.5, (double) crop.height() / crop.width(), 0.02);
    }
}
