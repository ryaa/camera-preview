package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.ahm.capacitor.camera.preview.ImageTransform.Plan;
import com.ahm.capacitor.camera.preview.ImageTransform.Region;
import org.junit.Test;

/**
 * The arithmetic from a captured frame to the returned picture: which region is visible, which way
 * up the output is, whether it is mirrored, and what the orientation tag says (GEO-ARITH; the pure
 * half of META-E01 and of correction C3).
 */
public class ImageTransformTest {

    private static final Region WHOLE_1920x1080 = new Region(0, 0, 1920, 1080);

    // ------------------------------------------------------------------ GEO-ARITH (arithmetic, not framing)

    @Test
    public void theWorkedExampleOfTheDesignIsReproduced() {
        // A 4624x3468 frame turned by 90 degrees, shown in a 1080x2053 rectangle.
        Region crop = ImageTransform.fillCenterCrop(4624, 3468, 90, 1080, 2053);
        assertEquals(new Region(0, 518, 4624, 2950), crop);

        Plan normalised = ImageTransform.plan(crop, 90, false, false, 4624, 3468);
        assertEquals("2432x4624", normalised.outputWidth + "x" + normalised.outputHeight);
        Plan preserving = ImageTransform.plan(crop, 90, false, true, 4624, 3468);
        assertEquals("4624x2432", preserving.outputWidth + "x" + preserving.outputHeight);
        assertEquals(6, preserving.exifOrientation);
    }

    @Test
    public void theSameRectangleOnTheDefaultStreamGivesTheDefaultOutput() {
        Region crop = ImageTransform.fillCenterCrop(1920, 1080, 90, 1080, 2053);
        assertEquals(new Region(0, 35, 1920, 1045), crop);

        Plan normalised = ImageTransform.plan(crop, 90, false, false, 0, 0);
        assertEquals("1010x1920", normalised.outputWidth + "x" + normalised.outputHeight);
        assertEquals(1_939_200L, normalised.size.pixels());

        Plan preserving = ImageTransform.plan(crop, 90, false, true, 0, 0);
        assertEquals("pixels stay in sensor orientation", "1920x1010", preserving.outputWidth + "x" + preserving.outputHeight);
        assertEquals("and the viewer turns them upright", "1010x1920", preserving.displayedWidth + "x" + preserving.displayedHeight);
    }

    @Test
    public void aSquareRectangleOnAFourToThreeStreamKeepsTheShortSide() {
        assertEquals(new Region(200, 0, 1400, 1200), ImageTransform.fillCenterCrop(1600, 1200, 90, 800, 800));
        assertEquals(new Region(200, 0, 1400, 1200), ImageTransform.fillCenterCrop(1600, 1200, 0, 800, 800));
    }

    // ------------------------------------------------------------------ axes are exchanged once, and only for 90 / 270

    @Test
    public void theViewsAxesAreMappedToBufferAxesByTheRotation() {
        // A tall view on a sensor mounted at 90 or 270 degrees is wide in buffer coordinates: the
        // full buffer width is kept and the buffer's height is cut.
        for (int rotation : new int[] { 90, 270 }) {
            Region crop = ImageTransform.fillCenterCrop(1920, 1080, rotation, 1080, 2053);
            assertEquals("rotation " + rotation, 1920, crop.width());
            assertEquals("rotation " + rotation, 1010, crop.height());
        }
        // With the buffer already upright (0 or 180) the same tall view cuts the buffer's width.
        for (int rotation : new int[] { 0, 180 }) {
            Region crop = ImageTransform.fillCenterCrop(1920, 1080, rotation, 1080, 2053);
            assertEquals("rotation " + rotation, 1080, crop.height());
            assertEquals("rotation " + rotation, 568, crop.width());
        }
    }

