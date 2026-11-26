package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.ahm.capacitor.camera.preview.ImageTransform.Region;
import com.ahm.capacitor.camera.preview.StillImageProcessor.Job;
import com.ahm.capacitor.camera.preview.StillImageProcessor.Request;
import com.ahm.capacitor.camera.preview.StillImageProcessor.Source;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The picture processing on a device, with pictures made by the test instead of a camera: every
 * pixel that goes in is known, so which way up the output is, whether it is mirrored and which part
 * of the frame it shows can be checked exactly. No camera is opened.
 *
 * <p>The source is a frame of four coloured quadrants. Seen clockwise from the top-left corner they
 * are red, green, yellow, blue. Turning the frame clockwise by a quarter moves every corner one
 * place on; mirroring exchanges left and right. The expectations are derived from that, not from
 * the matrix the processor builds.
 */
@RunWith(AndroidJUnit4.class)
public class StillImageProcessorTest {

    private static final int SOURCE_WIDTH = 1920;
    private static final int SOURCE_HEIGHT = 1080;

    /** Corner colours of the source, clockwise from the top-left: TL, TR, BR, BL. */
    private static final int[] CORNERS = { Color.RED, Color.GREEN, Color.YELLOW, Color.BLUE };

    private static byte[] quadrants;
    /** The same picture without any EXIF: a camera that records no orientation. */
    private static byte[] untaggedQuadrants;
    /** The same picture turned a quarter turn clockwise, 1080x1920, without EXIF: a camera that turns its JPEGs. */
    private static byte[] turnedQuadrants;
    /** The same picture turned by half a turn, without EXIF. */
    private static byte[] halfTurnedQuadrants;
    /** The half-turned picture with an orientation tag that says "upright as it is". */
    private static byte[] halfTurnedAndTaggedUpright;

    private File directory;
    private StillImageProcessor processor;

