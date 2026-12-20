package com.ahm.capacitor.camera.preview;

/**
 * Framework-free rule for the dimensions of a still capture.
 *
 * <p>The input is the <em>displayed</em> crop: the part of the camera frame that is visible in the
 * preview rectangle, turned upright. The output always has that crop's aspect, is never larger
 * than it, and is produced by one of two paths:
 *
 * <ul>
 *   <li><b>Default path</b> - no usable size arguments (neither given, only one, zero or negative).
 *       The output has fewer than {@link #DEFAULT_PIXEL_BUDGET} pixels, the ceiling the Camera1
 *       backend applied to its own default. A crop under the ceiling is returned unscaled; a larger
 *       one is scaled down with both edges rounded <em>down</em>, so the product cannot pass the
 *       ceiling.
 *   <li><b>Request path</b> - both {@code width} and {@code height} positive. The output fits
 *       inside the request, orientation-agnostic: its longer edge does not exceed the longer
 *       requested edge and its shorter edge does not exceed the shorter one. The framing of the
 *       preview is kept; nothing is distorted, padded or upscaled. No pixel budget applies.
 * </ul>
 *
 * <p>The ceiling is a property of the encoded output only. The source frame and the decoded crop
 * that exist before the output can be larger.
 */
final class StillSizePolicy {

    /** Camera1's own constant: a default capture has strictly fewer pixels than this. */
    static final long DEFAULT_PIXEL_BUDGET = 2048L * 1024L;

    /** The largest pixel count a default capture may have. */
    static final long MAX_DEFAULT_PIXELS = DEFAULT_PIXEL_BUDGET - 1;

    enum Path {
        DEFAULT,
        REQUEST
    }

    /** Output dimensions in displayed orientation, and how to decode towards them. */
    static final class Result {

        final Path path;
        final int width;
        final int height;
        /** Largest power of two that does not make the decoded crop smaller than the output. */
        final int sampleSize;
        /**
         * True when a request asked for more pixels than the crop holds, so the crop itself was
         * returned. The session answers such a request by binding a larger still stream first, when
         * the camera has one; what is still limited after that is what the camera cannot supply,
         * and is logged with the actual dimensions.
         */
        final boolean limitedByCrop;

        Result(Path path, int width, int height, int sampleSize, boolean limitedByCrop) {
            this.path = path;
            this.width = width;
            this.height = height;
            this.sampleSize = sampleSize;
            this.limitedByCrop = limitedByCrop;
        }

        long pixels() {
            return (long) width * (long) height;
        }

        @Override
        public String toString() {
            return path + " " + width + "x" + height + " sample=" + sampleSize + (limitedByCrop ? " limitedByCrop" : "");
        }
    }

    private StillSizePolicy() {}

    /** @return true only when both size arguments are positive; one alone means none. */
    static boolean hasRequest(int requestedWidth, int requestedHeight) {
        return requestedWidth > 0 && requestedHeight > 0;
    }

    /**
     * @param cropWidth displayed crop width, at least 1
     * @param cropHeight displayed crop height, at least 1
     * @param requestedWidth capture {@code width}; anything not positive means "not given"
     * @param requestedHeight capture {@code height}; anything not positive means "not given"
     */
    static Result compute(int cropWidth, int cropHeight, int requestedWidth, int requestedHeight) {
        if (cropWidth < 1 || cropHeight < 1) {
            throw new IllegalArgumentException("crop must be at least 1x1, was " + cropWidth + "x" + cropHeight);
        }
        if (hasRequest(requestedWidth, requestedHeight)) {
            return fitInside(cropWidth, cropHeight, requestedWidth, requestedHeight);
        }
        return underBudget(cropWidth, cropHeight);
    }

    private static Result underBudget(int cropWidth, int cropHeight) {
        long cropPixels = (long) cropWidth * (long) cropHeight;
        if (cropPixels <= MAX_DEFAULT_PIXELS) {
            return new Result(Path.DEFAULT, cropWidth, cropHeight, 1, false);
        }

        double scale = Math.sqrt((double) MAX_DEFAULT_PIXELS / (double) cropPixels);
        long width = Math.max(1L, (long) Math.floor(cropWidth * scale));
        long height = Math.max(1L, (long) Math.floor(cropHeight * scale));

        // Guard for the two ways the arithmetic above could still pass the ceiling: an edge clamped
        // up to 1 for a degenerate one-pixel-wide crop, and floating-point error. One step, no loop.
        if (width * height > MAX_DEFAULT_PIXELS) {
            if (width >= height) {
                width = Math.max(1L, MAX_DEFAULT_PIXELS / height);
            } else {
                height = Math.max(1L, MAX_DEFAULT_PIXELS / width);
            }
        }

        int outWidth = (int) Math.min(width, cropWidth);
        int outHeight = (int) Math.min(height, cropHeight);
        return new Result(Path.DEFAULT, outWidth, outHeight, sampleSizeFor(cropWidth, cropHeight, outWidth, outHeight), false);
    }

