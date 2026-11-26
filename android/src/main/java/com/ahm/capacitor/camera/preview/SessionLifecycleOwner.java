package com.ahm.capacitor.camera.preview;

import androidx.annotation.NonNull;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LifecycleRegistry;

/**
 * The lifecycle CameraX binds the plugin's use cases to.
 *
 * <p>It belongs to one preview session - from {@code start()} to {@code stop()} - and not to the
 * host activity. The plugin can therefore open and close the camera with the preview, follow the
 * host's pause and resume itself, and leave whatever else the host application has bound to its own
 * lifecycles alone.
 *
 * <p>CameraX opens the camera while this lifecycle is at least {@code STARTED} and closes it below
 * that; destroying the lifecycle releases everything bound to it. All calls must be made on the
 * main thread, which {@link LifecycleRegistry} enforces.
 */
final class SessionLifecycleOwner implements LifecycleOwner {

    private final LifecycleRegistry registry = new LifecycleRegistry(this);

    SessionLifecycleOwner() {
        // A lifecycle cannot be destroyed straight from its initial state, so every session passes
        // through CREATED first.
        registry.setCurrentState(Lifecycle.State.CREATED);
    }

    /** The host is in the foreground: the camera may be open. */
    void resume() {
        if (registry.getCurrentState() != Lifecycle.State.DESTROYED) {
            registry.setCurrentState(Lifecycle.State.RESUMED);
        }
    }

    /** The host left the foreground: the camera is closed, the session stays. */
    void pause() {
        if (registry.getCurrentState() != Lifecycle.State.DESTROYED) {
            registry.setCurrentState(Lifecycle.State.CREATED);
        }
    }

    /** The session ended. Terminal. */
    void destroy() {
        if (registry.getCurrentState() != Lifecycle.State.DESTROYED) {
            registry.setCurrentState(Lifecycle.State.DESTROYED);
        }
    }

    boolean isResumed() {
        return registry.getCurrentState() == Lifecycle.State.RESUMED;
    }

    boolean isDestroyed() {
        return registry.getCurrentState() == Lifecycle.State.DESTROYED;
    }

    @NonNull
    @Override
    public Lifecycle getLifecycle() {
        return registry;
    }
}
