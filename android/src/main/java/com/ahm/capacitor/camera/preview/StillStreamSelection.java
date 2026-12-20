package com.ahm.capacitor.camera.preview;

import java.util.ArrayList;
import java.util.List;

/**
 * Framework-free order of preference among the still-stream sizes a camera offers.
 *
 * <p>A preview session binds one still stream and keeps it. Which size that is follows two rules:
 *
 * <ul>
 *   <li><b>No explicit size has been asked for that the stream could not serve.</b> Sizes with fewer
 *       than {@link StillSizePolicy#DEFAULT_PIXEL_BUDGET} pixels come first, in the order the
 *       camera library arranged them (nearest to about two megapixels from below, in the aspect
 *       family of the preview rectangle); larger sizes stay at the end, so a camera without a small
 *       size still binds.
 *   <li><b>A capture asked for both dimensions and needs more pixels than that.</b> The requirement
 *       is the requests of that kind the session has seen, each as a box of a longer and a shorter
 *       edge ({@link StillSizePolicy.StickyRequirement}). The smallest size whose usable part - what
 *       it can contribute to the part the preview rectangle shows - holds every pixel that each of
 *       those requests can use comes first; larger suitable sizes follow, smallest first. When no
 *       size is suitable, the size with the largest usable part comes first: the most this camera
 *       can give, and - all usable parts having the rectangle's shape - the one that serves most
 *       of the requests in full.
 * </ul>
 *
 * <p>"Smallest" and "largest" are pixel counts. Sizes that compare equal keep the order they were
 * given in, so the aspect family of the rectangle still breaks ties.
 *
 * <p><b>What a size is counted for.</b> The picture shows what the preview shows, and the preview
 * stream has the aspect of the rectangle's family (16:9 or 4:3). The camera library gives every
 * stream of a session the same visible region of the sensor, so a still size of another shape
 * cannot contribute the part of its frame that the preview stream does not see: a 4:3 size next to
 * a 16:9 preview contributes its 16:9 middle, at its own pixel density, and nothing more. A size is
 * therefore counted for the largest rectangle of the family's shape inside it
 * ({@link #usablePart}). For a size of the family's own shape that is the whole size and the count
 * is exact. For any other size it is exact when the preview stream sees less than that size does,
 * and too small - never too large - when it sees more. A rebind decided on this count therefore
 * never ends with fewer pixels than were expected of it ({@link #wouldGiveMore}).
 *
 * <p>A size is {@code {width, height}} in the stream's own, unrotated coordinates.
 */
final class StillStreamSelection {

    private StillStreamSelection() {}

    /**
     * @param sizes the sizes on offer, in the order the camera library arranged them
     * @param rotationDegrees how far a frame of the stream is turned clockwise to be upright
     * @param rectangleWidth width of the preview rectangle, in any unit
     * @param rectangleHeight height of the preview rectangle, in the same unit
     * @param required the requests to serve, each {@code {longEdge, shortEdge}}; empty or null
     *        when there is none
     * @return the same sizes, most preferred first
     */
    static List<int[]> order(List<int[]> sizes, int rotationDegrees, int rectangleWidth, int rectangleHeight, int[][] required) {
        if (required == null || required.length == 0 || rectangleWidth < 1 || rectangleHeight < 1) {
            return underBudgetFirst(sizes);
        }

        List<int[]> suitable = new ArrayList<>();
        List<int[]> others = new ArrayList<>();
        for (int[] size : sizes) {
            if (servesAll(usablePart(size, rotationDegrees, rectangleWidth, rectangleHeight), required)) {
                suitable.add(size);
            } else {
                others.add(size);
            }
        }
        // Insertion sorts: the lists are short, and equal elements keep their order.
        sortByPixels(suitable, true, null);
        final int rotation = rotationDegrees;
        final int width = rectangleWidth;
        final int height = rectangleHeight;
        sortByPixels(others, false, (size) -> usablePart(size, rotation, width, height));

        List<int[]> ordered = new ArrayList<>(sizes.size());
        ordered.addAll(suitable);
        ordered.addAll(others);
        return ordered;
    }

    /** The order for one request, given as its two edges; none when either is below 1. */
    static List<int[]> order(
        List<int[]> sizes,
        int rotationDegrees,
        int rectangleWidth,
        int rectangleHeight,
        int requiredLongEdge,
        int requiredShortEdge
    ) {
        return order(sizes, rotationDegrees, rectangleWidth, rectangleHeight, oneBox(requiredLongEdge, requiredShortEdge));
    }

    private static int[][] oneBox(int longEdge, int shortEdge) {
        return longEdge < 1 || shortEdge < 1 ? new int[0][] : new int[][] { { longEdge, shortEdge } };
    }

    /** @return true when a visible part of {@code part} holds every pixel that each of the requests can use */
    static boolean servesAll(int[] part, int[][] required) {
        for (int[] box : required) {
            if (!StillSizePolicy.isCovered(part[0], part[1], box[0], box[1])) {
                return false;
            }
        }
        return true;
    }