    @Test
    public void theVisibleRegionHasTheViewsAspectForEveryRotationAndShape() {
        int[][] views = { { 1080, 2053 }, { 825, 550 }, { 440, 770 }, { 600, 600 }, { 1920, 1080 }, { 300, 200 } };
        int[][] buffers = { { 1920, 1080 }, { 1600, 1200 }, { 1280, 720 }, { 640, 480 }, { 4624, 3468 } };
        for (int[] buffer : buffers) {
            for (int[] view : views) {
                for (int rotation : new int[] { 0, 90, 180, 270 }) {
                    Region crop = ImageTransform.fillCenterCrop(buffer[0], buffer[1], rotation, view[0], view[1]);
                    int[] displayed = PreviewGeometry.bufferSizeInDisplayAxes(crop.width(), crop.height(), rotation);
                    double cropAspect = (double) displayed[0] / displayed[1];
                    double viewAspect = (double) view[0] / view[1];
                    String label = buffer[0] + "x" + buffer[1] + " r" + rotation + " view " + view[0] + "x" + view[1] + " -> " + crop;

                    assertEquals(label, viewAspect, cropAspect, viewAspect * 0.01);
                    assertTrue(
                        "inside the buffer: " + label,
                        crop.left >= 0 && crop.top >= 0 && crop.right <= buffer[0] && crop.bottom <= buffer[1]
                    );
                    assertTrue("one axis is kept whole: " + label, crop.width() == buffer[0] || crop.height() == buffer[1]);
                    assertTrue(
                        "centred: " + label,
                        Math.abs(crop.left - (buffer[0] - crop.right)) <= 1 && Math.abs(crop.top - (buffer[1] - crop.bottom)) <= 1
                    );
                }
            }
        }
    }

    // ------------------------------------------------------------------ orientation and mirroring

    @Test
    public void theOrientationTagFollowsTheRotation() {
        assertEquals(1, ImageTransform.exifOrientationFor(0));
        assertEquals(6, ImageTransform.exifOrientationFor(90));
        assertEquals(3, ImageTransform.exifOrientationFor(180));
        assertEquals(8, ImageTransform.exifOrientationFor(270));
        assertEquals(8, ImageTransform.exifOrientationFor(-90));
        assertEquals(6, ImageTransform.exifOrientationFor(450));
    }

    @Test
    public void normalisedOutputTurnsThePixelsAndCarriesNoTag() {
        for (int rotation : new int[] { 0, 90, 180, 270 }) {
            Plan plan = ImageTransform.plan(WHOLE_1920x1080, rotation, false, false, 0, 0);

            assertEquals(rotation, plan.pixelRotationDegrees);
            assertEquals("no EXIF at all", 0, plan.exifOrientation);
            assertFalse("a rear picture is never mirrored", plan.mirror);
            String expected = ImageTransform.swapsAxes(rotation) ? "1080x1920" : "1920x1080";
            assertEquals("rotation " + rotation, expected, plan.outputWidth + "x" + plan.outputHeight);
            assertEquals(expected, plan.displayedWidth + "x" + plan.displayedHeight);
        }
    }

    @Test
    public void exifPreservingOutputLeavesThePixelsAloneAndTagsTheRotation() {
        int[] codes = { 1, 6, 3, 8 };
        int[] rotations = { 0, 90, 180, 270 };
        for (int index = 0; index < rotations.length; index++) {
            Plan plan = ImageTransform.plan(WHOLE_1920x1080, rotations[index], false, true, 0, 0);

            assertEquals(0, plan.pixelRotationDegrees);
            assertEquals(codes[index], plan.exifOrientation);
            assertEquals("1920x1080", plan.outputWidth + "x" + plan.outputHeight);
            String displayed = ImageTransform.swapsAxes(rotations[index]) ? "1080x1920" : "1920x1080";
            assertEquals(displayed, plan.displayedWidth + "x" + plan.displayedHeight);
            assertTrue("nothing to do to the decoded pixels", plan.isIdentity());
        }
    }

    @Test
    public void aFrontPictureIsMirroredOnlyWhenNormalised() {
        assertTrue(ImageTransform.plan(WHOLE_1920x1080, 270, true, false, 0, 0).mirror);
        assertFalse("EXIF-preserving front output is not mirrored", ImageTransform.plan(WHOLE_1920x1080, 270, true, true, 0, 0).mirror);
        assertFalse(ImageTransform.plan(WHOLE_1920x1080, 90, false, false, 0, 0).mirror);
    }

