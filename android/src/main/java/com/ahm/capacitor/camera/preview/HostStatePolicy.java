package com.ahm.capacitor.camera.preview;

/**
 * Framework-free bookkeeping of what {@code start()} changes about its host and {@code stop()} has
 * to put back: the orientation the activity had asked for, and the background of the WebView.
 *
 * <p><b>Orientation.</b> With {@code lockAndroidOrientation} a start locks the activity to the
 * orientation it is in. What it has to remember is the request that was in force before - and it
 * may remember it only for a start that was admitted. A second {@code start()} that is rejected
 * because a preview is running must not touch the record: it would save "locked" as the value to
 * go back to, and the stop of the running preview would then leave the host locked for good. And a
 * {@code stop()} with nothing running has nothing to put back.
 *
 * <p>Putting back happens once, when the admitted start ends - by {@code stop()}, by a start that
 * failed at once, by the host's destruction - and only if this start did lock and the lock is still
 * what the activity asks for: an orientation the host chose for itself in the meantime is the
 * host's, and stays.
 *
 * <p><b>Background.</b> The WebView is made transparent while a preview runs. Afterwards it gets the
 * colour Capacitor was configured with, when there is one that can be read, and white - what the
 * plugin has always set - when there is none.
 *
 * <p><b>A preview that failed.</b> A session whose start failed, or whose camera failed later, stays
 * attached: a second {@code start()} is still rejected and {@code stop()} still resolves. But it
 * shows nothing, and it may never show anything again, so the host gets back at that moment what
 * the start took: the orientation, by the same rule of ownership as above, and the background. From
 * then on both are the host's. A {@code stop()} that comes later puts nothing back a second time -
 * whatever the host has chosen in between stays.
 *
 * <p><b>A preview that came back.</b> A failed session can show frames again after the host was in
 * the background. Then it needs what a preview needs: the WebView is made transparent again, and
 * the lock is applied again - but only when the orientation the activity asks for is still the one
 * this policy put back at the failure. Anything else is a decision the host has made since, and
 * stays; the lock is then not the plugin's, and the stop does not undo it either.
 *
 * <p>Nothing here is told about a start that was rejected at admission, a start call that was
 * rejected because the host went to the background before the first frame, or one that a camera
 * switch replaced: none of them is a failed preview, and none changes anything about the host.
 */
final class HostStatePolicy {

    /** {@link #orientationToRestore} when nothing is to be done. */
    static final int LEAVE_AS_IT_IS = Integer.MIN_VALUE;

    /** What the plugin has always set the WebView's background to after a preview. */
    static final int FALLBACK_BACKGROUND = 0xFFFFFFFF;

    /** Parses the colour of the host's configuration. */
    interface ColorParser {
        /** @throws IllegalArgumentException when {@code color} is not a colour */
        int parse(String color);
    }

    /** What to do with the background of the WebView. */
    enum Background {
        LEAVE,
        /** Give it the colour of {@link #backgroundAfterPreview}. */
        RESTORE,
        /** Make it transparent: a preview is, or is again, behind or on it. */
        TRANSPARENT
    }

    /** What the caller has to do to the host now. */
    static final class Change {

        static final Change NONE = new Change(LEAVE_AS_IT_IS, Background.LEAVE);

        /** The orientation to request, or {@link #LEAVE_AS_IT_IS}. */
        final int orientation;
        final Background background;

        private Change(int orientation, Background background) {
            this.orientation = orientation;
            this.background = background;
        }

        @Override
        public String toString() {
            return (
                "Change{orientation=" +
                (orientation == LEAVE_AS_IT_IS ? "leave" : String.valueOf(orientation)) +
                ", background=" +
                background +
                "}"
            );
        }
    }

    private boolean sessionAdmitted;
    /** The lock this start applied is in force as far as the plugin knows, and is the plugin's to undo. */
    private boolean lockApplied;
    private int orientationBefore;
    private int lockValue;
    /** The WebView was made transparent for this session and has not been given its colour back. */
    private boolean backgroundCleared;
    /** The preview failed and the host has been given back what the start took. */
    private boolean released;
    /** At that moment the lock was the plugin's, and was undone: a preview that comes back may apply it again. */
    private boolean relockOnRecovery;

    /**
     * A start passed admission: a session is about to be created. Main thread.
     *
     * @param requestedOrientation what the activity asks for now, before anything is changed
     * @param lock whether {@code lockAndroidOrientation} is set
     * @param lockValue the value the caller will set when it locks
     * @return true when the caller has to apply the lock now
     */
    boolean onStartAdmitted(int requestedOrientation, boolean lock, int lockValue) {
        sessionAdmitted = true;
        lockApplied = lock;
        orientationBefore = requestedOrientation;
        this.lockValue = lockValue;
        backgroundCleared = false;
        released = false;
        relockOnRecovery = false;
        return lock;
    }

