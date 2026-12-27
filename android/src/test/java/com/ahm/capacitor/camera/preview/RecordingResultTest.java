package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import androidx.camera.video.AudioStats;
import androidx.camera.video.VideoRecordEvent;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * How the end of a recording is read (REC-U08): which {@code Finalize} codes are a video, which
 * are one only with a file that has something in it, and which never are.
 */
public class RecordingResultTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private File fileOf(int bytes) throws IOException {
        File file = folder.newFile();
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(new byte[bytes]);
        }
        return file;
    }

    /** A recording that ended with this code and left this file; its audio, if it was to have any, is fine. */
    private static RecordingController.Outcome classify(int error, File file) {
        return RecordingResult.classify(error, true, RecordingResult.AUDIO_STATE_ACTIVE, file == null ? null : new OutputOf(file));
    }

    /** A file as a recording's output, without a store: what it is worth is asked, nothing is reserved. */
    private static final class OutputOf implements RecordingController.Output {

        private final File file;

        OutputOf(File file) {
            this.file = file;
        }

        @Override
        public File file() {
            return file;
        }

        @Override
        public boolean complete() {
            return RecordingResult.isUsable(file);
        }

        @Override
        public boolean isIntact() {
            return RecordingResult.isUsable(file);
        }

        @Override
        public String discard() {
            throw new AssertionError("classifying a recording deletes nothing");
        }

        @Override
        public void release() {
            throw new AssertionError("classifying a recording lets go of nothing");
        }
    }

    /** The codes repeated in the framework-free class are the library's, by value and by name. */
    @Test
    public void theCodesAreTheLibrarys() {
        assertEquals(VideoRecordEvent.Finalize.ERROR_NONE, RecordingResult.ERROR_NONE);
        assertEquals(VideoRecordEvent.Finalize.ERROR_UNKNOWN, RecordingResult.ERROR_UNKNOWN);
        assertEquals(VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED, RecordingResult.ERROR_FILE_SIZE_LIMIT_REACHED);
        assertEquals(VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE, RecordingResult.ERROR_INSUFFICIENT_STORAGE);
        assertEquals(VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE, RecordingResult.ERROR_SOURCE_INACTIVE);
        assertEquals(VideoRecordEvent.Finalize.ERROR_INVALID_OUTPUT_OPTIONS, RecordingResult.ERROR_INVALID_OUTPUT_OPTIONS);
        assertEquals(VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED, RecordingResult.ERROR_ENCODING_FAILED);
        assertEquals(VideoRecordEvent.Finalize.ERROR_RECORDER_ERROR, RecordingResult.ERROR_RECORDER_ERROR);
        assertEquals(VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA, RecordingResult.ERROR_NO_VALID_DATA);
        assertEquals(VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED, RecordingResult.ERROR_DURATION_LIMIT_REACHED);
        assertEquals(VideoRecordEvent.Finalize.ERROR_RECORDING_GARBAGE_COLLECTED, RecordingResult.ERROR_RECORDING_GARBAGE_COLLECTED);

        assertEquals(AudioStats.AUDIO_STATE_ACTIVE, RecordingResult.AUDIO_STATE_ACTIVE);
        assertEquals(AudioStats.AUDIO_STATE_DISABLED, RecordingResult.AUDIO_STATE_DISABLED);
        assertEquals(AudioStats.AUDIO_STATE_SOURCE_SILENCED, RecordingResult.AUDIO_STATE_SOURCE_SILENCED);
        assertEquals(AudioStats.AUDIO_STATE_ENCODER_ERROR, RecordingResult.AUDIO_STATE_ENCODER_ERROR);
        assertEquals(AudioStats.AUDIO_STATE_SOURCE_ERROR, RecordingResult.AUDIO_STATE_SOURCE_ERROR);
        assertEquals(AudioStats.AUDIO_STATE_MUTED, RecordingResult.AUDIO_STATE_MUTED);

        assertEquals("ERROR_NONE", RecordingResult.nameOf(VideoRecordEvent.Finalize.ERROR_NONE));
        assertEquals("ERROR_SOURCE_INACTIVE", RecordingResult.nameOf(VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE));
        assertEquals("ERROR_DURATION_LIMIT_REACHED", RecordingResult.nameOf(VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED));
        assertEquals(
            "ERROR_RECORDING_GARBAGE_COLLECTED",
            RecordingResult.nameOf(VideoRecordEvent.Finalize.ERROR_RECORDING_GARBAGE_COLLECTED)
        );
        assertEquals("a code this build does not know is named by its number", "error 11", RecordingResult.nameOf(11));
        assertEquals("error -1", RecordingResult.nameOf(-1));
    }

    @Test
    public void noErrorAndTheTwoLimits_areAVideoWhenTheFileHasSomethingInIt() throws IOException {
        int[] codes = {
            RecordingResult.ERROR_NONE,
            RecordingResult.ERROR_DURATION_LIMIT_REACHED,
            RecordingResult.ERROR_FILE_SIZE_LIMIT_REACHED
        };
        for (int code : codes) {
            File file = fileOf(1);
            RecordingController.Outcome outcome = classify(code, file);
            assertTrue(RecordingResult.nameOf(code), outcome.isSuccess());
            assertEquals("the raw absolute path", file.getAbsolutePath(), outcome.path);
            assertNull(outcome.error);

            assertEquals(RecordingResult.ERROR_NO_OUTPUT, classify(code, fileOf(0)).error);
            assertEquals(RecordingResult.ERROR_NO_OUTPUT, classify(code, new File(folder.getRoot(), "missing.mp4")).error);
            assertEquals(RecordingResult.ERROR_NO_OUTPUT, classify(code, null).error);
            assertEquals("a directory is not a video", RecordingResult.ERROR_NO_OUTPUT, classify(code, folder.getRoot()).error);
        }
    }

    @Test
    public void aLostCameraAndFullStorage_areAVideoOnlyWithAFile() throws IOException {
        int[] codes = { RecordingResult.ERROR_SOURCE_INACTIVE, RecordingResult.ERROR_INSUFFICIENT_STORAGE };
        for (int code : codes) {
            assertTrue(classify(code, fileOf(20)).isSuccess());
            String message = "video recording failed: " + RecordingResult.nameOf(code);
            assertEquals(message, classify(code, fileOf(0)).error);
            assertEquals(message, classify(code, new File(folder.getRoot(), "missing.mp4")).error);
        }
    }

    @Test
    public void everyOtherCode_isAnErrorWhateverWasWritten() throws IOException {
        int[] codes = {
            RecordingResult.ERROR_UNKNOWN,
            RecordingResult.ERROR_RECORDER_ERROR,
            RecordingResult.ERROR_ENCODING_FAILED,
            RecordingResult.ERROR_NO_VALID_DATA,
            RecordingResult.ERROR_INVALID_OUTPUT_OPTIONS,
            RecordingResult.ERROR_RECORDING_GARBAGE_COLLECTED,
            42
        };
        for (int code : codes) {
            RecordingController.Outcome outcome = classify(code, fileOf(5000));
            assertFalse(RecordingResult.nameOf(code), outcome.isSuccess());
            assertEquals("video recording failed: " + RecordingResult.nameOf(code), outcome.error);
        }
    }

    @Test
    public void everyCodeOfTheLibraryIsClassified_andOnlyFiveCanBeAVideo() throws IOException {
        int videos = 0;
        for (int code = 0; code <= 10; code++) {
            if (classify(code, fileOf(1)).isSuccess()) {
                videos++;
            }
            assertFalse("no code is a video without a file: " + RecordingResult.nameOf(code), classify(code, null).isSuccess());
        }
        assertEquals(5, videos);
    }

    /**
     * A recorder whose audio fails goes on with the picture and ends without an error. Whether that
     * is the video that was asked for depends on whether audio was.
     */
    @Test
    public void audioThatWasAskedForAndLost_isAnError_whateverElseTheRecorderSays() throws IOException {
        int[] videoCodes = {
            RecordingResult.ERROR_NONE,
            RecordingResult.ERROR_DURATION_LIMIT_REACHED,
            RecordingResult.ERROR_FILE_SIZE_LIMIT_REACHED,
            RecordingResult.ERROR_SOURCE_INACTIVE,
            RecordingResult.ERROR_INSUFFICIENT_STORAGE
        };
        Object[][] lost = {
            { RecordingResult.AUDIO_STATE_DISABLED, "AUDIO_STATE_DISABLED" },
            { RecordingResult.AUDIO_STATE_ENCODER_ERROR, "AUDIO_STATE_ENCODER_ERROR" },
            { RecordingResult.AUDIO_STATE_SOURCE_ERROR, "AUDIO_STATE_SOURCE_ERROR" }
        };
        for (int code : videoCodes) {
            for (Object[] each : lost) {
                int state = (int) each[0];
                RecordingController.Outcome outcome = RecordingResult.classify(code, true, state, new OutputOf(fileOf(20)));
                assertFalse(outcome.isSuccess());
                assertEquals("video recording failed: the audio that was asked for was not recorded: " + each[1], outcome.error);
                assertTrue(
                    "a recording that was to be silent is what it was to be",
                    RecordingResult.classify(code, false, state, new OutputOf(fileOf(20))).isSuccess()
                );
            }
            for (int state : new int[] {
                RecordingResult.AUDIO_STATE_ACTIVE,
                RecordingResult.AUDIO_STATE_SOURCE_SILENCED,
                RecordingResult.AUDIO_STATE_MUTED,
                42
            }) {
                assertTrue(
                    RecordingResult.nameOfAudioState(state) + " has an audio track, whatever is on it",
                    RecordingResult.classify(code, true, state, new OutputOf(fileOf(20))).isSuccess()
                );
            }
        }
        assertEquals("audio state 42", RecordingResult.nameOfAudioState(42));
        assertEquals("audio state -1", RecordingResult.nameOfAudioState(-1));
    }

    @Test
    public void aRecordingThatFailed_orLeftNoFile_saysSo_andNotThatItsAudioIsMissing() throws IOException {
        int lost = RecordingResult.AUDIO_STATE_SOURCE_ERROR;
        assertEquals(
            "video recording failed: ERROR_ENCODING_FAILED",
            RecordingResult.classify(RecordingResult.ERROR_ENCODING_FAILED, true, lost, new OutputOf(fileOf(20))).error
        );
        assertEquals(
            RecordingResult.ERROR_NO_OUTPUT,
            RecordingResult.classify(RecordingResult.ERROR_NONE, true, lost, new OutputOf(fileOf(0))).error
        );
        assertEquals(
            "video recording failed: ERROR_SOURCE_INACTIVE",
            RecordingResult.classify(RecordingResult.ERROR_SOURCE_INACTIVE, true, lost, new OutputOf(fileOf(0))).error
        );
    }
}
