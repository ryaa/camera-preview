package com.ahm.capacitor.camera.preview;

import static android.Manifest.permission.CAMERA;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.view.ViewGroup;
import android.webkit.WebView;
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
import com.getcapacitor.util.WebColor;

/**
 * Bridge between the JavaScript API and the camera session.
 *
 * <p>This class reads the arguments of each call, owns the pending Capacitor calls and applies the
 * host-level effects of {@code start()} and {@code stop()} (orientation lock, WebView transparency,
 * stacking order). Everything about the camera is in {@link CameraXPreviewSession}.
 *
 * <p><b>Migration stage 3B - intermediate, not releasable.</b> The Android backend is CameraX.
 * {@code start}, {@code stop}, {@code isCameraStarted}, {@code flip}, {@code capture},
 * {@code captureSample}, {@code getSupportedFlashModes}, {@code setFlashMode} and
 * {@code setOpacity} are implemented, and so are the start options {@code enableOpacity} and
 * {@code enableZoom} (pinch to zoom, tap to focus). {@code startRecordVideo} and
 * {@code stopRecordVideo} keep their entry points and reject with a fixed message until stage 3C
 * adds them.
 */
@CapacitorPlugin(name = "CameraPreview", permissions = { @Permission(strings = { CAMERA }, alias = CameraPreview.CAMERA_PERMISSION_ALIAS) })
public class CameraPreview extends Plugin implements CameraXPreviewSession.Listener {

    static final String CAMERA_PERMISSION_ALIAS = "camera";

    static final String ERROR_NOT_RUNNING = "Camera is not running";

    static final String ERROR_FLASH_MODE_MISSING = "flashMode required parameter is missing";

    /** Suffix of the rejection of the two recording methods, which migration stage 3C adds. */
    static final String NEXT_STAGE_PLACEHOLDER = " is not available in this build (migration stage 3b)";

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

    @PluginMethod
    public void start(PluginCall call) {
        if (PermissionState.GRANTED.equals(getPermissionState(CAMERA_PERMISSION_ALIAS))) {
            startCamera(call);
        } else {
            requestPermissionForAlias(CAMERA_PERMISSION_ALIAS, call, "handleCameraPermissionResult");
        }
    }

    @PluginMethod
    public void flip(final PluginCall call) {
        // The switch and its admission check both run on the main thread, which owns the session.
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
                        CameraXPreviewSession activeSession = session;
                        if (activeSession == null) {
                            call.reject(ERROR_NOT_RUNNING);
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
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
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
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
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
        // Like capture(): the admission and the request both run on the main thread, which owns
        // the session.
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
                        CameraXPreviewSession activeSession = session;
                        if (activeSession == null || !activeSession.hasCamera()) {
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
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
                        // Settle anything still in flight so no JavaScript promise hangs forever.
                        rejectPendingCall(cameraStartCallbackId, "camera stopped before the preview was ready");
                        rejectPendingCall(cameraFlipCallbackId, "camera stopped before the camera flip completed");
                        rejectPendingCall(captureCallbackId, "camera stopped before the capture completed");
                        rejectPendingCall(snapshotCallbackId, "camera stopped before the capture sample completed");
                        rejectPendingCall(flashModeCallbackId, "camera stopped before the flash mode was set");

                        CameraXPreviewSession activeSession = session;
                        if (activeSession != null) {
                            session = null;
                            // Unbinds the session's own use cases, puts the torch out and removes
                            // its container. The calls above are settled, so nothing it does can
                            // settle one again.
                            activeSession.close(false);
                            // Only a stop that ended a session has anything of the host's to put
                            // back; one that found nothing running leaves the host alone.
                            restoreHostAfterSession();

                            call.resolve();
                        } else {
                            call.reject("camera already stopped");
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
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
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
        bridge
            .getActivity()
            .runOnUiThread(
                new Runnable() {
                    @Override
                    public void run() {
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

    @PluginMethod
    public void startRecordVideo(final PluginCall call) {
        rejectUntilNextStage(call, "startRecordVideo");
    }

    @PluginMethod
    public void stopRecordVideo(PluginCall call) {
        rejectUntilNextStage(call, "stopRecordVideo");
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
        if (PermissionState.GRANTED.equals(getPermissionState(CAMERA_PERMISSION_ALIAS))) {
            startCamera(call);
        } else {
            Logger.debug(getLogTag(), "User denied camera permission: " + getPermissionState(CAMERA_PERMISSION_ALIAS).toString());
            call.reject("Permission failed: user denied access to camera.");
        }
    }

    private void startCamera(final PluginCall call) {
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
                                enableZoom
                            );
                            ViewGroup parent = (ViewGroup) webView.getParent();
                            newSession = new CameraXPreviewSession(activity, parent, webView, config, CameraPreview.this, null);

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
        CameraXPreviewSession activeSession = session;
        if (activeSession != null) {
            activeSession.onHostResume();
        }
    }

    @Override
    protected void handleOnPause() {
        super.handleOnPause();
        CameraXPreviewSession activeSession = session;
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
        CameraXPreviewSession activeSession = session;
        session = null;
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
     * Rejects a method that migration stage 3C adds. Without a running camera it rejects as
     * it always has; with one, the message names the method and the stage, so a caller can tell a
     * missing feature of this build from a failure.
     */
    private void rejectUntilNextStage(PluginCall call, String method) {
        if (!hasCamera()) {
            call.reject(ERROR_NOT_RUNNING);
            return;
        }
        call.reject(method + NEXT_STAGE_PLACEHOLDER);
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
