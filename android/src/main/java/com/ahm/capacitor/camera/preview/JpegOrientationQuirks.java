package com.ahm.capacitor.camera.preview;

import com.ahm.capacitor.camera.preview.ImageTransform.OrientationHandling;

/**
 * Cameras that are known, from a recorded observation, to ignore the orientation a capture asks
 * for: they neither turn the JPEG nor record its orientation.
 *
 * <p>For such a camera a frame that needs a half turn cannot be told, from its bytes, from one the
 * camera has turned itself (see {@link ImageTransform#resolveFrameGeometry}). The plugin learns a
 * camera's behaviour from the first frame that needs a quarter turn; this list covers cameras for
 * which that is already known, so that their very first frame is right as well. Without an entry,
 * the first pictures such a camera takes with the display in the half-turn orientation - reverse
 * landscape for a rear camera whose sensor is mounted at 90 degrees - come out upside down, until a
 * frame in another orientation has shown what the camera does.
 *
 * <p>An entry needs evidence and is as narrow as that evidence. There is one:
 *
 * <ul>
 *   <li>The Android emulator's cameras on API 24 and API 25, hardware {@code ranchu} - the name
 *       both images report. Observed on 25 and 26 November 2026 on the arm64 "default" system
 *       images of both levels:
 *       <ul>
 *         <li>with a picture file as the camera ({@code -camera-back imagefile:}): 1280x960 JPEGs
 *             without an orientation tag, in the sensor's order whatever was asked for. Taken as
 *             the first capture of a process with a frame that needs a half turn, the picture of an
 *             asymmetric scene came out upside down without this entry and upright with it;
 *         <li>with the emulator's own moving scene ({@code -camera-back emulated}): 640x480 JPEGs
 *             without an orientation tag; for a quarter turn their size is the sensor's, which
 *             proves that the request was ignored. The half turn itself cannot be checked against
 *             a scene that moves.
 *       </ul>
 *       The same emulator on API 26 records the orientation in the JPEG (tag 3 for a half turn)
 *       and needs no entry; neither do API 32 and API 36.
 * </ul>
 *
 * <p>No physical device is listed. Whether any real camera behaves this way is not known; if one
 * does, its first reverse-landscape pictures are wrong until the device has been held another way.
 */
final class JpegOrientationQuirks {

    private JpegOrientationQuirks() {}

    /**
     * @param hardware {@code android.os.Build.HARDWARE}
     * @param sdk {@code android.os.Build.VERSION.SDK_INT}
     * @return {@link OrientationHandling#IGNORES} for a listed camera, otherwise
     *         {@link OrientationHandling#UNKNOWN}
     */
    static OrientationHandling known(String hardware, int sdk) {
        // Only the hardware name the observation was made on. The older emulator name "goldfish"
        // is not listed: no picture was ever taken on such an image here.
        if ("ranchu".equals(hardware) && (sdk == 24 || sdk == 25)) {
            return OrientationHandling.IGNORES;
        }
        return OrientationHandling.UNKNOWN;
    }
}
