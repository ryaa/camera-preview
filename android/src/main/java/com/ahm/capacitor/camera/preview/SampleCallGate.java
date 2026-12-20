package com.ahm.capacitor.camera.preview;

/**
 * Framework-free owner of the one {@code captureSample()} call a preview session can have in flight.
 *
 * <p>It decides, for everything that can end such a call - its result, its deadline, a pause, a
 * stop, a camera switch, a rebind - whether that event settles the call, and with what. The rules:
 *
 * <ul>
 *   <li>A call is admitted only with a camera, in the foreground, on a ready preview, and when no
 *       other sample is in flight. Admission uses a {@link CaptureCoordinator} of its own - the
 *       second instance next to the one for still captures - so a sample and a still do not exclude
 *       each other.
 *   <li>Each admitted call has a token. Only the token that is still the active one settles the
 *       call: a result, a failure or a deadline of an earlier request finds another token, or none,
 *       and is ignored. That is what keeps a late encoder callback, or a timer of an aborted
 *       request, away from a newer request.
 *   <li>Each call has one deadline, {@link SampleRequestTracker#DEADLINE_MS} after its admission.
 *       It covers waiting for a frame, processing it and delivering the result, and nothing moves
 *       it. It is a point in time: a result that is handled after that point does not resolve the
 *       call, even when the deadline's own wake-up has not run yet.
 *   <li>The rejection of an expired call says what happened: no frame had been claimed for it, or
 *       one had and its result was not there in time ({@link SampleRequestTracker#expire}). A
 *       request that takes its picture from the preview view has no frame to wait for, so only the
 *       second message can apply to it.
 * </ul>
 *
 * <p>The class performs no camera or Android work; the caller runs every method on the main thread.
 */
final class SampleCallGate {

    /** The message a second {@code captureSample()} has always been rejected with. */
    static final String ERROR_IN_PROGRESS = "A capture sample is already in progress";

    enum Verdict {
        /** Stale or duplicate: do nothing at all. */
        IGNORED,
        /** Resolve the call with the value the caller holds. */
        RESOLVE,
        /** Reject the call with {@link Settlement#message}. */
        REJECT
    }

    /** What an event does to the call. */
    static final class Settlement {

        static final Settlement IGNORED = new Settlement(Verdict.IGNORED, null, null, null);

        final Verdict verdict;
        /** With {@link Verdict#REJECT}: the message. */
        final String message;
        /** Set when the rejection is the call's deadline: what the deadline found. */
        final SampleRequestTracker.Expiry expiry;
        /** The request that was settled; null when ignored. */
        final SampleRequestTracker.Request request;

        private Settlement(Verdict verdict, String message, SampleRequestTracker.Expiry expiry, SampleRequestTracker.Request request) {
            this.verdict = verdict;
            this.message = message;
            this.expiry = expiry;
            this.request = request;
        }

        boolean isSettled() {
            return verdict != Verdict.IGNORED;
        }

        @Override
        public String toString() {
            return verdict + (message != null ? "(" + message + ")" : "") + (expiry != null ? " " + expiry : "");
        }
    }

    private final CaptureCoordinator coordinator = new CaptureCoordinator();
    private final OperationDeadline.Clock clock;

    /** The admitted request, until it is settled or aborted. */
    private SampleRequestTracker.Request active;
    /** The analysis stream the active request waits on; null when its picture comes from the preview view. */
    private SampleRequestTracker source;

    SampleCallGate(OperationDeadline.Clock clock) {
        this.clock = clock;
    }

    /**
     * Admits a call, or reports once why not.
     *
     * @param tracker the analysis stream of the current generation, or null when the sample is
     *        taken from the preview view
     * @return the admitted request, or null when the call was refused
     */
    SampleRequestTracker.Request admit(
        boolean hasCamera,
        boolean previewReady,
        boolean resumed,
        int quality,
        SampleRequestTracker tracker,
        final CaptureCoordinator.ErrorReporter reporter
    ) {
        long token = coordinator.beginCapture(hasCamera, previewReady, resumed, (message) ->
            reporter.onCaptureError(CaptureCoordinator.ERROR_CAPTURE_IN_PROGRESS.equals(message) ? ERROR_IN_PROGRESS : message)
        );
        if (token == CaptureCoordinator.NO_CAPTURE) {
            return null;
        }
        active = new SampleRequestTracker.Request(token, quality, clock.nowMs());
        source = tracker;
        return active;
    }

