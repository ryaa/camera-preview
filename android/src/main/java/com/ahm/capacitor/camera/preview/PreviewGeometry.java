package com.ahm.capacitor.camera.preview;

/**
 * Framework-free geometry of the preview rectangle.
 *
 * <p>{@code x}, {@code y}, {@code width}, {@code height} and {@code paddingBottom} of {@code start()}
 * are integers in density-independent pixels, which equal CSS pixels of the WebView, measured from
 * the top-left corner of the WebView's parent. A physical pixel value is {@code (int) (dp * density)}
 * - the truncation the plugin has always used. Logical sizes are never handed to the camera as
 * buffer sizes: the rectangle only decides the shape of the view port.
 *
 * <p>The rectangle rule:
 *
 * <ul>
 *   <li>{@code width} omitted or 0: the parent's width minus the left offset;
 *   <li>{@code height} omitted or 0: the parent's height minus the top offset, minus
 *       {@code paddingBottom};
 *   <li>{@code height} given: {@code height} minus {@code paddingBottom}.
 * </ul>
 *
 * <p>After an orientation change the rule recorded for the Camera1 backend is kept as it is: the
 * rectangle keeps its origin and exchanges its sides when its own shape (portrait if taller than
 * wide, otherwise landscape) differs from the new orientation. This includes the known defect that
 * a wide rectangle comes back from a turn to landscape and back with its sides exchanged; changing
 * that is a separate geometry decision and deliberately not made here.
 */
final class PreviewGeometry {

    /** Aspect family of the still and analysis streams: long edge over short edge of the rectangle. */
    static final double WIDE_FAMILY_THRESHOLD = 1.70;

    /** The options of {@code start()} that describe the rectangle, in density-independent pixels. */
    static final class Request {

        final int x;
        final int y;
        /** 0 means "not given". */
        final int width;
        /** 0 means "not given". */
        final int height;
        final int paddingBottom;

