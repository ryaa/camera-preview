package com.ahm.capacitor.camera.preview;

import com.ahm.capacitor.camera.preview.ImageTransform.OrientationHandling;
import java.util.HashMap;
import java.util.Map;

/**
 * What cameras have shown, by the size of their own frames, about the orientation a capture asks
 * for (see {@link ImageTransform#resolveFrameGeometry}).
 *
 * <p>An entry is filed under a key that names the camera. The key is a plain string, made once on
 * the thread that owns the camera, at the moment a capture is accepted; from then on only that
 * string travels with the capture. Whoever records what the capture's frame proved - on another
 * thread, perhaps after the camera has been given back - uses the string and never looks at the
 * camera again. So a capture can only ever teach something about the camera that took it.
 */
final class CameraOrientationMemory {

    private final Map<String, OrientationHandling> proved = new HashMap<>();

    /**
     * @param frontLens the direction the bound camera faces
     * @param sensorDegrees its sensor orientation, as CameraX reports it
     * @return the key of that camera. The plugin only ever binds the default camera of a direction,
     *         so within a process the key names one camera.
     */
    static String key(boolean frontLens, int sensorDegrees) {
        return (frontLens ? "front" : "rear") + "/" + sensorDegrees;
    }

    /** @return what the camera of that key has been seen to do, or null when nothing is known or there is no key */
    synchronized OrientationHandling get(String key) {
        return key != null ? proved.get(key) : null;
    }

    /**
     * Records what a frame's size proved. A capture without a key - its generation had no camera
     * when it was accepted - teaches nothing, and neither does a frame that proved nothing.
     */
    synchronized void remember(String key, OrientationHandling handling) {
        if (key == null || handling == null || handling == OrientationHandling.UNKNOWN) {
            return;
        }
        proved.put(key, handling);
    }

    synchronized void clear() {
        proved.clear();
    }

    /** @return a copy of everything recorded so far */
    synchronized Map<String, OrientationHandling> snapshot() {
        return new HashMap<>(proved);
    }
}
