package com.ahm.capacitor.camera.preview;

import static android.Manifest.permission.CAMERA;
import static android.Manifest.permission.RECORD_AUDIO;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.ViewGroup;
import android.webkit.WebView;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.Lifecycle;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Logger;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import com.getcapacitor.util.PermissionHelper;
import com.getcapacitor.util.WebColor;

/**
 * Bridge between the JavaScript API and the camera session.
 *
 * <p>This class reads the arguments of each call, owns the pending Capacitor calls and applies the
 * host-level effects of {@code start()} and {@code stop()} (orientation lock, WebView transparency,
 * stacking order). Everything about the camera is in {@link CameraXPreviewSession}.
 *
 * <p><b>Migration stage 3C.</b> The Android backend is CameraX, for every method of the API:
 * {@code start}, {@code stop}, {@code isCameraStarted}, {@code flip}, {@code capture},
 * {@code captureSample}, {@code getSupportedFlashModes}, {@code setFlashMode}, {@code setOpacity},
 * {@code startRecordVideo} and {@code stopRecordVideo}, with the start options
 * {@code enableOpacity}, {@code enableZoom} (pinch to zoom, tap to focus) and {@code disableAudio}.
 *
 * <p><b>Recording.</b> The states of a recording, its two calls and what it leaves are owned by
 * the {@link RecordingController} of this plugin, not by a preview: a recording is finished, and
 * its file handed out by the next {@code stopRecordVideo()}, whatever has become of the preview
 * that it was started on. The microphone is asked for when a recording with audio starts and at no
 * other time, and only {@code RECORD_AUDIO}: it is not one of the plugin's permission aliases, so
 * neither {@code checkPermissions()} nor {@code requestPermissions()} knows about it, and an app
 * that never records with audio need not declare it.
 */
@CapacitorPlugin(name = "CameraPreview", permissions = { @Permission(strings = { CAMERA }, alias = CameraPreview.CAMERA_PERMISSION_ALIAS) })
public class CameraPreview extends Plugin implements CameraXPreviewSession.Listener {

    static final String CAMERA_PERMISSION_ALIAS = "camera";

    static final String ERROR_NOT_RUNNING = "Camera is not running";

    static final String ERROR_ALREADY_STOPPED = "camera already stopped";

    static final String ERROR_FLASH_MODE_MISSING = "flashMode required parameter is missing";

    // Pending Capacitor calls. Each slot is claimed atomically so a second request can never
    // overwrite a pending callback id, and is emptied by whoever settles the call, so every call
    // resolves or rejects exactly once (issue #424).
    private final PendingCallSlot captureCallbackId = new PendingCallSlot("capture");
    private final PendingCallSlot snapshotCallbackId = new PendingCallSlot("captureSample");
    private final PendingCallSlot cameraStartCallbackId = new PendingCallSlot("start");
    private final PendingCallSlot cameraFlipCallbackId = new PendingCallSlot("flip");
    private final PendingCallSlot flashModeCallbackId = new PendingCallSlot("setFlashMode");

    /**
     * What an admitted start changed about the host, to be put back when its session ends. Main
     * thread only.
     */
    private final HostStatePolicy hostState = new HostStatePolicy();

    /** The running preview, or null. Created and cleared on the main thread only. */
    private volatile CameraXPreviewSession session;

    /**
     * The activity this plugin works for: another object after every {@link #load()}, and null
     * from the beginning of that activity's destruction. A call reaches the main thread through
     * two queues, the bridge's and the activity's, and a permission answer through a third; none
     * of them is emptied by the destruction, the view that holds the WebView outlives it, and a
     * host may give this plugin object to the bridge of its next activity while something is still
     * in them. So a call takes this with it when it arrives ({@link #hostOfACall()}), and whatever
     * would save the call, ask for a permission, change the host, or make, use or end a session
     * asks first, on the main thread, where this is set, whether it is still the same
     * ({@link #rejectUnlessFor}): the session of now is the next page's, not the caller's.
     */
    private volatile Object liveHost;

    private static final Runnable NOTHING = () -> {};

    /** The recordings of this plugin instance. Main thread only; set by {@link #load()}. */
    private RecordingController recording;

    /** Passes what a session and its recorder report on to {@link #recording}. */
    private CameraXPreviewSession.RecordingListener recordingEvents;

