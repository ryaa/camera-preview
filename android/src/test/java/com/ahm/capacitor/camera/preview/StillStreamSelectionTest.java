package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

/**
 * Which still stream a session binds: under the default ceiling while nobody asked for more, and
 * the smallest stream that serves the largest explicit request once somebody has (SIZE-U04, the
 * stream side of the on-demand upgrade).
 */
public class StillStreamSelectionTest {

    private static List<int[]> sizes(int... flat) {
        List<int[]> list = new ArrayList<>();
        for (int index = 0; index < flat.length; index += 2) {
            list.add(new int[] { flat[index], flat[index + 1] });
        }
        return list;
    }

    private static String describe(List<int[]> sizes) {
        StringBuilder builder = new StringBuilder();
        for (int[] size : sizes) {
            builder.append(size[0]).append('x').append(size[1]).append(' ');
        }
        return builder.toString().trim();
    }

    /** A phone camera's JPEG sizes, as the camera library hands them over for a 16:9 rectangle: that family first. */
    private static List<int[]> phone() {
        return sizes(1920, 1080, 1280, 720, 3840, 2160, 1600, 1200, 1024, 768, 640, 480, 4032, 3024, 2592, 1944);
    }

    /** A tall rectangle (1080 x 2053) on a camera whose frames are turned by 90 degrees. */
    private static final int ROTATION = 90;
    private static final int RECTANGLE_WIDTH = 1080;
    private static final int RECTANGLE_HEIGHT = 2053;

    private static List<int[]> order(List<int[]> sizes, int requiredLong, int requiredShort) {
        return StillStreamSelection.order(sizes, ROTATION, RECTANGLE_WIDTH, RECTANGLE_HEIGHT, requiredLong, requiredShort);
    }

    // ------------------------------------------------------------------ no requirement

    @Test
    public void withoutARequirementSizesUnderTheCeilingComeFirstInTheGivenOrder() {
        List<int[]> ordered = order(phone(), 0, 0);

        assertEquals("1920x1080 1280x720 1600x1200 1024x768 640x480 3840x2160 4032x3024 2592x1944", describe(ordered));
    }

    @Test
    public void aCameraWithNoSizeUnderTheCeilingKeepsAllItsSizes() {
        List<int[]> ordered = order(sizes(4032, 3024, 3840, 2160), 0, 0);

        assertEquals("4032x3024 3840x2160", describe(ordered));
    }

    @Test
    public void theCeilingIsExclusive() {
        List<int[]> ordered = StillStreamSelection.underBudgetFirst(sizes(2048, 1024, 2047, 1024));

        assertEquals("exactly 2 097 152 pixels is not under it", "2047x1024 2048x1024", describe(ordered));
    }

    // ------------------------------------------------------------------ with a requirement

    @Test
    public void theVisiblePartOfAStreamIsItsCentreInTheShapeOfTheRectangle() {
        // 1920x1080 turned by 90: the tall rectangle uses the full width and 1010 of the 1080 lines.
        assertArrayEquals(new int[] { 1920, 1010 }, StillStreamSelection.visiblePart(new int[] { 1920, 1080 }, 90, 1080, 2053));
        assertArrayEquals(new int[] { 4032, 2121 }, StillStreamSelection.visiblePart(new int[] { 4032, 3024 }, 90, 1080, 2053));
        // Not turned: the same rectangle shows a narrow column.
        assertArrayEquals(new int[] { 568, 1080 }, StillStreamSelection.visiblePart(new int[] { 1920, 1080 }, 0, 1080, 2053));
    }

    @Test
    public void theSmallestSizeWhoseVisiblePartServesTheRequestComesFirst() {
        // 2400 x 2000 from a tall rectangle: the picture is 1262 x 2400, so the visible part has to
        // be at least 2400 long and 1262 short.
        List<int[]> ordered = order(phone(), 2400, 2000);

        assertArrayEquals(
            "2592x1944 shows 2592x1363: enough, with five megapixels, where 3840x2160 has eight",
            new int[] { 2592, 1944 },
            ordered.get(0)
        );
        assertEquals(
            "then the larger suitable sizes, smallest first; then the ones that are too small, the largest visible part first",
            "2592x1944 3840x2160 4032x3024 1920x1080 1600x1200 1280x720 1024x768 640x480",
            describe(ordered)
        );
    }

