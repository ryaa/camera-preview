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
         * returned. While the on-demand still-stream upgrade does not exist (stage 2 of the
         * migration) this is the "capped" case that is logged.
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
     * <p>This is what the on-demand still-stream upgrade of stage 3 selects a stream for. In stage 2
     * it only decides whether a request is reported as capped.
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
     * The largest explicit request a session has seen, as {@code {longEdge, shortEdge}} of the crop
     * it needs. It only grows: a smaller later request does not lower it, because the session never
     * downgrades its still stream.
     */
    static final class StickyRequirement {

        private int longEdge;
        private int shortEdge;

        /** @return true when {@code required} raised the requirement */
        synchronized boolean raise(int[] required) {
            if (required == null) {
                return false;
            }
            boolean raised = false;
            if (required[0] > longEdge) {
                longEdge = required[0];
                raised = true;
            }
            if (required[1] > shortEdge) {
                shortEdge = required[1];
                raised = true;
            }
            return raised;
        }

        synchronized boolean isEmpty() {
            return longEdge == 0 && shortEdge == 0;
        }

        synchronized int getLongEdge() {
            return longEdge;
        }

        synchronized int getShortEdge() {
            return shortEdge;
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
