package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

/** What a touch gesture on the preview is: a pinch, a tap, or neither. */
public class GestureClassifierTest {

    private final List<String> seen = new ArrayList<>();
    private final GestureClassifier classifier = new GestureClassifier(
        new GestureClassifier.Sink() {
            @Override
            public void onPinchStart() {
                seen.add("pinch-start");
            }

            @Override
            public void onPinch(float spanAtStart, float span) {
                seen.add("pinch " + (int) spanAtStart + "->" + (int) span);
            }

            @Override
            public void onPinchEnd() {
                seen.add("pinch-end");
            }

            @Override
            public void onTap(float x, float y) {
                seen.add("tap " + (int) x + "," + (int) y);
            }
        },
        16f,
        400L
    );

    @Test
    public void aFingerThatGoesDownInsideThePreviewAndComesUpSoonAndCloseByIsATap() {
        classifier.down(1_000L, 300f, 500f, true);
        assertTrue(classifier.isTracking());
        classifier.move(1, 304f, 497f, 0f);
        classifier.up(1_120L, 305f, 498f);

        assertEquals(Arrays.asList("tap 305,498"), seen);
        assertFalse(classifier.isTracking());
    }

    @Test
    public void aGestureThatBeginsOutsideThePreviewIsNothingWhateverItDoesLater() {
        // A tap on the footer under the preview.
        classifier.down(1_000L, 300f, 2_050f, false);
        classifier.up(1_050L, 300f, 2_050f);
        // A drag that begins outside and ends inside, and a pinch on top of it.
        classifier.down(2_000L, 300f, 2_050f, false);
        classifier.move(1, 300f, 900f, 0f);
        classifier.pointerDown(2, 200f, true);
        classifier.move(2, 300f, 900f, 400f);
        classifier.pointerUp(1);
        classifier.up(2_300L, 300f, 900f);

        assertEquals(new ArrayList<String>(), seen);
    }

    @Test
    public void aDragAndALongPressAreNotTaps() {
        classifier.down(1_000L, 300f, 500f, true);
        classifier.move(1, 300f, 540f, 0f);
        classifier.move(1, 300f, 500f, 0f);
        classifier.up(1_100L, 300f, 500f);
        assertEquals("it came back to where it began, but it had left", new ArrayList<String>(), seen);

        classifier.down(2_000L, 300f, 500f, true);
        classifier.up(2_401L, 300f, 500f);
        assertEquals("held for longer than a tap", new ArrayList<String>(), seen);

        classifier.down(3_000L, 300f, 500f, true);
        classifier.up(3_050L, 330f, 500f);
        assertEquals("lifted somewhere else", new ArrayList<String>(), seen);

        classifier.down(4_000L, 300f, 500f, true);
        classifier.up(4_400L, 316f, 484f);
        assertEquals("the limits themselves are still a tap", Arrays.asList("tap 316,484"), seen);
    }

    @Test
    public void twoFingersAreAPinchReportedAgainstTheDistanceItBeganWithAndItNeverEndsInATap() {
        classifier.down(1_000L, 300f, 500f, true);
        classifier.pointerDown(2, 200f, true);
        classifier.move(2, 300f, 500f, 250f);
        classifier.move(2, 300f, 500f, 400f);
        classifier.pointerUp(1);
        // The finger that is left moves a little and lifts quickly: still no tap.
        classifier.move(1, 301f, 500f, 0f);
        classifier.up(1_150L, 301f, 500f);

        assertEquals(Arrays.asList("pinch-start", "pinch 200->250", "pinch 200->400", "pinch-end"), seen);
    }

    @Test
    public void aThirdFingerDoesNotRestartThePinchAndItEndsWhenAnyFingerLifts() {
        classifier.down(1_000L, 300f, 500f, true);
        classifier.pointerDown(2, 200f, true);
        classifier.pointerDown(3, 210f, true);
        classifier.move(3, 300f, 500f, 260f);
        classifier.pointerUp(2);
        classifier.move(2, 300f, 500f, 300f);
        classifier.pointerUp(1);
        classifier.move(1, 300f, 500f, 0f);
        classifier.up(1_300L, 300f, 500f);

        assertEquals(
            "the two fingers that are left are not the two the distance was measured between",
            Arrays.asList("pinch-start", "pinch 200->260", "pinch-end"),
            seen
        );
    }

    @Test
    public void aCancelledGestureReportsNothingMoreAndWhatFollowsItIsNoTap() {
        classifier.down(1_000L, 300f, 500f, true);
        classifier.cancel();
        classifier.up(1_050L, 300f, 500f);
        assertEquals("the lift after a cancellation belongs to nothing", new ArrayList<String>(), seen);

        classifier.down(2_000L, 300f, 500f, true);
        classifier.pointerDown(2, 200f, true);
        classifier.move(2, 300f, 500f, 300f);
        classifier.cancel();
        classifier.move(2, 300f, 500f, 500f);
        classifier.pointerUp(1);
        classifier.up(2_100L, 300f, 500f);
        assertEquals(Arrays.asList("pinch-start", "pinch 200->300", "pinch-end"), seen);
        assertFalse(classifier.isTracking());

        // And the next gesture is read afresh.
        classifier.down(3_000L, 100f, 100f, true);
        classifier.up(3_040L, 100f, 100f);
        assertEquals("tap 100,100", seen.get(seen.size() - 1));
    }

    @Test
    public void aSecondFingerThatLandsOutsideThePreviewMakesNoPinchAndNoTap() {
        // The first finger on the preview, the second on the footer under it.
        classifier.down(1_000L, 300f, 500f, true);
        classifier.pointerDown(2, 1_500f, false);
        classifier.move(2, 300f, 500f, 1_800f);
        classifier.move(2, 300f, 500f, 900f);
        classifier.pointerUp(1);
        classifier.up(1_200L, 300f, 500f);

        assertEquals("neither a pinch nor a tap", new ArrayList<String>(), seen);
        assertFalse(classifier.isTracking());
    }

    @Test
    public void afterASecondFingerOutsideHasLiftedOneThatLandsInsideBeginsAPinchFromThere() {
        classifier.down(1_000L, 300f, 500f, true);
        classifier.pointerDown(2, 1_500f, false);
        classifier.move(2, 300f, 500f, 1_700f);
        classifier.pointerUp(1);
        classifier.pointerDown(2, 180f, true);
        classifier.move(2, 300f, 500f, 360f);
        classifier.pointerUp(1);
        classifier.up(1_400L, 300f, 500f);

        assertEquals(Arrays.asList("pinch-start", "pinch 180->360", "pinch-end"), seen);
    }

    @Test
    public void aNewGestureEndsAPinchThatNeverSawItsFingersLift() {
        classifier.down(1_000L, 300f, 500f, true);
        classifier.pointerDown(2, 200f, true);
        // The events of the lift never arrive; the next gesture begins.
        classifier.down(2_000L, 50f, 60f, true);
        classifier.up(2_030L, 50f, 60f);

        assertEquals(Arrays.asList("pinch-start", "pinch-end", "tap 50,60"), seen);
    }
}