    /** The rule of a session without a larger requirement: sizes under the default ceiling first. */
    static List<int[]> underBudgetFirst(List<int[]> sizes) {
        List<int[]> under = new ArrayList<>();
        List<int[]> over = new ArrayList<>();
        for (int[] size : sizes) {
            if (pixels(size) < StillSizePolicy.DEFAULT_PIXEL_BUDGET) {
                under.add(size);
            } else {
                over.add(size);
            }
        }
        under.addAll(over);
        return under;
    }

    /**
     * @return the part of a stream of {@code size} that the preview rectangle would show if that
     *         stream were the only one, as {@code {width, height}} in the stream's coordinates
     */
    static int[] visiblePart(int[] size, int rotationDegrees, int rectangleWidth, int rectangleHeight) {
        ImageTransform.Region crop = ImageTransform.fillCenterCrop(size[0], size[1], rotationDegrees, rectangleWidth, rectangleHeight);
        return new int[] { crop.width(), crop.height() };
    }

    /** The largest rectangle of the rectangle's stream family - 16:9 or 4:3 - inside {@code size}, centred. */
    static int[] familyPart(int[] size, int rectangleWidth, int rectangleHeight) {
        boolean wide = PreviewGeometry.isWideFamily(rectangleWidth, rectangleHeight);
        long across = wide ? 16 : 4;
        long down = wide ? 9 : 3;
        long width = size[0];
        long height = size[1];
        // Compare width / height with across / down by cross-multiplication.
        if (width * down > height * across) {
            width = Math.max(1L, (height * across) / down);
        } else if (width * down < height * across) {
            height = Math.max(1L, (width * down) / across);
        }
        return new int[] { (int) width, (int) height };
    }

    /**
     * @return the part of a stream of {@code size} that a session can count on for the preview
     *         rectangle next to a preview stream of the rectangle's family: the visible part of the
     *         family-shaped middle of the size. See the class comment
     */
    static int[] usablePart(int[] size, int rotationDegrees, int rectangleWidth, int rectangleHeight) {
        return visiblePart(familyPart(size, rectangleWidth, rectangleHeight), rotationDegrees, rectangleWidth, rectangleHeight);
    }

    /**
     * Decides whether binding again for a requirement is worth interrupting the preview for.
     *
     * <p>It is when the bind would choose another size than the one that is bound, and that size
     * can be counted on for more than the bound stream gives now: either it serves the requirement
     * in full, which the bound stream - the caller has checked - does not, or its usable part has
     * more pixels than the visible part the bound stream actually has.
     *
     * @param boundCropWidth width of the visible part the bound still stream reports
     * @param boundCropHeight height of that part
     */
    static boolean wouldGiveMore(
        List<int[]> sizes,
        int rotationDegrees,
        int rectangleWidth,
        int rectangleHeight,
        int[][] required,
        int boundWidth,
        int boundHeight,
        int boundCropWidth,
        int boundCropHeight
    ) {
        if (sizes == null || sizes.isEmpty() || required == null || required.length == 0) {
            return false;
        }
        int[] first = order(sizes, rotationDegrees, rectangleWidth, rectangleHeight, required).get(0);
        if (first[0] == boundWidth && first[1] == boundHeight) {
            return false;
        }
        int[] usable = usablePart(first, rotationDegrees, rectangleWidth, rectangleHeight);
        if (servesAll(usable, required)) {
            return true;
        }
        return pixels(usable) > (long) boundCropWidth * (long) boundCropHeight;
    }

    /** The same for one request, given as its two edges. */
    static boolean wouldGiveMore(
        List<int[]> sizes,
        int rotationDegrees,
        int rectangleWidth,
        int rectangleHeight,
        int requiredLongEdge,
        int requiredShortEdge,
        int boundWidth,
        int boundHeight,
        int boundCropWidth,
        int boundCropHeight
    ) {
        return wouldGiveMore(
            sizes,
            rotationDegrees,
            rectangleWidth,
            rectangleHeight,
            oneBox(requiredLongEdge, requiredShortEdge),
            boundWidth,
            boundHeight,
            boundCropWidth,
            boundCropHeight
        );
    }

    private interface Measure {
        int[] of(int[] size);
    }

    private static void sortByPixels(List<int[]> sizes, boolean ascending, Measure measure) {
        for (int index = 1; index < sizes.size(); index++) {
            int[] moving = sizes.get(index);
            long key = pixels(measure != null ? measure.of(moving) : moving);
            int position = index - 1;
            while (position >= 0) {
                long other = pixels(measure != null ? measure.of(sizes.get(position)) : sizes.get(position));
                boolean outOfOrder = ascending ? other > key : other < key;
                if (!outOfOrder) {
                    break;
                }
                sizes.set(position + 1, sizes.get(position));
                position--;
            }
            sizes.set(position + 1, moving);
        }
    }

    private static long pixels(int[] size) {
        return (long) size[0] * (long) size[1];
    }
}
