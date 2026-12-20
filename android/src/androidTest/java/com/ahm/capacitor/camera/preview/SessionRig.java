package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Base64;
import androidx.camera.core.CameraState;
import androidx.camera.core.SurfaceRequest;
import androidx.camera.view.PreviewView;
import androidx.exifinterface.media.ExifInterface;
import androidx.lifecycle.LiveData;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Hosts one {@link CameraXPreviewSession} in a bare activity for a test: creates it, records what it
 * reports, and exposes the seams the tests use to force orders of events that a camera produces only
 * rarely by itself.
 */
final class SessionRig implements AutoCloseable {

    /** Longest a healthy start, flip or rebind may take on an emulator before a test fails. */
    static final long READY_TIMEOUT_MS = 8_000L;

    /** One outcome the session reported to its listener. */
    static final class Report {

        final String type;
        final String detail;
        /** {@code SystemClock.uptimeMillis()} when it was reported. */
        final long atMs;
        /** Whether the session said it was ready at that moment. */
        final boolean readyThen;

        Report(String type, String detail, long atMs, boolean readyThen) {
            this.type = type;
            this.detail = detail;
            this.atMs = atMs;
            this.readyThen = readyThen;
        }

        @Override
        public String toString() {
            return type + (detail != null ? "(" + (detail.length() > 120 ? detail.length() + " characters" : detail) + ")" : "");
        }
    }

    /** One line of the session's own event log, with the readiness at that moment. */
    static final class Step {

        final String event;
        final boolean ready;

        Step(String event, boolean ready) {
            this.event = event;
            this.ready = ready;
        }

        @Override
        public String toString() {
            return event + " [ready=" + ready + "]";
        }
    }

    final class Listener implements CameraXPreviewSession.Listener {

        @Override
        public void onCameraStarted() {
            Runnable hook = atStarted.getAndSet(null);
            if (hook != null) {
                hook.run();
            }
            report("started", null);
        }

        @Override
        public void onCameraStartError(String message) {
            report("startError", message);
        }

        @Override
        public void onCameraFlipped() {
            report("flipped", null);
        }

        @Override
        public void onCameraFlipError(String message) {
            report("flipError", message);
        }

        @Override
        public void onPictureTaken(String value) {
            report("picture", value);
        }

        @Override
        public void onPictureTakenError(String message) {
            report("pictureError", message);
        }

        @Override
        public void onSampleTaken(String value) {
            sampleReport("sample", value);
        }

        @Override
        public void onSampleTakenError(String message) {
            sampleReport("sampleError", message);
        }
    }

    /** Chooses which of the still sizes a camera offers a bind may use. */
    interface SizesOnOffer {
        List<int[]> choose(List<int[]> offered);
    }

    final class Hooks extends CameraXPreviewSession.Hooks {

        @Override
        void beforeBind(BindLadder.Configuration configuration) throws Exception {
            bindAttempts.add(configuration);
            if (configuration == BindLadder.Configuration.I0 && failI0) {
                throw new IllegalArgumentException("test: I0 cannot be bound");
            }
            if (configuration == BindLadder.Configuration.I1 && failI1) {
                throw new IllegalArgumentException("test: I1 cannot be bound");
            }
        }

        @Override
        boolean interceptSurfaceRequest(GenerationEvidence.Token token, SurfaceRequest request, Runnable forward) {
            surfaceRequests.add(request);
            surfaceTokens.add(token);
            if (holdSurfaceRequests.get() > 0) {
                holdSurfaceRequests.decrementAndGet();
                heldForwards.add(forward);
                return true;
            }
            return false;
        }

        @Override
        boolean interceptStreamState(GenerationEvidence.Token token, PreviewView.StreamState state, Runnable deliver) {
            if (state == PreviewView.StreamState.STREAMING && holdStreaming.get() > 0) {
                holdStreaming.decrementAndGet();
                heldStreaming.add(deliver);
                heldStreamingTokens.add(token);
                return true;
            }
            return false;
        }

        @Override
        Integer displayRotationOverride() {
            return rotationOverride;
        }

        @Override
        void onSlotCreated(GenerationEvidence.Token token, PreviewView view, PreviewView.StreamState initialState) {
            slotTokens.add(token);
            initialStates.add(initialState);
            currentView = view;
        }

        @Override
        void onSlotRetired(GenerationEvidence.Token token, LiveData<PreviewView.StreamState> source) {
            retiredSources.add(source);
        }

