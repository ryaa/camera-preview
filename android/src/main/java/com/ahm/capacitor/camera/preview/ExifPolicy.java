package com.ahm.capacitor.camera.preview;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Framework-free statement of what happens to the metadata of a captured picture.
 *
 * <p>Every output is cropped to the preview rectangle and therefore re-encoded, and a re-encode
 * carries no metadata unless it is written back. In the EXIF-preserving mode
 * ({@code disableExifHeaderStripping: true}, the Android default) the plugin writes the tags below.
 * In the normalised mode it writes none, uniformly.
 *
 * <p>The tag names are the attribute names of {@code androidx.exifinterface}; they are kept here as
 * plain strings so the policy can be read and tested without an Android runtime.
 */
final class ExifPolicy {

    /** What the plugin does with a tag of the source picture. */
    enum Treatment {
        /** Copied from the source bytes when the camera supplied it. */
        COPIED,
        /** Written by the plugin with a value that describes the output, not the source. */
        REWRITTEN,
        /** Not carried over. */
        DROPPED
    }

    static final String TAG_ORIENTATION = "Orientation";
    static final String TAG_PIXEL_X_DIMENSION = "PixelXDimension";
    static final String TAG_PIXEL_Y_DIMENSION = "PixelYDimension";
    static final String TAG_IMAGE_WIDTH = "ImageWidth";
    static final String TAG_IMAGE_LENGTH = "ImageLength";

    /** Capture description: copied when present. */
    static final List<String> CAPTURE_TAGS = Collections.unmodifiableList(
        Arrays.asList(
            "Make",
            "Model",
            "DateTime",
            "DateTimeOriginal",
            "DateTimeDigitized",
            "SubSecTime",
            "SubSecTimeOriginal",
            "SubSecTimeDigitized",
            "OffsetTime",
            "OffsetTimeOriginal",
            "OffsetTimeDigitized",
            "ExposureTime",
            "FNumber",
            "PhotographicSensitivity",
            "ExposureBiasValue",
            "MeteringMode",
            "Flash",
            "FocalLength",
            "FocalLengthIn35mmFilm",
            "WhiteBalance",
            "ExposureMode",
            "SceneCaptureType",
            "DigitalZoomRatio"
        )
    );

    /** Location: copied when present. The plugin never adds location itself. */
    static final List<String> GPS_TAGS = Collections.unmodifiableList(
        Arrays.asList(
            "GPSVersionID",
            "GPSLatitudeRef",
            "GPSLatitude",
            "GPSLongitudeRef",
            "GPSLongitude",
            "GPSAltitudeRef",
            "GPSAltitude",
            "GPSTimeStamp",
            "GPSSatellites",
            "GPSStatus",
            "GPSMeasureMode",
            "GPSDOP",
            "GPSSpeedRef",
            "GPSSpeed",
            "GPSTrackRef",
            "GPSTrack",
            "GPSImgDirectionRef",
            "GPSImgDirection",
            "GPSMapDatum",
            "GPSDestLatitudeRef",
            "GPSDestLatitude",
            "GPSDestLongitudeRef",
            "GPSDestLongitude",
            "GPSDestBearingRef",
            "GPSDestBearing",
            "GPSDestDistanceRef",
            "GPSDestDistance",
            "GPSProcessingMethod",
            "GPSAreaInformation",
            "GPSDateStamp",
            "GPSDifferential",
            "GPSHPositioningError"
        )
    );

    /** Always written, describing the output. */
    static final List<String> REWRITTEN_TAGS = Collections.unmodifiableList(
        Arrays.asList(TAG_ORIENTATION, TAG_PIXEL_X_DIMENSION, TAG_PIXEL_Y_DIMENSION)
    );

    /** Rewritten only when the source carried them. */
    static final List<String> REWRITTEN_WHEN_PRESENT_TAGS = Collections.unmodifiableList(Arrays.asList(TAG_IMAGE_WIDTH, TAG_IMAGE_LENGTH));

    /**
     * Named here so the intent is explicit; anything that is neither copied nor rewritten is dropped
     * whether or not it is on this list. They describe the source's pixel grid, or belong to the
     * uncropped frame, or are opaque vendor data.
     */
    static final List<String> DROPPED_TAGS = Collections.unmodifiableList(
        Arrays.asList(
            "MakerNote",
            "SubjectArea",
            "SubjectLocation",
            "FocalPlaneXResolution",
            "FocalPlaneYResolution",
            "FocalPlaneResolutionUnit",
            "DefaultCropSize",
            "JPEGInterchangeFormat",
            "JPEGInterchangeFormatLength",
            "ThumbnailImageWidth",
            "ThumbnailImageLength",
            "Xmp"
        )
    );

    private ExifPolicy() {}

    /** @return the tags whose values are taken over from the source picture, in a fixed order */
    static List<String> copiedTags() {
        String[] all = new String[CAPTURE_TAGS.size() + GPS_TAGS.size()];
        int index = 0;
        for (String tag : CAPTURE_TAGS) {
            all[index++] = tag;
        }
        for (String tag : GPS_TAGS) {
            all[index++] = tag;
        }
        return Collections.unmodifiableList(Arrays.asList(all));
    }

    /** The single rule: anything not copied or rewritten is dropped. */
    static Treatment treatmentOf(String tag) {
        if (REWRITTEN_TAGS.contains(tag) || REWRITTEN_WHEN_PRESENT_TAGS.contains(tag)) {
            return Treatment.REWRITTEN;
        }
        if (CAPTURE_TAGS.contains(tag) || GPS_TAGS.contains(tag)) {
            return Treatment.COPIED;
        }
        return Treatment.DROPPED;
    }

    /** @return true when the mode writes an EXIF segment at all */
    static boolean writesExif(boolean exifPreserving) {
        return exifPreserving;
    }
}
