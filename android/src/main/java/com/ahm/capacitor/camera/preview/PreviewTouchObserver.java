package com.ahm.capacitor.camera.preview;

import android.os.Build;
import android.util.Log;
import android.view.ActionMode;
import android.view.KeyEvent;
import android.view.KeyboardShortcutGroup;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.SearchEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import java.util.List;

/**
 * Sees the touches of the activity's window without taking part in their delivery.
 *
 * <p>The preview can lie under the WebView ({@code toBack}), where no touch ever reaches it. The
 * Camera1 backend took the WebView's one touch listener for that and set it to {@code null} when it
 * stopped, which lost whatever listener the host had there. This class takes nothing from anybody:
 * it stands in front of the window's callback, shows each touch to its listener, and then hands
 * every call - touches, keys, BACK, menus, focus - to the callback that was there, with that
 * callback's answer. The WebView, the HTML in it and the host's own handling get exactly what they
 * got before.
 *
 * <p>When it is detached it puts the callback it found back, if it is still the one in front. If
 * somebody else stood in front of it in the meantime it cannot be taken out of the chain; it then
 * stays there as a pass-through that shows nothing to anybody and holds no view and no session.
 */
final class PreviewTouchObserver implements Window.Callback {

    private static final String TAG = "CameraPreview";

    /** Receives every touch event of the window, in window coordinates, on the main thread. */
    interface Listener {
        /** The event belongs to the caller of this method and must not be kept. */
        void onWindowTouch(MotionEvent event);
    }

    private final Window window;
    private final Window.Callback delegate;
    private Listener listener;

    private PreviewTouchObserver(Window window, Window.Callback delegate, Listener listener) {
        this.window = window;
        this.delegate = delegate;
        this.listener = listener;
    }

    /**
     * @return the observer that now stands in front of the window's callback, or null when the
     *         window has no callback to hand the calls on to - in which case nothing was changed
     */
    static PreviewTouchObserver attach(Window window, Listener listener) {
        Window.Callback previous = window != null ? window.getCallback() : null;
        if (previous == null || listener == null) {
            return null;
        }
        PreviewTouchObserver observer = new PreviewTouchObserver(window, previous, listener);
        window.setCallback(observer);
        return observer;
    }

    /** Stops showing touches to the listener and puts back the callback that was found. */
    void detach() {
        listener = null;
        if (window.getCallback() == this) {
            window.setCallback(delegate);
        }
    }

    /** @return true while this observer is the callback of its window */
    boolean isInFront() {
        return window.getCallback() == this;
    }

    /** @return true while touches are shown to a listener */
    boolean isObserving() {
        return listener != null;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        Listener current = listener;
        if (current != null && event != null) {
            try {
                current.onWindowTouch(event);
            } catch (RuntimeException exception) {
                // Whatever goes wrong in here must not cost the host its touch.
                Log.w(TAG, "the preview could not look at a touch: " + exception);
            }
        }
        return delegate.dispatchTouchEvent(event);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        return delegate.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchKeyShortcutEvent(KeyEvent event) {
        return delegate.dispatchKeyShortcutEvent(event);
    }

    @Override
    public boolean dispatchTrackballEvent(MotionEvent event) {
        return delegate.dispatchTrackballEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        return delegate.dispatchGenericMotionEvent(event);
    }

    @Override
    public boolean dispatchPopulateAccessibilityEvent(AccessibilityEvent event) {
        return delegate.dispatchPopulateAccessibilityEvent(event);
    }

    @Override
    public View onCreatePanelView(int featureId) {
        return delegate.onCreatePanelView(featureId);
    }

    @Override
    public boolean onCreatePanelMenu(int featureId, Menu menu) {
        return delegate.onCreatePanelMenu(featureId, menu);
    }

    @Override
    public boolean onPreparePanel(int featureId, View view, Menu menu) {
        return delegate.onPreparePanel(featureId, view, menu);
    }

    @Override
    public boolean onMenuOpened(int featureId, Menu menu) {
        return delegate.onMenuOpened(featureId, menu);
    }

    @Override
    public boolean onMenuItemSelected(int featureId, MenuItem item) {
        return delegate.onMenuItemSelected(featureId, item);
    }

    @Override
    public void onWindowAttributesChanged(WindowManager.LayoutParams attrs) {
        delegate.onWindowAttributesChanged(attrs);
    }

    @Override
    public void onContentChanged() {
        delegate.onContentChanged();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        delegate.onWindowFocusChanged(hasFocus);
    }

    @Override
    public void onAttachedToWindow() {
        delegate.onAttachedToWindow();
    }

    @Override
    public void onDetachedFromWindow() {
        delegate.onDetachedFromWindow();
    }

    @Override
    public void onPanelClosed(int featureId, Menu menu) {
        delegate.onPanelClosed(featureId, menu);
    }

    @Override
    public boolean onSearchRequested() {
        return delegate.onSearchRequested();
    }

    @Override
    public boolean onSearchRequested(SearchEvent searchEvent) {
        return delegate.onSearchRequested(searchEvent);
    }

    @Override
    public ActionMode onWindowStartingActionMode(ActionMode.Callback callback) {
        return delegate.onWindowStartingActionMode(callback);
    }

    @Override
    public ActionMode onWindowStartingActionMode(ActionMode.Callback callback, int type) {
        return delegate.onWindowStartingActionMode(callback, type);
    }

    @Override
    public void onActionModeStarted(ActionMode mode) {
        delegate.onActionModeStarted(mode);
    }

    @Override
    public void onActionModeFinished(ActionMode mode) {
        delegate.onActionModeFinished(mode);
    }

    @Override
    public void onProvideKeyboardShortcuts(List<KeyboardShortcutGroup> data, Menu menu, int deviceId) {
        delegate.onProvideKeyboardShortcuts(data, menu, deviceId);
    }

    @Override
    public void onPointerCaptureChanged(boolean hasCapture) {
        // The method joined the interface with API 26; an older callback does not have it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            delegate.onPointerCaptureChanged(hasCapture);
        }
    }
}