        @Override
        void onEvent(String event) {
            CameraXPreviewSession current = session;
            steps.add(new Step(event, current != null && current.isPreviewReady()));
        }

        @Override
        void onSourceJpeg(byte[] jpeg) {
            lastSourceJpeg = jpeg;
            Runnable hook = atSourceJpeg;
            if (hook != null) {
                hook.run();
            }
        }

        @Override
        void onCaptureDeliveryPosted(long captureNumber) {
            CountDownLatch latch = deliveryPosted;
            if (latch != null) {
                latch.countDown();
            }
        }

        @Override
        LiveData<CameraState> cameraState(LiveData<CameraState> real) {
            LiveData<CameraState> forced = cameraStateOverride;
            return forced != null ? forced : real;
        }

        @Override
        Boolean lensAvailable(boolean frontLens) throws Exception {
            lensQueries.incrementAndGet();
            Exception failure = lensQueryFailure;
            if (failure != null) {
                throw failure;
            }
            return frontLens ? frontAvailable : rearAvailable;
        }

        @Override
        ImageTransform.OrientationHandling jpegOrientationQuirk() {
            return orientationQuirk;
        }

        @Override
        void onFrameGeometry(ImageTransform.FrameGeometry geometry) {
            lastGeometry = geometry;
            Runnable hook = atFrameGeometry;
            if (hook != null) {
                hook.run();
            }
        }

        @Override
        StillImageProcessor.Io io() {
            return io;
        }

        @Override
        File pictureDirectory(File cache) {
            return pictures();
        }

        @Override
        boolean withholdAnalysisFrame(long generation) {
            analysisFramesOffered.incrementAndGet();
            return withholdAnalysisFrames;
        }

        @Override
        void beforeSampleEncode(long token) {
            Runnable hook = atSampleEncode;
            if (hook != null) {
                hook.run();
            }
        }

        @Override
        void onSampleDelivered(CameraXPreviewSession.SampleStats stats) {
            lastSampleStats = stats;
            sampleStats.add(stats);
        }

        @Override
        Boolean previewStreaming() {
            return previewStreamingOverride;
        }

        @Override
        List<int[]> stillSizesOnOffer(List<int[]> offered) {
            offeredAtBind.add(new ArrayList<>(offered));
            SizesOnOffer chooser = stillSizes;
            return chooser != null ? chooser.choose(offered) : offered;
        }

        @Override
        List<int[]> defaultStillOrder(List<int[]> preferred) {
            if (!smallestStillStreamByDefault) {
                return preferred;
            }
            List<int[]> ascending = new ArrayList<>(preferred);
            Collections.sort(ascending, (first, second) -> Long.compare((long) first[0] * first[1], (long) second[0] * second[1]));
            return ascending;
        }
    }

    /** How many captures the tests of this process have asked for so far, in any rig. */
    static final AtomicInteger CAPTURES_IN_PROCESS = new AtomicInteger();

    final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    final ActivityScenario<SessionHostActivity> scenario;
    final Listener listener = new Listener();
    final Hooks hooks = new Hooks();

    volatile SessionHostActivity activity;
    volatile CameraXPreviewSession session;

    // What the session reported.
    final List<Report> reports = Collections.synchronizedList(new ArrayList<Report>());
    private final LinkedBlockingQueue<Report> queue = new LinkedBlockingQueue<>();
    /** The outcomes of samples, apart from everything else: a sample and a capture can be in flight together. */
    final List<Report> sampleReports = Collections.synchronizedList(new ArrayList<Report>());
    private final LinkedBlockingQueue<Report> sampleQueue = new LinkedBlockingQueue<>();
    /** How the detail of a sample begins when its picture was a JPEG and was not kept. */
    static final String JPEG_NOT_KEPT = "a JPEG, not kept: ";
    /**
     * Off in a test that takes hundreds of samples: the outcome of each is kept, its picture is not.
     * Before API 26 the pixels of a bitmap and these strings share the Java heap, which is 48 MB on
     * the emulator images of API 24 and 25; 300 kept samples of about 50 000 characters filled it
     * (measured in the first final run: sample 245 of 300 on API 25 and 213 of 300 on API 24 could
     * not be encoded, an OutOfMemoryError inside the JPEG encoder's write).
     */
    volatile boolean keepSamplePictures = true;
    final List<Step> steps = Collections.synchronizedList(new ArrayList<Step>());
    final AtomicReference<Runnable> atStarted = new AtomicReference<>();

