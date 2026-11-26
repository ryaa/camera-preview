package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * {@link CameraXColdHalfTurnTest} for the front camera: the first capture of a process, with the
 * display in the orientation in which a front-camera frame needs a half turn. Run it alone
 * ({@code -e class} with this class) - in a run of the whole package another class takes the first
 * picture and this one is skipped. It needs a stationary, asymmetric picture as the front camera.
 */
@RunWith(AndroidJUnit4.class)
public class CameraXColdHalfTurnFrontTest {

    private SessionRig rig;

    @Before
    public void setUp() {
        rig = new SessionRig();
    }

    @After
    public void tearDown() {
        if (rig != null) {
            rig.close();
        }
    }

    @Test
    public void theFirstFrontCameraCaptureOfAProcessThatNeedsAHalfTurnIsUprightInBothModes() throws Exception {
        rig.orientationQuirk = null;
        ColdHalfTurn.Observation observation = ColdHalfTurn.observe(rig, true);

        assertTrue(observation.describe(), observation.preservingUpright);
        assertTrue(observation.describe(), observation.normalisedUpright);
        assertEquals(
            observation.describe(),
            ImageTransform.exifOrientationFor(observation.preservingGeometry.rotationDegrees),
            observation.preservingTag
        );
    }
}