    @Test
    public void theFrontCameraGetsTheOrientationOfItsOwnRotationNotTheRearCameras() {
        // A front sensor mounted at 270 degrees on a portrait display reports 270; the tag must say
        // so. The Camera1 backend computed this from an unfilled CameraInfo and wrote 1.
        int frontRotation = PreviewGeometry.relativeRotationDegrees(270, 0, true);
        assertEquals(270, frontRotation);
        assertEquals(8, ImageTransform.plan(WHOLE_1920x1080, frontRotation, true, true, 0, 0).exifOrientation);

        int rearRotation = PreviewGeometry.relativeRotationDegrees(90, 0, false);
        assertEquals(6, ImageTransform.plan(WHOLE_1920x1080, rearRotation, false, true, 0, 0).exifOrientation);
    }

    // ------------------------------------------------------------------ size arguments through the transform

    @Test
    public void aRequestIsAppliedToTheDisplayedCropAndTurnedBackForExifPreservingOutput() {
        Region crop = new Region(0, 0, 1920, 1080);

        Plan normalised = ImageTransform.plan(crop, 90, false, false, 640, 480);
        assertEquals("360x640", normalised.outputWidth + "x" + normalised.outputHeight);
        assertEquals(2, normalised.sampleSize);
        assertEquals("960x540", normalised.decodedWidth + "x" + normalised.decodedHeight);

        Plan preserving = ImageTransform.plan(crop, 90, false, true, 640, 480);
        assertEquals("640x360", preserving.outputWidth + "x" + preserving.outputHeight);
        assertEquals("360x640", preserving.displayedWidth + "x" + preserving.displayedHeight);
        assertEquals(640f / 960f, preserving.scaleX(), 1e-6f);
        assertEquals(360f / 540f, preserving.scaleY(), 1e-6f);
        assertFalse(preserving.isIdentity());
    }

    @Test
    public void theScaleOfARotatedOutputIsExpressedBeforeTheRotation() {
        Plan plan = ImageTransform.plan(new Region(0, 0, 1920, 1080), 90, false, false, 640, 480);

        // Output 360x640 after a quarter turn means the unrotated bitmap is 640x360.
        assertEquals(640f / 960f, plan.scaleX(), 1e-6f);
        assertEquals(360f / 540f, plan.scaleY(), 1e-6f);
    }

    @Test
    public void anOddCropDecodesToItsRoundedUpHalf() {
        Plan plan = ImageTransform.plan(new Region(0, 35, 1921, 1046), 0, false, false, 600, 600);

        assertEquals(2, plan.sampleSize);
        assertEquals("961x506", plan.decodedWidth + "x" + plan.decodedHeight);
    }

    // ------------------------------------------------------------------ defensive handling of the reported crop

    @Test
    public void aReportedCropIsClampedToTheBufferAndAMissingOneIsTheWholeBuffer() {
        assertEquals(new Region(0, 0, 1920, 1080), ImageTransform.clampToBuffer(null, 1920, 1080));
        assertEquals(new Region(0, 35, 1920, 1045), ImageTransform.clampToBuffer(new Region(0, 35, 1920, 1045), 1920, 1080));
        assertEquals(new Region(0, 0, 1920, 1080), ImageTransform.clampToBuffer(new Region(-5, -5, 2000, 1100), 1920, 1080));
        assertEquals(
            "an empty crop is not used",
            new Region(0, 0, 1920, 1080),
            ImageTransform.clampToBuffer(new Region(10, 10, 10, 50), 1920, 1080)
        );
    }

    // ------------------------------------------------------------------ a description that does not fit the bytes

    private static final ImageTransform.Described STREAM_640x480 = new ImageTransform.Described(640, 480, new Region(0, 40, 640, 440), 90);
    private static final ImageTransform.OrientationHandling UNKNOWN = ImageTransform.OrientationHandling.UNKNOWN;
    private static final ImageTransform.OrientationHandling IGNORES = ImageTransform.OrientationHandling.IGNORES;
    private static final ImageTransform.OrientationHandling TURNS_PIXELS = ImageTransform.OrientationHandling.TURNS_PIXELS;
    private static final ImageTransform.JpegEvidence NO_TAG = () -> false;
    private static final ImageTransform.JpegEvidence TAGGED = () -> true;

