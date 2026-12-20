package com.ahm.capacitor.camera.preview;

/**
 * Framework-free arithmetic that turns a captured frame into the returned picture.
 *
 * <p>Three rotations must not be confused:
 *
 * <ul>
 *   <li>the <em>sensor orientation</em>, a fixed property of the camera module;
 *   <li>the <em>display rotation</em>, one of the {@code Surface.ROTATION_*} constants (0, 1, 2, 3 -
 *       not degrees);
 *   <li>the <em>rotation degrees</em> of a frame: how far the buffer must be turned clockwise to be
 *       upright on the display. CameraX derives it from the two above and reports it with each
 *       image. This class only ever takes that last value, in degrees: 0, 90, 180 or 270.
 * </ul>
 *
 * <p>A buffer is always described in its own, unrotated coordinates. "Displayed" means after the
 * rotation has been applied.
 */
final class ImageTransform {

    /** EXIF orientation codes for a buffer that must be turned by 0 / 90 / 180 / 270 degrees. */
    static final int EXIF_ORIENTATION_NORMAL = 1;
    static final int EXIF_ORIENTATION_ROTATE_90 = 6;
    static final int EXIF_ORIENTATION_ROTATE_180 = 3;
    static final int EXIF_ORIENTATION_ROTATE_270 = 8;

    /** A rectangle in buffer coordinates: left and top inclusive, right and bottom exclusive. */
    static final class Region {

        final int left;
        final int top;
        final int right;
        final int bottom;

        Region(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        int width() {
            return right - left;
        }

        int height() {
            return bottom - top;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Region)) {
                return false;
            }
            Region that = (Region) other;
            return left == that.left && top == that.top && right == that.right && bottom == that.bottom;
        }

        @Override
        public int hashCode() {
            return ((left * 31 + top) * 31 + right) * 31 + bottom;
        }

