package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Pinch zoom as arithmetic, and the ratio a session keeps for its lens. */
public class ZoomPolicyTest {

    private static final float DELTA = 0.0001f;

    @Test
    public void aPinchMultipliesTheRatioItBeganWithByHowFarTheFingersMovedApart() {
        assertEquals(2f, ZoomPolicy.pinch(1f, 200f, 400f, 1f, 8f), DELTA);
        assertEquals(1.5f, ZoomPolicy.pinch(1f, 200f, 300f, 1f, 8f), DELTA);
        assertEquals(3f, ZoomPolicy.pinch(2f, 200f, 300f, 1f, 8f), DELTA);
        assertEquals("fingers together: out again", 1f, ZoomPolicy.pinch(2f, 400f, 200f, 1f, 8f), DELTA);
    }

    @Test
    public void successiveMovesOfOnePinchAreSmoothAndComeBackToWhereItBegan() {
        float last = 1f;
        for (int span = 200; span <= 600; span += 10) {
            float next = ZoomPolicy.pinch(1f, 200f, span, 1f, 8f);
            assertTrue("never backwards while the fingers move apart", next >= last);
            assertTrue("a step of 10 px of 200 is a twentieth: " + (next - last), next - last <= 0.05f + DELTA);
            last = next;
        }
        assertEquals(3f, last, DELTA);
        assertEquals("nothing accumulated on the way", 1f, ZoomPolicy.pinch(1f, 200f, 200f, 1f, 8f), DELTA);
    }

    @Test
    public void theRatioStaysInsideWhatTheCameraCanDo() {
        assertEquals(8f, ZoomPolicy.pinch(4f, 100f, 900f, 1f, 8f), DELTA);
        assertEquals(1f, ZoomPolicy.pinch(1.2f, 900f, 100f, 1f, 8f), DELTA);
        assertEquals("a lens whose smallest ratio is below one", 0.6f, ZoomPolicy.pinch(1f, 500f, 100f, 0.6f, 4f), DELTA);
        assertEquals(1f, ZoomPolicy.clamp(Float.NaN, 1f, 8f), DELTA);
        assertEquals("bounds the wrong way round mean the smallest", 2f, ZoomPolicy.clamp(5f, 2f, 1f), DELTA);
    }

    @Test
    public void fingersTooCloseTogetherOrADistanceThatIsNoNumberAskForNothing() {
        assertTrue(Float.isNaN(ZoomPolicy.pinch(2f, 0f, 300f, 1f, 8f)));
        assertTrue(Float.isNaN(ZoomPolicy.pinch(2f, 10f, 300f, 1f, 8f)));
        assertTrue(Float.isNaN(ZoomPolicy.pinch(2f, 300f, 5f, 1f, 8f)));
        assertTrue(Float.isNaN(ZoomPolicy.pinch(2f, Float.NaN, 300f, 1f, 8f)));
        assertTrue(Float.isNaN(ZoomPolicy.pinch(2f, 300f, Float.NaN, 1f, 8f)));
        assertTrue(Float.isNaN(ZoomPolicy.pinch(2f, 300f, Float.POSITIVE_INFINITY, 1f, 8f)));
        assertTrue(Float.isNaN(ZoomPolicy.pinch(Float.NaN, 300f, 400f, 1f, 8f)));
        assertTrue("exactly the smallest distance still counts", ZoomPolicy.isUsableSpan(ZoomPolicy.MIN_SPAN_PX));
        assertFalse(ZoomPolicy.isUsableSpan(ZoomPolicy.MIN_SPAN_PX - 0.5f));
        assertFalse(ZoomPolicy.isUsableSpan(Float.NaN));
    }

    /** What the session does with each move: a move that asks for nothing leaves the ratio where it is. */
    private static float follow(float current, float asked) {
        return Float.isNaN(asked) ? current : asked;
    }

    /** The ratio after each distance of one pinch, the way the session follows it. */
    private static float[] ratiosOf(float ratioAtStart, float spanAtStart, float min, float max, float... spans) {
        float[] ratios = new float[spans.length];
        float current = ratioAtStart;
        for (int index = 0; index < spans.length; index++) {
            current = follow(current, ZoomPolicy.pinch(ratioAtStart, spanAtStart, spans[index], min, max));
            ratios[index] = current;
        }
        return ratios;
    }