    @Test
    public void aLargerRequestMovesToTheNextSizeThatServesIt() {
        // 3000 x 2000 needs 3000 x 1578 of the tall rectangle: 2592x1944 is too short on its long edge.
        List<int[]> ordered = order(phone(), 3000, 2000);

        assertArrayEquals("3840x2160 shows 3840x2020", new int[] { 3840, 2160 }, ordered.get(0));
        assertArrayEquals(new int[] { 4032, 3024 }, ordered.get(1));
        assertArrayEquals("the best of the rest", new int[] { 2592, 1944 }, ordered.get(2));
    }

    @Test
    public void whenNoSizeServesTheRequestTheLargestVisiblePartComesFirst() {
        // 8000 x 6000: nothing on this camera holds that.
        List<int[]> ordered = order(phone(), 8000, 6000);

        assertArrayEquals(new int[] { 4032, 3024 }, ordered.get(0));
        assertArrayEquals(new int[] { 3840, 2160 }, ordered.get(1));
        assertArrayEquals(new int[] { 2592, 1944 }, ordered.get(2));
    }

    @Test
    public void aRequestTheDefaultStreamAlreadyServesKeepsASmallStreamFirst() {
        // 640 x 480 needs about 640 x 337 of a tall rectangle.
        List<int[]> ordered = order(phone(), 640, 480);

        assertArrayEquals("the smallest size that holds it", new int[] { 640, 480 }, ordered.get(0));
        assertArrayEquals("then the next larger", new int[] { 1024, 768 }, ordered.get(1));
    }

    @Test
    public void sizesWithTheSamePixelCountKeepTheGivenOrder() {
        // For a square rectangle 500x500 is counted for 375x375, 2000x1000 for 1000x1000 and
        // 1000x2000 for 750x750: all three serve 300 x 300, and the two larger ones have as many pixels.
        List<int[]> ordered = StillStreamSelection.order(sizes(2000, 1000, 1000, 2000, 500, 500), 0, 100, 100, 300, 300);

        assertEquals("500x500 2000x1000 1000x2000", describe(ordered));
        assertEquals(
            "and the same two in the order they were offered in",
            "500x500 1000x2000 2000x1000",
            describe(StillStreamSelection.order(sizes(1000, 2000, 2000, 1000, 500, 500), 0, 100, 100, 300, 300))
        );
    }

    @Test
    public void theOrderDependsOnTheRectangleBecauseTheVisiblePartDoes() {
        // A square rectangle sees 1080x1080 of 1920x1080 and 1944x1944 of 2592x1944.
        List<int[]> ordered = StillStreamSelection.order(phone(), 90, 500, 500, 1500, 1500);

        assertArrayEquals(
            "3840x2160 shows 2160x2160, 2592x1944 shows 1944x1944 with fewer pixels",
            new int[] { 2592, 1944 },
            ordered.get(0)
        );
    }

    @Test
    public void everySizeIsKeptExactlyOnce() {
        for (int[] requirement : new int[][] { { 0, 0 }, { 640, 480 }, { 2400, 2000 }, { 3000, 2000 }, { 8000, 6000 } }) {
            List<int[]> ordered = order(phone(), requirement[0], requirement[1]);
            assertEquals(phone().size(), ordered.size());
            for (int[] size : phone()) {
                int found = 0;
                for (int[] candidate : ordered) {
                    if (Arrays.equals(size, candidate)) {
                        found++;
                    }
                }
                assertEquals(size[0] + "x" + size[1] + " for " + requirement[0] + "x" + requirement[1], 1, found);
            }
        }
    }

    // ------------------------------------------------------------------ what a size is counted for

    @Test
    public void aSizeOfAnotherShapeIsCountedForItsMiddleInTheShapeOfThePreviewsFamily() {
        // A 16:9-family rectangle: a 4:3 size contributes its 16:9 middle.
        assertArrayEquals(new int[] { 1280, 720 }, StillStreamSelection.familyPart(new int[] { 1280, 960 }, 1080, 2053));
        assertArrayEquals(new int[] { 4032, 2268 }, StillStreamSelection.familyPart(new int[] { 4032, 3024 }, 2053, 1080));
        assertArrayEquals(
            "its own family: all of it",
            new int[] { 1920, 1080 },
            StillStreamSelection.familyPart(new int[] { 1920, 1080 }, 1080, 2053)
        );
        // A 4:3-family rectangle: a 16:9 size contributes its 4:3 middle.
        assertArrayEquals(new int[] { 960, 720 }, StillStreamSelection.familyPart(new int[] { 1280, 720 }, 600, 600));
        assertArrayEquals(new int[] { 1280, 960 }, StillStreamSelection.familyPart(new int[] { 1280, 960 }, 600, 600));
        // A size that is neither: the same rule.
        assertArrayEquals(new int[] { 352, 198 }, StillStreamSelection.familyPart(new int[] { 352, 288 }, 1080, 2053));
        assertArrayEquals(
            "a size padded to a multiple of sixteen",
            new int[] { 1920, 1080 },
            StillStreamSelection.familyPart(new int[] { 1920, 1088 }, 1080, 2053)
        );
    }

