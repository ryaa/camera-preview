package com.ahm.capacitor.camera.preview;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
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
 * runs on one dedicated thread and reports back to the main thread.
 *
 * <p><b>Migration stage 2.</b> This class provides the preview, its lifecycle, readiness, geometry
 * and still capture. Sampling, flash, opacity, gestures, recording and larger still streams on
 * demand are not built yet; an {@code ImageAnalysis} use case is already bound, with no analyzer, so
 * that the stream combination is the final one.
 */
final class CameraXPreviewSession {

    static final String TAG = "CameraXPreviewSession";

    /** Appears once per session in the log, so a run can show which backend was in use. */
    static final String BACKEND_MARKER = "backend=camerax stage=2";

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

    /** Receives the outcome of every call the session settles. Always called on the main thread. */
    interface Listener {
        void onCameraStarted();

        void onCameraStartError(String message);

        void onCameraFlipped();

        void onCameraFlipError(String message);

        void onPictureTaken(String value);

        void onPictureTakenError(String message);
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
                containerChildren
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
        Preview preview;
        ImageCapture capture;
        ImageAnalysis analysis;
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
            String cameraKey
        ) {
            this.token = token;
            this.number = number;
            this.acceptedAt = acceptedAt;
            this.generation = generation;
            this.front = front;
            this.rectangleWidth = rectangleWidth;
            this.rectangleHeight = rectangleHeight;
            this.cameraKey = cameraKey;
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
        } else {
            // stop() has rejected the call itself; the capture still has to be ended here, and
            // whatever it has written or is about to write must not stay.
            endActiveCapture();
        }
        GenerationEvidence.Cancellation cancellation = evidence.shutDown();
        // Only the session's own timers and its geometry check are cancelled. The handler is not
        // cleared wholesale: the outcome of a capture that the still thread has already handed
        // over is waiting in it, and that hand-over is what removes an undelivered picture file.
        cancelDeadlineWakeUps();
        cancelRecoveryWakeUp();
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
        // removes whatever it wrote.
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

        // The accepted capture is settled before the camera goes away.
        abortCapture(ERROR_PAUSED_BEFORE_CAPTURE);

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
        return router.checkCanFlip(hasCamera(), isPreviewReady(), hostResumed, captureCoordinator.isCaptureInProgress());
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
        GenerationEvidence.Generation id = evidence.beginGeneration(reason);
        cancelRecoveryWakeUp();
        if (previous != null) {
            retire(previous);
        }

        Bound next = new Bound(id, front);
        current = next;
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
            .setResolutionSelector(stillSelector(wide))
            .setTargetRotation(rotation)
            .build();

        ImageAnalysis analysis = null;
        if (configuration == BindLadder.Configuration.I0) {
            // Bound without an analyzer: it delivers nothing yet, but the stream combination is the
            // one the finished backend will run with.
            analysis = new ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(analysisSelector(wide))
                .setTargetRotation(rotation)
                .build();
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
        if (g.analysis != null) {
            g.analysis.clearAnalyzer();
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
                abortCapture(ERROR_FAILED_BEFORE_CAPTURE);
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
        // The device may have been turned while this generation was being bound.
        requestGeometryCheck();
    }

    /** The deadline of a waiting call has passed: the generation gives its camera back and the call is rejected. */
    private void timeOut(PreviewOperationRouter.Operation operation) {
        cancelRecoveryWakeUp();
        abortCapture(ERROR_FAILED_BEFORE_CAPTURE);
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
        // capture belongs to the generation that has just failed and is settled here, once.
        abortCapture(ERROR_FAILED_BEFORE_CAPTURE);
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
            abortCapture(ERROR_FAILED_BEFORE_CAPTURE);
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
        abortCapture(ERROR_FAILED_BEFORE_CAPTURE);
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
        if (captureCoordinator.isCaptureInProgress()) {
            // The capture in flight keeps the geometry it was accepted with; the rebind follows it.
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
        final Bound g = current;
        final long token = captureCoordinator.beginCapture(hasCamera(), isPreviewReady(), hostResumed, this::reportCaptureError);
        if (token == CaptureCoordinator.NO_CAPTURE) {
            return;
        }
        final long number = ++captureCount;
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
            cameraKey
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
        if (geometryChangedDuringCapture && !captureCoordinator.isCaptureInProgress()) {
            geometryChangedDuringCapture = false;
            requestGeometryCheck();
        }
    }

    /** @return true when a capture was in flight and has been rejected with {@code reason} */
    private boolean abortCapture(String reason) {
        long token = endActiveCapture();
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
                    " is larger than the visible part of the current still stream (" +
                    plan.displayedWidth +
                    "x" +
                    plan.displayedHeight +
                    "); capped at that size. Larger still streams on demand are not available in this build (migration stage 2)"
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
        ResolutionFilter underBudgetFirst = (supportedSizes, rotationDegrees) -> {
            List<Size> under = new ArrayList<>();
            List<Size> over = new ArrayList<>();
            for (Size size : supportedSizes) {
                if ((long) size.getWidth() * (long) size.getHeight() < StillSizePolicy.DEFAULT_PIXEL_BUDGET) {
                    under.add(size);
                } else {
                    over.add(size);
                }
            }
            under.addAll(over);
            return under;
        };
        return new ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspectStrategy(wide))
            .setResolutionStrategy(
                new ResolutionStrategy(
                    wide ? new Size(1920, 1080) : new Size(1600, 1200),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                )
            )
            .setResolutionFilter(underBudgetFirst)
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
            "/closest-lower-then-higher/under-" +
            StillSizePolicy.DEFAULT_PIXEL_BUDGET +
            "-first analysisSelector=" +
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
        Bound g = current;
        if (g == null) {
            return snapshot;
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
            "start options without effect in this build (migration stage 2):" +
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
