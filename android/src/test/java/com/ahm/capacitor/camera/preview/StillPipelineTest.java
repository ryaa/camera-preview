package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

/**
 * One capture, one outcome - and nothing left on disk unless a value was handed to a capture that
 * was still active. The processing steps are a seam here (SIZE-E08 and the pure half of META-I01 to
 * META-I04).
 */
public class StillPipelineTest {

    private static class FakeSteps implements StillPipeline.Steps {

        private final String value;
        private final Throwable failure;
        int produced = 0;
        int discarded = 0;

        FakeSteps(String value, Throwable failure) {
            this.value = value;
            this.failure = failure;
        }

        @Override
        public String produce() throws Exception {
            produced++;
            if (failure instanceof Error) {
                throw (Error) failure;
            }
            if (failure instanceof Exception) {
                throw (Exception) failure;
            }
            return value;
        }

        @Override
        public void discard() {
            discarded++;
        }
    }

    private static final StillPipeline.ActiveCheck ACTIVE = () -> true;

    @Test
    public void aProducedValueIsTheOutcomeAndNothingIsDiscarded() {
        FakeSteps steps = new FakeSteps("/data/cache/cpcp_capture_1a2b3c4d.jpg", null);

        StillPipeline.Outcome outcome = StillPipeline.run(steps, ACTIVE);

        assertTrue(outcome.isSuccess());
        assertEquals("/data/cache/cpcp_capture_1a2b3c4d.jpg", outcome.value);
        assertNull(outcome.error);
        assertFalse(outcome.aborted);
        assertEquals(0, steps.discarded);
    }

    /** SIZE-E08 */
    @Test
    public void runningOutOfMemoryRejectsWithTheMemoryMessageOnceAndLeavesNoFile() {
        FakeSteps steps = new FakeSteps(null, new OutOfMemoryError("Failed to allocate a 33177612 byte allocation"));

        StillPipeline.Outcome outcome = StillPipeline.run(steps, ACTIVE);

        assertEquals("Picture too large (memory)", outcome.error);
        assertNull("never a silently smaller picture", outcome.value);
        assertFalse(outcome.aborted);
        assertEquals("produced once", 1, steps.produced);
        assertEquals("cleaned up once", 1, steps.discarded);
    }

    @Test
    public void aFailedWriteRejectsWithItsReasonAndLeavesNoPartialFile() {
        FakeSteps steps = new FakeSteps(null, new IOException("write failed: ENOSPC (No space left on device)"));

        StillPipeline.Outcome outcome = StillPipeline.run(steps, ACTIVE);

        assertEquals("failed to take picture: IOException: write failed: ENOSPC (No space left on device)", outcome.error);
        assertEquals(1, steps.discarded);
    }

    @Test
    public void aFailedMetadataWriteRejectsInsteadOfReturningAPictureWithoutItsOrientation() {
        FakeSteps steps = new FakeSteps(null, new StillPipeline.MetadataWriteException(new IOException("saveAttributes failed")));

        StillPipeline.Outcome outcome = StillPipeline.run(steps, ACTIVE);

        assertEquals("failed to take picture: could not write image metadata", outcome.error);
        assertNull(outcome.value);
        assertEquals(1, steps.discarded);
    }

    @Test
    public void anyOtherExceptionRejectsWithTheSamePrefix() {
        FakeSteps steps = new FakeSteps(null, new IllegalStateException("decoder returned null"));

        assertEquals("failed to take picture: IllegalStateException: decoder returned null", StillPipeline.run(steps, ACTIVE).error);
        assertEquals(1, steps.discarded);
    }

    @Test
    public void aCaptureAbortedBeforeProcessingDoesNoWork() {
        FakeSteps steps = new FakeSteps("data", null);

        StillPipeline.Outcome outcome = StillPipeline.run(steps, () -> false);

        assertTrue(outcome.aborted);
        assertNull(outcome.value);
        assertNull(outcome.error);
        assertEquals("nothing was decoded or written", 0, steps.produced);
        assertEquals(0, steps.discarded);
    }

    @Test
    public void aCaptureAbortedWhileProcessingDiscardsEvenAResultFile() {
        final AtomicBoolean active = new AtomicBoolean(true);
        FakeSteps steps = new FakeSteps("/data/cache/cpcp_capture_deadbeef.jpg", null) {
            @Override
            public String produce() throws Exception {
                String value = super.produce();
                // stop() arrives while the picture is being written
                active.set(false);
                return value;
            }
        };

        StillPipeline.Outcome outcome = StillPipeline.run(steps, active::get);

        assertTrue(outcome.aborted);
        assertNull("nobody receives the path", outcome.value);
        assertNull("and nothing is rejected a second time", outcome.error);
        assertEquals(1, steps.discarded);
    }

    @Test
    public void stepsThatProduceNothingAreAFailureNotASuccess() {
        FakeSteps steps = new FakeSteps(null, null);

        StillPipeline.Outcome outcome = StillPipeline.run(steps, ACTIVE);

        assertFalse(outcome.isSuccess());
        assertEquals("failed to take picture: no picture was produced", outcome.error);
        assertEquals(1, steps.discarded);
    }
}