    /**
     * Measured on the API 36 emulator on 4 December 2026: a rectangle of 1032 x 600 (a little less
     * elongated than 16:9, so in the 16:9 family) on a camera turned by 90 degrees. Alone, the 4:3
     * size 1280x960 would show 558 x 960 of it. Bound next to the 16:9 preview stream it reported a
     * visible part of 418 x 720 - exactly what 1280x720 reports - and the picture did not grow.
     */
    @Test
    public void theUsablePartOfASizeIsWhatItShowsNextToAPreviewOfTheFamilyNotWhatItWouldShowAlone() {
        int[] alone = StillStreamSelection.visiblePart(new int[] { 1280, 960 }, 90, 1032, 600);
        int[] usable = StillStreamSelection.usablePart(new int[] { 1280, 960 }, 90, 1032, 600);
        int[] sameFamily = StillStreamSelection.usablePart(new int[] { 1280, 720 }, 90, 1032, 600);

        assertArrayEquals(new int[] { 558, 960 }, alone);
        assertArrayEquals("as measured", new int[] { 418, 720 }, usable);
        assertArrayEquals(usable, sameFamily);
    }

    @Test
    public void forASizeOfTheFamilysOwnShapeTheUsablePartIsTheVisiblePart() {
        for (int[] size : new int[][] { { 1920, 1080 }, { 1280, 720 }, { 3840, 2160 } }) {
            assertArrayEquals(
                StillStreamSelection.visiblePart(size, ROTATION, RECTANGLE_WIDTH, RECTANGLE_HEIGHT),
                StillStreamSelection.usablePart(size, ROTATION, RECTANGLE_WIDTH, RECTANGLE_HEIGHT)
            );
        }
        for (int[] size : new int[][] { { 1600, 1200 }, { 1280, 960 }, { 4032, 3024 } }) {
            assertArrayEquals(StillStreamSelection.visiblePart(size, 90, 500, 500), StillStreamSelection.usablePart(size, 90, 500, 500));
        }
    }

    // ------------------------------------------------------------------ a 16:9 size next to a 4:3 preview: what the order does today

    /** The largest centred part of an area that has the given shape. */
    private static double[] centred(double width, double height, double across, double down) {
        return width * down > height * across
            ? new double[] { (height * across) / down, height }
            : new double[] { width, (width * down) / across };
    }

    /**
     * The part of a 4000 x 3000 sensor picture that a preview stream and a still stream both see, in
     * the shape of the rectangle: what the camera library's view port gives every stream of a
     * session. A model of a camera that fills each stream from the middle of its sensor, as the
     * platform requires; what a camera really does is measured on it, not here.
     */
    private static String shared(int[] preview, int[] still, int rectangleWidth, int rectangleHeight) {
        double[] first = centred(4000, 3000, preview[0], preview[1]);
        double[] second = centred(4000, 3000, still[0], still[1]);
        double[] both = centred(Math.min(first[0], second[0]), Math.min(first[1], second[1]), rectangleWidth, rectangleHeight);
        return Math.round(both[0]) + "x" + Math.round(both[1]);
    }

