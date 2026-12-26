package com.ahm.capacitor.camera.preview;

/**
 * Framework-free arithmetic of pinch zoom, and the zoom a session remembers.
 *
 * <p>A pinch is proportional: while two fingers are down, the zoom ratio is the ratio at the moment
 * the second finger came down, multiplied by how far the fingers have moved apart since - the
 * distance between them now over the distance then - and kept inside what the camera says it can
 * do. Nothing accumulates from one move to the next, so a pinch that returns to where it began
 * returns to the ratio it began with. A move that cannot be read - the fingers closer together
 * than a ratio can be taken from - asks for nothing: the zoom stays where the last move that could
 * be read put it, and the next one that can be read carries on from the same beginning.
 *
 * <p>The session remembers the ratio the user set ({@link Memory}) and brings each new generation
 * of the same lens back to it - a turn of the device, a replaced surface, a larger still stream -
 * so that the picture shows what the preview showed. Another lens has other bounds and starts at
 * its own default.
 */
final class ZoomPolicy {

    /** Fingers closer together than this, in pixels, do not define a ratio. */
    static final float MIN_SPAN_PX = 24f;

    /** Ratios that differ by less than this are the same request. */
    static final float EPSILON = 0.005f;

    private ZoomPolicy() {}

    /** @return {@code ratio} inside {@code [min, max]}; {@code min} when it is not a number */
    static float clamp(float ratio, float min, float max) {
        if (Float.isNaN(ratio)) {
            return min;
        }
        if (max < min) {
            return min;
        }
        return Math.max(min, Math.min(max, ratio));
    }

    /** @return true when the camera cannot zoom at all */
    static boolean isFixed(float min, float max) {
        return !(max - min > EPSILON);
    }

    /** @return true when a distance between two fingers is one a ratio can be taken from */
    static boolean isUsableSpan(float span) {
        return span >= MIN_SPAN_PX && !Float.isInfinite(span);
    }

    /**
     * @param ratioAtStart the zoom ratio when the pinch began
     * @param spanAtStart the distance between the two fingers when it began, in pixels
     * @param span the distance now
     * @return the ratio to ask for now, inside {@code [min, max]}; not a number when this move
     *         says nothing - either distance is too small to mean anything, or is not a distance -
     *         and the zoom has to stay where it is. It never falls back to the ratio the pinch
     *         began with: a pinch that has reached one end of the range stays there while the
     *         fingers close in further.
     */
    static float pinch(float ratioAtStart, float spanAtStart, float span, float min, float max) {
        if (Float.isNaN(ratioAtStart) || !isUsableSpan(spanAtStart) || !isUsableSpan(span)) {
            return Float.NaN;
        }
        return clamp(ratioAtStart * (span / spanAtStart), min, max);
    }

    /** @return true when asking for {@code next} would change anything after {@code last} was asked for */
    static boolean differs(float last, float next) {
        return Float.isNaN(last) || Math.abs(last - next) >= EPSILON;
    }

    /** The zoom ratio a user set in a session, for the lens it was set on. */
    static final class Memory {

        private float ratio = Float.NaN;

        /** The user zoomed to {@code value}. */
        void set(float value) {
            ratio = value;
        }

        /** The lens changed: the ratio belonged to the other one. */
        void forget() {
            ratio = Float.NaN;
        }

        boolean isSet() {
            return !Float.isNaN(ratio);
        }

        /** @return what was set, or not-a-number when nothing was */
        float ratio() {
            return ratio;
        }

        /**
         * @return the ratio to bring a new generation of the same lens to, inside its bounds; not a
         *         number when the user never zoomed, in which case the camera's default stays
         */
        float restoreWithin(float min, float max) {
            return isSet() ? clamp(ratio, min, max) : Float.NaN;
        }
    }
}
