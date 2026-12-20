package com.ahm.capacitor.camera.preview;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Framework-free owner of the {@code captureSample()} requests of one analysis stream.
 *
 * <p>One tracker belongs to one image-analysis use case, and so to one binding generation: a new
 * generation gets a new use case, a new analyzer and a new tracker. Nothing of an earlier generation
 * can therefore reach a request of a later one.
 *
 * <p>What it guarantees:
 *
 * <ul>
 *   <li><b>A frame claims at most one request, and a request is claimed by at most one frame.</b>
 *       The claim is one atomic exchange of the pending request for "none".
 *   <li><b>Every frame is closed</b>, whether somebody waited for it or not, and whether copying it
 *       worked or not ({@link #onFrame}).
 *   <li><b>A deadline says what happened.</b> A request's deadline is a point in time on one
 *       monotonic clock, and a frame is claimed for a request only when it arrives before that
 *       point ({@link #onFrame}): a frame that arrives at the deadline or later - while the
 *       deadline's own wake-up has not run yet - is closed and leaves the request where it is. The
 *       same atomic exchange then decides between the claim and the expiry, so "no frame arrived in
 *       time" and "a frame arrived in time, but its result was not ready" cannot be confused
 *       ({@link #expire}).
 *   <li><b>Whether the stream delivered in time is not rewritten by a late frame.</b> The arrival
 *       of the stream's first frame is kept as a time; a deadline asks whether that time lies
 *       before it.
 *   <li><b>The analyzer is installed when the first request is admitted and released only when the
 *       stream has been idle</b>: a release that was scheduled before a newer request, or for a
 *       generation that has ended, does nothing ({@link #releaseIfIdle}).
 * </ul>
 *
 * <p>Which request is the active one, and so which outcome may settle the call, is decided by a
 * {@link CaptureCoordinator} token outside this class. Here a request is only pending (waiting for
 * a frame) or not.
 *
 * <p>Threads: {@link #onFrame} runs on the sample thread; everything else on the main thread.
 * Nothing here holds a lock: a frame is copied and closed outside any exchange.
 */
final class SampleRequestTracker {

    /** How long a {@code captureSample()} call may take, from its admission to its result. */
    static final long DEADLINE_MS = 2_000L;

    /** How long the analysis stream stays active after its last request was settled. */
    static final long IDLE_RELEASE_MS = 3_000L;

    static final String ERROR_NO_FRAME = "captureSample did not receive a frame within " + DEADLINE_MS + "ms";
    static final String ERROR_NOT_COMPLETED = "captureSample did not complete within " + DEADLINE_MS + "ms";

    /** One accepted {@code captureSample()} call. */
    static final class Request {

        /** The token of the sample coordinator: only the active token may settle the call. */
        final long token;
        final int quality;
        final long admittedAtMs;
        /** The one deadline of the call. Nothing moves it. */
        final long deadlineAtMs;
        private volatile boolean cancelled;

        Request(long token, int quality, long admittedAtMs) {
            this.token = token;
            this.quality = quality;
            this.admittedAtMs = admittedAtMs;
            this.deadlineAtMs = admittedAtMs + DEADLINE_MS;
        }

        /** @return true once nobody will receive this request's result: work for it may stop */
        boolean isCancelled() {
            return cancelled;
        }

        void cancel() {
            cancelled = true;
        }

        /** The deadline is a point in time, not a place in a queue. */
        boolean isPastDeadline(long nowMs) {
            return nowMs >= deadlineAtMs;
        }

        @Override
        public String toString() {
            return "sample " + token + " quality=" + quality + (cancelled ? " cancelled" : "");
        }
    }

    /** What the passing of a deadline found. */
    enum Expiry {
        /** No frame was claimed, and this stream has never delivered a frame at all. */
        NO_FRAME_EVER(ERROR_NO_FRAME),
        /** No frame was claimed; the stream has delivered frames before, so it has stalled. */
        NO_FRAME(ERROR_NO_FRAME),
        /** A frame was claimed and its result was not delivered in time. */
        NOT_COMPLETED(ERROR_NOT_COMPLETED);

        /** The message the call is rejected with. */
        final String message;

        Expiry(String message) {
            this.message = message;
        }
    }

    /** Copies what is needed out of the frame that is being looked at. */
    interface Copier<C> {
        C copy() throws Exception;
    }

    /** A frame that was claimed for a request, after the frame itself was closed. */
    static final class Claim<C> {

        final Request request;
        /** What was copied out of the frame; null when copying failed or the request was cancelled. */
        final C copy;
        /** Why copying failed, or null. */
        final Throwable failure;

        Claim(Request request, C copy, Throwable failure) {
            this.request = request;
            this.copy = copy;
            this.failure = failure;
        }
    }

    private final AtomicReference<Request> pending = new AtomicReference<>();
    private static final long NO_FRAME_YET = Long.MIN_VALUE;

    /** When this stream delivered its first frame, claimed or not; {@link #NO_FRAME_YET} before. */
    private final AtomicLong firstFrameAtMs = new AtomicLong(NO_FRAME_YET);
    private volatile boolean retired;
    // Main thread only.
    private long activitySeq;
    private boolean analyzerInstalled;

    // ------------------------------------------------------------------ main thread

    /**
     * Makes {@code request} the one the next frame is claimed for.
     *
     * @return the activity number to schedule a later idle release with
     * @throws IllegalStateException when another request is pending or the generation has ended
     */
    long admit(Request request) {
        if (retired) {
            throw new IllegalStateException("the analysis stream of this generation has ended");
        }
        if (!pending.compareAndSet(null, request)) {
            throw new IllegalStateException("a sample request is already pending");
        }
        return ++activitySeq;
    }

    /** @return the number of the last admission; a release scheduled with an older one is stale */
    long activitySeq() {
        return activitySeq;
    }

    /**
     * @return true when the caller has to install the analyzer now, because it is not installed;
     *         it then counts as installed
     */
    boolean claimAnalyzerInstall() {
        if (retired || analyzerInstalled) {
            return false;
        }
        analyzerInstalled = true;
        return true;
    }

    boolean isAnalyzerInstalled() {
        return analyzerInstalled;
    }

    /**
     * A pause, a stop, a camera switch or a rebind ends {@code request}.
     *
     * @return true when no frame had been claimed for it
     */
    boolean abort(Request request) {
        request.cancel();
        return pending.compareAndSet(request, null);
    }

    /**
     * The deadline of {@code request} has passed while it was still the active one.
     *
     * <p>The exchange below and the one in {@link #onFrame} are the same atomic operation on the
     * same reference, so exactly one of them takes the request: either a frame that arrived before
     * the deadline claimed it, or no frame will ever be claimed for it. This may run later than
     * the deadline itself - the main thread was busy - and a frame may have arrived in between:
     * that frame did not claim the request, and it does not count as a frame the stream delivered
     * in time.
     */
    Expiry expire(Request request) {
        boolean noFrameClaimed = pending.compareAndSet(request, null);
        request.cancel();
        if (!noFrameClaimed) {
            return Expiry.NOT_COMPLETED;
        }
        long first = firstFrameAtMs.get();
        boolean deliveredBeforeTheDeadline = first != NO_FRAME_YET && first < request.deadlineAtMs;
        return deliveredBeforeTheDeadline ? Expiry.NO_FRAME : Expiry.NO_FRAME_EVER;
    }

    /**
     * An idle release that was scheduled with {@code seq} is due.
     *
     * @return true when the caller has to clear the analyzer now: the generation is still the
     *         current one, no request was admitted since the release was scheduled, and none is
     *         pending. The analyzer then counts as not installed
     */
    boolean releaseIfIdle(long seq) {
        if (retired || !analyzerInstalled || seq != activitySeq || pending.get() != null) {
            return false;
        }
        analyzerInstalled = false;
        return true;
    }

    /**
     * The generation ends. Its analyzer is cleared by the caller on the generation's own use case;
     * from now on no request can be admitted here and no release is honoured.
     *
     * @return the request that was still waiting for a frame, now cancelled, or null
     */
    Request retire() {
        retired = true;
        analyzerInstalled = false;
        Request waiting = pending.getAndSet(null);
        if (waiting != null) {
            waiting.cancel();
        }
        return waiting;
    }

    boolean isRetired() {
        return retired;
    }

    /** @return true when this stream has delivered at least one frame, claimed or not */
    boolean hasSeenFrame() {
        return firstFrameAtMs.get() != NO_FRAME_YET;
    }

    /** @return true while a request waits for a frame */
    boolean isPending() {
        return pending.get() != null;
    }

    // ------------------------------------------------------------------ sample thread

    /**
     * One frame of the stream.
     *
     * <p>The frame is closed here on every path: when nobody waited for it, when it came too late
     * for the request that waits, when the request it was claimed for had been cancelled, when
     * copying it failed, and when copying it worked. Whatever the caller does next - crop, turn,
     * encode - works on the copy and holds no camera buffer.
     *
     * <p>A frame is claimed for the waiting request only when it arrived before that request's
     * deadline. One that arrives at the deadline or after it is not copied; the request stays
     * pending until its deadline is handled, which then finds that no frame came in time.
     *
     * @param arrivedAtMs when the frame reached the analyzer, on the clock the requests' deadlines
     *        are computed with
     * @param close closes the frame
     * @param copier copies what is needed out of the frame; called only for a claimed frame whose
     *        request is still wanted
     * @return what was claimed, or null for a frame nobody waited for
     */
    <C> Claim<C> onFrame(long arrivedAtMs, Runnable close, Copier<C> copier) {
        Request request = null;
        C copy = null;
        Throwable failure = null;
        try {
            firstFrameAtMs.compareAndSet(NO_FRAME_YET, arrivedAtMs);
            Request waiting = pending.get();
            // This is the moment a frame is claimed for a request: in time, and by the one
            // exchange an expiry or an abort would have to win instead.
            if (waiting != null && !waiting.isPastDeadline(arrivedAtMs) && pending.compareAndSet(waiting, null)) {
                request = waiting;
                if (!request.isCancelled()) {
                    copy = copier.copy();
                }
            }
        } catch (Throwable thrown) {
            failure = thrown;
        } finally {
            close.run();
        }
        return request != null ? new Claim<>(request, copy, failure) : null;
    }

    @Override
    public String toString() {
        return (
            "SampleRequestTracker{pending=" +
            pending.get() +
            ", frameSeen=" +
            hasSeenFrame() +
            ", seq=" +
            activitySeq +
            ", analyzer=" +
            analyzerInstalled +
            (retired ? ", retired" : "") +
            "}"
        );
    }
}