    // Seams.
    volatile boolean failI0;
    volatile boolean failI1;
    volatile Integer rotationOverride;
    volatile StillImageProcessor.Io io;
    /**
     * Run on the still thread right after the camera's image was copied out and closed, before the
     * picture is processed and before anything is learned from it.
     */
    volatile Runnable atSourceJpeg;
    /**
     * Run on the still thread after the picture has been processed - its frame's region and
     * rotation are decided, a file may have been written - and immediately before what the frame
     * showed about the camera is remembered.
     */
    volatile Runnable atFrameGeometry;
    /** Counted down on the still thread once a capture's outcome has been handed to the main thread. */
    volatile CountDownLatch deliveryPosted;
    /** Watched instead of the camera's own state when set. */
    volatile LiveData<CameraState> cameraStateOverride;
    /** What the device answers about each lens; null asks the real device. */
    volatile Boolean rearAvailable;
    volatile Boolean frontAvailable;
    /** Thrown instead of an answer: a device that cannot say which cameras it has. */
    volatile Exception lensQueryFailure;
    final AtomicInteger lensQueries = new AtomicInteger();
    /** Used instead of the built-in list of cameras that ignore a requested JPEG orientation; null uses the list. */
    volatile ImageTransform.OrientationHandling orientationQuirk;
    final AtomicInteger holdSurfaceRequests = new AtomicInteger();
    final AtomicInteger holdStreaming = new AtomicInteger();
    /** While true, every frame of the analysis stream counts as one the camera never delivered. */
    volatile boolean withholdAnalysisFrames;
    /** How many frames the analysis stream has offered, withheld ones included. */
    final AtomicInteger analysisFramesOffered = new AtomicInteger();
    /** Run on the sample thread after a sample's picture was copied out of its source, before it is encoded. */
    volatile Runnable atSampleEncode;
    /** What the session is told when it asks whether the preview is streaming; null lets it ask the view. */
    volatile Boolean previewStreamingOverride;
    /** Restricts the still sizes a bind may choose from; null leaves them as the camera offers them. */
    volatile SizesOnOffer stillSizes;
    /**
     * Makes a session without a still requirement bind the smallest still stream the camera offers:
     * a stand-in for a camera whose default stream is small while larger ones exist.
     */
    volatile boolean smallestStillStreamByDefault;

    // What the seams saw.
    final List<BindLadder.Configuration> bindAttempts = Collections.synchronizedList(new ArrayList<BindLadder.Configuration>());
    final List<SurfaceRequest> surfaceRequests = Collections.synchronizedList(new ArrayList<SurfaceRequest>());
    final List<GenerationEvidence.Token> surfaceTokens = Collections.synchronizedList(new ArrayList<GenerationEvidence.Token>());
    final List<Runnable> heldForwards = Collections.synchronizedList(new ArrayList<Runnable>());
    final List<Runnable> heldStreaming = Collections.synchronizedList(new ArrayList<Runnable>());
    final List<GenerationEvidence.Token> heldStreamingTokens = Collections.synchronizedList(new ArrayList<GenerationEvidence.Token>());
    final List<GenerationEvidence.Token> slotTokens = Collections.synchronizedList(new ArrayList<GenerationEvidence.Token>());
    final List<PreviewView.StreamState> initialStates = Collections.synchronizedList(new ArrayList<PreviewView.StreamState>());
    final List<LiveData<PreviewView.StreamState>> retiredSources = Collections.synchronizedList(
        new ArrayList<LiveData<PreviewView.StreamState>>()
    );
    /** What the camera offered as still sizes, one entry per bind attempt. */
    final List<List<int[]>> offeredAtBind = Collections.synchronizedList(new ArrayList<List<int[]>>());
    volatile CameraXPreviewSession.SampleStats lastSampleStats;
    final List<CameraXPreviewSession.SampleStats> sampleStats = Collections.synchronizedList(
        new ArrayList<CameraXPreviewSession.SampleStats>()
    );
    volatile PreviewView currentView;
    volatile byte[] lastSourceJpeg;
    /** How the last captured frame's region and rotation were decided. */
    volatile ImageTransform.FrameGeometry lastGeometry;
    /** {@code SystemClock.uptimeMillis()} immediately before {@code start()} was called. */
    volatile long startCalledAtMs;
    /** The same immediately after {@code start()} returned: the call was accepted between the two. */
    volatile long startReturnedAtMs;