    @BeforeClass
    public static void createSource() throws IOException {
        // Not the cache directory: the system empties that whenever the device runs low on space.
        File cache = new File(InstrumentationRegistry.getInstrumentation().getTargetContext().getFilesDir(), "processor_test");
        cache.mkdirs();
        File file = new File(cache, "processor_test_source_" + System.nanoTime() + ".jpg");
        Bitmap bitmap = Bitmap.createBitmap(SOURCE_WIDTH, SOURCE_HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint();
        int halfWidth = SOURCE_WIDTH / 2;
        int halfHeight = SOURCE_HEIGHT / 2;
        paint.setColor(CORNERS[0]);
        canvas.drawRect(0, 0, halfWidth, halfHeight, paint);
        paint.setColor(CORNERS[1]);
        canvas.drawRect(halfWidth, 0, SOURCE_WIDTH, halfHeight, paint);
        paint.setColor(CORNERS[2]);
        canvas.drawRect(halfWidth, halfHeight, SOURCE_WIDTH, SOURCE_HEIGHT, paint);
        paint.setColor(CORNERS[3]);
        canvas.drawRect(0, halfHeight, halfWidth, SOURCE_HEIGHT, paint);
        write(bitmap, 95, file);
        untaggedQuadrants = SessionRig.readFile(file);
        File scratch = new File(cache, "processor_test_scratch_" + System.nanoTime() + ".jpg");
        Bitmap quarter = SessionRig.turned(bitmap, 90);
        write(quarter, 95, scratch);
        turnedQuadrants = SessionRig.readFile(scratch);
        quarter.recycle();
        Bitmap half = SessionRig.turned(bitmap, 180);
        write(half, 95, scratch);
        halfTurnedQuadrants = SessionRig.readFile(scratch);
        half.recycle();
        ExifInterface upright = new ExifInterface(scratch);
        upright.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(ExifInterface.ORIENTATION_NORMAL));
        upright.saveAttributes();
        halfTurnedAndTaggedUpright = SessionRig.readFile(scratch);
        assertTrue(scratch.delete());
        bitmap.recycle();

        // Metadata as a camera would write it - including tags the plugin does not carry over, and
        // an orientation that is not the one the processor is told.
        ExifInterface exif = new ExifInterface(file);
        exif.setAttribute(ExifInterface.TAG_MAKE, "TestMake");
        exif.setAttribute(ExifInterface.TAG_MODEL, "TestModel");
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:11:21 10:11:12");
        exif.setAttribute(ExifInterface.TAG_F_NUMBER, "1.8");
        exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "4250/1000");
        exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, "200");
        exif.setAttribute(ExifInterface.TAG_FLASH, "0");
        exif.setLatLong(52.52, 13.405);
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, "not carried over");
        exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "not carried over");
        exif.setAttribute(ExifInterface.TAG_USER_COMMENT, "not carried over");
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(ExifInterface.ORIENTATION_ROTATE_180));
        exif.saveAttributes();
        quadrants = SessionRig.readFile(file);
        assertTrue(file.delete());
    }

    @Before
    public void setUp() {
        // Not the cache directory: the system empties that whenever the device runs low on space.
        File cache = new File(InstrumentationRegistry.getInstrumentation().getTargetContext().getFilesDir(), "processor_test");
        cache.mkdirs();
        directory = new File(cache, "processor_test_" + System.nanoTime());
        assertTrue(directory.mkdirs());
        processor = new StillImageProcessor(directory, null);
    }

    @After
    public void removeTheFilesOfThisTest() {
        File[] left = directory.listFiles();
        if (left != null) {
            for (File file : left) {
                file.delete();
            }
        }
        directory.delete();
    }

    // ------------------------------------------------------------------ orientation and mirroring

    @Test
    public void normalisedOutputOfARearCameraIsTurnedUprightForEveryRotation() throws Exception {
        for (int rotation : new int[] { 0, 90, 180, 270 }) {
            SessionRig.Picture picture = produce(wholeFrame(rotation, false), request(90, 0, 0, false, false));

            boolean quarter = rotation == 90 || rotation == 270;
            assertEquals("rotation " + rotation, quarter ? SOURCE_HEIGHT : SOURCE_WIDTH, picture.encodedWidth);
            assertEquals("rotation " + rotation, quarter ? SOURCE_WIDTH : SOURCE_HEIGHT, picture.encodedHeight);
            assertFalse("no EXIF at all in normalised output", picture.hasExif);
            assertCorners("rear, rotation " + rotation, picture, expectedCorners(rotation, false));
        }
    }

    @Test
    public void normalisedOutputOfAFrontCameraIsUprightAndMirrored() throws Exception {
        for (int rotation : new int[] { 0, 90, 180, 270 }) {
            SessionRig.Picture picture = produce(wholeFrame(rotation, true), request(90, 0, 0, false, false));

            assertFalse(picture.hasExif);
            assertCorners("front, rotation " + rotation, picture, expectedCorners(rotation, true));
        }
    }

    @Test
    public void exifPreservingOutputKeepsThePixelsAndTagsTheRotation() throws Exception {
        int[] codes = { 1, 6, 3, 8 };
        int[] rotations = { 0, 90, 180, 270 };
        for (boolean front : new boolean[] { false, true }) {
            for (int index = 0; index < rotations.length; index++) {
                SessionRig.Picture picture = produce(wholeFrame(rotations[index], front), request(90, 0, 0, true, false));
                String label = (front ? "front" : "rear") + ", rotation " + rotations[index];

                assertEquals(label, SOURCE_WIDTH, picture.encodedWidth);
                assertEquals(label, SOURCE_HEIGHT, picture.encodedHeight);
                assertTrue(label, picture.hasExif);
                assertEquals(label + ": the tag is the processor's, not the source's", codes[index], picture.exifOrientation);
                // Pixels as delivered: not turned, and not mirrored for the front camera either.
                assertCorners(label, picture, CORNERS);
            }
        }
    }

    // ------------------------------------------------------------------ the visible region

    @Test
    public void onlyTheReportedRegionIsReturned() throws Exception {
        // The left half: red above blue.
        Source left = new Source(quadrants, new Region(0, 0, SOURCE_WIDTH / 2, SOURCE_HEIGHT), 0, false);
        SessionRig.Picture half = produce(left, request(90, 0, 0, true, false));
        assertEquals(SOURCE_WIDTH / 2, half.encodedWidth);
        assertEquals(SOURCE_HEIGHT, half.encodedHeight);
        assertCorners("left half", half, new int[] { Color.RED, Color.RED, Color.BLUE, Color.BLUE });

        // The middle: all four quadrants, at half the size.
        Source middle = new Source(quadrants, new Region(480, 270, 1440, 810), 0, false);
        SessionRig.Picture centre = produce(middle, request(90, 0, 0, true, false));
        assertEquals(960, centre.encodedWidth);
        assertEquals(540, centre.encodedHeight);
        assertCorners("middle", centre, CORNERS);

        // The region the view port of a 1080x2053 rectangle gives on this stream, turned upright.
        Region crop = ImageTransform.fillCenterCrop(SOURCE_WIDTH, SOURCE_HEIGHT, 90, 1080, 2053);
        SessionRig.Picture tall = produce(new Source(quadrants, crop, 90, false), request(90, 0, 0, false, false));
        assertEquals(1010, tall.encodedWidth);
        assertEquals(1920, tall.encodedHeight);
        assertCorners("tall rectangle", tall, expectedCorners(90, false));
    }

    @Test
    public void aRegionOutsideTheFrameIsClampedAndAMissingOneIsTheWholeFrame() throws Exception {
        SessionRig.Picture clamped = produce(
            new Source(quadrants, new Region(-10, -10, SOURCE_WIDTH + 50, SOURCE_HEIGHT + 50), 0, false),
            request(90, 0, 0, true, false)
        );
        assertEquals(SOURCE_WIDTH, clamped.encodedWidth);
        assertEquals(SOURCE_HEIGHT, clamped.encodedHeight);

        SessionRig.Picture whole = produce(new Source(quadrants, null, 0, false), request(90, 0, 0, true, false));
        assertEquals(SOURCE_WIDTH, whole.encodedWidth);
        assertEquals(SOURCE_HEIGHT, whole.encodedHeight);
    }

    /**
     * A camera that neither turns the JPEG nor records an orientation, described by CameraX as if
     * it had turned it (seen on an API 24 emulator). The stream's own region and rotation are used.
     */
    @Test
    public void aFrameDescribedAQuarterTurnAwayFromItsBytesIsCutAndTurnedByTheStreamsDescription() throws Exception {
        Region streamCrop = ImageTransform.fillCenterCrop(SOURCE_WIDTH, SOURCE_HEIGHT, 90, 1080, 2053);
        ImageTransform.Described stream = new ImageTransform.Described(SOURCE_WIDTH, SOURCE_HEIGHT, streamCrop, 90);
        // What the frame claims: a 1080x1920 picture, already upright, cut in its own coordinates.
        ImageTransform.Described claimed = new ImageTransform.Described(
            SOURCE_HEIGHT,
            SOURCE_WIDTH,
            new Region(streamCrop.top, 0, streamCrop.bottom, SOURCE_WIDTH),
            0
        );

        SessionRig.Picture normalised = produce(new Source(quadrants, claimed, stream, false), request(90, 0, 0, false, false));
        assertEquals("1010x1920", normalised.encodedWidth + "x" + normalised.encodedHeight);
        assertCorners("normalised", normalised, expectedCorners(90, false));

        SessionRig.Picture preserving = produce(new Source(quadrants, claimed, stream, false), request(90, 0, 0, true, false));
        assertEquals("1920x1010", preserving.encodedWidth + "x" + preserving.encodedHeight);
        assertEquals("the tag carries the rotation the pixels still need", 6, preserving.exifOrientation);
        assertCorners("EXIF-preserving", preserving, CORNERS);
    }

    // ------------------------------------------------------------------ what the EXIF-preserving mode guarantees

    /**
     * The same view delivered in the two ways a camera may deliver it: in the sensor's order, to be
     * turned by the viewer, and already turned by the camera. The EXIF-preserving mode keeps either
     * as it came and tags what is left to turn, so the two outputs are encoded differently - and a
     * viewer that applies the tag shows the same picture for both. The normalised mode returns the
     * same upright pixels for both.
     */
    @Test
    public void aSensorOrderJpegAndAnAlreadyTurnedJpegOfTheSameViewAreDisplayedTheSame() throws Exception {
        Region whole = new Region(0, 0, SOURCE_WIDTH, SOURCE_HEIGHT);
        Region wholeTurned = new Region(0, 0, SOURCE_HEIGHT, SOURCE_WIDTH);
        ImageTransform.Described stream = new ImageTransform.Described(SOURCE_WIDTH, SOURCE_HEIGHT, whole, 90);
        // CameraX describes a frame in sensor order by the stream's own numbers ...
        Source sensorOrder = new Source(untaggedQuadrants, stream, stream, false);
        // ... and one the camera turned by its turned size, with nothing left to rotate.
        Source alreadyTurned = new Source(
            turnedQuadrants,
            new ImageTransform.Described(SOURCE_HEIGHT, SOURCE_WIDTH, wholeTurned, 0),
            stream,
            false
        );
        int[] upright = expectedCorners(90, false);

        Job job = processor.newJob(sensorOrder, request(92, 0, 0, true, false));
        SessionRig.Picture kept = SessionRig.read(job.produce(), false);
        assertEquals(ImageTransform.Basis.AGREED, job.geometry.basis);
        assertEquals("1920x1080", kept.encodedWidth + "x" + kept.encodedHeight);
        assertEquals("a quarter turn is left to the viewer", ExifInterface.ORIENTATION_ROTATE_90, kept.exifOrientation);
        assertCorners("sensor order, as encoded", kept, CORNERS);
        assertDisplayedCorners("sensor order, as displayed", kept, upright);

        job = processor.newJob(alreadyTurned, request(92, 0, 0, true, false));
        SessionRig.Picture keptTurned = SessionRig.read(job.produce(), false);
        assertEquals(ImageTransform.Basis.SIZE, job.geometry.basis);
        assertEquals(ImageTransform.OrientationHandling.TURNS_PIXELS, job.geometry.proved);
        assertEquals("1080x1920", keptTurned.encodedWidth + "x" + keptTurned.encodedHeight);
        assertEquals("nothing is left to turn, and the tag says so", ExifInterface.ORIENTATION_NORMAL, keptTurned.exifOrientation);
        assertCorners("already turned, as encoded: not turned back", keptTurned, upright);
        assertDisplayedCorners("already turned, as displayed", keptTurned, upright);

        assertEquals(
            kept.displayedWidth() + "x" + kept.displayedHeight(),
            keptTurned.displayedWidth() + "x" + keptTurned.displayedHeight()
        );

        SessionRig.Picture normalised = produce(sensorOrder, request(92, 0, 0, false, false));
        SessionRig.Picture normalisedTurned = produce(alreadyTurned, request(92, 0, 0, false, false));
        assertEquals("1080x1920", normalised.encodedWidth + "x" + normalised.encodedHeight);
        assertEquals("1080x1920", normalisedTurned.encodedWidth + "x" + normalisedTurned.encodedHeight);
        assertCorners("sensor order, normalised", normalised, upright);
        assertCorners("already turned, normalised: not turned a second time", normalisedTurned, upright);
    }

    /**
     * A frame that needs a half turn has the same size turned or not. What is known about the
     * camera decides, and each answer is checked against the pixels it must produce.
     */
    @Test
    public void aHalfTurnIsDecidedByWhatIsKnownAboutTheCameraAndNeverAppliedTwice() throws Exception {
        Region whole = new Region(0, 0, SOURCE_WIDTH, SOURCE_HEIGHT);
        ImageTransform.Described stream = new ImageTransform.Described(SOURCE_WIDTH, SOURCE_HEIGHT, whole, 180);
        // What CameraX reports when the JPEG states no orientation: "the camera made the turn".
        ImageTransform.Described claimed = new ImageTransform.Described(SOURCE_WIDTH, SOURCE_HEIGHT, whole, 0);
        int[] upright = expectedCorners(180, false);

        // A camera known to ignore the request delivered the sensor's pixels: they still need the turn.
        Source ignored = new Source(untaggedQuadrants, claimed, stream, false, ImageTransform.OrientationHandling.IGNORES);
        Job job = processor.newJob(ignored, request(92, 0, 0, true, false));
        SessionRig.Picture kept = SessionRig.read(job.produce(), false);
        assertEquals(ImageTransform.GeometrySource.STREAM, job.geometry.source);
        assertEquals(ImageTransform.Basis.CAMERA_KNOWN, job.geometry.basis);
        assertEquals(ExifInterface.ORIENTATION_ROTATE_180, kept.exifOrientation);
        assertCorners("ignored, as encoded", kept, CORNERS);
        assertDisplayedCorners("ignored, as displayed", kept, upright);
        assertCorners("ignored, normalised", produce(ignored, request(92, 0, 0, false, false)), upright);

        // A camera known to turn its JPEGs delivered upright pixels: a second turn would spoil them.
        Source turnedByCamera = new Source(halfTurnedQuadrants, claimed, stream, false, ImageTransform.OrientationHandling.TURNS_PIXELS);
        job = processor.newJob(turnedByCamera, request(92, 0, 0, true, false));
        SessionRig.Picture keptTurned = SessionRig.read(job.produce(), false);
        assertEquals(ImageTransform.GeometrySource.FRAME, job.geometry.source);
        assertEquals(ImageTransform.Basis.CAMERA_KNOWN, job.geometry.basis);
        assertEquals(ExifInterface.ORIENTATION_NORMAL, keptTurned.exifOrientation);
        assertDisplayedCorners("turned by the camera, as displayed", keptTurned, upright);
        assertCorners("turned by the camera, normalised", produce(turnedByCamera, request(92, 0, 0, false, false)), upright);

        // An unknown camera whose JPEG states its orientation - "upright as it is", after the
        // camera's own half turn: the frame's description was read from that statement and stands.
        Source stated = new Source(halfTurnedAndTaggedUpright, claimed, stream, false);
        job = processor.newJob(stated, request(92, 0, 0, true, false));
        SessionRig.Picture keptStated = SessionRig.read(job.produce(), false);
        assertEquals(ImageTransform.Basis.STATED_BY_JPEG, job.geometry.basis);
        assertEquals(ImageTransform.GeometrySource.FRAME, job.geometry.source);
        assertEquals(ExifInterface.ORIENTATION_NORMAL, keptStated.exifOrientation);
        assertDisplayedCorners("stated by the JPEG, as displayed", keptStated, upright);

        // An unknown camera and a JPEG that states nothing: the frame's description is taken at
        // its word and the decision is marked as the assumption it is. For a camera that turned its
        // pixels this is right ...
        Source silentTurned = new Source(halfTurnedQuadrants, claimed, stream, false);
        job = processor.newJob(silentTurned, request(92, 0, 0, true, false));
        SessionRig.Picture assumedRight = SessionRig.read(job.produce(), false);
        assertEquals(ImageTransform.Basis.ASSUMED, job.geometry.basis);
        assertDisplayedCorners("assumed, and the camera had turned the pixels", assumedRight, upright);
        // ... and for one that ignored the request it is the documented wrong answer: upside down.
        Source silentIgnored = new Source(untaggedQuadrants, claimed, stream, false);
        job = processor.newJob(silentIgnored, request(92, 0, 0, true, false));
        SessionRig.Picture assumedWrong = SessionRig.read(job.produce(), false);
        assertEquals(ImageTransform.Basis.ASSUMED, job.geometry.basis);
        assertEquals(ExifInterface.ORIENTATION_NORMAL, assumedWrong.exifOrientation);
        assertDisplayedCorners("assumed, and the camera had ignored the request: the known ambiguity", assumedWrong, CORNERS);
    }

    @Test
    public void bytesThatFitNeitherDescriptionRejectAndLeaveNoFile() throws Exception {
        ImageTransform.Described claimed = new ImageTransform.Described(1080, 1920, new Region(0, 0, 1080, 1920), 0);
        ImageTransform.Described otherStream = new ImageTransform.Described(1280, 720, new Region(0, 0, 1280, 720), 90);

        for (boolean storeToFile : new boolean[] { false, true }) {
            StillPipeline.Outcome outcome = StillPipeline.run(
                processor.newJob(new Source(quadrants, claimed, otherStream, false), request(85, 0, 0, true, storeToFile)),
                () -> true
            );
            assertNull(outcome.value);
            assertEquals(
                "failed to take picture: IllegalStateException: the camera delivered a 1920x1080 picture that matches neither its own description (1080x1920) nor the still stream (1280x720)",
                outcome.error
            );
            assertEquals(0, files().length);
        }
    }

    // ------------------------------------------------------------------ size

    @Test
    public void aSizeRequestFitsInsideTheBoxInBothModesAndKeepsTheFraming() throws Exception {
        SessionRig.Picture normalised = produce(wholeFrame(90, false), request(90, 640, 480, false, false));
        assertEquals("360x640", normalised.encodedWidth + "x" + normalised.encodedHeight);
        assertCorners("fitted, normalised", normalised, expectedCorners(90, false));

        SessionRig.Picture sameNumbersTurned = produce(wholeFrame(90, false), request(90, 480, 640, false, false));
        assertEquals("orientation-agnostic", "360x640", sameNumbersTurned.encodedWidth + "x" + sameNumbersTurned.encodedHeight);

        SessionRig.Picture preserving = produce(wholeFrame(90, false), request(90, 640, 480, true, false));
        assertEquals("640x360", preserving.encodedWidth + "x" + preserving.encodedHeight);
        assertEquals(6, preserving.exifOrientation);
        assertEquals("360x640", preserving.displayedWidth() + "x" + preserving.displayedHeight());
        assertCorners("fitted, EXIF-preserving", preserving, CORNERS);

        SessionRig.Picture oneDimension = produce(wholeFrame(90, false), request(90, 640, 0, false, false));
        assertEquals("one dimension alone means none", "1080x1920", oneDimension.encodedWidth + "x" + oneDimension.encodedHeight);

        SessionRig.Picture larger = produce(wholeFrame(90, false), request(90, 4000, 3000, false, false));
        assertEquals("never upscaled", "1080x1920", larger.encodedWidth + "x" + larger.encodedHeight);
    }

    @Test
    public void aFrameOverTheDefaultCeilingIsScaledUnderIt() throws Exception {
        // 3000x2048 = 6.1 megapixels; the rule gives 1752x1196.
        Bitmap bitmap = Bitmap.createBitmap(3000, 2048, Bitmap.Config.ARGB_8888);
        new Canvas(bitmap).drawColor(Color.rgb(40, 120, 200));
        File file = new File(directory, "large_source.jpg");
        write(bitmap, 90, file);
        bitmap.recycle();
        byte[] large = SessionRig.readFile(file);
        assertTrue(file.delete());

        SessionRig.Picture picture = produce(new Source(large, null, 0, false), request(85, 0, 0, false, false));
        assertEquals("1752x1196", picture.encodedWidth + "x" + picture.encodedHeight);
        assertTrue(picture.pixels() <= StillSizePolicy.MAX_DEFAULT_PIXELS);

        SessionRig.Picture explicit = produce(new Source(large, null, 0, false), request(85, 3000, 2048, false, false));
        assertEquals(
            "an explicit request is not bounded by the ceiling",
            "3000x2048",
            explicit.encodedWidth + "x" + explicit.encodedHeight
        );
    }

    // ------------------------------------------------------------------ quality

    @Test
    public void theRequestedQualityIsTheOneTheOutputIsEncodedWith() throws Exception {
        Bitmap bitmap = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888);
        Random random = new Random(20261121L);
        int[] pixels = new int[800 * 600];
        for (int index = 0; index < pixels.length; index++) {
            int base = (index % 800) / 4 + (index / 800) / 4;
            pixels[index] = Color.rgb((base + random.nextInt(48)) & 0xFF, (base * 2 + random.nextInt(48)) & 0xFF, random.nextInt(256));
        }
        bitmap.setPixels(pixels, 0, 800, 0, 0, 800, 600);
        File file = new File(directory, "noise_source.jpg");
        write(bitmap, 100, file);
        bitmap.recycle();
        byte[] noise = SessionRig.readFile(file);
        assertTrue(file.delete());

        for (boolean exifPreserving : new boolean[] { true, false }) {
            int low = produce(new Source(noise, null, 0, false), request(20, 0, 0, exifPreserving, false)).bytes.length;
            int normal = produce(new Source(noise, null, 0, false), request(85, 0, 0, exifPreserving, false)).bytes.length;
            int high = produce(new Source(noise, null, 0, false), request(100, 0, 0, exifPreserving, false)).bytes.length;
            int lowAgain = produce(new Source(noise, null, 0, false), request(20, 0, 0, exifPreserving, false)).bytes.length;
            String label = "exifPreserving=" + exifPreserving + ": " + low + " / " + normal + " / " + high;
            assertTrue(label, low < normal && normal < high);
            assertEquals("the same quality gives the same bytes again", low, lowAgain);

            SessionRig.Picture zero = produce(new Source(noise, null, 0, false), request(0, 0, 0, exifPreserving, false));
            assertEquals("quality 0 is valid and decodes", 800, zero.encodedWidth);
            assertTrue(zero.bytes.length < low);
        }
    }

    // ------------------------------------------------------------------ metadata

    @Test
    public void listedTagsOfTheSourceAreCopiedAndTheOthersAreNot() throws Exception {
        SessionRig.Picture picture = produce(wholeFrame(90, false), request(90, 640, 480, true, false));
        ExifInterface source = new ExifInterface(new ByteArrayInputStream(quadrants));
        ExifInterface output = new ExifInterface(new ByteArrayInputStream(picture.bytes));

        int copied = 0;
        for (String tag : ExifPolicy.copiedTags()) {
            String original = source.getAttribute(tag);
            if (original != null) {
                SessionRig.assertSameTagValue(tag, original, output.getAttribute(tag));
                copied++;
            } else {
                assertNull("never invented: " + tag, output.getAttribute(tag));
            }
        }
        assertTrue("the source carried tags to copy", copied >= 8);
        double[] position = output.getLatLong();
        assertNotNull(position);
        assertEquals(52.52, position[0], 0.001);
        assertEquals(13.405, position[1], 0.001);

        assertEquals("6", output.getAttribute(ExifInterface.TAG_ORIENTATION));
        assertEquals(String.valueOf(picture.encodedWidth), output.getAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION));
        assertEquals(String.valueOf(picture.encodedHeight), output.getAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION));

        assertNull(output.getAttribute(ExifInterface.TAG_SOFTWARE));
        assertNull(output.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION));
        assertNull(output.getAttribute(ExifInterface.TAG_USER_COMMENT));
        assertNull(output.getAttribute(ExifInterface.TAG_MAKER_NOTE));
        assertFalse("no thumbnail", output.hasThumbnail());
    }

    @Test
    public void everyTagNameOfThePolicyIsAnAttributeOfTheExifLibrary() throws Exception {
        Set<String> known = new HashSet<>();
        for (Field field : ExifInterface.class.getFields()) {
            if (Modifier.isStatic(field.getModifiers()) && field.getType() == String.class && field.getName().startsWith("TAG_")) {
                known.add((String) field.get(null));
            }
        }
        assertTrue("the library's tag list was read", known.size() > 100);
        Set<String> policy = new HashSet<>(ExifPolicy.copiedTags());
        policy.addAll(ExifPolicy.REWRITTEN_TAGS);
        policy.addAll(ExifPolicy.REWRITTEN_WHEN_PRESENT_TAGS);
        policy.addAll(ExifPolicy.DROPPED_TAGS);
        for (String tag : policy) {
            assertTrue("not a tag of androidx.exifinterface: " + tag, known.contains(tag));
        }
    }

    // ------------------------------------------------------------------ files

    @Test
    public void aBase64ResultLeavesNoFileAndAFileResultLeavesExactlyItsFile() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            Job base64 = processor.newJob(wholeFrame(90, false), request(85, 0, 0, exifPreserving, false));
            assertNotNull(base64.produce());
            assertEquals("exifPreserving=" + exifPreserving, 0, files().length);
            assertNull(base64.ownedFile());

            Job toFile = processor.newJob(wholeFrame(90, false), request(85, 0, 0, exifPreserving, true));
            String path = toFile.produce();
            File result = new File(path);
            assertTrue(result.isFile());
            assertEquals(directory, result.getParentFile());
            assertTrue("named as before: " + result.getName(), result.getName().matches("cpcp_capture_[0-9a-f]{8}\\.jpg"));
            assertEquals(1, files().length);
            SessionRig.Picture picture = SessionRig.read(path, true);
            assertEquals(exifPreserving, picture.hasExif);

            // The capture was aborted after all: nobody received the path, so the file goes.
            toFile.discard();
            assertEquals(0, files().length);
        }
    }

    // ------------------------------------------------------------------ a name is reserved before it is written to

    /** Storage steps that hand out chosen ids first. */
    private static class ForcedIds extends StillImageProcessor.Io {

        final List<String> forced = new ArrayList<>();
        int asked;

        ForcedIds(String... ids) {
            forced.addAll(Arrays.asList(ids));
        }

        @Override
        String newId(int length) {
            asked++;
            return forced.isEmpty() ? super.newId(length) : forced.remove(0);
        }
    }

    private File earlierPicture(String id) throws IOException {
        File earlier = new File(directory, StillImageProcessor.RESULT_PREFIX + id + StillImageProcessor.SUFFIX);
        FileOutputStream out = new FileOutputStream(earlier);
        out.write(untaggedQuadrants);
        out.close();
        return earlier;
    }

    @Test
    public void aResultNameThatIsTakenIsNeverWrittenTo() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            String label = "exifPreserving=" + exifPreserving;
            File earlier = earlierPicture("00aa11bb");
            ForcedIds io = new ForcedIds("00aa11bb", "00aa11bb");
            Job job = new StillImageProcessor(directory, io).newJob(wholeFrame(90, false), request(85, 0, 0, exifPreserving, true));

            File result = new File(job.produce());

            assertEquals(label + ": two taken ids were offered, a third was drawn", 3, io.asked);
            assertFalse(label, result.equals(earlier));
            assertTrue(label + ": " + result.getName(), result.getName().matches("cpcp_capture_[0-9a-f]{8}\\.jpg"));
            assertTrue(
                label + ": the earlier picture is byte for byte what it was",
                Arrays.equals(untaggedQuadrants, SessionRig.readFile(earlier))
            );
            assertEquals(label, 2, files().length);

            // Discarding the new picture removes the new picture, and only that.
            job.discard();
            assertFalse(label, result.exists());
            assertTrue(label, Arrays.equals(untaggedQuadrants, SessionRig.readFile(earlier)));
            assertTrue(earlier.delete());
        }
    }

    @Test
    public void aFailedCaptureThatDrewATakenNameLeavesTheEarlierPictureAlone() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            String label = "exifPreserving=" + exifPreserving;
            File earlier = earlierPicture("0badc0de");
            ForcedIds failing = new ForcedIds("0badc0de") {
                @Override
                void writeJpeg(Bitmap bitmap, int quality, File target) throws IOException {
                    FileOutputStream out = new FileOutputStream(target);
                    out.write(new byte[] { (byte) 0xFF, (byte) 0xD8, 0x00 });
                    out.close();
                    throw new IOException("No space left on device");
                }

                @Override
                void writeBytes(byte[] bytes, File target) throws IOException {
                    FileOutputStream out = new FileOutputStream(target);
                    out.write(bytes, 0, 16);
                    out.close();
                    throw new IOException("No space left on device");
                }
            };

            StillPipeline.Outcome outcome = StillPipeline.run(
                new StillImageProcessor(directory, failing).newJob(wholeFrame(90, false), request(85, 0, 0, exifPreserving, true)),
                () -> true
            );

            assertEquals(label, "failed to take picture: IOException: No space left on device", outcome.error);
            assertEquals(label + ": only the earlier picture is left: " + Arrays.toString(files()), 1, files().length);
            assertTrue(label, Arrays.equals(untaggedQuadrants, SessionRig.readFile(earlier)));
            assertTrue(earlier.delete());
        }
    }

    @Test
    public void whenNoFreeNameIsFoundTheCaptureRejectsAndTouchesNothing() throws Exception {
        File earlier = earlierPicture("deadbeef");
        StillImageProcessor.Io stuck = new StillImageProcessor.Io() {
            @Override
            String newId(int length) {
                return "deadbeef";
            }
        };

        StillPipeline.Outcome outcome = StillPipeline.run(
            new StillImageProcessor(directory, stuck).newJob(wholeFrame(90, false), request(85, 0, 0, true, true)),
            () -> true
        );

        assertEquals("failed to take picture: IOException: no free picture file name was found", outcome.error);
        assertNull(outcome.value);
        assertEquals(1, files().length);
        assertTrue(Arrays.equals(untaggedQuadrants, SessionRig.readFile(earlier)));
    }

    /** The temporary file of a base64 result is reserved the same way. */
    @Test
    public void aTemporaryNameThatIsTakenIsNotWrittenToEither() throws Exception {
        File foreign = new File(directory, StillImageProcessor.TEMPORARY_PREFIX + "0123456789abcdef" + StillImageProcessor.SUFFIX);
        FileOutputStream out = new FileOutputStream(foreign);
        out.write(untaggedQuadrants);
        out.close();
        ForcedIds io = new ForcedIds("0123456789abcdef");

        String value = new StillImageProcessor(directory, io).newJob(wholeFrame(90, false), request(85, 0, 0, true, false)).produce();

        assertNotNull(value);
        assertEquals(2, io.asked);
        assertEquals("the job's own temporary file is gone, the other one is not", 1, files().length);
        assertTrue(Arrays.equals(untaggedQuadrants, SessionRig.readFile(foreign)));
    }

    /**
     * A job that is discarded while it is writing - its capture was aborted - leaves nothing: what
     * it had written is removed at once, and what it writes afterwards is removed when it notices.
     */
    @Test
    public void aJobDiscardedWhileItWritesLeavesNothingBehind() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            final Job[] running = new Job[1];
            StillImageProcessor.Io discardingMidWrite = new StillImageProcessor.Io() {
                @Override
                void writeJpeg(Bitmap bitmap, int quality, File target) throws IOException {
                    running[0].discard();
                    assertTrue("the file stays with the thread that is writing it", target.exists());
                    super.writeJpeg(bitmap, quality, target);
                }

                @Override
                void writeBytes(byte[] bytes, File target) throws IOException {
                    running[0].discard();
                    assertTrue("the file stays with the thread that is writing it", target.exists());
                    super.writeBytes(bytes, target);
                }
            };
            running[0] = new StillImageProcessor(directory, discardingMidWrite).newJob(
                wholeFrame(90, false),
                request(85, 0, 0, exifPreserving, true)
            );

            StillPipeline.Outcome outcome = StillPipeline.run(running[0], () -> true);

            assertNull("exifPreserving=" + exifPreserving, outcome.value);
            assertEquals("failed to take picture: IOException: the capture was aborted", outcome.error);
            assertEquals("exifPreserving=" + exifPreserving + " left " + Arrays.toString(files()), 0, files().length);
            assertNull(running[0].ownedFile());
        }
    }

    // ------------------------------------------------------------------ ownership of a file ends exactly once

    private static final String REUSED = "0a0b0c0d";

    private File named(String id) {
        return new File(directory, StillImageProcessor.RESULT_PREFIX + id + StillImageProcessor.SUFFIX);
    }

    /** A picture of a size no other request in these tests produces, so that it can be told apart by its content. */
    private static Request laterRequest(boolean exifPreserving) {
        return request(85, 640, 360, exifPreserving, true);
    }

    private static void assertIsTheLaterPicture(String label, File file, boolean exifPreserving) throws IOException {
        assertTrue(label + ": the later picture exists", file.isFile());
        SessionRig.Picture picture = SessionRig.read(file.getAbsolutePath(), true);
        assertEquals(
            label + ": it is the later capture's picture, complete",
            "640x360",
            picture.displayedWidth() + "x" + picture.displayedHeight()
        );
        assertEquals(label, exifPreserving, picture.hasExif);
    }

    /**
     * A finished picture is waiting to be delivered when its capture is cancelled: the file goes
     * and its name is free. A later capture draws the same id and writes its own picture under that
     * name. Clean-up of the first capture that is still on its way - a second discard - must not
     * remove the later picture.
     */
    @Test
    public void aStaleDiscardAfterTheNameWasReusedLeavesTheLaterPictureAlone() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            String label = "exifPreserving=" + exifPreserving;
            Job first = new StillImageProcessor(directory, new ForcedIds(REUSED)).newJob(
                wholeFrame(90, false),
                request(85, 0, 0, exifPreserving, true)
            );
            assertEquals(label, named(REUSED).getAbsolutePath(), first.produce());
            assertTrue(named(REUSED).isFile());

            first.discard();
            assertFalse(label + ": the undelivered picture is removed", named(REUSED).exists());
            assertNull(first.ownedFile());

            Job later = new StillImageProcessor(directory, new ForcedIds(REUSED)).newJob(
                wholeFrame(0, false),
                laterRequest(exifPreserving)
            );
            assertEquals(label + ": the same name again", named(REUSED).getAbsolutePath(), later.produce());

            first.discard();
            first.discard();

            assertIsTheLaterPicture(label, named(REUSED), exifPreserving);
            assertEquals(named(REUSED), later.ownedFile());
            assertEquals(label, 1, files().length);
            later.discard();
            assertEquals(0, files().length);
        }
    }

    /**
     * A capture is cancelled while its thread is in the middle of writing. If its name were given
     * up at that moment, a later capture could reserve it, and the first thread - still writing -
     * would write over the later picture and then remove it. So the name stays taken: the later
     * capture, offered the same id, takes another one, and its picture is whole when the first
     * thread has finished and let go.
     */
    @Test
    public void aJobCancelledWhileItWritesKeepsItsNameSoThatALaterPictureIsNeverWrittenOver() throws Exception {
        for (final boolean exifPreserving : new boolean[] { true, false }) {
            final String label = "exifPreserving=" + exifPreserving;
            final Job[] first = new Job[1];
            final File[] laterFile = new File[1];
            ForcedIds interrupted = new ForcedIds(REUSED) {
                private void whileTheWriteIsInterrupted(File target) throws IOException {
                    first[0].discard();
                    assertTrue(label + ": the file stays with the thread that is writing it", target.exists());
                    assertEquals(named(REUSED), target);
                    // A later capture runs to completion right now and is offered the same id first.
                    ForcedIds laterIds = new ForcedIds(REUSED, "0e0f0a0b");
                    try {
                        laterFile[0] = new File(
                            new StillImageProcessor(directory, laterIds)
                                .newJob(wholeFrame(0, false), laterRequest(exifPreserving))
                                .produce()
                        );
                    } catch (Exception exception) {
                        throw new AssertionError(exception);
                    }
                    assertEquals(label + ": the taken id was offered, another was drawn", 2, laterIds.asked);
                }

                @Override
                void writeJpeg(Bitmap bitmap, int quality, File target) throws IOException {
                    whileTheWriteIsInterrupted(target);
                    super.writeJpeg(bitmap, quality, target);
                }

                @Override
                void writeBytes(byte[] bytes, File target) throws IOException {
                    whileTheWriteIsInterrupted(target);
                    super.writeBytes(bytes, target);
                }
            };
            first[0] = new StillImageProcessor(directory, interrupted).newJob(
                wholeFrame(90, false),
                request(85, 0, 0, exifPreserving, true)
            );

            StillPipeline.Outcome outcome = StillPipeline.run(first[0], () -> true);

            assertNull(label, outcome.value);
            assertEquals(label, "failed to take picture: IOException: the capture was aborted", outcome.error);
            assertEquals(label + ": the later picture has its own name", named("0e0f0a0b"), laterFile[0]);
            assertFalse(label + ": the interrupted picture is gone", named(REUSED).exists());
            assertIsTheLaterPicture(label, laterFile[0], exifPreserving);

            // The name is free now. A third capture takes it, and stale clean-up of the first leaves it alone.
            Job third = new StillImageProcessor(directory, new ForcedIds(REUSED)).newJob(
                wholeFrame(0, false),
                laterRequest(exifPreserving)
            );
            assertEquals(named(REUSED).getAbsolutePath(), third.produce());
            first[0].discard();
            first[0].discard();
            assertIsTheLaterPicture(label + ", third", named(REUSED), exifPreserving);
            assertIsTheLaterPicture(label + ", second", laterFile[0], exifPreserving);

            assertTrue(named(REUSED).delete());
            assertTrue(laterFile[0].delete());
        }
    }

    /** Once a picture has been delivered it is the caller's; a discard of its job afterwards removes nothing. */
    @Test
    public void aDeliveredPictureIsNotRemovedByADiscardThatComesLater() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            Job job = processor.newJob(wholeFrame(90, false), request(85, 0, 0, exifPreserving, true));
            File result = new File(job.produce());
            byte[] delivered = SessionRig.readFile(result);

            job.handOver();
            assertNull("the job owns nothing any more", job.ownedFile());
            job.discard();
            job.discard();

            assertTrue(result.isFile());
            assertTrue(Arrays.equals(delivered, SessionRig.readFile(result)));
            assertTrue(result.delete());
        }
    }

    @Test
    public void aFailureToWriteThePictureRejectsAndLeavesNoPartialFile() throws Exception {
        StillImageProcessor.Io failing = new StillImageProcessor.Io() {
            @Override
            void writeJpeg(Bitmap bitmap, int quality, File target) throws IOException {
                FileOutputStream out = new FileOutputStream(target);
                out.write(new byte[] { (byte) 0xFF, (byte) 0xD8, 0x00 });
                out.close();
                throw new IOException("No space left on device");
            }

            @Override
            void writeBytes(byte[] bytes, File target) throws IOException {
                FileOutputStream out = new FileOutputStream(target);
                out.write(bytes, 0, 16);
                out.close();
                throw new IOException("No space left on device");
            }
        };
        StillImageProcessor failingProcessor = new StillImageProcessor(directory, failing);

        for (boolean exifPreserving : new boolean[] { true, false }) {
            StillPipeline.Outcome outcome = StillPipeline.run(
                failingProcessor.newJob(wholeFrame(90, false), request(85, 0, 0, exifPreserving, true)),
                () -> true
            );
            assertEquals("failed to take picture: IOException: No space left on device", outcome.error);
            assertNull(outcome.value);
            assertEquals("exifPreserving=" + exifPreserving + " left " + Arrays.toString(files()), 0, files().length);
        }
    }

    @Test
    public void aFailureToWriteTheMetadataRejectsInsteadOfReturningAnUntaggedPicture() throws Exception {
        StillImageProcessor.Io failing = new StillImageProcessor.Io() {
            @Override
            void writeMetadata(byte[] sourceJpeg, File target, int exifOrientation, int width, int height) throws IOException {
                throw new IOException("saveAttributes failed");
            }
        };
        StillImageProcessor failingProcessor = new StillImageProcessor(directory, failing);

        for (boolean storeToFile : new boolean[] { false, true }) {
            StillPipeline.Outcome outcome = StillPipeline.run(
                failingProcessor.newJob(wholeFrame(90, false), request(85, 0, 0, true, storeToFile)),
                () -> true
            );
            assertEquals(StillPipeline.ERROR_METADATA, outcome.error);
            assertNull("no picture without its orientation", outcome.value);
            assertEquals(0, files().length);
        }
    }

    @Test
    public void aFailureToReadTheFileBackOrToBuildTheStringRejectsAndRemovesTheTemporaryFile() throws Exception {
        StillImageProcessor.Io unreadable = new StillImageProcessor.Io() {
            @Override
            byte[] readBytes(File file) throws IOException {
                throw new IOException("read failed");
            }
        };
        StillPipeline.Outcome readFailure = StillPipeline.run(
            new StillImageProcessor(directory, unreadable).newJob(wholeFrame(90, false), request(85, 0, 0, true, false)),
            () -> true
        );
        assertEquals("failed to take picture: IOException: read failed", readFailure.error);
        assertEquals(0, files().length);

        StillImageProcessor.Io tooLarge = new StillImageProcessor.Io() {
            @Override
            String toBase64(byte[] bytes) {
                throw new OutOfMemoryError("test");
            }
        };
        for (boolean exifPreserving : new boolean[] { true, false }) {
            StillPipeline.Outcome memory = StillPipeline.run(
                new StillImageProcessor(directory, tooLarge).newJob(wholeFrame(90, false), request(85, 0, 0, exifPreserving, false)),
                () -> true
            );
            assertEquals(StillPipeline.ERROR_OUT_OF_MEMORY, memory.error);
            assertEquals(0, files().length);
        }
    }

    @Test
    public void aCaptureAbortedWhileItsPictureIsProcessedLeavesNoFile() throws Exception {
        for (boolean exifPreserving : new boolean[] { true, false }) {
            for (boolean storeToFile : new boolean[] { false, true }) {
                final boolean[] active = { true };
                StillImageProcessor.Io abortingAtTheEnd = new StillImageProcessor.Io() {
                    @Override
                    void writeMetadata(byte[] sourceJpeg, File target, int exifOrientation, int width, int height) throws IOException {
                        super.writeMetadata(sourceJpeg, target, exifOrientation, width, height);
                        active[0] = false;
                    }

                    @Override
                    byte[] encodeJpeg(Bitmap bitmap, int quality) throws IOException {
                        byte[] encoded = super.encodeJpeg(bitmap, quality);
                        active[0] = false;
                        return encoded;
                    }
                };
                StillPipeline.Outcome outcome = StillPipeline.run(
                    new StillImageProcessor(directory, abortingAtTheEnd).newJob(
                        wholeFrame(90, false),
                        request(85, 0, 0, exifPreserving, storeToFile)
                    ),
                    () -> active[0]
                );
                String label = "exifPreserving=" + exifPreserving + " storeToFile=" + storeToFile;
                assertTrue(label, outcome.aborted);
                assertNull(label, outcome.value);
                assertEquals(label + " left " + Arrays.toString(files()), 0, files().length);
            }
        }
    }

    @Test
    public void onlyRecognisedTemporaryFilesAreRemovedAtStart() throws Exception {
        String[] names = {
            "cpcp_tmp_0123456789abcdef.jpg", // a temporary file of the plugin
            "cpcp_tmp_ab12.jpg", // also one
            "cpcp_capture_0a1b2c3d.jpg", // a result: kept
            "cpcp_tmp_XYZ.jpg", // not a name the plugin generates
            "cpcp_tmp_0123456789abcdef.jpg.bak",
            "other.jpg"
        };
        for (String name : names) {
            FileOutputStream out = new FileOutputStream(new File(directory, name));
            out.write(1);
            out.close();
        }

        assertEquals(2, StillImageProcessor.removeAbandonedTemporaryFiles(directory));

        Set<String> left = new HashSet<>(Arrays.asList(directory.list()));
        assertEquals(new HashSet<>(Arrays.asList(names[2], names[3], names[4], names[5])), left);
        assertEquals("nothing more to remove", 0, StillImageProcessor.removeAbandonedTemporaryFiles(directory));
        assertEquals(0, StillImageProcessor.removeAbandonedTemporaryFiles(new File(directory, "missing")));
    }

    // ------------------------------------------------------------------ helpers

    private static Source wholeFrame(int rotationDegrees, boolean front) {
        return new Source(quadrants, new Region(0, 0, SOURCE_WIDTH, SOURCE_HEIGHT), rotationDegrees, front);
    }

    private static Request request(int quality, int width, int height, boolean exifPreserving, boolean storeToFile) {
        return new Request(StillCaptureOptions.of(quality, width, height), exifPreserving, storeToFile);
    }

    /** Runs a base64 job and reads the result back from its bytes. */
    private SessionRig.Picture produce(Source source, Request request) throws Exception {
        String value = processor.newJob(source, request).produce();
        assertNotNull(value);
        return SessionRig.read(value, request.storeToFile);
    }

    /**
     * The corner colours of the output, clockwise from the top-left, for a frame turned clockwise
     * by {@code rotation}: every quarter turn moves each corner one place on. Mirroring then
     * exchanges left and right.
     */
    private static int[] expectedCorners(int rotation, boolean mirrored) {
        int quarters = rotation / 90;
        int[] turned = new int[4];
        for (int index = 0; index < 4; index++) {
            turned[(index + quarters) % 4] = CORNERS[index];
        }
        if (!mirrored) {
            return turned;
        }
        // TL <-> TR and BR <-> BL.
        return new int[] { turned[1], turned[0], turned[3], turned[2] };
    }

    private static void assertCorners(String label, SessionRig.Picture picture, int[] expected) {
        Bitmap bitmap = BitmapFactory.decodeByteArray(picture.bytes, 0, picture.bytes.length);
        assertNotNull(bitmap);
        assertCorners(label, bitmap, expected);
        bitmap.recycle();
    }

    private static void assertCorners(String label, Bitmap bitmap, int[] expected) {
        int insetX = bitmap.getWidth() / 10;
        int insetY = bitmap.getHeight() / 10;
        int[][] points = {
            { insetX, insetY },
            { bitmap.getWidth() - 1 - insetX, insetY },
            { bitmap.getWidth() - 1 - insetX, bitmap.getHeight() - 1 - insetY },
            { insetX, bitmap.getHeight() - 1 - insetY }
        };
        String[] names = { "top-left", "top-right", "bottom-right", "bottom-left" };
        for (int index = 0; index < 4; index++) {
            int actual = bitmap.getPixel(points[index][0], points[index][1]);
            assertTrue(
                label + ": " + names[index] + " is " + name(actual) + ", expected " + name(expected[index]),
                near(actual, expected[index])
            );
        }
    }

    /** The corners of the picture as a viewer shows it: after the turn its orientation tag asks for. */
    private static void assertDisplayedCorners(String label, SessionRig.Picture picture, int[] expected) {
        Bitmap shown = SessionRig.displayed(picture);
        assertCorners(label, shown, expected);
        shown.recycle();
    }

    private static boolean near(int actual, int expected) {
        return (
            Math.abs(Color.red(actual) - Color.red(expected)) <= 48 &&
            Math.abs(Color.green(actual) - Color.green(expected)) <= 48 &&
            Math.abs(Color.blue(actual) - Color.blue(expected)) <= 48
        );
    }

    private static String name(int color) {
        return "rgb(" + Color.red(color) + "," + Color.green(color) + "," + Color.blue(color) + ")";
    }

    private File[] files() {
        File[] files = directory.listFiles();
        return files != null ? files : new File[0];
    }

    private static void write(Bitmap bitmap, int quality, File file) throws IOException {
        FileOutputStream out = new FileOutputStream(file);
        try {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out));
        } finally {
            out.close();
        }
    }
}