    /**
     * Records what the order does; it is no statement that it should. The order counts what a size
     * can contribute and prefers the fewest pixels. It does not count what a size of another shape
     * takes from the other streams: next to a 4:3 preview a 16:9 still leaves only three quarters
     * of each direction, so the preview and every later picture show less of the scene.
     */
    @Test
    public void besideAFourByThreePreviewASixteenByNineSizeWithFewerPixelsComesFirstAndNarrowsWhatAllStreamsShow() {
        List<int[]> camera = sizes(1600, 1200, 640, 480, 4000, 3000, 1920, 1080, 3840, 2160);
        int[] preview = { 1600, 1200 };

        // 2400x1800 from a 4:3 rectangle: the 4:3 middle of 3840x2160 holds it, with 8.3 megapixels instead of 12.
        assertArrayEquals(new int[] { 2880, 2160 }, StillStreamSelection.usablePart(new int[] { 3840, 2160 }, 0, 400, 300));
        assertTrue(StillSizePolicy.isCovered(2880, 2160, 2400, 1800));
        assertEquals(
            "3840x2160 4000x3000 1600x1200 1920x1080 640x480",
            describe(StillStreamSelection.order(camera, 0, 400, 300, 2400, 1800))
        );
        assertArrayEquals("upright as well", new int[] { 3840, 2160 }, StillStreamSelection.order(camera, 90, 300, 400, 2400, 1800).get(0));
        assertTrue(StillStreamSelection.wouldGiveMore(camera, 0, 400, 300, 2400, 1800, 1600, 1200, 1600, 1200));

        // 2000x2000 from a square rectangle, which has a 4:3 preview too.
        assertFalse(PreviewGeometry.isWideFamily(500, 500));
        assertArrayEquals(new int[] { 2160, 2160 }, StillStreamSelection.usablePart(new int[] { 3840, 2160 }, 90, 500, 500));
        assertEquals(
            "3840x2160 4000x3000 1600x1200 1920x1080 640x480",
            describe(StillStreamSelection.order(camera, 90, 500, 500, 2000, 2000))
        );

        // What the streams of the session share before and after, on a sensor of 4000 x 3000.
        assertEquals("4000x3000", shared(preview, new int[] { 1600, 1200 }, 400, 300));
        assertEquals("4000x3000", shared(preview, new int[] { 4000, 3000 }, 400, 300));
        assertEquals("3000x2250", shared(preview, new int[] { 3840, 2160 }, 400, 300));
        assertEquals("3000x3000", shared(preview, new int[] { 4000, 3000 }, 500, 500));
        assertEquals("2250x2250", shared(preview, new int[] { 3840, 2160 }, 500, 500));
    }

    @Test
    public void aSmallerFourByThreeSizeThatServesTheRequestComesBeforeTheSixteenByNineSize() {
        // 3264x2448 has 7.99 megapixels, 3840x2160 8.29: the size of the preview's own shape comes first.
        List<int[]> camera = sizes(1600, 1200, 4000, 3000, 3264, 2448, 1920, 1080, 3840, 2160);
        assertArrayEquals(new int[] { 3264, 2448 }, StillStreamSelection.order(camera, 0, 400, 300, 2400, 1800).get(0));
        assertArrayEquals(new int[] { 3264, 2448 }, StillStreamSelection.order(camera, 90, 500, 500, 2000, 2000).get(0));
        assertEquals("4000x3000", shared(new int[] { 1600, 1200 }, new int[] { 3264, 2448 }, 400, 300));

        // It is the pixel count that decides, not the shape: 3456x2592 has 8.96 megapixels.
        List<int[]> larger = sizes(1600, 1200, 4000, 3000, 3456, 2592, 1920, 1080, 3840, 2160);
        assertEquals(
            "3840x2160 3456x2592 4000x3000 1600x1200 1920x1080",
            describe(StillStreamSelection.order(larger, 0, 400, 300, 2400, 1800))
        );
    }

    @Test
    public void besideASixteenByNinePreviewAFourByThreeSizeTakesNothingFromWhatTheStreamsShow() {
        // The other mixture. A 4:3 still sees at least what a 16:9 preview sees, in both directions.
        List<int[]> camera = sizes(1920, 1080, 1600, 1200, 4000, 3000);
        assertTrue(PreviewGeometry.isWideFamily(1600, 900));
        assertArrayEquals(new int[] { 4000, 3000 }, StillStreamSelection.order(camera, 0, 1600, 900, 2400, 1800).get(0));
        assertEquals("4000x2250", shared(new int[] { 1920, 1080 }, new int[] { 1920, 1080 }, 1600, 900));
        assertEquals("4000x2250", shared(new int[] { 1920, 1080 }, new int[] { 4000, 3000 }, 1600, 900));
    }

    // ------------------------------------------------------------------ is a rebind worth it?

