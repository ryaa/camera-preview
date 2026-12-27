package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.ahm.capacitor.camera.preview.BindLadder.Configuration;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** The two-step ladder of use-case sets, with a binder that fails on demand (BND-U01, BND-U02). */
public class BindLadderTest {

    private final List<String> events = new ArrayList<>();

    private BindLadder.Binder failing(final Configuration... failures) {
        return (configuration) -> {
            events.add("bind " + configuration);
            for (Configuration failure : failures) {
                if (failure == configuration) {
                    throw new IllegalArgumentException("No supported surface combination is found (" + configuration + ")");
                }
            }
        };
    }

    private final BindLadder.FallbackListener listener = (from, to, reason) -> events.add("fallback " + from + "->" + to + ": " + reason);

    @Test
    public void thePreferredSetIsBoundAndNothingElseIsTried() {
        BindLadder.Result result = BindLadder.bind(failing(), listener);

        assertEquals(Configuration.I0, result.bound);
        assertFalse(result.usedFallback());
        assertNull(result.fallbackReason);
        assertNull(result.failure);
        assertEquals(1, events.size());
        assertEquals("bind I0", events.get(0));
    }

    /** BND-U01 */
    @Test
    public void whenThePreferredSetThrowsTheReducedSetIsBoundAndTheFallbackIsAnnouncedInBetween() {
        BindLadder.Result result = BindLadder.bind(failing(Configuration.I0), listener);

        assertEquals(Configuration.I1, result.bound);
        assertTrue(result.usedFallback());
        assertEquals("IllegalArgumentException: No supported surface combination is found (I0)", result.fallbackReason);
        assertNull(result.failure);
        assertEquals(3, events.size());
        assertEquals("bind I0", events.get(0));
        // The listener runs before the second attempt: that is where the new generation begins and
        // a waiting start or flip is moved to it.
        assertEquals("fallback I0->I1: IllegalArgumentException: No supported surface combination is found (I0)", events.get(1));
        assertEquals("bind I1", events.get(2));
    }

    /** BND-U02 */
    @Test
    public void whenTheReducedSetThrowsTooTheResultCarriesItsReasonAndNothingIsRetried() {
        BindLadder.Result result = BindLadder.bind(failing(Configuration.I0, Configuration.I1), listener);

        assertFalse(result.isBound());
        assertNull(result.bound);
        assertEquals("IllegalArgumentException: No supported surface combination is found (I1)", result.failure);
        assertEquals("IllegalArgumentException: No supported surface combination is found (I0)", result.fallbackReason);
        assertEquals("exactly two attempts", 3, events.size());
    }

    /** BND-U03, the binding side: a generation that replaces one with a dead analysis stream. */
    @Test
    public void aLadderStartedAtTheReducedSetBindsOnlyThatAndAnnouncesNoFallback() {
        BindLadder.Result result = BindLadder.bind(Configuration.I1, failing(), listener);

        assertEquals(Configuration.I1, result.bound);
        assertFalse("nothing was given up in this bind", result.usedFallback());
        assertNull(result.fallbackReason);
        assertNull(result.failure);
        assertEquals("the preferred set is not tried again", 1, events.size());
        assertEquals("bind I1", events.get(0));
    }

    @Test
    public void aLadderStartedAtTheReducedSetFailsWithItsReasonWhenThatSetThrows() {
        BindLadder.Result result = BindLadder.bind(Configuration.I1, failing(Configuration.I1), listener);

        assertFalse(result.isBound());
        assertEquals("IllegalArgumentException: No supported surface combination is found (I1)", result.failure);
        assertNull(result.fallbackReason);
        assertEquals("one attempt, no retry with the set that has a dead stream", 1, events.size());
    }

    @Test
    public void aLadderStartedAtThePreferredSetIsTheLadderAsBefore() {
        BindLadder.Result result = BindLadder.bind(Configuration.I0, failing(Configuration.I0), listener);

        assertEquals(Configuration.I1, result.bound);
        assertTrue(result.usedFallback());
        assertEquals(3, events.size());
    }

    /** The ladder of a recording: all three use cases, then without the still one. */
    @Test
    public void theRecordingLadderBindsAllThreeUseCasesWhenItCan() {
        BindLadder.Result result = BindLadder.bind(Configuration.R0, failing(), listener);

        assertEquals(Configuration.R0, result.bound);
        assertFalse(result.usedFallback());
        assertEquals(1, events.size());
        assertEquals("bind R0", events.get(0));
    }

    @Test
    public void theRecordingLadderFallsBackToPreviewAndVideoAndAnnouncesItInBetween() {
        BindLadder.Result result = BindLadder.bind(Configuration.R0, failing(Configuration.R0), listener);

        assertEquals(Configuration.R1, result.bound);
        assertTrue(result.usedFallback());
        assertEquals(3, events.size());
        assertEquals("bind R0", events.get(0));
        assertEquals("fallback R0->R1: IllegalArgumentException: No supported surface combination is found (R0)", events.get(1));
        assertEquals("bind R1", events.get(2));
    }

    @Test
    public void whenNeitherRecordingSetCanBeBoundTheResultCarriesTheLastReasonAndNoIdleSetIsTried() {
        BindLadder.Result result = BindLadder.bind(Configuration.R0, failing(Configuration.R0, Configuration.R1), listener);

        assertFalse(result.isBound());
        assertFalse("a ladder that bound nothing used no fallback", result.usedFallback());
        assertEquals("IllegalArgumentException: No supported surface combination is found (R1)", result.failure);
        assertEquals("IllegalArgumentException: No supported surface combination is found (R0)", result.fallbackReason);
        assertEquals("exactly two attempts, both of the recording ladder", 3, events.size());
        assertEquals("bind R1", events.get(2));
    }

    @Test
    public void eachLadderHasOneReducedStepAndTheTwoDoNotMix() {
        assertEquals(Configuration.I1, Configuration.I0.reduced());
        assertNull(Configuration.I1.reduced());
        assertEquals(Configuration.R1, Configuration.R0.reduced());
        assertNull(Configuration.R1.reduced());
        assertFalse(Configuration.I0.isRecording());
        assertFalse(Configuration.I1.isRecording());
        assertTrue(Configuration.R0.isRecording());
        assertTrue(Configuration.R1.isRecording());
    }

    @Test
    public void aCheckedOrAnUncheckedExceptionOfTheBinderIsTreatedTheSame() {
        BindLadder.Result result = BindLadder.bind(
            (configuration) -> {
                if (configuration == Configuration.I0) {
                    throw new java.util.concurrent.ExecutionException("camera provider failed", null);
                }
            },
            null
        );

        assertEquals("a listener is optional", Configuration.I1, result.bound);
        assertEquals("ExecutionException: camera provider failed", result.fallbackReason);
    }
}
