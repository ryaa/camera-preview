package com.ahm.capacitor.camera.preview;

/**
 * Framework-free reading of the arguments of {@code capture()}.
 *
 * <p>{@code quality} is the JPEG quality of the one encode the plugin performs for every output. It
 * defaults to {@link #DEFAULT_QUALITY} when omitted; every integer from 0 to 100 is valid and is
 * passed to the encoder unchanged; anything outside that range is refused with one stable message
 * before any camera work. Nothing is clamped. (A non-integer value never reaches this class: the
 * bridge reads it as omitted, as it always has.)
 *
 * <p>{@code width} and {@code height} are kept as given; {@link StillSizePolicy} decides what they
 * mean.
 */
final class StillCaptureOptions {

    static final int DEFAULT_QUALITY = 85;
    static final int MIN_QUALITY = 0;
    static final int MAX_QUALITY = 100;

    static final String ERROR_QUALITY_OUT_OF_RANGE = "quality must be between 0 and 100";

    final int quality;
    final int width;
    final int height;

    private StillCaptureOptions(int quality, int width, int height) {
        this.quality = quality;
        this.width = width;
        this.height = height;
    }

    /**
     * @param quality the value read from the call, or null when it was omitted
     * @param width the value read from the call, or null when it was omitted
     * @param height the value read from the call, or null when it was omitted
     * @return the options; call {@link #validate()} before using them
     */
    static StillCaptureOptions of(Integer quality, Integer width, Integer height) {
        return new StillCaptureOptions(quality == null ? DEFAULT_QUALITY : quality, width == null ? 0 : width, height == null ? 0 : height);
    }

    /** @return null when the options are acceptable, otherwise the message to reject the call with */
    String validate() {
        if (quality < MIN_QUALITY || quality > MAX_QUALITY) {
            return ERROR_QUALITY_OUT_OF_RANGE;
        }
        return null;
    }

    @Override
    public String toString() {
        return "StillCaptureOptions{quality=" + quality + ", width=" + width + ", height=" + height + "}";
    }
}
