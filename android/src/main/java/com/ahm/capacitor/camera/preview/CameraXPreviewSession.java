package com.ahm.capacitor.camera.preview;

import android.annotation.SuppressLint;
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
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import androidx.annotation.NonNull;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraControl;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.CameraState;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.FocusMeteringResult;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.MeteringPoint;
import androidx.camera.core.Preview;
import androidx.camera.core.ResolutionInfo;
import androidx.camera.core.SurfaceRequest;
import androidx.camera.core.UseCase;
import androidx.camera.core.UseCaseGroup;
import androidx.camera.core.ViewPort;
import androidx.camera.core.ZoomState;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionFilter;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.video.AudioStats;
import androidx.camera.video.FallbackStrategy;
import androidx.camera.video.FileOutputOptions;
import androidx.camera.video.PendingRecording;
import androidx.camera.video.Quality;
import androidx.camera.video.QualitySelector;
import androidx.camera.video.Recorder;
import androidx.camera.video.Recording;
import androidx.camera.video.RecordingStats;
import androidx.camera.video.VideoCapture;
import androidx.camera.video.VideoRecordEvent;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.core.util.Consumer;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;
import com.google.common.util.concurrent.ListenableFuture;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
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
 * <p><b>Controls.</b> The flash mode ({@link FlashControl}), the zoom ratio ({@link ZoomPolicy}) and
 * the opacity belong to the session and are applied again to every generation of the same lens: a
 * rebind for rotation, a resume or a larger still stream keeps them, a flip resets flash and zoom,
 * a new session starts from the defaults. A torch or zoom request is answered by the camera later;
 * only the answer to the newest request of the generation it was made on counts, and a capture
 * that waited for a larger still stream resumes when those answers are in. Pinch and tap are seen
 * through the window ({@link PreviewTouchObserver}) and act only inside the preview rectangle.
 *
 * <p><b>Recording.</b> Who records, and what each call is told, is decided by
 * {@link RecordingController}; this class is the camera it records with
 * ({@link RecordingController.Camera}). A recording gets a generation of its own, bound on demand:
 * preview + video + still, or preview + video when that cannot be bound. If neither can, the
 * recording does not start and the idle use cases are bound again - the preview does not fail for
 * it. While that generation is the current one its geometry is fixed: a turn of the display or a
 * resized rectangle keeps the preview upright and rebinds nothing, and a picture is refused for as
 * long as the rectangle and the display are not those the generation was bound with. A picture
 * taken while recording comes from the still stream that is bound, of the default budget, without
 * a rebind. When the recording ends - whichever way, the controller says so once - the idle use
 * cases are bound again with the geometry that is current then, unless the session is paused,
 * failed or closed: a resume binds them anyway.
 *
 * <p><b>Migration stage 3C.</b> Every method of the Android API runs on CameraX.
 */
final class CameraXPreviewSession implements RecordingController.Camera {

    static final String TAG = "CameraXPreviewSession";

    /** Appears once per session in the log, so a run can show which backend was in use. */
    static final String BACKEND_MARKER = "backend=camerax stage=3c";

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

    /** What a recording is told on a preview that has not shown a frame, is paused, or is being rebound. */
    static final String ERROR_PREVIEW_NOT_READY = "camera preview is not ready";
    static final String ERROR_RECORD_WHILE_CAPTURE = "video recording cannot start while a capture is in progress";
    static final String ERROR_RECORD_WHILE_SAMPLE = "video recording cannot start while a capture sample is in progress";
    static final String ERROR_RECORD_WHILE_FLASH = "video recording cannot start while a flash mode change is in progress";
    static final String ERROR_RECORDING_SET_PREFIX = "the camera cannot record video with this preview: ";
    static final String ERROR_RECORDING_NOT_BOUND = "the recording use cases are not ready";
    /** The recording is bound without a still use case: this device could not bind one next to the video. */
    static final String ERROR_CAPTURE_WHILE_RECORDING_UNAVAILABLE = "capture is not available while recording on this device";
    /** The rectangle or the display is not what the recording was bound with: a picture would not match what is shown. */
    static final String ERROR_CAPTURE_GEOMETRY_CHANGED = "capture is not available until the recording stops: the preview geometry changed";

    static final String ERROR_PAUSED_BEFORE_FLASH = "camera preview was paused before the flash mode was set";
    static final String ERROR_DESTROYED_BEFORE_FLASH = "camera preview was destroyed before the flash mode was set";
    static final String ERROR_SWITCHED_BEFORE_FLASH = "camera was switched before the flash mode was set";
    static final String ERROR_RESTARTED_BEFORE_FLASH = "camera preview was restarted before the flash mode was set";
    static final String ERROR_FAILED_BEFORE_FLASH = "camera preview failed before the flash mode was set";

    /**
     * How long the camera has to answer a request to light or to put out the torch. The request is
     * a few frames' work; a camera that says nothing for this long is not going to.
     */
    static final long FLASH_CHANGE_TIMEOUT_MS = 5_000L;
    /**
     * How long the camera of a generation that was bound for a session with a lit torch or a zoom
     * has, from that generation's first frame on, to bring them back. Before the first frame the
     * camera cannot answer, and the wait for that frame has its own bound; after it, a camera that
     * says nothing for this long is not going to.
     */
    static final long CONTROLS_RESTORE_TIMEOUT_MS = 5_000L;

    /** The capture that waited for a larger still stream found the zoom it was framed with gone. */
    static final String ERROR_ZOOM_NOT_RESTORED = StillPipeline.ERROR_PREFIX + "the zoom could not be restored on the larger still stream";
    /** The same for the torch it was framed in the light of. */
    static final String ERROR_TORCH_NOT_RESTORED =
        StillPipeline.ERROR_PREFIX + "the torch could not be restored on the larger still stream";
    /** The capture was asked for while a camera that was bound again was still being brought back to the zoom, and it could not be. */
    static final String ERROR_ZOOM_NOT_RESTORED_AFTER_REBIND =
        StillPipeline.ERROR_PREFIX + "the zoom could not be restored after the camera was bound again";
    /** The same for the torch. */
    static final String ERROR_TORCH_NOT_RESTORED_AFTER_REBIND =
        StillPipeline.ERROR_PREFIX + "the torch could not be restored after the camera was bound again";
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

        void onFlashModeSet();

        void onFlashModeError(String message);

        /**
         * The preview of this session has failed - its start, a camera switch, or its camera after
         * it was running - and the session, which stays attached, shows nothing. Called once per
         * failure, before the call that waited is rejected; never for a pause, a stop, a start
         * that a camera switch replaced, or after the session was closed. The host takes back what
         * it gave the preview.
         *
         * @param session the session that failed, so that a listener can tell it from another one
         */
        void onPreviewFailed(CameraXPreviewSession session);