    /** Asks for the microphone, or null when the host could not register it. */
    private ActivityResultLauncher<String> microphoneRequest;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    public void load() {
        super.load();
        // A host may give the same plugin object to the bridge of its next activity. It is open
        // again then, for the calls of that bridge: none of an earlier one has this object.
        liveHost = new Object();
        recording = new RecordingController(new RecordingHost(), new VideoFileStore(getContext().getCacheDir()));
        recordingEvents = new RecordingEvents(recording);
        try {
            // Registered here, while the activity is being created: a launcher cannot be registered
            // once the activity has started. The answer is the permission's own state, read when
            // the callback runs; the value that is passed in is not used. The launcher does not
            // say which launch an answer belongs to: the controller has no more than one open.
            microphoneRequest = bridge.registerForActivityResult(new ActivityResultContracts.RequestPermission(), (granted) -> {
                RecordingController controller = recording;
                if (controller != null) {
                    controller.onMicrophoneAnswer();
                }
            });
        } catch (RuntimeException e) {
            // A recording with audio that needs the dialog rejects; everything else works.
            Logger.error(getLogTag(), "the microphone permission request could not be registered", e);
        }
    }

    @PluginMethod
    public void start(final PluginCall call) {
        final Object callHost = hostOfACall();
        if (PermissionState.GRANTED.equals(getPermissionState(CAMERA_PERMISSION_ALIAS))) {
            startCamera(call, callHost);
            return;
        }
        // The activity can be destroyed before this thread gets here, and while it looks the
        // permission up. The request saves the call for an answer and needs a launcher that the
        // destruction takes away, so it is made on the main thread, where the activity is
        // destroyed: nothing comes between the look at the host and the request there.
        bridge
            .getActivity()
            .runOnUiThread(() -> {
                if (rejectUnlessFor(callHost, call, CameraXPreviewSession.ERROR_DESTROYED_BEFORE_OPERATION)) {
                    // Nobody is asked for a permission on behalf of an activity that is gone.
                    return;
                }
                requestPermissionForAlias(CAMERA_PERMISSION_ALIAS, call, "handleCameraPermissionResult");
            });
    }

