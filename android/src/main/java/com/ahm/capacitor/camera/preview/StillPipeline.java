package com.ahm.capacitor.camera.preview;

/**
 * Framework-free driver around the processing of one captured picture.
 *
 * <p>The processing itself - decode, crop, transform, encode, write, tag, read back - needs the
 * Android runtime and is supplied as {@link Steps}. This class owns what must hold whatever those
 * steps do:
 *
 * <ul>
 *   <li>one capture has exactly one outcome: a value, an error message, or "aborted";
 *   <li>running out of memory rejects with the message the plugin has always used and never returns
 *       a silently smaller picture;
 *   <li>a failure to write the metadata rejects instead of returning a picture without its
 *       orientation tag, which would display rotated;
 *   <li>whenever the outcome is not a value handed to a capture that is still active, everything
 *       the steps left on disk is discarded - also when the destination was the result file.
 * </ul>
 */
final class StillPipeline {

    static final String ERROR_OUT_OF_MEMORY = "Picture too large (memory)";
    static final String ERROR_PREFIX = "failed to take picture: ";
    static final String ERROR_METADATA = ERROR_PREFIX + "could not write image metadata";
    /** The stored picture is not there, at the moment of its delivery, as it was finished. */
    static final String ERROR_FILE_CHANGED = ERROR_PREFIX + "the picture file was removed or changed before it was delivered";

    /** Thrown by the steps when the picture was written but its metadata could not be. */
    static final class MetadataWriteException extends Exception {

        MetadataWriteException(Throwable cause) {
            super("could not write image metadata", cause);
        }
    }

    /** The Android side of the work. */
    interface Steps {
        /** @return the value to resolve the call with: base64 data, or the path of the result file */
        String produce() throws Exception;

        /** Removes every file {@link #produce()} created, temporary or final. Must not throw. */
        void discard();
    }

    /** Whether the capture this picture belongs to is still waiting for it. */
    interface ActiveCheck {
        boolean isActive();
    }

    static final class Outcome {

        /** The value to resolve with; null unless the outcome is a success. */
        final String value;
        /** The message to reject with; null unless the outcome is a failure. */
        final String error;
        /** True when the capture was no longer active: nothing is to be settled. */
        final boolean aborted;

        private Outcome(String value, String error, boolean aborted) {
            this.value = value;
            this.error = error;
            this.aborted = aborted;
        }

        boolean isSuccess() {
            return value != null;
        }

        @Override
        public String toString() {
            if (aborted) {
                return "Outcome{aborted}";
            }
            return value != null ? "Outcome{value of " + value.length() + " characters}" : "Outcome{error=" + error + "}";
        }
    }

    private StillPipeline() {}

    static Outcome run(Steps steps, ActiveCheck active) {
        if (!active.isActive()) {
            return new Outcome(null, null, true);
        }

        String value;
        try {
            value = steps.produce();
        } catch (OutOfMemoryError error) {
            steps.discard();
            return new Outcome(null, ERROR_OUT_OF_MEMORY, false);
        } catch (MetadataWriteException exception) {
            steps.discard();
            return new Outcome(null, ERROR_METADATA, false);
        } catch (Exception exception) {
            steps.discard();
            return new Outcome(null, ERROR_PREFIX + CaptureCoordinator.describe(exception), false);
        }

        if (value == null) {
            steps.discard();
            return new Outcome(null, ERROR_PREFIX + "no picture was produced", false);
        }
        if (!active.isActive()) {
            // The capture was aborted while the picture was being processed. Nobody will receive
            // the value, so a result file must not be left behind either.
            steps.discard();
            return new Outcome(null, null, true);
        }
        return new Outcome(value, null, false);
    }
}
