package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * {@link CameraXColdHalfTurnUnlistedTest} for the front camera: what an unlisted front camera gets
 * for its first half-turn capture. The two outcomes it accepts are the same - upright, or the
 * documented ambiguity with every mark of it present. Run it alone.
 */
@RunWith(AndroidJUnit4.class)
public class CameraXColdHalfTurnFrontUnlistedTest {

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
    public void anUnlistedFrontCamerasFirstHalfTurnIsEitherUprightOrTheDocumentedAmbiguity() throws Exception {
        rig.orientationQuirk = ImageTransform.OrientationHandling.UNKNOWN;
        ColdHalfTurn.Observation observation = ColdHalfTurn.observe(rig, true);

        if (observation.preservingUpright && observation.normalisedUpright) {
            Log.i(ColdHalfTurn.LOG_TAG, "COLD-HALF-TURN unlisted front camera: UPRIGHT. " + observation.describe());
            return;
        }
        Log.w(
            ColdHalfTurn.LOG_TAG,
            "COLD-HALF-TURN unlisted front camera: UPSIDE DOWN (the documented ambiguity). " + observation.describe()
        );
        assertTrue("upside down, not something else: " + observation.describe(), observation.preservingUpsideDown);
        assertTrue(observation.describe(), observation.normalisedUpsideDown);
        assertEquals(observation.describe(), ImageTransform.Basis.ASSUMED, observation.preservingGeometry.basis);
        assertEquals(observation.describe(), ImageTransform.Basis.ASSUMED, observation.normalisedGeometry.basis);
        assertFalse("the JPEG stated no orientation: " + observation.describe(), observation.sourceStatesOrientation);
        assertTrue("the camera delivered the sensor's pixels: " + observation.describe(), observation.sourceInSensorOrder);
    }
}