    /** Fails the test when the JPEG is looked at although the sizes or the camera had already decided. */
    private static final ImageTransform.JpegEvidence MUST_NOT_BE_ASKED = () -> {
        throw new AssertionError("the JPEG was asked although nothing was left to decide");
    };

    @Test
    public void aDescriptionThatFitsTheBytesIsUsed() {
        ImageTransform.Described frame = new ImageTransform.Described(640, 480, new Region(0, 40, 640, 440), 90);

        ImageTransform.FrameGeometry geometry = ImageTransform.resolveFrameGeometry(
            640,
            480,
            frame,
            STREAM_640x480,
            UNKNOWN,
            MUST_NOT_BE_ASKED
        );

        assertEquals(ImageTransform.GeometrySource.FRAME, geometry.source);
        assertEquals(ImageTransform.Basis.AGREED, geometry.basis);
        assertEquals("a frame both descriptions agree on shows nothing about the camera", UNKNOWN, geometry.proved);
        assertEquals(new Region(0, 40, 640, 440), geometry.crop);
        assertEquals(90, geometry.rotationDegrees);
    }

    @Test
    public void aFrameTheCameraReallyTurnedIsDescribedByItsOwnDescriptionAndShowsThatTheCameraTurnsPixels() {
        // The camera turned the pixels: 480x640 bytes, nothing left to rotate.
        ImageTransform.Described frame = new ImageTransform.Described(480, 640, new Region(40, 0, 440, 640), 0);

        ImageTransform.FrameGeometry geometry = ImageTransform.resolveFrameGeometry(
            480,
            640,
            frame,
            STREAM_640x480,
            UNKNOWN,
            MUST_NOT_BE_ASKED
        );

        assertEquals(ImageTransform.GeometrySource.FRAME, geometry.source);
        assertEquals(ImageTransform.Basis.SIZE, geometry.basis);
        assertEquals(TURNS_PIXELS, geometry.proved);
        assertEquals(new Region(40, 0, 440, 640), geometry.crop);
        assertEquals(0, geometry.rotationDegrees);

        // The pixels are upright as delivered: the preserving mode keeps them and says so.
        Plan preserving = ImageTransform.plan(geometry.crop, geometry.rotationDegrees, false, true, 0, 0);
        assertEquals("400x640", preserving.outputWidth + "x" + preserving.outputHeight);
        assertEquals(ImageTransform.EXIF_ORIENTATION_NORMAL, preserving.exifOrientation);
        assertEquals("400x640", preserving.displayedWidth + "x" + preserving.displayedHeight);
    }

    /**
     * Observed on an API 24 emulator: the JPEG is neither turned nor tagged, and the description
     * speaks of a turned 480x640 frame. Used as it is, it would return 400x480 pixels of the wrong
     * region, tagged upright.
     */
    @Test
    public void aDescriptionAQuarterTurnAwayFromTheBytesIsReplacedByTheStreamsAndShowsThatTheCameraIgnoresTheOrientation() {
        ImageTransform.Described frame = new ImageTransform.Described(480, 640, new Region(40, 0, 440, 640), 0);

        ImageTransform.FrameGeometry geometry = ImageTransform.resolveFrameGeometry(
            640,
            480,
            frame,
            STREAM_640x480,
            UNKNOWN,
            MUST_NOT_BE_ASKED
        );

        assertEquals(ImageTransform.GeometrySource.STREAM, geometry.source);
        assertEquals(ImageTransform.Basis.SIZE, geometry.basis);
        assertEquals(IGNORES, geometry.proved);
        assertEquals(new Region(0, 40, 640, 440), geometry.crop);
        assertEquals(90, geometry.rotationDegrees);

        Plan preserving = ImageTransform.plan(geometry.crop, geometry.rotationDegrees, false, true, 0, 0);
        assertEquals("640x400", preserving.outputWidth + "x" + preserving.outputHeight);
        assertEquals(6, preserving.exifOrientation);
        Plan normalised = ImageTransform.plan(geometry.crop, geometry.rotationDegrees, false, false, 0, 0);
        assertEquals("400x640", normalised.outputWidth + "x" + normalised.outputHeight);
    }

