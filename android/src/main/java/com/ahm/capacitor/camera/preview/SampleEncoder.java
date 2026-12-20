package com.ahm.capacitor.camera.preview;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * Turns the pixels of a sample's source into the JPEG {@code captureSample()} returns.
 *
 * <p>The source is either a frame of the analysis stream or, in the reduced use-case set, what the
 * preview view shows. What is cut out of it and how it is turned is decided by
 * {@link ImageTransform#planSample}; this class only carries that out: one region, one turn, one
 * encode at the quality the call asked for. A sample is never scaled and carries no EXIF.
 */
final class SampleEncoder {

    private SampleEncoder() {}

    /**
     * @param pixels the source; not recycled here
     * @param plan which region of it, turned and flipped how
     * @param quality JPEG quality, 0 to 100
     * @return the JPEG bytes
     */
    static byte[] encode(Bitmap pixels, ImageTransform.Plan plan, int quality) throws IOException {
        Bitmap output = render(pixels, plan);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!output.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                throw new IOException("the sample could not be encoded");
            }
            return out.toByteArray();
        } finally {
            if (output != pixels) {
                output.recycle();
            }
        }
    }

    /** The planned region of {@code pixels}, turned upright and - when the plan says so - flipped left to right. */
    static Bitmap render(Bitmap pixels, ImageTransform.Plan plan) {
        ImageTransform.Region crop = plan.crop;
        boolean whole = crop.left == 0 && crop.top == 0 && crop.right == pixels.getWidth() && crop.bottom == pixels.getHeight();
        if (whole && plan.pixelRotationDegrees == 0 && !plan.mirror) {
            return pixels;
        }
        Matrix matrix = new Matrix();
        if (plan.pixelRotationDegrees != 0) {
            matrix.setRotate(plan.pixelRotationDegrees);
        }
        if (plan.mirror) {
            // Applied after the turn: it flips the upright picture.
            matrix.postScale(-1f, 1f);
        }
        // Cuts the region out and transforms it in one step; where the turned region ends up
        // relative to the origin is taken care of by the platform.
        return Bitmap.createBitmap(pixels, crop.left, crop.top, crop.width(), crop.height(), matrix, false);
    }

    static String toBase64(byte[] bytes) {
        return Base64.encodeToString(bytes, Base64.NO_WRAP);
    }
}
