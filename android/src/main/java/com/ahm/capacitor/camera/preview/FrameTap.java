package com.ahm.capacitor.camera.preview;

import android.graphics.Bitmap;
import android.graphics.Rect;
import androidx.annotation.NonNull;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;

/**
 * The analyzer of one image-analysis use case, and so of one binding generation.
 *
 * <p>It is created with its use case and never moves to another one. While it is installed it sees
 * every frame of the stream. A frame is handed to the generation's {@link SampleRequestTracker},
 * which claims it for the request that is waiting - or for nobody - and closes it in either case.
 * What a claimed frame is turned into is the session's business ({@link Sink}); by then the camera's
 * buffer has been copied and given back.
 *
 * <p>The analyzer never installs or clears itself: both happen on the main thread only, and only on
 * this generation's own use case.
 */
final class FrameTap implements ImageAnalysis.Analyzer {

    /** What was copied out of a claimed frame. */
    static final class Frame {

        /** The whole frame, in the buffer's own orientation. */
        final Bitmap pixels;
        final int width;
        final int height;
        /** The part of it the preview rectangle shows, in buffer coordinates. */
        final ImageTransform.Region crop;
        /** How far the buffer is turned clockwise to be upright on the display. */
        final int rotationDegrees;
        /** When the frame reached the analyzer, on the session's clock. */
        final long arrivedAtMs;
        /** How long copying it took. */
        final long copyMs;

        Frame(Bitmap pixels, int width, int height, ImageTransform.Region crop, int rotationDegrees, long arrivedAtMs, long copyMs) {
            this.pixels = pixels;
            this.width = width;
            this.height = height;
            this.crop = crop;
            this.rotationDegrees = rotationDegrees;
            this.arrivedAtMs = arrivedAtMs;
            this.copyMs = copyMs;
        }
    }

    /** Called on the sample thread. */
    interface Sink {
        /**
         * @return true to treat this frame as one the camera never delivered: it is closed and
         *         nothing else happens. A seam for tests; production code answers false
         */
        boolean withhold(long generation);

        /** A frame was claimed for a request. The frame itself is closed already. */
        void onClaimed(FrameTap tap, SampleRequestTracker.Claim<Frame> claim);
    }

    /** The generation this analyzer belongs to. */
    final long generation;
    final SampleRequestTracker tracker = new SampleRequestTracker();
    private final Sink sink;
    /** The clock the deadlines of the session's sample requests are computed with. */
    private final OperationDeadline.Clock clock;

    FrameTap(long generation, Sink sink, OperationDeadline.Clock clock) {
        this.generation = generation;
        this.sink = sink;
        this.clock = clock;
    }

    @Override
    public void analyze(@NonNull final ImageProxy image) {
        boolean withheld;
        try {
            withheld = sink.withhold(generation);
        } catch (RuntimeException exception) {
            withheld = false;
        }
        if (withheld) {
            image.close();
            return;
        }
        // Read once, here: whether this frame is in time for the request that waits is decided
        // against this value and the request's deadline, not against when anything else runs.
        final long arrivedAt = clock.nowMs();
        SampleRequestTracker.Claim<Frame> claim = tracker.onFrame(arrivedAt, image::close, () -> copy(image, arrivedAt, clock));
        if (claim != null) {
            sink.onClaimed(this, claim);
        }
    }

    /**
     * Copies the frame into a bitmap of its own size. The region the preview rectangle shows and
     * the frame's rotation come with the frame: the camera library computes both from the view port
     * that the preview, the still stream and this stream share.
     */
    private static Frame copy(ImageProxy image, long arrivedAt, OperationDeadline.Clock clock) {
        int width = image.getWidth();
        int height = image.getHeight();
        Rect crop = image.getCropRect();
        int rotationDegrees = image.getImageInfo().getRotationDegrees();
        Bitmap pixels = image.toBitmap();
        return new Frame(
            pixels,
            width,
            height,
            new ImageTransform.Region(crop.left, crop.top, crop.right, crop.bottom),
            rotationDegrees,
            arrivedAt,
            clock.nowMs() - arrivedAt
        );
    }
}
