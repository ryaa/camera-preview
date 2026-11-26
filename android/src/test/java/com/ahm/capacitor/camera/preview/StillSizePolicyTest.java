package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.ahm.capacitor.camera.preview.StillSizePolicy.Path;
import com.ahm.capacitor.camera.preview.StillSizePolicy.Result;
import java.util.Random;
import org.junit.Test;

/** Dimensions of a still capture (design revision 3, B.3; SIZE-U01 to SIZE-U05). */
public class StillSizePolicyTest {

    private static final long CEILING = 2_097_151L;

    private static void assertSize(int width, int height, Result result) {
        assertEquals(width + "x" + height, result.width + "x" + result.height);
    }

    // ------------------------------------------------------------------ SIZE-U01: default path

    @Test
    public void aCropUnderTheCeilingIsReturnedUnscaled() {
        Result result = StillSizePolicy.compute(1010, 1920, 0, 0);

        assertEquals(Path.DEFAULT, result.path);
        assertSize(1010, 1920, result);
        assertEquals(1, result.sampleSize);
        assertFalse(result.limitedByCrop);
    }

    @Test
    public void aCropOverTheCeilingIsScaledToJustUnderItWithEachEdgeLessThanOnePixelShort() {
        int[][] crops = { { 3840, 2160 }, { 2160, 3840 }, { 4000, 3000 }, { 2019, 3840 }, { 4624, 2432 }, { 8000, 6000 } };
        for (int[] crop : crops) {
            Result result = StillSizePolicy.compute(crop[0], crop[1], 0, 0);
            String label = crop[0] + "x" + crop[1] + " -> " + result;

            assertTrue(label, result.pixels() <= CEILING);
            double scale = Math.sqrt((double) CEILING / ((double) crop[0] * crop[1]));
            assertTrue(label, crop[0] * scale - result.width >= 0 && crop[0] * scale - result.width < 1);
            assertTrue(label, crop[1] * scale - result.height >= 0 && crop[1] * scale - result.height < 1);
            assertTrue("never upscaled: " + label, result.width <= crop[0] && result.height <= crop[1]);
            assertTrue("fills the budget: " + label, result.pixels() > 0.99 * CEILING);
        }
    }

    @Test
    public void theUpgradedStreamExampleStaysUnderTheCeiling() {
        // The same rectangle from a 1920x1080 stream and from a 3840x2160 stream.
        assertSize(1010, 1920, StillSizePolicy.compute(1010, 1920, 0, 0));
        Result upgraded = StillSizePolicy.compute(2020, 3840, 0, 0);
        assertSize(1050, 1996, upgraded);
        assertTrue(upgraded.pixels() <= CEILING);
    }

    // ------------------------------------------------------------------ SIZE-U02: one, zero, negative

    @Test
    public void oneDimensionAloneZeroOrNegativeBehavesExactlyAsNone() {
        Result none = StillSizePolicy.compute(3000, 2048, 0, 0);
        int[][] requests = { { 640, 0 }, { 0, 480 }, { -1, -1 }, { 640, -1 }, { -640, 480 }, { 0, 0 }, { Integer.MIN_VALUE, 5 } };
        for (int[] request : requests) {
            Result result = StillSizePolicy.compute(3000, 2048, request[0], request[1]);
            assertEquals(request[0] + "," + request[1], Path.DEFAULT, result.path);
            assertSize(none.width, none.height, result);
            assertEquals(none.sampleSize, result.sampleSize);
            assertFalse(StillSizePolicy.hasRequest(request[0], request[1]));
        }
        assertTrue(StillSizePolicy.hasRequest(1, 1));
    }

    // ------------------------------------------------------------------ SIZE-U03: request path

    @Test
    public void aRequestFitsInsideWhicheverWayRoundItIsWritten() {
        Result landscape = StillSizePolicy.compute(1080, 1920, 640, 480);
        Result portrait = StillSizePolicy.compute(1080, 1920, 480, 640);

        assertEquals(Path.REQUEST, landscape.path);
        assertSize(360, 640, landscape);
        assertSize(360, 640, portrait);
        assertFalse(landscape.limitedByCrop);
    }

    @Test
    public void theExamplesOfTheDesignHold() {
        assertSize(1080, 1920, StillSizePolicy.compute(1080, 1920, 1920, 1080));
        assertSize(1080, 1920, StillSizePolicy.compute(1080, 1920, 1080, 1920));
        assertSize(563, 1000, StillSizePolicy.compute(1080, 1920, 1000, 1000));
        // The PR #339 rectangle from a 4:3 frame: the request has the crop's own shape.
        assertSize(2432, 4624, StillSizePolicy.compute(2432, 4624, 4624, 3468));
    }