    /** @return true while a sample is in flight */
    boolean isInFlight() {
        return coordinator.isCaptureInProgress();
    }

    /** @return true when {@code request} is the call in flight */
    boolean isActive(SampleRequestTracker.Request request) {
        return request != null && request == active && coordinator.isCaptureActive(request.token);
    }

    /** @return true when the call in flight waits for a frame of the stream {@code tracker} belongs to */
    boolean waitsOn(SampleRequestTracker tracker) {
        return tracker != null && source == tracker && isInFlight();
    }

    /**
     * The picture of the request with {@code token} is ready.
     *
     * @return {@link Verdict#RESOLVE}; or the deadline's rejection when the deadline had passed by
     *         now; or {@link Verdict#IGNORED} for a token that is not the active one
     */
    Settlement onResult(long token) {
        return settle(token, null);
    }

    /**
     * The request with {@code token} failed for a reason of its own.
     *
     * @return the rejection with {@code message}; or the deadline's rejection when the deadline had
     *         passed by now; or {@link Verdict#IGNORED} for a token that is not the active one
     */
    Settlement onFailure(long token, String message) {
        return settle(token, message != null ? message : "the sample could not be produced");
    }

    private Settlement settle(long token, String failure) {
        SampleRequestTracker.Request request = active;
        if (request == null || request.token != token || !coordinator.isCaptureActive(token)) {
            return Settlement.IGNORED;
        }
        if (request.isPastDeadline(clock.nowMs())) {
            return expire(request);
        }
        if (failure != null) {
            // A request that failed before any frame was claimed for it must not stay pending on
            // its stream: a later frame would be claimed for a call that is already settled.
            if (source != null) {
                source.abort(request);
            } else {
                request.cancel();
            }
        }
        release(request);
        return failure == null
            ? new Settlement(Verdict.RESOLVE, null, null, request)
            : new Settlement(Verdict.REJECT, failure, null, request);
    }

    /**
     * The wake-up scheduled for the deadline of {@code request} fired.
     *
     * @return the rejection that says what the deadline found; {@link Verdict#IGNORED} when the
     *         request is not the active one any more, or when its deadline has not passed yet
     */
    Settlement onDeadline(SampleRequestTracker.Request request) {
        if (!isActive(request) || !request.isPastDeadline(clock.nowMs())) {
            return Settlement.IGNORED;
        }
        return expire(request);
    }

    private Settlement expire(SampleRequestTracker.Request request) {
        SampleRequestTracker.Expiry expiry;
        if (source != null) {
            expiry = source.expire(request);
        } else {
            // The picture was taken from the view when the call was admitted: there was no frame
            // to wait for, so what was late is the result.
            request.cancel();
            expiry = SampleRequestTracker.Expiry.NOT_COMPLETED;
        }
        release(request);
        return new Settlement(Verdict.REJECT, expiry.message, expiry, request);
    }

    /**
     * Ends the call in flight for an event that invalidates it: a pause, a stop, a camera switch,
     * a rebind, a failed session. The request is cancelled and can never settle afterwards.
     *
     * @return the request that was ended, or null when none was in flight
     */
    SampleRequestTracker.Request abort() {
        SampleRequestTracker.Request request = active;
        long token = coordinator.abortActiveCapture();
        if (request == null || token == CaptureCoordinator.NO_CAPTURE) {
            active = null;
            source = null;
            return null;
        }
        if (source != null) {
            source.abort(request);
        } else {
            request.cancel();
        }
        active = null;
        source = null;
        return request;
    }

    private void release(SampleRequestTracker.Request request) {
        coordinator.finishCapture(request.token);
        active = null;
        source = null;
    }

    @Override
    public String toString() {
        return "SampleCallGate{active=" + active + ", source=" + source + "}";
    }
}
