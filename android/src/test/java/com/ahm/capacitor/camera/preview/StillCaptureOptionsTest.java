package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** Capture quality: omitted, the valid range and its two edges, and what lies outside (Q-U01). */
public class StillCaptureOptionsTest {

    @Test
    public void anOmittedQualityIsEightyFive() {
        StillCaptureOptions options = StillCaptureOptions.of(null, null, null);

        assertEquals(85, options.quality);
        assertNull(options.validate());
    }

    @Test
    public void zeroAndOneHundredAreValidAndReachTheEncoderUnchanged() {
        assertEquals(0, StillCaptureOptions.of(0, null, null).quality);
        assertNull(StillCaptureOptions.of(0, null, null).validate());
        assertEquals(100, StillCaptureOptions.of(100, null, null).quality);
        assertNull(StillCaptureOptions.of(100, null, null).validate());
    }

    @Test
    public void everyValueInsideTheRangeIsKeptAsGiven() {
        for (int quality = 0; quality <= 100; quality++) {
            StillCaptureOptions options = StillCaptureOptions.of(quality, null, null);
            assertEquals(quality, options.quality);
            assertNull("quality " + quality, options.validate());
        }
    }

    @Test
    public void valuesOutsideTheRangeAreRefusedWithOneStableMessage() {
        for (int quality : new int[] { -1, 101, -100, 1000, Integer.MIN_VALUE, Integer.MAX_VALUE }) {
            assertEquals("quality " + quality, "quality must be between 0 and 100", StillCaptureOptions.of(quality, null, null).validate());
        }
    }

    @Test
    public void nothingIsClamped() {
        assertEquals(101, StillCaptureOptions.of(101, null, null).quality);
        assertEquals(-1, StillCaptureOptions.of(-1, null, null).quality);
    }

    @Test
    public void sizeArgumentsAreKeptAsGivenAndOmittedOnesAreZero() {
        StillCaptureOptions options = StillCaptureOptions.of(null, 640, null);

        assertEquals(640, options.width);
        assertEquals(0, options.height);
        assertEquals(-5, StillCaptureOptions.of(null, -5, 7).width);
    }
}