    /** What a camera was seen to do earlier never overrides what the size of this frame proves. */
    @Test
    public void theSizeOfTheBytesDecidesWhateverIsBelievedAboutTheCamera() {
        ImageTransform.Described turned = new ImageTransform.Described(480, 640, new Region(40, 0, 440, 640), 0);
        for (ImageTransform.OrientationHandling believed : ImageTransform.OrientationHandling.values()) {
            ImageTransform.FrameGeometry untouchedBytes = ImageTransform.resolveFrameGeometry(
                640,
                480,
                turned,
                STREAM_640x480,
                believed,
                MUST_NOT_BE_ASKED
            );
            assertEquals(believed.name(), ImageTransform.GeometrySource.STREAM, untouchedBytes.source);
            assertEquals(believed.name(), IGNORES, untouchedBytes.proved);

            ImageTransform.FrameGeometry turnedBytes = ImageTransform.resolveFrameGeometry(
                480,
                640,
                turned,
                STREAM_640x480,
                believed,
                MUST_NOT_BE_ASKED
            );
            assertEquals(believed.name(), ImageTransform.GeometrySource.FRAME, turnedBytes.source);
            assertEquals(believed.name(), TURNS_PIXELS, turnedBytes.proved);
        }
    }

    @Test
    public void bytesThatFitNoDescriptionAreRefusedAndNeverGuessedAt() {
        ImageTransform.Described frame = new ImageTransform.Described(480, 640, new Region(40, 0, 440, 640), 0);
        for (ImageTransform.Described stream : new ImageTransform.Described[] { STREAM_640x480, null }) {
            try {
                ImageTransform.resolveFrameGeometry(1280, 720, frame, stream, IGNORES, MUST_NOT_BE_ASKED);
                throw new AssertionError("a geometry was made up");
            } catch (IllegalStateException expected) {
                assertTrue(
                    expected.getMessage(),
                    expected.getMessage().startsWith("the camera delivered a 1280x720 picture that matches neither")
                );
            }
        }
    }

    // ------------------------------------------------------------------ the half turn: the size proves nothing

    private static final ImageTransform.Described HALF_TURN_STREAM = new ImageTransform.Described(
        640,
        480,
        new Region(0, 40, 640, 440),
        180
    );
    /** Described as if the camera had made the half turn itself: nothing left to rotate. */
    private static final ImageTransform.Described HALF_TURN_FRAME = new ImageTransform.Described(640, 480, new Region(0, 40, 640, 440), 0);

    /**
     * A camera that is known - listed, or caught by an earlier quarter turn - to ignore the
     * requested orientation: its half turn is taken from the stream, from the very first capture.
     */
    @Test
    public void aHalfTurnOfACameraKnownToIgnoreTheOrientationIsTakenFromTheStream() {
        ImageTransform.FrameGeometry geometry = ImageTransform.resolveFrameGeometry(
            640,
            480,
            HALF_TURN_FRAME,
            HALF_TURN_STREAM,
            IGNORES,
            MUST_NOT_BE_ASKED
        );

        assertEquals(ImageTransform.GeometrySource.STREAM, geometry.source);
        assertEquals(ImageTransform.Basis.CAMERA_KNOWN, geometry.basis);
        assertEquals("a half turn shows nothing new about the camera", UNKNOWN, geometry.proved);
        assertEquals(180, geometry.rotationDegrees);

        Plan preserving = ImageTransform.plan(geometry.crop, geometry.rotationDegrees, false, true, 0, 0);
        assertEquals(ImageTransform.EXIF_ORIENTATION_ROTATE_180, preserving.exifOrientation);
        Plan normalised = ImageTransform.plan(geometry.crop, geometry.rotationDegrees, false, false, 0, 0);
        assertEquals(180, normalised.pixelRotationDegrees);
    }

