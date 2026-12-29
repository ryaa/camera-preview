package com.ahm.capacitor.camera.preview;

import android.Manifest;
import android.os.Bundle;
import android.view.WindowManager;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.PermissionState;
import com.getcapacitor.PluginCall;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;

/**
 * A Capacitor activity for the instrumented tests of the plugin class: the real bridge, with its
 * plugin thread and its WebView, and the real plugin. The WebView has no page to load; the calls
 * are made by the test, through the bridge, the way the bridge makes them for the page.
 */
public class PluginHostActivity extends BridgeActivity {

    /** The plugin object the next activity is given instead of a new one. */
    static volatile PluginUnderTest next;

    PluginUnderTest plugin;

    /** Run once at the beginning of this activity's destruction, on the main thread, before the bridge is told. */
    volatile Runnable atDestroy;

    @Override
    @SuppressWarnings("deprecation")
    protected void onCreate(Bundle savedInstanceState) {
        getWindow().addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON |
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED |
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON |
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
        );
        // The bridge compares the version name of the app with the one it noted last time. A test APK
        // has none, so every start of the bridge is made to look like the first one.
        getSharedPreferences(com.getcapacitor.plugin.WebView.WEBVIEW_PREFS_NAME, MODE_PRIVATE).edit().clear().commit();
        PluginUnderTest given = next;
        next = null;
        plugin = given != null ? given : new PluginUnderTest();
        bridgeBuilder.addPluginInstance(plugin);
        super.onCreate(savedInstanceState);
    }

    @Override
    public void onDestroy() {
        Runnable first = atDestroy;
        atDestroy = null;
        if (first != null) {
            first.run();
        }
        super.onDestroy();
    }

    /**
     * The plugin, with the things a test cannot do to a running process: say that the camera
     * permission is not granted yet, hold the plugin thread while it looks that up, and answer the
     * request for it at a moment of its choice.
     */
    @CapacitorPlugin(
        name = "CameraPreview",
        permissions = { @Permission(strings = { Manifest.permission.CAMERA }, alias = CameraPreview.CAMERA_PERMISSION_ALIAS) }
    )
    public static class PluginUnderTest extends CameraPreview {

        /** Null leaves the answer to the system. */
        volatile PermissionState cameraPermission;
        volatile int cameraRequests;

        /** The thread the last request that was not left to the system was made on. */
        volatile Thread cameraRequestThread;

        /** Run once inside the next look-up of a camera permission that is not left to the system, on the thread that asks. */
        volatile Runnable atCameraLookup;

        @Override
        public PermissionState getPermissionState(String alias) {
            PermissionState forced = cameraPermission;
            if (forced == null || !CAMERA_PERMISSION_ALIAS.equals(alias)) {
                return super.getPermissionState(alias);
            }
            Runnable first = atCameraLookup;
            atCameraLookup = null;
            if (first != null) {
                first.run();
            }
            return forced;
        }

        @Override
        protected void requestPermissionForAlias(String alias, PluginCall call, String callbackName) {
            if (cameraPermission == null) {
                super.requestPermissionForAlias(alias, call, callbackName);
                return;
            }
            // Capacitor saves the call before it asks the system.
            cameraRequestThread = Thread.currentThread();
            cameraRequests++;
            getBridge().saveCall(call);
        }
    }
}
