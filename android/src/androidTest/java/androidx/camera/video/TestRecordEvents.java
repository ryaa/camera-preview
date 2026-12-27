package androidx.camera.video;

/**
 * The last report of a recorder with another word about its audio. CameraX makes these events in
 * its own package only, and a microphone that breaks off while it records cannot be had from an
 * emulator; everything else of the report is what the recorder said.
 */
public final class TestRecordEvents {

    private TestRecordEvents() {}

    /**
     * @param error the error the report carries, {@code Finalize.ERROR_NONE} for none
     * @param audioState one of the states of {@link AudioStats}
     * @return {@code real} with that error and that state
     */
    public static VideoRecordEvent.Finalize finalizeWith(VideoRecordEvent.Finalize real, int error, int audioState) {
        RecordingStats stats = real.getRecordingStats();
        AudioStats audio = stats.getAudioStats();
        boolean broken = audioState == AudioStats.AUDIO_STATE_ENCODER_ERROR || audioState == AudioStats.AUDIO_STATE_SOURCE_ERROR;
        RecordingStats changed = RecordingStats.of(
            stats.getRecordedDurationNanos(),
            stats.getNumBytesRecorded(),
            AudioStats.of(
                audioState,
                broken ? new IllegalStateException("the audio of this test broke off") : null,
                audio.getAudioAmplitudeInternal(),
                audio.getAudioBytesRecorded()
            )
        );
        return error == VideoRecordEvent.Finalize.ERROR_NONE
            ? VideoRecordEvent.finalize(real.getOutputOptions(), changed, real.getOutputResults())
            : VideoRecordEvent.finalizeWithError(
                  real.getOutputOptions(),
                  changed,
                  real.getOutputResults(),
                  error,
                  new IllegalStateException("the recorder of this test failed")
              );
    }
}