    private static boolean wouldGiveMore(List<int[]> sizes, int requiredLong, int requiredShort, int[] bound) {
        int[] crop = StillStreamSelection.usablePart(bound, ROTATION, RECTANGLE_WIDTH, RECTANGLE_HEIGHT);
        return StillStreamSelection.wouldGiveMore(
            sizes,
            ROTATION,
            RECTANGLE_WIDTH,
            RECTANGLE_HEIGHT,
            requiredLong,
            requiredShort,
            bound[0],
            bound[1],
            crop[0],
            crop[1]
        );
    }

    @Test
    public void aRebindIsWorthItOnlyWhenAnotherSizeWouldBeChosenAndCanBeCountedOnForMore() {
        // Bound: the default stream. A large request would choose 2592x1944, which serves it.
        assertTrue(wouldGiveMore(phone(), 2400, 2000, new int[] { 1920, 1080 }));
        // Bound: that stream already. The same request changes nothing.
        assertFalse(wouldGiveMore(phone(), 2400, 2000, new int[] { 2592, 1944 }));
        // Bound: the largest there is. A request beyond the camera changes nothing either.
        assertFalse(wouldGiveMore(phone(), 8000, 6000, new int[] { 4032, 3024 }));
        // A request beyond the camera from a smaller stream: the largest usable part has more pixels.
        assertTrue(wouldGiveMore(phone(), 8000, 6000, new int[] { 2592, 1944 }));
    }

    @Test
    public void noRebindForASizeThatWouldBeChosenButCannotBeCountedOnForMoreThanIsThereNow() {
        // The emulator's camera and the rectangle of the measurement above: 1280x720 is bound and
        // shows 418 x 720. Nothing on offer can be counted on for more.
        List<int[]> emulator = sizes(1280, 720, 1280, 960, 640, 480, 320, 240, 352, 288);
        assertFalse(StillStreamSelection.wouldGiveMore(emulator, 90, 1032, 600, 8000, 6000, 1280, 720, 418, 720));

        // The order in which the camera library offers two sizes that count the same must not
        // decide: with 1280x960 offered first it would be "another size", and still give nothing more.
        List<int[]> otherOrder = sizes(1280, 960, 1280, 720, 640, 480);
        assertFalse(StillStreamSelection.wouldGiveMore(otherOrder, 90, 1032, 600, 8000, 6000, 1280, 720, 418, 720));

        // A bound stream that reports more than it was counted for - the count is a lower bound -
        // is not left for a size that is counted for less than that.
        assertFalse(StillStreamSelection.wouldGiveMore(sizes(1280, 720, 1280, 960), 90, 1032, 600, 8000, 6000, 1280, 960, 558, 960));
    }

    // ------------------------------------------------------------------ several requests of different shapes

    /** Four 4:3 sizes next to a 4:3 rectangle, nothing turned: the case in which the first version asked for too much. */
    private static List<int[]> fourByThree() {
        return sizes(1600, 1200, 1920, 1440, 2304, 1728, 3264, 2448);
    }

    private static int[] first(
        List<int[]> sizes,
        int rotationDegrees,
        int width,
        int height,
        StillSizePolicy.StickyRequirement requirement
    ) {
        return StillStreamSelection.order(sizes, rotationDegrees, width, height, requirement.boxes()).get(0);
    }

    /**
     * What the session does with a request, without the camera: nothing when the visible part of
     * the bound stream serves it or the bound stream was chosen for it; otherwise the request joins
     * the requirement, and a rebind follows when it would give more.
     *
     * @param bound {@code {width, height, requirement boxes it was chosen for}} of the bound stream; replaced on a rebind
     * @return true when the request led to a rebind
     */
    private static boolean capture(
        List<int[]> sizes,
        int rotation,
        int width,
        int height,
        StillSizePolicy.StickyRequirement requirement,
        Object[] bound,
        int requestWidth,
        int requestHeight
    ) {
        int[] size = (int[]) bound[0];
        int[][] chosenFor = (int[][]) bound[1];
        int[] crop = StillStreamSelection.usablePart(size, rotation, width, height);
        int[] box = StillSizePolicy.requestBox(requestWidth, requestHeight);
        if (StillSizePolicy.isCovered(crop[0], crop[1], requestWidth, requestHeight)) {
            return false;
        }
        if (StillSizePolicy.StickyRequirement.contains(chosenFor, box)) {
            return false;
        }
        requirement.raise(box);
        if (!StillStreamSelection.wouldGiveMore(sizes, rotation, width, height, requirement.boxes(), size[0], size[1], crop[0], crop[1])) {
            return false;
        }
        bound[0] = StillStreamSelection.order(sizes, rotation, width, height, requirement.boxes()).get(0);
        bound[1] = requirement.boxes();
        return true;
    }