    SessionRig() {
        grantCameraPermission();
        scenario = ActivityScenario.launch(SessionHostActivity.class);
        scenario.onActivity((launched) -> activity = launched);
        assertNotNull(activity);
        waitUntil("the host activity is laid out", 5_000L, () -> activity.root().getWidth() > 0 && activity.root().getHeight() > 0);
    }

    // ------------------------------------------------------------------ session control (each call runs on the main thread)

    /** Creates the session and calls {@code start()}; does not wait for an outcome. */
    void start(final CameraXPreviewSession.Config config) {
        onMain(() -> {
            session = new CameraXPreviewSession(activity, activity.root(), config, listener, hooks);
            startCalledAtMs = SystemClock.uptimeMillis();
            session.start(true);
            startReturnedAtMs = SystemClock.uptimeMillis();
        });
    }

    /** Starts and waits until the preview reported readiness. */
    void startAndAwaitReady(CameraXPreviewSession.Config config) {
        start(config);
        Report report = next(READY_TIMEOUT_MS);
        assertEquals("the outcome of start(): " + report + "\n" + timeline(), "started", report.type);
    }

    static CameraXPreviewSession.Config config(
        boolean front,
        PreviewGeometry.Request rectangle,
        boolean storeToFile,
        boolean exifPreserving
    ) {
        return new CameraXPreviewSession.Config(front, rectangle, storeToFile, exifPreserving);
    }

    /** The whole parent, rear camera, base64, EXIF-preserving: the plugin's defaults. */
    static CameraXPreviewSession.Config defaults() {
        return config(false, new PreviewGeometry.Request(0, 0, 0, 0, 0), false, true);
    }

    void pause() {
        onMain(() -> session.onHostPause());
    }

    void resume() {
        onMain(() -> session.onHostResume());
    }

    /** @return the gate's rejection, or null when the flip was started */
    String flip() {
        return callOnMain(() -> {
            String rejection = session.checkCanFlip();
            if (rejection == null) {
                session.flip();
            }
            return rejection;
        });
    }

    void capture(final StillCaptureOptions options) {
        CAPTURES_IN_PROCESS.incrementAndGet();
        onMain(() -> session.takePicture(options));
    }

    /** Takes a picture and waits for its outcome. */
    Report captureAndAwait(StillCaptureOptions options) {
        capture(options);
        return next(15_000L);
    }

    void sample(final int quality) {
        onMain(() -> session.takeSample(quality));
    }

    /** Takes a sample and waits for its outcome. */
    Report sampleAndAwait(int quality) {
        sample(quality);
        return nextSample(6_000L);
    }

    CameraXPreviewSession.Snapshot snapshot() {
        return callOnMain(() -> session.snapshot());
    }

    boolean ready() {
        return session.isPreviewReady();
    }

    /** Waits until the session is ready on a generation newer than {@code afterGeneration}. */
    CameraXPreviewSession.Snapshot awaitReadyAfter(final long afterGeneration) {
        waitUntil("readiness on a generation after g" + afterGeneration, READY_TIMEOUT_MS, () -> {
            CameraXPreviewSession.Snapshot snapshot = session.snapshot();
            return snapshot.ready && snapshot.generation > afterGeneration;
        });
        return snapshot();
    }

    /** Ends the session the way {@code stop()} does; the rig can then start another one. */
    void stop() {
        onMain(() -> {
            session.close(false);
            session = null;
        });
    }

    /** Ends the session the way a destroyed host does. */
    void destroy() {
        onMain(() -> {
            CameraXPreviewSession ended = session;
            session = null;
            ended.close(true);
        });
    }

    @Override
    public void close() {
        try {
            if (session != null) {
                onMain(() -> session.close(false));
            }
            // The pictures of this test: nothing outlives it.
            File[] left = pictures().listFiles();
            if (left != null) {
                for (File file : left) {
                    file.delete();
                }
            }
        } finally {
            scenario.close();
        }
    }

    // ------------------------------------------------------------------ reports

    private void report(String type, String detail) {
        CameraXPreviewSession current = session;
        Report report = new Report(type, detail, SystemClock.uptimeMillis(), current != null && current.isPreviewReady());
        reports.add(report);
        queue.add(report);
    }

    private void sampleReport(String type, String detail) {
        CameraXPreviewSession current = session;
        String kept = detail;
        if (!keepSamplePictures && "sample".equals(type) && detail != null) {
            // "/9j/" is how the base64 of a JPEG's first three bytes reads.
            kept = (detail.startsWith("/9j/") ? JPEG_NOT_KEPT : "not a JPEG, not kept: ") + detail.length() + " characters";
        }
        Report report = new Report(type, kept, SystemClock.uptimeMillis(), current != null && current.isPreviewReady());
        sampleReports.add(report);
        sampleQueue.add(report);
    }

