package com.ahm.capacitor.camera.preview;

import java.io.File;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Framework-free owner of video recording: one recording at a time, from the accepted
 * {@code startRecordVideo()} to the outcome that one {@code stopRecordVideo()} collects.
 *
 * <p>The controller belongs to the plugin object, not to a preview session, so a recording that
 * is still being written when its preview is stopped, paused or replaced keeps its identity and
 * its outcome. It does no camera work itself: the session that started the recording is reached
 * through {@link Camera}, the plugin through {@link Host}. Every method runs on the main thread.
 *
 * <ul>
 *   <li><b>Identity.</b> Every accepted start gets a recording id from a counter here. An event of
 *       the recorder is acted on only when it carries the id of the recording that is current; a
 *       preview generation or session is never compared with it. The one exception: the late
 *       {@code Finalize} of a recording that was given up at a deadline deletes that recording's
 *       own file and does nothing else.
 *   <li><b>Two calls, each settled once.</b> A recording holds its own start call and its own
 *       stop call in two {@link PendingCallSlot}s. Whoever empties a slot settles its call;
 *       everything that comes later finds it empty, and what still runs for one recording cannot
 *       reach a call of the next. The stop slot is not among the calls a {@code stop()} of the
 *       preview or a pause rejects: only the recorder's {@code Finalize}, the finalise deadline or
 *       the destruction of the host settle it.
 *   <li><b>One microphone request at a time.</b> The system has one permission dialog and answers
 *       without saying whom. The controller remembers which recording a request was made for, also
 *       when that recording is cancelled meanwhile, and makes no second one before the first is
 *       answered. A recording that finds another one's request open waits for that answer: a grant
 *       holds for it too, a denial does not, and it then makes a request of its own. A recording
 *       without audio, or with the permission granted, never waits for any of this.
 *   <li><b>One way back to idle.</b> Whatever ends a recording - success, the duration limit, an
 *       error, either deadline, a start that threw or was cancelled, a refused permission - ends
 *       in {@link #finish}: it runs once per recording, cancels the recording's timers, decides
 *       what becomes of the file, hands the camera back ({@link Camera#onRecordingEnded}) and only
 *       then settles what is still waiting.
 *   <li><b>A stop call is answered when the camera can be used again.</b> Handing the camera back
 *       binds the idle use cases again, which takes a moment in which {@code capture()} is turned
 *       away as during any rebind. A {@code stopRecordVideo()} that waits for the recording is
 *       therefore settled when that preview shows frames - at once when nothing is being bound
 *       or the binding has failed already,
 *       when the host pauses, the preview is stopped or fails or the host is destroyed, and after
 *       {@link #HANDOVER_TIMEOUT_MS} at the latest. The recording itself is over before that:
 *       this wait decides only when its answer is given, never what the answer is.
 *   <li><b>One retained outcome.</b> A recording that ended without a stop call waiting for it -
 *       the limit was reached, the preview was stopped or paused - keeps its outcome, a path or an
 *       error, until one {@code stopRecordVideo()} collects it or another recording is accepted.
 *       A start that is turned away does not touch it.
 *   <li><b>Files.</b> A recording writes a file of its own, an {@link Output}, whose name no other
 *       recording is given before this one has let go of it - whether or not the file is still
 *       there. A usable file is never deleted, collected or not. The file of a start that was
 *       cancelled or failed is deleted, but not before its recorder has said {@code Finalize}, and
 *       only when it is certainly that recording's file: what is in doubt stays. A video may have
 *       waited in the cache for a while before a call collects it, so it is looked at once more
 *       at that moment, and a path is handed out only for a file that is still what the recorder
 *       left.
 * </ul>
 */
final class RecordingController {

    /** How long the preview, and then the recording use cases, may take to be ready. */
    static final long PREPARE_TIMEOUT_MS = 10_000L;
    /** How long the recorder may take to say that it has started. */
    static final long RECORD_START_TIMEOUT_MS = 5_000L;
    /** How long the recorder may take to say that the file is finished. */
    static final long RECORD_FINALIZE_TIMEOUT_MS = 5_000L;
    /** How many recordings given up at a deadline are remembered for the sake of their file. */
    static final int MAX_ABANDONED = 8;
    /**
     * How long a recording waits for an answer about the microphone while the host is resumed. The
     * dialog pauses the host, so this never limits the user: it ends a wait nothing will end.
     */
    static final long MICROPHONE_ANSWER_TIMEOUT_MS = 10_000L;
    /** How long the answer of a stop call waits for the idle preview to show frames again. */
    static final long HANDOVER_TIMEOUT_MS = 5_000L;

    static final String ERROR_NOT_RUNNING = "Camera is not running";
    static final String ERROR_ALREADY_RECORDING = "a video recording is already in progress";
    static final String ERROR_NOT_RECORDING = "no video recording in progress";
    static final String ERROR_STOP_IN_PROGRESS = "a video recording stop is already in progress";
    static final String ERROR_MICROPHONE_DENIED = "Permission failed: user denied access to microphone.";
    static final String ERROR_MICROPHONE_NOT_DECLARED =
        "the app does not declare the RECORD_AUDIO permission: add it to AndroidManifest.xml, or start the preview with disableAudio";
    static final String ERROR_STOPPED_BEFORE_STARTED = "camera stopped before the recording started";
    static final String ERROR_PAUSED_BEFORE_STARTED = "camera preview was paused before the recording started";
    static final String ERROR_CANCELLED_BEFORE_STARTED = "video recording was stopped before it started";
    static final String ERROR_START_FAILED_PREFIX = "failed to start video recording: ";
    static final String ERROR_STOP_FAILED_PREFIX = "failed to stop video recording: ";
    static final String ERROR_START_TIMEOUT = "video recording did not start within " + RECORD_START_TIMEOUT_MS + "ms";
    static final String ERROR_FINALIZE_TIMEOUT = "video recording did not finalise within " + RECORD_FINALIZE_TIMEOUT_MS + "ms";
    static final String ERROR_DESTROYED = "camera preview was destroyed before the recording was finalised";
    static final String ERROR_NOT_READY_IN_TIME = "the camera was not ready within " + PREPARE_TIMEOUT_MS + "ms";
    static final String ERROR_MICROPHONE_NOT_GRANTED = "microphone permission is not granted";
    static final String ERROR_MICROPHONE_NOT_ANSWERED =
        "the microphone permission request was not answered within " + MICROPHONE_ANSWER_TIMEOUT_MS + "ms";
    /** What {@code flip()} is told while a recording is not idle. */
    static final String ERROR_FLIP_WHILE_RECORDING = "a video recording is in progress";
    /** What {@code captureSample()} is told while a recording is not idle. */
    static final String ERROR_SAMPLE_WHILE_RECORDING = "captureSample is not available while recording";

    enum State {
        /** No recording. An outcome of the last one may be waiting to be collected. */
        IDLE,
        /** The start is claimed and waits for an answer about the microphone permission. */
        AWAITING_PERMISSION,
        /** Waiting for the preview to be ready, then for the recording use cases to be bound and ready. */
        PREPARING,
        /** The recorder was started and has not said so yet. */
        STARTING,
        /** The recorder said {@code Start}; the start call is resolved. */
        RECORDING,
        /** The recorder was asked to stop, or lost its camera; waiting for {@code Finalize}. */
        FINALIZING
    }

    /** The plugin's side: the calls, the microphone permission, time and the log. */
    interface Host {
        void resolveStart(String callbackId);

        void resolveStop(String callbackId, String videoFilePath);

        void reject(String callbackId, String message);

        /** @return whether the app's manifest declares the microphone permission */
        boolean isMicrophoneDeclared();

        /** @return whether the microphone permission is granted now */
        boolean isMicrophoneGranted();

        /** Asks the user for the microphone permission, alone. Answered by {@link #onMicrophoneAnswer()}. */
        void requestMicrophone();

        /** @return a token for {@link #cancel} */
        Object schedule(Runnable task, long delayMs);

        void cancel(Object scheduled);

        void log(String line);
    }

    /** The preview session a recording was started on. */
    interface Camera {
        /** @return null when the preview is resumed and ready, otherwise the message a call is rejected with */
        String notReadyToRecord();

        /** @return null when no other operation owns the camera, otherwise the message the start is rejected with */
        String busy();

        /** @return true when the preview was started with {@code disableAudio} */
        boolean isAudioDisabled();

        /**
         * Binds the use cases a recording needs, as a new generation. Answered, later, by
         * {@link #onRecordingSetReady} or {@link #onRecordingSetFailed} - or by nothing, which the
         * controller's own deadline ends.
         */
        void bindRecordingSet(long id);

        /**
         * Prepares and starts the recorder of the bound recording generation. Its events arrive
         * as {@link #onStarted} and {@link #onFinalized} with this id.
         *
         * @param durationLimitMs 0 for none
         * @throws RuntimeException whatever preparing or starting threw; nothing is recording then
         */
        Handle startRecorder(long id, File output, long durationLimitMs, boolean audio);

        /** The recorder said {@code Start}. This is where {@code withFlash} lights the torch. */
        void onRecordingStarted(long id, boolean withFlash);

        /**
         * The recording with this id is over, whichever way: put out a light it lit and, when the
         * recording use cases are still bound on a session that is live and resumed, bind the idle
         * ones again. Called once per recording that was accepted.
         *
         * @param previewStays false when the preview is being paused, stopped or destroyed in this
         *        same turn: its camera goes right after this call, and nothing is bound for it
         * @return true when the idle preview of a live, resumed session is on its way and does not
         *         show frames yet: {@link #onPreviewReady}, {@link #onPreviewFailed}, a pause or
         *         a stop of the preview follows. False when there is nothing to wait for - also
         *         when the idle use cases were asked for and could not be bound
         */
        boolean onRecordingEnded(long id, boolean previewStays);
    }

    /** The recorder's handle of one recording that was started. */
    interface Handle {
        void stop();

        void close();
    }

    /** Where recordings are written. */
    interface Files {
        /** @return a new, empty file that no other recording has, and whose name none is given while this one holds it */
        Output reserve() throws IOException;
    }

    /**
     * The file of one recording. Its name is the recording's until {@link #discard} or
     * {@link #release}, even when the file itself is removed by somebody else meanwhile.
     */
    interface Output {
        File file();

        /**
         * The recorder has finished: notes what it left.
         *
         * @return whether that is a file with something in it
         */
        boolean complete();

        /** @return whether the file is still there and still what {@link #complete} noted */
        boolean isIntact();

        /**
         * Deletes the file when it is certainly this recording's, and lets go of its name.
         *
         * @return what became of the file, for the log
         */
        String discard();

        /** Lets go of the name. The file, if there is one, stays. */
        void release();
    }

    /** What a finished recording left: a file, or the reason why there is none. */
    static final class Outcome {

        /** The video, or null. */
        final Output output;
        /** The absolute path of the video, or null. */
        final String path;
        /** The message a {@code stopRecordVideo()} is rejected with, or null. */
        final String error;

        private Outcome(Output output, String error) {
            this.output = output;
            this.path = output != null ? output.file().getAbsolutePath() : null;
            this.error = error;
        }

        static Outcome success(Output output) {
            return new Outcome(output, null);
        }

        static Outcome failure(String error) {
            return new Outcome(null, error);
        }

        boolean isSuccess() {
            return output != null;
        }

        @Override
        public String toString() {
            return path != null ? "success(" + path + ")" : "error(" + error + ")";
        }
    }

    /** What becomes of a recording's file when the recording ends. */
    private enum FileFate {
        /** It is the outcome's, or there is none yet. */
        KEEP,
        /** Nobody writes it any more and nobody is given it. */
        DELETE,
        /** Its recorder has not said {@code Finalize}: that event deletes it, and nothing else does. */
        LEAVE_TO_LATE_FINALIZE,
        /** Its recorder has not said {@code Finalize}, and the file stays: that event lets go of the name. */
        KEEP_AFTER_LATE_FINALIZE
    }

    /** The file of a recording that ended before its recorder said {@code Finalize}. */
    private static final class Left {

        final Output output;
        final boolean delete;

        Left(Output output, boolean delete) {
            this.output = output;
            this.delete = delete;
        }
    }

    /** The answer of a stop call that is given when the idle preview is back. */
    private static final class Handover {

        final long id;
        final Camera camera;
        final String callbackId;
        final Outcome outcome;
        Object timer;

        Handover(long id, Camera camera, String callbackId, Outcome outcome) {
            this.id = id;
            this.camera = camera;
            this.callbackId = callbackId;
            this.outcome = outcome;
        }
    }

    /** One accepted start. */
    private static final class Attempt {

        final long id;
        final Camera camera;
        final boolean audio;
        final boolean withFlash;
        final long durationLimitMs;
        /** The calls of this recording, and of no other: a call that is settled leaves its slot empty. */
        final PendingCallSlot startCall = new PendingCallSlot("startRecordVideo");
        final PendingCallSlot stopCall = new PendingCallSlot("stopRecordVideo");

        /** PREPARING: the preview is not ready (after the permission dialog); waiting for it. */
        boolean waitingForPreview;
        /** PREPARING: the recording use cases were asked for. */
        boolean binding;
        Output output;
        /** The strong reference that keeps the recorder's recording alive while it is ours. */
        Handle handle;
        /** A stop was wanted before {@link Camera#startRecorder} had returned the handle. */
        boolean stopWanted;
        /** The app is told that this recording did not start: its file is nobody's. */
        boolean discard;
        /**
         * Why the start was given up while its recorder was starting, or null. Set before the
         * recorder is told: its {@code Finalize} may come from inside that call, and the start is
         * rejected with this reason then, not with one that the event suggests.
         */
        String cancelReason;
        Object microphoneTimer;
        Object prepareTimer;
        Object startTimer;
        Object finalizeTimer;

        Attempt(long id, Camera camera, boolean audio, boolean withFlash, long durationLimitMs) {
            this.id = id;
            this.camera = camera;
            this.audio = audio;
            this.withFlash = withFlash;
            this.durationLimitMs = durationLimitMs;
        }
    }

    private static final Host NO_HOST = new Host() {
        @Override
        public void resolveStart(String callbackId) {}

        @Override
        public void resolveStop(String callbackId, String videoFilePath) {}

        @Override
        public void reject(String callbackId, String message) {}

        @Override
        public boolean isMicrophoneDeclared() {
            return false;
        }

        @Override
        public boolean isMicrophoneGranted() {
            return false;
        }

        @Override
        public void requestMicrophone() {}

        @Override
        public Object schedule(Runnable task, long delayMs) {
            return null;
        }

        @Override
        public void cancel(Object scheduled) {}

        @Override
        public void log(String line) {}
    };

    private Host host;
    private final Files files;
    private State state = State.IDLE;
    private Attempt current;
    /** Not null while the answer of a stop call waits for the idle preview; the state is IDLE then. */
    private Handover handover;
    private Outcome retained;
    /** The preview that is told to go in the call that runs now, or null: its camera is not handed back to be bound again. */
    private Camera leaving;
    private long ids;
    private boolean destroyed;
    /** Between {@link #onHostPause} and {@link #onHostResume}: what the user is shown then is not timed. */
    private boolean hostPaused;
    /**
     * The recording the open microphone request was made for, or 0 when none is open. It outlives
     * that recording: the system answers a request whoever made it, and whether or not it still waits.
     */
    private long microphoneRequestOf;
    /** Recordings that ended before their recorder said {@code Finalize}: id to what that event does with the file. */
    private final LinkedHashMap<Long, Left> abandoned = new LinkedHashMap<>();

    RecordingController(Host host, Files files) {
        this.host = host;
        this.files = files;
    }

    State state() {
        return state;
    }

    /** @return true when no recording is under way and no stop call waits for its answer */
    boolean isIdle() {
        return state == State.IDLE && handover == null;
    }

    /** @return true while the answer of a stop call waits for the idle preview to be back */
    boolean isHandingOver() {
        return handover != null;
    }

    /** @return the id of the recording that is not idle, or 0 */
    long currentId() {
        return current != null ? current.id : 0L;
    }

    /** @return true while an outcome waits for a {@code stopRecordVideo()} */
    boolean hasRetainedOutcome() {
        return retained != null;
    }

    /** @return how many recordings that ended without their {@code Finalize} are remembered for the sake of their file */
    int abandonedCount() {
        return abandoned.size();
    }

    /** @return the id of the recording the open microphone request was made for, or 0 when none is open */
    long microphoneRequestOf() {
        return microphoneRequestOf;
    }

    // ------------------------------------------------------------------ the two calls

    /**
     * {@code startRecordVideo()}.
     *
     * @param camera the session whose camera is running, or null when there is none
     * @param maxDurationMs the limit in milliseconds; 0 or less for none
     */
    void start(String callbackId, boolean withFlash, long maxDurationMs, Camera camera) {
        if (state != State.IDLE || handover != null) {
            rejectCall("start", callbackId, ERROR_ALREADY_RECORDING);
            return;
        }
        if (camera == null || destroyed) {
            rejectCall("start", callbackId, ERROR_NOT_RUNNING);
            return;
        }
        String refusal = camera.notReadyToRecord();
        if (refusal == null) {
            refusal = camera.busy();
        }
        if (refusal != null) {
            rejectCall("start", callbackId, refusal);
            return;
        }
        Attempt attempt = new Attempt(ids + 1L, camera, !camera.isAudioDisabled(), withFlash, Math.max(0L, maxDurationMs));
        if (!attempt.startCall.claim(callbackId)) {
            rejectCall("start", callbackId, ERROR_ALREADY_RECORDING);
            return;
        }

        // Accepted. From here on the call is settled through its slot, once.
        ids = attempt.id;
        current = attempt;
        if (retained != null) {
            // Another recording begins: the outcome nobody collected is given up. Its file stays.
            host.log("recording #" + attempt.id + " replaces an outcome that was not collected: " + describe(retained));
            letGoOf(retained);
            retained = null;
        }
        host.log(
            "recording #" +
                attempt.id +
                " accepted audio=" +
                attempt.audio +
                " withFlash=" +
                attempt.withFlash +
                " maxDurationMs=" +
                attempt.durationLimitMs
        );

        if (attempt.audio && !host.isMicrophoneGranted()) {
            if (!host.isMicrophoneDeclared()) {
                // Asking would be answered "denied" without a dialog; the app has to change.
                state = State.PREPARING;
                finish(attempt, ERROR_MICROPHONE_NOT_DECLARED, null, FileFate.KEEP);
                return;
            }
            // Claimed before the dialog, so that a second start during it is turned away.
            enter(attempt, State.AWAITING_PERMISSION);
            if (microphoneRequestOf != 0L) {
                host.log(
                    "recording #" + attempt.id + " waits for the answer to the microphone request of recording #" + microphoneRequestOf
                );
                limitMicrophoneWait(attempt);
                return;
            }
            requestMicrophone(attempt);
            return;
        }
        prepare(attempt);
    }

    /** {@code stopRecordVideo()} with a camera running. */
    void stop(String callbackId) {
        stop(callbackId, true);
    }

    /**
     * {@code stopRecordVideo()}. What a recording left is handed out with or without a camera.
     *
     * @param cameraRunning false when no preview is running. It decides one thing only: with
     *        nothing recording and nothing retained the call is rejected as it always was without
     *        a camera, and not as a call that found a camera with nothing to stop
     */
    void stop(String callbackId, boolean cameraRunning) {
        Attempt attempt = current;
        switch (state) {
            case IDLE:
                if (handover != null) {
                    // The stop call that ended the recording has not had its answer yet.
                    rejectCall("stop", callbackId, ERROR_STOP_IN_PROGRESS);
                    return;
                }
                Outcome outcome = retained;
                retained = null;
                if (outcome == null) {
                    rejectCall("stop", callbackId, cameraRunning ? ERROR_NOT_RECORDING : ERROR_NOT_RUNNING);
                } else {
                    host.log("recording: the retained outcome is collected: " + describe(outcome));
                    settleStop(callbackId, outcome);
                }
                return;
            case AWAITING_PERMISSION:
            case PREPARING:
                // The start is cancelled; nothing was recording, so there is nothing to stop.
                finish(attempt, ERROR_CANCELLED_BEFORE_STARTED, null, FileFate.DELETE);
                rejectCall("stop", callbackId, ERROR_NOT_RECORDING);
                return;
            case STARTING:
                cancelStart(attempt, ERROR_CANCELLED_BEFORE_STARTED);
                rejectCall("stop", callbackId, ERROR_NOT_RECORDING);
                return;
            case RECORDING:
                if (!attempt.stopCall.claim(callbackId)) {
                    rejectCall("stop", callbackId, ERROR_STOP_IN_PROGRESS);
                    return;
                }
                beginFinalizing(attempt, "stopRecordVideo");
                return;
            case FINALIZING:
            default:
                if (attempt.discard) {
                    // The app was told that this recording never started.
                    rejectCall("stop", callbackId, ERROR_NOT_RECORDING);
                    return;
                }
                if (!attempt.stopCall.claim(callbackId)) {
                    rejectCall("stop", callbackId, ERROR_STOP_IN_PROGRESS);
                    return;
                }
                // The recorder was asked to stop when the preview was paused or stopped; this
                // call gets what its Finalize, or the deadline that is already running, decides.
                host.log("recording #" + attempt.id + " stop call waits for the recorder to finalise");
                return;
        }
    }

    // ------------------------------------------------------------------ the microphone permission

    /** Asks for the microphone for {@code attempt}. Called only while no request is open. */
    private void requestMicrophone(Attempt attempt) {
        microphoneRequestOf = attempt.id;
        host.log("recording #" + attempt.id + " asks for the microphone");
        try {
            host.requestMicrophone();
        } catch (RuntimeException failure) {
            // Nothing was asked, so nothing will be answered: the next recording may ask.
            if (microphoneRequestOf == attempt.id) {
                microphoneRequestOf = 0L;
            }
            if (current == attempt && state == State.AWAITING_PERMISSION) {
                finish(attempt, ERROR_START_FAILED_PREFIX + CaptureCoordinator.describe(failure), null, FileFate.KEEP);
            }
            return;
        }
        limitMicrophoneWait(attempt);
    }

    /**
     * The open microphone request was answered, or abandoned by the system, which answers it as
     * well. Neither the call nor its value says which request this is about; there is only ever
     * one, and {@link #microphoneRequestOf} knows whose. What the answer is, is read from the
     * permission itself.
     */
    void onMicrophoneAnswer() {
        long askedFor = microphoneRequestOf;
        microphoneRequestOf = 0L;
        Attempt attempt = current;
        if (attempt == null || state != State.AWAITING_PERMISSION) {
            host.log("recording: a microphone permission answer with no recording waiting for it; ignored");
            return;
        }
        if (host.isMicrophoneGranted()) {
            prepare(attempt);
            return;
        }
        if (askedFor == attempt.id) {
            finish(attempt, ERROR_MICROPHONE_DENIED, null, FileFate.KEEP);
            return;
        }
        // The user turned down a recording that had been given up. This one has not been asked about.
        host.log("recording #" + attempt.id + " is not what the microphone was denied for (recording #" + askedFor + ")");
        requestMicrophone(attempt);
    }

    /** Ends a wait for an answer that does not come. Not timed while the host is paused, as it is by the dialog. */
    private void limitMicrophoneWait(final Attempt attempt) {
        cancel(attempt.microphoneTimer);
        attempt.microphoneTimer = null;
        if (hostPaused || current != attempt || state != State.AWAITING_PERMISSION) {
            return;
        }
        attempt.microphoneTimer = host.schedule(
            new Runnable() {
                @Override
                public void run() {
                    if (current == attempt && state == State.AWAITING_PERMISSION) {
                        // The request stays open: its answer, if it ever comes, is not taken for another's.
                        finish(attempt, ERROR_START_FAILED_PREFIX + ERROR_MICROPHONE_NOT_ANSWERED, null, FileFate.KEEP);
                    }
                }
            },
            MICROPHONE_ANSWER_TIMEOUT_MS
        );
    }

    // ------------------------------------------------------------------ preparing

    private void prepare(Attempt attempt) {
        cancel(attempt.microphoneTimer);
        attempt.microphoneTimer = null;
        enter(attempt, State.PREPARING);
        bindWhenReady(attempt);
    }

    /**
     * Binds the recording use cases when the preview is ready. After the permission dialog it is
     * not: the dialog paused the host, and the preview comes back on its own.
     */
    private void bindWhenReady(final Attempt attempt) {
        cancel(attempt.prepareTimer);
        attempt.prepareTimer = host.schedule(
            new Runnable() {
                @Override
                public void run() {
                    onPrepareDeadline(attempt);
                }
            },
            PREPARE_TIMEOUT_MS
        );
        if (attempt.camera.notReadyToRecord() != null) {
            attempt.waitingForPreview = true;
            host.log("recording #" + attempt.id + " waits for the preview to be ready");
            return;
        }
        attempt.waitingForPreview = false;
        String busy = attempt.camera.busy();
        if (busy != null) {
            finish(attempt, busy, null, FileFate.KEEP);
            return;
        }
        attempt.binding = true;
        try {
            attempt.camera.bindRecordingSet(attempt.id);
        } catch (RuntimeException failure) {
            if (current == attempt) {
                finish(attempt, ERROR_START_FAILED_PREFIX + CaptureCoordinator.describe(failure), null, FileFate.KEEP);
            }
        }
    }

    /** The idle preview of {@code camera} is ready on a resumed host. */
    void onPreviewReady(Camera camera) {
        handOver(camera, "the idle preview is back");
        Attempt attempt = current;
        if (attempt == null || attempt.camera != camera || state != State.PREPARING || !attempt.waitingForPreview) {
            return;
        }
        bindWhenReady(attempt);
    }

    /** The recording generation of {@code id} shows frames: the recorder can be started. */
    void onRecordingSetReady(Camera camera, long id) {
        final Attempt attempt = current;
        if (attempt == null || attempt.id != id || attempt.camera != camera || state != State.PREPARING || !attempt.binding) {
            return;
        }
        cancel(attempt.prepareTimer);
        attempt.prepareTimer = null;

        Output output;
        try {
            output = files.reserve();
        } catch (IOException | RuntimeException failure) {
            finish(attempt, ERROR_START_FAILED_PREFIX + CaptureCoordinator.describe(failure), null, FileFate.KEEP);
            return;
        }
        attempt.output = output;
        // The state is the one the recorder's events belong to before the recorder exists, so
        // that an event delivered from inside the call below finds it.
        enter(attempt, State.STARTING);
        attempt.startTimer = host.schedule(
            new Runnable() {
                @Override
                public void run() {
                    onStartDeadline(attempt);
                }
            },
            RECORD_START_TIMEOUT_MS
        );

        Handle handle;
        try {
            handle = attempt.camera.startRecorder(attempt.id, output.file(), attempt.durationLimitMs, attempt.audio);
            if (handle == null) {
                throw new IllegalStateException("the recorder returned no recording");
            }
        } catch (RuntimeException failure) {
            if (current == attempt) {
                // Nothing is recording: the file is nobody's and no recorder will write it.
                finish(attempt, ERROR_START_FAILED_PREFIX + reasonOf(failure), null, FileFate.DELETE);
            }
            return;
        }
        if (current != attempt) {
            // The recording ended while the call above ran - its Finalize came from inside it.
            closeQuietly(attempt.id, handle);
            return;
        }
        attempt.handle = handle;
        if (attempt.stopWanted) {
            String failure = stopRecorder(attempt);
            if (failure != null && current == attempt) {
                giveUp(attempt, ERROR_STOP_FAILED_PREFIX + failure);
            }
        }
    }

    /** The recording use cases of {@code id} could not be bound, or the session gave them up. */
    void onRecordingSetFailed(Camera camera, long id, String reason) {
        Attempt attempt = current;
        if (attempt == null || attempt.id != id || attempt.camera != camera || state != State.PREPARING) {
            return;
        }
        finish(attempt, ERROR_START_FAILED_PREFIX + reason, null, FileFate.KEEP);
    }

    private void onPrepareDeadline(Attempt attempt) {
        if (current != attempt || state != State.PREPARING) {
            return;
        }
        finish(attempt, ERROR_START_FAILED_PREFIX + ERROR_NOT_READY_IN_TIME, null, FileFate.KEEP);
    }

    // ------------------------------------------------------------------ the recorder's events

    /** {@code VideoRecordEvent.Start} of the recording with {@code id}. */
    void onStarted(long id) {
        Attempt attempt = current;
        if (attempt == null || attempt.id != id || state != State.STARTING) {
            // Another recording's event, a second Start, or the Start of a start that was
            // cancelled meanwhile: nothing is resolved by it.
            return;
        }
        cancel(attempt.startTimer);
        attempt.startTimer = null;
        enter(attempt, State.RECORDING);
        String callbackId = attempt.startCall.consume();
        try {
            attempt.camera.onRecordingStarted(attempt.id, attempt.withFlash);
        } catch (RuntimeException failure) {
            host.log("recording #" + attempt.id + " the camera could not be told about the start: " + CaptureCoordinator.describe(failure));
        }
        if (callbackId != null) {
            host.log("recording #" + attempt.id + " start resolved");
            host.resolveStart(callbackId);
        }
    }

    /**
     * {@code VideoRecordEvent.Finalize} of the recording with {@code id}.
     *
     * @param error the event's error code
     * @param audioState the state of the audio in the event's statistics
     */
    void onFinalized(long id, int error, int audioState) {
        Attempt attempt = current;
        if (attempt == null || attempt.id != id) {
            Left left = abandoned.remove(id);
            if (left != null) {
                // Given up at a deadline, or ended by the destruction of the host: only its file is left.
                String name = left.output.file().getName();
                String fate = "stays";
                if (left.delete) {
                    fate = left.output.discard();
                } else {
                    left.output.release();
                }
                host.log("recording #" + id + " finalised late (" + RecordingResult.nameOf(error) + "); its file " + name + " " + fate);
            }
            return;
        }
        host.log("recording #" + id + " finalised " + RecordingResult.nameOf(error) + " in " + state);
        Handle handle = attempt.handle;
        switch (state) {
            case STARTING:
                // Finalised before it started: never a video, whatever the code says.
                finish(attempt, RecordingResult.ERROR_FAILED_PREFIX + RecordingResult.nameOf(error), null, FileFate.DELETE);
                break;
            case RECORDING:
            case FINALIZING:
                if (attempt.discard) {
                    finish(attempt, null, null, FileFate.DELETE);
                    break;
                }
                Outcome outcome = RecordingResult.classify(error, attempt.audio, audioState, attempt.output);
                finish(attempt, null, outcome, outcome.isSuccess() ? FileFate.KEEP : FileFate.DELETE);
                break;
            default:
                // No recorder exists in the other states.
                return;
        }
        // The recorder is done with this recording. Closing it now changes nothing about the file:
        // it tells the recording object that it was let go on purpose, which one that ended by
        // itself - at its duration limit, or with its source - would otherwise report as a leak
        // when it is collected.
        closeQuietly(id, handle);
    }

    // ------------------------------------------------------------------ the host and the preview

    /** The host is resumed. Called whether or not a preview is running. */
    void onHostResume() {
        hostPaused = false;
        if (current != null && state == State.AWAITING_PERMISSION) {
            // An answer is delivered before the host is resumed. None came: the request of this
            // recording, or of the one before it, is still open.
            limitMicrophoneWait(current);
        }
    }

    /** The host is pausing. Called before the session is told, in the same turn; {@code camera} is null without one. */
    void onHostPause(Camera camera) {
        hostPaused = true;
        if (current != null) {
            cancel(current.microphoneTimer);
            current.microphoneTimer = null;
        }
        handOver(camera, "the host is pausing");
        Attempt attempt = current;
        if (attempt == null || attempt.camera != camera) {
            return;
        }
        leaving = camera;
        try {
            switch (state) {
                case PREPARING:
                    finish(attempt, ERROR_PAUSED_BEFORE_STARTED, null, FileFate.DELETE);
                    return;
                case STARTING:
                    cancelStart(attempt, ERROR_PAUSED_BEFORE_STARTED);
                    return;
                case RECORDING:
                    // The stop is asked for first; the camera goes right after, and neither waits.
                    beginFinalizing(attempt, "pause");
                    return;
                default:
                    // AWAITING_PERMISSION: the dialog itself pauses the host. FINALIZING: already asked.
                    return;
            }
        } finally {
            leaving = null;
        }
    }

    /** The preview of {@code camera} is being stopped by {@code stop()}. Called before the session is closed. */
    void onPreviewStopping(Camera camera) {
        handOver(camera, "the preview is being stopped");
        Attempt attempt = current;
        if (attempt == null || attempt.camera != camera) {
            return;
        }
        leaving = camera;
        try {
            switch (state) {
                case AWAITING_PERMISSION:
                case PREPARING:
                    finish(attempt, ERROR_STOPPED_BEFORE_STARTED, null, FileFate.DELETE);
                    return;
                case STARTING:
                    cancelStart(attempt, ERROR_STOPPED_BEFORE_STARTED);
                    return;
                case RECORDING:
                    beginFinalizing(attempt, "stop");
                    return;
                default:
                    return;
            }
        } finally {
            leaving = null;
        }
    }

    /** The preview of {@code camera} failed: it has no camera to record from any more. */
    void onPreviewFailed(Camera camera, String reason) {
        handOver(camera, "the preview failed");
        Attempt attempt = current;
        if (attempt == null || attempt.camera != camera) {
            return;
        }
        switch (state) {
            case PREPARING:
                finish(attempt, ERROR_START_FAILED_PREFIX + reason, null, FileFate.DELETE);
                return;
            case STARTING:
                cancelStart(attempt, ERROR_START_FAILED_PREFIX + reason);
                return;
            case RECORDING:
                beginFinalizing(attempt, "failed preview");
                return;
            default:
                return;
        }
    }

    /**
     * The host is being destroyed. Nothing can be told to it afterwards: what waits is rejected
     * now, and the controller lets go of the plugin. A recorder that is still writing finishes on
     * its own. The file of a start that was never confirmed is deleted when it does; the file of
     * a recording that had started stays in the cache directory, as one that nobody collected
     * always has.
     */
    void onDestroy() {
        destroyed = true;
        if (handover != null) {
            // The recording is finished and its answer is known: it is given, not rejected.
            handOver(handover.camera, "the host is being destroyed");
        }
        Attempt attempt = current;
        if (attempt != null) {
            switch (state) {
                case AWAITING_PERMISSION:
                case PREPARING:
                    finish(attempt, ERROR_STOPPED_BEFORE_STARTED, null, FileFate.DELETE);
                    break;
                case STARTING:
                    attempt.discard = true;
                    attempt.cancelReason = ERROR_STOPPED_BEFORE_STARTED;
                    stopRecorder(attempt);
                    finish(attempt, ERROR_STOPPED_BEFORE_STARTED, null, FileFate.LEAVE_TO_LATE_FINALIZE);
                    break;
                case RECORDING:
                    stopRecorder(attempt);
                    finish(attempt, null, Outcome.failure(ERROR_DESTROYED), FileFate.KEEP_AFTER_LATE_FINALIZE);
                    break;
                case FINALIZING:
                default:
                    finish(
                        attempt,
                        null,
                        attempt.discard ? null : Outcome.failure(ERROR_DESTROYED),
                        attempt.discard ? FileFate.LEAVE_TO_LATE_FINALIZE : FileFate.KEEP_AFTER_LATE_FINALIZE
                    );
                    break;
            }
        }
        if (retained != null) {
            letGoOf(retained);
            retained = null;
        }
        microphoneRequestOf = 0L;
        host = NO_HOST;
    }

    // ------------------------------------------------------------------ transitions

    /**
     * STARTING: the start is given up. The recorder is stopped; what it wrote is nobody's. The
     * recorder may finalise before {@code stop()} returns, and the start call is rejected then,
     * with {@code message}, by {@link #finish}; whatever that rejection sets off - another
     * recording, even - is none of this method's business any more.
     */
    private void cancelStart(Attempt attempt, String message) {
        cancel(attempt.startTimer);
        attempt.startTimer = null;
        attempt.discard = true;
        attempt.cancelReason = message;
        enter(attempt, State.FINALIZING);
        armFinalizeDeadline(attempt);
        String failure = stopRecorder(attempt);
        if (failure != null) {
            // Neither stop() nor close() worked: nothing more will be heard of this recorder.
            finish(attempt, message, null, FileFate.LEAVE_TO_LATE_FINALIZE);
            return;
        }
        String callbackId = attempt.startCall.consume();
        if (callbackId != null) {
            rejectCall("start #" + attempt.id, callbackId, message);
        }
    }

    /** RECORDING: the recorder is asked to stop and given a bounded time to say {@code Finalize}. */
    private void beginFinalizing(Attempt attempt, String why) {
        enter(attempt, State.FINALIZING);
        host.log("recording #" + attempt.id + " stop requested (" + why + ")");
        armFinalizeDeadline(attempt);
        String failure = stopRecorder(attempt);
        if (failure != null && current == attempt) {
            giveUp(attempt, ERROR_STOP_FAILED_PREFIX + failure);
        }
    }

    private void armFinalizeDeadline(final Attempt attempt) {
        cancel(attempt.finalizeTimer);
        attempt.finalizeTimer = host.schedule(
            new Runnable() {
                @Override
                public void run() {
                    onFinalizeDeadline(attempt);
                }
            },
            RECORD_FINALIZE_TIMEOUT_MS
        );
    }

    private void onStartDeadline(Attempt attempt) {
        if (current != attempt || state != State.STARTING) {
            return;
        }
        cancelStart(attempt, ERROR_START_TIMEOUT);
    }

    private void onFinalizeDeadline(Attempt attempt) {
        if (current != attempt || state != State.FINALIZING) {
            return;
        }
        closeQuietly(attempt.id, attempt.handle);
        giveUp(attempt, ERROR_FINALIZE_TIMEOUT);
    }

    /** FINALIZING: nothing more is waited for. The file is left to the recorder's late {@code Finalize}. */
    private void giveUp(Attempt attempt, String message) {
        finish(attempt, null, attempt.discard ? null : Outcome.failure(message), FileFate.LEAVE_TO_LATE_FINALIZE);
    }

    /**
     * Asks the recorder to stop.
     *
     * @return null when it was asked, or will be as soon as its handle exists; otherwise why
     *         neither {@code stop()} nor {@code close()} could be called
     */
    private String stopRecorder(Attempt attempt) {
        Handle handle = attempt.handle;
        if (handle == null) {
            attempt.stopWanted = true;
            return null;
        }
        attempt.stopWanted = false;
        try {
            handle.stop();
            return null;
        } catch (RuntimeException stopFailure) {
            host.log("recording #" + attempt.id + " stop() threw " + CaptureCoordinator.describe(stopFailure) + "; closing instead");
            try {
                handle.close();
                return null;
            } catch (RuntimeException closeFailure) {
                host.log("recording #" + attempt.id + " close() threw " + CaptureCoordinator.describe(closeFailure));
                return CaptureCoordinator.describe(stopFailure);
            }
        }
    }

    private void closeQuietly(long id, Handle handle) {
        if (handle == null) {
            return;
        }
        try {
            handle.close();
        } catch (RuntimeException failure) {
            host.log("recording #" + id + " close() threw " + CaptureCoordinator.describe(failure));
        }
    }

    /**
     * The one way a recording that was accepted ends. Runs once per recording: a second caller
     * finds another recording current, or none.
     *
     * @param startRejection what the start call is rejected with when it is still waiting; the
     *        reason its start was cancelled for, when there is one, comes first
     * @param outcome what the recording left, or null when the app was told that it never started
     */
    private void finish(Attempt attempt, String startRejection, Outcome outcome, FileFate fate) {
        if (current != attempt) {
            return;
        }
        cancel(attempt.microphoneTimer);
        cancel(attempt.prepareTimer);
        cancel(attempt.startTimer);
        cancel(attempt.finalizeTimer);
        attempt.microphoneTimer = null;
        attempt.prepareTimer = null;
        attempt.startTimer = null;
        attempt.finalizeTimer = null;

        State from = state;
        current = null;
        state = State.IDLE;
        attempt.handle = null;
        String startCall = attempt.startCall.consume();
        String stopCall = attempt.stopCall.consume();

        if (attempt.output != null) {
            if (fate == FileFate.DELETE) {
                String name = attempt.output.file().getName();
                host.log("recording #" + attempt.id + " its file " + name + " " + attempt.output.discard());
            } else if (fate != FileFate.KEEP) {
                remember(attempt.id, new Left(attempt.output, fate == FileFate.LEAVE_TO_LATE_FINALIZE));
            }
        }
        if (outcome != null && stopCall == null) {
            if (destroyed) {
                letGoOf(outcome);
            } else {
                retained = outcome;
            }
        }
        host.log(
            "recording #" +
                attempt.id +
                " ended in " +
                from +
                (outcome != null ? " outcome=" + describe(outcome) + (stopCall == null && !destroyed ? " (retained)" : "") : " no outcome")
        );

        // The camera is handed back before anything is settled, so that a call made from inside
        // a settlement finds the camera and the controller as they are from now on.
        boolean previewComingBack = false;
        try {
            previewComingBack = attempt.camera.onRecordingEnded(attempt.id, !destroyed && attempt.camera != leaving);
        } catch (RuntimeException failure) {
            host.log("recording #" + attempt.id + " the camera could not be handed back: " + CaptureCoordinator.describe(failure));
        }

        if (startCall != null) {
            String reason = attempt.cancelReason != null ? attempt.cancelReason : startRejection;
            rejectCall("start #" + attempt.id, startCall, reason != null ? reason : ERROR_START_FAILED_PREFIX + "unknown error");
        }
        if (stopCall != null) {
            Outcome answer = outcome != null ? outcome : Outcome.failure(ERROR_NOT_RECORDING);
            if (previewComingBack && !destroyed) {
                waitForThePreview(attempt, stopCall, answer);
            } else {
                settleStop(stopCall, answer);
            }
        }
    }

    /**
     * The recording is over and its answer decided; the idle use cases are being bound again, or
     * wait for a picture in flight and are bound then. The stop call gets its answer when they show
     * frames, so that the call the app makes next finds a camera it can use. Whatever else ends the
     * wait gives the same answer.
     */
    private void waitForThePreview(Attempt attempt, String callbackId, Outcome answer) {
        final Handover waiting = new Handover(attempt.id, attempt.camera, callbackId, answer);
        handover = waiting;
        host.log("recording #" + attempt.id + " the stop call is answered when the idle preview is back");
        waiting.timer = host.schedule(
            new Runnable() {
                @Override
                public void run() {
                    if (handover == waiting) {
                        handOver(waiting.camera, "the idle preview was not back within " + HANDOVER_TIMEOUT_MS + "ms");
                    }
                }
            },
            HANDOVER_TIMEOUT_MS
        );
    }

    /** Gives the stop call that waits for the preview of {@code camera} its answer; once, and only if one waits. */
    private void handOver(Camera camera, String why) {
        Handover waiting = handover;
        if (waiting == null || waiting.camera != camera) {
            return;
        }
        handover = null;
        cancel(waiting.timer);
        waiting.timer = null;
        host.log("recording #" + waiting.id + " the stop call is answered: " + why);
        settleStop(waiting.callbackId, waiting.outcome);
    }

    /**
     * Gives a stop call what the recording left. The one place where a path leaves the plugin. The
     * video lies in a cache directory, for as long as nobody collected it or while the preview
     * came back, and may have been removed or cut short there: it is looked at now, not when the
     * recorder finished.
     */
    private void settleStop(String callbackId, Outcome outcome) {
        if (!outcome.isSuccess()) {
            rejectCall("stop", callbackId, outcome.error);
            return;
        }
        String name = outcome.output.file().getName();
        if (!outcome.output.isIntact()) {
            // Whatever has the name now was changed by somebody else, and may be somebody else's: a
            // file system can give a new file the number of the old one. It is not deleted.
            outcome.output.release();
            host.log(
                "recording: the video " + name + " is not what its recorder left any more; the stop is rejected and the file left alone"
            );
            rejectCall("stop", callbackId, RecordingResult.ERROR_NO_OUTPUT);
            return;
        }
        // The file is the app's from here on; when it removes it, the name is free.
        outcome.output.release();
        host.log("recording: stop resolved " + name);
        host.resolveStop(callbackId, outcome.path);
    }

    /** Nobody will collect {@code outcome} any more. Its file, if there is one, stays. */
    private static void letGoOf(Outcome outcome) {
        if (outcome.output != null) {
            outcome.output.release();
        }
    }

    private void rejectCall(String what, String callbackId, String message) {
        host.log("recording: " + what + " rejected: " + message);
        host.reject(callbackId, message);
    }

    private void enter(Attempt attempt, State next) {
        state = next;
        host.log("recording #" + attempt.id + " " + next);
    }

    private void remember(long id, Left left) {
        abandoned.put(id, left);
        while (abandoned.size() > MAX_ABANDONED) {
            // The oldest is forgotten. Its file is left alone: its recorder may still write it.
            Iterator<Map.Entry<Long, Left>> entries = abandoned.entrySet().iterator();
            Left eldest = entries.next().getValue();
            entries.remove();
            eldest.output.release();
        }
    }

    private void cancel(Object scheduled) {
        if (scheduled != null) {
            host.cancel(scheduled);
        }
    }

    private static String reasonOf(RuntimeException failure) {
        if (failure instanceof SecurityException) {
            // The permission was taken away between the check and the use.
            return ERROR_MICROPHONE_NOT_GRANTED;
        }
        return CaptureCoordinator.describe(failure);
    }

    private static String describe(Outcome outcome) {
        return outcome.isSuccess() ? "file " + outcome.output.file().getName() : "error \"" + outcome.error + "\"";
    }
}