    @Test
    public void aRequestWithTheCropsAspectIsMetExactly() {
        assertSize(540, 960, StillSizePolicy.compute(1080, 1920, 540, 960));
        assertSize(540, 960, StillSizePolicy.compute(1080, 1920, 960, 540));
        assertSize(1200, 1200, StillSizePolicy.compute(1200, 1200, 1200, 1200));
        assertSize(600, 600, StillSizePolicy.compute(1200, 1200, 600, 600));
    }

    @Test
    public void noEdgeEverExceedsItsRequestedEdgeAndNothingIsUpscaled() {
        Random random = new Random(20261121L);
        for (int index = 0; index < 200_000; index++) {
            int cropWidth = 1 + random.nextInt(6000);
            int cropHeight = 1 + random.nextInt(6000);
            int requestWidth = 1 + random.nextInt(8000);
            int requestHeight = 1 + random.nextInt(8000);

            Result result = StillSizePolicy.compute(cropWidth, cropHeight, requestWidth, requestHeight);
            String label = cropWidth + "x" + cropHeight + " for " + requestWidth + "x" + requestHeight + " -> " + result;

            assertTrue(label, Math.max(result.width, result.height) <= Math.max(requestWidth, requestHeight));
            assertTrue(label, Math.min(result.width, result.height) <= Math.min(requestWidth, requestHeight));
            assertTrue(label, result.width >= 1 && result.height >= 1);
            assertTrue(label, result.width <= cropWidth && result.height <= cropHeight);
        }
    }

    @Test
    public void theSampleSizeIsTheLargestPowerOfTwoThatDoesNotUndershoot() {
        assertEquals(1, StillSizePolicy.sampleSizeFor(1080, 1920, 1080, 1920));
        assertEquals(1, StillSizePolicy.sampleSizeFor(1080, 1920, 541, 961));
        assertEquals(2, StillSizePolicy.sampleSizeFor(1080, 1920, 540, 960));
        assertEquals(2, StillSizePolicy.sampleSizeFor(1080, 1920, 360, 640));
        assertEquals(4, StillSizePolicy.sampleSizeFor(1080, 1920, 270, 480));
        assertEquals(8, StillSizePolicy.sampleSizeFor(4000, 3000, 400, 300));
        assertEquals("the scarcer axis decides", 2, StillSizePolicy.sampleSizeFor(4000, 3000, 400, 1200));

        Random random = new Random(7L);
        for (int index = 0; index < 50_000; index++) {
            int cropWidth = 1 + random.nextInt(6000);
            int cropHeight = 1 + random.nextInt(6000);
            Result result = StillSizePolicy.compute(cropWidth, cropHeight, 1 + random.nextInt(3000), 1 + random.nextInt(3000));
            int sample = result.sampleSize;
            assertEquals("a power of two", 0, sample & (sample - 1));
            assertTrue("decoded width covers the output", cropWidth / sample >= result.width);
            assertTrue("decoded height covers the output", cropHeight / sample >= result.height);
            assertTrue(
                "and twice the sample would not",
                cropWidth / (sample * 2) < result.width || cropHeight / (sample * 2) < result.height
            );
        }
    }

    @Test
    public void aRequestLargerThanTheCropReturnsTheCropAndSaysSo() {
        Result result = StillSizePolicy.compute(1010, 1920, 4000, 3000);

        assertEquals(Path.REQUEST, result.path);
        assertSize(1010, 1920, result);
        assertTrue("this is the case stage 2 logs as capped", result.limitedByCrop);
        assertFalse(StillSizePolicy.compute(1010, 1920, 1920, 1010).limitedByCrop);
        assertTrue("no pixel budget applies to an explicit request", StillSizePolicy.compute(3000, 4000, 4000, 3000).pixels() > CEILING);
    }

    // ------------------------------------------------------------------ SIZE-U04: required stream

    @Test
    public void theRequiredCropIsTheLargestRectangleOfTheCropsShapeInsideTheRequest() {
        assertArrayEquals(new int[] { 640, 360 }, StillSizePolicy.requiredCrop(1080, 1920, 640, 480));
        assertArrayEquals(new int[] { 4000, 2104 }, StillSizePolicy.requiredCrop(1010, 1920, 4000, 3000));
        assertNull("no request, no requirement", StillSizePolicy.requiredCrop(1010, 1920, 0, 3000));
    }

    @Test
    public void aRequestIsCoveredWhenTheCropAlreadyHoldsEveryPixelItCanUse() {
        assertTrue(StillSizePolicy.isCovered(1080, 1920, 640, 480));
        assertTrue(StillSizePolicy.isCovered(1080, 1920, 1920, 1080));
        assertFalse(StillSizePolicy.isCovered(1010, 1920, 4000, 3000));
        assertFalse(StillSizePolicy.isCovered(1080, 1920, 1921, 1081));
        assertTrue("without a request there is nothing to cover", StillSizePolicy.isCovered(10, 10, 0, 0));
    }