        @Override
        public String toString() {
            return "(" + left + ", " + top + ")-(" + right + ", " + bottom + ")";
        }
    }

    /** Everything the processor needs to produce one output, decided before any pixel is touched. */
    static final class Plan {

        /** Region of the source buffer to decode. */
        final Region crop;
        /** Sub-sampling for the decode; a power of two. */
        final int sampleSize;
        /** Size of the decoded region: the crop divided by {@link #sampleSize}, rounded up. */
        final int decodedWidth;
        final int decodedHeight;
        /** Clockwise rotation applied to the pixels: the frame's rotation when normalising, else 0. */
        final int pixelRotationDegrees;
        /** Horizontal mirror of the upright image (front camera, normalised output only). */
        final boolean mirror;
        /** Encoded size of the output. */
        final int outputWidth;
        final int outputHeight;
        /** Size of the output as displayed, after the EXIF orientation (if any) is applied. */
        final int displayedWidth;
        final int displayedHeight;
        /** The orientation tag to write, or 0 when the output carries no EXIF at all. */
        final int exifOrientation;
        /** How the size of a still was decided; null for a sample, whose size is the region's. */
        final StillSizePolicy.Result size;

        Plan(
            Region crop,
            int sampleSize,
            int decodedWidth,
            int decodedHeight,
            int pixelRotationDegrees,
            boolean mirror,
            int outputWidth,
            int outputHeight,
            int displayedWidth,
            int displayedHeight,
            int exifOrientation,
            StillSizePolicy.Result size
        ) {
            this.crop = crop;
            this.sampleSize = sampleSize;
            this.decodedWidth = decodedWidth;
            this.decodedHeight = decodedHeight;
            this.pixelRotationDegrees = pixelRotationDegrees;
            this.mirror = mirror;
            this.outputWidth = outputWidth;
            this.outputHeight = outputHeight;
            this.displayedWidth = displayedWidth;
            this.displayedHeight = displayedHeight;
            this.exifOrientation = exifOrientation;
            this.size = size;
        }

        /** Width of the output before the pixel rotation: what the decoded region is scaled to. */
        int unrotatedOutputWidth() {
            return swapsAxes(pixelRotationDegrees) ? outputHeight : outputWidth;
        }

        /** Height of the output before the pixel rotation. */
        int unrotatedOutputHeight() {
            return swapsAxes(pixelRotationDegrees) ? outputWidth : outputHeight;
        }

        /** Scale from the decoded region to the output, before any rotation. */
        float scaleX() {
            return (float) unrotatedOutputWidth() / (float) decodedWidth;
        }

        float scaleY() {
            return (float) unrotatedOutputHeight() / (float) decodedHeight;
        }

        /** @return true when the decoded region is already the output: no scale, rotation or mirror */
        boolean isIdentity() {
            return pixelRotationDegrees == 0 && !mirror && decodedWidth == outputWidth && decodedHeight == outputHeight;
        }

        @Override
        public String toString() {
            return (
                "Plan{crop=" +
                crop +
                ", sample=" +
                sampleSize +
                ", decoded=" +
                decodedWidth +
                "x" +
                decodedHeight +
                ", rotate=" +
                pixelRotationDegrees +
                ", mirror=" +
                mirror +
                ", output=" +
                outputWidth +
                "x" +
                outputHeight +
                ", displayed=" +
                displayedWidth +
                "x" +
                displayedHeight +
                ", exifOrientation=" +
                exifOrientation +
                "}"
            );
        }
    }

    /** Which description of a captured frame was used to cut and turn it. */
    enum GeometrySource {
        /** The crop and rotation delivered with the frame itself. */
        FRAME,
        /** The crop and rotation of the bound still stream: the frame's own description was not used. */
        STREAM
    }

    /**
     * What a camera does with the orientation a capture asks for. Either it acts on it - turns the
     * pixels, or records the orientation in the JPEG - or it does neither and delivers the sensor's
     * frame without saying so.
     */
    enum OrientationHandling {
        /** Not known for this camera. */
        UNKNOWN,
        /** The camera has been seen to deliver pixels it had turned itself. */
        TURNS_PIXELS,
        /** The camera has been seen to neither turn its JPEGs nor record their orientation. */
        IGNORES
    }

    /** On what a decision between the two descriptions rests. */
    enum Basis {
        /** Both descriptions say the same; there was nothing to decide. */
        AGREED,
        /** The size of the delivered bytes fits only one of the two descriptions: proof. */
        SIZE,
        /** The sizes cannot tell, and this camera's behaviour is known from an earlier frame or a listed quirk. */
        CAMERA_KNOWN,
        /** The sizes cannot tell, and the JPEG itself states an orientation, which the frame's description was read from. */
        STATED_BY_JPEG,
        /**
         * The sizes cannot tell, nothing is known about the camera and the JPEG states nothing: the
         * frame's description is taken at its word. This is the one case that can be wrong.
         */
        ASSUMED
    }

    /** The visible region of a captured frame, how far the frame must be turned, and why. */
    static final class FrameGeometry {

        final Region crop;
        final int rotationDegrees;
        final GeometrySource source;
        final Basis basis;
        /** What this frame proved about the camera by its size, or {@link OrientationHandling#UNKNOWN}. */
        final OrientationHandling proved;

        FrameGeometry(Region crop, int rotationDegrees, GeometrySource source, Basis basis, OrientationHandling proved) {
            this.crop = crop;
            this.rotationDegrees = rotationDegrees;
            this.source = source;
            this.basis = basis;
            this.proved = proved;
        }
    }

    /** What is known about a size-and-region description: of the frame, or of the stream. */
    static final class Described {

        final int width;
        final int height;
        final Region crop;
        final int rotationDegrees;

        Described(int width, int height, Region crop, int rotationDegrees) {
            this.width = width;
            this.height = height;
            this.crop = crop;
            this.rotationDegrees = rotationDegrees;
        }

        boolean hasSize(int otherWidth, int otherHeight) {
            return width == otherWidth && height == otherHeight;
        }

        @Override
        public String toString() {
            return width + "x" + height + " crop " + crop + " rotation " + rotationDegrees;
        }
    }

    /** Asked only when the sizes cannot decide: does the JPEG itself carry an orientation tag? */
    interface JpegEvidence {
        boolean statesOrientation();
    }

    private ImageTransform() {}

    /**
     * Decides which crop and rotation apply to the bytes that were actually delivered.
     *
     * <p>A camera may deliver a JPEG that it has already turned, and CameraX then describes the
     * turned frame: its size, the visible region in its coordinates and the rotation that is left.
     * It derives that description from the orientation the JPEG claims for itself. A camera that
     * neither turns the pixels nor records an orientation makes the description wrong - it then
     * speaks of a frame turned away from the bytes. Using it would return the wrong region, the
     * wrong way up, without any error.
     *
     * <p>The stream's description says what the sensor's untouched frame needs. So:
     *
     * <ol>
     *   <li>Where the two descriptions agree about the rotation, there is nothing to decide.
     *   <li>Where they disagree by a quarter turn, the size of the bytes proves which is right:
     *       turned pixels have the frame's size, untouched ones the stream's. That frame also shows
     *       what the camera does, which the caller may remember for this camera.
     *   <li>Where they disagree by a half turn - or the frame is square - the size is the same
     *       either way and proves nothing. Then, in this order: what is known about this camera;
     *       an orientation tag in the JPEG, which is what the frame's description was read from;
     *       and, failing both, the frame's description is taken at its word and the decision is
     *       marked {@link Basis#ASSUMED}. A camera that ignores the orientation, writes no tag and
     *       is not yet known gets a wrong answer in that last case, until a quarter turn has shown
     *       what it does.
     *   <li>Bytes whose size fits neither description are refused: a picture is never returned on
     *       a guess about its shape.
     * </ol>
     *
     * @param actualWidth width read from the JPEG bytes
     * @param actualHeight height read from the JPEG bytes
     * @param frame what was delivered with the frame; a width of 0 means "no size known", in which
     *        case its region and rotation are used as they are
     * @param stream the bound still stream at the time the capture was accepted, or null
     * @param camera what is known about this camera's handling of the requested orientation
     * @param jpeg asked at most once, and only in the undecidable case; may be null
     * @throws IllegalStateException when neither description fits the bytes
     */
    static FrameGeometry resolveFrameGeometry(
        int actualWidth,
        int actualHeight,
        Described frame,
        Described stream,
        OrientationHandling camera,
        JpegEvidence jpeg
    ) {
        if (frame.width <= 0) {
            return fromFrame(frame, actualWidth, actualHeight, Basis.AGREED, OrientationHandling.UNKNOWN);
        }
        boolean frameFits = frame.hasSize(actualWidth, actualHeight);
        boolean streamFits = stream != null && stream.hasSize(actualWidth, actualHeight);
        if (!frameFits && !streamFits) {
            throw new IllegalStateException(
                "the camera delivered a " +
                    actualWidth +
                    "x" +
                    actualHeight +
                    " picture that matches neither its own description (" +
                    frame.width +
                    "x" +
                    frame.height +
                    ") nor the still stream (" +
                    (stream != null ? stream.width + "x" + stream.height : "unknown") +
                    ")"
            );
        }
        if (stream == null || normalizeRotation(frame.rotationDegrees) == normalizeRotation(stream.rotationDegrees)) {
            // Nothing is claimed to have been turned. Either description gives the same picture.
            return frameFits
                ? fromFrame(frame, actualWidth, actualHeight, Basis.AGREED, OrientationHandling.UNKNOWN)
                : fromStream(stream, actualWidth, actualHeight, Basis.SIZE, OrientationHandling.UNKNOWN);
        }
        if (frameFits != streamFits) {
            // Only one size fits: the bytes themselves show whether the camera turned them.
            return frameFits
                ? fromFrame(frame, actualWidth, actualHeight, Basis.SIZE, OrientationHandling.TURNS_PIXELS)
                : fromStream(stream, actualWidth, actualHeight, Basis.SIZE, OrientationHandling.IGNORES);
        }
        // Both sizes fit (a half turn, or a square frame) and the descriptions disagree.
        if (camera == OrientationHandling.IGNORES) {
            return fromStream(stream, actualWidth, actualHeight, Basis.CAMERA_KNOWN, OrientationHandling.UNKNOWN);
        }
        if (camera == OrientationHandling.TURNS_PIXELS) {
            return fromFrame(frame, actualWidth, actualHeight, Basis.CAMERA_KNOWN, OrientationHandling.UNKNOWN);
        }
        boolean stated = jpeg != null && jpeg.statesOrientation();
        return fromFrame(frame, actualWidth, actualHeight, stated ? Basis.STATED_BY_JPEG : Basis.ASSUMED, OrientationHandling.UNKNOWN);
    }

    private static FrameGeometry fromFrame(Described frame, int width, int height, Basis basis, OrientationHandling proved) {
        return new FrameGeometry(
            clampToBuffer(frame.crop, width, height),
            normalizeRotation(frame.rotationDegrees),
            GeometrySource.FRAME,
            basis,
            proved
        );
    }

    private static FrameGeometry fromStream(Described stream, int width, int height, Basis basis, OrientationHandling proved) {
        return new FrameGeometry(
            clampToBuffer(stream.crop, width, height),
            normalizeRotation(stream.rotationDegrees),
            GeometrySource.STREAM,
            basis,
            proved
        );
    }

    /** Normalises any multiple of 90 degrees to 0, 90, 180 or 270; rejects anything else. */
    static int normalizeRotation(int degrees) {
        int normalized = ((degrees % 360) + 360) % 360;
        if (normalized % 90 != 0) {
            throw new IllegalArgumentException("rotation must be a multiple of 90 degrees, was " + degrees);
        }
        return normalized;
    }

    static boolean swapsAxes(int rotationDegrees) {
        int normalized = normalizeRotation(rotationDegrees);
        return normalized == 90 || normalized == 270;
    }

    /** The EXIF orientation that makes a viewer turn the buffer by {@code rotationDegrees}. */
    static int exifOrientationFor(int rotationDegrees) {
        switch (normalizeRotation(rotationDegrees)) {
            case 90:
                return EXIF_ORIENTATION_ROTATE_90;
            case 180:
                return EXIF_ORIENTATION_ROTATE_180;
            case 270:
                return EXIF_ORIENTATION_ROTATE_270;
            default:
                return EXIF_ORIENTATION_NORMAL;
        }
    }

    /**
     * The part of a buffer that a view shows when the frame fills it with one uniform scale and is
     * centred ({@code FILL_CENTER}): nothing is letterboxed, the overflow is cut symmetrically.
     *
     * <p>CameraX computes this region itself from the shared view port and reports it with every
     * frame; the plugin uses the reported one. This function exists to state the arithmetic, to
     * cross-check the reported region in diagnostics, and to test the contract without a camera.
     *
     * @param bufferWidth width of the buffer in its own coordinates
     * @param bufferHeight height of the buffer in its own coordinates
     * @param rotationDegrees how far the buffer is turned clockwise to be upright on the display
     * @param viewWidth width of the view, in any unit
     * @param viewHeight height of the view, in the same unit
     * @return the visible region in buffer coordinates
     */
    static Region fillCenterCrop(int bufferWidth, int bufferHeight, int rotationDegrees, int viewWidth, int viewHeight) {
        if (bufferWidth < 1 || bufferHeight < 1 || viewWidth < 1 || viewHeight < 1) {
            throw new IllegalArgumentException("sizes must be positive");
        }
        boolean swap = swapsAxes(rotationDegrees);
        // The view's axes expressed in buffer coordinates. Only here are the axes exchanged, and
        // exactly once: a view that is tall on a display turned by 90 or 270 degrees relative to
        // the buffer is wide in buffer coordinates.
        long viewAlongBufferX = swap ? viewHeight : viewWidth;
        long viewAlongBufferY = swap ? viewWidth : viewHeight;

        int cropWidth;
        int cropHeight;
        // Compare bufferWidth / bufferHeight with viewAlongBufferX / viewAlongBufferY by
        // cross-multiplication, in 64 bits.
        if ((long) bufferWidth * viewAlongBufferY > (long) bufferHeight * viewAlongBufferX) {
            // The buffer is wider than the view: keep its full height, cut the sides.
            cropHeight = bufferHeight;
            cropWidth = (int) Math.max(1L, Math.min(bufferWidth, ((long) bufferHeight * viewAlongBufferX) / viewAlongBufferY));
        } else {
            cropWidth = bufferWidth;
            cropHeight = (int) Math.max(1L, Math.min(bufferHeight, ((long) bufferWidth * viewAlongBufferY) / viewAlongBufferX));
        }
        int left = (bufferWidth - cropWidth) / 2;
        int top = (bufferHeight - cropHeight) / 2;
        return new Region(left, top, left + cropWidth, top + cropHeight);
    }

    /** Clamps a reported crop to the buffer; a missing or empty one becomes the whole buffer. */
    static Region clampToBuffer(Region crop, int bufferWidth, int bufferHeight) {
        if (crop == null) {
            return new Region(0, 0, bufferWidth, bufferHeight);
        }
        int left = Math.max(0, Math.min(crop.left, bufferWidth));
        int top = Math.max(0, Math.min(crop.top, bufferHeight));
        int right = Math.max(left, Math.min(crop.right, bufferWidth));
        int bottom = Math.max(top, Math.min(crop.bottom, bufferHeight));
        if (right - left < 1 || bottom - top < 1) {
            return new Region(0, 0, bufferWidth, bufferHeight);
        }
        return new Region(left, top, right, bottom);
    }

    /**
     * Decides the whole transform for one still.
     *
     * @param crop the visible region in buffer coordinates
     * @param rotationDegrees how far the buffer is turned clockwise to be upright on the display
     * @param frontCamera whether the frame comes from a front camera
     * @param exifPreserving {@code disableExifHeaderStripping}: true leaves the pixels in the order
     *        the camera delivered them and records, in the EXIF orientation tag, the rotation that
     *        is still needed to display them upright; false turns the pixels upright (and mirrors a
     *        front-camera image) and writes no EXIF. What is guaranteed in the preserving mode is
     *        the displayed result - pixels plus tag - not the encoded order: for a frame in sensor
     *        order the tag is the code of the frame's rotation (1, 6, 3 or 8); a camera that turned
     *        the JPEG itself delivers upright pixels, {@code rotationDegrees} is then what is left
     *        (usually 0) and the tag says so (usually 1). The plugin never turns pixels back
     * @param requestedWidth capture {@code width}, or anything not positive
     * @param requestedHeight capture {@code height}, or anything not positive
     */
    static Plan plan(
        Region crop,
        int rotationDegrees,
        boolean frontCamera,
        boolean exifPreserving,
        int requestedWidth,
        int requestedHeight
    ) {
        if (crop == null || crop.width() < 1 || crop.height() < 1) {
            throw new IllegalArgumentException("crop must not be empty");
        }
        int rotation = normalizeRotation(rotationDegrees);
        boolean swap = swapsAxes(rotation);
        int displayedCropWidth = swap ? crop.height() : crop.width();
        int displayedCropHeight = swap ? crop.width() : crop.height();

        StillSizePolicy.Result size = StillSizePolicy.compute(displayedCropWidth, displayedCropHeight, requestedWidth, requestedHeight);

        int decodedWidth = divideRoundingUp(crop.width(), size.sampleSize);
        int decodedHeight = divideRoundingUp(crop.height(), size.sampleSize);

        if (exifPreserving) {
            // Pixels stay as the sensor delivered them; the tag carries the rotation. The output is
            // therefore the policy's size turned back into buffer orientation.
            int outputWidth = swap ? size.height : size.width;
            int outputHeight = swap ? size.width : size.height;
            return new Plan(
                crop,
                size.sampleSize,
                decodedWidth,
                decodedHeight,
                0,
                false,
                outputWidth,
                outputHeight,
                size.width,
                size.height,
                exifOrientationFor(rotation),
                size
            );
        }
        return new Plan(
            crop,
            size.sampleSize,
            decodedWidth,
            decodedHeight,
            rotation,
            frontCamera,
            size.width,
            size.height,
            size.width,
            size.height,
            0,
            size
        );
    }

    /**
     * Decides the transform for one sample: the visible region of a frame of the stream, turned
     * upright, at the frame's own resolution. A sample is never scaled, carries no EXIF and is not
     * mirrored by itself; {@code mirror} exists for the one source that arrives mirrored - the
     * preview view of a front camera - and turns that picture back.
     *
     * @param crop the visible region in buffer coordinates
     * @param rotationDegrees how far the buffer is turned clockwise to be upright on the display
     * @param mirror whether the upright picture is flipped left to right
     */
    static Plan planSample(Region crop, int rotationDegrees, boolean mirror) {
        if (crop == null || crop.width() < 1 || crop.height() < 1) {
            throw new IllegalArgumentException("crop must not be empty");
        }
        int rotation = normalizeRotation(rotationDegrees);
        boolean swap = swapsAxes(rotation);
        int width = swap ? crop.height() : crop.width();
        int height = swap ? crop.width() : crop.height();
        return new Plan(crop, 1, crop.width(), crop.height(), rotation, mirror, width, height, width, height, 0, null);
    }

    private static int divideRoundingUp(int value, int divisor) {
        return (value + divisor - 1) / divisor;
    }
}
