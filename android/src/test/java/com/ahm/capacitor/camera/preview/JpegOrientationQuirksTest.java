package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * The list of cameras known to ignore the orientation a capture asks for. It has to stay narrow: an
 * entry that matched a camera which does turn its JPEGs would turn those pictures twice.
 */
public class JpegOrientationQuirksTest {

    @Test
    public void theEmulatorCameraOfApi24And25IsListedUnderTheHardwareNameItWasObservedOn() {
        assertEquals(ImageTransform.OrientationHandling.IGNORES, JpegOrientationQuirks.known("ranchu", 24));
        assertEquals(ImageTransform.OrientationHandling.IGNORES, JpegOrientationQuirks.known("ranchu", 25));
    }

    /**
     * This test says what the list contains, nothing more: that the listed camera really ignores
     * the requested orientation is shown by pictures, in the instrumented cold half-turn tests.
     * The older emulator name was never observed and is therefore not listed.
     */
    @Test
    public void theOlderEmulatorNameIsNotListedBecauseNothingWasObservedOnIt() {
        for (int sdk : new int[] { 23, 24, 25, 26 }) {
            assertEquals("goldfish on " + sdk, ImageTransform.OrientationHandling.UNKNOWN, JpegOrientationQuirks.known("goldfish", sdk));
        }
    }

    @Test
    public void theSameEmulatorHardwareOnAnyOtherReleaseIsNotListed() {
        for (int sdk : new int[] { 21, 23, 26, 28, 32, 34, 36 }) {
            assertEquals("ranchu on " + sdk, ImageTransform.OrientationHandling.UNKNOWN, JpegOrientationQuirks.known("ranchu", sdk));
        }
    }

    @Test
    public void noOtherHardwareIsListedOnAnyRelease() {
        for (String hardware : new String[] { "qcom", "exynos2100", "mt6765", "tensor", "Ranchu", "ranchu2", "", null }) {
            for (int sdk : new int[] { 24, 25, 26, 36 }) {
                assertEquals(
                    hardware + " on " + sdk,
                    ImageTransform.OrientationHandling.UNKNOWN,
                    JpegOrientationQuirks.known(hardware, sdk)
                );
            }
        }
    }
}
