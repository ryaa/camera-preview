package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The first capture of a process, taken with the display in the orientation that needs a half turn.
 *
 * <p>A half turn is the one rotation whose result the size of the picture cannot confirm: a camera
 * that ignored the request delivers the same number of pixels as one that carried it out. This test
 * must be the first one of its process to take a picture - nothing the plugin could have learned
 * from an earlier frame is available to it. Run alone ({@code -e class} with this class) it is; in a
 * run of the whole package it is the first class in alphabetical order.
 *
 * <p>It needs a camera picture that does not move and has no half-turn symmetry, such as the
 * emulator's {@code -camera-back imagefile:<scene>}; with anything else it is skipped, and says so.
 */
@RunWith(AndroidJUnit4.class)
public class CameraXColdHalfTurnTest {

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
    public void theFirstCaptureOfAProcessThatNeedsAHalfTurnIsUprightInBothModes() throws Exception {
        // The plugin as it is shipped: its own list of cameras decides what is known beforehand.
        rig.orientationQuirk = null;
        ColdHalfTurn.Observation observation = ColdHalfTurn.observe(rig);

        assertTrue(observation.describe(), observation.preservingUpright);
        assertTrue(observation.describe(), observation.normalisedUpright);
        assertEquals(
            observation.describe(),
            ImageTransform.exifOrientationFor(observation.preservingGeometry.rotationDegrees),
            observation.preservingTag
        );
    }
}