    @Test
    public void twoRequestsOfDifferentShapesGetTheSmallestStreamThatServesBothNotOneForABoxAroundThem() {
        List<int[]> sizes = fourByThree();
        StillSizePolicy.StickyRequirement requirement = new StillSizePolicy.StickyRequirement();
        Object[] bound = { new int[] { 1600, 1200 }, new int[0][] };

        // 3000x1350 can use 1800x1350 of a 4:3 picture.
        assertArrayEquals(new int[] { 1800, 1350 }, StillSizePolicy.requiredCrop(1600, 1200, 3000, 1350));
        assertTrue(capture(sizes, 0, 400, 300, requirement, bound, 3000, 1350));
        assertArrayEquals("1920x1440 holds 1800x1350", new int[] { 1920, 1440 }, (int[]) bound[0]);

        // 2100x2100 can use 2100x1575: more than is bound, so the stream changes once more.
        assertArrayEquals(new int[] { 2100, 1575 }, StillSizePolicy.requiredCrop(1920, 1440, 2100, 2100));
        assertTrue(capture(sizes, 0, 400, 300, requirement, bound, 2100, 2100));
        assertArrayEquals("2304x1728 serves both requests", new int[] { 2304, 1728 }, (int[]) bound[0]);
        assertTrue(StillSizePolicy.isCovered(2304, 1728, 3000, 1350));
        assertTrue(StillSizePolicy.isCovered(2304, 1728, 2100, 2100));
        assertEquals("3000x1350+2100x2100", StillSizePolicy.StickyRequirement.describe(requirement.boxes()));

        // The box around the two - 3000x2100, which nobody asked for - is what the first version
        // chose a stream for: 3264x2448, twice the pixels.
        assertArrayEquals(new int[] { 3264, 2448 }, StillStreamSelection.order(sizes, 0, 400, 300, 3000, 2100).get(0));
        assertTrue(3264L * 2448L > 2L * 2304L * 1728L);

        // Repeats, in any order, bind nothing.
        assertFalse(capture(sizes, 0, 400, 300, requirement, bound, 3000, 1350));
        assertFalse(capture(sizes, 0, 400, 300, requirement, bound, 2100, 2100));
        assertFalse(capture(sizes, 0, 400, 300, requirement, bound, 1350, 3000));
        assertArrayEquals(new int[] { 2304, 1728 }, (int[]) bound[0]);
        assertEquals("3000x1350+2100x2100", StillSizePolicy.StickyRequirement.describe(requirement.boxes()));

        // A capture without dimensions on that stream stays under the ceiling.
        StillSizePolicy.Result byDefault = StillSizePolicy.compute(2304, 1728, 0, 0);
        assertTrue(byDefault.toString(), byDefault.pixels() < StillSizePolicy.DEFAULT_PIXEL_BUDGET);
    }

    @Test
    public void theSameTwoRequestsInTheOtherOrderEndOnTheSameStreamWithOneRebind() {
        List<int[]> sizes = fourByThree();
        StillSizePolicy.StickyRequirement requirement = new StillSizePolicy.StickyRequirement();
        Object[] bound = { new int[] { 1600, 1200 }, new int[0][] };

        assertTrue(capture(sizes, 0, 400, 300, requirement, bound, 2100, 2100));
        assertArrayEquals(new int[] { 2304, 1728 }, (int[]) bound[0]);
        assertFalse("what is bound serves 3000x1350 already: no rebind", capture(sizes, 0, 400, 300, requirement, bound, 3000, 1350));
        assertArrayEquals(new int[] { 2304, 1728 }, (int[]) bound[0]);
        assertEquals(
            "a request that was served is not part of the requirement",
            "2100x2100",
            StillSizePolicy.StickyRequirement.describe(requirement.boxes())
        );
    }