        /**
         * The session that reported {@link #onPreviewFailed} shows frames again, after the host was
         * in the background. Called before a call that waits for those frames is resolved.
         */
        void onPreviewRecovered(CameraXPreviewSession session);
    }

    /**
     * What the session tells whoever owns recordings. Always called on the main thread.
     *
     * <p>The two recorder callbacks carry a recording id and nothing of the session: the recorder
     * keeps its listener until the file is finished, which can be after the session is closed.
     */
    interface RecordingListener {
        /** The idle preview of {@code session} shows frames on a resumed host. */
        void onIdlePreviewReady(CameraXPreviewSession session);

        /** The recording generation of {@code id} shows frames: its recorder can be started. */
        void onRecordingSetReady(CameraXPreviewSession session, long id);

        /** The use cases of the recording {@code id} could not be bound; the idle ones are bound again. */
        void onRecordingSetFailed(CameraXPreviewSession session, long id, String reason);

        /** The preview of {@code session} failed. Called after {@link Listener#onPreviewFailed}. */
        void onPreviewFailed(CameraXPreviewSession session, String reason);

        void onRecorderStarted(long id);

        /**
         * @param error the error code of the recorder's {@code Finalize} event
         * @param audioState the state of the audio when the recording ended, from the same event: a
         *        recorder that lost its audio goes on with the picture and reports no error for it
         */
        void onRecorderFinalized(long id, int error, int audioState);
    }

    /** The options of {@code start()} the session needs. */
    static final class Config {

        final boolean frontCamera;
        final PreviewGeometry.Request rectangle;
        final boolean storeToFile;
        /** {@code disableExifHeaderStripping}. */
        final boolean exifPreserving;
        /** {@code toBack}: the preview lies under the WebView instead of over it. */
        final boolean toBack;
        /** {@code enableOpacity}: {@code setOpacity()} changes the alpha of the preview. */
        final boolean enableOpacity;
        /** {@code enableZoom}: a pinch on the preview zooms and a tap on it focuses. */
        final boolean enableZoom;
        /** {@code disableAudio}: recordings of this session have no sound and never ask for the microphone. */
        final boolean disableAudio;

        Config(boolean frontCamera, PreviewGeometry.Request rectangle, boolean storeToFile, boolean exifPreserving) {
            this(frontCamera, rectangle, storeToFile, exifPreserving, false, false, false);
        }

        Config(
            boolean frontCamera,
            PreviewGeometry.Request rectangle,
            boolean storeToFile,
            boolean exifPreserving,
            boolean toBack,
            boolean enableOpacity,
            boolean enableZoom
        ) {
            this(frontCamera, rectangle, storeToFile, exifPreserving, toBack, enableOpacity, enableZoom, false);
        }

        Config(
            boolean frontCamera,
            PreviewGeometry.Request rectangle,
            boolean storeToFile,
            boolean exifPreserving,
            boolean toBack,
            boolean enableOpacity,
            boolean enableZoom,
            boolean disableAudio
        ) {
            this.disableAudio = disableAudio;
            this.frontCamera = frontCamera;
            this.rectangle = rectangle;
            this.storeToFile = storeToFile;
            this.exifPreserving = exifPreserving;
            this.toBack = toBack;
            this.enableOpacity = enableOpacity;
            this.enableZoom = enableZoom;
        }
    }

    /**
     * Seams for the instrumented tests. The defaults intercept nothing, and production code never
     * passes anything else.
     */
    static class Hooks {

        /** Stands in for the camera's answer to "does this lens have a flash unit". */
        boolean hasFlashUnit(boolean reported) {
            return reported;
        }

        /** The request to light or to put out the torch; a test answers it in its own time, or not at all. */
        ListenableFuture<Void> enableTorch(CameraControl control, boolean on) {
            return control.enableTorch(on);
        }

        /** How long a torch request is waited for. */
        long flashChangeTimeoutMs() {
            return FLASH_CHANGE_TIMEOUT_MS;
        }

        /** How long, from its first frame on, a generation is given to bring the torch and the zoom back. */
        long controlsRestoreTimeoutMs() {
            return CONTROLS_RESTORE_TIMEOUT_MS;
        }

        /** The request for a zoom ratio. */
        ListenableFuture<Void> setZoomRatio(CameraControl control, float ratio) {
            return control.setZoomRatio(ratio);
        }

        /** Stands in for the zoom range of the lens. @return {min, max} */
        float[] zoomRange(float min, float max) {
            return new float[] { min, max };
        }

        /** Stands in for what the camera says about its zoom; null is a camera that says nothing. */
        ZoomState zoomState(ZoomState reported) {
            return reported;
        }

        /** Stands in for the camera's answer to "can you focus or meter there". */
        boolean isFocusMeteringSupported(CameraInfo info, FocusMeteringAction action) {
            return info.isFocusMeteringSupported(action);
        }

        /** The request to focus and meter for a point of the preview. */
        ListenableFuture<FocusMeteringResult> startFocusAndMetering(CameraControl control, FocusMeteringAction action) {
            return control.startFocusAndMetering(action);
        }

        /** The request for a picture. A test may throw instead, or answer it in its own time, or not at all. */
        void takePicture(ImageCapture capture, Executor executor, ImageCapture.OnImageCapturedCallback callback) {
            capture.takePicture(executor, callback);
        }

        /** Called before each bind attempt; throwing makes that attempt fail. */
        void beforeBind(BindLadder.Configuration configuration) throws Exception {}

        /** Gives a recording that was prepared its audio. Called only when audio was asked for. */
        @SuppressLint("MissingPermission") // As startRecorder(), which is where it is called.
        PendingRecording enableAudio(PendingRecording pending) {
            return pending.withAudioEnabled();
        }

        /**
         * Starts a recording that was prepared. A test may throw instead, or start it with a
         * listener of its own that passes the recorder's events on later, or never.
         */
        Recording startRecording(PendingRecording pending, Executor executor, Consumer<VideoRecordEvent> listener) {
            return pending.start(executor, listener);
        }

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

        /** The flash mode in force, as the JavaScript API names it. */
        String flashMode = "off";
        boolean flashUnit;
        boolean flashChangePending;
        /** {@code ImageCapture.getFlashMode()} of the bound still use case, -1 without one. */
        int captureFlashMode = -1;
        /** {@code TorchState} as the camera reports it, -1 when it does not. */
        int torchState = -1;
        float zoomRatio = Float.NaN;
        float zoomMin = Float.NaN;
        float zoomMax = Float.NaN;
        /**
         * Whether {@link #zoomMin} and {@link #zoomMax} are what the lens said. False when the
         * camera gave no zoom state: the two are then the fixed 1..1 the session works with in
         * that case, which says nothing about the lens.
         */
        boolean zoomRangeMeasured;
        /** The ratio the session would bring a new generation of the same lens to, NaN for none. */
        float zoomRemembered = Float.NaN;
        long zoomRequests;
        long focusRequests;
        long focusUnsupported;
        /** The last tap that asked for focus, in the pixels of the preview view. */
        float focusX = Float.NaN;
        float focusY = Float.NaN;
        String focusOutcome;
        boolean controlsRestoring;
        /** What is known about the torch of the camera that is bound: CONFIRMED, RESTORING or UNCONFIRMED. */
        String torchLight;
        /** The parked capture waits for the torch and the zoom of the generation it was asked on. */
        boolean captureWaitsForControls;
        /** How often the still use case was asked for a picture: a call that is rejected before that adds nothing. */
        long shutterCalls;
        boolean opacityEnabled;
        /** What {@code setOpacity} asked for; in force only with {@code opacityEnabled}. */
        float opacity = 1f;
        /** The alpha the preview view has, NaN without a view. */
        float viewAlpha = Float.NaN;
        boolean gesturesEnabled;
        boolean touchObserverInFront;
        boolean containerClickable;
        /** The preview failed and has not come back: the listener was told, and the empty container takes no touch. */
        boolean hostReleased;
        /** Where the container is among the children of its parent, -1 when it is not there. */
        int containerIndex = -1;
        boolean captureWaitsForFlash;
        /** The recording this generation was bound for, 0 for an idle generation. */
        long recordingGeneration;
        /** The recording the session's camera is given to until the controller says that it ended, 0 for none. */
        long recordingClaim;
        Size videoResolution;
        Rect videoCrop;
        int videoRotationDegrees = -1;
        int videoTargetRotation = -1;
        /** The quality the recorder's stream was selected for, as CameraX names it; null without one. */
        String videoQuality;
        /** The rectangle or the display is not what the recording generation was bound with. */
        boolean geometryStale;
        /** The torch was asked for by a recording with {@code withFlash}, on the generation that is current. */
        boolean recordingLight;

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
        /** The video use case of a recording generation; null for an idle one. */
        VideoCapture<Recorder> video;
        /** The recording this generation was begun for; 0 for an idle generation. */
        long recordingId;
        /** The rotation the preview use case was last given: the bind's, or a later one while a recording keeps the generation. */
        int previewRotation;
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
        /** The torch of the generation before this one is being lit again; nobody may take a picture yet. */
        boolean torchRestorePending;
        /** What {@link FlashControl} calls that restoration; 0 when none is under way on this generation. */
        long torchRestoreToken;
        /** The same for its zoom ratio. What becomes of either is not kept here: see {@link ParkedCapture#zoomLost}. */
        boolean zoomRestorePending;
        /** Ends the wait for the two above. Armed with this generation's first frame, gone with the generation. */
        Runnable controlsRestoreDeadline;
        /** Counts the zoom requests of this generation; the camera only answers the last one in earnest. */
        long zoomSequence;
        /** The ratio last asked for, NaN when the camera was never asked. */
        float zoomRequested = Float.NaN;
        long focusSequence;
        LiveData<CameraState> cameraStateSource;
        Observer<CameraState> cameraStateObserver;

        Bound(GenerationEvidence.Generation id, boolean front) {
            this.id = id;
            this.front = front;
        }

        UseCase[] useCases() {
            List<UseCase> all = new ArrayList<>(4);
            if (preview != null) {
                all.add(preview);
            }
            if (capture != null) {
                all.add(capture);
            }
            if (analysis != null) {
                all.add(analysis);
            }
            if (video != null) {
                all.add(video);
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
        /** The flash mode and the zoom ratio in force when the shutter was asked for; reported with the picture. */
        final String flashMode;
        final float zoomRatio;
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
            long waitedForStillStreamMs,
            String flashMode,
            float zoomRatio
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
            this.flashMode = flashMode;
            this.zoomRatio = zoomRatio;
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
        /** The call waits for a flash mode change to be answered, not for a generation. */
        boolean waitsForFlash;
        /**
         * The call waits on the generation it was asked on, which shows frames already, for the
         * torch and the zoom that generation is still being brought back to - not for a larger
         * still stream.
         */
        boolean waitsForControls;
        /**
         * Why this call is not going to be a picture, or null: the zoom the session had when the
         * call was made could not be brought back while the call waited. It is the rejection the
         * call gets, and it is the call's own. Whatever the call waits for when the camera gives
         * up - a flash mode change, the answers of a camera that was bound again, a larger still
         * stream - it is written here, and a call that goes from one wait to the next is this one
         * object throughout, so that the order in which the camera answers decides nothing.
         * Nothing of the kind is kept with the generation: a call that is made afterwards was made
         * with what is in force then, and finds nothing.
         */
        String zoomLost;
        /** The same for the torch the call was asked for in the light of. */
        String torchLost;

        ParkedCapture(StillCaptureOptions options, long parkedAt, long deadlineAtMs) {
            this.options = options;
            this.parkedAt = parkedAt;
            this.deadlineAtMs = deadlineAtMs;
        }

        /** @return the rejection this call gets for what it lost while it waited - the zoom before the torch - or null */
        String lostControl() {
            return zoomLost != null ? zoomLost : torchLost;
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
    /** The view the preview goes under with {@code toBack}: the WebView. Null when there is none. */
    private final View anchor;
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
    private final FlashControl flash = new FlashControl();
    private Runnable flashDeadlineWakeUp;
    /** The generation the torch request in flight was made to, and whether it asked for light. */
    private Bound flashGeneration;
    private boolean flashLightsTorch;
    private final ZoomPolicy.Memory zoomMemory = new ZoomPolicy.Memory();
    /** Whether the container takes the touches on a preview that is shown: on top of the page, with enableZoom. */
    private boolean containerTakesTouches;
    /** True from a failure that left this session attached with nothing to show until it shows frames again. */
    private boolean hostReleased;
    private long zoomRequestCount;
    private long focusRequestCount;
    /** Counted on the thread that asks the still use case for a picture. */
    private final java.util.concurrent.atomic.AtomicLong shutterCallCount = new java.util.concurrent.atomic.AtomicLong();
    private long focusUnsupportedCount;
    private float lastFocusX = Float.NaN;
    private float lastFocusY = Float.NaN;
    private String lastFocusOutcome;
    /** What {@code setOpacity} last asked for. Only ever applied with {@code enableOpacity}. */
    private float opacity = 1f;
    private PreviewTouchObserver touchObserver;
    private GestureClassifier gestures;
    private Bound pinchGeneration;
    private float pinchStartRatio = 1f;
    private int pinchRequests;
    private final int[] windowLocation = new int[2];
    private final PreviewTouchObserver.Listener touchListener = this::onWindowTouch;
    private final GestureClassifier.Sink gestureSink = new GestureClassifier.Sink() {
        @Override
        public void onPinchStart() {
            beginPinch();
        }

        @Override
        public void onPinch(float spanAtStart, float span) {
            pinchTo(spanAtStart, span);
        }

        @Override
        public void onPinchEnd() {
            endPinch();
        }

        @Override
        public void onTap(float x, float y) {
            focusAt(x, y);
        }
    };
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

    private RecordingListener recordingListener;
    /**
     * The recording this session's camera is given to: from the request for its use cases until
     * the controller says that it ended. 0 when none. Main thread only.
     */
    private long recordingClaim;
    /** The step the idle ladder started at before the recording, so that the idle generation after it starts there too. */
    private BindLadder.Configuration idleStepBeforeRecording = BindLadder.Configuration.I0;
    /** The generation whose torch a recording with {@code withFlash} asked for; null when none did. */
    private Bound recordingLight;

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
        this(activity, parent, null, config, listener, hooks);
    }

    /**
     * @param anchor the child of {@code parent} the preview is put under when the session is
     *        started with {@code toBack}; null for a preview that is always put on top
     */
    CameraXPreviewSession(Activity activity, ViewGroup parent, View anchor, Config config, Listener listener, Hooks hooks) {
        this.activity = activity;
        this.parent = parent;
        this.anchor = anchor;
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
                " toBack=" +
                config.toBack +
                " enableOpacity=" +
                config.enableOpacity +
                " enableZoom=" +
                config.enableZoom +
                " disableAudio=" +
                config.disableAudio +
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
        // Under the WebView the preview goes in right below it and nothing else moves: when the
        // container is taken out again the host's views are in the order they were in. (Bringing
        // the WebView to the front instead, as the Camera1 backend did, moved it over every other
        // view of the host for good.)
        int under = config.toBack && anchor != null && anchor.getParent() == parent ? parent.indexOfChild(anchor) : -1;
        if (under >= 0) {
            parent.addView(container, under, layoutParams(layout));
        } else {
            parent.addView(container, layoutParams(layout));
        }
        if (config.enableZoom) {
            // On top of the WebView a touch on the preview is the preview's, as it was with
            // Camera1: it does not also go to whatever the page has underneath. The container takes
            // no focus and no key, so BACK and the keyboard stay where they are.
            containerTakesTouches = !config.toBack || under < 0;
            container.setClickable(containerTakesTouches);
            gestures = new GestureClassifier(
                gestureSink,
                ViewConfiguration.get(activity).getScaledTouchSlop(),
                ViewConfiguration.getLongPressTimeout()
            );
            touchObserver = PreviewTouchObserver.attach(activity.getWindow(), touchListener);
            if (touchObserver == null) {
                Log.w(TAG, "enableZoom: the window has no callback to see touches through; pinch and tap are not available");
            }
        }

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
        // After a stop the bridge has answered the flash call itself; after a destruction nobody has.
        abortFlash(destroyed ? ERROR_DESTROYED_BEFORE_FLASH : null);
        releaseTorchForTeardown(current);
        if (touchObserver != null) {
            touchObserver.detach();
            touchObserver = null;
        }
        cancelGestures();
        gestures = null;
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
        abortFlash(ERROR_PAUSED_BEFORE_FLASH);
        releaseTorchForTeardown(current);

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
        abortFlash(ERROR_SWITCHED_BEFORE_FLASH);
        // The other lens has its own flash unit, or none, and its own zoom range: nothing of this
        // one's is carried over, and nothing is answered for it from here on.
        flash.onLensReleased();
        zoomMemory.forget();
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
        abortFlash(ERROR_RESTARTED_BEFORE_FLASH);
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
                // that waits moves to it and keeps its deadline. The reduced set of a recording is
                // a recording generation again, for the same recording.
                long recording = generation[0].recordingId;
                Bound fallback = openGeneration(
                    from.isRecording() ? GenerationEvidence.Reason.RECORDING : GenerationEvidence.Reason.FALLBACK
                );
                fallback.recordingId = recording;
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
            if (g.recordingId != 0L) {
                // A recording that cannot be bound does not start. The preview does not fail for it.
                onRecordingSetNotBound(g, result.failure);
                return;
            }
            failStartup(ERROR_START_PREFIX + result.failure);
            return;
        }
        g.configuration = result.bound;
        g.bound = true;
        evidence.onBound(g.id.generation);
        event("bound g" + g.id.generation + " " + g.configuration);
        applyControls(g);
        Log.i(TAG, "bound " + snapshot() + " density=" + density + " " + describeSelectors(g));
        if (g.video != null) {
            Log.i(TAG, "recording set " + describeRecordingSet(g));
        }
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

        // A recording keeps the still stream of the default budget next to its video, whatever
        // the session's requirement has grown to: a larger still is not available while recording.
        // Its reduced set has no still use case at all.
        final boolean recording = configuration.isRecording();
        final ImageCapture capture =
            configuration == BindLadder.Configuration.R1
                ? null
                : new ImageCapture.Builder()
                      .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                      .setJpegQuality(SOURCE_JPEG_QUALITY)
                      .setFlashMode(ImageCapture.FLASH_MODE_OFF)
                      .setResolutionSelector(stillSelectorFor(g, wide, width, height, !recording))
                      .setTargetRotation(rotation)
                      .build();

        VideoCapture<Recorder> video = null;
        if (recording) {
            // Bound for one recording and unbound when it ends. The rotation is the display's at
            // this bind and stays that for the whole recording.
            Recorder recorder = new Recorder.Builder().setQualitySelector(videoQualitySelector()).build();
            video = new VideoCapture.Builder<>(recorder).setTargetRotation(rotation).build();
        }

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

        UseCaseGroup.Builder group = new UseCaseGroup.Builder().addUseCase(preview).setViewPort(viewPort);
        if (capture != null) {
            group.addUseCase(capture);
        }
        if (analysis != null) {
            group.addUseCase(analysis);
        }
        if (video != null) {
            group.addUseCase(video);
        }
        CameraSelector selector = g.front ? CameraSelector.DEFAULT_FRONT_CAMERA : CameraSelector.DEFAULT_BACK_CAMERA;

        Camera camera;
        try {
            camera = provider.bindToLifecycle(lifecycleOwner, selector, group.build());
        } catch (Exception exception) {
            preview.setSurfaceProvider(null);
            unbindQuietly(preview, capture, analysis, video);
            throw exception;
        }

        g.preview = preview;
        g.previewRotation = rotation;
        g.capture = capture;
        g.analysis = analysis;
        g.video = video;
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
        // A pinch or a tap in progress, and whatever the camera still owes this generation.
        cancelGestures();
        // A restoration belongs to the binding it was asked of. Its timer goes with it, and its
        // answer, should the camera still give one, finds neither a token nor a generation.
        cancelControlsRestoreDeadline(g);
        g.torchRestorePending = false;
        g.torchRestoreToken = 0L;
        g.zoomRestorePending = false;
        flash.onBindingRetired();
        g.zoomSequence++;
        g.focusSequence++;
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
        g.video = null;
        g.camera = null;
        if (recordingLight == g) {
            // The light a recording asked for goes out with the camera of the generation that lit
            // it. No later generation lights it again: it never was the session's flash mode.
            recordingLight = null;
        }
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
        releaseHost();
    }

    /**
     * The session has failed and stays attached with nothing to show. What it holds of the host
     * is given back now, not at a stop that may never come: its container, which is empty, stops
     * taking the touches of the page under it, and the listener is told so that it can undo what
     * the start did to the host. Once per failure; a session that fails again before it has shown
     * a frame has nothing more to give back.
     *
     * <p>Whoever owns recordings is told every time: a stop call may be waiting for just the
     * preview that has failed now, after an earlier one had failed as well.
     */
    private void releaseHost() {
        if (closed) {
            return;
        }
        if (!hostReleased) {
            hostReleased = true;
            if (container != null) {
                container.setClickable(false);
            }
            event("host released: the preview failed");
            listener.onPreviewFailed(this);
        }
        if (recordingListener != null) {
            recordingListener.onPreviewFailed(this, "the camera preview failed");
        }
    }

    /** The failed session shows frames again: it takes back what a preview needs. */
    private void reclaimHost() {
        if (closed || !hostReleased) {
            return;
        }
        hostReleased = false;
        if (container != null) {
            container.setClickable(containerTakesTouches);
        }
        event("host taken back: the preview shows frames again");
        listener.onPreviewRecovered(this);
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
        // The opacity is the session's, not a view's: a view that replaces another one starts
        // with it.
        view.setAlpha(config.enableOpacity ? opacity : 1f);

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
        // A touch that went down on this view does not end on the one that replaces it: a finger
        // that lifts there has not tapped it, and a pinch does not carry over.
        cancelGestures();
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
        // A session that had failed is a preview again, before anybody is told that it is ready.
        reclaimHost();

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
        // From its first frame on the camera can answer for the torch and the zoom it was asked
        // to bring back at the bind: the wait for those answers is bounded from here.
        armControlsRestoreDeadline(current);
        // A capture that waited for this generation's larger still stream is admitted now, like
        // any other capture. Only the readiness of the generation it is parked on gets here: an
        // event of anything older was dropped above.
        continueParkedCapture();
        // The device may have been turned while this generation was being bound.
        requestGeometryCheck();
        // Last, when everything above has seen the first frame: whoever owns recordings is told
        // that its generation shows frames, or that the idle preview is back.
        Bound ready = current;
        RecordingListener recordings = recordingListener;
        if (recordings != null && !closed && ready != null && evidence.isCurrent(token) && isPreviewReady()) {
            if (ready.recordingId != 0L) {
                if (recordingClaim == ready.recordingId) {
                    recordings.onRecordingSetReady(this, ready.recordingId);
                }
            } else if (hostResumed) {
                recordings.onIdlePreviewReady(this);
            }
        }
    }

    /** The deadline of a waiting call has passed: the generation gives its camera back and the call is rejected. */
    private void timeOut(PreviewOperationRouter.Operation operation) {
        cancelRecoveryWakeUp();
        failInFlight();
        Bound g = current;
        if (g != null) {
            releaseAfterFailure(g);
        } else {
            releaseHost();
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
        } else {
            releaseHost();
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
        if (g.recordingId != 0L) {
            if (recordingClaim == g.recordingId) {
                // The geometry of a recording is the one it was bound with, until it ends: nothing
                // is rebound for a turn or a resize. The preview is kept upright; what is recorded
                // keeps its framing and its orientation.
                followDisplayWhileRecording(g);
            } else {
                // The recording is over and its generation is still bound: a capture was in
                // flight when it ended, and the idle use cases waited for it.
                restoreIdleUseCases();
            }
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
        final Bound recording = current;
        if (
            recording != null &&
            recording.recordingId != 0L &&
            !captureCoordinator.isCaptureInProgress() &&
            captureCoordinator.checkCanCapture(hasCamera(), isPreviewReady(), hostResumed) == null
        ) {
            // A call that would be admitted, on the generation of a recording. Every other one is
            // refused below with the reason it has always been refused with. This one is told now,
            // and not after a wait for the flash or the camera; shoot() asks again.
            String refusal = refusalWhileRecording(recording);
            if (refusal != null) {
                reportCaptureError(refusal);
                return;
            }
        }
        if (
            flash.isChangePending() &&
            // A torch call that waits for a restoration has asked the camera for nothing. The
            // picture waits for the restoration itself, below, and is not taken if that fails.
            !flash.isAwaitingRestore() &&
            !captureCoordinator.isCaptureInProgress() &&
            captureCoordinator.checkCanCapture(hasCamera(), isPreviewReady(), hostResumed) == null
        ) {
            // The torch is on its way on or off. A picture taken now would be taken in whatever
            // light there happens to be; the call waits for the camera's answer instead - the few
            // frames that takes - and is then taken with the mode that is in force, whichever way
            // the change went. With Camera1 the two calls ran one after the other as well.
            parkForFlashChange(options);
            return;
        }
        admitCapture(options, null);
    }

    /**
     * @param earlier the wait this call has already been through, or null; a second wait does not
     *        give it a second deadline
     */
    private void admitCapture(StillCaptureOptions options, ParkedCapture earlier) {
        final Bound g = current;
        // Only a call that would be admitted now can ask for a larger still stream; every other
        // one is refused below with the reason it has always been refused with.
        boolean admissible = captureCoordinator.checkCanCapture(hasCamera(), isPreviewReady(), hostResumed) == null;
        if (admissible && needsLargerStillStream(g, options)) {
            parkForLargerStillStream(g, options, earlier);
            return;
        }
        if (admissible && g != null && (g.torchRestorePending || g.zoomRestorePending)) {
            // This generation shows frames, but its camera has not answered yet for the torch or
            // the zoom of the one before it - after a resume, a turn, a replaced rectangle. A
            // picture taken now would be taken without the light, or at another zoom, than the
            // session says it has. It waits for the answers, which are bounded, like a picture
            // that waits for a larger still stream does.
            parkForControls(g, options, earlier);
            return;
        }
        shoot(options, -1L);
    }

    /**
     * Holds the call on the generation it was asked on until the camera has answered for the torch
     * and the zoom. No capture token exists yet, and no generation is begun.
     */
    private void parkForControls(Bound g, StillCaptureOptions options, ParkedCapture earlier) {
        // A torch or a zoom that could not be brought back before this call was made is not what
        // the call was asked with: the mode and the ratio in force now are. Only what fails
        // while the call waits rejects it, and that is written on the call, not on the generation.
        // A call that has waited before - for a flash mode change - is the same call still: it
        // keeps the bound it was given when it was accepted.
        final ParkedCapture parked =
            earlier != null
                ? earlier
                : new ParkedCapture(options, SystemClock.elapsedRealtime(), clock.nowMs() + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS);
        parked.generation = g.id.generation;
        parked.waitsForControls = true;
        parkedCapture = parked;
        captureStarts++;
        scheduleParkedCaptureDeadline(parked);
        event(
            "capture parked on g" +
                g.id.generation +
                " until the" +
                (g.zoomRestorePending ? " zoom" : "") +
                (g.torchRestorePending ? " torch" : "") +
                " is restored"
        );
    }

    private void parkForFlashChange(StillCaptureOptions options) {
        final ParkedCapture parked = new ParkedCapture(
            options,
            SystemClock.elapsedRealtime(),
            clock.nowMs() + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS
        );
        parked.waitsForFlash = true;
        parkedCapture = parked;
        captureStarts++;
        scheduleParkedCaptureDeadline(parked);
        event("capture waits for the flash mode change");
    }

    /** The flash mode change a capture waited for was answered, one way or the other. */
    private void continueCaptureAfterFlash() {
        ParkedCapture parked = parkedCapture;
        if (parked == null || !parked.waitsForFlash) {
            return;
        }
        if (parked.isPastDeadline(clock.nowMs())) {
            expireParkedCapture(parked);
            return;
        }
        if (rejectForLostControl(parked)) {
            // The flash call has its own answer already. The picture was asked for at a zoom the
            // camera then failed to bring back, while the call waited here: that the answer for
            // the flash came after it changes nothing.
            return;
        }
        parkedCapture = null;
        cancelParkedCaptureDeadline();
        parked.waitsForFlash = false;
        event("capture continues after the flash mode change, " + (SystemClock.elapsedRealtime() - parked.parkedAt) + " ms");
        admitCapture(parked.options, parked);
    }

    /**
     * Resumes the capture that waits for the current generation, once that generation shows
     * frames and the camera has answered for the torch and the zoom it was brought back to. The
     * picture is the one that was framed when the shutter was pressed, or it is not taken.
     */
    private void continueParkedCapture() {
        ParkedCapture parked = parkedCapture;
        Bound g = current;
        if (closed || parked == null || parked.waitsForFlash || g == null || parked.generation != g.id.generation || !isPreviewReady()) {
            return;
        }
        if (parked.isPastDeadline(clock.nowMs())) {
            // The wake-up for the deadline is queued behind whatever runs now; the time is up all
            // the same.
            expireParkedCapture(parked);
            return;
        }
        if (g.torchRestorePending || g.zoomRestorePending) {
            event(
                "capture on g" +
                    g.id.generation +
                    " waits for the" +
                    (g.zoomRestorePending ? " zoom" : "") +
                    (g.torchRestorePending ? " torch" : "") +
                    " to be restored"
            );
            return;
        }
        if (rejectForLostControl(parked)) {
            return;
        }
        parkedCapture = null;
        cancelParkedCaptureDeadline();
        long waited = SystemClock.elapsedRealtime() - parked.parkedAt;
        event("capture resumed on g" + g.id.generation + " after " + waited + " ms");
        shoot(parked.options, parked.waitsForControls ? -1L : waited);
    }

    /**
     * The camera of {@code g} could not bring back the zoom, or the torch, of the session: the
     * request failed, ran out of time, or - the torch - cannot even be made on a camera that says
     * it has no flash unit. A capture that waits at this moment was asked for with it, whatever it
     * waits for, and is told so when its wait ends; that is written on the call here. When nobody
     * waits there is nothing to write: the next call is made with what is in force then.
     */
    private void onRestorationLost(Bound g, boolean zoom) {
        ParkedCapture parked = parkedCapture;
        if (parked == null) {
            return;
        }
        // The call either waits for this generation because the generation was begun for its
        // larger still stream, or it was made on this generation after the camera was bound again
        // (and waits there for these answers, or - belonging to no generation - for a flash call).
        boolean forItsStillStream = !parked.waitsForControls && parked.generation == g.id.generation;
        if (zoom) {
            if (parked.zoomLost == null) {
                parked.zoomLost = forItsStillStream ? ERROR_ZOOM_NOT_RESTORED : ERROR_ZOOM_NOT_RESTORED_AFTER_REBIND;
            }
        } else if (parked.torchLost == null) {
            parked.torchLost = forItsStillStream ? ERROR_TORCH_NOT_RESTORED : ERROR_TORCH_NOT_RESTORED_AFTER_REBIND;
        }
        event("the capture that waits lost its " + (zoom ? "zoom" : "torch") + " on g" + g.id.generation);
    }

    /**
     * Ends the wait of a call that has lost the zoom or the torch it was asked for with. The
     * picture would not be the one that was asked for, and it is not taken at a ratio or with a
     * mode nobody chose instead: the call is told, once, before the shutter and before anything is
     * written, and the next one is taken with what is in force then.
     *
     * @return true when the call was rejected
     */
    private boolean rejectForLostControl(ParkedCapture parked) {
        String reason = parked.lostControl();
        if (reason == null) {
            return false;
        }
        Log.e(
            TAG,
            "the capture that waited is not taken: the " +
                (parked.zoomLost != null ? "zoom it was framed with" : "torch it was asked for with") +
                " could not be restored"
        );
        abortCapture(reason);
        return true;
    }

    /**
     * Decides whether {@code options} asks for more than the bound still stream can give and a
     * rebind would give more. A request the bound stream cannot serve is added to the session's
     * requirement here either way, so every later bind chooses its still stream for it as well. A
     * request the bound stream serves is not: after a change of the rectangle it is served from
     * what is bound then, or raises the requirement like any first request.
     */
    private boolean needsLargerStillStream(Bound g, StillCaptureOptions options) {
        if (g != null && g.recordingId != 0L) {
            // Nothing is rebound under a recording. The picture is the visible part of the still
            // stream that is bound, as it is; the session's requirement is neither used nor raised.
            return false;
        }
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
    private void parkForLargerStillStream(Bound g, StillCaptureOptions options, ParkedCapture earlier) {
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
        final ParkedCapture parked =
            earlier != null
                ? earlier
                : new ParkedCapture(options, SystemClock.elapsedRealtime(), clock.nowMs() + GenerationEvidence.PREVIEW_READY_TIMEOUT_MS);
        parkedCapture = parked;
        captureStarts++;
        scheduleParkedCaptureDeadline(parked);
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
    private void scheduleParkedCaptureDeadline(final ParkedCapture parked) {
        cancelParkedCaptureDeadline();
        parkedCaptureDeadline = () -> {
            parkedCaptureDeadline = null;
            if (parkedCapture == parked) {
                expireParkedCapture(parked);
            }
        };
        // The same clock the deadline was computed with.
        main.postAtTime(parkedCaptureDeadline, parked.deadlineAtMs);
    }

    private void expireParkedCapture(ParkedCapture parked) {
        Log.e(
            TAG,
            (parked.waitsForFlash
                    ? "the flash mode change"
                    : parked.waitsForControls
                        ? "the torch and the zoom of the camera that was bound again"
                        : "the larger still stream") +
                " was not ready within " +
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
     * @return why no picture can be taken on {@code g} while it records - it has no still use case,
     *         or what it was bound with is not what is shown any more - or null when one can, or
     *         when {@code g} is not the generation of a recording
     */
    private String refusalWhileRecording(Bound g) {
        if (g == null || g.recordingId == 0L) {
            return null;
        }
        if (g.capture == null) {
            return ERROR_CAPTURE_WHILE_RECORDING_UNAVAILABLE;
        }
        return isGeometryStale(g) ? ERROR_CAPTURE_GEOMETRY_CHANGED : null;
    }

    /**
     * Admits and starts a capture on the current generation.
     *
     * @param waitedForStillStreamMs how long the call was parked before, or -1
     */
    private void shoot(final StillCaptureOptions options, long waitedForStillStreamMs) {
        final Bound g = current;
        // The recording's generation is never bound again for a turn or another rectangle, so a
        // call that waited - for the flash, for the torch or the zoom - may find it as it was and
        // the view port changed. From this check to the shutter nothing else runs on this thread. A
        // picture that was asked of the camera before a change is not affected by it.
        String refusal =
            captureCoordinator.checkCanCapture(hasCamera(), isPreviewReady(), hostResumed) == null ? refusalWhileRecording(g) : null;
        if (refusal != null) {
            event("capture refused before the shutter on g" + g.id.generation + ": " + refusal);
            reportCaptureError(refusal);
            // The call may have waited, and what was put off until its end - the idle use cases,
            // when the recording ended meanwhile - has to be done now.
            afterCapture();
            return;
        }
        final long token = captureCoordinator.beginCapture(hasCamera(), isPreviewReady(), hostResumed, this::reportCaptureError);
        if (token == CaptureCoordinator.NO_CAPTURE) {
            // Refused after a wait, for instance. As above: what waited for its end is done now.
            afterCapture();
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
            waitedForStillStreamMs,
            flash.applied().value,
            g != null ? zoomRatioOf(g) : 1f
        );
        activeCapture = capture;

        captureCoordinator.performCapture(
            token,
            () -> {
                if (g == null || g.capture == null || g != current) {
                    throw new IllegalStateException("camera was released before the capture started");
                }
                shutterCallCount.incrementAndGet();
                hooks.takePicture(
                    g.capture,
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
            // The capture could not even be started and has been rejected above. Nothing of it
            // will be delivered later, so what waited for its end is done now.
            forget(capture);
            afterCapture();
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
                // file, so that nothing it is asked to do later can remove it. A stored picture
                // has waited for this turn in a directory that others may clean up: it is looked
                // at once more, now, and a path is not handed out for what is not there as it was
                // finished. What has the name then is left where it is.
                if (finalJob.handOver()) {
                    listener.onPictureTaken(finalOutcome.value);
                } else {
                    reportCaptureError(StillPipeline.ERROR_FILE_CHANGED);
                }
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
        abortFlash(ERROR_FAILED_BEFORE_FLASH);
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
            Log.w(
                TAG,
                "rejecting the capture that waited for " +
                    (parked.waitsForFlash ? "the flash mode change" : "the still stream of g" + parked.generation) +
                    ": " +
                    reason
            );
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
                " flash=" +
                capture.flashMode +
                " zoom=" +
                capture.zoomRatio +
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
        // The use cases of a recording have no stream for samples. When they are still bound after
        // it, for a picture in flight, the idle preview is on its way back and not ready; they are
        // not the reduced idle set, which is sampled from its view.
        final boolean idle = g == null || g.recordingId == 0L;
        final SampleRequestTracker.Request request = sampleGate.admit(
            hasCamera(),
            idle && isPreviewReady(),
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
     *
     * @param forRequirement false for the still stream of a recording, which is the default one
     *        whatever the session's requirement is
     */
    private ResolutionSelector stillSelectorFor(Bound g, boolean wide, int rectangleWidth, int rectangleHeight, boolean forRequirement) {
        g.required = forRequirement ? stillRequirement.boxes() : new int[0][];
        g.requiredLong = forRequirement ? stillRequirement.getLongEdge() : 0;
        g.requiredShort = forRequirement ? stillRequirement.getShortEdge() : 0;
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

    // ------------------------------------------------------------------ recording

    /** Who is told about recordings. Set before the session is started; null when nobody records. */
    void setRecordingListener(RecordingListener listener) {
        this.recordingListener = listener;
    }

    private static final Quality[] VIDEO_QUALITIES = { Quality.UHD, Quality.FHD, Quality.HD, Quality.SD };
    private static final String[] VIDEO_QUALITY_NAMES = { "UHD", "FHD", "HD", "SD" };

    /**
     * The recording qualities in the order they are tried: the highest the camera has first, as
     * the profile {@code CamcorderProfile.QUALITY_HIGH} was the first choice of the Camera1
     * backend, and whatever is nearest when the camera has none of the four. No resolution is
     * named: CameraX takes the first of these that the camera can run next to the other use cases.
     */
    static QualitySelector videoQualitySelector() {
        return QualitySelector.fromOrderedList(Arrays.asList(VIDEO_QUALITIES), FallbackStrategy.lowerQualityOrHigherThan(Quality.SD));
    }

    @Override
    public String notReadyToRecord() {
        checkMainThread();
        Bound g = current;
        boolean ready = !closed && hostResumed && g != null && g.bound && !g.failed && g.recordingId == 0L && isPreviewReady();
        return ready ? null : ERROR_PREVIEW_NOT_READY;
    }

    /**
     * A recording replaces the generation that is bound, and with it whatever that generation is
     * doing. Whoever was first keeps the camera: the recording is turned away, and the picture, the
     * sample or the flash mode change goes on as if it had not been asked for.
     */
    @Override
    public String busy() {
        checkMainThread();
        if (isCaptureBusy()) {
            return ERROR_RECORD_WHILE_CAPTURE;
        }
        if (sampleGate.isInFlight()) {
            return ERROR_RECORD_WHILE_SAMPLE;
        }
        if (flash.isChangePending()) {
            return ERROR_RECORD_WHILE_FLASH;
        }
        return null;
    }

    @Override
    public boolean isAudioDisabled() {
        return config.disableAudio;
    }

    /**
     * Begins the generation of the recording {@code id}: the idle use cases are unbound and the
     * recording ones bound in the same step. Its first frame is reported through
     * {@link RecordingListener#onRecordingSetReady}; a bind that fails on both steps of its ladder
     * through {@link RecordingListener#onRecordingSetFailed}, after the idle use cases have been
     * bound again.
     */
    @Override
    public void bindRecordingSet(long id) {
        checkMainThread();
        Bound previous = current;
        if (previous == null || notReadyToRecord() != null) {
            throw new IllegalStateException(ERROR_PREVIEW_NOT_READY);
        }
        recordingClaim = id;
        idleStepBeforeRecording = previous.firstStep.isRecording() ? BindLadder.Configuration.I0 : previous.firstStep;
        event("recording #" + id + ": binding the recording use cases");
        Bound next = openGeneration(GenerationEvidence.Reason.RECORDING);
        next.recordingId = id;
        next.firstStep = BindLadder.Configuration.R0;
        pump();
    }

    /** Neither step of the recording ladder could be bound: the idle use cases first, then the news. */
    private void onRecordingSetNotBound(Bound g, String failure) {
        long id = g.recordingId;
        Log.w(TAG, "the recording use cases of recording #" + id + " could not be bound: " + failure);
        event("recording #" + id + ": no recording use cases could be bound");
        if (recordingClaim == id) {
            recordingClaim = 0L;
        }
        Bound idle = openGeneration(GenerationEvidence.Reason.RECORDING_END);
        idle.firstStep = idleStepBeforeRecording;
        pump();
        if (recordingListener != null) {
            recordingListener.onRecordingSetFailed(this, id, ERROR_RECORDING_SET_PREFIX + failure);
        }
    }

    /**
     * Prepares the recorder of the recording generation, gives it its audio and starts it. The
     * three steps are one for the caller, which guards this call: whatever one of them throws -
     * the microphone permission taken away since it was checked, a recorder that is already
     * recording or has no audio - leaves nothing recording and is the caller's to report.
     */
    @SuppressLint("MissingPermission") // Checked by the controller before it gets here; a revocation in between throws, which is handled.
    @Override
    public RecordingController.Handle startRecorder(long id, java.io.File output, long durationLimitMs, boolean audio) {
        checkMainThread();
        final Bound g = current;
        final RecordingListener recordings = recordingListener;
        if (
            closed || recordings == null || g == null || g.video == null || g.recordingId != id || !g.bound || g.failed || !isPreviewReady()
        ) {
            throw new IllegalStateException(ERROR_RECORDING_NOT_BOUND);
        }
        FileOutputOptions.Builder options = new FileOutputOptions.Builder(output);
        if (durationLimitMs > 0L) {
            options.setDurationLimitMillis(durationLimitMs);
        }
        PendingRecording pending = g.video.getOutput().prepareRecording(activity.getApplicationContext(), options.build());
        if (audio) {
            pending = hooks.enableAudio(pending);
        }
        final Recording recording = hooks.startRecording(pending, mainExecutor, new RecorderEventRelay(id, output.getName(), recordings));
        if (recording == null) {
            throw new IllegalStateException("the recorder returned no recording");
        }
        event(
            "recorder started for recording #" +
                id +
                " on g" +
                g.id.generation +
                " audio=" +
                audio +
                " limitMs=" +
                durationLimitMs +
                " file=" +
                output.getName()
        );
        return new RecordingController.Handle() {
            @Override
            public void stop() {
                recording.stop();
            }

            @Override
            public void close() {
                recording.close();
            }
        };
    }

    /**
     * Passes the events of one recording on, by its id. It holds nothing of the session: the
     * recorder keeps its listener until the file is finished, and that can be after the session,
     * and the activity it belongs to, are gone.
     */
    static final class RecorderEventRelay implements Consumer<VideoRecordEvent> {

        private final long id;
        private final String fileName;
        private final RecordingListener recordings;

        RecorderEventRelay(long id, String fileName, RecordingListener recordings) {
            this.id = id;
            this.fileName = fileName;
            this.recordings = recordings;
        }

        @Override
        public void accept(VideoRecordEvent event) {
            if (event instanceof VideoRecordEvent.Start) {
                Log.i(TAG, "recorder: Start of recording #" + id);
                recordings.onRecorderStarted(id);
            } else if (event instanceof VideoRecordEvent.Finalize) {
                VideoRecordEvent.Finalize end = (VideoRecordEvent.Finalize) event;
                RecordingStats stats = end.getRecordingStats();
                AudioStats audio = stats.getAudioStats();
                Throwable cause = end.getCause();
                Log.i(
                    TAG,
                    "recorder: Finalize of recording #" +
                        id +
                        " error=" +
                        RecordingResult.nameOf(end.getError()) +
                        (cause != null ? " cause=" + CaptureCoordinator.describe(cause) : "") +
                        (audio.getErrorCause() != null ? " audioCause=" + CaptureCoordinator.describe(audio.getErrorCause()) : "") +
                        " durationMs=" +
                        TimeUnit.NANOSECONDS.toMillis(stats.getRecordedDurationNanos()) +
                        " bytes=" +
                        stats.getNumBytesRecorded() +
                        " audioState=" +
                        audio.getAudioState() +
                        " file=" +
                        fileName
                );
                recordings.onRecorderFinalized(id, end.getError(), audio.getAudioState());
            }
        }
    }

    /**
     * The recorder of {@code id} said {@code Start}. With {@code withFlash} the torch is lit as
     * the recording's light - not as the session's flash mode, which stays what it is:
     *
     * <ul>
     *   <li>only on a lens that has a flash unit, and only on the recording's own generation;
     *   <li>not when the torch is the flash mode already: it is lit, or being lit again, and it is
     *       not the recording's to put out;
     *   <li>not while a flash mode change is in flight: the request that is waited for is the
     *       caller's, and a second one would make the camera fail the first.
     * </ul>
     *
     * Nobody waits for the camera's answer and a recording does not fail for its light. A late
     * answer lights nothing: it is only written down.
     *
     * <p>The two are kept apart while the recording runs as well. A {@code setFlashMode()} from one
     * still mode to another, or to the one that is set already, is about the pictures: it asks the
     * camera for nothing, and the recording's light stays as it is - on its way or lit - also for
     * {@code off}. {@code torch} makes the lamp the session's: it stays lit after the recording.
     * Leaving {@code torch} puts the lamp out, and the recording goes on without it. Apart from
     * that, what ends the recording's light is the end of the recording.
     */
    @Override
    public void onRecordingStarted(final long id, boolean withFlash) {
        checkMainThread();
        final Bound g = current;
        if (!withFlash || closed || recordingClaim != id) {
            return;
        }
        if (g == null || g.recordingId != id || g.camera == null || g.failed) {
            event("recording #" + id + ": no light, its generation is gone");
            return;
        }
        if (!flash.hasFlashUnit()) {
            event("recording #" + id + ": no light, this lens has no flash unit");
            return;
        }
        if (flash.applied() == FlashControl.Mode.TORCH) {
            event("recording #" + id + ": the torch is the flash mode already");
            return;
        }
        if (flash.isChangePending()) {
            event("recording #" + id + ": no light, a flash mode change is in flight");
            return;
        }
        final ListenableFuture<Void> answer;
        try {
            answer = hooks.enableTorch(g.camera.getCameraControl(), true);
        } catch (RuntimeException exception) {
            Log.w(TAG, "the light of recording #" + id + " could not be asked for: " + CaptureCoordinator.describe(exception));
            return;
        }
        recordingLight = g;
        event("recording #" + id + ": light requested on g" + g.id.generation);
        if (answer != null) {
            answer.addListener(
                () -> {
                    String failure = failureOf(answer);
                    Log.i(TAG, "the light of recording #" + id + (failure == null ? " is lit" : " was not lit: " + failure));
                },
                mainExecutor
            );
        }
    }

    /**
     * The recording {@code id} is over, whichever way it ended. Its light is put out, and the idle
     * use cases are bound again when its generation is still the current one of a session that is
     * live and resumed - with the rectangle and the rotation that are current now, which is where
     * a turn made during the recording takes effect. Otherwise nothing is bound here: a resume
     * binds the idle use cases, and a stopped session has none. A preview that is leaving is not
     * seen to leave by the session yet: the recording is told first, so that its recorder stops
     * before the camera goes. {@code previewStays} says so.
     *
     * @return true when the idle preview of this session is on its way - bound here, or waiting
     *         here for a picture in flight, or bound by a resume that came before the recorder had
     *         finished - and does not show frames yet. Whoever owns the recording is then told by
     *         {@link RecordingListener#onIdlePreviewReady} or
     *         {@link RecordingListener#onPreviewFailed}, unless a pause or a stop comes first
     */
    @Override
    public boolean onRecordingEnded(long id, boolean previewStays) {
        checkMainThread();
        if (recordingClaim != id) {
            return false;
        }
        recordingClaim = 0L;
        Bound g = current;
        Bound lit = recordingLight;
        recordingLight = null;
        if (lit != null && lit == g && g.camera != null && flash.applied() != FlashControl.Mode.TORCH && !flash.isChangePending()) {
            // Lit by this recording, on the camera that is still bound, and nobody has made the
            // torch the flash mode since: it goes out. A torch that the caller asked for stays.
            try {
                hooks.enableTorch(g.camera.getCameraControl(), false);
                event("recording #" + id + ": light released on g" + g.id.generation);
            } catch (RuntimeException exception) {
                Log.w(TAG, "the light of recording #" + id + " could not be released: " + CaptureCoordinator.describe(exception));
            }
        }
        if (!previewStays || closed || g == null || g.failed || !hostResumed || evidence.isFailed()) {
            return false;
        }
        if (g.recordingId == id) {
            restoreIdleUseCases();
        }
        // Otherwise another generation is current already: the idle one that a resume bound while
        // the recorder was still finishing, for instance. Nothing is bound for it a second time.
        return isIdlePreviewComingBack();
    }

    /**
     * Asked after the idle use cases were restored, and not assumed: the bind can have failed on
     * both of its steps by now, and whoever owns recordings has been told so already.
     */
    private boolean isIdlePreviewComingBack() {
        Bound g = current;
        if (closed || !hostResumed || g == null || g.failed || evidence.isFailed()) {
            return false;
        }
        // The generation of a recording that is over is kept for a picture in flight only: the
        // idle one follows it.
        return g.recordingId != 0L || !isPreviewReady();
    }

    /** Replaces the generation of a recording that is over with an idle one, after a capture in flight. */
    private void restoreIdleUseCases() {
        if (isCaptureBusy()) {
            // As for a change of the view port: the capture keeps the generation it was accepted
            // on, and the geometry check that follows it gets here again.
            geometryChangedDuringCapture = true;
            event("idle use cases deferred: a capture is in flight");
            return;
        }
        event("recording ended: binding the idle use cases");
        Bound idle = openGeneration(GenerationEvidence.Reason.RECORDING_END);
        idle.firstStep = idleStepBeforeRecording;
        pump();
    }

    /** Keeps the preview of a recording generation upright; nothing else of the generation changes. */
    private void followDisplayWhileRecording(Bound g) {
        int rotation = displayRotation();
        if (g.preview != null && rotation != g.previewRotation) {
            g.preview.setTargetRotation(rotation);
            g.previewRotation = rotation;
            event(
                "recording #" +
                    g.recordingId +
                    ": the preview follows the display to rotation " +
                    rotation +
                    ", the recording keeps " +
                    g.rotation
            );
        }
    }

    /** @return true when the rectangle's shape or the display rotation is not what {@code g} was bound with */
    private boolean isGeometryStale(Bound g) {
        int width = container.getWidth();
        int height = container.getHeight();
        if (width < 1 || height < 1) {
            return true;
        }
        return (long) width * g.height != (long) height * g.width || displayRotation() != g.rotation;
    }

    private static String qualityNameOf(Bound g, Size resolution) {
        if (g.camera == null || resolution == null) {
            return null;
        }
        for (int i = 0; i < VIDEO_QUALITIES.length; i++) {
            if (resolution.equals(QualitySelector.getResolution(g.camera.getCameraInfo(), VIDEO_QUALITIES[i]))) {
                return VIDEO_QUALITY_NAMES[i];
            }
        }
        return "other";
    }

    private String describeRecordingSet(Bound g) {
        ResolutionInfo video = g.video != null ? g.video.getResolutionInfo() : null;
        ResolutionInfo still = g.capture != null ? g.capture.getResolutionInfo() : null;
        StringBuilder offered = new StringBuilder();
        if (g.camera != null) {
            for (int i = 0; i < VIDEO_QUALITIES.length; i++) {
                Size size = QualitySelector.getResolution(g.camera.getCameraInfo(), VIDEO_QUALITIES[i]);
                if (size != null) {
                    offered.append(offered.length() > 0 ? "," : "").append(VIDEO_QUALITY_NAMES[i]).append(':').append(size);
                }
            }
        }
        return (
            "g=" +
            g.id.generation +
            " recording=" +
            g.recordingId +
            " configuration=" +
            g.configuration +
            " video=" +
            (video != null ? video.getResolution() : null) +
            " videoCrop=" +
            flat(video != null ? video.getCropRect() : null) +
            " videoRotationDegrees=" +
            (video != null ? video.getRotationDegrees() : -1) +
            " quality=" +
            (video != null ? qualityNameOf(g, video.getResolution()) : null) +
            " qualitiesOffered=" +
            (offered.length() > 0 ? offered : "none") +
            " still=" +
            (still != null ? still.getResolution() : null) +
            " R=" +
            g.width +
            "x" +
            g.height +
            " rotation=" +
            g.rotation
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
        snapshot.flashMode = flash.applied().value;
        snapshot.flashUnit = flash.hasFlashUnit();
        snapshot.flashChangePending = flash.isChangePending();
        snapshot.zoomRemembered = zoomMemory.isSet() ? zoomMemory.ratio() : Float.NaN;
        snapshot.zoomRequests = zoomRequestCount;
        snapshot.focusRequests = focusRequestCount;
        snapshot.focusUnsupported = focusUnsupportedCount;
        snapshot.focusX = lastFocusX;
        snapshot.focusY = lastFocusY;
        snapshot.focusOutcome = lastFocusOutcome;
        snapshot.opacityEnabled = config.enableOpacity;
        snapshot.opacity = opacity;
        snapshot.gesturesEnabled = gestures != null;
        snapshot.touchObserverInFront = touchObserver != null && touchObserver.isInFront();
        snapshot.containerClickable = container != null && container.isClickable();
        snapshot.hostReleased = hostReleased;
        snapshot.containerIndex = container != null && container.getParent() == parent ? parent.indexOfChild(container) : -1;
        snapshot.captureWaitsForFlash = parkedCapture != null && parkedCapture.waitsForFlash;
        snapshot.captureWaitsForControls = parkedCapture != null && parkedCapture.waitsForControls;
        snapshot.shutterCalls = shutterCallCount.get();
        snapshot.torchLight = flash.light().name();
        snapshot.recordingClaim = recordingClaim;
        Bound g = current;
        if (g == null) {
            return snapshot;
        }
        snapshot.recordingGeneration = g.recordingId;
        snapshot.recordingLight = recordingLight == g;
        snapshot.geometryStale = g.recordingId != 0L && g.bound && !g.failed && isGeometryStale(g);
        if (g.video != null) {
            snapshot.videoTargetRotation = g.video.getTargetRotation();
            ResolutionInfo video = g.video.getResolutionInfo();
            if (video != null) {
                snapshot.videoResolution = video.getResolution();
                snapshot.videoCrop = video.getCropRect();
                snapshot.videoRotationDegrees = video.getRotationDegrees();
                snapshot.videoQuality = qualityNameOf(g, video.getResolution());
            }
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
            snapshot.viewAlpha = g.slot.view.getAlpha();
        }
        snapshot.controlsRestoring = g.torchRestorePending || g.zoomRestorePending;
        if (g.capture != null) {
            snapshot.captureFlashMode = g.capture.getFlashMode();
        }
        if (g.camera != null) {
            float[] range = zoomRangeOf(g);
            snapshot.zoomMin = range[0];
            snapshot.zoomMax = range[1];
            snapshot.zoomRangeMeasured = isZoomRangeMeasured(g, range);
            snapshot.zoomRatio = liveZoomRatioOf(g);
            Integer torch = g.camera.getCameraInfo().getTorchState().getValue();
            snapshot.torchState = torch != null ? torch : -1;
        }
        return snapshot;
    }

    // ------------------------------------------------------------------ flash and torch

    /**
     * @return the flash modes of the lens in use, as {@code getSupportedFlashModes()} reports
     *         them: all four for a lens with a flash unit, none for one without. Main thread only.
     */
    List<String> supportedFlashModes() {
        checkMainThread();
        Bound g = current;
        if (!closed && g != null && g.bound && !g.failed && g.camera != null) {
            return flash.supportedModes();
        }
        // Between two generations, or after a failure, nothing is bound that could be asked; the
        // lens itself still can. This is the lens a camera switch is on its way to, never the one
        // it left.
        boolean unit = false;
        if (!closed && provider != null) {
            try {
                CameraSelector selector = front ? CameraSelector.DEFAULT_FRONT_CAMERA : CameraSelector.DEFAULT_BACK_CAMERA;
                unit = hooks.hasFlashUnit(provider.getCameraInfo(selector).hasFlashUnit());
            } catch (RuntimeException exception) {
                Log.w(
                    TAG,
                    "the " + lensName(front) + " camera could not be asked for its flash unit: " + CaptureCoordinator.describe(exception)
                );
            }
        }
        return FlashControl.supportedModes(unit);
    }

    /**
     * {@code setFlashMode(value)}. Settles through the listener, exactly once: before this method
     * returns for a refusal and for a change from one still mode to another, and when the camera
     * has answered for a change to or from the torch. Main thread only.
     */
    void setFlashMode(String value) {
        checkMainThread();
        final Bound g = current;
        boolean cameraBound = !closed && hostResumed && g != null && g.bound && !g.failed && g.camera != null;
        boolean previewReady = cameraBound && isPreviewReady();
        FlashControl.Decision decision = flash.request(value, cameraBound, previewReady, isCaptureBusy());
        switch (decision.step) {
            case REJECT:
                Log.w(TAG, "setFlashMode(" + value + ") refused: " + decision.message);
                listener.onFlashModeError(decision.message);
                return;
            case DONE:
                applyStillFlashMode(g);
                logFlash(g, "set");
                listener.onFlashModeSet();
                return;
            case AWAIT_RESTORE:
                // The torch is the mode, and this generation's camera has been asked to light it
                // again but has not answered. The call is answered with that restoration - lit, or
                // not - and by nothing sooner: the restoration is bounded, and whatever ends the
                // generation before it ends the call as well.
                flashGeneration = g;
                flashLightsTorch = false;
                event("torch call waits for the torch to be restored on g" + g.id.generation);
                return;
            default:
                break;
        }
        if (decision.abandonsRestore) {
            // Another mode was asked for while the torch was being lit again: the restoration is
            // over, unanswered, and the request below puts out whatever it has lit.
            g.torchRestorePending = false;
            g.torchRestoreToken = 0L;
            if (!g.zoomRestorePending) {
                cancelControlsRestoreDeadline(g);
            }
            event("torch restore abandoned on g" + g.id.generation + " for mode " + decision.mode.value);
        }
        final long token = decision.token;
        final boolean on = decision.step == FlashControl.Step.TORCH_ON;
        flashGeneration = g;
        flashLightsTorch = on;
        event("torch " + (on ? "on" : "off") + " requested on g" + g.id.generation + " for mode " + decision.mode.value);
        scheduleFlashDeadline(token);
        final ListenableFuture<Void> answer;
        try {
            answer = hooks.enableTorch(g.camera.getCameraControl(), on);
        } catch (RuntimeException exception) {
            onTorchAnswer(token, CaptureCoordinator.describe(exception));
            return;
        }
        answer.addListener(() -> onTorchAnswer(token, failureOf(answer)), mainExecutor);
    }

    /**
     * The camera answered a torch request, or the wait for its answer ran out. Only the answer to
     * the request in flight settles anything: one that comes after a pause, a stop, a camera
     * switch, a rebind or the deadline finds its token gone and is dropped.
     */
    private void onTorchAnswer(long token, String failure) {
        FlashControl.Settlement settlement = flash.onTorchAnswer(token, failure);
        if (settlement.answer == FlashControl.Answer.IGNORED) {
            Log.d(TAG, "torch answer " + token + " dropped: its request is no longer the one in flight");
            return;
        }
        cancelFlashDeadline();
        Bound asked = flashGeneration;
        boolean lit = flashLightsTorch;
        flashGeneration = null;
        if (settlement.answer == FlashControl.Answer.REJECT) {
            Log.e(TAG, "flash mode unchanged (" + flash.applied().value + "): " + settlement.message);
            if (lit) {
                // Nothing may stay lit behind a call that was told it failed.
                releaseTorch(asked);
            }
            listener.onFlashModeError(settlement.message);
        } else {
            applyStillFlashMode(current);
            logFlash(current, "set");
            listener.onFlashModeSet();
        }
        continueCaptureAfterFlash();
    }

    /**
     * Ends the flash mode change in flight, if there is one, because the generation it was asked
     * of is going away.
     *
     * @param message what its call is told, or null when the caller has told it already
     */
    private void abortFlash(String message) {
        if (!flash.interrupt()) {
            return;
        }
        cancelFlashDeadline();
        Bound asked = flashGeneration;
        boolean lit = flashLightsTorch;
        flashGeneration = null;
        Log.w(TAG, "flash mode change interrupted" + (message != null ? ": " + message : ""));
        event("flash mode change interrupted");
        if (lit) {
            releaseTorch(asked);
        }
        if (message != null) {
            listener.onFlashModeError(message);
        }
        ParkedCapture parked = parkedCapture;
        if (parked != null && parked.waitsForFlash) {
            // Every caller ends the captures before it comes here; this is for one that would not.
            abortCapture(ERROR_FAILED_BEFORE_CAPTURE);
        }
    }

    private void scheduleFlashDeadline(final long token) {
        cancelFlashDeadline();
        final long timeoutMs = hooks.flashChangeTimeoutMs();
        flashDeadlineWakeUp = () -> {
            flashDeadlineWakeUp = null;
            onTorchAnswer(token, "the camera did not confirm the change within " + timeoutMs + "ms");
        };
        main.postAtTime(flashDeadlineWakeUp, clock.nowMs() + timeoutMs);
    }

    private void cancelFlashDeadline() {
        if (flashDeadlineWakeUp != null) {
            main.removeCallbacks(flashDeadlineWakeUp);
            flashDeadlineWakeUp = null;
        }
    }

    /**
     * A session that stops, or whose host goes to the background, does not leave the light to the
     * camera's own shutdown. The mode stays what it is: a resume lights the torch again.
     */
    private void releaseTorchForTeardown(Bound g) {
        // Lit, being lit again, or asked for by a request nobody knows the outcome of.
        if (g != null && g.camera != null && (flash.mayBeLit() || recordingLight == g)) {
            releaseTorch(g);
        }
    }

    /** Asks for the torch to be off without anybody waiting for the answer. */
    private void releaseTorch(Bound g) {
        if (g == null || g != current || g.camera == null || flash.isChangePending()) {
            // A request that is waited for must not be replaced by one that is not: the camera
            // answers the one it drops with a failure.
            return;
        }
        try {
            hooks.enableTorch(g.camera.getCameraControl(), false);
            event("torch released on g" + g.id.generation);
        } catch (RuntimeException exception) {
            Log.w(TAG, "the torch could not be released: " + CaptureCoordinator.describe(exception));
        }
    }

    /** The still use case of a generation is given the mode in force; the torch is not its business. */
    private void applyStillFlashMode(Bound g) {
        if (g == null || g.capture == null) {
            return;
        }
        g.capture.setFlashMode(stillFlashModeOf(flash.applied()));
    }

    static int stillFlashModeOf(FlashControl.Mode mode) {
        switch (mode) {
            case AUTO:
                return ImageCapture.FLASH_MODE_AUTO;
            case ON:
                return ImageCapture.FLASH_MODE_ON;
            default:
                // With the torch lit the still is taken in its light, not with a flash on top.
                return ImageCapture.FLASH_MODE_OFF;
        }
    }

    private void logFlash(Bound g, String occasion) {
        Log.i(
            TAG,
            "flash " +
                occasion +
                (g != null ? " g" + g.id.generation : "") +
                " mode=" +
                flash.applied().value +
                " flashUnit=" +
                flash.hasFlashUnit() +
                " lens=" +
                lensName(front)
        );
    }

    /** @return null when the future succeeded, otherwise why it did not. Never blocks: the future is done. */
    private static String failureOf(ListenableFuture<?> future) {
        try {
            future.get();
            return null;
        } catch (ExecutionException exception) {
            return CaptureCoordinator.describe(exception.getCause() != null ? exception.getCause() : exception);
        } catch (CancellationException exception) {
            return "the request was cancelled";
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return "the request was interrupted";
        } catch (RuntimeException exception) {
            return CaptureCoordinator.describe(exception);
        }
    }

    // ------------------------------------------------------------------ controls of a new generation

    /**
     * Brings a generation that was just bound to where the session is: the flash mode, the torch
     * and the zoom of the generation before it when the lens is the same, the defaults of the lens
     * when it is another one. A capture that waits for this generation is not resumed before the
     * camera has answered for the torch and the zoom.
     */
    private void applyControls(final Bound g) {
        boolean unit = false;
        try {
            unit = hooks.hasFlashUnit(g.camera.getCameraInfo().hasFlashUnit());
        } catch (RuntimeException exception) {
            Log.w(
                TAG,
                "the camera of g" + g.id.generation + " did not say whether it has a flash unit: " + CaptureCoordinator.describe(exception)
            );
        }
        FlashControl.Binding binding = flash.onBound(unit);
        applyStillFlashMode(g);
        if (binding.torchLost) {
            // The same lens, bound again, and the torch that was confirmed on the camera before
            // it cannot be lit: this camera says it has no flash unit, or would not say. Nothing
            // is asked and nothing is waited for, so no answer will ever say so - a capture that
            // waits for this generation is told here that the light it was asked for in is gone.
            Log.w(
                TAG,
                "the torch cannot be lit again on g" +
                    g.id.generation +
                    ": its camera has no flash unit to light it with, or could not be asked; the flash mode is off"
            );
            event("torch not restored on g" + g.id.generation);
            onRestorationLost(g, false);
        }
        if (binding.restoreToken != 0L) {
            final long token = binding.restoreToken;
            g.torchRestorePending = true;
            g.torchRestoreToken = token;
            event("torch restore requested on g" + g.id.generation);
            ListenableFuture<Void> answer = null;
            String refused = null;
            try {
                answer = hooks.enableTorch(g.camera.getCameraControl(), true);
            } catch (RuntimeException exception) {
                refused = CaptureCoordinator.describe(exception);
            }
            if (answer == null) {
                onTorchRestoreAnswer(g, token, refused != null ? refused : "no answer");
            } else {
                final ListenableFuture<Void> future = answer;
                future.addListener(() -> onTorchRestoreAnswer(g, token, failureOf(future)), mainExecutor);
            }
        }
        if (zoomMemory.isSet()) {
            float[] range = zoomRangeOf(g);
            float ratio = zoomMemory.restoreWithin(range[0], range[1]);
            if (ZoomPolicy.differs(liveZoomRatioOf(g), ratio)) {
                g.zoomRestorePending = true;
                requestZoom(g, ratio, "restore");
            } else {
                zoomMemory.set(ratio);
            }
        }
        logFlash(g, "bound");
    }

    /**
     * The camera answered the request to light the torch again, or the time it was given ran out.
     * Only the answer to the restoration that is under way on the current generation does
     * anything: one that comes after a pause, a stop, a rebind, a camera switch, another flash
     * mode or the deadline finds its token gone and is dropped.
     */
    private void onTorchRestoreAnswer(Bound g, long token, String failure) {
        if (closed || g != current || token == 0L || g.torchRestoreToken != token) {
            return;
        }
        FlashControl.Restoration restoration = flash.onRestoreAnswer(token, failure);
        if (!restoration.current) {
            return;
        }
        g.torchRestorePending = false;
        g.torchRestoreToken = 0L;
        if (!g.zoomRestorePending) {
            cancelControlsRestoreDeadline(g);
        }
        if (restoration.restored) {
            event("torch restored on g" + g.id.generation);
        } else {
            Log.w(TAG, "the torch could not be lit again on g" + g.id.generation + ": " + failure + "; the flash mode is off");
            event("torch not restored on g" + g.id.generation);
            onRestorationLost(g, false);
            applyStillFlashMode(g);
            // Nothing may stay lit behind a mode that says off.
            releaseTorch(g);
        }
        // A torch call that waited for this restoration is answered with it, before the capture.
        if (restoration.call != FlashControl.Answer.IGNORED) {
            flashGeneration = null;
            if (restoration.call == FlashControl.Answer.REJECT) {
                Log.e(TAG, "flash mode is " + flash.applied().value + ": " + restoration.message);
                listener.onFlashModeError(restoration.message);
            } else {
                logFlash(g, "set");
                listener.onFlashModeSet();
            }
        }
        continueParkedCapture();
    }

    /** Bounds the wait for the torch and the zoom of a generation that shows frames. Once per generation. */
    private void armControlsRestoreDeadline(final Bound g) {
        if (g == null || g.controlsRestoreDeadline != null || !(g.torchRestorePending || g.zoomRestorePending)) {
            return;
        }
        final long timeoutMs = hooks.controlsRestoreTimeoutMs();
        g.controlsRestoreDeadline = () -> {
            g.controlsRestoreDeadline = null;
            onControlsRestoreDeadline(g, timeoutMs);
        };
        main.postAtTime(g.controlsRestoreDeadline, clock.nowMs() + timeoutMs);
    }

    private void cancelControlsRestoreDeadline(Bound g) {
        if (g.controlsRestoreDeadline != null) {
            main.removeCallbacks(g.controlsRestoreDeadline);
            g.controlsRestoreDeadline = null;
        }
    }

    /**
     * The camera has not answered for the torch or the zoom within the time it was given. Each of
     * the two that is still open has failed; what the camera says about it later counts for
     * nothing.
     */
    private void onControlsRestoreDeadline(Bound g, long timeoutMs) {
        if (closed || g != current) {
            return;
        }
        String why = "the camera did not answer within " + timeoutMs + "ms";
        if (g.zoomRestorePending) {
            float ratio = g.zoomRequested;
            // The late answer carries this sequence and is dropped for it.
            g.zoomSequence++;
            settleZoom(g, ratio, why, true);
        }
        if (g.torchRestorePending) {
            onTorchRestoreAnswer(g, g.torchRestoreToken, why);
        }
        continueParkedCapture();
    }

    // ------------------------------------------------------------------ zoom

    /** @return what the camera of a generation says about its zoom, or null when it says nothing */
    private ZoomState zoomStateOf(Bound g) {
        return hooks.zoomState(g != null && g.camera != null ? g.camera.getCameraInfo().getZoomState().getValue() : null);
    }

    /** @return {min, max} of the lens of a generation; {1, 1} when it cannot say */
    private float[] zoomRangeOf(Bound g) {
        float min = 1f;
        float max = 1f;
        ZoomState state = zoomStateOf(g);
        if (state != null) {
            min = state.getMinZoomRatio();
            max = state.getMaxZoomRatio();
        }
        float[] range = hooks.zoomRange(min, max);
        return range != null && range.length == 2 ? range : new float[] { min, max };
    }

    /**
     * @return whether {@code range}, which is {@link #zoomRangeOf} of the generation, is what the
     *         lens said. A camera that gives no zoom state is worked with as a lens that does not
     *         zoom, and that stays so; but 1..1 is then an assumption and not a measurement, and
     *         whoever reads the session's log or its snapshot has to be able to tell the two apart
     */
    private boolean isZoomRangeMeasured(Bound g, float[] range) {
        return zoomStateOf(g) != null || !ZoomPolicy.isFixed(range[0], range[1]);
    }

    private float liveZoomRatioOf(Bound g) {
        ZoomState state = zoomStateOf(g);
        return state != null ? state.getZoomRatio() : 1f;
    }

    /** @return the ratio the generation was last asked for, or the camera's own when it was never asked */
    private float zoomRatioOf(Bound g) {
        return Float.isNaN(g.zoomRequested) ? liveZoomRatioOf(g) : g.zoomRequested;
    }

    /**
     * Asks the camera of a generation for a zoom ratio. The camera drops a request when the next
     * one arrives, so only the answer to the last one counts.
     */
    private void requestZoom(final Bound g, final float ratio, String source) {
        final long sequence = ++g.zoomSequence;
        zoomRequestCount++;
        g.zoomRequested = ratio;
        zoomMemory.set(ratio);
        Log.d(TAG, "zoom g" + g.id.generation + " " + source + " ratio=" + ratio);
        final ListenableFuture<Void> answer;
        try {
            answer = hooks.setZoomRatio(g.camera.getCameraControl(), ratio);
        } catch (RuntimeException exception) {
            onZoomAnswer(g, sequence, ratio, CaptureCoordinator.describe(exception));
            return;
        }
        answer.addListener(() -> onZoomAnswer(g, sequence, ratio, failureOf(answer)), mainExecutor);
    }

    private void onZoomAnswer(Bound g, long sequence, float ratio, String failure) {
        if (closed || g != current || sequence != g.zoomSequence) {
            return;
        }
        boolean restoring = g.zoomRestorePending;
        settleZoom(g, ratio, failure, restoring);
        if (restoring) {
            continueParkedCapture();
        }
    }

    /** What the answer to the last zoom request of a generation, or the end of the wait for it, leaves behind. */
    private void settleZoom(Bound g, float ratio, String failure, boolean restoring) {
        g.zoomRestorePending = false;
        if (restoring && !g.torchRestorePending) {
            cancelControlsRestoreDeadline(g);
        }
        if (failure != null) {
            Log.w(TAG, "zoom ratio " + ratio + " was not applied on g" + g.id.generation + ": " + failure);
            // What is remembered has to be what is in force.
            g.zoomRequested = Float.NaN;
            zoomMemory.set(liveZoomRatioOf(g));
            if (restoring) {
                event("zoom not restored on g" + g.id.generation);
                onRestorationLost(g, true);
            }
        } else if (restoring) {
            event("zoom restored on g" + g.id.generation);
            Log.i(TAG, "zoom restored on g" + g.id.generation + ": ratio=" + ratio);
        }
    }

    // ------------------------------------------------------------------ pinch and tap

    private void onWindowTouch(MotionEvent event) {
        GestureClassifier classifier = gestures;
        if (closed || classifier == null) {
            return;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                classifier.down(event.getEventTime(), event.getX(), event.getY(), isInsidePreview(event.getX(), event.getY()));
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                classifier.pointerDown(event.getPointerCount(), spanOf(event), firstTwoFingersInsidePreview(event));
                break;
            case MotionEvent.ACTION_MOVE:
                classifier.move(event.getPointerCount(), event.getX(), event.getY(), spanOf(event));
                break;
            case MotionEvent.ACTION_POINTER_UP:
                classifier.pointerUp(event.getPointerCount() - 1);
                break;
            case MotionEvent.ACTION_UP:
                classifier.up(event.getEventTime(), event.getX(), event.getY());
                break;
            case MotionEvent.ACTION_CANCEL:
                classifier.cancel();
                break;
            default:
                break;
        }
    }

    /** The distance between the first two fingers, in pixels. */
    private static float spanOf(MotionEvent event) {
        if (event.getPointerCount() < 2) {
            return 0f;
        }
        return (float) Math.hypot(event.getX(1) - event.getX(0), event.getY(1) - event.getY(0));
    }

    /**
     * A pinch is the preview's only when both of its fingers are on the preview: a second finger on
     * the page's footer, or beside a preview that does not fill the window, is a touch on the page.
     */
    private boolean firstTwoFingersInsidePreview(MotionEvent event) {
        return (
            event.getPointerCount() >= 2 && isInsidePreview(event.getX(0), event.getY(0)) && isInsidePreview(event.getX(1), event.getY(1))
        );
    }

    /** @param windowX a point in the coordinates of the window, as the window's callback sees a touch */
    private boolean isInsidePreview(float windowX, float windowY) {
        if (container == null || !container.isShown() || container.getWidth() < 1 || container.getHeight() < 1) {
            return false;
        }
        container.getLocationInWindow(windowLocation);
        float x = windowX - windowLocation[0];
        float y = windowY - windowLocation[1];
        return x >= 0f && y >= 0f && x < container.getWidth() && y < container.getHeight();
    }

    /**
     * @return the generation a gesture may act on, or null: gestures are for a preview that shows
     *         frames, and between the shutter and the picture nothing moves what was framed
     */
    private Bound gestureTarget() {
        Bound g = current;
        if (closed || !config.enableZoom || !hostResumed || g == null || !g.bound || g.failed || g.camera == null || g.slot == null) {
            return null;
        }
        return isPreviewReady() && !isCaptureBusy() ? g : null;
    }

    private void beginPinch() {
        Bound g = gestureTarget();
        pinchGeneration = g;
        pinchRequests = 0;
        if (g != null) {
            pinchStartRatio = zoomRatioOf(g);
        }
    }

    private void pinchTo(float spanAtStart, float span) {
        Bound g = gestureTarget();
        if (g == null || g != pinchGeneration) {
            // The pinch began on a generation that is gone, or a capture is on its way.
            return;
        }
        float[] range = zoomRangeOf(g);
        if (ZoomPolicy.isFixed(range[0], range[1])) {
            return;
        }
        float next = ZoomPolicy.pinch(pinchStartRatio, spanAtStart, span, range[0], range[1]);
        if (Float.isNaN(next)) {
            // A move that says nothing - the fingers too close together to take a ratio from -
            // leaves the zoom where the last move put it.
            return;
        }
        if (!ZoomPolicy.differs(zoomRatioOf(g), next)) {
            return;
        }
        pinchRequests++;
        requestZoom(g, next, "pinch");
    }

    private void endPinch() {
        Bound g = pinchGeneration;
        pinchGeneration = null;
        if (g == null || g != current) {
            return;
        }
        float[] range = zoomRangeOf(g);
        // Read by the example app's checks, which leave a zoom check out for a lens that reports a
        // fixed range. A camera that reported nothing has not reported a fixed range: the line
        // says "unknown", and does not say 1.0..1.0.
        boolean measured = isZoomRangeMeasured(g, range);
        String line =
            "pinch ended on g" +
            g.id.generation +
            ": zoom ratio=" +
            zoomRatioOf(g) +
            " range=" +
            (measured ? range[0] + ".." + range[1] : "unknown") +
            " requests=" +
            pinchRequests +
            (!measured
                ? " (the camera reported no zoom state)"
                : ZoomPolicy.isFixed(range[0], range[1])
                    ? " (this lens does not zoom)"
                    : "");
        Log.i(TAG, line);
        hooks.onEvent(line);
    }

    /** A single tap that began and ended inside the preview: focus and exposure for that point. */
    private void focusAt(float windowX, float windowY) {
        final Bound g = gestureTarget();
        if (g == null) {
            Log.d(TAG, "tap ignored: the preview shows no frames yet, or a capture is on its way");
            return;
        }
        PreviewView view = g.slot.view;
        view.getLocationInWindow(windowLocation);
        // The view's own coordinates, in pixels: what its metering point factory takes. The
        // factory knows the crop, the rotation and the mirror of the front camera; nothing is
        // converted here a second time.
        float x = windowX - windowLocation[0];
        float y = windowY - windowLocation[1];
        int width = view.getWidth();
        int height = view.getHeight();
        if (x < 0f || y < 0f || x >= width || y >= height) {
            return;
        }
        focusRequestCount++;
        lastFocusX = x;
        lastFocusY = y;
        String where = "g" + g.id.generation + " at view " + Math.round(x) + "," + Math.round(y) + " of " + width + "x" + height;
        MeteringPoint point = view.getMeteringPointFactory().createPoint(x, y);
        FocusMeteringAction action = new FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF | FocusMeteringAction.FLAG_AE
        ).build();
        boolean supported = false;
        try {
            supported = hooks.isFocusMeteringSupported(g.camera.getCameraInfo(), action);
        } catch (RuntimeException exception) {
            Log.w(TAG, "focus " + where + ": the camera could not be asked: " + CaptureCoordinator.describe(exception));
        }
        if (!supported) {
            focusUnsupportedCount++;
            lastFocusOutcome = "unsupported";
            Log.i(TAG, "focus " + where + " not requested: this camera has no focus or metering for that point");
            return;
        }
        final long sequence = ++g.focusSequence;
        lastFocusOutcome = "requested";
        Log.i(TAG, "focus " + where + " requested");
        final ListenableFuture<FocusMeteringResult> answer;
        try {
            answer = hooks.startFocusAndMetering(g.camera.getCameraControl(), action);
        } catch (RuntimeException exception) {
            onFocusAnswer(g, sequence, null, CaptureCoordinator.describe(exception));
            return;
        }
        answer.addListener(
            () -> {
                String failure = failureOf(answer);
                FocusMeteringResult result = null;
                if (failure == null) {
                    try {
                        result = answer.get();
                    } catch (Exception exception) {
                        failure = CaptureCoordinator.describe(exception);
                    }
                }
                onFocusAnswer(g, sequence, result, failure);
            },
            mainExecutor
        );
    }

    private void onFocusAnswer(Bound g, long sequence, FocusMeteringResult result, String failure) {
        if (closed || g != current || sequence != g.focusSequence) {
            // A newer tap replaced this one, or its generation is gone.
            return;
        }
        if (failure != null) {
            lastFocusOutcome = "failed";
            Log.i(TAG, "focus g" + g.id.generation + " not completed: " + failure);
            return;
        }
        boolean focused = result != null && result.isFocusSuccessful();
        lastFocusOutcome = focused ? "focused" : "not focused";
        Log.i(TAG, "focus g" + g.id.generation + " completed: focused=" + focused);
    }

    /** Whatever a gesture was doing belongs to the generation that is going away. */
    private void cancelGestures() {
        if (gestures != null) {
            gestures.cancel();
        }
        pinchGeneration = null;
    }

    // ------------------------------------------------------------------ opacity

    /**
     * {@code setOpacity}. The alpha is the preview view's own and nothing else's: not the
     * container's, not the WebView's, and not that of any picture taken from the camera.
     *
     * @param alpha 0 to 1
     * @return false when the session was started without {@code enableOpacity}; nothing changed then
     */
    boolean setOpacity(float alpha) {
        checkMainThread();
        if (!config.enableOpacity) {
            Log.d(TAG, "setOpacity(" + alpha + "): the session was started without enableOpacity; the preview is unchanged");
            return false;
        }
        opacity = alpha;
        Bound g = current;
        Slot slot = g != null ? g.slot : null;
        if (slot != null) {
            slot.view.setAlpha(alpha);
        }
        Log.i(
            TAG,
            "opacity alpha=" +
                alpha +
                (slot != null ? " applied to g" + slot.token.generation + "." + slot.token.slot : " kept for the next preview view")
        );
        return true;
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