    /**
     * A camera known to turn its JPEGs must not be turned a second time: this is the picture a
     * rotation override applied to every camera would spoil.
     */
    @Test
    public void aHalfTurnOfACameraKnownToTurnItsPixelsIsNotTurnedAgain() {
        ImageTransform.FrameGeometry geometry = ImageTransform.resolveFrameGeometry(
            640,
            480,
            HALF_TURN_FRAME,
            HALF_TURN_STREAM,
            TURNS_PIXELS,
            MUST_NOT_BE_ASKED
        );

        assertEquals(ImageTransform.GeometrySource.FRAME, geometry.source);
        assertEquals(ImageTransform.Basis.CAMERA_KNOWN, geometry.basis);
        assertEquals(0, geometry.rotationDegrees);
        assertEquals(
            ImageTransform.EXIF_ORIENTATION_NORMAL,
            ImageTransform.plan(geometry.crop, geometry.rotationDegrees, false, true, 0, 0).exifOrientation
        );
        assertEquals(0, ImageTransform.plan(geometry.crop, geometry.rotationDegrees, false, false, 0, 0).pixelRotationDegrees);
    }

    /** An unknown camera whose JPEG states an orientation: the description was read from that statement. */
    @Test
    public void aHalfTurnOfAnUnknownCameraIsTakenFromTheFrameWhenTheJpegStatesItsOrientation() {
        ImageTransform.FrameGeometry geometry = ImageTransform.resolveFrameGeometry(
            640,
            480,
            HALF_TURN_FRAME,
            HALF_TURN_STREAM,
            UNKNOWN,
            TAGGED
        );

        assertEquals(ImageTransform.GeometrySource.FRAME, geometry.source);
        assertEquals(ImageTransform.Basis.STATED_BY_JPEG, geometry.basis);
        assertEquals(0, geometry.rotationDegrees);
        assertEquals(UNKNOWN, geometry.proved);
    }

    /**
     * The one case that cannot be decided: an unknown camera, a half turn, a JPEG that states
     * nothing. The frame's description is used, and the decision says that it is an assumption -
     * for a camera that turned its pixels it is right, for one that ignored the request the picture
     * comes out upside down. Nothing in the frame tells the two apart.
     */
    @Test
    public void aHalfTurnOfAnUnknownCameraWithoutAnyStatementIsAnAssumptionAndIsMarkedAsOne() {
        for (ImageTransform.JpegEvidence silent : new ImageTransform.JpegEvidence[] { NO_TAG, null }) {
            ImageTransform.FrameGeometry geometry = ImageTransform.resolveFrameGeometry(
                640,
                480,
                HALF_TURN_FRAME,
                HALF_TURN_STREAM,
                UNKNOWN,
                silent
            );

            assertEquals(ImageTransform.GeometrySource.FRAME, geometry.source);
            assertEquals(ImageTransform.Basis.ASSUMED, geometry.basis);
            assertEquals(0, geometry.rotationDegrees);
            assertEquals("an assumption teaches nothing about the camera", UNKNOWN, geometry.proved);
        }
    }

    /** A square frame is the same size turned or not: a quarter turn is as undecidable as a half turn. */
    @Test
    public void aSquareFrameCannotShowAQuarterTurnEither() {
        ImageTransform.Described stream = new ImageTransform.Described(1088, 1088, new Region(0, 0, 1088, 1088), 90);
        ImageTransform.Described frame = new ImageTransform.Described(1088, 1088, new Region(0, 0, 1088, 1088), 0);

        assertEquals(ImageTransform.Basis.ASSUMED, ImageTransform.resolveFrameGeometry(1088, 1088, frame, stream, UNKNOWN, NO_TAG).basis);
        ImageTransform.FrameGeometry known = ImageTransform.resolveFrameGeometry(1088, 1088, frame, stream, IGNORES, MUST_NOT_BE_ASKED);
        assertEquals(ImageTransform.GeometrySource.STREAM, known.source);
        assertEquals(90, known.rotationDegrees);
        assertEquals(UNKNOWN, known.proved);
    }

