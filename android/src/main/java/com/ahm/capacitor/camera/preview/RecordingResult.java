package com.ahm.capacitor.camera.preview;

import java.io.File;

/**
 * Framework-free reading of how a recording ended: the error code of the recorder's
 * {@code Finalize} event, the file it left and - when audio was asked for - the state the audio
 * was in decide whether there is a video.
 *
 * <p>The codes are those of {@code androidx.camera.video.VideoRecordEvent.Finalize} and
 * {@code androidx.camera.video.AudioStats}; they are repeated here so that this class, and the
 * controller that uses it, need no camera to be tested. A unit test compares them with the
 * library's.
 *
 * <ul>
 *   <li>No error, and the two limits - of duration and of size - end a recording that is a video.
 *   <li>A camera that went away, and storage that ran out, end one that is a video when there is a
 *       file with something in it, and an error when there is not.
 *   <li>Every other code is an error, whatever was written.
 *   <li>A recorder goes on with the picture alone when its audio source or its audio encoder fails,
 *       and ends such a recording without an error. A recording that was asked for with audio is
 *       no video then: it is never handed out as if nothing had happened. That the system silenced
 *       the microphone for a while - for a call, or for another app - or that nothing was to be
 *       heard is not a failure of the recording.
 * </ul>
 *
 * "A file with something in it" is all that can be known here: that it plays is for a test to show.
 */
final class RecordingResult {

    static final int ERROR_NONE = 0;
    static final int ERROR_UNKNOWN = 1;
    static final int ERROR_FILE_SIZE_LIMIT_REACHED = 2;
    static final int ERROR_INSUFFICIENT_STORAGE = 3;
    static final int ERROR_SOURCE_INACTIVE = 4;
    static final int ERROR_INVALID_OUTPUT_OPTIONS = 5;
    static final int ERROR_ENCODING_FAILED = 6;
    static final int ERROR_RECORDER_ERROR = 7;
    static final int ERROR_NO_VALID_DATA = 8;
    static final int ERROR_DURATION_LIMIT_REACHED = 9;
    static final int ERROR_RECORDING_GARBAGE_COLLECTED = 10;

    static final int AUDIO_STATE_ACTIVE = 0;
    static final int AUDIO_STATE_DISABLED = 1;
    static final int AUDIO_STATE_SOURCE_SILENCED = 2;
    static final int AUDIO_STATE_ENCODER_ERROR = 3;
    static final int AUDIO_STATE_SOURCE_ERROR = 4;
    static final int AUDIO_STATE_MUTED = 5;

    static final String ERROR_FAILED_PREFIX = "video recording failed: ";
    static final String ERROR_NO_OUTPUT = ERROR_FAILED_PREFIX + "the output file is missing or empty";
    /** Followed by the name of the audio state. */
    static final String ERROR_AUDIO_PREFIX = ERROR_FAILED_PREFIX + "the audio that was asked for was not recorded: ";

    private static final String[] NAMES = {
        "ERROR_NONE",
        "ERROR_UNKNOWN",
        "ERROR_FILE_SIZE_LIMIT_REACHED",
        "ERROR_INSUFFICIENT_STORAGE",
        "ERROR_SOURCE_INACTIVE",
        "ERROR_INVALID_OUTPUT_OPTIONS",
        "ERROR_ENCODING_FAILED",
        "ERROR_RECORDER_ERROR",
        "ERROR_NO_VALID_DATA",
        "ERROR_DURATION_LIMIT_REACHED",
        "ERROR_RECORDING_GARBAGE_COLLECTED"
    };

    private static final String[] AUDIO_STATE_NAMES = {
        "AUDIO_STATE_ACTIVE",
        "AUDIO_STATE_DISABLED",
        "AUDIO_STATE_SOURCE_SILENCED",
        "AUDIO_STATE_ENCODER_ERROR",
        "AUDIO_STATE_SOURCE_ERROR",
        "AUDIO_STATE_MUTED"
    };

    private RecordingResult() {}

    /** @return the constant's name, or {@code error <code>} for a code this build does not know */
    static String nameOf(int error) {
        return error >= 0 && error < NAMES.length ? NAMES[error] : "error " + error;
    }

    /** @return the constant's name, or {@code audio state <state>} for a state this build does not know */
    static String nameOfAudioState(int state) {
        return state >= 0 && state < AUDIO_STATE_NAMES.length ? AUDIO_STATE_NAMES[state] : "audio state " + state;
    }

    /**
     * @param state the state of the audio when the recording ended
     * @return true when a recording that was to have audio went on, or began, without it. A silenced
     *         source and a muted recording are not among these states: their track is there
     */
    static boolean isAudioLost(int state) {
        return state == AUDIO_STATE_DISABLED || state == AUDIO_STATE_ENCODER_ERROR || state == AUDIO_STATE_SOURCE_ERROR;
    }

    /** @return true when {@code file} exists, is a file and is not empty */
    static boolean isUsable(File file) {
        return file != null && file.isFile() && file.length() > 0L;
    }

    /**
     * @param error the error code of the {@code Finalize} event
     * @param audioRequested whether the recording was started with audio
     * @param audioState the audio state of the event's statistics; without a meaning when no audio
     *        was asked for
     * @param output the file the recording was to write
     * @return the video, otherwise the message its {@code stopRecordVideo()} is rejected with
     */
    static RecordingController.Outcome classify(int error, boolean audioRequested, int audioState, RecordingController.Output output) {
        String withoutFile;
        switch (error) {
            case ERROR_NONE:
            case ERROR_DURATION_LIMIT_REACHED:
            case ERROR_FILE_SIZE_LIMIT_REACHED:
                withoutFile = ERROR_NO_OUTPUT;
                break;
            case ERROR_SOURCE_INACTIVE:
            case ERROR_INSUFFICIENT_STORAGE:
                withoutFile = ERROR_FAILED_PREFIX + nameOf(error);
                break;
            default:
                return RecordingController.Outcome.failure(ERROR_FAILED_PREFIX + nameOf(error));
        }
        if (output == null || !output.complete()) {
            return RecordingController.Outcome.failure(withoutFile);
        }
        if (audioRequested && isAudioLost(audioState)) {
            return RecordingController.Outcome.failure(ERROR_AUDIO_PREFIX + nameOfAudioState(audioState));
        }
        return RecordingController.Outcome.success(output);
    }
}
