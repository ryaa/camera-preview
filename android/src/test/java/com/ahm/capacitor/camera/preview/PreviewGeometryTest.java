package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.ahm.capacitor.camera.preview.PreviewGeometry.Layout;
import com.ahm.capacitor.camera.preview.PreviewGeometry.Request;
import org.junit.Test;

/**
 * The preview rectangle: density conversion, omitted dimensions, {@code paddingBottom} (correction
 * C2), the recorded rule after an orientation change (kept, including its known defect), and the
 * stream family.
 */
public class PreviewGeometryTest {

    private static final float DENSITY_440DPI = 2.75f;
    private static final float DENSITY_480DPI = 3.0f;

    @Test
    public void densityIndependentPixelsAreMultipliedAndTruncated() {
        assertEquals(825, PreviewGeometry.dpToPx(300, DENSITY_440DPI));
        assertEquals(550, PreviewGeometry.dpToPx(200, DENSITY_440DPI));
        assertEquals("truncated, not rounded", 154, PreviewGeometry.dpToPx(56, DENSITY_440DPI));
        assertEquals(66, PreviewGeometry.dpToPx(24, DENSITY_440DPI));
        assertEquals(168, PreviewGeometry.dpToPx(56, DENSITY_480DPI));
        assertEquals(0, PreviewGeometry.dpToPx(0, DENSITY_480DPI));
    }

    @Test
    public void aFullyOmittedRectangleFollowsItsParent() {
        Layout layout = PreviewGeometry.layoutFor(new Request(0, 0, 0, 0, 0), DENSITY_440DPI);

        assertTrue(layout.widthFollowsParent());
        assertTrue(layout.heightFollowsParent());
        assertEquals(1080, layout.resolvedWidth(1080));
        assertEquals(1920, layout.resolvedHeight(1920));
        assertEquals("and keeps following it", 2209, layout.resolvedHeight(2209));
    }

    /** Correction C2: the BOSS811 options - paddingBottom without height. */
    @Test
    public void paddingBottomWithoutHeightEndsTheRectangleAboveTheParentsBottomEdge() {
        Layout layout = PreviewGeometry.layoutFor(new Request(0, 0, 0, 0, 56), DENSITY_440DPI);

        assertTrue(layout.heightFollowsParent());
        assertEquals(154, layout.bottomMargin);
        assertEquals(1080, layout.resolvedWidth(1080));
        assertEquals("the footer's height is left free", 1920 - 154, layout.resolvedHeight(1920));
    }

    @Test
    public void paddingBottomWithHeightIsSubtractedFromIt() {
        Layout layout = PreviewGeometry.layoutFor(new Request(0, 0, 0, 698, 56), DENSITY_440DPI);

        assertFalse(layout.heightFollowsParent());
        assertEquals(PreviewGeometry.dpToPx(698, DENSITY_440DPI) - 154, layout.height);
        assertEquals(0, layout.bottomMargin);
        assertEquals(layout.height, layout.resolvedHeight(5000));
    }

    @Test
    public void anExplicitRectangleKeepsItsOffsetsAndSize() {
        Layout layout = PreviewGeometry.layoutFor(new Request(40, 120, 300, 200, 0), DENSITY_440DPI);

        assertEquals(new Layout(110, 330, 825, 550, 0), layout);
        assertEquals(825, layout.resolvedWidth(1080));
        assertEquals(550, layout.resolvedHeight(1920));
    }

    @Test
    public void anOmittedDimensionStartsAtItsOffset() {
        Layout layout = PreviewGeometry.layoutFor(new Request(20, 60, 0, 300, 0), DENSITY_440DPI);

        assertTrue(layout.widthFollowsParent());
        assertEquals("the parent's width minus the left offset", 1080 - 55, layout.resolvedWidth(1080));
        assertEquals(825, layout.resolvedHeight(1920));

        Layout offsetAndPadding = PreviewGeometry.layoutFor(new Request(0, 60, 0, 0, 56), DENSITY_440DPI);
        assertEquals("the parent's height minus the top offset minus the padding", 1920 - 165 - 154, offsetAndPadding.resolvedHeight(1920));
    }

    // ------------------------------------------------------------------ orientation change: the recorded rule, kept

    @Test
    public void aTallRectangleExchangesItsSidesInLandscapeAndGetsThemBack() {
        Layout tall = new Layout(66, 264, 440, 770, 0);

        Layout landscape = PreviewGeometry.afterOrientationChange(tall, 440, 770, false);
        assertEquals(new Layout(66, 264, 770, 440, 0), landscape);

        Layout back = PreviewGeometry.afterOrientationChange(landscape, 770, 440, true);
        assertEquals(tall, back);
    }

    @Test
    public void aFullScreenRectangleExchangesItsMeasuredSidesAndStopsFollowingTheParent() {
        Layout full = PreviewGeometry.layoutFor(new Request(0, 0, 0, 0, 0), DENSITY_440DPI);

        Layout landscape = PreviewGeometry.afterOrientationChange(full, 1080, 1920, false);

        assertEquals(new Layout(0, 0, 1920, 1080, 0), landscape);
        assertFalse(landscape.widthFollowsParent());
    }

    @Test
    public void theFooterRectangleExchangesItsMeasuredSidesWithoutCarryingTheMarginOver() {
        Layout footer = PreviewGeometry.layoutFor(new Request(0, 0, 0, 0, 56), DENSITY_440DPI);

        Layout landscape = PreviewGeometry.afterOrientationChange(footer, 1080, 1766, false);

        assertEquals(new Layout(0, 0, 1766, 1080, 0), landscape);
    }

    /** The known defect of the recorded rule (decision D19): deliberately preserved, not corrected. */
    @Test
    public void aWideRectangleIsLeftAloneInLandscapeAndExchangedOnTheWayBack() {
        Layout wide = new Layout(110, 330, 825, 550, 0);

        Layout landscape = PreviewGeometry.afterOrientationChange(wide, 825, 550, false);
        assertSame("its shape already is landscape: nothing changes", wide, landscape);

        Layout back = PreviewGeometry.afterOrientationChange(landscape, 825, 550, true);
        assertEquals("300 x 200 dp comes back as 200 x 300 dp", new Layout(110, 330, 550, 825, 0), back);
    }

    @Test
    public void aSquareCountsAsLandscapeShapedSoNothingVisibleChanges() {
        Layout square = new Layout(0, 0, 600, 600, 0);

        assertSame(square, PreviewGeometry.afterOrientationChange(square, 600, 600, false));
        assertEquals(square, PreviewGeometry.afterOrientationChange(square, 600, 600, true));
    }

    // ------------------------------------------------------------------ stream family

    @Test
    public void theFamilyDependsOnLongOverShortAndNotOnHowTheDeviceIsHeld() {
        assertTrue("0.526 portrait with footer", PreviewGeometry.isWideFamily(1080, 2053));
        assertTrue(PreviewGeometry.isWideFamily(2053, 1080));
        assertTrue("16:9", PreviewGeometry.isWideFamily(1080, 1920));
        assertFalse("3:2", PreviewGeometry.isWideFamily(825, 550));
        assertFalse("square", PreviewGeometry.isWideFamily(600, 600));
        assertFalse("4:3", PreviewGeometry.isWideFamily(1600, 1200));
        assertTrue("exactly at the threshold", PreviewGeometry.isWideFamily(1700, 1000));
        assertFalse("just under it", PreviewGeometry.isWideFamily(1699, 1000));
        assertFalse(PreviewGeometry.isWideFamily(0, 100));
    }
}