    private static Result fitInside(int cropWidth, int cropHeight, int requestedWidth, int requestedHeight) {
        long longRequest = Math.max(requestedWidth, requestedHeight);
        long shortRequest = Math.min(requestedWidth, requestedHeight);
        long longCrop = Math.max(cropWidth, cropHeight);
        long shortCrop = Math.min(cropWidth, cropHeight);

        double fit = Math.min((double) longRequest / (double) longCrop, (double) shortRequest / (double) shortCrop);
        boolean limitedByCrop = fit > 1.0;
        double scale = Math.min(1.0, fit);

        int width = clamp((int) Math.round(cropWidth * scale), 1, cropWidth);
        int height = clamp((int) Math.round(cropHeight * scale), 1, cropHeight);
        return new Result(Path.REQUEST, width, height, sampleSizeFor(cropWidth, cropHeight, width, height), limitedByCrop);
    }

    /**
     * The crop a request would need in order to be served without being limited by the bound still
     * stream: the largest rectangle with the crop's aspect that fits inside the request. Returned as
     * {@code {longEdge, shortEdge}}; null when there is no request.
     *
     * <p>A crop at least this large serves the request in full; see {@link #isCovered}.
     */
    static int[] requiredCrop(int cropWidth, int cropHeight, int requestedWidth, int requestedHeight) {
        if (!hasRequest(requestedWidth, requestedHeight)) {
            return null;
        }
        double longRequest = Math.max(requestedWidth, requestedHeight);
        double shortRequest = Math.min(requestedWidth, requestedHeight);
        double longCrop = Math.max(cropWidth, cropHeight);
        double shortCrop = Math.min(cropWidth, cropHeight);
        double fit = Math.min(longRequest / longCrop, shortRequest / shortCrop);
        int longEdge = Math.max(1, (int) Math.round(longCrop * fit));
        int shortEdge = Math.max(1, (int) Math.round(shortCrop * fit));
        return new int[] { longEdge, shortEdge };
    }

    /**
     * @return true when a crop of {@code cropWidth x cropHeight} already holds every pixel the
     *         request can use, so no larger still stream would change the output
     */
    static boolean isCovered(int cropWidth, int cropHeight, int requestedWidth, int requestedHeight) {
        int[] required = requiredCrop(cropWidth, cropHeight, requestedWidth, requestedHeight);
        if (required == null) {
            return true;
        }
        return Math.max(cropWidth, cropHeight) >= required[0] && Math.min(cropWidth, cropHeight) >= required[1];
    }

    /**
     * The request as a box that does not care which way round it was given:
     * {@code {longEdge, shortEdge}}; null when there is no request.
     */
    static int[] requestBox(int requestedWidth, int requestedHeight) {
        if (!hasRequest(requestedWidth, requestedHeight)) {
            return null;
        }
        return new int[] { Math.max(requestedWidth, requestedHeight), Math.min(requestedWidth, requestedHeight) };
    }

    /**
     * The explicit requests a session has seen that its still stream could not serve, each as a box
     * of {@code {longEdge, shortEdge}} ({@link #requestBox}). The still stream of every later bind
     * is chosen for all of them ({@link StillStreamSelection}).
     *
     * <p>What is kept is the boxes themselves, not one box around them. Two requests of different
     * shapes do not add up to a request for the longer edge of the one and the shorter edge of the
     * other - nobody asked for that, and a stream chosen for it can be far larger than either
     * request can use. How much of a box a picture can fill depends on the picture's shape, so the
     * boxes are fitted to the preview rectangle anew at every bind.
     *
     * <p>The set stays small. A box that lies inside another one adds nothing - whatever serves the
     * larger serves the smaller - and is not kept; so a repeat, or a smaller request, changes
     * nothing. At most {@link #MAX_BOXES} boxes are kept: beyond that the two neighbours whose
     * common box is the smallest are replaced by it, which keeps every promise made and may ask for
     * more than was asked for. That is the one case in which this class does what its first version
     * always did.
     *
     * <p>It only grows, and it ends with the session.
     */
    static final class StickyRequirement {