    @Test
    public void aPinchThatClosesInBelowTheSmallestDistanceStaysAtTheEndItReachedAndDoesNotJumpBackToWhereItBegan() {
        // The sequence of the review: 4x at 200 px, range 1 to 8.
        float[] ratios = ratiosOf(4f, 200f, 1f, 8f, 200f, 120f, 40f, 24f, 23f, 12f, 0f);
        assertEquals(4f, ratios[0], DELTA);
        assertEquals(2.4f, ratios[1], DELTA);
        assertEquals(1f, ratios[2], DELTA);
        assertEquals(1f, ratios[3], DELTA);
        assertEquals("one pixel below the smallest distance: still the end of the range, not 4x", 1f, ratios[4], DELTA);
        assertEquals(1f, ratios[5], DELTA);
        assertEquals(1f, ratios[6], DELTA);
        for (int index = 1; index < ratios.length; index++) {
            assertTrue("never back up while the fingers close in: " + ratios[index], ratios[index] <= ratios[index - 1] + DELTA);
        }
    }

    @Test
    public void crossingTheSmallestDistanceInBothDirectionsIsContinuous() {
        // Down through it and up again: the same beginning counts on the way back.
        float[] ratios = ratiosOf(4f, 200f, 1f, 8f, 60f, 30f, 23f, 10f, 23.9f, 24f, 30f, 60f, 100f, 200f, 300f);
        float[] expected = { 1.2f, 1f, 1f, 1f, 1f, 1f, 1f, 1.2f, 2f, 4f, 6f };
        for (int index = 0; index < expected.length; index++) {
            assertEquals("at step " + index, expected[index], ratios[index], DELTA);
        }
        // A pinch that had not reached an end of the range when the fingers came too close: the
        // ratio stays where the last readable move put it, and carries on from the same beginning.
        float[] middle = ratiosOf(1f, 30f, 1f, 8f, 60f, 20f, 5f, 20f, 45f, 90f);
        float[] expectedMiddle = { 2f, 2f, 2f, 2f, 1.5f, 3f };
        for (int index = 0; index < expectedMiddle.length; index++) {
            assertEquals("at step " + index, expectedMiddle[index], middle[index], DELTA);
        }
        // Upwards from a beginning that could not be read: nothing, however far the fingers go.
        float[] unreadable = ratiosOf(2f, 10f, 1f, 8f, 20f, 100f, 400f);
        for (float ratio : unreadable) {
            assertEquals(2f, ratio, DELTA);
        }
    }

    @Test
    public void aLensWhoseSmallestRatioIsBelowOneIsFollowedDownToItAndBackWithoutAJump() {
        float[] ratios = ratiosOf(2f, 300f, 0.5f, 4f, 300f, 150f, 100f, 75f, 60f, 24f, 20f, 3f, 24f, 75f, 150f, 600f, 900f);
        float[] expected = { 2f, 1f, 0.6667f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 1f, 4f, 4f };
        for (int index = 0; index < expected.length; index++) {
            assertEquals("at step " + index, expected[index], ratios[index], 0.001f);
        }
    }

    @Test
    public void aCameraThatCannotZoomIsRecognisedAndEveryPinchGivesItsOneRatio() {
        assertTrue(ZoomPolicy.isFixed(1f, 1f));
        assertTrue(ZoomPolicy.isFixed(1f, 1.001f));
        assertFalse(ZoomPolicy.isFixed(1f, 4f));
        assertEquals(1f, ZoomPolicy.pinch(1f, 100f, 900f, 1f, 1f), DELTA);
    }

    @Test
    public void onlyARatioThatDiffersIsARequest() {
        assertTrue("nothing was asked for yet", ZoomPolicy.differs(Float.NaN, 1f));
        assertFalse(ZoomPolicy.differs(2f, 2.001f));
        assertTrue(ZoomPolicy.differs(2f, 2.01f));
    }

    @Test
    public void theSessionRemembersTheRatioForItsLensAndBringsANewGenerationBackToIt() {
        ZoomPolicy.Memory memory = new ZoomPolicy.Memory();
        assertFalse(memory.isSet());
        assertTrue("the user never zoomed: the camera's default stays", Float.isNaN(memory.restoreWithin(1f, 8f)));

        memory.set(2.5f);
        assertTrue(memory.isSet());
        assertEquals(2.5f, memory.restoreWithin(1f, 8f), DELTA);
        assertEquals("a stream combination that allows less", 2f, memory.restoreWithin(1f, 2f), DELTA);
        assertEquals("what the user set is kept all the same", 2.5f, memory.ratio(), DELTA);

        memory.forget();
        assertFalse("the other lens starts at its own default", memory.isSet());
        assertTrue(Float.isNaN(memory.restoreWithin(1f, 8f)));
    }
}