    /**
     * The caller has made the WebView transparent for the admitted start. Until it says so there is
     * no background to give back: a start that fails before this point has not touched it.
     */
    void onBackgroundCleared() {
        if (sessionAdmitted) {
            backgroundCleared = true;
        }
    }

    /** @return true between an admitted start and the end of its session */
    boolean hasSession() {
        return sessionAdmitted;
    }

    /** @return true while the session is attached but has failed, and the host has its own back */
    boolean isReleased() {
        return sessionAdmitted && released;
    }

    /**
     * The preview of the attached session has failed: its start, or its camera after it was
     * running. The session stays attached. Main thread. Told twice for one failure, or without a
     * session, it asks for nothing.
     *
     * @param requestedOrientation what the activity asks for now
     */
    Change onPreviewFailed(int requestedOrientation) {
        if (!sessionAdmitted || released) {
            return Change.NONE;
        }
        released = true;
        int orientation = LEAVE_AS_IT_IS;
        // The lock is undone only while it is still what the activity asks for; an orientation the
        // host chose meanwhile is the host's, now and when the preview comes back.
        relockOnRecovery = lockApplied && requestedOrientation == lockValue;
        if (relockOnRecovery && orientationBefore != requestedOrientation) {
            orientation = orientationBefore;
        }
        lockApplied = false;
        Background background = backgroundCleared ? Background.RESTORE : Background.LEAVE;
        backgroundCleared = false;
        return new Change(orientation, background);
    }

    /**
     * The session that had failed shows frames again. Main thread. Without a failure before it,
     * it asks for nothing.
     *
     * @param requestedOrientation what the activity asks for now
     */
    Change onPreviewRecovered(int requestedOrientation) {
        if (!sessionAdmitted || !released) {
            return Change.NONE;
        }
        released = false;
        int orientation = LEAVE_AS_IT_IS;
        if (relockOnRecovery && requestedOrientation == orientationBefore) {
            // Still what was put back at the failure: nobody has decided anything since.
            lockApplied = true;
            if (lockValue != requestedOrientation) {
                orientation = lockValue;
            }
        }
        relockOnRecovery = false;
        backgroundCleared = true;
        return new Change(orientation, Background.TRANSPARENT);
    }

    /**
     * The session of the admitted start has ended: by {@code stop()}, or by a start that failed
     * before it had a session to keep. Main thread. Calling it again, or without an admitted
     * start, changes nothing and asks for nothing. After a failure that gave the host its own back
     * there is nothing left to put back.
     *
     * @param requestedOrientation what the activity asks for now
     */
    Change onSessionEnded(int requestedOrientation) {
        if (!sessionAdmitted) {
            return Change.NONE;
        }
        boolean restore = lockApplied && requestedOrientation == lockValue;
        int before = orientationBefore;
        Background background = backgroundCleared ? Background.RESTORE : Background.LEAVE;
        forget();
        return new Change(restore && before != requestedOrientation ? before : LEAVE_AS_IT_IS, background);
    }

    /**
     * The orientation part of {@link #onSessionEnded}.
     *
     * @param requestedOrientation what the activity asks for now
     * @return the orientation to request, or {@link #LEAVE_AS_IT_IS}
     */
    int orientationToRestore(int requestedOrientation) {
        return onSessionEnded(requestedOrientation).orientation;
    }

    /**
     * The host was destroyed with a session still attached. Nothing is put back - the activity that
     * was locked and the WebView that was transparent are gone - and nothing is remembered.
     */
    void onHostDestroyed() {
        forget();
    }

    private void forget() {
        sessionAdmitted = false;
        lockApplied = false;
        backgroundCleared = false;
        released = false;
        relockOnRecovery = false;
    }

    /**
     * @param configured the background colour of the host's configuration, or null
     * @return the colour to give the WebView back after a preview
     */
    static int backgroundAfterPreview(String configured, ColorParser parser) {
        if (configured == null || configured.trim().isEmpty() || parser == null) {
            return FALLBACK_BACKGROUND;
        }
        try {
            return parser.parse(configured);
        } catch (RuntimeException notAColor) {
            return FALLBACK_BACKGROUND;
        }
    }

    /**
     * The opacity a call asks for, as a view's alpha.
     *
     * @param value the {@code opacity} argument, or null when it is missing or not a number
     * @return {@code value} inside 0 to 1; 1 - fully opaque, the default of the API - when there
     *         is none or it is not a number
     */
    static float alphaFor(Float value) {
        if (value == null || value.isNaN()) {
            return 1f;
        }
        return Math.max(0f, Math.min(1f, value));
    }
}
