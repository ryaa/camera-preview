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
        assertTrue("the case a session answers by binding a larger still stream, when the camera has one", result.limitedByCrop);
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
        assertEquals("0x0", StillSizePolicy.StickyRequirement.describe(requirement.boxes()));

        assertTrue(requirement.raise(new int[] { 2000, 1052 }));
        assertFalse("a smaller request does not lower it", requirement.raise(new int[] { 640, 360 }));
        assertFalse("nor does the same one raise it", requirement.raise(new int[] { 2000, 1052 }));
        assertFalse("nor the same one the other way round", requirement.raise(new int[] { 1052, 2000 }));
        assertTrue(
            "a request of another shape that lies inside no kept one is kept next to it",
            requirement.raise(new int[] { 4000, 1000 })
        );
        assertFalse(requirement.raise(null));
        assertFalse(requirement.raise(new int[] { 0, 0 }));

        assertEquals(
            "the requests as they were made",
            "4000x1000+2000x1052",
            StillSizePolicy.StickyRequirement.describe(requirement.boxes())
        );
        assertFalse(requirement.isEmpty());
        // For display only: the longest of each edge.
        assertEquals(4000, requirement.getLongEdge());
        assertEquals(1052, requirement.getShortEdge());
    }

    @Test
    public void theRequestBoxDoesNotCareWhichWayRoundTheRequestWasGiven() {
        assertArrayEquals(new int[] { 4000, 3000 }, StillSizePolicy.requestBox(4000, 3000));
        assertArrayEquals(new int[] { 4000, 3000 }, StillSizePolicy.requestBox(3000, 4000));
        assertNull("one dimension alone is no request", StillSizePolicy.requestBox(4000, 0));
        assertNull(StillSizePolicy.requestBox(-1, 3000));
    }

    /**
     * The first version kept one box: the longest long edge and the longest short edge seen. Two
     * requests of different shapes then stood for a third that nobody had made - here 4000x2500,
     * which can use 3333x2500 of a 4:3 picture where the requests that were made use 2667x2000 at most.
     */
    @Test
    public void requestsOfDifferentShapesAreKeptAsTheyWereMadeNotAsOneBoxAroundThem() {
        StillSizePolicy.StickyRequirement requirement = new StillSizePolicy.StickyRequirement();
        assertTrue(requirement.raise(StillSizePolicy.requestBox(4000, 1000)));
        assertTrue(requirement.raise(StillSizePolicy.requestBox(2500, 2500)));
        assertEquals("4000x1000+2500x2500", StillSizePolicy.StickyRequirement.describe(requirement.boxes()));

        assertTrue(
            "3000x2000 lies inside neither request, only inside the box around them: it is a new request",
            requirement.raise(StillSizePolicy.requestBox(3000, 2000))
        );
        assertFalse("given the other way round it is the same request", requirement.raise(StillSizePolicy.requestBox(2000, 3000)));
        assertFalse("no request at all changes nothing", requirement.raise(StillSizePolicy.requestBox(0, 0)));
        assertEquals("4000x1000+3000x2000+2500x2500", StillSizePolicy.StickyRequirement.describe(requirement.boxes()));

        // A 4:3 crop of 2668x2001 serves each of the three in full; the box around them would not be served by it.
        for (int[] box : requirement.boxes()) {
            assertTrue(box[0] + "x" + box[1], StillSizePolicy.isCovered(2668, 2001, box[0], box[1]));
        }
        assertFalse(StillSizePolicy.isCovered(2668, 2001, requirement.getLongEdge(), requirement.getShortEdge()));
        assertArrayEquals(new int[] { 3333, 2500 }, StillSizePolicy.requiredCrop(2668, 2001, 4000, 2500));
    }

    @Test
    public void aBoxInsideAnotherIsNotKeptAndABoxAroundOthersReplacesThem() {
        StillSizePolicy.StickyRequirement requirement = new StillSizePolicy.StickyRequirement();
        assertTrue(requirement.raise(new int[] { 3000, 1350 }));
        assertTrue(requirement.raise(new int[] { 2100, 2100 }));
        assertFalse("inside 3000x1350", requirement.raise(new int[] { 2000, 1350 }));
        assertFalse("inside 2100x2100", requirement.raise(new int[] { 2100, 1400 }));
        assertTrue(StillSizePolicy.StickyRequirement.contains(requirement.boxes(), new int[] { 1350, 3000 }));
        assertFalse(StillSizePolicy.StickyRequirement.contains(requirement.boxes(), new int[] { 3000, 2100 }));
        assertFalse(StillSizePolicy.StickyRequirement.contains(new int[0][], new int[] { 1, 1 }));

        assertTrue("a request that holds both replaces both", requirement.raise(new int[] { 4000, 3000 }));
        assertEquals("4000x3000", StillSizePolicy.StickyRequirement.describe(requirement.boxes()));
        assertFalse(requirement.raise(new int[] { 3000, 1350 }));
        assertFalse(requirement.raise(new int[] { 2100, 2100 }));
    }

    @Test
    public void theSetOfRequestsIsBoundedAndWhatReplacesTwoOfThemHoldsBoth() {
        StillSizePolicy.StickyRequirement requirement = new StillSizePolicy.StickyRequirement();
        int[][] made = { { 8000, 500 }, { 6000, 1000 }, { 4000, 2000 }, { 3000, 2500 }, { 2900, 2600 }, { 2800, 2800 }, { 7000, 600 } };
        for (int[] box : made) {
            requirement.raise(box);
            assertTrue(
                "never more than " + StillSizePolicy.StickyRequirement.MAX_BOXES + " after " + box[0] + "x" + box[1],
                requirement.boxes().length <= StillSizePolicy.StickyRequirement.MAX_BOXES
            );
        }
        int[][] kept = requirement.boxes();
        for (int[] box : made) {
            assertTrue(box[0] + "x" + box[1] + " is still held by what is kept", StillSizePolicy.StickyRequirement.contains(kept, box));
        }
        for (int index = 0; index + 1 < kept.length; index++) {
            assertTrue("longest long edge first", kept[index][0] > kept[index + 1][0]);
            assertTrue("and no box inside another", kept[index][1] < kept[index + 1][1]);
        }
        // Each time a fifth box came, the two neighbours with the smallest common box were replaced
        // by it: 3000x2500 and 2900x2600 by 3000x2600, then 8000x500 and 6000x1000 by 8000x1000.
        assertEquals("8000x1000+4000x2000+3000x2600+2800x2800", StillSizePolicy.StickyRequirement.describe(kept));
        // Repeats change nothing, whatever was merged.
        for (int[] box : made) {
            assertFalse(requirement.raise(box));
        }
        // What is handed out is a copy.
        kept[0][0] = 1;
        assertEquals(8000, requirement.getLongEdge());
    }

    @Test
    public void afterAnUpgradeTheDefaultPathStillStaysUnderTheCeilingAndTheRequestPathUsesTheLargerCrop() {
        // The visible part of a 4032x3024 stream for a tall rectangle, upright: 2121 x 4032.
        StillSizePolicy.Result byDefault = StillSizePolicy.compute(2121, 4032, 0, 0);
        assertEquals(StillSizePolicy.Path.DEFAULT, byDefault.path);
        assertTrue("strictly below 2 097 152 pixels: " + byDefault, byDefault.pixels() < StillSizePolicy.DEFAULT_PIXEL_BUDGET);
        assertEquals("the shape of the crop is kept to a pixel", 2121.0 / 4032.0, (double) byDefault.width / byDefault.height, 0.001);
        assertEquals(
            "one dimension alone is still no request",
            byDefault.toString(),
            StillSizePolicy.compute(2121, 4032, 4000, 0).toString()
        );

        StillSizePolicy.Result requested = StillSizePolicy.compute(2121, 4032, 4000, 3000);
        assertEquals(StillSizePolicy.Path.REQUEST, requested.path);
        assertSize(2104, 4000, requested);
        assertFalse("the larger stream serves the request in full", requested.limitedByCrop);
        assertTrue("and no ceiling applies to an explicit request", requested.pixels() > StillSizePolicy.DEFAULT_PIXEL_BUDGET);

        StillSizePolicy.Result beyondTheCamera = StillSizePolicy.compute(2121, 4032, 8000, 6000);
        assertSize(2121, 4032, beyondTheCamera);
        assertTrue("what the camera cannot supply is reported, never invented", beyondTheCamera.limitedByCrop);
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
