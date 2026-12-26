package com.ahm.capacitor.camera.preview;

/**
 * Framework-free reading of a touch gesture on the preview: a pinch, a tap, or neither.
 *
 * <p>It is fed the events of one gesture - from the first finger down to the last finger up, or a
 * cancellation - in the coordinates of the preview view, and tells its {@link Sink} two things only:
 *
 * <ul>
 *   <li><b>A pinch</b>, while two fingers are down in a gesture that began inside the preview and
 *       whose second finger landed inside it as well: its beginning, and then at every move the
 *       distance between the fingers when it began and now. A second finger that comes down
 *       somewhere else - on the page's footer below the preview, beside a preview that does not
 *       fill the screen - makes no pinch, and no tap either.
 *   <li><b>A tap</b>, when a single finger went down inside the preview and came up again soon and
 *       close by, and nothing else happened in between.
 * </ul>
 *
 * <p>Everything else is nothing: a gesture that began outside the preview, whatever it does later; a
 * drag; a finger that stayed down for long; a gesture that was cancelled; and the lifting of the
 * last finger after a pinch - a pinch never ends in a tap. A gesture that the session abandons
 * ({@link #cancel}) reports nothing more.
 */
final class GestureClassifier {

    interface Sink {
        /** Two fingers are down. {@link #onPinch} follows with distances relative to this moment. */
        void onPinchStart();

        /**
         * @param spanAtStart the distance between the two fingers when the pinch began, in pixels
         * @param span the distance now
         */
        void onPinch(float spanAtStart, float span);

        /** Fewer than two fingers are left, or the gesture was cancelled. */
        void onPinchEnd();

        /** A tap at {@code (x, y)} in the preview view's coordinates. */
        void onTap(float x, float y);
    }

    private final Sink sink;
    private final float touchSlopPx;
    private final long tapTimeoutMs;

    /** True while the gesture in progress began inside the preview. */
    private boolean tracking;
    private boolean pinching;
    /** A second finger came down at some point of this gesture. */
    private boolean multiTouch;
    /** The single finger went further than the slop from where it came down. */
    private boolean moved;
    private long downAtMs;
    private float downX;
    private float downY;
    private float spanAtStart;

    /**
     * @param touchSlopPx how far a finger may wander and still tap
     * @param tapTimeoutMs how long a finger may stay down and still tap
     */
    GestureClassifier(Sink sink, float touchSlopPx, long tapTimeoutMs) {
        this.sink = sink;
        this.touchSlopPx = touchSlopPx;
        this.tapTimeoutMs = tapTimeoutMs;
    }

    /**
     * The first finger came down.
     *
     * @param inside whether that is inside the preview view
     */
    void down(long timeMs, float x, float y, boolean inside) {
        endPinch();
        tracking = inside;
        multiTouch = false;
        moved = false;
        downAtMs = timeMs;
        downX = x;
        downY = y;
    }

    /**
     * Another finger came down.
     *
     * @param pointers how many are down now
     * @param span the distance between the first two
     * @param bothInside whether the first two are inside the preview view at this moment
     */
    void pointerDown(int pointers, float span, boolean bothInside) {
        if (!tracking) {
            return;
        }
        multiTouch = true;
        if (pointers == 2 && bothInside) {
            spanAtStart = span;
            pinching = true;
            sink.onPinchStart();
        }
    }

    /**
     * Fingers moved.
     *
     * @param pointers how many are down
     * @param x the first finger
     * @param span the distance between the first two; ignored with one finger
     */
    void move(int pointers, float x, float y, float span) {
        if (!tracking) {
            return;
        }
        if (pointers >= 2) {
            if (pinching) {
                sink.onPinch(spanAtStart, span);
            }
            return;
        }
        if (Math.abs(x - downX) > touchSlopPx || Math.abs(y - downY) > touchSlopPx) {
            moved = true;
        }
    }

    /**
     * A finger went up and at least one is still down. That ends the pinch whichever finger it
     * was: with three fingers down the two that are left are not the two the distance was measured
     * between, and carrying on with them would make the zoom jump.
     *
     * @param remaining how many are still down
     */
    void pointerUp(int remaining) {
        if (!tracking) {
            return;
        }
        endPinch();
    }

    /** The last finger went up. */
    void up(long timeMs, float x, float y) {
        boolean tap =
            tracking &&
            !multiTouch &&
            !moved &&
            timeMs - downAtMs <= tapTimeoutMs &&
            Math.abs(x - downX) <= touchSlopPx &&
            Math.abs(y - downY) <= touchSlopPx;
        endPinch();
        tracking = false;
        if (tap) {
            sink.onTap(x, y);
        }
    }

    /** The system took the gesture away, or the session has no use for it any more. */
    void cancel() {
        endPinch();
        tracking = false;
        multiTouch = false;
        moved = false;
    }

    /** @return true while a gesture that began inside the preview is in progress */
    boolean isTracking() {
        return tracking;
    }

    private void endPinch() {
        if (pinching) {
            pinching = false;
            sink.onPinchEnd();
        }
    }
}
