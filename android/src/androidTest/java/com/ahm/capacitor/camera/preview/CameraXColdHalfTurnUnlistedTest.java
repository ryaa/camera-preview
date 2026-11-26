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
 * The same first capture as {@link CameraXColdHalfTurnTest}, for a camera the plugin knows nothing
 * about: the built-in list is switched off. This records what an unlisted camera gets.
 *
 * <p>There are two honest outcomes, and the test accepts exactly these two:
 *
 * <ul>
 *   <li>The picture is upright. The camera carried the request out, or recorded the orientation, or
 *       the two descriptions of the frame agreed.
 *   <li>The picture is upside down, and everything that marks the undecidable case is present: the
 *       decision was an assumption, the JPEG states no orientation, and the delivered pixels are
 *       the sensor's, not turned. This is the ambiguity that is documented for a camera that
 *       ignores the request, writes no tag and has not been seen to do so yet.
 * </ul>
 *
 * <p>Anything else - an upside-down picture that the plugin believed it had grounds for - fails.
 * Run it alone ({@code -e class} with this class): it has to be the first capture of its process.
 */
@RunWith(AndroidJUnit4.class)
public class CameraXColdHalfTurnUnlistedTest {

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
    public void anUnlistedCamerasFirstHalfTurnIsEitherUprightOrTheDocumentedAmbiguity() throws Exception {
        rig.orientationQuirk = ImageTransform.OrientationHandling.UNKNOWN;
        ColdHalfTurn.Observation observation = ColdHalfTurn.observe(rig);

        if (observation.preservingUpright && observation.normalisedUpright) {
            Log.i(ColdHalfTurn.LOG_TAG, "COLD-HALF-TURN unlisted camera: UPRIGHT. " + observation.describe());
            return;
        }
        Log.w(ColdHalfTurn.LOG_TAG, "COLD-HALF-TURN unlisted camera: UPSIDE DOWN (the documented ambiguity). " + observation.describe());
        assertTrue("upside down, not something else: " + observation.describe(), observation.preservingUpsideDown);
        assertTrue(observation.describe(), observation.normalisedUpsideDown);
        assertEquals(observation.describe(), ImageTransform.Basis.ASSUMED, observation.preservingGeometry.basis);
        assertEquals(observation.describe(), ImageTransform.Basis.ASSUMED, observation.normalisedGeometry.basis);
        assertFalse("the JPEG stated no orientation: " + observation.describe(), observation.sourceStatesOrientation);
        assertTrue("the camera delivered the sensor's pixels: " + observation.describe(), observation.sourceInSensorOrder);
    }
}