    /** @return the next outcome of a sample; fails the test when none arrives in time */
    Report nextSample(long timeoutMs) {
        try {
            Report report = sampleQueue.poll(timeoutMs, TimeUnit.MILLISECONDS);
            if (report == null) {
                fail("the session reported no sample outcome within " + timeoutMs + " ms\n" + timeline());
            }
            return report;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    /** Asserts that no sample outcome is reported for {@code quietMs}. */
    void expectNoSample(long quietMs) {
        try {
            Report report = sampleQueue.poll(quietMs, TimeUnit.MILLISECONDS);
            if (report != null) {
                fail("unexpected sample report " + report + "\n" + timeline());
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    /** @return the next outcome the session reports; fails the test when none arrives in time */
    Report next(long timeoutMs) {
        try {
            Report report = queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
            if (report == null) {
                fail("the session reported nothing within " + timeoutMs + " ms\n" + timeline());
            }
            return report;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    /** Asserts that the session reports nothing for {@code quietMs}. */
    void expectNothing(long quietMs) {
        try {
            Report report = queue.poll(quietMs, TimeUnit.MILLISECONDS);
            if (report != null) {
                fail("unexpected report " + report + "\n" + timeline());
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    int count(String type) {
        int count = 0;
        synchronized (reports) {
            for (Report report : reports) {
                if (report.type.equals(type)) {
                    count++;
                }
            }
        }
        return count;
    }

    String timeline() {
        StringBuilder builder = new StringBuilder("session events:\n");
        synchronized (steps) {
            for (Step step : steps) {
                builder.append("  ").append(step).append('\n');
            }
        }
        builder.append("reports: ").append(reports).append('\n');
        builder.append("sample reports: ").append(sampleReports);
        return builder.toString();
    }

    /** @return the index of the first session event at or after {@code from} that contains {@code text}, or -1 */
    int indexOfStep(String text, int from) {
        synchronized (steps) {
            for (int index = Math.max(0, from); index < steps.size(); index++) {
                if (steps.get(index).event.contains(text)) {
                    return index;
                }
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------ threads and waiting

    void onMain(Runnable action) {
        instrumentation.runOnMainSync(action);
    }

    <T> T callOnMain(final Callable<T> action) {
        final AtomicReference<T> result = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                result.set(action.call());
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        });
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
        return result.get();
    }

    void waitUntil(String what, long timeoutMs, final Callable<Boolean> condition) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (true) {
            if (Boolean.TRUE.equals(callOnMain(condition))) {
                return;
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                fail("timed out after " + timeoutMs + " ms waiting until " + what + "\n" + timeline());
            }
            SystemClock.sleep(40L);
        }
    }

    // ------------------------------------------------------------------ pictures and files

    /** What a returned picture is, read from its bytes. */
    static final class Picture {

        byte[] bytes;
        int encodedWidth;
        int encodedHeight;
        /** The EXIF orientation code, or 0 when the picture has no such tag. */
        int exifOrientation;
        boolean hasExif;

        int displayedWidth() {
            return turnsAxes() ? encodedHeight : encodedWidth;
        }

        int displayedHeight() {
            return turnsAxes() ? encodedWidth : encodedHeight;
        }

        private boolean turnsAxes() {
            return (
                exifOrientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                exifOrientation == ExifInterface.ORIENTATION_ROTATE_270 ||
                exifOrientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                exifOrientation == ExifInterface.ORIENTATION_TRANSVERSE
            );
        }

        long pixels() {
            return (long) encodedWidth * (long) encodedHeight;
        }

        @Override
        public String toString() {
            return encodedWidth + "x" + encodedHeight + " orientation=" + exifOrientation + " exif=" + hasExif + " bytes=" + bytes.length;
        }
    }

    /** Reads a result of {@code capture()}: base64 data, or the path of a file. */
    static Picture read(String value, boolean isFile) throws IOException {
        byte[] bytes = isFile ? readFile(new File(value)) : Base64.decode(value, Base64.NO_WRAP);
        return read(bytes);
    }

    static Picture read(byte[] bytes) throws IOException {
        Picture picture = new Picture();
        picture.bytes = bytes;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        picture.encodedWidth = options.outWidth;
        picture.encodedHeight = options.outHeight;
        picture.hasExif = hasExifSegment(bytes);
        ExifInterface exif = new ExifInterface(new ByteArrayInputStream(bytes));
        picture.exifOrientation = picture.hasExif ? exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) : 0;
        assertTrue("the picture decodes", picture.encodedWidth > 0 && picture.encodedHeight > 0);
        return picture;
    }

    /**
     * Compares a tag copied from the camera's picture with the original. The EXIF library hands
     * values over as text and stores fractions as rationals, so a number can come back re-encoded
     * (seen: 0.005827679 as 0.005827678998893897). Numbers therefore have to agree to six
     * significant digits; everything else has to be identical.
     */
    static void assertSameTagValue(String tag, String original, String copied) {
        assertNotNull(tag + " is missing in the output", copied);
        try {
            double expected = Double.parseDouble(original);
            double actual = Double.parseDouble(copied);
            assertEquals(tag, expected, actual, Math.abs(expected) * 1e-6 + 1e-12);
        } catch (NumberFormatException notANumber) {
            assertEquals(tag, original, copied);
        }
    }

    /** Walks the JPEG segments and looks for an APP1 segment that starts with "Exif". */
    static boolean hasExifSegment(byte[] jpeg) {
        int offset = 2;
        while (offset + 4 <= jpeg.length) {
            if ((jpeg[offset] & 0xFF) != 0xFF) {
                return false;
            }
            int marker = jpeg[offset + 1] & 0xFF;
            if (marker == 0xDA || marker == 0xD9) {
                return false;
            }
            int length = ((jpeg[offset + 2] & 0xFF) << 8) | (jpeg[offset + 3] & 0xFF);
            if (
                marker == 0xE1 &&
                offset + 8 <= jpeg.length &&
                jpeg[offset + 4] == 'E' &&
                jpeg[offset + 5] == 'x' &&
                jpeg[offset + 6] == 'i' &&
                jpeg[offset + 7] == 'f'
            ) {
                return true;
            }
            offset += 2 + length;
        }
        return false;
    }

    static byte[] readFile(File file) throws IOException {
        byte[] bytes = new byte[(int) file.length()];
        InputStream in = new FileInputStream(file);
        try {
            int offset = 0;
            while (offset < bytes.length) {
                int read = in.read(bytes, offset, bytes.length - offset);
                if (read < 0) {
                    break;
                }
                offset += read;
            }
        } finally {
            in.close();
        }
        return bytes;
    }

    /**
     * EXIF-preserving output keeps the pixels the camera delivered and tags the rotation they still
     * need. For pixels in sensor order that is the whole rotation of the still stream; for a JPEG
     * the camera had turned itself it is what is left, usually nothing.
     */
    void assertPreservingOrientation(String label, CameraXPreviewSession.Snapshot snapshot, Picture picture) {
        ImageTransform.FrameGeometry geometry = lastGeometry;
        assertNotNull(label + ": how the frame was read was reported", geometry);
        assertEquals(
            label + ": the tag is the code of the rotation the delivered pixels still need (" + geometry.rotationDegrees + " degrees)",
            ImageTransform.exifOrientationFor(geometry.rotationDegrees),
            picture.exifOrientation
        );
        boolean sensorOrder =
            geometry.source == ImageTransform.GeometrySource.STREAM ||
            (geometry.basis == ImageTransform.Basis.AGREED && geometry.proved == ImageTransform.OrientationHandling.UNKNOWN);
        if (sensorOrder) {
            assertEquals(
                label + ": pixels in sensor order need the whole rotation of the still stream",
                snapshot.captureRotationDegrees,
                geometry.rotationDegrees
            );
        }
    }

    /** The picture as a viewer shows it: decoded, and turned as its orientation tag says. */
    static Bitmap displayed(Picture picture) {
        Bitmap decoded = BitmapFactory.decodeByteArray(picture.bytes, 0, picture.bytes.length);
        assertNotNull(decoded);
        switch (picture.exifOrientation) {
            case ExifInterface.ORIENTATION_ROTATE_90:
                return turned(decoded, 90);
            case ExifInterface.ORIENTATION_ROTATE_180:
                return turned(decoded, 180);
            case ExifInterface.ORIENTATION_ROTATE_270:
                return turned(decoded, 270);
            default:
                return decoded;
        }
    }

    static Bitmap turned(Bitmap bitmap, int degreesClockwise) {
        if (degreesClockwise == 0) {
            return bitmap;
        }
        Matrix matrix = new Matrix();
        matrix.setRotate(degreesClockwise);
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, false);
    }

    /**
     * A coarse description of what a bitmap shows: the mean red, green and blue of each cell of a
     * grid, row by row. Two pictures of the same view have nearly the same one whatever their size.
     */
    static int[] signature(Bitmap bitmap, int columns, int rows) {
        int[] signature = new int[columns * rows * 3];
        for (int row = 0; row < rows; row++) {
            for (int column = 0; column < columns; column++) {
                long red = 0;
                long green = 0;
                long blue = 0;
                int samples = 0;
                for (int sy = 0; sy < 6; sy++) {
                    for (int sx = 0; sx < 6; sx++) {
                        int x = Math.min(bitmap.getWidth() - 1, (int) (((column + (sx + 0.5) / 6.0) * bitmap.getWidth()) / columns));
                        int y = Math.min(bitmap.getHeight() - 1, (int) (((row + (sy + 0.5) / 6.0) * bitmap.getHeight()) / rows));
                        int pixel = bitmap.getPixel(x, y);
                        red += (pixel >> 16) & 0xFF;
                        green += (pixel >> 8) & 0xFF;
                        blue += pixel & 0xFF;
                        samples++;
                    }
                }
                int index = (row * columns + column) * 3;
                signature[index] = (int) (red / samples);
                signature[index + 1] = (int) (green / samples);
                signature[index + 2] = (int) (blue / samples);
            }
        }
        return signature;
    }

    /** @return the mean absolute difference of two signatures, in levels of 0 to 255 */
    static double difference(int[] first, int[] second) {
        assertEquals(first.length, second.length);
        long sum = 0;
        for (int index = 0; index < first.length; index++) {
            sum += Math.abs(first[index] - second[index]);
        }
        return (double) sum / first.length;
    }

    /**
     * Where the sessions of this rig write their pictures. Not the cache directory the plugin uses
     * in an application: the system empties every application's cache whenever the device runs low
     * on space, at any moment, and a test about which files exist cannot share a directory with that.
     */
    File pictures() {
        File directory = new File(activity.getFilesDir(), "session_test_pictures");
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new AssertionError("cannot create " + directory);
        }
        return directory;
    }

    /** @return the names of the plugin's own files in the picture directory, sorted */
    List<String> pluginFiles() {
        List<String> names = new ArrayList<>();
        File[] files = pictures().listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.getName().startsWith("cpcp_")) {
                    names.add(file.getName());
                }
            }
        }
        Collections.sort(names);
        return names;
    }

    /**
     * Follows the references of {@code root} - through the fields of this package's own classes,
     * through arrays, collections and maps - and names everything it reaches that belongs to a
     * session: a session, a generation, a set of seams, a rig, a view, an activity.
     *
     * @return the class names of what was reached, empty when {@code root} leads to none of them
     */
    static List<String> sessionObjectsReachableFrom(Object root) throws IllegalAccessException {
        List<String> found = new ArrayList<>();
        java.util.Set<Object> seen = Collections.newSetFromMap(new java.util.IdentityHashMap<Object, Boolean>());
        java.util.ArrayDeque<Object> queue = new java.util.ArrayDeque<>();
        queue.add(root);
        while (!queue.isEmpty()) {
            Object object = queue.poll();
            if (!seen.add(object)) {
                continue;
            }
            Class<?> type = object.getClass();
            boolean ofASession =
                object instanceof CameraXPreviewSession ||
                object instanceof CameraXPreviewSession.Hooks ||
                object instanceof SessionRig ||
                object instanceof android.view.View ||
                object instanceof android.app.Activity ||
                type.getName().equals(CameraXPreviewSession.class.getName() + "$Bound");
            if (ofASession && object != root) {
                found.add(type.getName());
                continue;
            }
            List<Object> next = new ArrayList<>();
            if (type.isArray()) {
                if (!type.getComponentType().isPrimitive()) {
                    Collections.addAll(next, (Object[]) object);
                }
            } else if (object instanceof java.util.Collection) {
                next.addAll((java.util.Collection<?>) object);
            } else if (object instanceof java.util.Map) {
                next.addAll(((java.util.Map<?, ?>) object).keySet());
                next.addAll(((java.util.Map<?, ?>) object).values());
            } else if (type.getName().startsWith("com.ahm.")) {
                for (Class<?> owner = type; owner != null && owner != Object.class; owner = owner.getSuperclass()) {
                    for (java.lang.reflect.Field field : owner.getDeclaredFields()) {
                        if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
                            continue;
                        }
                        field.setAccessible(true);
                        next.add(field.get(object));
                    }
                }
            }
            for (Object reference : next) {
                if (reference != null) {
                    queue.add(reference);
                }
            }
        }
        return found;
    }

    /** @return a copy of what the current slot's view shows; null when it shows nothing yet */
    Bitmap previewBitmap() {
        return callOnMain(() -> currentView != null ? currentView.getBitmap() : null);
    }

    /** @return true when the bitmap is not a uniform dark field: it has brightness or contrast */
    static boolean showsContent(Bitmap bitmap) {
        if (bitmap == null || bitmap.getWidth() < 8 || bitmap.getHeight() < 8) {
            return false;
        }
        long sum = 0;
        int minimum = 255;
        int maximum = 0;
        int samples = 0;
        for (int row = 1; row < 16; row++) {
            for (int column = 1; column < 16; column++) {
                int pixel = bitmap.getPixel((bitmap.getWidth() * column) / 16, (bitmap.getHeight() * row) / 16);
                int luma = (((pixel >> 16) & 0xFF) * 299 + ((pixel >> 8) & 0xFF) * 587 + (pixel & 0xFF) * 114) / 1000;
                sum += luma;
                minimum = Math.min(minimum, luma);
                maximum = Math.max(maximum, luma);
                samples++;
            }
        }
        long mean = sum / samples;
        return mean > 24 || maximum - minimum > 32;
    }

    // ------------------------------------------------------------------ device

    /** @return how many cameras face each way: {@code {rear, front}} */
    int[] lenses() {
        int rear = 0;
        int front = 0;
        try {
            CameraManager manager = (CameraManager) activity.getSystemService(android.content.Context.CAMERA_SERVICE);
            for (String id : manager.getCameraIdList()) {
                Integer facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    front++;
                } else if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    rear++;
                }
            }
        } catch (Exception exception) {
            throw new AssertionError(exception);
        }
        return new int[] { rear, front };
    }

    private void grantCameraPermission() {
        String targetPackage = instrumentation.getTargetContext().getPackageName();
        shell("pm grant " + targetPackage + " android.permission.CAMERA");
        shell("input keyevent KEYCODE_WAKEUP");
        shell("wm dismiss-keyguard");
    }

    private void shell(String command) {
        shellOutput(command);
    }

    /** What {@link #countInDeviceLogSince} found. */
    static final class LogCount {

        /** Lines after the marker that contain one of the texts looked for; of the whole log when the marker is not in it. */
        final int lines;
        final boolean markerFound;

        LogCount(int lines, boolean markerFound) {
            this.lines = lines;
            this.markerFound = markerFound;
        }
    }

    /**
     * Counts the lines of the device log, from the last line that contains {@code marker} on, that
     * contain one of {@code texts}. The log is read line by line and never held as a whole: the log
     * of a run of the whole package is some ten megabytes, twice that as a string, on a heap that is
     * 48 MB on the emulator images of API 24 and 25 (reading it in one piece failed there).
     */
    LogCount countInDeviceLogSince(String marker, String... texts) {
        try {
            ParcelFileDescriptor output = instrumentation.getUiAutomation().executeShellCommand("logcat -d -v brief");
            java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(new ParcelFileDescriptor.AutoCloseInputStream(output), "UTF-8")
            );
            int lines = 0;
            boolean markerFound = false;
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.contains(marker)) {
                        markerFound = true;
                        lines = 0;
                        continue;
                    }
                    for (String text : texts) {
                        if (line.contains(text)) {
                            lines++;
                            break;
                        }
                    }
                }
            } finally {
                reader.close();
            }
            return new LogCount(lines, markerFound);
        } catch (IOException exception) {
            throw new AssertionError(exception);
        }
    }

    /** Runs a shell command with the rights of the instrumentation and returns what it printed. */
    String shellOutput(String command) {
        try {
            ParcelFileDescriptor output = instrumentation.getUiAutomation().executeShellCommand(command);
            InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(output);
            java.io.ByteArrayOutputStream collected = new java.io.ByteArrayOutputStream();
            try {
                byte[] buffer = new byte[4096];
                int read;
                // Drained so that the command has finished before the test goes on.
                while ((read = in.read(buffer)) >= 0) {
                    collected.write(buffer, 0, read);
                }
            } finally {
                in.close();
            }
            return collected.toString("UTF-8");
        } catch (IOException exception) {
            throw new AssertionError(exception);
        }
    }
}
