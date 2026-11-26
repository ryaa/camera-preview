package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.ahm.capacitor.camera.preview.ImageTransform.OrientationHandling;
import java.util.Collections;
import org.junit.Test;

/**
 * What cameras have shown is filed under a key made when a capture is accepted. The capture
 * carries that key; the camera is not asked again when the result is recorded.
 */
public class CameraOrientationMemoryTest {

    private final CameraOrientationMemory memory = new CameraOrientationMemory();

    @Test
    public void theKeyNamesTheLensDirectionAndTheSensorOrientation() {
        assertEquals("rear/90", CameraOrientationMemory.key(false, 90));
        assertEquals("front/270", CameraOrientationMemory.key(true, 270));
    }

    @Test
    public void whatAFrameProvedIsFoundAgainUnderItsCamerasKey() {
        String rear = CameraOrientationMemory.key(false, 90);
        assertNull(memory.get(rear));

        memory.remember(rear, OrientationHandling.IGNORES);

        assertEquals(OrientationHandling.IGNORES, memory.get(rear));
        assertNull("nothing is known about the other camera", memory.get(CameraOrientationMemory.key(true, 270)));
    }

    /**
     * The capture was accepted on the rear camera; by the time its frame has been read the session
     * has switched to the front camera, or has given every camera back. What the frame proved is
     * about the camera that took it, and that is where it is filed - under the key the capture
     * carries, whatever is bound now.
     */
    @Test
    public void aCaptureThatOutlivesItsCameraTeachesOnlyAboutTheCameraThatTookIt() {
        String keyAtAdmission = CameraOrientationMemory.key(false, 90);
        String nowBound = CameraOrientationMemory.key(true, 270);

        memory.remember(keyAtAdmission, OrientationHandling.TURNS_PIXELS);

        assertEquals(OrientationHandling.TURNS_PIXELS, memory.get(keyAtAdmission));
        assertNull(memory.get(nowBound));
        assertEquals(Collections.singletonMap("rear/90", OrientationHandling.TURNS_PIXELS), memory.snapshot());
    }

    /** A capture whose generation had no camera has no key; it must not create an entry such as "rear/-1". */
    @Test
    public void aCaptureWithoutAKeyTeachesNothingAndCreatesNoEntry() {
        memory.remember(null, OrientationHandling.IGNORES);

        assertTrue(memory.snapshot().isEmpty());
        assertNull(memory.get(null));
    }

    @Test
    public void aFrameThatProvedNothingLeavesWhatIsKnownAsItIs() {
        String rear = CameraOrientationMemory.key(false, 90);
        memory.remember(rear, OrientationHandling.IGNORES);

        memory.remember(rear, OrientationHandling.UNKNOWN);
        memory.remember(rear, null);

        assertEquals(OrientationHandling.IGNORES, memory.get(rear));
    }

    @Test
    public void aLaterProofReplacesAnEarlierOneAndClearForgetsEverything() {
        String rear = CameraOrientationMemory.key(false, 90);
        memory.remember(rear, OrientationHandling.IGNORES);
        memory.remember(rear, OrientationHandling.TURNS_PIXELS);
        assertEquals(OrientationHandling.TURNS_PIXELS, memory.get(rear));

        memory.clear();

        assertNull(memory.get(rear));
        assertTrue(memory.snapshot().isEmpty());
    }
}