        Request(int x, int y, int width, int height, int paddingBottom) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
            this.paddingBottom = paddingBottom;
        }
    }

    /**
     * How the container is laid out inside its parent, in physical pixels. A dimension is either a
     * fixed number of pixels or {@link #MATCH_PARENT}, in which case it follows the parent and the
     * margins decide where it ends.
     */
    static final class Layout {

        /** Same value as {@code ViewGroup.LayoutParams.MATCH_PARENT}. */
        static final int MATCH_PARENT = -1;

        final int left;
        final int top;
        final int width;
        final int height;
        /** Space kept free below a height that follows the parent; 0 for a fixed height. */
        final int bottomMargin;

        Layout(int left, int top, int width, int height, int bottomMargin) {
            this.left = left;
            this.top = top;
            this.width = width;
            this.height = height;
            this.bottomMargin = bottomMargin;
        }

        boolean widthFollowsParent() {
            return width == MATCH_PARENT;
        }

        boolean heightFollowsParent() {
            return height == MATCH_PARENT;
        }

        /** The width this layout resolves to inside a parent of the given width. */
        int resolvedWidth(int parentWidth) {
            return widthFollowsParent() ? Math.max(0, parentWidth - left) : width;
        }

        /** The height this layout resolves to inside a parent of the given height. */
        int resolvedHeight(int parentHeight) {
            return heightFollowsParent() ? Math.max(0, parentHeight - top - bottomMargin) : height;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Layout)) {
                return false;
            }
            Layout that = (Layout) other;
            return (
                left == that.left && top == that.top && width == that.width && height == that.height && bottomMargin == that.bottomMargin
            );
        }

        @Override
        public int hashCode() {
            return (((left * 31 + top) * 31 + width) * 31 + height) * 31 + bottomMargin;
        }

        @Override
        public String toString() {
            return (
                "Layout{left=" +
                left +
                ", top=" +
                top +
                ", width=" +
                (widthFollowsParent() ? "MATCH_PARENT" : String.valueOf(width)) +
                ", height=" +
                (heightFollowsParent() ? "MATCH_PARENT" : String.valueOf(height)) +
                ", bottomMargin=" +
                bottomMargin +
                "}"
            );
        }
    }

    private PreviewGeometry() {}

    /** The conversion the plugin has always used: multiply, then truncate toward zero. */
    static int dpToPx(int dp, float density) {
        return (int) (dp * density);
    }

    /** The layout of the container for the options of {@code start()}. */
    static Layout layoutFor(Request request, float density) {
        int left = dpToPx(request.x, density);
        int top = dpToPx(request.y, density);
        int padding = request.paddingBottom != 0 ? dpToPx(request.paddingBottom, density) : 0;

        int width = request.width != 0 ? dpToPx(request.width, density) : Layout.MATCH_PARENT;
        if (request.height != 0) {
            return new Layout(left, top, width, dpToPx(request.height, density) - padding, 0);
        }
        // paddingBottom without height: the rectangle ends that far above the parent's bottom edge.
        // The Camera1 backend ignored the padding in this case.
        return new Layout(left, top, width, Layout.MATCH_PARENT, padding);
    }

    /**
     * The layout after the display changed orientation, by the rule recorded for the Camera1
     * backend: the origin stays, and the measured sides are exchanged - and become fixed - when the
     * rectangle's own shape differs from the new orientation. A rectangle whose shape already
     * matches is returned unchanged, still following its parent where it did.
     *
     * @param current the layout before the change
     * @param measuredWidth the container's laid-out width before the change
     * @param measuredHeight the container's laid-out height before the change
     * @param portrait whether the new orientation is portrait
     */
    static Layout afterOrientationChange(Layout current, int measuredWidth, int measuredHeight, boolean portrait) {
        boolean shapeIsPortrait = measuredHeight > measuredWidth;
        if (shapeIsPortrait == portrait) {
            return current;
        }
        return new Layout(current.left, current.top, measuredHeight, measuredWidth, 0);
    }

    /**
     * @return true for the 16:9 stream family, false for 4:3. The rectangle's long edge over its
     *         short edge decides, so the answer does not depend on which way the device is held.
     */
    static boolean isWideFamily(int width, int height) {
        if (width < 1 || height < 1) {
            return false;
        }
        double longEdge = Math.max(width, height);
        double shortEdge = Math.min(width, height);
        return longEdge / shortEdge >= WIDE_FAMILY_THRESHOLD;
    }

    /** Converts a {@code Surface.ROTATION_*} constant (0 to 3) to degrees. They are not the same thing. */
    static int surfaceRotationToDegrees(int surfaceRotation) {
        switch (surfaceRotation) {
            case 0:
                return 0;
            case 1:
                return 90;
            case 2:
                return 180;
            case 3:
                return 270;
            default:
                throw new IllegalArgumentException("not a Surface.ROTATION_* constant: " + surfaceRotation);
        }
    }

    /**
     * How far a camera buffer must be turned clockwise to be upright on the display - the value
     * CameraX reports as a frame's rotation degrees.
     *
     * @param sensorOrientationDegrees the camera's fixed sensor orientation (0, 90, 180 or 270)
     * @param displayRotationDegrees the display rotation in degrees (not the {@code Surface} constant)
     * @param frontFacing whether the camera faces the user
     */
    static int relativeRotationDegrees(int sensorOrientationDegrees, int displayRotationDegrees, boolean frontFacing) {
        int sensor = ImageTransform.normalizeRotation(sensorOrientationDegrees);
        int display = ImageTransform.normalizeRotation(displayRotationDegrees);
        if (frontFacing) {
            return (sensor + display) % 360;
        }
        return (sensor - display + 360) % 360;
    }

    /**
     * The size of a camera buffer as it appears on the display: its axes are exchanged when it is
     * turned by 90 or 270 degrees, and only then. Comparing a buffer with a view is meaningful only
     * after this step; comparing a buffer's height with a view's height directly is the mistake the
     * Camera1 preview-size selection made on a display turned by 90 degrees.
     *
     * @return {@code {width, height}} in display axes
     */
    static int[] bufferSizeInDisplayAxes(int bufferWidth, int bufferHeight, int rotationDegrees) {
        if (ImageTransform.swapsAxes(rotationDegrees)) {
            return new int[] { bufferHeight, bufferWidth };
        }
        return new int[] { bufferWidth, bufferHeight };
    }
}