    @Test
    public void theRequestsAreFittedToTheRectangleAnewWhenItTurnsOrChangesShape() {
        List<int[]> sizes = fourByThree();
        StillSizePolicy.StickyRequirement requirement = new StillSizePolicy.StickyRequirement();
        requirement.raise(StillSizePolicy.requestBox(3000, 1350));
        requirement.raise(StillSizePolicy.requestBox(2100, 2100));

        // The device held upright: the frame is turned by 90 degrees, the rectangle is 3:4. Nothing changes.
        assertArrayEquals(new int[] { 2304, 1728 }, first(sizes, 90, 300, 400, requirement));
        assertArrayEquals(new int[] { 2304, 1728 }, first(sizes, 270, 300, 400, requirement));

        // A 16:9 rectangle sees the 16:9 middle of these sizes; 3000x1350 can use 2400x1350 of that
        // shape, which only the largest size has (3264x1836).
        assertArrayEquals(new int[] { 2400, 1350 }, StillSizePolicy.requiredCrop(1600, 900, 3000, 1350));
        assertArrayEquals(new int[] { 2304, 1296 }, StillStreamSelection.usablePart(new int[] { 2304, 1728 }, 0, 1600, 900));
        assertArrayEquals(new int[] { 3264, 2448 }, first(sizes, 0, 1600, 900, requirement));

        // A square rectangle sees a square: 2100x2100 can use all of it, 3000x1350 only 1350x1350.
        assertArrayEquals(new int[] { 1728, 1728 }, StillStreamSelection.usablePart(new int[] { 2304, 1728 }, 0, 500, 500));
        assertArrayEquals(
            "2448x2448 is the first square that holds 2100x2100",
            new int[] { 3264, 2448 },
            first(sizes, 0, 500, 500, requirement)
        );
        StillSizePolicy.StickyRequirement narrow = new StillSizePolicy.StickyRequirement();
        narrow.raise(StillSizePolicy.requestBox(3000, 1350));
        assertArrayEquals("alone, 3000x1350 needs 1350x1350 of a square", new int[] { 1920, 1440 }, first(sizes, 0, 500, 500, narrow));
    }

    @Test
    public void aCameraThatCannotServeEveryRequestGivesItsMostAndIsNotReboundAgain() {
        List<int[]> limited = sizes(1600, 1200, 1920, 1440);
        StillSizePolicy.StickyRequirement requirement = new StillSizePolicy.StickyRequirement();
        Object[] bound = { new int[] { 1600, 1200 }, new int[0][] };

        assertTrue(capture(limited, 0, 400, 300, requirement, bound, 3000, 1350));
        assertArrayEquals(new int[] { 1920, 1440 }, (int[]) bound[0]);
        assertFalse(
            "2100x2100 needs more than this camera has; nothing better to bind",
            capture(limited, 0, 400, 300, requirement, bound, 2100, 2100)
        );
        assertArrayEquals(new int[] { 1920, 1440 }, (int[]) bound[0]);
        assertEquals(
            "it is part of the requirement all the same",
            "3000x1350+2100x2100",
            StillSizePolicy.StickyRequirement.describe(requirement.boxes())
        );
        assertFalse(capture(limited, 0, 400, 300, requirement, bound, 2100, 2100));
        assertFalse(capture(limited, 0, 400, 300, requirement, bound, 3000, 1350));

        // With nothing that serves all, the size that gives most comes first.
        assertArrayEquals(new int[] { 1920, 1440 }, first(limited, 0, 400, 300, requirement));
        // What that stream returns keeps the framing and is not scaled up.
        StillSizePolicy.Result result = StillSizePolicy.compute(1920, 1440, 2100, 2100);
        assertEquals("1920x1440", result.width + "x" + result.height);
        assertTrue(result.limitedByCrop);
    }

    @Test
    public void aNewSessionHasNoRequirementAndChoosesUnderTheCeilingAgain() {
        List<int[]> sizes = fourByThree();
        StillSizePolicy.StickyRequirement afterStop = new StillSizePolicy.StickyRequirement();
        assertTrue(afterStop.isEmpty());
        assertEquals(
            "1600x1200 1920x1440 2304x1728 3264x2448",
            describe(StillStreamSelection.order(sizes, 0, 400, 300, afterStop.boxes()))
        );
        assertFalse(StillStreamSelection.wouldGiveMore(sizes, 0, 400, 300, afterStop.boxes(), 1600, 1200, 1600, 1200));
    }

    @Test
    public void aCameraWithOneStillSizeIsNeverReboundForARequest() {
        List<int[]> only = sizes(1920, 1080);

        assertFalse(wouldGiveMore(only, 8000, 6000, new int[] { 1920, 1080 }));
        assertFalse(
            "nor when the sizes are not known",
            StillStreamSelection.wouldGiveMore(null, 90, 1080, 2053, 8000, 6000, 1920, 1080, 1920, 1010)
        );
    }
}
