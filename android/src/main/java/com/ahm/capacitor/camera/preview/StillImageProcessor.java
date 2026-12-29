package com.ahm.capacitor.camera.preview;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Debug;
import android.os.SystemClock;
import android.util.Base64;
import androidx.exifinterface.media.ExifInterface;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Turns the JPEG a capture delivered into the picture {@code capture()} returns.
 *
 * <p>The camera delivers the whole frame of the still stream. The preview shows only the part of it
 * that fills the preview rectangle, and CameraX does not cut an in-memory capture down to that part;
 * it only reports the rectangle. This class therefore does, for every output and in one place:
 *
 * <ol>
 *   <li>decode only the visible region, sub-sampled when the output is smaller
 *       ({@link BitmapRegionDecoder}; the full frame is never turned into a bitmap);
 *   <li>scale, and - for normalised output - rotate upright and mirror a front-camera picture;
 *   <li>encode once, with the quality the caller asked for;
 *   <li>for EXIF-preserving output, write the metadata of {@link ExifPolicy} into the file.
 * </ol>
 *
 * <p>What the numbers are is decided by the pure classes {@link ImageTransform} and
 * {@link StillSizePolicy}; this class only carries them out. It is used from the single still
 * executor and holds no camera object.
 *
 * <p><b>Files.</b> A result file is named {@code cpcp_capture_<8 hex>.jpg}, as before. The
 * EXIF-preserving path has to write a file even for a base64 result, because the metadata can only
 * be saved to a file; that one is named {@code cpcp_tmp_<id>.jpg} and is deleted as soon as it has
 * been read. A name is reserved before it is written to - the file is created only if no file of that
 * name exists - so a job can never overwrite, and its clean-up can never delete, a picture that was
 * returned earlier.
 *
 * <p><b>Ownership of a file ends exactly once.</b> A job owns the one file it created from the
 * reservation until one of two things happens: the result is delivered and the file becomes the
 * caller's ({@link Job#handOver()}, which looks at the file once more), or the job removes the file. After either, the job has no file:
 * whatever it is asked to do later - a second discard, a late clean-up - touches nothing, even if
 * another capture has taken the same name in the meantime. Cancelling a job ({@link Job#discard()})
 * is not the same as giving the name up: while the job's thread may still be writing, the file stays
 * where it is and the name stays taken, and the job's own thread removes it at its next step. The
 * rules themselves are in {@link PictureFile}.
 */
final class StillImageProcessor {

    static final String RESULT_PREFIX = "cpcp_capture_";
    static final String TEMPORARY_PREFIX = "cpcp_tmp_";
    static final String SUFFIX = ".jpg";

    /** Only files this plugin can have left behind: the prefix, a lower-case hex id, the suffix. */
    private static final Pattern TEMPORARY_NAME = Pattern.compile("^cpcp_tmp_[0-9a-f]{1,32}\\.jpg$");

    /** One captured frame, copied out of the camera's image before that image was closed. */
    static final class Source {

        final byte[] jpeg;
        /**
         * What CameraX reported with the frame: its size, the visible region in its coordinates and
         * how far it must be turned clockwise to be upright.
         */
        final ImageTransform.Described frame;
        /** The still stream as it was bound when the capture was accepted, or null when unknown. */
        final ImageTransform.Described stream;
        final boolean frontCamera;
        /** What is known about this camera's handling of the orientation a capture asks for. */
        final ImageTransform.OrientationHandling camera;

        Source(
            byte[] jpeg,
            ImageTransform.Described frame,
            ImageTransform.Described stream,
            boolean frontCamera,
            ImageTransform.OrientationHandling camera
        ) {
            this.jpeg = jpeg;
            this.frame = frame;
            this.stream = stream;
            this.frontCamera = frontCamera;
            this.camera = camera;
        }

        Source(byte[] jpeg, ImageTransform.Described frame, ImageTransform.Described stream, boolean frontCamera) {
            this(jpeg, frame, stream, frontCamera, ImageTransform.OrientationHandling.UNKNOWN);
        }

        /** A frame known only by its visible region and rotation, which are then used as they are. */
        Source(byte[] jpeg, ImageTransform.Region reportedCrop, int rotationDegrees, boolean frontCamera) {
            this(
                jpeg,
                new ImageTransform.Described(0, 0, reportedCrop, rotationDegrees),
                null,
                frontCamera,
                ImageTransform.OrientationHandling.UNKNOWN
            );
        }
    }

    /** What the caller asked for. */
    static final class Request {

        final StillCaptureOptions options;
        /** {@code disableExifHeaderStripping}. */
        final boolean exifPreserving;
        final boolean storeToFile;

        Request(StillCaptureOptions options, boolean exifPreserving, boolean storeToFile) {
            this.options = options;
            this.exifPreserving = exifPreserving;
            this.storeToFile = storeToFile;
        }
    }

    /**
     * Every step that touches storage or builds a large object, one method each, so that a test can
     * make exactly one of them fail and observe what is left behind.
     */
    static class Io {

        void writeJpeg(Bitmap bitmap, int quality, File target) throws IOException {
            FileOutputStream out = new FileOutputStream(target);
            try {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                    throw new IOException("the picture could not be encoded");
                }
            } finally {
                out.close();
            }
        }

        byte[] encodeJpeg(Bitmap bitmap, int quality) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                throw new IOException("the picture could not be encoded");
            }
            return out.toByteArray();
        }

        void writeBytes(byte[] bytes, File target) throws IOException {
            FileOutputStream out = new FileOutputStream(target);
            try {
                out.write(bytes);
            } finally {
                out.close();
            }
        }

        /** Writes the metadata of {@link ExifPolicy} into {@code target}, which holds the output. */
        void writeMetadata(byte[] sourceJpeg, File target, int exifOrientation, int width, int height) throws IOException {
            ExifInterface source = new ExifInterface(new ByteArrayInputStream(sourceJpeg));
            ExifInterface output = new ExifInterface(target);
            for (String tag : ExifPolicy.copiedTags()) {
                String value = source.getAttribute(tag);
                if (value != null) {
                    output.setAttribute(tag, value);
                }
            }
            output.setAttribute(ExifPolicy.TAG_ORIENTATION, String.valueOf(exifOrientation));
            output.setAttribute(ExifPolicy.TAG_PIXEL_X_DIMENSION, String.valueOf(width));
            output.setAttribute(ExifPolicy.TAG_PIXEL_Y_DIMENSION, String.valueOf(height));
            if (source.getAttribute(ExifPolicy.TAG_IMAGE_WIDTH) != null) {
                output.setAttribute(ExifPolicy.TAG_IMAGE_WIDTH, String.valueOf(width));
            }
            if (source.getAttribute(ExifPolicy.TAG_IMAGE_LENGTH) != null) {
                output.setAttribute(ExifPolicy.TAG_IMAGE_LENGTH, String.valueOf(height));
            }
            output.saveAttributes();
        }

        byte[] readBytes(File file) throws IOException {
            long length = file.length();
            if (length > Integer.MAX_VALUE) {
                throw new IOException("the picture file is too large");
            }
            byte[] bytes = new byte[(int) length];
            FileInputStream in = new FileInputStream(file);
            try {
                int offset = 0;
                while (offset < bytes.length) {
                    int read = in.read(bytes, offset, bytes.length - offset);
                    if (read < 0) {
                        throw new IOException("the picture file ended early");
                    }
                    offset += read;
                }
            } finally {
                in.close();
            }
            return bytes;
        }

        String toBase64(byte[] bytes) {
            return Base64.encodeToString(bytes, Base64.NO_WRAP);
        }

        /** A new lower-case hexadecimal id for a file name. */
        String newId(int length) {
            return UUID.randomUUID().toString().replace("-", "").substring(0, length);
        }

        /**
         * @return true when the JPEG carries an EXIF orientation tag of its own. A JPEG without
         *         one reads as 0 ("undefined"): the EXIF library fills that in for a missing tag.
         */
        boolean statesOrientation(byte[] jpeg) {
            try {
                int orientation = new ExifInterface(new ByteArrayInputStream(jpeg)).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_UNDEFINED
                );
                return orientation >= ExifInterface.ORIENTATION_NORMAL && orientation <= ExifInterface.ORIENTATION_ROTATE_270;
            } catch (IOException | RuntimeException unreadable) {
                return false;
            }
        }
    }

    private final File directory;
    private final Io io;

    StillImageProcessor(File directory, Io io) {
        this.directory = directory;
        this.io = io != null ? io : new Io();
    }

    /** One capture's processing. Not reusable. */
    final class Job implements StillPipeline.Steps {

        private final Source source;
        private final Request request;

        /** The one file this job may own, and whether the job was cancelled. */
        private final PictureFile owned = new PictureFile();

        // What happened, for the one diagnostic line the session logs. Written by produce().
        volatile int sourceWidth;
        volatile int sourceHeight;
        volatile ImageTransform.Region crop;
        volatile int rotationDegrees;
        volatile ImageTransform.FrameGeometry geometry;
        volatile ImageTransform.Plan plan;
        volatile int decodedWidth;
        volatile int decodedHeight;
        volatile long encodedBytes;
        volatile long decodeMs;
        volatile long transformMs;
        volatile long encodeMs;
        volatile long metadataMs;
        volatile long totalMs;
        /** Bytes of pixel memory held at the moment both the decoded region and the output exist. */
        volatile long transientPixelBytes;
        /** Used Java heap and allocated native heap at that moment, in bytes. */
        volatile long javaHeapAtPeak;
        volatile long nativeHeapAtPeak;
        /** The same two readings when the job began, before anything was decoded. */
        volatile long javaHeapAtStart;
        volatile long nativeHeapAtStart;

        Job(Source source, Request request) {
            this.source = source;
            this.request = request;
        }

        @Override
        public String produce() throws Exception {
            long started = SystemClock.elapsedRealtime();
            owned.beginWork();
            try {
                return request.exifPreserving ? produceExifPreserving() : produceNormalised();
            } finally {
                totalMs = SystemClock.elapsedRealtime() - started;
                // From here this thread writes nothing more. A cancellation that arrived after
                // its last step is honoured now.
                owned.endWork();
            }
        }

        /**
         * Pixels stay in the order the camera delivered them; the orientation tag carries the
         * rotation that is still needed. The picture is written to a file first, because that is
         * where the tags can be saved, and a base64 result is the bytes of that file - both outputs
         * come from the same bytes.
         */
        private String produceExifPreserving() throws Exception {
            Bitmap output = decodeAndRender();
            File target;
            long mark = SystemClock.elapsedRealtime();
            try {
                target = reserve(request.storeToFile ? RESULT_PREFIX : TEMPORARY_PREFIX, request.storeToFile ? 8 : 16);
                io.writeJpeg(output, request.options.quality, target);
            } finally {
                output.recycle();
            }
            encodeMs = SystemClock.elapsedRealtime() - mark;
            owned.stopIfCancelled();

            mark = SystemClock.elapsedRealtime();
            try {
                io.writeMetadata(source.jpeg, target, plan.exifOrientation, plan.outputWidth, plan.outputHeight);
            } catch (Exception exception) {
                // Without its orientation tag this picture could display rotated. It is not
                // returned; the caller gets an error and the file is removed.
                throw new StillPipeline.MetadataWriteException(exception);
            }
            metadataMs = SystemClock.elapsedRealtime() - mark;
            owned.stopIfCancelled();
            encodedBytes = target.length();

            if (request.storeToFile) {
                owned.complete();
                return target.getAbsolutePath();
            }
            try {
                return io.toBase64(io.readBytes(target));
            } finally {
                // The temporary file has served its purpose, whatever the outcome.
                owned.remove();
            }
        }

        /** Pixels are turned upright (and a front-camera picture mirrored); no EXIF is written. */
        private String produceNormalised() throws Exception {
            Bitmap output = decodeAndRender();
            long mark = SystemClock.elapsedRealtime();
            byte[] encoded;
            try {
                encoded = io.encodeJpeg(output, request.options.quality);
            } finally {
                output.recycle();
            }
            encodeMs = SystemClock.elapsedRealtime() - mark;
            encodedBytes = encoded.length;

            if (!request.storeToFile) {
                return io.toBase64(encoded);
            }
            File target = reserve(RESULT_PREFIX, 8);
            io.writeBytes(encoded, target);
            owned.stopIfCancelled();
            owned.complete();
            return target.getAbsolutePath();
        }

        private Bitmap decodeAndRender() throws IOException {
            long mark = SystemClock.elapsedRealtime();
            Runtime runtime = Runtime.getRuntime();
            javaHeapAtStart = runtime.totalMemory() - runtime.freeMemory();
            nativeHeapAtStart = Debug.getNativeHeapAllocatedSize();
            Bitmap decoded;
            BitmapRegionDecoder decoder = BitmapRegionDecoder.newInstance(source.jpeg, 0, source.jpeg.length, false);
            if (decoder == null) {
                throw new IOException("the captured picture could not be read");
            }
            try {
                // The frame's size is taken from the bytes themselves, not from the stream's
                // nominal size: a camera may deliver the JPEG already turned.
                sourceWidth = decoder.getWidth();
                sourceHeight = decoder.getHeight();
                // The description delivered with the frame is used only where it fits these bytes.
                geometry = ImageTransform.resolveFrameGeometry(sourceWidth, sourceHeight, source.frame, source.stream, source.camera, () ->
                    io.statesOrientation(source.jpeg)
                );
                crop = geometry.crop;
                rotationDegrees = geometry.rotationDegrees;
                plan = ImageTransform.plan(
                    crop,
                    rotationDegrees,
                    source.frontCamera,
                    request.exifPreserving,
                    request.options.width,
                    request.options.height
                );

                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inSampleSize = plan.sampleSize;
                options.inPreferredConfig = Bitmap.Config.ARGB_8888;
                decoded = decoder.decodeRegion(new Rect(crop.left, crop.top, crop.right, crop.bottom), options);
            } finally {
                decoder.recycle();
            }
            if (decoded == null) {
                throw new IOException("the captured picture could not be decoded");
            }
            decodedWidth = decoded.getWidth();
            decodedHeight = decoded.getHeight();
            decodeMs = SystemClock.elapsedRealtime() - mark;

            mark = SystemClock.elapsedRealtime();
            Bitmap output = render(decoded, plan);
            // The most pixel memory this job ever holds: the decoded region and, when it is not the
            // output itself, the output next to it.
            transientPixelBytes = decoded.getAllocationByteCount() + (output != decoded ? output.getAllocationByteCount() : 0);
            javaHeapAtPeak = runtime.totalMemory() - runtime.freeMemory();
            nativeHeapAtPeak = Debug.getNativeHeapAllocatedSize();
            if (output != decoded) {
                decoded.recycle();
            }
            transformMs = SystemClock.elapsedRealtime() - mark;
            return output;
        }

        /** Reserves a new file name for this job; see {@link PictureFile#reserve}. */
        private File reserve(String prefix, int idLength) throws IOException {
            return owned.reserve(directory, prefix, idLength, SUFFIX, io::newId, RESERVATION_ATTEMPTS);
        }

        /**
         * Nobody will receive this job's result. Safe to call from any thread, and repeatedly: the
         * file is given up exactly once, and a job that owns no file does nothing here. While the
         * job's thread is working the file is left to that thread; see {@link PictureFile#cancel()}.
         */
        @Override
        public void discard() {
            owned.cancel();
        }

        /**
         * The result is being delivered: a stored picture is the caller's now. The job gives up its
         * claim without touching the file, and nothing it is asked to do afterwards can remove it.
         *
         * @return false when the picture is to be stored and is not there any more as it was
         *         finished: it must not be delivered. A base64 result has no file and is always
         *         delivered
         */
        boolean handOver() {
            return owned.handOver() || !request.storeToFile;
        }

        /** @return the file this job owns, while it exists; otherwise null. For tests. */
        File ownedFile() {
            return owned.owned();
        }
    }

    /** How many ids are tried before giving up; eight hexadecimal digits make a collision rare, not impossible. */
    static final int RESERVATION_ATTEMPTS = 16;

    Job newJob(Source source, Request request) {
        return new Job(source, request);
    }

    /**
     * Scales the decoded region to the output size and, when the plan says so, turns it upright and
     * mirrors it - in one drawing step onto a bitmap of exactly the planned size.
     */
    static Bitmap render(Bitmap decoded, ImageTransform.Plan plan) {
        int unrotatedWidth = plan.unrotatedOutputWidth();
        int unrotatedHeight = plan.unrotatedOutputHeight();
        if (
            plan.pixelRotationDegrees == 0 && !plan.mirror && decoded.getWidth() == unrotatedWidth && decoded.getHeight() == unrotatedHeight
        ) {
            return decoded;
        }

        // The scale is taken from the bitmap that was actually decoded: how a sub-sampled region
        // is rounded is the decoder's business.
        Matrix matrix = new Matrix();
        matrix.setScale((float) unrotatedWidth / (float) decoded.getWidth(), (float) unrotatedHeight / (float) decoded.getHeight());
        if (plan.pixelRotationDegrees != 0) {
            matrix.postRotate(plan.pixelRotationDegrees);
            // A rotation about the origin leaves the picture in another quadrant; bring it back.
            Matrix rotation = new Matrix();
            rotation.setRotate(plan.pixelRotationDegrees);
            RectF bounds = new RectF(0f, 0f, unrotatedWidth, unrotatedHeight);
            rotation.mapRect(bounds);
            matrix.postTranslate(-bounds.left, -bounds.top);
        }
        if (plan.mirror) {
            // Mirrors the upright picture left to right, so it matches what the preview showed.
            matrix.postScale(-1f, 1f);
            matrix.postTranslate(plan.outputWidth, 0f);
        }

        Bitmap output = Bitmap.createBitmap(plan.outputWidth, plan.outputHeight, Bitmap.Config.ARGB_8888);
        new Canvas(output).drawBitmap(decoded, matrix, new Paint(Paint.FILTER_BITMAP_FLAG));
        return output;
    }

    /**
     * Removes temporary files a killed process left behind. Only names this plugin gives its own
     * temporary files are touched; result files and everything else in the directory stay.
     *
     * @return how many files were removed
     */
    static int removeAbandonedTemporaryFiles(File directory) {
        File[] files = directory != null ? directory.listFiles() : null;
        if (files == null) {
            return 0;
        }
        int removed = 0;
        for (File file : files) {
            if (file.isFile() && isTemporaryName(file.getName()) && file.delete()) {
                removed++;
            }
        }
        return removed;
    }

    static boolean isTemporaryName(String name) {
        return name != null && TEMPORARY_NAME.matcher(name).matches();
    }
}