    @Test
    public void theRequirementIsStickyAndOnlyGrows() {
        StillSizePolicy.StickyRequirement requirement = new StillSizePolicy.StickyRequirement();
        assertTrue(requirement.isEmpty());

        assertTrue(requirement.raise(new int[] { 2000, 1052 }));
        assertFalse("a smaller request does not lower it", requirement.raise(new int[] { 640, 360 }));
        assertFalse("nor does the same one raise it", requirement.raise(new int[] { 2000, 1052 }));
        assertTrue(requirement.raise(new int[] { 4000, 1000 }));
        assertFalse(requirement.raise(null));

        assertEquals(4000, requirement.getLongEdge());
        assertEquals("each edge keeps its own maximum", 1052, requirement.getShortEdge());
    }

    // ------------------------------------------------------------------ SIZE-U05: the ceiling boundary

    @Test
    public void theCeilingBoundaryCases() {
        assertSize(6223, 337, StillSizePolicy.compute(6223, 337, 0, 0));
        assertEquals(CEILING, StillSizePolicy.compute(6223, 337, 0, 0).pixels());
        assertSize(2047, 1023, StillSizePolicy.compute(2048, 1024, 0, 0));
        assertSize(2048, 1023, StillSizePolicy.compute(2049, 1024, 0, 0));
        assertSize(1752, 1196, StillSizePolicy.compute(3000, 2048, 0, 0));
        assertSize(1668, 1256, StillSizePolicy.compute(4080, 3072, 0, 0));
    }

    @Test
    public void theRoundingOfRevisionOneWouldHavePassedTheCeilingOnTheReviewersCounterExample() {
        double scale = Math.sqrt((double) CEILING / (3000.0 * 2048.0));
        long rounded = Math.round(3000 * scale) * Math.round(2048 * scale);

        assertEquals(2_098_341L, rounded);
        assertTrue(rounded > CEILING);
        assertEquals(2_095_392L, StillSizePolicy.compute(3000, 2048, 0, 0).pixels());
    }

    @Test
    public void aOnePixelWideCropGoesThroughTheGuard() {
        assertSize(1, 2_097_151, StillSizePolicy.compute(1, 3_000_000, 0, 0));
        assertSize(2_097_151, 1, StillSizePolicy.compute(3_000_000, 1, 0, 0));
        assertSize(1, 2_097_151, StillSizePolicy.compute(1, Integer.MAX_VALUE, 0, 0));
    }

    @Test
    public void noCropOfAGridEverExceedsTheCeilingAndTheGuardIsNeverNeededForRealShapes() {
        int checked = 0;
        for (int width = 600; width <= 9000; width += 37) {
            for (int height = 600; height <= 9000; height += 41) {
                checkDefault(width, height);
                checked++;
            }
        }
        assertTrue(checked > 40_000);
    }

    @Test
    public void everyCropWhosePixelCountIsNearTheBudgetStaysUnderIt() {
        for (int width = 600; width <= 3600; width++) {
            int height = (int) (StillSizePolicy.DEFAULT_PIXEL_BUDGET / width);
            for (int delta = -2; delta <= 2; delta++) {
                if (height + delta >= 1) {
                    checkDefault(width, height + delta);
                }
            }
        }
    }

    @Test
    public void aSeededRandomSweepNeverExceedsTheCeiling() {
        Random random = new Random(20261116L);
        for (int index = 0; index < 500_000; index++) {
            checkDefault(2 + random.nextInt(12_000), 2 + random.nextInt(12_000));
        }
    }

    /** Asserts the default path for one crop, including that the guard was not what kept it legal. */
    private static void checkDefault(int width, int height) {
        Result result = StillSizePolicy.compute(width, height, 0, 0);
        String label = width + "x" + height + " -> " + result;
        long cropPixels = (long) width * height;

        assertTrue(label, result.pixels() <= CEILING);
        assertTrue(label, result.width <= width && result.height <= height);
        if (cropPixels <= CEILING) {
            assertTrue("unscaled: " + label, result.width == width && result.height == height);
            return;
        }
        double scale = Math.sqrt((double) CEILING / (double) cropPixels);
        long floorWidth = (long) Math.floor(width * scale);
        long floorHeight = (long) Math.floor(height * scale);
        if (floorWidth >= 2 && floorHeight >= 2) {
            assertTrue("the guard was not needed: " + label, floorWidth * floorHeight <= CEILING);
            assertEquals(label, floorWidth, result.width);
            assertEquals(label, floorHeight, result.height);
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void anEmptyCropIsRefused() {
        StillSizePolicy.compute(0, 100, 0, 0);
    }
}