    @Test
    public void aCameraKnownToIgnoreTheOrientationIsStillBelievedWhereBothDescriptionsAgree() {
        ImageTransform.Described frame = new ImageTransform.Described(640, 480, new Region(0, 40, 640, 440), 90);

        ImageTransform.FrameGeometry geometry = ImageTransform.resolveFrameGeometry(
            640,
            480,
            frame,
            STREAM_640x480,
            IGNORES,
            MUST_NOT_BE_ASKED
        );

        assertEquals(ImageTransform.GeometrySource.FRAME, geometry.source);
        assertEquals(ImageTransform.Basis.AGREED, geometry.basis);
        assertEquals(90, geometry.rotationDegrees);
    }

    @Test
    public void aFrameWithoutAKnownSizeIsTakenAtItsWord() {
        ImageTransform.Described frame = new ImageTransform.Described(0, 0, new Region(0, 35, 1920, 1045), 270);

        ImageTransform.FrameGeometry geometry = ImageTransform.resolveFrameGeometry(1920, 1080, frame, null, UNKNOWN, MUST_NOT_BE_ASKED);

        assertEquals(ImageTransform.GeometrySource.FRAME, geometry.source);
        assertEquals(new Region(0, 35, 1920, 1045), geometry.crop);
        assertEquals(270, geometry.rotationDegrees);
    }

    // ------------------------------------------------------------------ what the EXIF-preserving mode guarantees

    /**
     * The preserving mode never turns pixels: the output is in the order the camera delivered, and
     * the tag is the rotation still needed. A sensor-order frame and one the camera had already
     * turned are therefore encoded differently and displayed the same.
     */
    @Test
    public void thePreservingModeKeepsTheDeliveredOrderAndTagsWhatIsLeftToTurn() {
        // The same view, 400 wide and 640 high on the display, delivered both ways.
        Plan sensorOrder = ImageTransform.plan(new Region(0, 40, 640, 440), 90, false, true, 0, 0);
        Plan alreadyTurned = ImageTransform.plan(new Region(40, 0, 440, 640), 0, false, true, 0, 0);

        assertEquals(0, sensorOrder.pixelRotationDegrees);
        assertEquals(0, alreadyTurned.pixelRotationDegrees);
        assertEquals("640x400", sensorOrder.outputWidth + "x" + sensorOrder.outputHeight);
        assertEquals(ImageTransform.EXIF_ORIENTATION_ROTATE_90, sensorOrder.exifOrientation);
        assertEquals("400x640", alreadyTurned.outputWidth + "x" + alreadyTurned.outputHeight);
        assertEquals(ImageTransform.EXIF_ORIENTATION_NORMAL, alreadyTurned.exifOrientation);
        // What a viewer shows after applying the tag is the same in both cases.
        assertEquals("400x640", sensorOrder.displayedWidth + "x" + sensorOrder.displayedHeight);
        assertEquals("400x640", alreadyTurned.displayedWidth + "x" + alreadyTurned.displayedHeight);

        // The normalised mode turns what is left to turn, and nothing when nothing is left.
        Plan normalisedSensorOrder = ImageTransform.plan(new Region(0, 40, 640, 440), 90, false, false, 0, 0);
        Plan normalisedTurned = ImageTransform.plan(new Region(40, 0, 440, 640), 0, false, false, 0, 0);
        assertEquals(90, normalisedSensorOrder.pixelRotationDegrees);
        assertEquals(0, normalisedTurned.pixelRotationDegrees);
        assertEquals("400x640", normalisedSensorOrder.outputWidth + "x" + normalisedSensorOrder.outputHeight);
        assertEquals("400x640", normalisedTurned.outputWidth + "x" + normalisedTurned.outputHeight);
    }

    @Test(expected = IllegalArgumentException.class)
    public void aRotationThatIsNotAQuarterTurnIsRefused() {
        ImageTransform.normalizeRotation(45);
    }
}