        /** More different shapes than this are not told apart. */
        static final int MAX_BOXES = 4;

        private static final int[][] NONE = new int[0][];

        /** No box inside another; longest long edge first, and so shortest short edge first. */
        private final java.util.ArrayList<int[]> boxes = new java.util.ArrayList<>();

        /** @return true when {@code required} changed the requirement: it lay inside no box kept so far */
        synchronized boolean raise(int[] required) {
            if (required == null || required[0] < 1 || required[1] < 1 || contains(boxes(), required)) {
                return false;
            }
            int[] added = { Math.max(required[0], required[1]), Math.min(required[0], required[1]) };
            for (int index = boxes.size() - 1; index >= 0; index--) {
                int[] kept = boxes.get(index);
                if (kept[0] <= added[0] && kept[1] <= added[1]) {
                    boxes.remove(index);
                }
            }
            int at = 0;
            while (at < boxes.size() && boxes.get(at)[0] > added[0]) {
                at++;
            }
            boxes.add(at, added);
            while (boxes.size() > MAX_BOXES) {
                mergeTheClosestNeighbours();
            }
            return true;
        }

        private void mergeTheClosestNeighbours() {
            int best = 0;
            long least = Long.MAX_VALUE;
            for (int index = 0; index + 1 < boxes.size(); index++) {
                // Neighbours in this order: the first has the longer long edge, the second the longer short edge.
                long pixels = (long) boxes.get(index)[0] * (long) boxes.get(index + 1)[1];
                if (pixels < least) {
                    least = pixels;
                    best = index;
                }
            }
            int[] common = { boxes.get(best)[0], boxes.get(best + 1)[1] };
            boxes.remove(best + 1);
            boxes.set(best, common);
        }

        synchronized boolean isEmpty() {
            return boxes.isEmpty();
        }

        /** @return a copy of the boxes, longest long edge first; empty when there is no requirement */
        synchronized int[][] boxes() {
            if (boxes.isEmpty()) {
                return NONE;
            }
            int[][] copy = new int[boxes.size()][];
            for (int index = 0; index < copy.length; index++) {
                copy[index] = boxes.get(index).clone();
            }
            return copy;
        }

        /** @return the longest long edge among the boxes, 0 when there is none. For display. */
        synchronized int getLongEdge() {
            return boxes.isEmpty() ? 0 : boxes.get(0)[0];
        }

        /** @return the longest short edge among the boxes, 0 when there is none. For display. */
        synchronized int getShortEdge() {
            return boxes.isEmpty() ? 0 : boxes.get(boxes.size() - 1)[1];
        }

        /** @return true when {@code box} lies inside one of {@code boxes}: what serves that one serves it */
        static boolean contains(int[][] boxes, int[] box) {
            if (boxes == null || box == null) {
                return false;
            }
            int longEdge = Math.max(box[0], box[1]);
            int shortEdge = Math.min(box[0], box[1]);
            for (int[] kept : boxes) {
                if (kept[0] >= longEdge && kept[1] >= shortEdge) {
                    return true;
                }
            }
            return false;
        }

        /** @return the boxes as text, {@code 3000x1350+2100x2100}; {@code 0x0} when there is none */
        static String describe(int[][] boxes) {
            if (boxes == null || boxes.length == 0) {
                return "0x0";
            }
            StringBuilder text = new StringBuilder();
            for (int[] box : boxes) {
                text.append(text.length() > 0 ? "+" : "").append(box[0]).append('x').append(box[1]);
            }
            return text.toString();
        }
    }

    /**
     * Largest power of two not above {@code min(cropWidth / width, cropHeight / height)}: the
     * decoder may skip that many pixels per output pixel without the decoded crop becoming smaller
     * than the output on either edge.
     */
    static int sampleSizeFor(int cropWidth, int cropHeight, int width, int height) {
        if (width < 1 || height < 1) {
            return 1;
        }
        int ratio = Math.min(cropWidth / width, cropHeight / height);
        int sample = 1;
        while (sample * 2 <= ratio) {
            sample *= 2;
        }
        return sample;
    }

    private static int clamp(int value, int low, int high) {
        return Math.max(low, Math.min(high, value));
    }
}
