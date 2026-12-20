package com.ahm.capacitor.camera.preview;

/**
 * Framework-free ladder of use-case sets tried when a preview generation is bound.
 *
 * <p>The preferred set is preview + still capture + image analysis. It is in the lowest hardware
 * level's guaranteed table, so it binds on a device that honours the platform's guarantees. If the
 * bind throws all the same, the reduced set - preview + still capture - is tried once, with fresh
 * use-case instances and the same view port. If that throws too, the start fails with its reason.
 * The view port is never dropped to make a bind succeed, and nothing is retried beyond these two
 * steps, so a failing device cannot make the plugin spin.
 *
 * <p>The reduced set is also what a session moves to when the preferred set was bound but its
 * analysis stream never delivered a frame to a sample that waited for one. That generation starts
 * the ladder at its second step.
 */
final class BindLadder {

    /** The use-case sets, in the order they are tried. */
    enum Configuration {
        /** Preview + ImageCapture + ImageAnalysis. */
        I0,
        /** Preview + ImageCapture. */
        I1
    }

    /** Performs one bind attempt. Each call must create its own, new use-case instances. */
    interface Binder {
        void bind(Configuration configuration) throws Exception;
    }

    /**
     * Told that the preferred set could not be bound, before the reduced set is tried. The reduced
     * set is a new binding generation, so this is where the owner begins one - and moves a waiting
     * {@code start()} or {@code flip()} over to it.
     */
    interface FallbackListener {
        void onFallback(Configuration from, Configuration to, String reason);
    }

    static final class Result {

        /** The set that is bound, or null when none could be. */
        final Configuration bound;
        /** Why the preferred set was given up, or null when it was bound. */
        final String fallbackReason;
        /** Why nothing could be bound, or null on success. */
        final String failure;

        private Result(Configuration bound, String fallbackReason, String failure) {
            this.bound = bound;
            this.fallbackReason = fallbackReason;
            this.failure = failure;
        }

        boolean isBound() {
            return bound != null;
        }

        /** @return true when the reduced set is bound because the preferred one could not be */
        boolean usedFallback() {
            return bound == Configuration.I1 && fallbackReason != null;
        }

        @Override
        public String toString() {
            return "Result{bound=" + bound + ", fallbackReason=" + fallbackReason + ", failure=" + failure + "}";
        }
    }

    private BindLadder() {}

    static Result bind(Binder binder, FallbackListener listener) {
        return bind(Configuration.I0, binder, listener);
    }

    /**
     * @param first the step the ladder starts at. A generation that replaces one whose analysis
     *        stream never delivered a frame starts at the reduced set: the preferred set is not
     *        tried again for it, and when the reduced set cannot be bound the start fails
     */
    static Result bind(Configuration first, Binder binder, FallbackListener listener) {
        if (first == Configuration.I1) {
            try {
                binder.bind(Configuration.I1);
                return new Result(Configuration.I1, null, null);
            } catch (Exception exception) {
                return new Result(null, null, CaptureCoordinator.describe(exception));
            }
        }

        String preferredFailure;
        try {
            binder.bind(Configuration.I0);
            return new Result(Configuration.I0, null, null);
        } catch (Exception exception) {
            preferredFailure = CaptureCoordinator.describe(exception);
        }

        if (listener != null) {
            listener.onFallback(Configuration.I0, Configuration.I1, preferredFailure);
        }

        try {
            binder.bind(Configuration.I1);
            return new Result(Configuration.I1, preferredFailure, null);
        } catch (Exception exception) {
            return new Result(null, preferredFailure, CaptureCoordinator.describe(exception));
        }
    }
}
