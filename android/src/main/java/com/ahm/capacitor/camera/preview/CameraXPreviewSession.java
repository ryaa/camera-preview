package com.ahm.capacitor.camera.preview;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.LayoutDirection;
import android.util.Log;
import android.util.Rational;
import android.util.Size;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import androidx.annotation.NonNull;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.CameraState;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.core.ResolutionInfo;
import androidx.camera.core.SurfaceRequest;
import androidx.camera.core.UseCase;
import androidx.camera.core.UseCaseGroup;
import androidx.camera.core.ViewPort;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionFilter;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;
import com.google.common.util.concurrent.ListenableFuture;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * One camera preview, from {@code start()} to {@code stop()}, on CameraX.
 *
 * <p>The session owns the container view of the preview rectangle, a lifecycle of its own, and the
 * CameraX use cases it binds to that lifecycle. It depends on an {@link Activity} and a parent view
 * only - not on Capacitor or a WebView - so it can be hosted and tested in a bare activity.
 *
 * <h3>Binding generations and surface slots</h3>
 *
 * <p>Every bind the session performs - for {@code start()}, {@code flip()}, a resume, a change of
 * the preview rectangle's shape or of the display rotation, or the fallback to the reduced use-case
 * set - is a new <em>generation</em>: new use-case instances and a new preview-session id. A
 * use-case instance is never bound twice.
 *
 * <p>Every surface request of a generation gets a <em>slot</em>: a new {@link PreviewView} in
 * {@code COMPATIBLE} mode with a stream-state source nothing has written to before. The preview is
 * ready when that view reports {@code STREAMING}, which in this mode means a camera frame has been
 * drawn to the texture created for that very request. Readiness is announced once per slot, and
 * only for the slot that is current; an event of anything older is dropped.
 *
 * <h3>Who owns a waiting call</h3>
 *
 * <p>A {@code start()} or {@code flip()} that is waiting belongs to the operation, not to the
 * generation that was current when it was accepted. When the session itself replaces a generation or
 * a slot, the call moves to the replacement and keeps the deadline it got when it was accepted
 * (10 s, measured once). A pause, {@code stop()} or destruction rejects it. When nobody is waiting,
 * a replacement gets a bounded recovery wait instead, after which the session is marked failed.
 * These decisions are made by {@link GenerationEvidence}; this class carries them out.
 *
 * <h3>Threads</h3>
 *
 * <p>Everything here runs on the main thread, except the processing of a captured picture, which
 * runs on one dedicated thread, and the analysis of frames and the encoding of samples, which run
 * on a thread each generation creates for itself with its first sample. Both report back to the
 * main thread.
 *
 * <h3>Samples</h3>
 *
 * <p>{@code captureSample()} returns one frame of the analysis stream, cut to the part the preview
 * rectangle shows and turned upright. Every generation that binds an analysis stream has its own
 * analyzer ({@link FrameTap}) and its own {@link SampleRequestTracker}; the analyzer is installed
 * when the first sample is asked for and released when the stream has been idle for
 * {@link SampleRequestTracker#IDLE_RELEASE_MS}, so a session that never samples never runs that
 * stream. One call is in flight at most ({@link SampleCallGate}), bounded by one deadline of
 * {@link SampleRequestTracker#DEADLINE_MS} from its admission to its result. In the reduced
 * use-case set, which has no analysis stream, a sample is what the preview view shows, at the
 * view's resolution. A session moves to that set by itself when a sample's deadline passes on an
 * analysis stream that has never delivered a frame, while the preview was streaming and no capture
 * was in flight. Samples have no part in preview readiness.
 *
 * <h3>Larger still streams on demand</h3>
 *
 * <p>The still stream is chosen under the default ceiling when a generation is bound. A capture that
 * asks for both dimensions and needs more pixels than the bound stream's visible part holds raises
 * the session's requirement, begins a generation with the smallest still stream that serves it, and
 * waits - parked, with no capture token yet, for at most the time a start may take - until that
 * generation is ready. The requirement stays
 * for the session: later generations bind for it, a repeat of the request finds it served, and a
 * capture without both dimensions stays under the ceiling by scaling ({@link StillSizePolicy}).
 *
 * <p><b>Migration stage 3A.</b> Flash, opacity, gestures and recording are not built yet.
 */
final class CameraXPreviewSession {

    static final String TAG = "CameraXPreviewSession";

    /** Appears once per session in the log, so a run can show which backend was in use. */
    static final String BACKEND_MARKER = "backend=camerax stage=3a";

    /**
     * Quality of the JPEG the camera produces, a constant of every still use case. The caller's
     * {@code quality} is applied by the plugin's own encode and never reaches CameraX.
     */
    static final int SOURCE_JPEG_QUALITY = 100;

    static final String ERROR_START_PREFIX = "failed to start the camera preview: ";
    static final String ERROR_TIMEOUT =
        "camera preview did not deliver a first frame within " + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS + "ms";
    static final String ERROR_PAUSED_BEFORE_FIRST_FRAME = "camera preview was paused before the first frame arrived";
    static final String ERROR_PAUSED_BEFORE_OPERATION = "camera preview was paused before the operation completed";
    static final String ERROR_PAUSED_BEFORE_CAPTURE = "camera preview was paused before the capture completed";
    static final String ERROR_DESTROYED_BEFORE_OPERATION = "camera preview was destroyed before the operation completed";
    static final String ERROR_DESTROYED_BEFORE_CAPTURE = "camera preview was destroyed before the capture completed";
    static final String ERROR_SWITCHED_BEFORE_CAPTURE = "camera was switched before the capture completed";
    static final String ERROR_REPLACED_BY_SWITCH = "camera preview was replaced by a camera switch before the first frame arrived";
    static final String ERROR_FAILED_BEFORE_CAPTURE = "camera preview failed before the capture completed";
    static final String ERROR_CAMERA_CRITICAL = "the camera reported a critical error";

    static final String ERROR_PAUSED_BEFORE_SAMPLE = "camera preview was paused before the capture sample completed";
    static final String ERROR_DESTROYED_BEFORE_SAMPLE = "camera preview was destroyed before the capture sample completed";
    static final String ERROR_SWITCHED_BEFORE_SAMPLE = "camera was switched before the capture sample completed";
    static final String ERROR_RESTARTED_BEFORE_SAMPLE = "camera preview was restarted before the capture sample completed";
    static final String ERROR_FAILED_BEFORE_SAMPLE = "camera preview failed before the capture sample completed";
    /** The reduced use-case set: the preview view had no picture to give. */
    static final String ERROR_SAMPLE_NO_VIEW_FRAME = "captureSample could not obtain a frame";
    /** The prefixes the Camera1 backend used for a sample that failed while it was made, or could not be started. */
    static final String ERROR_SAMPLE_PREFIX = "failed to take snapshot: ";
    static final String ERROR_SAMPLE_START_PREFIX = "failed to start the snapshot: ";

    /** Receives the outcome of every call the session settles. Always called on the main thread. */
    interface Listener {
        void onCameraStarted();

        void onCameraStartError(String message);

        void onCameraFlipped();

        void onCameraFlipError(String message);

        void onPictureTaken(String value);

        void onPictureTakenError(String message);

        /** @param value the sample: a JPEG as base64, whatever {@code storeToFile} says */
        void onSampleTaken(String value);

        void onSampleTakenError(String message);
    }

    /** The options of {@code start()} the session needs. */
    static final class Config {

        final boolean frontCamera;
        final PreviewGeometry.Request rectangle;
        final boolean storeToFile;
        /** {@code disableExifHeaderStripping}. */
        final boolean exifPreserving;

        Config(boolean frontCamera, PreviewGeometry.Request rectangle, boolean storeToFile, boolean exifPreserving) {
            this.frontCamera = frontCamera;
            this.rectangle = rectangle;
            this.storeToFile = storeToFile;
            this.exifPreserving = exifPreserving;
        }
    }

    /**
     * Seams for the instrumented tests. The defaults intercept nothing, and production code never
     * passes anything else.
     */
    static class Hooks {

        /** Called before each bind attempt; throwing makes that attempt fail. */
        void beforeBind(BindLadder.Configuration configuration) throws Exception {}

        /**
         * Called with every accepted surface request, after its slot exists and before the request
         * reaches the slot's view.
         *
         * @return true when the test takes the request over; it may run {@code forward} later, or
         *         never
         */
        boolean interceptSurfaceRequest(GenerationEvidence.Token token, SurfaceRequest request, Runnable forward) {
            return false;
        }

        /**
         * Called with every stream state a slot's view reports.
         *
         * @return true when the test takes the delivery over; it may run {@code deliver} later
         */
        boolean interceptStreamState(GenerationEvidence.Token token, PreviewView.StreamState state, Runnable deliver) {
            return false;
        }

        /** @return a {@code Surface.ROTATION_*} constant to use instead of the display's, or null */
        Integer displayRotationOverride() {
            return null;
        }

        void onSlotCreated(GenerationEvidence.Token token, PreviewView view, PreviewView.StreamState initialState) {}

        void onSlotRetired(GenerationEvidence.Token token, LiveData<PreviewView.StreamState> source) {}

        /** One line per step of the session's life, in order. */
        void onEvent(String event) {}

        /** The bytes the camera delivered for a capture. Called on the still thread. */
        void onSourceJpeg(byte[] jpeg) {}

        /**
         * Called on the still thread right after the outcome of a capture was handed to the main
         * thread, and before the main thread has looked at it.
         */
        void onCaptureDeliveryPosted(long captureNumber) {}

        /** @return the camera-state source to watch instead of the camera's own, or {@code real} */
        LiveData<CameraState> cameraState(LiveData<CameraState> real) {
            return real;
        }

        /**
         * @return whether a camera faces that way, or null to ask the device; throwing stands for a
         *         device that cannot answer
         */
        Boolean lensAvailable(boolean frontLens) throws Exception {
            return null;
        }

        /** @return what is known about the camera's handling of JPEG orientation, or null to use the built-in list */
        ImageTransform.OrientationHandling jpegOrientationQuirk() {
            return null;
        }

        /** How a captured frame's region and rotation were decided. Called on the still thread. */
        void onFrameGeometry(ImageTransform.FrameGeometry geometry) {}

        /**
         * @return where pictures are written: {@code cache}, the application's cache directory, or
         *         - for a test that must not lose its files to the system's cache trimming - another one
         */
        java.io.File pictureDirectory(java.io.File cache) {
            return cache;
        }

        /** @return the storage steps to use, or null for the real ones */
        StillImageProcessor.Io io() {
            return null;
        }

        /**
         * Called on the sample thread with every frame of the analysis stream, before anything
         * else looks at it.
         *
         * @return true to make the frame count as one the camera never delivered
         */
        boolean withholdAnalysisFrame(long generation) {
            return false;
        }

        /**
         * Called on the sample thread when the picture of a sample has been copied out of its
         * source - the frame is closed by then - and before it is encoded.
         */
        void beforeSampleEncode(long token) {}

        /** What one delivered sample was made of and how long each step took. Main thread. */
        void onSampleDelivered(SampleStats stats) {}

        /** @return whether the preview is to count as streaming right now, or null to ask the view */
        Boolean previewStreaming() {
            return null;
        }

        /**
         * Called at every bind with the still sizes the camera offers.
         *
         * @return the sizes to choose from: {@code offered}, or a part of it - a test's way to
         *         stand for a camera that has no larger still stream
         */
        List<int[]> stillSizesOnOffer(List<int[]> offered) {
            return offered;
        }

        /**
         * Called at a bind of a session that has no still requirement, with the order of
         * preference among the sizes on offer.
         *
         * @return the order to use: {@code preferred}, or the same sizes in another order - a
         *         test's way to stand for a camera whose default still stream is a small one
         */
        List<int[]> defaultStillOrder(List<int[]> preferred) {
            return preferred;
        }
    }

    /** One delivered sample, for the diagnostic line and for measurements. */
    static final class SampleStats {

        long number;
        long token;
        long generation;
        /** {@code analysis} or {@code view}. */
        String source;
        boolean front;
        int quality;
        /** The size of the source: the analysis frame, or the preview view. */
        int sourceWidth;
        int sourceHeight;
        ImageTransform.Region crop;
        int rotationDegrees;
        boolean mirroredBack;
        int outputWidth;
        int outputHeight;
        int bytes;
        /** True when the analyzer had to be installed for this call. */
        boolean analyzerInstalledForIt;
        /** From the admission to the arrival of the frame; for the view source, the copy on the main thread. */
        long frameMs;
        /** Copying the frame out of the camera's buffer. */
        long copyMs;
        long encodeMs;
        /** From the admission to the delivery. */
        long totalMs;

        @Override
        public String toString() {
            return (
                "sample " +
                number +
                " g=" +
                generation +
                " lens=" +
                (front ? "front" : "rear") +
                " source=" +
                source +
                " frame=" +
                sourceWidth +
                "x" +
                sourceHeight +
                " crop=" +
                crop +
                " rotationDegrees=" +
                rotationDegrees +
                " mirroredBack=" +
                mirroredBack +
                " encoded=" +
                outputWidth +
                "x" +
                outputHeight +
                " quality=" +
                quality +
                " bytes=" +
                bytes +
                " analyzerInstalledForIt=" +
                analyzerInstalledForIt +
                " ms[frame=" +
                frameMs +
                " copy=" +
                copyMs +
                " encode=" +
                encodeMs +
                " total=" +
                totalMs +
                "]"
            );
        }
    }

    /** What is bound right now, for diagnostics and tests. A copy; nothing in it is live. */
    static final class Snapshot {

        long generation;
        int slot;
        long session;
        GenerationEvidence.Reason reason;
        BindLadder.Configuration configuration;
        boolean front;
        boolean bound;
        boolean ready;
        boolean failed;
        int rectangleWidth;
        int rectangleHeight;
        /** {@code Surface.ROTATION_*} the view port was built with. */
        int viewPortRotation = -1;
        int previewTargetRotation = -1;
        int captureTargetRotation = -1;
        int analysisTargetRotation = -1;
        Size previewResolution;
        Size captureResolution;
        Size analysisResolution;
        Rect previewCrop;
        Rect captureCrop;
        Rect analysisCrop;
        int previewRotationDegrees = -1;
        int captureRotationDegrees = -1;
        int sensorRotationDegrees = -1;
        int containerChildren;
        PreviewView.ImplementationMode viewMode;
        /** The longest long edge and the longest short edge among the session's requests; 0 when none. */
        int stillRequirementLong;
        int stillRequirementShort;
        /** The requirement this generation's still stream was chosen for. */
        int boundRequirementLong;
        int boundRequirementShort;
        /** Copies of the preview view taken for samples that are still owned: waiting to be encoded, or being encoded. */
        int viewPicturesOwned;
        /** The most that were owned at the same time in this session. */
        int mostViewPicturesOwned;
        /** How many were taken in this session. */
        int viewPicturesEver;
        /** The requests themselves, {@code 3000x1350+2100x2100}; {@code 0x0} when there is none. */
        String stillRequirement = "0x0";
        String boundRequirement = "0x0";
        /** The still sizes the camera offered at this generation's bind, {@code {width, height}} each. */
        List<int[]> stillSizesOnOffer;
        /** True while a capture waits for a larger still stream. */
        boolean captureParked;
        /** True while this generation's analyzer is installed. */
        boolean analyzerInstalled;
        /** True when this generation's analysis stream has delivered at least one frame. */
        boolean analysisFrameSeen;
        boolean sampleInFlight;

        @Override
        public String toString() {
            return (
                "g=" +
                generation +
                " k=" +
                slot +
                " session=" +
                session +
                " reason=" +
                reason +
                " configuration=" +
                configuration +
                " lens=" +
                (front ? "front" : "rear") +
                " bound=" +
                bound +
                " ready=" +
                ready +
                " failed=" +
                failed +
                " R=" +
                rectangleWidth +
                "x" +
                rectangleHeight +
                " viewPortRotation=" +
                viewPortRotation +
                " sensor=" +
                sensorRotationDegrees +
                " preview=" +
                previewResolution +
                " crop=" +
                flat(previewCrop) +
                " still=" +
                captureResolution +
                " crop=" +
                flat(captureCrop) +
                " rotationDegrees=" +
                captureRotationDegrees +
                " analysis=" +
                analysisResolution +
                " crop=" +
                flat(analysisCrop) +
                " targetRotations=" +
                previewTargetRotation +
                "/" +
                captureTargetRotation +
                "/" +
                analysisTargetRotation +
                " viewMode=" +
                viewMode +
                " children=" +
                containerChildren +
                " stillRequirement=" +
                stillRequirement +
                " boundFor=" +
                boundRequirement
            );
        }
    }

    /** One surface request and the view created to serve it. */
    private static final class Slot {

        final GenerationEvidence.Token token;
        final PreviewView view;
        final LiveData<PreviewView.StreamState> source;
        final SurfaceRequest request;
        Observer<PreviewView.StreamState> observer;

        Slot(GenerationEvidence.Token token, PreviewView view, SurfaceRequest request) {
            this.token = token;
            this.view = view;
            this.source = view.getPreviewStreamState();
            this.request = request;
        }
    }

    /** One generation: what was created for one bind. */
    private static final class Bound {

        final GenerationEvidence.Generation id;
        final boolean front;

        volatile boolean cameraReported;
        boolean outputReported;
        boolean bound;
        /** The generation will not become ready and holds no camera any more. */
        boolean failed;

        BindLadder.Configuration configuration;
        /** The step the bind ladder starts at for this generation. */
        BindLadder.Configuration firstStep = BindLadder.Configuration.I0;
        Preview preview;
        ImageCapture capture;
        ImageAnalysis analysis;
        /** The analyzer of {@link #analysis} and the owner of its sample requests; null without an analysis stream. */
        FrameTap tap;
        /** The still requirement this generation's still stream was chosen for. */
        int requiredLong;
        int requiredShort;
        /** The session's requests this generation's still stream was chosen for; empty when none. */
        int[][] required = new int[0][];
        /**
         * The order of preference of this generation's still stream. It also holds what the camera
         * offered at the bind, and it holds nothing of this generation or of the session.
         */
        StillStreamFilter stillFilter;
        /**
         * The thread this generation's frames are analysed and its samples encoded on. Created
         * with the first sample; a generation that never samples has none.
         */
        ThreadPoolExecutor sampleExecutor;
        Camera camera;
        ViewPort viewPort;
        int width;
        int height;
        int rotation;
        Slot slot;
        LiveData<CameraState> cameraStateSource;
        Observer<CameraState> cameraStateObserver;

        Bound(GenerationEvidence.Generation id, boolean front) {
            this.id = id;
            this.front = front;
        }

        UseCase[] useCases() {
            List<UseCase> all = new ArrayList<>(3);
            if (preview != null) {
                all.add(preview);
            }
            if (capture != null) {
                all.add(capture);
            }
            if (analysis != null) {
                all.add(analysis);
            }
            return all.toArray(new UseCase[0]);
        }
    }

    /**
     * What cameras have shown, by their own frames, about the orientation a capture asks for: a
     * frame that needed a quarter turn either had the turned size (the camera turns its JPEGs) or
     * the sensor's (it does not). That is a property of the device's camera, so it is remembered
     * for the life of the process, and it decides the one case a frame's size cannot: a half turn.
     * See {@link ImageTransform#resolveFrameGeometry}.
     *
     * <p>The key is the camera as far as the plugin can name it with the public interfaces: its
     * lens direction and its sensor orientation. The camera's id is available only through the
     * experimental Camera2 interop interface, which this plugin does not use. The plugin only ever
     * binds the default camera of a direction, so within a process the key names one camera.
     *
     * <p>What is remembered is only ever what a frame's size has proved, in either direction - "this
     * camera turns its JPEGs" as much as "this camera ignores the request" - and a later frame whose
     * size proves the opposite replaces it. Nothing here turns a picture by itself: the memory is
     * consulted only for a frame whose size cannot decide.
     */
    private static final CameraOrientationMemory CAMERA_ORIENTATION_HANDLING = new CameraOrientationMemory();

    /** Forgets what cameras have shown. For tests that need a camera nobody has seen yet. */
    static void forgetCameraOrientationHandling() {
        CAMERA_ORIENTATION_HANDLING.clear();
    }

    /** @return a copy of what cameras have shown in this process so far. For tests. */
    static java.util.Map<String, ImageTransform.OrientationHandling> learnedCameraOrientationHandling() {
        return CAMERA_ORIENTATION_HANDLING.snapshot();
    }

    /**
     * The capture in flight. Everything the still thread and the delivery need to know about the
     * generation that accepted it is copied here, on the main thread, when it is accepted: the
     * still thread never reads a generation, whose camera and use cases the main thread clears when
     * it retires it.
     */
    private static final class ActiveCapture {

        final long token;
        final long number;
        final long acceptedAt;
        /** The generation that accepted the capture. */
        final long generation;
        final boolean front;
        /** The rectangle at that moment. */
        final int rectangleWidth;
        final int rectangleHeight;
        /** Names the camera that takes the picture; null when the generation had none. */
        final String cameraKey;
        /** How long the call waited for a larger still stream before it was accepted; -1 when it did not. */
        final long waitedForStillStreamMs;
        /** The job that writes the picture's files, once the still thread has created it. */
        volatile StillImageProcessor.Job job;

        ActiveCapture(
            long token,
            long number,
            long acceptedAt,
            long generation,
            boolean front,
            int rectangleWidth,
            int rectangleHeight,
            String cameraKey,
            long waitedForStillStreamMs
        ) {
            this.token = token;
            this.number = number;
            this.acceptedAt = acceptedAt;
            this.generation = generation;
            this.front = front;
            this.rectangleWidth = rectangleWidth;
            this.rectangleHeight = rectangleHeight;
            this.cameraKey = cameraKey;
            this.waitedForStillStreamMs = waitedForStillStreamMs;
        }
    }

    /**
     * A capture that waits for a larger still stream. It has no capture token yet: it is admitted
     * like any other capture when the generation that was begun for it is ready. Until then it
     * belongs to that generation - and to the reduced set, should that generation's own bind have
     * to fall back to it - and whatever ends that generation rejects it.
     */
    private static final class ParkedCapture {

        static final long UNASSIGNED = -1L;

        final StillCaptureOptions options;
        /** {@code SystemClock.elapsedRealtime()} when the call was parked. */
        final long parkedAt;
        /**
         * The one bound of the wait, a point in time on the session's clock, fixed when the call
         * is parked. The wake-up is scheduled for it and the readiness that would resume the call
         * is judged by it, whichever of the two runs first; a fall-back to the reduced set and a
         * replaced surface leave it where it is.
         */
        final long deadlineAtMs;
        /** The generation whose readiness resumes the call. */
        long generation = UNASSIGNED;

        ParkedCapture(StillCaptureOptions options, long parkedAt, long deadlineAtMs) {
            this.options = options;
            this.parkedAt = parkedAt;
            this.deadlineAtMs = deadlineAtMs;
        }

        /** The deadline is a point in time, not a place in a queue. */
        boolean isPastDeadline(long nowMs) {
            return nowMs >= deadlineAtMs;
        }
    }

    /** The wake-up of one sample's deadline. */
    private final class SampleDeadline implements Runnable {

        final SampleRequestTracker.Request request;

        SampleDeadline(SampleRequestTracker.Request request) {
            this.request = request;
        }

        @Override
        public void run() {
            if (sampleDeadlineWakeUp == this) {
                sampleDeadlineWakeUp = null;
            }
            onSampleDeadline(request);
        }
    }

    private final Activity activity;
    private final ViewGroup parent;
    private final Config config;
    private final Listener listener;
    private final Hooks hooks;
    private final float density;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor mainExecutor;
    private final ExecutorService stillExecutor = Executors.newSingleThreadExecutor((runnable) ->
        new Thread(runnable, "camera-preview-still")
    );

    private final SessionLifecycleOwner lifecycleOwner = new SessionLifecycleOwner();
    private final PreviewSessionCoordinator coordinator = new PreviewSessionCoordinator();
    private final PreviewOperationRouter router = new PreviewOperationRouter();
    private final OperationDeadline.Clock clock = SystemClock::uptimeMillis;
    private final OperationDeadline deadline = new OperationDeadline(clock, GenerationEvidence.PREVIEW_READY_TIMEOUT_MS);
    private final GenerationEvidence evidence = new GenerationEvidence(coordinator, router, deadline, clock);
    private final CaptureCoordinator captureCoordinator = new CaptureCoordinator();
    /** The one sample in flight. It has a coordinator of its own: a sample and a still do not exclude each other. */
    private final SampleCallGate sampleGate = new SampleCallGate(clock);
    /** The copies of the preview view that are owned by somebody: waiting for a sample thread, or being encoded on one. */
    private final PictureHandoff.Ledger viewPictures = new PictureHandoff.Ledger();
    /** The copy of the sample in flight while it waits for the sample thread, with its work and that thread. Main thread only. */
    private PictureHandoff<Bitmap> pendingViewPicture;
    private Runnable pendingViewEncode;
    private ThreadPoolExecutor pendingViewExecutor;
    /** The largest explicit capture size this session could not serve from the stream it had. Only grows. */
    private final StillSizePolicy.StickyRequirement stillRequirement = new StillSizePolicy.StickyRequirement();
    private final StillImageProcessor processor;
    private final java.io.File pictureDirectory;

    private FrameLayout container;
    private PreviewGeometry.Layout layout;
    private ProcessCameraProvider provider;
    // Written on the main thread only; read by the bridge's queries from its own thread.
    private volatile Bound current;
    private volatile boolean closed;
    private boolean front;
    private boolean started;
    private boolean hostResumed;

    private Runnable startDeadlineWakeUp;
    private Runnable flipDeadlineWakeUp;
    private Runnable recoveryWakeUp;
    private boolean geometryCheckPosted;
    /** The accepted capture, until it is delivered or aborted. Main thread only. */
    private ActiveCapture activeCapture;
    private boolean geometryChangedDuringCapture;
    private boolean ignoredOptionsLogged;
    private long captureCount;
    /** A capture that waits for a larger still stream; never set while a capture is in flight. Main thread only. */
    private ParkedCapture parkedCapture;
    private SampleDeadline sampleDeadlineWakeUp;
    private Runnable idleReleaseWakeUp;
    private long sampleCount;
    /** The sample thread's part of the statistics of the sample in flight; read on the main thread when it is delivered. */
    private volatile SampleStats sampleStats;
    /** Counts the captures this session has admitted or parked: a sample can tell whether one began while it waited. */
    private long captureStarts;
    /** {@link #captureStarts} when the sample in flight was admitted, and whether a capture was in flight then. */
    private long captureStartsAtSampleAdmission;
    private boolean captureBusyAtSampleAdmission;
    /** The one bound of a capture's wait for a larger still stream. Nothing moves it. */
    private Runnable parkedCaptureDeadline;

    private final View.OnLayoutChangeListener layoutListener = (view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
        if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
            requestGeometryCheck();
        }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {}

        @Override
        public void onDisplayRemoved(int displayId) {}

        @Override
        public void onDisplayChanged(int displayId) {
            // Also fires for a half turn, which changes neither the configuration nor the layout.
            requestGeometryCheck();
        }
    };

    CameraXPreviewSession(Activity activity, ViewGroup parent, Config config, Listener listener, Hooks hooks) {
        this.activity = activity;
        this.parent = parent;
        this.config = config;
        this.listener = listener;
        this.hooks = hooks != null ? hooks : new Hooks();
        this.density = activity.getResources().getDisplayMetrics().density;
        this.mainExecutor = ContextCompat.getMainExecutor(activity);
        this.front = config.frontCamera;
        this.pictureDirectory = this.hooks.pictureDirectory(activity.getCacheDir());
        this.processor = new StillImageProcessor(pictureDirectory, this.hooks.io());
    }

    // ------------------------------------------------------------------ start, stop

    /**
     * Creates the container and begins the first generation. The outcome is reported through
     * {@link Listener#onCameraStarted()} or {@link Listener#onCameraStartError(String)}.
     *
     * @param hostIsResumed whether the host activity is in the foreground now
     */
    void start(boolean hostIsResumed) {
        checkMainThread();
        if (started) {
            throw new IllegalStateException("the session was already started");
        }
        started = true;
        hostResumed = hostIsResumed;
        Log.i(
            TAG,
            "session created " +
                BACKEND_MARKER +
                " position=" +
                (front ? "front" : "rear") +
                " storeToFile=" +
                config.storeToFile +
                " exifPreserving=" +
                config.exifPreserving +
                " density=" +
                density +
                " sdk=" +
                android.os.Build.VERSION.SDK_INT +
                " hardware=" +
                android.os.Build.HARDWARE
        );

        final java.io.File cacheDirectory = pictureDirectory;
        stillExecutor.execute(() -> {
            int removed = StillImageProcessor.removeAbandonedTemporaryFiles(cacheDirectory);
            if (removed > 0) {
                Log.i(TAG, "removed " + removed + " abandoned temporary picture file(s)");
            }
        });

        // The deadline of the call starts here, once, and is not moved by anything that follows.
        scheduleDeadline(evidence.admit(OperationDeadline.Kind.START));

        layout = PreviewGeometry.layoutFor(config.rectangle, density);
        container = new FrameLayout(activity);
        container.addOnLayoutChangeListener(layoutListener);
        parent.addView(container, layoutParams(layout));

        DisplayManager displayManager = (DisplayManager) activity.getSystemService(Context.DISPLAY_SERVICE);
        if (displayManager != null) {
            displayManager.registerDisplayListener(displayListener, main);
        }

        if (hostResumed) {
            lifecycleOwner.resume();
        }
        openGeneration(GenerationEvidence.Reason.START);

        final ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(activity);
        future.addListener(
            () -> {
                if (closed) {
                    return;
                }
                try {
                    provider = future.get();
                } catch (Exception exception) {
                    Throwable cause = exception.getCause() != null ? exception.getCause() : exception;
                    failStartup(ERROR_START_PREFIX + CaptureCoordinator.describe(cause));
                    return;
                }
                event("camera provider available");
                pump();
            },
            mainExecutor
        );
    }

    /**
     * Ends the session: everything it bound is unbound, its views are removed, and nothing it
     * started can settle a call afterwards.
     *
     * @param destroyed true when the host is being destroyed, in which case calls that are still
     *        waiting are rejected here; false for {@code stop()}, which has already rejected them
     *        with its own messages
     */
    void close(boolean destroyed) {
        checkMainThread();
        if (closed) {
            return;
        }
        closed = true;

        if (destroyed) {
            abortCapture(ERROR_DESTROYED_BEFORE_CAPTURE);
            abortSample(ERROR_DESTROYED_BEFORE_SAMPLE);
        } else {
            // stop() has rejected the calls itself; the capture and the sample still have to be
            // ended here, and whatever the capture has written or is about to write must not stay.
            endActiveCapture();
            endSample();
        }
        GenerationEvidence.Cancellation cancellation = evidence.shutDown();
        // Only the session's own timers and its geometry check are cancelled. The handler is not
        // cleared wholesale: the outcome of a capture that the still thread has already handed
        // over is waiting in it, and that hand-over is what removes an undelivered picture file.
        cancelDeadlineWakeUps();
        cancelRecoveryWakeUp();
        cancelIdleRelease();
        main.removeCallbacks(geometryCheck);
        geometryCheckPosted = false;

        Bound last = current;
        current = null;
        if (last != null) {
            retire(last);
        }
        lifecycleOwner.destroy();

        DisplayManager displayManager = (DisplayManager) activity.getSystemService(Context.DISPLAY_SERVICE);
        if (displayManager != null) {
            displayManager.unregisterDisplayListener(displayListener);
        }
        if (container != null) {
            container.removeOnLayoutChangeListener(layoutListener);
            if (container.getParent() == parent) {
                parent.removeView(container);
            }
        }
        // A picture still being processed finishes on its thread, finds its capture gone, and
        // removes whatever it wrote. A sample still being encoded finds its request cancelled.
        stillExecutor.shutdown();
        event("session closed" + (destroyed ? " (host destroyed)" : ""));

        if (destroyed) {
            if (cancellation.sweptFlip) {
                listener.onCameraFlipError(ERROR_DESTROYED_BEFORE_OPERATION);
            }
            if (cancellation.sweptStart) {
                listener.onCameraStartError(ERROR_DESTROYED_BEFORE_OPERATION);
            }
        }
    }

    // ------------------------------------------------------------------ host lifecycle

    /** The host activity came to the foreground. A resume always begins a fresh generation. */
    void onHostResume() {
        checkMainThread();
        if (closed || !started || hostResumed) {
            return;
        }
        hostResumed = true;
        lifecycleOwner.resume();
        event("host resumed");
        if (current == null || current.failed || evidence.isFailed()) {
            openGeneration(GenerationEvidence.Reason.RESUME);
        }
        // Otherwise start() was called while the host was in the background: its generation is
        // still waiting for exactly this, and its call keeps the deadline it already has.
        pump();
    }

    /** The host activity left the foreground: the camera is released and nothing stays pending. */
    void onHostPause() {
        checkMainThread();
        if (closed || !started || !hostResumed) {
            return;
        }
        hostResumed = false;

        // The accepted capture - or the one that waits for a larger still stream - and the sample
        // in flight are settled before the camera goes away.
        abortCapture(ERROR_PAUSED_BEFORE_CAPTURE);
        abortSample(ERROR_PAUSED_BEFORE_SAMPLE);

        GenerationEvidence.Cancellation cancellation = evidence.pause();
        event("host paused");
        cancelDeadlineWakeUps();
        cancelRecoveryWakeUp();
        Bound last = current;
        current = null;
        if (last != null) {
            retire(last);
        }
        lifecycleOwner.pause();

        // A start or flip that never reached its first frame rejects instead of hanging.
        notifyFailure(cancellation.failedStartup, ERROR_PAUSED_BEFORE_FIRST_FRAME);
        if (cancellation.sweptFlip) {
            listener.onCameraFlipError(ERROR_PAUSED_BEFORE_OPERATION);
        }
        if (cancellation.sweptStart) {
            listener.onCameraStartError(ERROR_PAUSED_BEFORE_OPERATION);
        }
    }

    /**
     * The host's configuration changed. The rectangle follows the rule that was recorded for the
     * Camera1 backend and is kept as it is: its sides are exchanged when its own shape differs from
     * the new orientation.
     */
    void onConfigurationChanged(Configuration newConfig) {
        checkMainThread();
        if (closed || container == null || newConfig == null) {
            return;
        }
        int measuredWidth = container.getWidth();
        int measuredHeight = container.getHeight();
        if (measuredWidth > 0 && measuredHeight > 0) {
            boolean portrait = newConfig.orientation == Configuration.ORIENTATION_PORTRAIT;
            PreviewGeometry.Layout next = PreviewGeometry.afterOrientationChange(layout, measuredWidth, measuredHeight, portrait);
            if (next != layout) {
                event("rectangle " + layout + " -> " + next + " after a change to " + (portrait ? "portrait" : "landscape"));
                layout = next;
                applyLayout();
            }
        }
        requestGeometryCheck();
    }

    // ------------------------------------------------------------------ queries

    /** @return true while a camera is attached to the session: from its discovery until a pause */
    boolean hasCamera() {
        Bound g = current;
        return !closed && g != null && g.cameraReported;
    }

    /** @return true only when the current slot has shown a camera frame */
    boolean isPreviewReady() {
        return !closed && evidence.isReady();
    }

    /** @return null when a camera flip may start, otherwise the reason it may not */
    String checkCanFlip() {
        return router.checkCanFlip(hasCamera(), isPreviewReady(), hostResumed, isCaptureBusy());
    }

    View getContainer() {
        return container;
    }

    // ------------------------------------------------------------------ flip

    /**
     * Switches to the camera facing the other way. The caller has checked {@link #checkCanFlip()}.
     * The outcome is reported through {@link Listener#onCameraFlipped()} or
     * {@link Listener#onCameraFlipError(String)}.
     */
    void flip() {
        checkMainThread();
        boolean target = !front;
        // Throws when the device cannot say which cameras it has; the caller rejects the flip then.
        if (!hasLens(target)) {
            // There is nothing to switch to. flip() has always resolved in that case.
            Log.d(TAG, "flip: no " + lensName(target) + " camera, nothing to switch");
            listener.onCameraFlipped();
            return;
        }

        scheduleDeadline(evidence.admit(OperationDeadline.Kind.FLIP));
        // The flip gate refuses a flip while a capture is in flight; should one be here all the
        // same, it must not be stranded.
        abortCapture(ERROR_SWITCHED_BEFORE_CAPTURE);
        // A sample does not hold a flip back; the switch ends it.
        abortSample(ERROR_SWITCHED_BEFORE_SAMPLE);
        front = target;
        openGeneration(GenerationEvidence.Reason.FLIP);
        pump();
    }

    // ------------------------------------------------------------------ generations

    /**
     * Begins a generation. Everything older stops counting in this very step: its tokens are stale
     * before any of its objects is touched.
     */
    private Bound openGeneration(GenerationEvidence.Reason reason) {
        Bound previous = current;
        // A sample belongs to the generation it was admitted on. Whatever replaces that generation
        // ends it, once, before anything of the generation is touched.
        abortSample(ERROR_RESTARTED_BEFORE_SAMPLE);
        GenerationEvidence.Generation id = evidence.beginGeneration(reason);
        cancelRecoveryWakeUp();
        if (previous != null) {
            retire(previous);
        }

        Bound next = new Bound(id, front);
        current = next;
        ParkedCapture parked = parkedCapture;
        if (parked != null && parked.generation != ParkedCapture.UNASSIGNED) {
            if (reason == GenerationEvidence.Reason.FALLBACK && previous != null && parked.generation == previous.id.generation) {
                // The reduced set is the second step of the same bind: the call waits for it.
                parked.generation = id.generation;
            } else {
                // Nothing replaces a generation a capture is parked on - a flip and a change of the
                // view port wait for the capture. Should it happen all the same, the call must not hang.
                abortCapture(ERROR_FAILED_BEFORE_CAPTURE);
            }
        }
        event(
            "generation g" +
                id.generation +
                " " +
                reason +
                " session " +
                id.session +
                (id.transferred != PreviewOperationRouter.Operation.NONE ? " (carries the waiting " + id.transferred + ")" : "")
        );

        if (id.staleStartConsumed) {
            listener.onCameraStartError(ERROR_REPLACED_BY_SWITCH);
        }
        if (id.recoveryExpiresAtMs > 0L) {
            scheduleRecovery(id.session, id.recoveryExpiresAtMs);
        }
        return next;
    }

    /**
     * Feeds the generation the two things a bind needs - a camera and a laid-out rectangle - as
     * they become known, in whichever order, and binds when both are there.
     */
    private void pump() {
        Bound g = current;
        if (closed || g == null || g.bound || g.failed) {
            return;
        }
        long number = g.id.generation;
        boolean bindNow = false;

        if (!g.cameraReported && provider != null && hostResumed) {
            boolean present;
            try {
                present = hasLens(g.front);
            } catch (IllegalStateException unanswered) {
                failStartup(ERROR_START_PREFIX + unanswered.getMessage());
                return;
            }
            if (!present) {
                // A change from the Camera1 backend, which opened whichever camera had id 0 when
                // the requested direction was missing. Here the camera that was asked for is the
                // only one that is ever opened: the call is rejected and says why.
                failStartup(ERROR_START_PREFIX + "no " + lensName(g.front) + " camera is available");
                return;
            }
            g.cameraReported = true;
            bindNow = evidence.onCameraAvailable(number);
        }
        if (!g.outputReported && container.getWidth() > 0 && container.getHeight() > 0) {
            g.outputReported = true;
            bindNow = evidence.onContainerLaidOut(number) || bindNow;
        }
        if (bindNow) {
            bind(g);
        }
    }

    private void bind(Bound first) {
        final Bound[] generation = { first };
        evidence.onBinding(first.id.generation);

        BindLadder.Result result = BindLadder.bind(
            first.firstStep,
            (configuration) -> bindUseCases(generation[0], configuration),
            (from, to, reason) -> {
                Log.w(TAG, "the use-case set " + from + " could not be bound (" + reason + "); binding " + to);
                // The reduced set is a generation of its own, with new use-case instances. A call
                // that waits moves to it and keeps its deadline.
                Bound fallback = openGeneration(GenerationEvidence.Reason.FALLBACK);
                fallback.cameraReported = true;
                fallback.outputReported = true;
                long number = fallback.id.generation;
                evidence.onCameraAvailable(number);
                evidence.onContainerLaidOut(number);
                evidence.onBinding(number);
                generation[0] = fallback;
            }
        );

        Bound g = generation[0];
        if (!result.isBound()) {
            failStartup(ERROR_START_PREFIX + result.failure);
            return;
        }
        g.configuration = result.bound;
        g.bound = true;
        evidence.onBound(g.id.generation);
        event("bound g" + g.id.generation + " " + g.configuration);
        Log.i(TAG, "bound " + snapshot() + " density=" + density + " " + describeSelectors(g));
    }

    /** One bind attempt with new use-case instances. Leaves nothing bound when it throws. */
    private void bindUseCases(Bound g, BindLadder.Configuration configuration) throws Exception {
        hooks.beforeBind(configuration);

        int width = container.getWidth();
        int height = container.getHeight();
        int rotation = displayRotation();
        boolean wide = PreviewGeometry.isWideFamily(width, height);

        // One view port for every use case, built from the rectangle itself and the display
        // rotation: preview, still and analysis frames then all describe the same visible region.
        ViewPort viewPort = new ViewPort.Builder(new Rational(width, height), rotation)
            .setScaleType(ViewPort.FILL_CENTER)
            .setLayoutDirection(container.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? LayoutDirection.RTL : LayoutDirection.LTR)
            .build();

        Preview.Builder previewBuilder = new Preview.Builder().setTargetRotation(rotation);
        ResolutionSelector previewSelector = previewSelector(wide);
        if (previewSelector != null) {
            previewBuilder.setResolutionSelector(previewSelector);
        }
        final Preview preview = previewBuilder.build();

        final ImageCapture capture = new ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(SOURCE_JPEG_QUALITY)
            .setFlashMode(ImageCapture.FLASH_MODE_OFF)
            .setResolutionSelector(stillSelectorFor(g, wide, width, height))
            .setTargetRotation(rotation)
            .build();

        ImageAnalysis analysis = null;
        FrameTap tap = null;
        if (configuration == BindLadder.Configuration.I0) {
            // Bound without an analyzer: the stream delivers nothing until the first sample is
            // asked for, but the stream combination is the final one from the start, so that the
            // first sample does not cost a reconfiguration of the camera.
            analysis = new ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(analysisSelector(wide))
                .setTargetRotation(rotation)
                .build();
            // One analyzer and one tracker for this use-case instance, and for no other.
            tap = new FrameTap(g.id.generation, sampleSink, clock);
        }

        final long number = g.id.generation;
        preview.setSurfaceProvider(mainExecutor, (request) -> onSurfaceRequested(number, request));

        UseCaseGroup.Builder group = new UseCaseGroup.Builder().addUseCase(preview).addUseCase(capture).setViewPort(viewPort);
        if (analysis != null) {
            group.addUseCase(analysis);
        }
        CameraSelector selector = g.front ? CameraSelector.DEFAULT_FRONT_CAMERA : CameraSelector.DEFAULT_BACK_CAMERA;

        Camera camera;
        try {
            camera = provider.bindToLifecycle(lifecycleOwner, selector, group.build());
        } catch (Exception exception) {
            preview.setSurfaceProvider(null);
            unbindQuietly(preview, capture, analysis);
            throw exception;
        }

        g.preview = preview;
        g.capture = capture;
        g.analysis = analysis;
        g.tap = tap;
        g.camera = camera;
        g.viewPort = viewPort;
        g.width = width;
        g.height = height;
        g.rotation = rotation;
    }

    /**
     * Ends a generation: its observers are removed, its own use cases are unbound - and only those,
     * so anything else the host application has bound keeps running - and its view is removed.
     */
    private void retire(Bound g) {
        stopObservingCameraState(g);
        retireSlot(g);
        if (g.tap != null) {
            // Every way here has ended the sample in flight already; should one still wait on this
            // generation's stream, it is ended now and not left to its deadline.
            if (sampleGate.waitsOn(g.tap.tracker)) {
                abortSample(ERROR_RESTARTED_BEFORE_SAMPLE);
            }
            g.tap.tracker.retire();
        }
        if (g.analysis != null) {
            // On this generation's own use case: a newer generation has another instance and
            // another analyzer, which this cannot touch.
            g.analysis.clearAnalyzer();
        }
        if (g.stillFilter != null) {
            // CameraX keeps the configuration of an unbound use case, and so this filter.
            g.stillFilter.detach();
        }
        if (g.preview != null) {
            g.preview.setSurfaceProvider(null);
        }
        unbindQuietly(g.useCases());
        if (g.preview != null) {
            event("retired g" + g.id.generation);
        }
        g.preview = null;
        g.capture = null;
        g.analysis = null;
        g.camera = null;
        // g.tap stays: a frame that is still on its way finds a tracker that has ended.
        if (g.sampleExecutor != null) {
            if (pendingViewExecutor == g.sampleExecutor) {
                // Every way here has ended the sample in flight; should its picture still wait
                // for this generation's thread, it is given up now.
                releaseViewPicture();
            }
            // What runs on it now finishes, finds its request cancelled and delivers nothing.
            g.sampleExecutor.shutdown();
            g.sampleExecutor = null;
        }
    }

    /**
     * The sample thread of a generation. Each generation has its own - apart from the still
     * thread, so that a large still being processed does not delay a sample, and apart from every
     * other generation's, so that an encode of an earlier generation that is still running cannot
     * hold back a frame of this one.
     */
    private static ThreadPoolExecutor sampleExecutorOf(final Bound g) {
        if (g.sampleExecutor == null) {
            final String name = "camera-preview-sample-g" + g.id.generation;
            // One thread and a queue, as a single-thread executor has; made here so that work that
            // nobody wants any more can be taken off the queue again.
            g.sampleExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>(), (runnable) ->
                new Thread(runnable, name)
            );
        }
        return g.sampleExecutor;
    }

    /** A generation that will not become ready gives its camera back but stays the current one. */
    private void releaseAfterFailure(Bound g) {
        g.failed = true;
        retire(g);
    }

    private void unbindQuietly(UseCase... useCases) {
        if (provider == null || useCases == null) {
            return;
        }
        List<UseCase> present = new ArrayList<>(useCases.length);
        for (UseCase useCase : useCases) {
            if (useCase != null) {
                present.add(useCase);
            }
        }
        if (present.isEmpty()) {
            return;
        }
        try {
            provider.unbind(present.toArray(new UseCase[0]));
        } catch (RuntimeException exception) {
            Log.w(TAG, "failed to unbind use cases: " + CaptureCoordinator.describe(exception));
        }
    }

    // ------------------------------------------------------------------ surface slots

    private void onSurfaceRequested(long number, SurfaceRequest request) {
        GenerationEvidence.SlotDecision decision = evidence.onSurfaceRequested(number);
        Bound g = current;

        if (!decision.accepted) {
            request.willNotProvideSurface();
            if (decision.limitExceeded && g != null && g.id.generation == number) {
                String reason = ERROR_START_PREFIX + GenerationEvidence.ERROR_REPEATED_SURFACE_REQUESTS;
                Log.e(TAG, "preview session failed: " + reason);
                event("surface re-request limit exceeded on g" + number);
                cancelRecoveryWakeUp();
                failInFlight();
                releaseAfterFailure(g);
                notifyFailure(decision.failedOperation, reason);
            } else {
                event("surface request of g" + number + " refused");
            }
            return;
        }

        if (decision.replacesPreviousSlot) {
            Log.w(TAG, "the camera requested another preview surface for g" + number + "; readiness is withdrawn until it shows a frame");
            retireSlot(g);
            cancelRecoveryWakeUp();
            if (decision.recoveryExpiresAtMs > 0L) {
                scheduleRecovery(decision.token.session, decision.recoveryExpiresAtMs);
            }
        }

        // A new view for every request: its stream-state source has had no writer before, so the
        // first STREAMING it reports can only be about this request.
        final PreviewView view = new PreviewView(activity);
        view.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        view.setScaleType(PreviewView.ScaleType.FILL_CENTER);

        final Slot slot = new Slot(decision.token, view, request);
        slot.observer = (state) -> deliverStreamState(slot.token, state);
        g.slot = slot;
        container.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        PreviewView.StreamState initial = slot.source.getValue();
        event("slot g" + slot.token.generation + "." + slot.token.slot + " session " + slot.token.session + " created, state " + initial);
        hooks.onSlotCreated(slot.token, view, initial);
        slot.source.observeForever(slot.observer);

        final SurfaceRequest forwarded = request;
        Runnable forward = () -> view.getSurfaceProvider().onSurfaceRequested(forwarded);
        if (!hooks.interceptSurfaceRequest(slot.token, request, forward)) {
            forward.run();
        }
    }

    private void retireSlot(Bound g) {
        Slot slot = g.slot;
        g.slot = null;
        if (slot == null) {
            return;
        }
        slot.source.removeObserver(slot.observer);
        // Has no effect on a request that was answered; refuses one that never was.
        slot.request.willNotProvideSurface();
        container.removeView(slot.view);
        event("slot g" + slot.token.generation + "." + slot.token.slot + " retired");
        hooks.onSlotRetired(slot.token, slot.source);
    }

    private void deliverStreamState(final GenerationEvidence.Token token, final PreviewView.StreamState state) {
        Runnable deliver = () -> onStreamState(token, state);
        if (!hooks.interceptStreamState(token, state, deliver)) {
            deliver.run();
        }
    }

    /** A slot's view reported a stream state. Only STREAMING on the current slot means anything. */
    void onStreamState(GenerationEvidence.Token token, PreviewView.StreamState state) {
        checkMainThread();
        if (closed || state != PreviewView.StreamState.STREAMING) {
            return;
        }
        Bound g = current;
        if (g != null && evidence.isCurrent(token)) {
            // The camera is watched from here on. Attaching the observer delivers the state the
            // camera is in right now, so this happens BEFORE the waiting call is taken: a camera
            // that has already failed critically fails the start-up - rejecting the call, once -
            // and its frame then counts for nothing.
            observeCameraState(g);
            if (closed || current != g || g.failed) {
                event("STREAMING of " + token + " discarded: the camera had failed");
                return;
            }
        }
        GenerationEvidence.Settlement settlement = evidence.onStreaming(token);
        if (settlement == GenerationEvidence.Settlement.IGNORED) {
            event("STREAMING of " + token + " ignored");
            return;
        }
        if (settlement == GenerationEvidence.Settlement.START_TIMED_OUT || settlement == GenerationEvidence.Settlement.FLIP_TIMED_OUT) {
            // The frame came after the call's deadline, ahead of the timer in the queue. The
            // deadline decides, not the order of the queue.
            boolean start = settlement == GenerationEvidence.Settlement.START_TIMED_OUT;
            Log.e(TAG, "a first frame arrived after the deadline of the pending " + (start ? "start" : "flip") + ": " + ERROR_TIMEOUT);
            event("frame of " + token + " arrived after the deadline");
            timeOut(start ? PreviewOperationRouter.Operation.START : PreviewOperationRouter.Operation.FLIP);
            return;
        }
        cancelRecoveryWakeUp();
        event("ready g" + token.generation + "." + token.slot + " session " + token.session);
        Log.i(TAG, "preview ready: " + snapshot());

        switch (settlement) {
            case START:
                cancelDeadlineWakeUp(OperationDeadline.Kind.START);
                listener.onCameraStarted();
                break;
            case FLIP:
                cancelDeadlineWakeUp(OperationDeadline.Kind.FLIP);
                listener.onCameraFlipped();
                break;
            default:
                Log.d(TAG, "preview session " + token.session + " became ready with no operation waiting on it");
                break;
        }
        // A capture that waited for this generation's larger still stream is admitted now, like
        // any other capture. Only the readiness of the generation it is parked on gets here: an
        // event of anything older was dropped above.
        ParkedCapture parked = parkedCapture;
        if (parked != null && parked.generation == token.generation && parked.isPastDeadline(clock.nowMs())) {
            // Ready, but after the call's bound - its wake-up is due and has not run yet because
            // this was queued before it. The call is rejected as that wake-up would reject it: no
            // picture is taken for a caller who was to have an answer by now. The preview that has
            // just become ready stays as it is.
            expireParkedCapture(parked);
        } else if (parked != null && parked.generation == token.generation) {
            parkedCapture = null;
            cancelParkedCaptureDeadline();
            long waited = SystemClock.elapsedRealtime() - parked.parkedAt;
            event("capture resumed on g" + token.generation + " after " + waited + " ms");
            shoot(parked.options, waited);
        }
        // The device may have been turned while this generation was being bound.
        requestGeometryCheck();
    }

    /** The deadline of a waiting call has passed: the generation gives its camera back and the call is rejected. */
    private void timeOut(PreviewOperationRouter.Operation operation) {
        cancelRecoveryWakeUp();
        failInFlight();
        Bound g = current;
        if (g != null) {
            releaseAfterFailure(g);
        }
        notifyFailure(operation, ERROR_TIMEOUT);
    }

    // ------------------------------------------------------------------ failures and timers

    /** A step of the current generation's start-up failed. */
    private void failStartup(String message) {
        Bound g = current;
        long session = evidence.currentSession();
        GenerationEvidence.Settlement settlement = evidence.onStartFailure(session);
        if (settlement == GenerationEvidence.Settlement.IGNORED) {
            return;
        }
        Log.e(TAG, "camera preview session " + session + " failed: " + message);
        event("start-up of session " + session + " failed");
        cancelRecoveryWakeUp();
        // A session can fail "during start-up" while a capture is in flight: a ready preview
        // accepted the capture, the camera then asked for a new surface - which makes the session
        // not ready until that surface shows a frame - and the failure arrived in between. The
        // capture belongs to the generation that has just failed and is settled here, once. So is
        // a capture that was waiting for this generation's larger still stream, and a sample.
        failInFlight();
        if (g != null) {
            releaseAfterFailure(g);
            // The camera never became available to this session.
            g.cameraReported = false;
        }
        notifyFailure(toOperation(settlement), message);
    }

    private void notifyFailure(PreviewOperationRouter.Operation operation, String message) {
        switch (operation) {
            case START:
                cancelDeadlineWakeUp(OperationDeadline.Kind.START);
                listener.onCameraStartError(message);
                break;
            case FLIP:
                cancelDeadlineWakeUp(OperationDeadline.Kind.FLIP);
                listener.onCameraFlipError(message);
                break;
            default:
                break;
        }
    }

    private static PreviewOperationRouter.Operation toOperation(GenerationEvidence.Settlement settlement) {
        switch (settlement) {
            case START:
                return PreviewOperationRouter.Operation.START;
            case FLIP:
                return PreviewOperationRouter.Operation.FLIP;
            default:
                return PreviewOperationRouter.Operation.NONE;
        }
    }

    private void scheduleDeadline(final OperationDeadline.Entry entry) {
        Runnable wakeUp = () -> onDeadline(entry);
        cancelDeadlineWakeUp(entry.kind);
        if (entry.kind == OperationDeadline.Kind.START) {
            startDeadlineWakeUp = wakeUp;
        } else {
            flipDeadlineWakeUp = wakeUp;
        }
        // The same clock the deadline was computed with.
        main.postAtTime(wakeUp, entry.expiresAtMs);
    }

    private void onDeadline(OperationDeadline.Entry entry) {
        GenerationEvidence.Settlement settlement = evidence.onOperationDeadline(entry);
        if (settlement != GenerationEvidence.Settlement.START && settlement != GenerationEvidence.Settlement.FLIP) {
            return;
        }
        Log.e(TAG, "the " + entry.kind + " call accepted at " + entry.admittedAtMs + " reached its deadline: " + ERROR_TIMEOUT);
        event("deadline of " + entry.kind + " expired");
        timeOut(toOperation(settlement));
    }

    private void cancelDeadlineWakeUp(OperationDeadline.Kind kind) {
        if (kind == OperationDeadline.Kind.START) {
            if (startDeadlineWakeUp != null) {
                main.removeCallbacks(startDeadlineWakeUp);
                startDeadlineWakeUp = null;
            }
        } else if (flipDeadlineWakeUp != null) {
            main.removeCallbacks(flipDeadlineWakeUp);
            flipDeadlineWakeUp = null;
        }
    }

    private void cancelDeadlineWakeUps() {
        cancelDeadlineWakeUp(OperationDeadline.Kind.START);
        cancelDeadlineWakeUp(OperationDeadline.Kind.FLIP);
    }

    /** Nobody is waiting for this session; it still must not stay "not ready" for ever unnoticed. */
    private void scheduleRecovery(final long session, long expiresAtMs) {
        cancelRecoveryWakeUp();
        recoveryWakeUp = () -> {
            recoveryWakeUp = null;
            if (!evidence.onRecoveryExpired(session)) {
                return;
            }
            Log.e(TAG, "preview session " + session + " did not show a frame within its recovery wait; it is marked failed");
            event("recovery wait of session " + session + " expired");
            failInFlight();
            Bound g = current;
            if (g != null) {
                releaseAfterFailure(g);
            }
        };
        main.postAtTime(recoveryWakeUp, expiresAtMs);
    }

    private void cancelRecoveryWakeUp() {
        if (recoveryWakeUp != null) {
            main.removeCallbacks(recoveryWakeUp);
            recoveryWakeUp = null;
        }
    }

    /**
     * Watches the camera of a generation from the moment its first frame is reported. A critical
     * error before the generation is ready is a failed start-up and rejects the waiting call; one
     * after that has no call to reject: it makes the session not ready and aborts a capture in flight.
     */
    private void observeCameraState(final Bound g) {
        if (g.camera == null || g.cameraStateObserver != null) {
            return;
        }
        final long number = g.id.generation;
        g.cameraStateSource = hooks.cameraState(g.camera.getCameraInfo().getCameraState());
        g.cameraStateObserver = (state) -> {
            CameraState.StateError error = state != null ? state.getError() : null;
            if (error != null && error.getType() == CameraState.ErrorType.CRITICAL) {
                onFatalCameraError(number, error.getCode());
            }
        };
        g.cameraStateSource.observeForever(g.cameraStateObserver);
    }

    private void stopObservingCameraState(Bound g) {
        if (g.cameraStateSource != null && g.cameraStateObserver != null) {
            g.cameraStateSource.removeObserver(g.cameraStateObserver);
        }
        g.cameraStateSource = null;
        g.cameraStateObserver = null;
    }

    private void onFatalCameraError(long number, int code) {
        Bound g = current;
        if (closed || g == null || g.id.generation != number || g.failed) {
            return;
        }
        if (!evidence.isReady()) {
            // The generation has not announced readiness: whoever waits for it is rejected, once,
            // through the same path as any other start-up failure.
            event("critical camera error on g" + number + " before readiness");
            failStartup(ERROR_START_PREFIX + ERROR_CAMERA_CRITICAL + " (code " + code + ")");
            return;
        }
        if (!evidence.markFailed(number)) {
            return;
        }
        Log.e(TAG, "fatal camera error " + code + " on g" + number + "; the preview session is marked failed");
        event("fatal camera error on g" + number);
        cancelRecoveryWakeUp();
        failInFlight();
        releaseAfterFailure(g);
    }

    // ------------------------------------------------------------------ geometry

    private final Runnable geometryCheck = () -> {
        geometryCheckPosted = false;
        reconcileGeometry();
    };

    /** Asks for one comparison of the bound view port with the rectangle and the display, soon. */
    void requestGeometryCheck() {
        if (closed || geometryCheckPosted) {
            return;
        }
        geometryCheckPosted = true;
        main.post(geometryCheck);
    }

    /**
     * The view port depends on two things: the rectangle's shape and the display rotation. When
     * either differs from what the current generation was bound with, the generation is replaced -
     * also when the device was turned and the rectangle kept its dimensions.
     */
    private void reconcileGeometry() {
        Bound g = current;
        if (closed || g == null) {
            return;
        }
        if (!g.bound) {
            pump();
            return;
        }
        if (g.failed || !hostResumed || evidence.isFailed()) {
            return;
        }
        int width = container.getWidth();
        int height = container.getHeight();
        if (width < 1 || height < 1) {
            return;
        }
        int rotation = displayRotation();
        boolean shapeChanged = (long) width * g.height != (long) height * g.width;
        boolean rotationChanged = rotation != g.rotation;
        if (!shapeChanged && !rotationChanged) {
            return;
        }
        if (isCaptureBusy()) {
            // The capture in flight keeps the geometry it was accepted with; the rebind follows it.
            // A capture that waits for a larger still stream is treated the same.
            geometryChangedDuringCapture = true;
            event("view port change deferred: a capture is in flight");
            return;
        }
        Log.i(
            TAG,
            "view port changed (R " +
                g.width +
                "x" +
                g.height +
                " rotation " +
                g.rotation +
                " -> R " +
                width +
                "x" +
                height +
                " rotation " +
                rotation +
                "); rebinding"
        );
        openGeneration(GenerationEvidence.Reason.VIEWPORT);
        pump();
    }

    private int displayRotation() {
        Integer override = hooks.displayRotationOverride();
        if (override != null) {
            return override;
        }
        Display display = container != null ? container.getDisplay() : null;
        if (display == null) {
            display = activity.getWindowManager().getDefaultDisplay();
        }
        return display.getRotation();
    }

    /** The parameters the container is added with; the parent converts them to its own type. */
    private static ViewGroup.MarginLayoutParams layoutParams(PreviewGeometry.Layout layout) {
        ViewGroup.MarginLayoutParams params = new ViewGroup.MarginLayoutParams(layout.width, layout.height);
        params.leftMargin = layout.left;
        params.topMargin = layout.top;
        params.bottomMargin = layout.bottomMargin;
        return params;
    }

    /**
     * Applies {@link #layout} to the container that is already in its parent. The parameters the
     * parent created for it are changed in place: replacing them with another type would break the
     * parent's own layout pass.
     */
    private void applyLayout() {
        ViewGroup.LayoutParams params = container.getLayoutParams();
        if (params == null) {
            return;
        }
        params.width = layout.width;
        params.height = layout.height;
        if (params instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams) params;
            margins.leftMargin = layout.left;
            margins.topMargin = layout.top;
            margins.bottomMargin = layout.bottomMargin;
        }
        container.setLayoutParams(params);
    }

    // ------------------------------------------------------------------ still capture

    /**
     * Takes a picture. The caller has validated {@code options}. The outcome is reported through
     * {@link Listener#onPictureTaken(String)} or {@link Listener#onPictureTakenError(String)},
     * exactly once.
     */
    void takePicture(final StillCaptureOptions options) {
        checkMainThread();
        if (parkedCapture != null) {
            // The bridge never gets here: while a capture waits for a larger still stream the
            // preview is not ready, and the bridge refuses a second capture for that before it
            // asks the session. A host that calls the session directly is told, as for any second
            // capture, through the one error callback there is; the waiting capture stays parked
            // and is admitted when its generation is ready. A host with a single pending-call slot,
            // like the bridge, therefore has to do what the bridge does and not call here.
            reportCaptureError(CaptureCoordinator.ERROR_CAPTURE_IN_PROGRESS);
            return;
        }
        final Bound g = current;
        // Only a call that would be admitted now can ask for a larger still stream; every other
        // one is refused below with the reason it has always been refused with.
        if (captureCoordinator.checkCanCapture(hasCamera(), isPreviewReady(), hostResumed) == null && needsLargerStillStream(g, options)) {
            parkForLargerStillStream(g, options);
            return;
        }
        shoot(options, -1L);
    }

    /**
     * Decides whether {@code options} asks for more than the bound still stream can give and a
     * rebind would give more. A request the bound stream cannot serve is added to the session's
     * requirement here either way, so every later bind chooses its still stream for it as well. A
     * request the bound stream serves is not: after a change of the rectangle it is served from
     * what is bound then, or raises the requirement like any first request.
     */
    private boolean needsLargerStillStream(Bound g, StillCaptureOptions options) {
        int[] box = StillSizePolicy.requestBox(options.width, options.height);
        ResolutionInfo info = g != null && g.capture != null ? g.capture.getResolutionInfo() : null;
        if (box == null || info == null) {
            return false;
        }
        Rect crop = info.getCropRect();
        if (StillSizePolicy.isCovered(crop.width(), crop.height(), options.width, options.height)) {
            // The visible part of the bound stream holds every pixel the request can use.
            return false;
        }
        if (StillSizePolicy.StickyRequirement.contains(g.required, box)) {
            // This generation's stream was chosen for a requirement that holds this request: it
            // is the most the camera gives for it. The capture goes ahead and returns the visible
            // part as it is.
            return false;
        }
        stillRequirement.raise(box);
        int[][] required = stillRequirement.boxes();
        Size bound = info.getResolution();
        boolean another = StillStreamSelection.wouldGiveMore(
            g.stillFilter != null ? g.stillFilter.sizesOnOffer() : null,
            g.stillFilter != null ? g.stillFilter.rotationOfTheSizes() : 0,
            g.width,
            g.height,
            required,
            bound.getWidth(),
            bound.getHeight(),
            crop.width(),
            crop.height()
        );
        if (!another) {
            Log.i(
                TAG,
                "capture: the requested size " +
                    options.width +
                    "x" +
                    options.height +
                    " needs more than the visible part " +
                    crop.width() +
                    "x" +
                    crop.height() +
                    " of the bound still stream " +
                    bound +
                    ", and this camera offers no still stream that would give more for this rectangle; no rebind"
            );
        }
        return another;
    }

    /**
     * Begins a generation with a still stream chosen for the raised requirement and holds the call
     * until that generation is ready. No capture token exists yet.
     */
    private void parkForLargerStillStream(Bound g, StillCaptureOptions options) {
        ResolutionInfo info = g.capture.getResolutionInfo();
        Log.i(
            TAG,
            "capture: the requested size " +
                options.width +
                "x" +
                options.height +
                " needs more than the visible part " +
                (info != null ? info.getCropRect().width() + "x" + info.getCropRect().height() : "?") +
                " of the bound still stream " +
                (info != null ? info.getResolution() : "?") +
                "; binding a larger still stream for the requirement " +
                StillSizePolicy.StickyRequirement.describe(stillRequirement.boxes()) +
                " and holding the call until it is ready"
        );
        // The wait has one bound, a point in time fixed now: the time a start() or a flip() may
        // take to show its first frame. A camera that asks for another surface gives the generation
        // a new wait of its own; it does not give this call more time. The wake-up below and the
        // readiness that would resume the call both go by this one value.
        final ParkedCapture parked = new ParkedCapture(
            options,
            SystemClock.elapsedRealtime(),
            clock.nowMs() + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS
        );
        parkedCapture = parked;
        captureStarts++;
        cancelParkedCaptureDeadline();
        parkedCaptureDeadline = () -> {
            parkedCaptureDeadline = null;
            if (parkedCapture == parked) {
                expireParkedCapture(parked);
            }
        };
        // The same clock the deadline was computed with.
        main.postAtTime(parkedCaptureDeadline, parked.deadlineAtMs);
        // Ends a sample in flight, retires the generation, and arms the bounded wait of a
        // generation nobody else waits for: when that runs out the session has failed, and the
        // parked call is rejected with it.
        Bound next = openGeneration(GenerationEvidence.Reason.STILL_STREAM);
        parked.generation = next.id.generation;
        event("capture parked for g" + next.id.generation);
        pump();
    }

    /**
     * The bound of a parked call has passed and the call is still parked: it is rejected, once,
     * with the message of a preview that failed before the capture. Nothing else changes - the
     * generation the call waited for goes on to become ready, or to fail, by its own rules.
     */
    private void expireParkedCapture(ParkedCapture parked) {
        Log.e(
            TAG,
            "the larger still stream was not ready within " +
                GenerationEvidence.PREVIEW_READY_TIMEOUT_MS +
                " ms of the capture that waits for it"
        );
        event("parked capture reached its deadline");
        abortCapture(ERROR_FAILED_BEFORE_CAPTURE);
    }

    private void cancelParkedCaptureDeadline() {
        if (parkedCaptureDeadline != null) {
            main.removeCallbacks(parkedCaptureDeadline);
            parkedCaptureDeadline = null;
        }
    }

    /**
     * Admits and starts a capture on the current generation.
     *
     * @param waitedForStillStreamMs how long the call was parked before, or -1
     */
    private void shoot(final StillCaptureOptions options, long waitedForStillStreamMs) {
        final Bound g = current;
        final long token = captureCoordinator.beginCapture(hasCamera(), isPreviewReady(), hostResumed, this::reportCaptureError);
        if (token == CaptureCoordinator.NO_CAPTURE) {
            return;
        }
        final long number = ++captureCount;
        captureStarts++;
        final ImageTransform.Described stream = describeStillStream(g);
        // The camera is named here, once, on the thread that owns it.
        final String cameraKey = cameraKeyOf(g);
        final ImageTransform.OrientationHandling handling = orientationHandlingOf(cameraKey);
        final ActiveCapture capture = new ActiveCapture(
            token,
            number,
            SystemClock.elapsedRealtime(),
            g != null ? g.id.generation : -1L,
            g != null && g.front,
            g != null ? g.width : 0,
            g != null ? g.height : 0,
            cameraKey,
            waitedForStillStreamMs
        );
        activeCapture = capture;

        captureCoordinator.performCapture(
            token,
            () -> {
                if (g == null || g.capture == null || g != current) {
                    throw new IllegalStateException("camera was released before the capture started");
                }
                g.capture.takePicture(
                    stillExecutor,
                    new ImageCapture.OnImageCapturedCallback() {
                        @Override
                        public void onCaptureSuccess(@NonNull ImageProxy image) {
                            processCapturedImage(capture, options, stream, handling, image);
                        }

                        @Override
                        public void onError(@NonNull final ImageCaptureException exception) {
                            main.post(() -> {
                                if (captureCoordinator.finishCapture(token)) {
                                    forget(capture);
                                    reportCaptureError(StillPipeline.ERROR_PREFIX + CaptureCoordinator.describe(exception));
                                }
                                afterCapture();
                            });
                        }
                    }
                );
            },
            this::reportCaptureError
        );
        if (!captureCoordinator.isCaptureActive(token)) {
            // The capture could not even be started and has been rejected above.
            forget(capture);
        }
    }

    /**
     * Still thread. The camera's image is copied out and closed before anything else happens.
     * Nothing here reads a generation: by now the main thread may have retired it.
     */
    private void processCapturedImage(
        final ActiveCapture capture,
        final StillCaptureOptions options,
        final ImageTransform.Described stream,
        final ImageTransform.OrientationHandling handling,
        ImageProxy image
    ) {
        final long token = capture.token;
        final long number = capture.number;
        final long deliveredAt = SystemClock.elapsedRealtime();
        StillImageProcessor.Source source = null;
        String copyError = null;
        final int nominalWidth = image.getWidth();
        final int nominalHeight = image.getHeight();
        try {
            source = copyOut(image, stream, capture.front, handling);
        } catch (OutOfMemoryError error) {
            copyError = StillPipeline.ERROR_OUT_OF_MEMORY;
        } catch (Exception exception) {
            copyError = StillPipeline.ERROR_PREFIX + CaptureCoordinator.describe(exception);
        } finally {
            image.close();
        }

        StillImageProcessor.Job job = null;
        StillPipeline.Outcome outcome = null;
        if (source != null) {
            hooks.onSourceJpeg(source.jpeg);
            job = processor.newJob(source, new StillImageProcessor.Request(options, config.exifPreserving, config.storeToFile));
            // From here the capture owns this job: whoever ends the capture - a stop, a pause, a
            // destroyed host, a failed session - discards it, whatever it has written by then.
            capture.job = job;
            outcome = StillPipeline.run(job, () -> captureCoordinator.isCaptureActive(token));
        }

        final StillImageProcessor.Source finalSource = source;
        final StillImageProcessor.Job finalJob = job;
        final StillPipeline.Outcome finalOutcome = outcome;
        final String finalCopyError = copyError;
        if (job != null && job.geometry != null) {
            hooks.onFrameGeometry(job.geometry);
            // What this frame's size showed about the camera is filed under the key that was made
            // when the capture was accepted - the camera itself is not looked at again.
            CAMERA_ORIENTATION_HANDLING.remember(capture.cameraKey, job.geometry.proved);
        }
        main.post(() -> {
            // Only the capture that is still the active one may settle the call. One that was
            // aborted meanwhile has been settled already, and its picture must not stay on disk.
            // This runs even after the session was closed: close() does not clear the handler.
            if (!captureCoordinator.finishCapture(token)) {
                if (finalJob != null) {
                    finalJob.discard();
                }
                Log.w(TAG, "dropping the picture of capture " + number + ": the capture is no longer active");
                afterCapture();
                return;
            }
            forget(capture);
            if (finalOutcome != null && finalOutcome.isSuccess()) {
                logCapture(capture, options, finalSource, finalJob, nominalWidth, nominalHeight, deliveredAt);
                // The picture is the caller's from here on: the job gives up its claim to the
                // file, so that nothing it is asked to do later can remove it.
                finalJob.handOver();
                listener.onPictureTaken(finalOutcome.value);
            } else {
                if (finalJob != null) {
                    finalJob.discard();
                }
                String message = finalOutcome != null && finalOutcome.error != null ? finalOutcome.error : finalCopyError;
                reportCaptureError(message != null ? message : StillPipeline.ERROR_PREFIX + "the capture was interrupted");
            }
            afterCapture();
        });
        hooks.onCaptureDeliveryPosted(number);
    }

    private void forget(ActiveCapture capture) {
        if (activeCapture == capture) {
            activeCapture = null;
        }
    }

    /**
     * Ends the capture in flight without reporting anything: its token is retired, and its job -
     * if the still thread has got that far - is discarded, so a picture that nobody will receive
     * is removed now and nothing more is written for it.
     *
     * @return the token that was ended, or {@link CaptureCoordinator#NO_CAPTURE}
     */
    private long endActiveCapture() {
        // A call that waits for a larger still stream has no token and has written nothing.
        parkedCapture = null;
        cancelParkedCaptureDeadline();
        long token = captureCoordinator.abortActiveCapture();
        ActiveCapture ended = activeCapture;
        activeCapture = null;
        if (ended != null) {
            StillImageProcessor.Job job = ended.job;
            if (job != null) {
                job.discard();
            }
        }
        return token;
    }

    /** @return true while a capture is in flight or waits for a larger still stream */
    private boolean isCaptureBusy() {
        return parkedCapture != null || captureCoordinator.isCaptureInProgress();
    }

    /** A failure of the session ends whatever is in flight, each with its own message, each once. */
    private void failInFlight() {
        abortCapture(ERROR_FAILED_BEFORE_CAPTURE);
        abortSample(ERROR_FAILED_BEFORE_SAMPLE);
    }

    /** @return the key that names the camera of a generation, or null when it has none. Main thread only. */
    private static String cameraKeyOf(Bound g) {
        Camera camera = g != null ? g.camera : null;
        return camera != null ? CameraOrientationMemory.key(g.front, camera.getCameraInfo().getSensorRotationDegrees()) : null;
    }

    /** What is known about a camera's handling of a requested JPEG orientation. */
    private ImageTransform.OrientationHandling orientationHandlingOf(String cameraKey) {
        ImageTransform.OrientationHandling learned = CAMERA_ORIENTATION_HANDLING.get(cameraKey);
        if (learned != null) {
            return learned;
        }
        ImageTransform.OrientationHandling listed = hooks.jpegOrientationQuirk();
        return listed != null ? listed : JpegOrientationQuirks.known(android.os.Build.HARDWARE, android.os.Build.VERSION.SDK_INT);
    }

    /** The still stream as it is bound now: its size, visible region and rotation. Main thread. */
    private static ImageTransform.Described describeStillStream(Bound g) {
        ResolutionInfo info = g != null && g.capture != null ? g.capture.getResolutionInfo() : null;
        if (info == null) {
            return null;
        }
        Rect crop = info.getCropRect();
        return new ImageTransform.Described(
            info.getResolution().getWidth(),
            info.getResolution().getHeight(),
            new ImageTransform.Region(crop.left, crop.top, crop.right, crop.bottom),
            info.getRotationDegrees()
        );
    }

    private static StillImageProcessor.Source copyOut(
        ImageProxy image,
        ImageTransform.Described stream,
        boolean frontCamera,
        ImageTransform.OrientationHandling handling
    ) {
        int format = image.getFormat();
        if (format != ImageFormat.JPEG) {
            throw new IllegalStateException("unexpected image format " + format);
        }
        ByteBuffer buffer = image.getPlanes()[0].getBuffer();
        buffer.rewind();
        byte[] jpeg = new byte[buffer.remaining()];
        buffer.get(jpeg);
        // CameraX does not cut an in-memory capture down to the view port; it reports the visible
        // region, in the coordinates of the frame it describes, together with that frame's size
        // and rotation. Whether the description fits the bytes is checked when they are decoded.
        Rect crop = image.getCropRect();
        ImageTransform.Described frame = new ImageTransform.Described(
            image.getWidth(),
            image.getHeight(),
            new ImageTransform.Region(crop.left, crop.top, crop.right, crop.bottom),
            image.getImageInfo().getRotationDegrees()
        );
        return new StillImageProcessor.Source(jpeg, frame, stream, frontCamera, handling);
    }

    private void afterCapture() {
        if (isCaptureBusy()) {
            return;
        }
        if (geometryChangedDuringCapture) {
            geometryChangedDuringCapture = false;
            requestGeometryCheck();
        }
    }

    /**
     * @return true when a capture was in flight, or was waiting for a larger still stream, and has
     *         been rejected with {@code reason}
     */
    private boolean abortCapture(String reason) {
        ParkedCapture parked = parkedCapture;
        long token = endActiveCapture();
        if (parked != null) {
            Log.w(TAG, "rejecting the capture that waited for the still stream of g" + parked.generation + ": " + reason);
            event("parked capture rejected");
            reportCaptureError(reason);
            afterCapture();
            return true;
        }
        if (token == CaptureCoordinator.NO_CAPTURE) {
            return false;
        }
        Log.w(TAG, "aborting capture token " + token + ": " + reason);
        reportCaptureError(reason);
        return true;
    }

    private void reportCaptureError(String message) {
        Log.e(TAG, "capture failed: " + message);
        listener.onPictureTakenError(message);
    }

    private void logCapture(
        ActiveCapture capture,
        StillCaptureOptions options,
        StillImageProcessor.Source source,
        StillImageProcessor.Job job,
        int nominalWidth,
        int nominalHeight,
        long deliveredAt
    ) {
        final long number = capture.number;
        final long acceptedAt = capture.acceptedAt;
        ImageTransform.Plan plan = job.plan;
        if (plan == null) {
            return;
        }
        ImageTransform.Region expected = null;
        if (capture.rectangleWidth > 0 && capture.rectangleHeight > 0) {
            expected = ImageTransform.fillCenterCrop(
                job.sourceWidth,
                job.sourceHeight,
                job.rotationDegrees,
                capture.rectangleWidth,
                capture.rectangleHeight
            );
        }
        ImageTransform.FrameGeometry geometry = job.geometry;
        if (geometry != null && geometry.source == ImageTransform.GeometrySource.STREAM) {
            Log.w(
                TAG,
                "capture " +
                    number +
                    ": the frame was described as " +
                    source.frame +
                    " but its bytes are " +
                    job.sourceWidth +
                    "x" +
                    job.sourceHeight +
                    " in the still stream's order; the stream's own region and rotation were used (" +
                    source.stream +
                    ", basis " +
                    geometry.basis +
                    ")"
            );
        }
        if (geometry != null && geometry.basis == ImageTransform.Basis.ASSUMED) {
            // The one case nothing in the picture can settle: both descriptions fit the bytes, they
            // differ by a half turn, the JPEG states no orientation and this camera has not shown
            // yet what it does. The frame's own description is used, as CameraX gives it.
            Log.w(
                TAG,
                "capture " +
                    number +
                    ": the orientation of this picture rests on the frame's description alone (" +
                    source.frame +
                    " against the stream's " +
                    source.stream +
                    "); the JPEG states no orientation and this camera's behaviour is not known yet"
            );
        }
        if (plan.size.limitedByCrop) {
            Log.w(
                TAG,
                "capture " +
                    number +
                    ": the requested size " +
                    options.width +
                    "x" +
                    options.height +
                    " asks for more than this camera supplies for this preview rectangle: the visible part of the bound still stream " +
                    nominalWidth +
                    "x" +
                    nominalHeight +
                    " is " +
                    job.crop +
                    ", and the picture returned is that part, " +
                    plan.displayedWidth +
                    "x" +
                    plan.displayedHeight +
                    " as displayed (encoded " +
                    plan.outputWidth +
                    "x" +
                    plan.outputHeight +
                    "); the session's still requirement is " +
                    StillSizePolicy.StickyRequirement.describe(stillRequirement.boxes())
            );
        }
        Log.i(
            TAG,
            "capture " +
                number +
                " g=" +
                capture.generation +
                " lens=" +
                (capture.front ? "front" : "rear") +
                " mode=" +
                (config.exifPreserving ? "exif" : "normalised") +
                " output=" +
                (config.storeToFile ? "file" : "base64") +
                " R=" +
                capture.rectangleWidth +
                "x" +
                capture.rectangleHeight +
                " stream=" +
                nominalWidth +
                "x" +
                nominalHeight +
                " source=" +
                job.sourceWidth +
                "x" +
                job.sourceHeight +
                " sourceBytes=" +
                source.jpeg.length +
                " rotationDegrees=" +
                job.rotationDegrees +
                " geometry=" +
                (geometry != null ? geometry.source + "/" + geometry.basis : "none") +
                " camera=" +
                source.camera +
                " described=" +
                source.frame.width +
                "x" +
                source.frame.height +
                " reportedCrop=" +
                source.frame.crop +
                " reportedRotation=" +
                source.frame.rotationDegrees +
                " crop=" +
                job.crop +
                " rectangleCrop=" +
                expected +
                " request=" +
                options.width +
                "x" +
                options.height +
                " quality=" +
                options.quality +
                " path=" +
                plan.size.path +
                " sample=" +
                plan.sampleSize +
                " decoded=" +
                job.decodedWidth +
                "x" +
                job.decodedHeight +
                " encoded=" +
                plan.outputWidth +
                "x" +
                plan.outputHeight +
                " displayed=" +
                plan.displayedWidth +
                "x" +
                plan.displayedHeight +
                " exifOrientation=" +
                plan.exifOrientation +
                " mirrored=" +
                plan.mirror +
                " bytes=" +
                job.encodedBytes +
                " limitedByCrop=" +
                plan.size.limitedByCrop +
                " stillRequirement=" +
                StillSizePolicy.StickyRequirement.describe(stillRequirement.boxes()) +
                " waitedForStillStreamMs=" +
                capture.waitedForStillStreamMs +
                " ms[shot=" +
                (deliveredAt - acceptedAt) +
                " decode=" +
                job.decodeMs +
                " transform=" +
                job.transformMs +
                " encode=" +
                job.encodeMs +
                " metadata=" +
                job.metadataMs +
                " process=" +
                job.totalMs +
                " total=" +
                (SystemClock.elapsedRealtime() - acceptedAt) +
                "] mem[pixelsKb=" +
                (job.transientPixelBytes / 1024) +
                " javaKb=" +
                (job.javaHeapAtPeak / 1024) +
                " nativeKb=" +
                (job.nativeHeapAtPeak / 1024) +
                " javaStartKb=" +
                (job.javaHeapAtStart / 1024) +
                " nativeStartKb=" +
                (job.nativeHeapAtStart / 1024) +
                "]"
        );
    }

    // ------------------------------------------------------------------ samples

    /** The sample thread's end of every generation's analyzer. */
    private final FrameTap.Sink sampleSink = new FrameTap.Sink() {
        @Override
        public boolean withhold(long generation) {
            return hooks.withholdAnalysisFrame(generation);
        }

        @Override
        public void onClaimed(FrameTap tap, SampleRequestTracker.Claim<FrameTap.Frame> claim) {
            encodeAnalysisSample(claim);
        }
    };

    /**
     * Takes one sample. The caller has validated {@code quality}. The outcome is reported through
     * {@link Listener#onSampleTaken(String)} or {@link Listener#onSampleTakenError(String)},
     * exactly once.
     */
    void takeSample(final int quality) {
        checkMainThread();
        final Bound g = current;
        final FrameTap tap = g != null && g.bound && !g.failed && g.analysis != null ? g.tap : null;
        final SampleRequestTracker.Request request = sampleGate.admit(
            hasCamera(),
            isPreviewReady(),
            hostResumed,
            quality,
            tap != null ? tap.tracker : null,
            this::reportSampleError
        );
        if (request == null) {
            return;
        }
        final SampleStats stats = new SampleStats();
        stats.number = ++sampleCount;
        stats.token = request.token;
        stats.generation = g.id.generation;
        stats.front = g.front;
        stats.quality = quality;
        sampleStats = stats;
        captureStartsAtSampleAdmission = captureStarts;
        captureBusyAtSampleAdmission = isCaptureBusy();
        // The one deadline of the call starts here. It covers the wait for a frame, the processing
        // and the delivery, and nothing that follows moves it.
        armSampleDeadline(request);

        if (tap == null) {
            sampleFromPreviewView(g, request, stats);
            return;
        }
        stats.source = "analysis";
        try {
            // From here the next frame of this generation's stream is claimed for the request.
            tap.tracker.admit(request);
            if (!tap.tracker.isAnalyzerInstalled()) {
                // Installing the analyzer is what makes the stream deliver frames at all.
                g.analysis.setAnalyzer(sampleExecutorOf(g), tap);
                tap.tracker.claimAnalyzerInstall();
                stats.analyzerInstalledForIt = true;
                event("analyzer installed on g" + g.id.generation);
            }
        } catch (RuntimeException exception) {
            failSample(request, ERROR_SAMPLE_START_PREFIX + CaptureCoordinator.describe(exception));
        }
    }

    /**
     * Sample thread. A frame was claimed for a request; the frame itself is closed already and
     * {@code claim.copy} holds its pixels. Nothing here reads a generation.
     */
    private void encodeAnalysisSample(SampleRequestTracker.Claim<FrameTap.Frame> claim) {
        final SampleRequestTracker.Request request = claim.request;
        final FrameTap.Frame frame = claim.copy;
        final SampleStats stats = statsOf(request);
        String value = null;
        String error = null;
        try {
            if (claim.failure != null) {
                throw claim.failure;
            }
            if (frame == null || request.isCancelled()) {
                // The request was ended while its frame was on the way. It has been settled.
                return;
            }
            stats.frameMs = frame.arrivedAtMs - request.admittedAtMs;
            stats.copyMs = frame.copyMs;
            hooks.beforeSampleEncode(request.token);
            if (request.isCancelled()) {
                return;
            }
            ImageTransform.Region crop = ImageTransform.clampToBuffer(frame.crop, frame.width, frame.height);
            // Never mirrored: the frames of the analysis stream are not, for either camera.
            ImageTransform.Plan plan = ImageTransform.planSample(crop, frame.rotationDegrees, false);
            long mark = SystemClock.uptimeMillis();
            byte[] jpeg = SampleEncoder.encode(frame.pixels, plan, request.quality);
            stats.encodeMs = SystemClock.uptimeMillis() - mark;
            stats.sourceWidth = frame.width;
            stats.sourceHeight = frame.height;
            stats.crop = crop;
            stats.rotationDegrees = plan.pixelRotationDegrees;
            stats.outputWidth = plan.outputWidth;
            stats.outputHeight = plan.outputHeight;
            stats.bytes = jpeg.length;
            if (request.isCancelled()) {
                return;
            }
            value = SampleEncoder.toBase64(jpeg);
        } catch (Throwable thrown) {
            error = ERROR_SAMPLE_PREFIX + CaptureCoordinator.describe(thrown);
        } finally {
            if (frame != null) {
                frame.pixels.recycle();
            }
        }
        postSampleOutcome(request, value, error, stats);
    }

    /**
     * The reduced use-case set has no analysis stream. The sample is what the current slot's view
     * shows: copied here, on the main thread - the view is a texture view, so this is a copy of a
     * texture and not a blocking read-back of a surface - and encoded on the sample thread. Its
     * resolution is the preview rectangle's, not a camera stream's.
     */
    private void sampleFromPreviewView(Bound g, final SampleRequestTracker.Request request, final SampleStats stats) {
        stats.source = "view";
        long mark = SystemClock.uptimeMillis();
        Bitmap copied = null;
        String failure = null;
        try {
            Slot slot = g.slot;
            copied = slot != null ? slot.view.getBitmap() : null;
        } catch (RuntimeException | OutOfMemoryError thrown) {
            failure = ERROR_SAMPLE_PREFIX + CaptureCoordinator.describe(thrown);
        }
        // For this source the "frame" time is the copy on the main thread.
        stats.frameMs = SystemClock.uptimeMillis() - mark;
        if (copied == null || copied.getWidth() < 1 || copied.getHeight() < 1) {
            failSample(request, failure != null ? failure : ERROR_SAMPLE_NO_VIEW_FRAME);
            return;
        }
        // The view shows a front camera mirrored; a sample never is, so that picture is turned back.
        final boolean mirrorBack = g.front;
        // From here the copy has one owner at a time: this hand-off until the sample thread takes
        // it, the sample thread afterwards. Whatever settles the call first gives the copy up at
        // once (releaseViewPicture), also while the sample thread is busy with something else.
        final PictureHandoff<Bitmap> handoff = new PictureHandoff<>(copied, Bitmap::recycle, viewPictures);
        final Runnable encode = () -> encodeViewSample(request, handoff, mirrorBack, stats);
        ThreadPoolExecutor executor = sampleExecutorOf(g);
        pendingViewPicture = handoff;
        pendingViewEncode = encode;
        pendingViewExecutor = executor;
        try {
            executor.execute(encode);
        } catch (RuntimeException rejected) {
            releaseViewPicture();
            failSample(request, ERROR_SAMPLE_PREFIX + CaptureCoordinator.describe(rejected));
        }
    }

    /**
     * Main thread. The sample call was settled, or its generation ends: the copy of the view that
     * still waits for the sample thread is recycled now and its work is taken off that thread's
     * queue. A copy the sample thread is already working on is left to it.
     */
    private void releaseViewPicture() {
        PictureHandoff<Bitmap> handoff = pendingViewPicture;
        if (handoff == null) {
            return;
        }
        Runnable encode = pendingViewEncode;
        ThreadPoolExecutor executor = pendingViewExecutor;
        pendingViewPicture = null;
        pendingViewEncode = null;
        pendingViewExecutor = null;
        if (handoff.release()) {
            if (executor != null && encode != null) {
                executor.remove(encode);
            }
            event("view picture released before its encode");
        }
    }

    /** Sample thread. */
    private void encodeViewSample(
        SampleRequestTracker.Request request,
        PictureHandoff<Bitmap> handoff,
        boolean mirrorBack,
        SampleStats stats
    ) {
        final Bitmap pixels = handoff.take();
        if (pixels == null) {
            // Given up while it waited: the call it was copied for has been settled.
            return;
        }
        String value = null;
        String error = null;
        try {
            if (request.isCancelled()) {
                return;
            }
            hooks.beforeSampleEncode(request.token);
            if (request.isCancelled()) {
                return;
            }
            ImageTransform.Region whole = new ImageTransform.Region(0, 0, pixels.getWidth(), pixels.getHeight());
            // What the view shows is upright already.
            ImageTransform.Plan plan = ImageTransform.planSample(whole, 0, mirrorBack);
            long mark = SystemClock.uptimeMillis();
            byte[] jpeg = SampleEncoder.encode(pixels, plan, request.quality);
            stats.encodeMs = SystemClock.uptimeMillis() - mark;
            stats.sourceWidth = pixels.getWidth();
            stats.sourceHeight = pixels.getHeight();
            stats.crop = whole;
            stats.rotationDegrees = 0;
            stats.mirroredBack = mirrorBack;
            stats.outputWidth = plan.outputWidth;
            stats.outputHeight = plan.outputHeight;
            stats.bytes = jpeg.length;
            if (request.isCancelled()) {
                return;
            }
            value = SampleEncoder.toBase64(jpeg);
        } catch (Throwable thrown) {
            error = ERROR_SAMPLE_PREFIX + CaptureCoordinator.describe(thrown);
        } finally {
            // The sample thread took it, so the sample thread recycles it: never anyone else.
            handoff.done(pixels);
        }
        postSampleOutcome(request, value, error, stats);
    }

    /** @return the statistics of {@code request} when it is the one in flight, otherwise a scratch object */
    private SampleStats statsOf(SampleRequestTracker.Request request) {
        SampleStats known = sampleStats;
        return known != null && known.token == request.token ? known : new SampleStats();
    }

    private void postSampleOutcome(
        final SampleRequestTracker.Request request,
        final String value,
        final String error,
        final SampleStats stats
    ) {
        main.post(() -> {
            // Only the request that is still the active one may settle the call. A late outcome of
            // a request that was aborted, or that passed its deadline, finds another token or none.
            SampleCallGate.Settlement settlement =
                error == null ? sampleGate.onResult(request.token) : sampleGate.onFailure(request.token, error);
            if (!settlement.isSettled()) {
                Log.d(TAG, "dropping the outcome of sample token " + request.token + ": the request is no longer the active one");
                return;
            }
            settleSample(settlement, value, stats);
        });
    }

    /** Main thread. Carries out what the gate decided for the call in flight, and what follows from it. */
    private void settleSample(SampleCallGate.Settlement settlement, String value, SampleStats stats) {
        // Whatever settled the call: a copy of the view that still waits for the sample thread is
        // of no use to anybody now.
        releaseViewPicture();
        cancelSampleDeadline();
        sampleStats = null;
        // The generation the request was admitted on: anything that replaces a generation ends
        // its sample first, so a request that is settled here was admitted on this one.
        Bound g = current;
        if (settlement.expiry != null) {
            Log.e(
                TAG,
                "sample token " + settlement.request.token + " reached its deadline: " + settlement.message + " (" + settlement.expiry + ")"
            );
            event("sample deadline expired: " + settlement.expiry);
        }
        if (settlement.verdict == SampleCallGate.Verdict.RESOLVE) {
            if (stats != null) {
                stats.totalMs = clock.nowMs() - settlement.request.admittedAtMs;
                Log.i(TAG, stats.toString());
                hooks.onSampleDelivered(stats);
            }
            listener.onSampleTaken(value);
        } else {
            reportSampleError(settlement.message);
        }
        if (closed) {
            return;
        }
        // The stream stays active for a while, so that a sample that follows soon does not wait
        // for it to start again; then it is released.
        scheduleIdleRelease();
        if (settlement.expiry == SampleRequestTracker.Expiry.NO_FRAME_EVER) {
            switchSamplesToThePreviewView(g);
        }
    }

    private void failSample(SampleRequestTracker.Request request, String message) {
        SampleCallGate.Settlement settlement = sampleGate.onFailure(request.token, message);
        if (settlement.isSettled()) {
            settleSample(settlement, null, null);
        }
    }

    private void armSampleDeadline(SampleRequestTracker.Request request) {
        cancelSampleDeadline();
        sampleDeadlineWakeUp = new SampleDeadline(request);
        // The same clock the deadline was computed with.
        main.postAtTime(sampleDeadlineWakeUp, request.deadlineAtMs);
    }

    private void cancelSampleDeadline() {
        if (sampleDeadlineWakeUp != null) {
            main.removeCallbacks(sampleDeadlineWakeUp);
            sampleDeadlineWakeUp = null;
        }
    }

    private void onSampleDeadline(SampleRequestTracker.Request request) {
        SampleCallGate.Settlement settlement = sampleGate.onDeadline(request);
        if (settlement.isSettled()) {
            settleSample(settlement, null, null);
        }
    }

    /** @return true when a sample was in flight and has been rejected with {@code reason} */
    private boolean abortSample(String reason) {
        SampleRequestTracker.Request request = endSample();
        if (request == null) {
            return false;
        }
        Log.w(TAG, "aborting sample token " + request.token + ": " + reason);
        reportSampleError(reason);
        return true;
    }

    /**
     * Ends the sample in flight without reporting anything: its token is retired, its request is
     * cancelled - so a frame is not claimed for it, or its encode stops at the next step - and its
     * deadline is disarmed.
     *
     * @return the request that was ended, or null
     */
    private SampleRequestTracker.Request endSample() {
        SampleRequestTracker.Request request = sampleGate.abort();
        cancelSampleDeadline();
        releaseViewPicture();
        sampleStats = null;
        return request;
    }

    private void reportSampleError(String message) {
        Log.e(TAG, "sample failed: " + message);
        listener.onSampleTakenError(message);
    }

    /**
     * A sample's deadline passed on an analysis stream that has never delivered a frame. That call
     * was rejected; the calls after it must not meet the same end. The reduced use-case set is
     * bound - a new generation - and samples are taken from the preview view until the next
     * generation, which tries the analysis stream again. A stream that has delivered a frame
     * before, or an encode that was slow, never gets here.
     *
     * <p>"The analysis stream is dead" is concluded only from a wait during which the camera was
     * otherwise working. No frame says nothing about that one stream when a capture was in flight
     * at any time while the sample waited - a capture can hold the other streams back for as long
     * as it takes - or when the preview itself is not streaming, as while the camera is being
     * reopened after another client took it. Then nothing is rebound: the generation stays, and
     * the next sample that waits in vain while the camera works decides.
     *
     * <p>When each of the three is read. "Never delivered a frame" is decided against the request's
     * deadline itself, a point in time ({@link SampleRequestTracker#expire}): a frame that arrives
     * after that point, while this has not run yet, changes neither the message nor this verdict.
     * "A capture was in flight" covers the whole wait, from the sample's admission to this moment.
     * "The preview is streaming" is read once, here, on the main thread, at the moment the
     * deadline is handled - by the deadline's own wake-up, or by a late result when that is handled
     * first - which is later than the deadline itself when the main thread was busy. It is the
     * state at that moment, not a record of the wait: a preview that stopped and started again
     * while the sample waited is taken as streaming.
     */
    private void switchSamplesToThePreviewView(Bound g) {
        if (closed || g == null || g != current || g.failed || !g.bound || !hostResumed || evidence.isFailed()) {
            return;
        }
        if (captureBusyAtSampleAdmission || captureStarts != captureStartsAtSampleAdmission || isCaptureBusy()) {
            event("sample source kept: a capture was in flight while the sample waited");
            return;
        }
        if (!isPreviewStreaming(g)) {
            event("sample source kept: the preview is not streaming");
            return;
        }
        Log.w(
            TAG,
            "the analysis stream of g" +
                g.id.generation +
                " delivered no frame within " +
                SampleRequestTracker.DEADLINE_MS +
                " ms of the first sample that waited for one, while the preview was streaming and no capture was in flight; binding the reduced use-case set. Samples are taken from the preview view, at its resolution, until the next bind"
        );
        Bound next = openGeneration(GenerationEvidence.Reason.SAMPLE_SOURCE);
        next.firstStep = BindLadder.Configuration.I1;
        pump();
    }

    /** @return true while the view of the generation's current slot reports that it is drawing camera frames */
    private boolean isPreviewStreaming(Bound g) {
        Boolean forced = hooks.previewStreaming();
        if (forced != null) {
            return forced;
        }
        Slot slot = g.slot;
        return slot != null && slot.source.getValue() == PreviewView.StreamState.STREAMING;
    }

    private void scheduleIdleRelease() {
        cancelIdleRelease();
        Bound g = current;
        if (g == null || g.tap == null || !g.tap.tracker.isAnalyzerInstalled()) {
            return;
        }
        final FrameTap tap = g.tap;
        final long seq = tap.tracker.activitySeq();
        idleReleaseWakeUp = () -> {
            idleReleaseWakeUp = null;
            releaseAnalyzerIfIdle(tap, seq);
        };
        main.postDelayed(idleReleaseWakeUp, SampleRequestTracker.IDLE_RELEASE_MS);
    }

    private void cancelIdleRelease() {
        if (idleReleaseWakeUp != null) {
            main.removeCallbacks(idleReleaseWakeUp);
            idleReleaseWakeUp = null;
        }
    }

    /**
     * Clears the analyzer when the stream has been idle since the release was scheduled: the
     * generation is still the current one, no sample was admitted meanwhile and none is waiting.
     */
    private void releaseAnalyzerIfIdle(FrameTap tap, long seq) {
        Bound g = current;
        if (closed || g == null || g.tap != tap || g.analysis == null) {
            return;
        }
        if (!tap.tracker.releaseIfIdle(seq)) {
            return;
        }
        g.analysis.clearAnalyzer();
        event("analyzer released on g" + tap.generation);
    }

    // ------------------------------------------------------------------ stream selection

    /**
     * The preview stream. Its aspect family follows the rectangle's shape, exactly as the still
     * stream's does; its size is left to CameraX, which takes the largest size of that family
     * within its own preview bound (the display size, at most 1080p). No resolution strategy is
     * set: setting one would lift that bound, and this selector is not meant to raise or cap the
     * preview resolution.
     *
     * <p>Why not CameraX's plain default: the default asks for 4:3 whatever the view is, so a tall
     * rectangle would show the middle of a 4:3 stream although a 16:9 stream of the same camera
     * covers it with more pixels. Choosing the stream that suits the view - with the axes compared
     * the right way round - is what a consumer patch on the old Camera1 size selection was for.
     * CameraX compares sizes in sensor axes itself, so only the choice of family is made here.
     */
    static ResolutionSelector previewSelector(boolean wide) {
        return new ResolutionSelector.Builder().setAspectRatioStrategy(aspectStrategy(wide)).build();
    }

    /**
     * The still stream. The rectangle's shape picks the aspect family; within it the size nearest
     * to about two megapixels from below is preferred, and sizes with fewer than
     * {@link StillSizePolicy#DEFAULT_PIXEL_BUDGET} pixels come before all others whatever their
     * family. Larger sizes stay at the end of the list, so a camera with no small JPEG size still
     * binds.
     */
    static ResolutionSelector stillSelector(boolean wide) {
        return stillSelector(wide, (supportedSizes, rotationDegrees) ->
            toSizes(StillStreamSelection.underBudgetFirst(toArrays(supportedSizes)))
        );
    }

    /**
     * The still stream of one generation: the selector above, with the order of preference taken
     * from {@link StillStreamSelection} for the session's requirement as it is now. Without a
     * requirement that is the order above. What the camera offered is kept by the filter, where the
     * generation reads it, so that a later capture can tell whether a rebind would give it more.
     */
    private ResolutionSelector stillSelectorFor(Bound g, boolean wide, int rectangleWidth, int rectangleHeight) {
        g.required = stillRequirement.boxes();
        g.requiredLong = stillRequirement.getLongEdge();
        g.requiredShort = stillRequirement.getShortEdge();
        if (g.stillFilter != null) {
            // An earlier attempt to bind this generation: its use case is not used again.
            g.stillFilter.detach();
        }
        g.stillFilter = new StillStreamFilter(hooks, rectangleWidth, rectangleHeight, g.required);
        return stillSelector(wide, g.stillFilter);
    }

    /** @return the filter of the current generation's still stream; null when there is none. For tests. */
    StillStreamFilter currentStillFilter() {
        Bound g = current;
        return g != null ? g.stillFilter : null;
    }

    /**
     * The order of preference among the still sizes of one generation.
     *
     * <p>CameraX keeps the configuration of a use case reachable after the use case has been
     * unbound - seen in a heap dump: from the requests and pending continuations of its camera
     * layer, and from the last use-case set of its camera - and a resolution filter is part of that
     * configuration. So this one holds nothing that leads back to the session: the numbers it
     * orders by, what the camera offered, and the session's seams only until its generation ends
     * ({@link #detach}). Written as a lambda that captured the session and the generation, it kept
     * ended sessions, and everything they referred to, in memory.
     */
    static final class StillStreamFilter implements ResolutionFilter {

        private final int rectangleWidth;
        private final int rectangleHeight;
        /** The requests to serve, {@code {longEdge, shortEdge}} each: a copy of numbers, empty when none. */
        private final int[][] required;
        private volatile Hooks hooks;
        private volatile List<int[]> sizes;
        private volatile int rotationDegrees;

        StillStreamFilter(Hooks hooks, int rectangleWidth, int rectangleHeight, int[][] required) {
            this.hooks = hooks;
            this.rectangleWidth = rectangleWidth;
            this.rectangleHeight = rectangleHeight;
            this.required = required;
        }

        @NonNull
        @Override
        public List<Size> filter(@NonNull List<Size> supportedSizes, int rotationDegrees) {
            List<int[]> offered = toArrays(supportedSizes);
            Hooks seams = hooks;
            List<int[]> onOffer = seams != null ? seams.stillSizesOnOffer(offered) : offered;
            if (onOffer == null || onOffer.isEmpty()) {
                onOffer = offered;
            }
            this.sizes = onOffer;
            this.rotationDegrees = rotationDegrees;
            List<int[]> ordered = StillStreamSelection.order(onOffer, rotationDegrees, rectangleWidth, rectangleHeight, required);
            if (required.length == 0 && seams != null) {
                List<int[]> reordered = seams.defaultStillOrder(ordered);
                if (reordered != null && !reordered.isEmpty()) {
                    ordered = reordered;
                }
            }
            return toSizes(ordered);
        }

        /** @return the still sizes on offer at the last bind, {@code {width, height}} each; null before one */
        List<int[]> sizesOnOffer() {
            return sizes;
        }

        /** @return the rotation of the frames of {@link #sizesOnOffer} */
        int rotationOfTheSizes() {
            return rotationDegrees;
        }

        /** The generation has ended: from now on this holds numbers only. */
        void detach() {
            hooks = null;
        }

        /** @return true when {@link #detach} has been called */
        boolean isDetached() {
            return hooks == null;
        }
    }

    private static List<int[]> toArrays(List<Size> sizes) {
        List<int[]> arrays = new ArrayList<>(sizes.size());
        for (Size size : sizes) {
            arrays.add(new int[] { size.getWidth(), size.getHeight() });
        }
        return arrays;
    }

    private static List<Size> toSizes(List<int[]> arrays) {
        List<Size> sizes = new ArrayList<>(arrays.size());
        for (int[] size : arrays) {
            sizes.add(new Size(size[0], size[1]));
        }
        return sizes;
    }

    private static ResolutionSelector stillSelector(boolean wide, ResolutionFilter order) {
        return new ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspectStrategy(wide))
            .setResolutionStrategy(
                new ResolutionStrategy(
                    wide ? new Size(1920, 1080) : new Size(1600, 1200),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                )
            )
            .setResolutionFilter(order)
            .build();
    }

    /**
     * The analysis stream: the family's aspect, at most about 1280 pixels on the long edge, and no
     * filter - every smaller size stays a candidate, so CameraX can settle for one the device's
     * hardware level allows next to the preview and the still stream.
     */
    static ResolutionSelector analysisSelector(boolean wide) {
        return new ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspectStrategy(wide))
            .setResolutionStrategy(
                new ResolutionStrategy(
                    wide ? new Size(1280, 720) : new Size(1280, 960),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                )
            )
            .build();
    }

    private static AspectRatioStrategy aspectStrategy(boolean wide) {
        return wide ? AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY : AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY;
    }

    private String describeSelectors(Bound g) {
        boolean wide = PreviewGeometry.isWideFamily(g.width, g.height);
        return (
            "family=" +
            (wide ? "16:9" : "4:3") +
            " previewSelector=" +
            (wide ? "16:9" : "4:3") +
            "-family/camerax-size" +
            " stillSelector=" +
            (wide ? "1920x1080" : "1600x1200") +
            "/closest-lower-then-higher/" +
            (g.required.length > 0
                ? "smallest-serving-" + StillSizePolicy.StickyRequirement.describe(g.required)
                : "under-" + StillSizePolicy.DEFAULT_PIXEL_BUDGET) +
            "-first stillSizesOnOffer=" +
            describeSizes(g.stillFilter != null ? g.stillFilter.sizesOnOffer() : null) +
            " analysisSelector=" +
            (g.analysis != null ? (wide ? "1280x720" : "1280x960") + "/closest-lower-then-higher" : "none") +
            " sourceJpegQuality=" +
            SOURCE_JPEG_QUALITY
        );
    }

    // ------------------------------------------------------------------ diagnostics

    /** @return a copy of what is bound now */
    Snapshot snapshot() {
        Snapshot snapshot = new Snapshot();
        snapshot.generation = evidence.currentGeneration();
        snapshot.slot = evidence.currentSlot();
        snapshot.session = evidence.currentSession();
        snapshot.ready = isPreviewReady();
        snapshot.failed = evidence.isFailed();
        snapshot.containerChildren = container != null ? container.getChildCount() : 0;
        snapshot.stillRequirementLong = stillRequirement.getLongEdge();
        snapshot.stillRequirementShort = stillRequirement.getShortEdge();
        snapshot.stillRequirement = StillSizePolicy.StickyRequirement.describe(stillRequirement.boxes());
        snapshot.captureParked = parkedCapture != null;
        snapshot.sampleInFlight = sampleGate.isInFlight();
        snapshot.viewPicturesOwned = viewPictures.owned();
        snapshot.mostViewPicturesOwned = viewPictures.mostOwnedAtOnce();
        snapshot.viewPicturesEver = viewPictures.everOwned();
        Bound g = current;
        if (g == null) {
            return snapshot;
        }
        snapshot.boundRequirementLong = g.requiredLong;
        snapshot.boundRequirementShort = g.requiredShort;
        snapshot.boundRequirement = StillSizePolicy.StickyRequirement.describe(g.required);
        List<int[]> onOffer = g.stillFilter != null ? g.stillFilter.sizesOnOffer() : null;
        if (onOffer != null) {
            snapshot.stillSizesOnOffer = new ArrayList<>(onOffer);
        }
        if (g.tap != null) {
            snapshot.analyzerInstalled = g.tap.tracker.isAnalyzerInstalled();
            snapshot.analysisFrameSeen = g.tap.tracker.hasSeenFrame();
        }
        snapshot.reason = g.id.reason;
        snapshot.configuration = g.configuration;
        snapshot.front = g.front;
        snapshot.bound = g.bound && !g.failed;
        snapshot.failed = snapshot.failed || g.failed;
        snapshot.rectangleWidth = g.width;
        snapshot.rectangleHeight = g.height;
        if (g.viewPort != null) {
            snapshot.viewPortRotation = g.viewPort.getRotation();
        }
        if (g.preview != null) {
            snapshot.previewTargetRotation = g.preview.getTargetRotation();
            ResolutionInfo info = g.preview.getResolutionInfo();
            if (info != null) {
                snapshot.previewResolution = info.getResolution();
                snapshot.previewCrop = info.getCropRect();
                snapshot.previewRotationDegrees = info.getRotationDegrees();
            }
        }
        if (g.capture != null) {
            snapshot.captureTargetRotation = g.capture.getTargetRotation();
            ResolutionInfo info = g.capture.getResolutionInfo();
            if (info != null) {
                snapshot.captureResolution = info.getResolution();
                snapshot.captureCrop = info.getCropRect();
                snapshot.captureRotationDegrees = info.getRotationDegrees();
            }
        }
        if (g.analysis != null) {
            snapshot.analysisTargetRotation = g.analysis.getTargetRotation();
            ResolutionInfo info = g.analysis.getResolutionInfo();
            if (info != null) {
                snapshot.analysisResolution = info.getResolution();
                snapshot.analysisCrop = info.getCropRect();
            }
        }
        if (g.camera != null) {
            snapshot.sensorRotationDegrees = g.camera.getCameraInfo().getSensorRotationDegrees();
        }
        if (g.slot != null) {
            snapshot.viewMode = g.slot.view.getImplementationMode();
        }
        return snapshot;
    }

    /** Notes once that options accepted by {@code start()} have no effect yet. */
    void noteIgnoredOptions(boolean enableZoom, boolean enableOpacity) {
        if (ignoredOptionsLogged || (!enableZoom && !enableOpacity)) {
            return;
        }
        ignoredOptionsLogged = true;
        Log.w(
            TAG,
            "start options without effect in this build (migration stage 3a):" +
                (enableZoom ? " enableZoom" : "") +
                (enableOpacity ? " enableOpacity" : "")
        );
    }

    /**
     * @return whether the device has a camera facing that way
     * @throws IllegalStateException when the device could not answer - which is not the same as
     *         answering "no"
     */
    private boolean hasLens(boolean frontLens) {
        try {
            Boolean forced = hooks.lensAvailable(frontLens);
            if (forced != null) {
                return forced;
            }
            if (provider == null) {
                throw new IllegalStateException("the camera provider is not available");
            }
            return provider.hasCamera(frontLens ? CameraSelector.DEFAULT_FRONT_CAMERA : CameraSelector.DEFAULT_BACK_CAMERA);
        } catch (Exception exception) {
            String reason = "could not query the " + lensName(frontLens) + " camera: " + CaptureCoordinator.describe(exception);
            Log.w(TAG, reason);
            throw new IllegalStateException(reason, exception);
        }
    }

    private static String lensName(boolean frontLens) {
        return frontLens ? "front" : "rear";
    }

    private static String describeSizes(List<int[]> sizes) {
        if (sizes == null) {
            return "unknown";
        }
        StringBuilder builder = new StringBuilder("[");
        for (int[] size : sizes) {
            if (builder.length() > 1) {
                builder.append(' ');
            }
            builder.append(size[0]).append('x').append(size[1]);
        }
        return builder.append(']').toString();
    }

    private static String flat(Rect rect) {
        return rect == null ? "null" : "(" + rect.left + ", " + rect.top + ")-(" + rect.right + ", " + rect.bottom + ")";
    }

    private void event(String description) {
        Log.d(TAG, description);
        hooks.onEvent(description);
    }

    private static void checkMainThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw new IllegalStateException("must be called on the main thread");
        }
    }
}