    @PluginMethod
    public void flip(final PluginCall call) {
        final Object callHost = hostOfACall();
        // The switch and its admission check both run on the main thread, which owns the session.
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
                        // The preview of the page that sent this call ended with its activity.
                        if (rejectUnlessFor(callHost, call, ERROR_NOT_RUNNING)) {
                            return;
                        }
                        CameraXPreviewSession activeSession = session;
                        if (activeSession == null) {
                            call.reject(ERROR_NOT_RUNNING);
                            return;
                        }

                        if (!recording.isIdle()) {
                            // From the claim of a recording's start to its last event: the lens
                            // that records is the lens the recording was started on.
                            call.reject(RecordingController.ERROR_FLIP_WHILE_RECORDING);
                            return;
                        }

                        String rejection = activeSession.checkCanFlip();
                        if (rejection != null) {
                            call.reject(rejection);
                            return;
                        }
                        if (!cameraFlipCallbackId.claim(call.getCallbackId())) {
                            call.reject(PreviewOperationRouter.ERROR_FLIP_IN_PROGRESS);
                            return;
                        }

                        // Saved before the switch starts, because the switch can fail
                        // synchronously and must be able to reject this call.
                        // NOTE: flip() stays pending until the switched-in camera's preview
                        // shows its first frame, reported through onCameraFlipped() (issue #424).
                        bridge.saveCall(call);

                        try {
                            activeSession.flip();
                        } catch (Exception e) {
                            Logger.debug(getLogTag(), "Camera flip exception: " + e);
                            rejectPendingCall(cameraFlipCallbackId, "failed to flip camera");
                        }
                    }
                }
            );
    }

    /**
     * Sets the alpha of the preview. Every call on a running camera is answered: the Camera1
     * backend never answered this one at all.
     *
     * <p>The argument is read as it always was: a number, 1 when it is missing or not a number.
     * It is then kept inside 0 to 1, which is where a view's alpha is defined. Without
     * {@code enableOpacity} at {@code start()} the call resolves and changes nothing, as before.
     */
    @PluginMethod
    public void setOpacity(final PluginCall call) {
        final Object callHost = hostOfACall();
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
                        if (rejectUnlessFor(callHost, call, ERROR_NOT_RUNNING)) {
                            return;
                        }
                        CameraXPreviewSession activeSession = session;
                        if (activeSession == null || !activeSession.hasCamera()) {
                            call.reject(ERROR_NOT_RUNNING);
                            return;
                        }
                        activeSession.setOpacity(HostStatePolicy.alphaFor(call.getFloat("opacity")));
                        call.resolve();
                    }
                }
            );
    }

    @PluginMethod
    public void capture(final PluginCall call) {
        final Object callHost = hostOfACall();
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
                        if (rejectUnlessFor(callHost, call, ERROR_NOT_RUNNING)) {
                            return;
                        }
                        CameraXPreviewSession activeSession = session;
                        if (activeSession == null || !activeSession.hasCamera()) {
                            call.reject(ERROR_NOT_RUNNING);
                            return;
                        }

                        // Arguments are checked before any camera work. An omitted quality is 85;
                        // 0 to 100 are valid; anything else is refused, never clamped.
                        StillCaptureOptions options = StillCaptureOptions.of(
                            call.getInt("quality", StillCaptureOptions.DEFAULT_QUALITY),
                            call.getInt("width", 0),
                            call.getInt("height", 0)
                        );
                        String invalid = options.validate();
                        if (invalid != null) {
                            call.reject(invalid);
                            return;
                        }

                        // A camera is not readiness: until the preview has shown a frame there is
                        // nothing to capture (issue #424).
                        if (!activeSession.isPreviewReady()) {
                            call.reject("Camera preview is not ready");
                            return;
                        }
                        if (!captureCallbackId.claim(call.getCallbackId())) {
                            call.reject("A capture is already in progress");
                            return;
                        }
                        bridge.saveCall(call);

                        activeSession.takePicture(options);
                    }
                }
            );
    }

    @PluginMethod
    public void captureSample(final PluginCall call) {
        final Object callHost = hostOfACall();
        // Like capture(): the admission and the request both run on the main thread, which owns
        // the session.
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
                        if (rejectUnlessFor(callHost, call, ERROR_NOT_RUNNING)) {
                            return;
                        }
                        CameraXPreviewSession activeSession = session;
                        if (activeSession == null) {
                            call.reject(ERROR_NOT_RUNNING);
                            return;
                        }

                        if (!recording.isIdle()) {
                            // The sampling use case is not bound next to a recording. Said from
                            // the claim of its start on, as flip() says it - also while the
                            // microphone dialog has the app paused and the camera is released.
                            call.reject(RecordingController.ERROR_SAMPLE_WHILE_RECORDING);
                            return;
                        }

                        if (!activeSession.hasCamera()) {
                            call.reject(ERROR_NOT_RUNNING);
                            return;
                        }

                        // The same rule as for capture(): an omitted quality is 85; 0 to 100 are
                        // valid; anything else is refused before any camera work, never clamped.
                        StillCaptureOptions options = StillCaptureOptions.of(
                            call.getInt("quality", StillCaptureOptions.DEFAULT_QUALITY),
                            null,
                            null
                        );
                        String invalid = options.validate();
                        if (invalid != null) {
                            call.reject(invalid);
                            return;
                        }

                        if (!snapshotCallbackId.claim(call.getCallbackId())) {
                            call.reject(SampleCallGate.ERROR_IN_PROGRESS);
                            return;
                        }
                        bridge.saveCall(call);

                        // A preview that is not ready rejects the call through onSampleTakenError,
                        // with the message it has always had. The sample is base64 whatever
                        // storeToFile says, as it always was on Android.
                        activeSession.takeSample(options.quality);
                    }
                }
            );
    }

    @PluginMethod
    public void stop(final PluginCall call) {
        final Object callHost = hostOfACall();
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
                        // From a page whose activity is gone: its preview was closed with that
                        // activity. What runs or starts now, if anything, is the next page's: none
                        // of its calls is settled here, and its session is not looked at.
                        if (rejectUnlessFor(callHost, call, ERROR_ALREADY_STOPPED)) {
                            return;
                        }
                        // Settle anything still in flight so no JavaScript promise hangs forever.
                        rejectPendingCall(cameraStartCallbackId, "camera stopped before the preview was ready");
                        rejectPendingCall(cameraFlipCallbackId, "camera stopped before the camera flip completed");
                        rejectPendingCall(captureCallbackId, "camera stopped before the capture completed");
                        rejectPendingCall(snapshotCallbackId, "camera stopped before the capture sample completed");
                        rejectPendingCall(flashModeCallbackId, "camera stopped before the flash mode was set");

                        CameraXPreviewSession activeSession = session;
                        if (activeSession != null) {
                            session = null;
                            // A recording is asked to stop before its camera goes, in this same
                            // turn, and nobody waits for it: its file is finished after the preview
                            // is gone and handed out by the next stopRecordVideo(). A recording
                            // that had not started yet is cancelled and its call rejected.
                            recording.onPreviewStopping(activeSession);
                            // Unbinds the session's own use cases, puts the torch out and removes
                            // its container. The calls above are settled, so nothing it does can
                            // settle one again.
                            activeSession.close(false);
                            // Only a stop that ended a session has anything of the host's to put
                            // back; one that found nothing running leaves the host alone.
                            restoreHostAfterSession();

                            call.resolve();
                        } else {
                            call.reject(ERROR_ALREADY_STOPPED);
                        }
                    }
                }
            );
    }

    /**
     * Resolves with the flash modes of the lens in use: {@code off}, {@code auto}, {@code on} and
     * {@code torch} for a lens with a flash unit, an empty list for one without. The answer is for
     * the lens in use when the call is made, so it changes with {@code flip()}.
     */
    @PluginMethod
    public void getSupportedFlashModes(final PluginCall call) {
        final Object callHost = hostOfACall();
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
                        if (rejectUnlessFor(callHost, call, ERROR_NOT_RUNNING)) {
                            return;
                        }
                        CameraXPreviewSession activeSession = session;
                        if (activeSession == null || !activeSession.hasCamera()) {
                            call.reject(ERROR_NOT_RUNNING);
                            return;
                        }
                        JSArray modes = new JSArray();
                        for (String mode : activeSession.supportedFlashModes()) {
                            modes.put(mode);
                        }
                        JSObject result = new JSObject();
                        result.put("result", modes);
                        call.resolve(result);
                    }
                }
            );
    }

    /**
     * Sets the flash mode. The checks are made in the order they always were: a running camera,
     * the argument, a mode this lens knows. The call resolves when the mode is in force - for the
     * torch that is when the camera has confirmed it - and is rejected when it is not.
     */
    @PluginMethod
    public void setFlashMode(final PluginCall call) {
        final Object callHost = hostOfACall();
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
                        if (rejectUnlessFor(callHost, call, ERROR_NOT_RUNNING)) {
                            return;
                        }
                        CameraXPreviewSession activeSession = session;
                        if (activeSession == null || !activeSession.hasCamera()) {
                            call.reject(ERROR_NOT_RUNNING);
                            return;
                        }
                        String flashMode = call.getString("flashMode");
                        if (flashMode == null || flashMode.isEmpty()) {
                            call.reject(ERROR_FLASH_MODE_MISSING);
                            return;
                        }
                        if (FlashControl.Mode.parse(flashMode) == null) {
                            // A mode nobody knows is told so whatever else is going on.
                            call.reject(FlashControl.ERROR_NOT_RECOGNISED_PREFIX + flashMode);
                            return;
                        }
                        if (!flashModeCallbackId.claim(call.getCallbackId())) {
                            call.reject(FlashControl.ERROR_CHANGE_IN_PROGRESS);
                            return;
                        }
                        bridge.saveCall(call);
                        // Answers through onFlashModeSet or onFlashModeError, possibly before it returns.
                        activeSession.setFlashMode(flashMode);
                    }
                }
            );
    }

    /**
     * Starts a recording on the lens in use. It resolves, with nothing, when the recorder reports
     * that it has started, and rejects when it does not start.
     *
     * <p>{@code withFlash} lights the torch for the recording on a lens that has one.
     * {@code maxDuration} is in milliseconds; the recording ends by itself when it is reached, and
     * 0, or none, is no limit. {@code position}, {@code width} and {@code height} are accepted and
     * not used, as before: the recording is of the lens and of the rectangle of the preview. Audio
     * is recorded unless the preview was started with {@code disableAudio}.
     */
    @PluginMethod
    public void startRecordVideo(final PluginCall call) {
        final Object callHost = hostOfACall();
        final boolean withFlash = Boolean.TRUE.equals(call.getBoolean("withFlash", false));
        final Integer maxDuration = call.getInt("maxDuration", 0);
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
                        if (rejectUnlessFor(callHost, call, RecordingController.ERROR_STOPPED_BEFORE_STARTED)) {
                            return;
                        }
                        CameraXPreviewSession activeSession = session;
                        // Saved first: from here on the controller answers the call, by its id,
                        // whether it turns it away at once or keeps it until the recorder starts.
                        bridge.saveCall(call);
                        recording.start(
                            call.getCallbackId(),
                            withFlash,
                            maxDuration != null ? maxDuration : 0,
                            activeSession != null && activeSession.hasCamera() ? activeSession : null
                        );
                    }
                }
            );
    }

    /**
     * Stops the recording and resolves {@code { videoFilePath }} when its file is finished. A
     * recording that has ended already - by its {@code maxDuration}, a pause, a {@code stop()} of
     * the preview, or an error - is collected by this call too, once, with or without a preview.
     */
    @PluginMethod
    public void stopRecordVideo(final PluginCall call) {
        final Object callHost = hostOfACall();
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
                        // The controller has let go of the bridge: a call saved now would stay saved.
                        if (rejectUnlessFor(callHost, call, RecordingController.ERROR_DESTROYED)) {
                            return;
                        }
                        bridge.saveCall(call);
                        recording.stop(call.getCallbackId(), hasCamera());
                    }
                }
            );
    }

    @PluginMethod
    public void isCameraStarted(PluginCall call) {
        // Reports preview readiness (a first frame was shown), not merely that a session exists
        // (issue #424). False during start-up, a replacement, a pause, a failure and teardown.
        CameraXPreviewSession activeSession = session;
        boolean isCameraStarted = activeSession != null && activeSession.isPreviewReady();
        JSObject ret = new JSObject();
        ret.put("value", isCameraStarted);
        call.resolve(ret);
    }

    @PermissionCallback
    private void handleCameraPermissionResult(PluginCall call) {
        if (call == null) {
            // Capacitor passes on what it has saved for the answer, and that can be nothing.
            Logger.debug(getLogTag(), "a camera permission answer without a call; ignored");
            return;
        }
        if (PermissionState.GRANTED.equals(getPermissionState(CAMERA_PERMISSION_ALIAS))) {
            // On the main thread. The bridge that saved the call for this answer is the one that
            // passes it on, so the activity of now is the one that asked, or is gone.
            startCamera(call, liveHost);
        } else {
            Logger.debug(getLogTag(), "User denied camera permission: " + getPermissionState(CAMERA_PERMISSION_ALIAS).toString());
            call.reject("Permission failed: user denied access to camera.");
        }
    }

    private void startCamera(final PluginCall call, final Object callHost) {
        String position = call.getString("position");
        final boolean frontCamera = !(position == null || position.isEmpty() || "rear".equals(position));

        final Integer x = call.getInt("x", 0);
        final Integer y = call.getInt("y", 0);
        final Integer width = call.getInt("width", 0);
        final Integer height = call.getInt("height", 0);
        final Integer paddingBottom = call.getInt("paddingBottom", 0);
        final Boolean toBack = call.getBoolean("toBack", false);
        final Boolean storeToFile = call.getBoolean("storeToFile", false);
        final Boolean enableOpacity = call.getBoolean("enableOpacity", false);
        final Boolean enableZoom = call.getBoolean("enableZoom", false);
        // For the recordings of this preview: no microphone is asked for and no audio is recorded.
        final boolean disableAudio = Boolean.TRUE.equals(call.getBoolean("disableAudio", false));
        final Boolean disableExifHeaderStripping = call.getBoolean("disableExifHeaderStripping", true);
        final Boolean lockOrientation = call.getBoolean("lockAndroidOrientation", false);

        // The session is created on the UI thread together with its container view, so a second
        // start() can never replace the session of a start it is about to reject.
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
                        // Also the way of a permission that was granted after the activity was gone.
                        if (rejectUnlessFor(callHost, call, CameraXPreviewSession.ERROR_DESTROYED_BEFORE_OPERATION)) {
                            return;
                        }
                        if (session != null) {
                            call.reject("camera already started");
                            return;
                        }
                        if (cameraStartCallbackId.isPending()) {
                            call.reject("camera start already in progress");
                            return;
                        }

                        // The start is admitted. Only now is anything about the host remembered
                        // or changed: a start that was turned away above has touched nothing, so
                        // the orientation and the background it would have "saved" - those of the
                        // preview that is running - cannot become what a later stop puts back.
                        //
                        // Everything from here to the session's own start is one step that either
                        // leaves a session attached or leaves the host as it was: whatever throws
                        // on the way - the lock itself, which some activities may not ask for, the
                        // session's construction, its start - is caught below, and what had been
                        // changed by then is put back.
                        CameraXPreviewSession newSession = null;
                        boolean callSaved = false;
                        try {
                            final Activity activity = getBridge().getActivity();
                            final WebView webView = getBridge().getWebView();
                            if (
                                hostState.onStartAdmitted(
                                    activity.getRequestedOrientation(),
                                    lockOrientation,
                                    ActivityInfo.SCREEN_ORIENTATION_LOCKED
                                )
                            ) {
                                activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LOCKED);
                            }

                            // x, y, width, height and paddingBottom are density-independent pixels; an
                            // omitted or zero width or height follows the WebView's parent.
                            PreviewGeometry.Request rectangle = new PreviewGeometry.Request(x, y, width, height, paddingBottom);
                            CameraXPreviewSession.Config config = new CameraXPreviewSession.Config(
                                frontCamera,
                                rectangle,
                                storeToFile,
                                disableExifHeaderStripping,
                                toBack,
                                enableOpacity,
                                enableZoom,
                                disableAudio
                            );
                            ViewGroup parent = (ViewGroup) webView.getParent();
                            newSession = new CameraXPreviewSession(activity, parent, webView, config, CameraPreview.this, null);
                            newSession.setRecordingListener(recordingEvents);

                            // NOTE: we don't invoke call.resolve here because it must be invoked in onCameraStarted,
                            // which fires only once the preview has shown its first frame. Resolving earlier reported
                            // a preview that was not usable yet (issue #424). The call is saved before the session
                            // starts, because a start can fail synchronously and must be able to reject it.
                            bridge.saveCall(call);
                            cameraStartCallbackId.claim(call.getCallbackId());
                            callSaved = true;
                            session = newSession;

                            webView.setBackgroundColor(Color.TRANSPARENT);
                            hostState.onBackgroundCleared();
                            // Adds the container of the preview rectangle to the WebView's parent:
                            // on top of the WebView, or with toBack right under it. No other view
                            // of the host changes its place.
                            newSession.start(isHostResumed());
                        } catch (Exception e) {
                            Logger.error(getLogTag(), "camera preview start failed", e);
                            session = null;
                            if (newSession != null) {
                                try {
                                    newSession.close(false);
                                } catch (RuntimeException closeFailure) {
                                    Logger.error(getLogTag(), "the session of the failed start could not be closed", closeFailure);
                                }
                            }
                            restoreHostAfterSession();
                            String message = CameraXPreviewSession.ERROR_START_PREFIX + CaptureCoordinator.describe(e);
                            if (cameraStartCallbackId.isPending()) {
                                rejectPendingCall(cameraStartCallbackId, message);
                            } else if (!callSaved) {
                                // It failed before the call was saved.
                                call.reject(message);
                            }
                            // Otherwise the session has answered the call itself before it
                            // threw, and a call is answered once.
                        }
                    }
                }
            );
    }

    /**
     * What a call that arrives is for: the activity of now, or null when that is being destroyed
     * or the call was sent to the bridge of an activity before it. Asked on the thread the bridge
     * calls on, before anything else, and given to {@link #rejectUnlessFor} on the main thread.
     *
     * <p>A bridge tells the thread of its calls to end when its activity is destroyed, and that
     * thread still runs what was queued on it; the next bridge may have loaded this plugin object
     * by then. The host is read first and the thread asked second: a host that was set after this
     * thread was told to end is then never taken for the one the call was sent to.
     */
    private Object hostOfACall() {
        Object current = liveHost;
        return current != null && calledOnAThreadThatIsEnding() ? null : current;
    }

    /**
     * Whether the looper of this thread has been told to quit. {@link Handler#post} tells: it
     * queues nothing then and returns false, and what it queues on a thread that goes on does
     * nothing. The main thread and a thread without a looper are never taken for one that ends.
     */
    private static boolean calledOnAThreadThatIsEnding() {
        Looper looper = Looper.myLooper();
        return looper != null && looper != Looper.getMainLooper() && !new Handler(looper).post(NOTHING);
    }

    /**
     * Turns away a call whose activity is not the one this plugin works for any more: it has been
     * destroyed, whether or not another one has come after it. The call is answered once, which
     * also releases it if it was saved for a permission; whether the answer still reaches a page
     * is not this plugin's to say. Main thread.
     *
     * @param callHost what {@link #hostOfACall()} gave when the call arrived
     * @return true when the call has been rejected with {@code message}
     */
    private boolean rejectUnlessFor(Object callHost, PluginCall call, String message) {
        if (callHost != null && callHost == liveHost) {
            return false;
        }
        Logger.debug(getLogTag(), call.getMethodName() + " came after the activity was destroyed; rejected");
        call.reject(message);
        return true;
    }

    /**
     * Puts back what the admitted start changed about the host, once, when its session has ended:
     * the orientation the activity asked for before a lock, unless the host has asked for another
     * one since, and the background of the WebView - the colour Capacitor is configured with, or
     * white when there is none. After a session whose preview failed there is nothing left to put
     * back: the host was given both when the failure was reported ({@link #onPreviewFailed}), and
     * what it has made of them since is its own.
     */
    private void restoreHostAfterSession() {
        applyToHost(hostState.onSessionEnded(getBridge().getActivity().getRequestedOrientation()));
    }

    @SuppressLint("WrongConstant")
    private void applyToHost(HostStatePolicy.Change change) {
        if (change.orientation != HostStatePolicy.LEAVE_AS_IT_IS) {
            getBridge().getActivity().setRequestedOrientation(change.orientation);
        }
        switch (change.background) {
            case RESTORE:
                getBridge()
                    .getWebView()
                    .setBackgroundColor(
                        HostStatePolicy.backgroundAfterPreview(getBridge().getConfig().getBackgroundColor(), WebColor::parseColor)
                    );
                break;
            case TRANSPARENT:
                getBridge().getWebView().setBackgroundColor(Color.TRANSPARENT);
                break;
            default:
                break;
        }
    }

    /**
     * The preview of the attached session failed: a start that showed no frame in time, found no
     * camera or could not bind one, or a camera that failed critically - before or after the
     * preview was ready. The session stays attached, so a second start is still rejected and a
     * stop still resolves, but the host does not wait for that stop to get its orientation and
     * its background back. Reached on the UI thread, before the waiting call is rejected.
     */
    @Override
    public void onPreviewFailed(CameraXPreviewSession failed) {
        if (failed != session) {
            Logger.debug(getLogTag(), "a session that is no longer attached reported a failed preview; ignoring");
            return;
        }
        HostStatePolicy.Change change = hostState.onPreviewFailed(getBridge().getActivity().getRequestedOrientation());
        Logger.info(getLogTag(), "camera preview failed; host state: " + change);
        applyToHost(change);
    }

    /** The session that had failed shows frames again: it gets back what a preview needs. */
    @Override
    public void onPreviewRecovered(CameraXPreviewSession recovered) {
        if (recovered != session) {
            Logger.debug(getLogTag(), "a session that is no longer attached reported a recovered preview; ignoring");
            return;
        }
        HostStatePolicy.Change change = hostState.onPreviewRecovered(getBridge().getActivity().getRequestedOrientation());
        Logger.info(getLogTag(), "camera preview recovered; host state: " + change);
        applyToHost(change);
    }

    private boolean isHostResumed() {
        return getBridge().getActivity().getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED);
    }

    @Override
    protected void handleOnResume() {
        super.handleOnResume();
        recording.onHostResume();
        CameraXPreviewSession activeSession = session;
        if (activeSession != null) {
            activeSession.onHostResume();
        }
    }

    @Override
    protected void handleOnPause() {
        super.handleOnPause();
        CameraXPreviewSession activeSession = session;
        // A recording is asked to stop first; the camera is released right after, in this turn, and
        // does not wait for the file. The pause of the microphone dialog itself changes nothing for
        // the recording that waits for its answer.
        recording.onHostPause(activeSession);
        if (activeSession != null) {
            activeSession.onHostPause();
        }
    }

    @Override
    protected void handleOnConfigurationChanged(Configuration newConfig) {
        super.handleOnConfigurationChanged(newConfig);
        CameraXPreviewSession activeSession = session;
        if (activeSession != null) {
            activeSession.onConfigurationChanged(newConfig);
        }
    }

    @Override
    protected void handleOnDestroy() {
        // First: from here on nothing begins any more, whatever is still queued.
        liveHost = null;
        CameraXPreviewSession activeSession = session;
        session = null;
        // Settles the recording calls that wait and lets go of this plugin: the recorder may
        // report after the activity is gone, and what it reaches then holds nothing of it.
        recording.onDestroy();
        mainHandler.removeCallbacksAndMessages(null);
        if (activeSession != null) {
            // Rejects whatever is still waiting, with the messages a destroyed preview has always
            // used, and releases the camera.
            activeSession.close(true);
        }
        // The activity and its WebView are going away with whatever was asked of them; there is
        // nothing to put back, and nothing may be remembered for an activity that comes after.
        hostState.onHostDestroyed();
        super.handleOnDestroy();
    }

    @Override
    public void onPictureTaken(String originalPicture) {
        JSObject jsObject = new JSObject();
        jsObject.put("value", originalPicture);
        resolvePendingCall(captureCallbackId, jsObject, "onPictureTaken");
    }

    @Override
    public void onPictureTakenError(String message) {
        rejectPendingCall(captureCallbackId, message);
    }

    @Override
    public void onSampleTaken(String sample) {
        JSObject jsObject = new JSObject();
        jsObject.put("value", sample);
        resolvePendingCall(snapshotCallbackId, jsObject, "onSampleTaken");
    }

    @Override
    public void onSampleTakenError(String message) {
        rejectPendingCall(snapshotCallbackId, message);
    }

    @Override
    public void onFlashModeSet() {
        PluginCall pluginCall = consumePendingCall(flashModeCallbackId);
        if (pluginCall == null) {
            Logger.debug(getLogTag(), "flash mode set with no pending setFlashMode call");
            return;
        }
        pluginCall.resolve();
        bridge.releaseCall(pluginCall);
    }

    @Override
    public void onFlashModeError(String message) {
        rejectPendingCall(flashModeCallbackId, message);
    }

    @Override
    public void onCameraStarted() {
        // Reached only once the preview showed its first frame (issue #424).
        PluginCall pluginCall = consumePendingCall(cameraStartCallbackId);
        if (pluginCall == null) {
            Logger.debug(getLogTag(), "camera preview became ready with no pending start call");
            return;
        }
        pluginCall.resolve();
        bridge.releaseCall(pluginCall);
    }

    @Override
    public void onCameraFlipped() {
        // Reached only once the switched-in camera's preview showed its first frame.
        PluginCall pluginCall = consumePendingCall(cameraFlipCallbackId);
        if (pluginCall == null) {
            Logger.debug(getLogTag(), "camera flip completed with no pending flip call");
            return;
        }
        pluginCall.resolve();
        bridge.releaseCall(pluginCall);
    }

    @Override
    public void onCameraFlipError(String message) {
        PluginCall pluginCall = consumePendingCall(cameraFlipCallbackId);
        if (pluginCall == null) {
            Logger.debug(getLogTag(), "camera flip failed with no pending flip call: " + message);
            return;
        }
        pluginCall.reject(message);
        bridge.releaseCall(pluginCall);
    }

    @Override
    public void onCameraStartError(String message) {
        PluginCall pluginCall = consumePendingCall(cameraStartCallbackId);
        if (pluginCall == null) {
            Logger.warn(getLogTag(), "camera preview startup failed with no pending start call: " + message);
            return;
        }
        pluginCall.reject(message);
        bridge.releaseCall(pluginCall);
    }

    /**
     * What the recording controller needs of the plugin: the saved calls, the microphone
     * permission and a clock. The controller lets go of it when the plugin is destroyed.
     */
    private final class RecordingHost implements RecordingController.Host {

        @Override
        public void resolveStart(String callbackId) {
            PluginCall call = bridge.getSavedCall(callbackId);
            if (call == null) {
                Logger.debug(getLogTag(), "startRecordVideo resolved with no saved call; ignoring");
                return;
            }
            call.resolve();
            bridge.releaseCall(call);
        }

        @Override
        public void resolveStop(String callbackId, String videoFilePath) {
            PluginCall call = bridge.getSavedCall(callbackId);
            if (call == null) {
                Logger.debug(getLogTag(), "stopRecordVideo resolved with no saved call; ignoring");
                return;
            }
            JSObject result = new JSObject();
            result.put("videoFilePath", videoFilePath);
            call.resolve(result);
            bridge.releaseCall(call);
        }

        @Override
        public void reject(String callbackId, String message) {
            PluginCall call = bridge.getSavedCall(callbackId);
            if (call == null) {
                Logger.debug(getLogTag(), "no saved recording call to reject with: " + message);
                return;
            }
            call.reject(message);
            bridge.releaseCall(call);
        }

        @Override
        public boolean isMicrophoneDeclared() {
            return PermissionHelper.hasDefinedPermission(getContext(), RECORD_AUDIO);
        }

        @Override
        public boolean isMicrophoneGranted() {
            return ContextCompat.checkSelfPermission(getContext(), RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        }

        @Override
        public void requestMicrophone() {
            ActivityResultLauncher<String> request = microphoneRequest;
            if (request == null) {
                throw new IllegalStateException("the microphone permission cannot be requested from this activity");
            }
            request.launch(RECORD_AUDIO);
        }

        @Override
        public Object schedule(Runnable task, long delayMs) {
            mainHandler.postDelayed(task, delayMs);
            return task;
        }

        @Override
        public void cancel(Object scheduled) {
            mainHandler.removeCallbacks((Runnable) scheduled);
        }

        @Override
        public void log(String line) {
            Log.i(CameraXPreviewSession.TAG, line);
        }
    }

    /**
     * Passes the reports of a session, and of a recorder, on to the controller. A recorder keeps
     * its listener until its file is finished, which can be after the activity is gone: this holds
     * the controller only, and the controller lets go of the plugin when it is destroyed.
     */
    static final class RecordingEvents implements CameraXPreviewSession.RecordingListener {

        private final RecordingController controller;

        RecordingEvents(RecordingController controller) {
            this.controller = controller;
        }

        @Override
        public void onIdlePreviewReady(CameraXPreviewSession session) {
            controller.onPreviewReady(session);
        }

        @Override
        public void onRecordingSetReady(CameraXPreviewSession session, long id) {
            controller.onRecordingSetReady(session, id);
        }

        @Override
        public void onRecordingSetFailed(CameraXPreviewSession session, long id, String reason) {
            controller.onRecordingSetFailed(session, id, reason);
        }

        @Override
        public void onPreviewFailed(CameraXPreviewSession session, String reason) {
            controller.onPreviewFailed(session, reason);
        }

        @Override
        public void onRecorderStarted(long id) {
            controller.onStarted(id);
        }

        @Override
        public void onRecorderFinalized(long id, int error, int audioState) {
            controller.onFinalized(id, error, audioState);
        }
    }

    /**
     * Claims the callback id held by {@code slot} and clears it, so at most one caller can settle
     * the pending call.
     *
     * @return the saved call, or null when nothing was pending
     */
    private PluginCall consumePendingCall(PendingCallSlot slot) {
        String callbackId = slot.consume();
        if (callbackId == null) {
            return null;
        }
        return bridge.getSavedCall(callbackId);
    }

    private void resolvePendingCall(PendingCallSlot slot, JSObject data, String source) {
        PluginCall call = consumePendingCall(slot);
        if (call == null) {
            Logger.debug(getLogTag(), source + " with no pending call; ignoring");
            return;
        }
        call.resolve(data);
        bridge.releaseCall(call);
    }

    private void rejectPendingCall(PendingCallSlot slot, String message) {
        PluginCall call = consumePendingCall(slot);
        if (call == null) {
            Logger.debug(getLogTag(), "no pending call to reject with: " + message);
            return;
        }
        call.reject(message);
        bridge.releaseCall(call);
    }

    private boolean hasCamera() {
        CameraXPreviewSession activeSession = session;
        return activeSession != null && activeSession.hasCamera();
    }
}
