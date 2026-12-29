package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.graphics.Bitmap;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import androidx.camera.video.TestRecordEvents;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.ahm.capacitor.camera.preview.CameraXPreviewSession.Snapshot;
import com.ahm.capacitor.camera.preview.RecordingController.State;
import com.ahm.capacitor.camera.preview.SessionRig.Handling;
import com.ahm.capacitor.camera.preview.SessionRig.Picture;
import com.ahm.capacitor.camera.preview.SessionRig.Report;
import com.ahm.capacitor.camera.preview.SessionRig.TorchRequest;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.MethodSorters;

/**
 * Video recording on a real camera: a session and the {@link RecordingController} that the plugin
 * drives it with, wired as the plugin wires them, with a host that stands in for the bridge and
 * counts what every call was settled with.
 *
 * <p>The files are real: every recording that is said to have succeeded is opened with the
 * platform's own {@code MediaExtractor} and {@code MediaMetadataRetriever} - its tracks, its size
 * and rotation, its duration, samples that can be read and a frame that decodes and shows a
 * picture.
 *
 * <p>The test APK declares the camera permission only and never holds the microphone permission.
 * The recordings here are therefore silent ones ({@code disableAudio}); what a recording with
 * audio does without the permission is CameraX's own answer, not a simulated one. A recording with
 * audio, and the system's permission dialog, are exercised by the example app's end-to-end run.
 *
 * <p>Seams, where a real camera cannot be made to do something: a use-case combination that cannot
 * be bound ({@code failR0}, {@code failR1}), a turn of the display (the session's rotation seam: the
 * host activity is held in portrait), a flash unit and its answers, a recorder whose Finalize does
 * not arrive or reports an encoder failure, or another state of its audio. Each test says which it
 * uses.
 */
@RunWith(AndroidJUnit4.class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class CameraXRecordingTest {

    private static final String TAG = "CameraXSessionTest";
    private static final PreviewGeometry.Request FULL = new PreviewGeometry.Request(0, 0, 0, 0, 0);
    private static final long SETTLE_MS = 15_000L;

    /** Stands in for the bridge: remembers how each call was settled, every time it is settled. */
    private static final class TestHost implements RecordingController.Host {

        final Map<String, List<String>> settled = Collections.synchronizedMap(new LinkedHashMap<String, List<String>>());
        final List<String> lines = Collections.synchronizedList(new ArrayList<String>());
        private final Handler handler = new Handler(Looper.getMainLooper());
        volatile boolean declared = true;
        volatile boolean granted = true;
        final AtomicInteger microphoneRequests = new AtomicInteger();
        /** Run once, on the main thread, from inside the settlement of the next stop that resolves. */
        volatile Runnable atStopResolved;

        private void settle(String callbackId, String how) {
            synchronized (settled) {
                List<String> outcomes = settled.get(callbackId);
                if (outcomes == null) {
                    outcomes = new ArrayList<>();
                    settled.put(callbackId, outcomes);
                }
                outcomes.add(how);
            }
        }

        @Override
        public void resolveStart(String callbackId) {
            settle(callbackId, "resolved");
        }

        @Override
        public void resolveStop(String callbackId, String videoFilePath) {
            // First what the test does at this moment, then the entry the test's thread waits for.
            // That thread goes on as soon as it sees the entry, and must not read what the hook
            // stores before the hook has run.
            Runnable then = atStopResolved;
            if (then != null) {
                atStopResolved = null;
                then.run();
            }
            settle(callbackId, "resolved " + videoFilePath);
        }

        @Override
        public void reject(String callbackId, String message) {
            settle(callbackId, "rejected " + message);
        }

        @Override
        public boolean isMicrophoneDeclared() {
            return declared;
        }

        @Override
        public boolean isMicrophoneGranted() {
            return granted;
        }

        @Override
        public void requestMicrophone() {
            microphoneRequests.incrementAndGet();
        }

        @Override
        public Object schedule(Runnable task, long delayMs) {
            handler.postDelayed(task, delayMs);
            return task;
        }

        @Override
        public void cancel(Object scheduled) {
            handler.removeCallbacks((Runnable) scheduled);
        }

        @Override
        public void log(String line) {
            Log.i(TAG, line);
            lines.add(line);
        }

        String story() {
            StringBuilder text = new StringBuilder("controller:\n");
            synchronized (lines) {
                for (String line : lines) {
                    text.append("  ").append(line).append('\n');
                }
            }
            return text.append("settled: ").append(settled).toString();
        }
    }

    /** The plugin's own adapter, which passes the session's reports to the controller, with a look at what the recorder says. */
    private static final class Events implements CameraXPreviewSession.RecordingListener {

        private final CameraPreview.RecordingEvents plugin;
        final List<String> finalized = Collections.synchronizedList(new ArrayList<String>());
        /** What each of them said about its audio, in the same order. */
        final List<Integer> audioStates = Collections.synchronizedList(new ArrayList<Integer>());
        /** Seam: while true, a Finalize is kept here instead of being passed on - a recorder that does not report. */
        volatile boolean withholdFinalize;
        final List<long[]> withheld = Collections.synchronizedList(new ArrayList<long[]>());

        Events(RecordingController controller) {
            this.plugin = new CameraPreview.RecordingEvents(controller);
        }

        @Override
        public void onIdlePreviewReady(CameraXPreviewSession session) {
            plugin.onIdlePreviewReady(session);
        }

        @Override
        public void onRecordingSetReady(CameraXPreviewSession session, long id) {
            plugin.onRecordingSetReady(session, id);
        }

        @Override
        public void onRecordingSetFailed(CameraXPreviewSession session, long id, String reason) {
            plugin.onRecordingSetFailed(session, id, reason);
        }

        @Override
        public void onPreviewFailed(CameraXPreviewSession session, String reason) {
            plugin.onPreviewFailed(session, reason);
        }

        @Override
        public void onRecorderStarted(long id) {
            plugin.onRecorderStarted(id);
        }

        @Override
        public void onRecorderFinalized(long id, int error, int audioState) {
            finalized.add(id + ":" + RecordingResult.nameOf(error));
            audioStates.add(audioState);
            if (withholdFinalize) {
                withheld.add(new long[] { id, error, audioState });
                return;
            }
            plugin.onRecorderFinalized(id, error, audioState);
        }

        /** Passes on what was withheld first. */
        void deliverWithheld() {
            long[] late = withheld.remove(0);
            plugin.onRecorderFinalized(late[0], (int) late[1], (int) late[2]);
        }
    }

    /** What a recorded file is, read with the platform's media classes. */
    private static final class Video {

        long bytes;
        int videoTracks;
        int audioTracks;
        int width;
        int height;
        int rotation;
        long durationMs;
        int samplesRead;
        boolean frameShowsContent;
        int frameWidth;
        int frameHeight;
        /** What the frame in the middle shows, as it is played (the file's rotation applied), and the same turned upside down. */
        int[] frame;
        int[] frameUpsideDown;

        double displayedAspect() {
            boolean turned = rotation == 90 || rotation == 270;
            return turned ? (double) height / width : (double) width / height;
        }

        @Override
        public String toString() {
            return (
                bytes +
                " bytes, " +
                videoTracks +
                " video and " +
                audioTracks +
                " audio track(s), " +
                width +
                "x" +
                height +
                " rotation " +
                rotation +
                ", " +
                durationMs +
                " ms, " +
                samplesRead +
                " samples read, frame " +
                frameWidth +
                "x" +
                frameHeight +
                (frameShowsContent ? " with content" : " WITHOUT content")
            );
        }
    }

    private SessionRig rig;
    private TestHost host;
    private RecordingController controller;
    private Events events;
    private File videos;
    private final List<String> issued = new ArrayList<>();
    private int calls;
    /** What the preview showed when each recording had started, by the recording's id. */
    private final Map<Long, int[]> previewAtStart = new LinkedHashMap<>();
    private final Map<Long, int[]> previewAtStartUpsideDown = new LinkedHashMap<>();

    @Before
    public void setUp() {
        rig = new SessionRig();
        videos = new File(rig.instrumentation.getTargetContext().getCacheDir(), "recording-test");
        deleteVideos();
        host = new TestHost();
        controller = new RecordingController(host, new VideoFileStore(videos));
        events = new Events(controller);
        rig.recordingListener = events;
    }

    @After
    public void tearDown() {
        if (rig != null) {
            try {
                rig.onMain(() -> controller.onDestroy());
            } finally {
                rig.close();
            }
        }
        deleteVideos();
    }

    private void deleteVideos() {
        File[] left = videos.listFiles();
        if (left != null) {
            for (File file : left) {
                file.delete();
            }
        }
    }

    /** Rear camera, the whole parent, base64, EXIF-preserving; silent unless {@code audio}. */
    private static CameraXPreviewSession.Config config(boolean audio) {
        return new CameraXPreviewSession.Config(false, FULL, false, true, false, false, false, !audio);
    }

    // ------------------------------------------------------------------ calls, as the plugin makes them

    private String startRecording(final boolean withFlash, final long maxDurationMs) {
        final String id = "start" + (++calls);
        issued.add(id);
        rig.onMain(() ->
            controller.start(id, withFlash, maxDurationMs, rig.session != null && rig.session.hasCamera() ? rig.session : null)
        );
        return id;
    }

    private String stopRecording() {
        final String id = "stop" + (++calls);
        issued.add(id);
        rig.onMain(() -> controller.stop(id, rig.session != null && rig.session.hasCamera()));
        return id;
    }

    /** @return what the call was settled with first; fails when it is not settled in time */
    private String await(String call, long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (SystemClock.uptimeMillis() < deadline) {
            List<String> outcomes = host.settled.get(call);
            if (outcomes != null && !outcomes.isEmpty()) {
                return outcomes.get(0);
            }
            SystemClock.sleep(20);
        }
        fail(call + " was not settled within " + timeoutMs + " ms\n" + story());
        return null;
    }

    private void assertUnsettled(String call) {
        assertNull(call + " is settled already\n" + story(), host.settled.get(call));
    }

    private void awaitState(final State wanted, long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (SystemClock.uptimeMillis() < deadline) {
            if (state() == wanted) {
                return;
            }
            SystemClock.sleep(20);
        }
        fail("the controller did not reach " + wanted + " within " + timeoutMs + " ms; it is " + state() + "\n" + story());
    }

    private State state() {
        return rig.callOnMain(() -> controller.state());
    }

    private String story() {
        return host.story() + "\nrecorder events: " + events.finalized + "\n" + rig.timeline();
    }

    /** Every call that was made was settled, and none of them twice. */
    private void assertEveryCallSettledOnce() {
        for (String call : issued) {
            List<String> outcomes = host.settled.get(call);
            assertNotNull(call + " was never settled\n" + story(), outcomes);
            assertEquals(call + " was settled more than once: " + outcomes + "\n" + story(), 1, outcomes.size());
        }
        assertEquals("only calls that were made were settled\n" + story(), new LinkedHashSet<>(issued), host.settled.keySet());
    }

    /**
     * Whether the camera's picture holds still on this device; null until it has been measured.
     * A generated test scene does. The emulator's own camera shows a picture that moves, and
     * there a frame of a video cannot be compared with a preview picture of another moment.
     */
    private static Boolean pictureHoldsStill;

    /** Two pictures of a scene that holds still differ by less than this, in levels of 0 to 255. */
    private static final double STILL_BELOW = 3.0;

    /** Measured once in a run, on the idle preview and before any recorder runs: two pictures of it, 700 ms apart. */
    private void measureWhetherThePictureHoldsStill() {
        if (pictureHoldsStill != null) {
            return;
        }
        Bitmap first = rig.previewBitmap();
        SystemClock.sleep(700L);
        Bitmap second = rig.previewBitmap();
        if (first == null || second == null) {
            return;
        }
        double moved = SessionRig.difference(SessionRig.signature(first, 6, 8), SessionRig.signature(second, 6, 8));
        pictureHoldsStill = moved < STILL_BELOW;
        Log.i(
            TAG,
            "RECORDING-CONTENT the camera's picture " +
                (pictureHoldsStill ? "holds still" : "moves") +
                ": two pictures of the preview, 700 ms apart, differ by " +
                moved
        );
    }

    /** Starts a silent recording and waits until the recorder has started. */
    private Snapshot startAndAwaitRecording(boolean withFlash, long maxDurationMs) {
        measureWhetherThePictureHoldsStill();
        String start = startRecording(withFlash, maxDurationMs);
        assertEquals(story(), "resolved", await(start, SETTLE_MS));
        Snapshot recording = rig.snapshot();
        assertNotEquals("the generation of a recording\n" + story(), 0L, recording.recordingGeneration);
        assertEquals(recording.recordingGeneration, recording.recordingClaim);
        Bitmap preview = rig.previewBitmap();
        if (preview != null) {
            previewAtStart.put(recording.recordingGeneration, SessionRig.signature(preview, 6, 8));
            previewAtStartUpsideDown.put(recording.recordingGeneration, SessionRig.signature(SessionRig.turned(preview, 180), 6, 8));
        }
        return recording;
    }

    /** Stops the recording and returns the path it resolved with. */
    private String stopAndAwaitFile() {
        return awaitFileOf(stopRecording());
    }

    private String awaitFileOf(String stop) {
        String outcome = await(stop, SETTLE_MS);
        assertTrue("the stop resolves with a file: " + outcome + "\n" + story(), outcome.startsWith("resolved /"));
        return outcome.substring("resolved ".length());
    }

    private Snapshot awaitIdleAfter(Snapshot recording) {
        Snapshot idle = rig.awaitReadyAfter(recording.generation);
        assertEquals("an idle generation follows the recording\n" + story(), 0L, idle.recordingGeneration);
        assertEquals(0L, idle.recordingClaim);
        assertNull(idle.videoResolution);
        return idle;
    }

    private String[] videoNames() {
        String[] names = videos.list();
        return names != null ? names : new String[0];
    }

    // ------------------------------------------------------------------ files

    private static Video inspect(String path) throws IOException {
        File file = new File(path);
        assertTrue(path + " is a file", file.isFile());
        Video video = new Video();
        video.bytes = file.length();
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(path);
            int videoTrack = -1;
            for (int index = 0; index < extractor.getTrackCount(); index++) {
                MediaFormat format = extractor.getTrackFormat(index);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    video.videoTracks++;
                    video.width = format.getInteger(MediaFormat.KEY_WIDTH);
                    video.height = format.getInteger(MediaFormat.KEY_HEIGHT);
                    videoTrack = index;
                } else if (mime != null && mime.startsWith("audio/")) {
                    video.audioTracks++;
                }
            }
            if (videoTrack >= 0) {
                extractor.selectTrack(videoTrack);
                ByteBuffer buffer = ByteBuffer.allocate(4 * 1024 * 1024);
                while (video.samplesRead < 400 && extractor.readSampleData(buffer, 0) > 0) {
                    video.samplesRead++;
                    if (!extractor.advance()) {
                        break;
                    }
                }
            }
        } finally {
            extractor.release();
        }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(path);
            String duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            String rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            video.durationMs = duration != null ? Long.parseLong(duration) : -1L;
            video.rotation = rotation != null ? Integer.parseInt(rotation) : -1;
            Bitmap frame = retriever.getFrameAtTime(Math.max(0L, video.durationMs) * 500L, MediaMetadataRetriever.OPTION_CLOSEST);
            if (frame != null) {
                video.frameWidth = frame.getWidth();
                video.frameHeight = frame.getHeight();
                video.frameShowsContent = SessionRig.showsContent(frame);
                video.frame = SessionRig.signature(frame, 6, 8);
                video.frameUpsideDown = SessionRig.signature(SessionRig.turned(frame, 180), 6, 8);
                frame.recycle();
            }
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
                // Nothing of the test depends on it.
            }
        }
        Log.i(TAG, "video " + file.getName() + ": " + video);
        return video;
    }

    /**
     * How unlike its own upside-down image a preview picture has to be before "the right way up"
     * can be told from it, in levels of 0 to 255 per cell of the comparison grid.
     */
    private static final double ASYMMETRY_NEEDED = 10.0;

    /**
     * A file that plays: one video track with samples, a frame with a picture, the shape of the
     * preview rectangle and - where the camera's picture holds still and is not its own mirror
     * image - the way up that the preview had when the recording started.
     */
    private Video assertPlayable(String path, Snapshot recording, long atLeastMs, long atMostMs) throws IOException {
        Video video = inspect(path);
        String what = new File(path).getName() + ": " + video + "\n" + story();
        assertTrue("in the directory of the recordings: " + path, path.startsWith(videos.getAbsolutePath() + "/videoTmp"));
        assertTrue(path, path.endsWith(".mp4"));
        assertEquals("one video track; " + what, 1, video.videoTracks);
        assertEquals("no audio track in a silent recording; " + what, 0, video.audioTracks);
        assertTrue("samples can be read; " + what, video.samplesRead >= 5);
        assertTrue("a frame decodes and shows a picture; " + what, video.frameShowsContent);
        assertTrue("the duration; " + what, video.durationMs >= atLeastMs && video.durationMs <= atMostMs);
        // CameraX either writes the frames upright (it crops them to the rectangle in a pass of its
        // own, and turns them there) or leaves the turn to the player. Both play the same way.
        assertTrue(
            "a rotation a player knows; " + what,
            video.rotation == 0 || video.rotation == 90 || video.rotation == 180 || video.rotation == 270
        );
        double wanted = (double) recording.rectangleWidth / recording.rectangleHeight;
        assertEquals(
            "the picture as it is played has the shape of the preview rectangle; " + what,
            wanted,
            video.displayedAspect(),
            wanted * 0.02
        );
        double played = (double) video.frameWidth / video.frameHeight;
        assertEquals("and so has the decoded frame; " + what, wanted, played, wanted * 0.02);
        int[] preview = previewAtStart.get(recording.recordingGeneration);
        if (preview != null && video.frame != null) {
            double asymmetry = SessionRig.difference(preview, previewAtStartUpsideDown.get(recording.recordingGeneration));
            double upright = SessionRig.difference(preview, video.frame);
            double upsideDown = SessionRig.difference(preview, video.frameUpsideDown);
            Log.i(
                TAG,
                "video " +
                    new File(path).getName() +
                    " against the preview at its start: upright " +
                    upright +
                    ", upside down " +
                    upsideDown +
                    ", asymmetry of the preview " +
                    asymmetry
            );
            if (!Boolean.TRUE.equals(pictureHoldsStill)) {
                // A frame from the middle of the video and a preview picture from its start show
                // different moments of a picture that moves: nothing can be said by comparing them.
                Log.i(
                    TAG,
                    "RECORDING-CONTENT the way up of " +
                        new File(path).getName() +
                        " is not compared: the camera's picture " +
                        (pictureHoldsStill == null ? "was not measured" : "moves")
                );
            } else if (asymmetry >= ASYMMETRY_NEEDED) {
                Log.i(TAG, "RECORDING-CONTENT the way up of " + new File(path).getName() + " is compared with the preview");
                assertTrue(
                    "the frame is the preview's picture, the way up it had when the recording started (difference " +
                        upright +
                        ", upside down " +
                        upsideDown +
                        "); " +
                        what,
                    upright < upsideDown && upright < asymmetry
                );
            } else {
                Log.i(
                    TAG,
                    "the way up of " +
                        new File(path).getName() +
                        " is not measurable with this camera picture (asymmetry " +
                        asymmetry +
                        ")"
                );
            }
        }
        return video;
    }

    private static long pixels(android.util.Size size) {
        return (long) size.getWidth() * size.getHeight();
    }

    // ------------------------------------------------------------------ tests

    /** REC-I01. */
    @Test
    public void r01_aSilentRecordingIsAPlayableVideoWithoutAudioAndTheIdlePreviewComesBack() throws Exception {
        rig.startAndAwaitReady(config(false));
        Snapshot before = rig.snapshot();
        assertEquals(BindLadder.Configuration.I0, before.configuration);

        // Nothing recording, with and without a camera, is told apart from a recording.
        assertEquals("rejected " + RecordingController.ERROR_NOT_RECORDING, await(stopRecording(), SETTLE_MS));

        Snapshot recording = startAndAwaitRecording(false, 0L);
        assertEquals(State.RECORDING, state());
        assertEquals(GenerationEvidence.Reason.RECORDING, recording.reason);
        assertEquals("all three use cases\n" + story(), BindLadder.Configuration.R0, recording.configuration);
        assertTrue(recording.ready);
        assertNotNull("the video stream", recording.videoResolution);
        assertNotNull("the still stream stays bound", recording.captureResolution);
        assertNull("no sampling stream next to a recording", recording.analysisResolution);
        assertEquals("the video is bound with the rotation of the display", before.viewPortRotation, recording.videoTargetRotation);
        assertEquals("the same rectangle", before.rectangleWidth, recording.rectangleWidth);
        assertEquals(before.rectangleHeight, recording.rectangleHeight);
        assertEquals("no microphone was asked for", 0, host.microphoneRequests.get());
        assertEquals(1, rig.recorderStarts.get());
        assertTrue("the preview shows the camera while it records", SessionRig.showsContent(rig.previewBitmap()));

        // A second start is turned away and changes nothing.
        assertEquals("rejected " + RecordingController.ERROR_ALREADY_RECORDING, await(startRecording(false, 0L), SETTLE_MS));
        assertEquals(State.RECORDING, state());

        SystemClock.sleep(1_500L);
        String path = stopAndAwaitFile();
        assertEquals(State.IDLE, state());
        assertPlayable(path, recording, 1_000L, 4_000L);

        Snapshot idle = awaitIdleAfter(recording);
        assertEquals(GenerationEvidence.Reason.RECORDING_END, idle.reason);
        assertEquals("the idle use cases, as before the recording", before.configuration, idle.configuration);
        assertEquals(before.captureResolution, idle.captureResolution);
        assertEquals(before.previewResolution, idle.previewResolution);
        assertNotNull(idle.analysisResolution);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals("sample", rig.sampleAndAwait(85).type);

        // Collected once: the second stop finds nothing.
        assertEquals("rejected " + RecordingController.ERROR_NOT_RECORDING, await(stopRecording(), SETTLE_MS));
        assertEquals("one Finalize, of this recording", 1, events.finalized.size());
        assertEquals(0, rig.hostReports("previewFailed"));
        assertEveryCallSettledOnce();
    }

    /** REC-E02 and REC-E10 at the level of the session: the limit ends it, the preview returns, the file waits. */
    @Test
    public void r02_aRecordingThatReachesItsLimitIsKeptUntilItIsCollectedAndThePreviewWorksMeanwhile() throws Exception {
        rig.startAndAwaitReady(config(false));
        Snapshot recording = startAndAwaitRecording(false, 1_500L);

        // Nobody stops it.
        awaitState(State.IDLE, 8_000L);
        assertTrue("what it left is kept\n" + story(), rig.callOnMain(() -> controller.hasRetainedOutcome()));
        assertEquals(story(), Collections.singletonList(recording.recordingGeneration + ":ERROR_DURATION_LIMIT_REACHED"), events.finalized);

        // The idle preview is back without a call, and everything of it works before the file is asked for.
        Snapshot idle = awaitIdleAfter(recording);
        assertEquals(GenerationEvidence.Reason.RECORDING_END, idle.reason);
        assertTrue(rig.ready());
        Report sample = rig.sampleAndAwait(85);
        assertEquals("sample", sample.type);
        Report picture = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals("picture", picture.type);
        Picture still = SessionRig.read(picture.detail, false);
        assertTrue(still.pixels() < StillSizePolicy.DEFAULT_PIXEL_BUDGET);
        SystemClock.sleep(2_500L);
        assertTrue("still kept", rig.callOnMain(() -> controller.hasRetainedOutcome()));

        String path = stopAndAwaitFile();
        assertPlayable(path, recording, 1_000L, 2_500L);
        assertFalse(rig.callOnMain(() -> controller.hasRetainedOutcome()));
        assertEquals("rejected " + RecordingController.ERROR_NOT_RECORDING, await(stopRecording(), SETTLE_MS));
        assertEveryCallSettledOnce();
    }

    /**
     * A picture during a recording is the visible part of the still stream that is bound: the
     * default one, whatever the session's requirement has grown to. Nothing is rebound for a
     * larger request, nothing is scaled up, and the larger stream is back when the recording ends.
     * Seam: the smallest still stream is the default one, as on a camera whose default stream is
     * small while larger ones exist - so that the session has grown before the recording starts.
     */
    @Test
    public void r03_aPictureDuringARecordingComesFromTheBoundStillStreamAndTheLargerStreamReturnsAfterwards() throws Exception {
        rig.smallestStillStreamByDefault = true;
        rig.startAndAwaitReady(config(false));
        Snapshot first = rig.snapshot();
        // A request larger than the default stream: the session rebinds for it, and remembers.
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, 4000, 3000)).type);
        Snapshot upgraded = rig.snapshot();
        Log.i(
            TAG,
            "r03: still stream " + first.captureResolution + " -> " + upgraded.captureResolution + " for " + upgraded.stillRequirement
        );
        assertTrue(
            "the session grew to a larger still stream: " + first.captureResolution + " -> " + upgraded.captureResolution,
            pixels(upgraded.captureResolution) > pixels(first.captureResolution)
        );

        Snapshot recording = startAndAwaitRecording(false, 0L);
        assertEquals(BindLadder.Configuration.R0, recording.configuration);
        assertEquals("the still stream of a recording is bound for no requirement", "0x0", recording.boundRequirement);
        assertEquals("and is the default one", first.captureResolution, recording.captureResolution);
        assertEquals("the session's requirement is kept", upgraded.stillRequirement, recording.stillRequirement);

        Report plain = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals(story(), "picture", plain.type);
        Picture small = SessionRig.read(plain.detail, false);
        assertTrue("under the default budget: " + small, small.pixels() < StillSizePolicy.DEFAULT_PIXEL_BUDGET);
        double wanted = (double) recording.rectangleWidth / recording.rectangleHeight;
        assertEquals(
            "the shape of the rectangle: " + small,
            wanted,
            (double) small.displayedWidth() / small.displayedHeight(),
            wanted * 0.01
        );

        Report large = rig.captureAndAwait(StillCaptureOptions.of(null, 4000, 3000));
        assertEquals(story(), "picture", large.type);
        Picture notLarger = SessionRig.read(large.detail, false);
        Snapshot after = rig.snapshot();
        assertEquals("nothing was rebound for the larger request\n" + story(), recording.generation, after.generation);
        assertTrue(
            "nothing was scaled up: " + notLarger + " from a crop of " + recording.captureCrop,
            notLarger.pixels() <= (long) recording.captureCrop.width() * recording.captureCrop.height()
        );
        assertEquals("the requirement is neither used nor changed", upgraded.stillRequirement, after.stillRequirement);
        assertEquals(State.RECORDING, state());

        SystemClock.sleep(600L);
        assertPlayable(stopAndAwaitFile(), recording, 500L, 12_000L);
        Snapshot idle = awaitIdleAfter(recording);
        assertEquals("the still stream the session had grown to is bound again", upgraded.captureResolution, idle.captureResolution);
        assertEquals(upgraded.boundRequirement, idle.boundRequirement);
        assertEquals(upgraded.stillRequirement, idle.stillRequirement);
        assertEveryCallSettledOnce();
    }

    /** Seam: the three-stream combination cannot be bound. The recording runs on two; a capture is refused. */
    @Test
    public void r04_whereThreeStreamsCannotBeBoundTheRecordingRunsWithoutAStillStreamAndACaptureIsRefused() throws Exception {
        rig.startAndAwaitReady(config(false));
        Snapshot before = rig.snapshot();
        rig.failR0 = true;
        int attempts = rig.bindAttempts.size();
        Snapshot recording = startAndAwaitRecording(false, 0L);
        assertEquals(
            "both steps were tried, in order\n" + story(),
            java.util.Arrays.asList(BindLadder.Configuration.R0, BindLadder.Configuration.R1),
            new ArrayList<>(rig.bindAttempts.subList(attempts, rig.bindAttempts.size()))
        );
        assertEquals(BindLadder.Configuration.R1, recording.configuration);
        assertEquals(GenerationEvidence.Reason.RECORDING, recording.reason);
        assertNull(recording.captureResolution);
        assertNotNull(recording.videoResolution);

        Report refused = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals("pictureError", refused.type);
        assertEquals(CameraXPreviewSession.ERROR_CAPTURE_WHILE_RECORDING_UNAVAILABLE, refused.detail);
        assertEquals("the recording goes on", State.RECORDING, state());

        SystemClock.sleep(1_200L);
        assertPlayable(stopAndAwaitFile(), recording, 800L, 8_000L);
        rig.failR0 = false;
        Snapshot idle = awaitIdleAfter(recording);
        assertEquals(before.configuration, idle.configuration);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals(0, rig.hostReports("previewFailed"));
        assertEveryCallSettledOnce();
    }

    /** Seam: neither combination can be bound. The start is rejected and the idle preview is bound again. */
    @Test
    public void r05_whenNoRecordingUseCasesCanBeBoundTheStartIsRejectedAndTheIdlePreviewReturns() throws Exception {
        rig.startAndAwaitReady(config(false));
        Snapshot before = rig.snapshot();
        rig.failR0 = true;
        rig.failR1 = true;
        String outcome = await(startRecording(false, 0L), SETTLE_MS);
        assertTrue(
            outcome + "\n" + story(),
            outcome.startsWith(
                "rejected " + RecordingController.ERROR_START_FAILED_PREFIX + CameraXPreviewSession.ERROR_RECORDING_SET_PREFIX
            )
        );
        assertTrue("the reason is the last step's: " + outcome, outcome.contains("test: R1 cannot be bound"));
        assertEquals(State.IDLE, state());
        assertEquals("no recorder was asked to start", 0, rig.recorderStarts.get());
        assertEquals("no file was reserved", 0, videoNames().length);

        Snapshot idle = rig.awaitReadyAfter(before.generation);
        assertEquals(0L, idle.recordingGeneration);
        assertEquals(GenerationEvidence.Reason.RECORDING_END, idle.reason);
        assertEquals(before.configuration, idle.configuration);
        assertEquals("the preview did not fail for it", 0, rig.hostReports("previewFailed"));
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals("rejected " + RecordingController.ERROR_NOT_RECORDING, await(stopRecording(), SETTLE_MS));

        // The next recording, on a camera that can, is an ordinary one.
        rig.failR0 = false;
        rig.failR1 = false;
        Snapshot recording = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(1_200L);
        assertPlayable(stopAndAwaitFile(), recording, 800L, 8_000L);
        assertEveryCallSettledOnce();
    }

    /**
     * The permission is gone between the check and the use: the host says "granted", the test APK
     * holds no microphone permission, and CameraX itself refuses the audio. The start is rejected,
     * its file removed, and the preview is as it was.
     */
    @Test
    public void r06_aMicrophonePermissionThatIsGoneWhenTheRecorderStartsRejectsTheStartAndLeavesNoFile() throws Exception {
        rig.startAndAwaitReady(config(true));
        Snapshot before = rig.snapshot();
        host.granted = true;
        String outcome = await(startRecording(false, 0L), SETTLE_MS);
        assertEquals(
            story(),
            "rejected " + RecordingController.ERROR_START_FAILED_PREFIX + RecordingController.ERROR_MICROPHONE_NOT_GRANTED,
            outcome
        );
        assertEquals(State.IDLE, state());
        assertEquals("nothing was recorded without the audio that was asked for", 0, rig.recorderStarts.get());
        assertEquals("the reserved file is gone", 0, videoNames().length);
        assertFalse(rig.callOnMain(() -> controller.hasRetainedOutcome()));

        Snapshot idle = rig.awaitReadyAfter(before.generation);
        assertEquals(0L, idle.recordingGeneration);
        assertEquals(before.configuration, idle.configuration);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals("rejected " + RecordingController.ERROR_NOT_RECORDING, await(stopRecording(), SETTLE_MS));
        assertEquals(0, rig.hostReports("previewFailed"));
        assertEveryCallSettledOnce();
    }

    /**
     * The permission dialog: the recording is claimed before it, its pause and resume and its
     * answer come in either order, and the recording goes on only on a preview that is resumed
     * and ready. The host stands in for the dialog; that the flow reaches the recorder is seen by
     * CameraX's own refusal of the audio (the test APK has no microphone permission).
     */
    @Test
    public void r07_thePermissionAnswerAndTheResumeComeInEitherOrderAndADenialLeavesEverythingUsable() throws Exception {
        rig.startAndAwaitReady(config(true));
        String refusedByCamerax =
            "rejected " + RecordingController.ERROR_START_FAILED_PREFIX + RecordingController.ERROR_MICROPHONE_NOT_GRANTED;

        // Not declared: no dialog, the app has to change.
        host.declared = false;
        host.granted = false;
        assertEquals("rejected " + RecordingController.ERROR_MICROPHONE_NOT_DECLARED, await(startRecording(false, 0L), SETTLE_MS));
        assertEquals(0, host.microphoneRequests.get());
        assertEquals(State.IDLE, state());
        host.declared = true;

        // The answer first, then the resume.
        String first = startRecording(false, 0L);
        awaitState(State.AWAITING_PERMISSION, 2_000L);
        assertEquals(1, host.microphoneRequests.get());
        assertEquals(
            "claimed before the dialog",
            "rejected " + RecordingController.ERROR_ALREADY_RECORDING,
            await(startRecording(false, 0L), SETTLE_MS)
        );
        Snapshot shown = rig.snapshot();
        rig.onMain(() -> {
            controller.onHostPause(rig.session);
            rig.session.onHostPause();
        });
        assertEquals("the pause of the dialog does not end the wait", State.AWAITING_PERMISSION, state());
        assertUnsettled(first);
        host.granted = true;
        rig.onMain(() -> controller.onMicrophoneAnswer());
        assertEquals(State.PREPARING, state());
        SystemClock.sleep(400L);
        assertEquals("nothing is bound for it while the preview is paused", 0L, rig.snapshot().recordingClaim);
        assertUnsettled(first);
        rig.resume();
        assertEquals(story(), refusedByCamerax, await(first, SETTLE_MS));
        assertTrue(
            "the recording use cases were bound once the preview was back\n" + story(),
            rig.indexOfStep("binding the recording use cases", 0) >= 0
        );
        assertTrue(rig.snapshot().generation > shown.generation);
        rig.waitUntil(
            "an idle, ready preview after the refused start",
            SessionRig.READY_TIMEOUT_MS,
            () -> rig.session.notReadyToRecord() == null
        );

        // The resume first, then the answer.
        host.granted = false;
        String second = startRecording(false, 0L);
        awaitState(State.AWAITING_PERMISSION, 2_000L);
        assertEquals(2, host.microphoneRequests.get());
        Snapshot beforeDialog = rig.snapshot();
        rig.onMain(() -> {
            controller.onHostPause(rig.session);
            rig.session.onHostPause();
        });
        rig.resume();
        rig.awaitReadyAfter(beforeDialog.generation);
        assertEquals(State.AWAITING_PERMISSION, state());
        assertUnsettled(second);
        int steps = rig.steps.size();
        host.granted = true;
        rig.onMain(() -> controller.onMicrophoneAnswer());
        assertEquals(story(), refusedByCamerax, await(second, SETTLE_MS));
        assertTrue(rig.indexOfStep("binding the recording use cases", steps) >= 0);
        rig.waitUntil("an idle, ready preview", SessionRig.READY_TIMEOUT_MS, () -> rig.session.notReadyToRecord() == null);

        // A denial: the answer finds the permission not granted.
        host.granted = false;
        String third = startRecording(false, 0L);
        awaitState(State.AWAITING_PERMISSION, 2_000L);
        int before = rig.steps.size();
        rig.onMain(() -> controller.onMicrophoneAnswer());
        assertEquals("rejected " + RecordingController.ERROR_MICROPHONE_DENIED, await(third, SETTLE_MS));
        assertEquals(State.IDLE, state());
        assertEquals("nothing was bound for a denied recording", -1, rig.indexOfStep("binding the recording use cases", before));
        assertTrue("the preview was not touched", rig.ready());
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);

        // An answer that nobody waits for - a late or a repeated one - starts nothing and settles nothing.
        host.granted = true;
        int settledBefore = host.settled.size();
        rig.onMain(() -> controller.onMicrophoneAnswer());
        SystemClock.sleep(300L);
        assertEquals(State.IDLE, state());
        assertEquals(settledBefore, host.settled.size());
        assertEquals(0, rig.recorderStarts.get());
        assertEquals(0, videoNames().length);
        assertEveryCallSettledOnce();
    }

    /** REC-U03 on a camera: the pause stops the recording first; its file is collected after the resume. */
    @Test
    public void r08_aPauseDuringARecordingEndsItAndItsFileIsCollectedAfterTheResume() throws Exception {
        rig.startAndAwaitReady(config(false));
        Snapshot recording = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(1_500L);
        final State[] inTheSameTurn = new State[1];
        rig.onMain(() -> {
            // As the plugin does: the recorder is asked to stop, then the camera goes, in one turn.
            controller.onHostPause(rig.session);
            inTheSameTurn[0] = controller.state();
            rig.session.onHostPause();
        });
        assertEquals("the stop was asked for before the camera was released", State.FINALIZING, inTheSameTurn[0]);
        assertTrue("the stop came before the release\n" + story(), host.lines.toString().contains("stop requested (pause)"));
        awaitState(State.IDLE, 8_000L);
        assertTrue(rig.callOnMain(() -> controller.hasRetainedOutcome()));
        assertFalse("paused: nothing is bound", rig.ready());

        rig.resume();
        Snapshot resumed = rig.awaitReadyAfter(recording.generation);
        assertEquals(0L, resumed.recordingGeneration);
        assertEquals("the resume bound the idle use cases, not the end of the recording", GenerationEvidence.Reason.RESUME, resumed.reason);
        assertEquals(BindLadder.Configuration.I0, resumed.configuration);

        assertPlayable(stopAndAwaitFile(), recording, 1_000L, 6_000L);
        assertEquals("rejected " + RecordingController.ERROR_NOT_RECORDING, await(stopRecording(), SETTLE_MS));
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);

        // And a recording after it is an ordinary one, in a file of its own.
        Snapshot next = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(1_000L);
        assertPlayable(stopAndAwaitFile(), next, 700L, 6_000L);
        assertEquals("two files, two names", 2, videoNames().length);
        assertEveryCallSettledOnce();
    }

    /** REC-E04 at the level of the session: the preview is stopped, the file is collected afterwards, once. */
    @Test
    public void r09_stoppingThePreviewDuringARecordingKeepsItsFileForTheNextStop() throws Exception {
        rig.startAndAwaitReady(config(false));
        Snapshot recording = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(1_500L);
        rig.onMain(() -> {
            // stop(): the recorder is asked to stop, then the session is closed, in one turn.
            CameraXPreviewSession ending = rig.session;
            controller.onPreviewStopping(ending);
            rig.session = null;
            ending.close(false);
        });
        // The preview's stop() did not wait for the file. The stop of the recording gets it.
        String stop = stopRecording();
        String outcome = await(stop, SETTLE_MS);
        assertTrue(outcome + "\n" + story(), outcome.startsWith("resolved /"));
        assertPlayable(outcome.substring("resolved ".length()), recording, 1_000L, 6_000L);
        assertEquals(State.IDLE, state());
        assertEquals(
            "with no preview and nothing left",
            "rejected " + RecordingController.ERROR_NOT_RUNNING,
            await(stopRecording(), SETTLE_MS)
        );
        assertEquals("rejected " + RecordingController.ERROR_NOT_RUNNING, await(startRecording(false, 0L), SETTLE_MS));

        // A new preview records again; the first file is not written over.
        rig.startAndAwaitReady(config(false));
        Snapshot next = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(1_000L);
        String second = stopAndAwaitFile();
        assertNotEquals(outcome.substring("resolved ".length()), second);
        assertPlayable(second, next, 700L, 6_000L);
        assertPlayable(outcome.substring("resolved ".length()), recording, 1_000L, 6_000L);
        assertEveryCallSettledOnce();
    }

    /**
     * GEO-E02 for a recording, with D13: what is recorded keeps the framing and the orientation it
     * started with. Seam: the display rotation (the host activity is held in portrait), turned
     * with the rectangle unchanged - the case that the dimensions alone do not show.
     */
    @Test
    public void r10_aTurnDuringARecordingChangesNothingOfItUntilItEndsAndACaptureIsRefusedMeanwhile() throws Exception {
        rig.startAndAwaitReady(config(false));
        Snapshot upright = rig.snapshot();
        Snapshot recording = startAndAwaitRecording(false, 0L);
        assertFalse(recording.geometryStale);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);

        final int turned = upright.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
        rig.rotationOverride = turned;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        rig.waitUntil("the preview follows the display", 3_000L, () -> rig.session.snapshot().previewTargetRotation == turned);
        Snapshot stale = rig.snapshot();
        assertEquals("no generation was opened for the turn\n" + story(), recording.generation, stale.generation);
        assertTrue(stale.geometryStale);
        assertEquals("the video keeps the rotation it was bound with", recording.videoTargetRotation, stale.videoTargetRotation);
        assertEquals(recording.videoRotationDegrees, stale.videoRotationDegrees);
        assertEquals(recording.videoCrop, stale.videoCrop);
        assertEquals("and so does the view port", recording.viewPortRotation, stale.viewPortRotation);
        assertEquals(State.RECORDING, state());

        Report refused = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals("pictureError", refused.type);
        assertEquals(CameraXPreviewSession.ERROR_CAPTURE_GEOMETRY_CHANGED, refused.detail);
        assertEquals("the recording goes on", State.RECORDING, state());

        // Turned back: the geometry is the recording's again, and so a picture is possible again.
        rig.rotationOverride = upright.viewPortRotation;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        rig.waitUntil(
            "the preview follows the display back",
            3_000L,
            () -> rig.session.snapshot().previewTargetRotation == upright.viewPortRotation
        );
        assertFalse(rig.snapshot().geometryStale);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);

        // Turned again, and ended while turned: the idle use cases are bound for the display as it is now.
        rig.rotationOverride = turned;
        rig.onMain(() -> rig.session.requestGeometryCheck());
        rig.waitUntil("the preview follows the display", 3_000L, () -> rig.session.snapshot().previewTargetRotation == turned);
        SystemClock.sleep(800L);
        String path = stopAndAwaitFile();
        assertPlayable(path, recording, 800L, 12_000L);
        Snapshot idle = awaitIdleAfter(recording);
        assertEquals("the turn is applied when the recording has ended\n" + story(), turned, idle.viewPortRotation);
        assertEquals(turned, idle.captureTargetRotation);
        assertFalse(idle.geometryStale);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals("one recording generation and one idle generation after it", recording.generation + 1, idle.generation);
        assertEveryCallSettledOnce();
    }

    /** Seams: a flash unit and its answers. The light of a recording is the recording's own. */
    @Test
    public void r11_theLightOfARecordingIsLitAfterItStartedAndPutOutWhenItEndsAndNeverTouchesATorchThatWasAskedFor() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        rig.startAndAwaitReady(config(false));

        // Off before: lit by the recording, put out at its end.
        int requests = rig.torchRequests.size();
        Snapshot recording = startAndAwaitRecording(true, 0L);
        rig.waitUntil("the light is asked for", 2_000L, () -> rig.session.snapshot().recordingLight);
        assertEquals("one request, for light\n" + rig.torchRequests, requests + 1, rig.torchRequests.size());
        assertTrue(rig.lastTorchRequest().on);
        assertEquals("the flash mode is not the recording's to change", "off", rig.snapshot().flashMode);
        SystemClock.sleep(1_000L);
        stopAndAwaitFile();
        assertEquals("one more request, for darkness\n" + rig.torchRequests, requests + 2, rig.torchRequests.size());
        assertFalse(rig.lastTorchRequest().on);
        awaitIdleAfter(recording);
        assertFalse(rig.snapshot().recordingLight);
        SystemClock.sleep(300L);
        assertEquals("the idle preview does not light it again", requests + 2, rig.torchRequests.size());

        // Without withFlash: no request at all.
        recording = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(1_000L);
        stopAndAwaitFile();
        awaitIdleAfter(recording);
        assertEquals(requests + 2, rig.torchRequests.size());

        // The torch is the flash mode already: it stays lit through the recording and after it.
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        recording = startAndAwaitRecording(true, 0L);
        assertFalse("the recording does not own a torch that was asked for", recording.recordingLight);
        assertTrue("lit on the recording's camera: " + rig.torchRequests, rig.lastTorchRequest().on);
        SystemClock.sleep(1_000L);
        stopAndAwaitFile();
        Snapshot idle = awaitIdleAfter(recording);
        assertEquals("torch", idle.flashMode);
        assertTrue("and still lit afterwards: " + rig.torchRequests, rig.lastTorchRequest().on);
        assertEquals("flash", rig.setFlashModeAndAwait("off").type);

        // The caller makes the torch the flash mode while the recording's light is on: the torch
        // is the caller's from then on, and the end of the recording does not put it out.
        recording = startAndAwaitRecording(true, 0L);
        rig.waitUntil("the light is asked for", 2_000L, () -> rig.session.snapshot().recordingLight);
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        int taken = rig.torchRequests.size();
        SystemClock.sleep(1_000L);
        stopAndAwaitFile();
        idle = awaitIdleAfter(recording);
        assertEquals("torch", idle.flashMode);
        int darkness = 0;
        synchronized (rig.torchRequests) {
            for (TorchRequest request : rig.torchRequests.subList(taken, rig.torchRequests.size())) {
                darkness += request.on ? 0 : 1;
            }
        }
        assertEquals("nobody asked for darkness after the caller asked for the torch: " + rig.torchRequests, 0, darkness);
        assertTrue(rig.lastTorchRequest().on);
        assertEquals("flash", rig.setFlashModeAndAwait("off").type);

        // A torch that fails: the recording does not.
        rig.torchHandling = Handling.FAIL;
        recording = startAndAwaitRecording(true, 0L);
        SystemClock.sleep(1_000L);
        assertEquals(State.RECORDING, state());
        assertPlayable(stopAndAwaitFile(), recording, 300L, 6_000L);
        awaitIdleAfter(recording);

        // An answer that comes after the recording has ended lights nothing.
        rig.torchHandling = Handling.HOLD;
        recording = startAndAwaitRecording(true, 0L);
        rig.waitUntil("the light is asked for", 2_000L, () -> rig.session.snapshot().recordingLight);
        TorchRequest held = rig.lastTorchRequest();
        assertTrue(held.on);
        SystemClock.sleep(1_000L);
        stopAndAwaitFile();
        awaitIdleAfter(recording);
        int afterTheEnd = rig.torchRequests.size();
        assertFalse("the last request was for darkness", rig.lastTorchRequest().on);
        held.answer.succeed(null);
        SystemClock.sleep(400L);
        assertEquals("the late answer asked for nothing\n" + rig.torchRequests, afterTheEnd, rig.torchRequests.size());
        assertFalse(rig.snapshot().recordingLight);

        // A pause with the light on: it goes out with the camera and is not lit again by the resume.
        rig.torchHandling = Handling.SUCCEED;
        recording = startAndAwaitRecording(true, 0L);
        rig.waitUntil("the light is asked for", 2_000L, () -> rig.session.snapshot().recordingLight);
        SystemClock.sleep(1_000L);
        rig.onMain(() -> {
            controller.onHostPause(rig.session);
            rig.session.onHostPause();
        });
        assertFalse("put out when the camera was released: " + rig.torchRequests, rig.lastTorchRequest().on);
        awaitState(State.IDLE, 8_000L);
        int paused = rig.torchRequests.size();
        rig.resume();
        rig.awaitReadyAfter(recording.generation);
        SystemClock.sleep(300L);
        assertEquals("not lit again: " + rig.torchRequests, paused, rig.torchRequests.size());
        stopAndAwaitFile();

        // A lens without a flash unit: nothing is asked of it.
        rig.flashUnitOverride = false;
        rig.stop();
        rig.startAndAwaitReady(config(false));
        int none = rig.torchRequests.size();
        recording = startAndAwaitRecording(true, 0L);
        SystemClock.sleep(1_000L);
        assertFalse(rig.snapshot().recordingLight);
        stopAndAwaitFile();
        assertEquals(none, rig.torchRequests.size());
        assertEveryCallSettledOnce();
    }

    /**
     * Who has the camera keeps it. A recording does not start over a picture, a sample or a flash
     * mode change that is under way, and those end as if it had not been asked for; a picture that
     * is under way when a recording ends is delivered before the idle use cases are bound.
     */
    @Test
    public void r12_aRecordingDoesNotStartOverWorkThatIsUnderWayAndAPictureInFlightAtItsEndIsDeliveredFirst() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        rig.startAndAwaitReady(config(false));

        // A picture under way.
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        holdTheNextPicture(reached, release);
        rig.capture(StillCaptureOptions.of(null, null, null));
        assertTrue("the capture is under way", reached.await(10, TimeUnit.SECONDS));
        assertEquals("rejected " + CameraXPreviewSession.ERROR_RECORD_WHILE_CAPTURE, await(startRecording(false, 0L), SETTLE_MS));
        assertEquals(State.IDLE, state());
        release.countDown();
        assertEquals("picture", rig.next(15_000L).type);

        // A sample under way.
        rig.withholdAnalysisFrames = true;
        rig.sample(85);
        rig.waitUntil("the sample waits for a frame", 2_000L, () -> rig.session.snapshot().sampleInFlight);
        assertEquals("rejected " + CameraXPreviewSession.ERROR_RECORD_WHILE_SAMPLE, await(startRecording(false, 0L), SETTLE_MS));
        rig.withholdAnalysisFrames = false;
        assertEquals("sample", rig.nextSample(6_000L).type);

        // A flash mode change under way.
        rig.torchHandling = Handling.HOLD;
        rig.setFlashMode("torch");
        rig.waitUntil("the change waits for the camera", 2_000L, () -> rig.session.snapshot().flashChangePending);
        assertEquals("rejected " + CameraXPreviewSession.ERROR_RECORD_WHILE_FLASH, await(startRecording(false, 0L), SETTLE_MS));
        rig.lastTorchRequest().answer.succeed(null);
        assertEquals("flash", rig.nextFlash(SessionRig.READY_TIMEOUT_MS).type);
        rig.torchHandling = Handling.SUCCEED;
        assertEquals("flash", rig.setFlashModeAndAwait("off").type);
        assertEquals("nothing was bound for the three starts that were turned away", 0, rig.recorderStarts.get());
        assertEquals(-1, rig.indexOfStep("binding the recording use cases", 0));

        // A picture under way when the recording ends.
        Snapshot recording = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(1_000L);
        reached = new CountDownLatch(1);
        release = new CountDownLatch(1);
        holdTheNextPicture(reached, release);
        rig.capture(StillCaptureOptions.of(null, null, null));
        assertTrue("the capture is under way", reached.await(10, TimeUnit.SECONDS));
        String stop = stopRecording();
        awaitState(State.IDLE, SETTLE_MS);
        Snapshot waiting = rig.snapshot();
        assertEquals("the recording's generation stays bound for the picture\n" + story(), recording.generation, waiting.generation);
        assertEquals("and is nobody's recording any more", 0L, waiting.recordingClaim);
        assertTrue(rig.indexOfStep("idle use cases deferred", 0) >= 0);
        assertUnsettled(stop);
        release.countDown();
        Report picture = rig.next(15_000L);
        assertEquals(story(), "picture", picture.type);
        String path = awaitFileOf(stop);
        Snapshot idle = awaitIdleAfter(recording);
        assertEquals(GenerationEvidence.Reason.RECORDING_END, idle.reason);
        assertEquals("one idle generation, bound once", recording.generation + 1, idle.generation);
        assertPlayable(path, recording, 500L, 12_000L);
        assertEveryCallSettledOnce();
    }

    private void holdTheNextPicture(final CountDownLatch reached, final CountDownLatch release) {
        rig.atSourceJpeg = () -> {
            rig.atSourceJpeg = null;
            reached.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        };
    }

    /** A host that is destroyed: what waits is settled once, and the recorder's late report changes nothing. */
    @Test
    public void r13_aDestroyedHostSettlesWhatWaitsOnceAndALateFinalizeChangesNothing() throws Exception {
        rig.startAndAwaitReady(config(false));
        startAndAwaitRecording(false, 0L);
        SystemClock.sleep(800L);
        final String stop = "stop" + (++calls);
        issued.add(stop);
        rig.onMain(() -> {
            // A stop that is still waiting for its file when the activity goes.
            controller.stop(stop, true);
            controller.onDestroy();
            CameraXPreviewSession ended = rig.session;
            rig.session = null;
            ended.close(true);
        });
        assertEquals("rejected " + RecordingController.ERROR_DESTROYED, await(stop, SETTLE_MS));
        assertEquals(State.IDLE, state());
        // The recorder finishes on its own and reports to a controller that has let go of its host.
        long deadline = SystemClock.uptimeMillis() + 8_000L;
        while (events.finalized.isEmpty() && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50L);
        }
        assertEquals("the recorder reported its end\n" + story(), 1, events.finalized.size());
        SystemClock.sleep(300L);
        assertFalse(rig.callOnMain(() -> controller.hasRetainedOutcome()));
        assertEquals("nothing can be started on a destroyed host", State.IDLE, state());
        assertEveryCallSettledOnce();
    }

    /** Ten recordings in a row on one preview: ten files, and nothing that grows with their number. */
    @Test
    public void r14_tenRecordingsInARowGiveTenPlayableFilesAndLeaveNothingBehind() throws Exception {
        rig.startAndAwaitReady(config(false));
        Set<String> paths = new LinkedHashSet<>();
        int threadsAfterWarmUp = -1;
        int mostThreads = 0;
        long firstGeneration = rig.snapshot().generation;
        for (int cycle = 1; cycle <= 10; cycle++) {
            rig.waitUntil(
                "an idle, ready preview before recording " + cycle,
                SessionRig.READY_TIMEOUT_MS,
                () -> rig.session.notReadyToRecord() == null
            );
            Snapshot recording = startAndAwaitRecording(false, 0L);
            SystemClock.sleep(900L);
            String path = stopAndAwaitFile();
            assertTrue("a name of its own: " + path, paths.add(path));
            assertPlayable(path, recording, 600L, 6_000L);
            awaitIdleAfter(recording);
            int threads = Thread.getAllStackTraces().size();
            Log.i(TAG, "r14: after recording " + cycle + ": " + threads + " threads, generation " + rig.snapshot().generation);
            if (cycle == 3) {
                threadsAfterWarmUp = threads;
            } else if (cycle > 3) {
                mostThreads = Math.max(mostThreads, threads);
            }
        }
        assertEquals(10, videoNames().length);
        assertEquals("two generations per recording and none besides", firstGeneration + 20, rig.snapshot().generation);
        assertEquals("ten recorders were started", 10, rig.recorderStarts.get());
        assertEquals("ten recordings were finalised, each once\n" + events.finalized, 10, new LinkedHashSet<>(events.finalized).size());
        assertEquals(10, events.finalized.size());
        assertTrue(
            "threads do not grow with the number of recordings: " +
                threadsAfterWarmUp +
                " after the third, at most " +
                mostThreads +
                " after that",
            mostThreads <= threadsAfterWarmUp + 4
        );
        assertEquals(0, rig.callOnMain(() -> controller.abandonedCount()).intValue());
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals("sample", rig.sampleAndAwait(85).type);
        assertEquals(0, rig.hostReports("previewFailed"));
        assertEveryCallSettledOnce();
    }

    /**
     * A start made from inside the answer of the stop. The stop call is answered when the idle
     * preview is back, so the camera can be used by the very next call: the start is accepted and
     * records, and what the stop delivered is not lost.
     */
    @Test
    public void r15_aStartFromInsideTheAnswerOfTheStopIsAcceptedAndRecordsAndBothFilesAreKept() throws Exception {
        rig.startAndAwaitReady(config(false));
        Snapshot recording = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(900L);
        final String reentrant = "start" + (++calls);
        issued.add(reentrant);
        final Snapshot[] atTheAnswer = new Snapshot[1];
        host.atStopResolved = () -> {
            atTheAnswer[0] = rig.session.snapshot();
            controller.start(reentrant, false, 0L, rig.session);
        };
        String path = stopAndAwaitFile();
        assertNotNull(atTheAnswer[0]);
        assertTrue("the idle preview shows frames when the stop is answered\n" + story(), atTheAnswer[0].ready);
        assertEquals("and the generation of the recording is gone", 0L, atTheAnswer[0].recordingGeneration);
        assertEquals(story(), "resolved", await(reentrant, SETTLE_MS));
        Snapshot next = rig.snapshot();
        assertNotEquals("the start made from inside the answer records\n" + story(), 0L, next.recordingGeneration);
        SystemClock.sleep(900L);
        String second = stopAndAwaitFile();
        assertNotEquals(path, second);
        assertPlayable(second, next, 600L, 6_000L);
        assertPlayable(path, recording, 600L, 6_000L);
        assertEquals(
            java.util.Arrays.asList(recording.recordingGeneration + ":ERROR_NONE", next.recordingGeneration + ":ERROR_NONE"),
            events.finalized
        );
        assertEveryCallSettledOnce();
    }

    /**
     * REC-I01. Seams: the recorder's Finalize is withheld, and one that reports a failed encoder is
     * injected. Both are paths a healthy emulator camera does not take; everything else is real.
     */
    @Test
    public void r16_aFinalizeThatDoesNotComeAndOneThatReportsAFailedEncoderBothLeaveAWorkingPreviewAndNoFile() throws Exception {
        rig.startAndAwaitReady(config(false));

        // (a) The Finalize does not come: the deadline decides.
        Snapshot recording = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(1_000L);
        assertEquals(1, videoNames().length);
        events.withholdFinalize = true;
        long asked = SystemClock.uptimeMillis();
        String stop = stopRecording();
        assertEquals(State.FINALIZING, state());
        assertEquals(story(), "rejected " + RecordingController.ERROR_FINALIZE_TIMEOUT, await(stop, SETTLE_MS));
        long waited = SystemClock.uptimeMillis() - asked;
        assertTrue(
            "the deadline is 5 s: " + waited + " ms",
            waited >= RecordingController.RECORD_FINALIZE_TIMEOUT_MS - 100L && waited < 7_500L
        );
        assertEquals(State.IDLE, state());
        assertFalse("the error went to the stop that waited; nothing is kept", rig.callOnMain(() -> controller.hasRetainedOutcome()));
        assertEquals("the recording is remembered for its file only", 1, rig.callOnMain(() -> controller.abandonedCount()).intValue());
        assertEquals("its file is the recorder's until the recorder reports", 1, videoNames().length);

        // The idle preview is back, and works, although the recorder never reported.
        Snapshot idle = awaitIdleAfter(recording);
        assertEquals(GenerationEvidence.Reason.RECORDING_END, idle.reason);
        assertEquals("sample", rig.sampleAndAwait(85).type);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals("rejected " + RecordingController.ERROR_NOT_RECORDING, await(stopRecording(), SETTLE_MS));

        // The Finalize arrives after all: its file is deleted and nothing else changes.
        rig.waitUntil("the recorder finalised", 8_000L, () -> !events.withheld.isEmpty());
        assertEquals(recording.recordingGeneration, events.withheld.get(0)[0]);
        events.withholdFinalize = false;
        int settled = host.settled.size();
        rig.onMain(() -> events.deliverWithheld());
        assertEquals("the abandoned file is gone", 0, videoNames().length);
        assertEquals(0, rig.callOnMain(() -> controller.abandonedCount()).intValue());
        assertEquals(State.IDLE, state());
        assertEquals("nothing was settled by it", settled, host.settled.size());
        assertEquals("no generation was begun by it", idle.generation, rig.snapshot().generation);
        assertFalse(rig.callOnMain(() -> controller.hasRetainedOutcome()));

        // (b) An encoder that fails while recording: the error is kept for the stop, the preview returns.
        Snapshot second = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(1_000L);
        final long id = second.recordingGeneration;
        rig.onMain(() -> controller.onFinalized(id, RecordingResult.ERROR_ENCODING_FAILED, RecordingResult.AUDIO_STATE_DISABLED));
        assertEquals(State.IDLE, state());
        assertTrue(rig.callOnMain(() -> controller.hasRetainedOutcome()));
        assertEquals("the file of a failed recording is removed", 0, videoNames().length);
        Snapshot after = awaitIdleAfter(second);
        assertEquals(GenerationEvidence.Reason.RECORDING_END, after.reason);
        assertEquals("sample", rig.sampleAndAwait(85).type);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals("rejected " + RecordingResult.ERROR_FAILED_PREFIX + "ERROR_ENCODING_FAILED", await(stopRecording(), SETTLE_MS));
        assertEquals("rejected " + RecordingController.ERROR_NOT_RECORDING, await(stopRecording(), SETTLE_MS));
        // The real recorder, closed by the controller, reports its own end: to nobody.
        rig.waitUntil("the real recorder finalised", 8_000L, () -> events.finalized.size() >= 2);
        SystemClock.sleep(300L);
        assertEquals(State.IDLE, state());
        assertEquals(after.generation, rig.snapshot().generation);
        assertEquals("no file comes back", 0, videoNames().length);

        // And the next recording is an ordinary one.
        Snapshot third = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(1_000L);
        assertPlayable(stopAndAwaitFile(), third, 700L, 6_000L);
        assertEquals(0, rig.hostReports("previewFailed"));
        assertEveryCallSettledOnce();
    }

    /**
     * The resize part of D13 and of GEO-E02. No seam: the container is given another shape while
     * the recorder runs, as a page does that changes its layout.
     */
    @Test
    public void r17_aResizeDuringARecordingChangesNothingOfItUntilItEndsAndTheNewRectangleIsAppliedThen() throws Exception {
        rig.startAndAwaitReady(config(false));
        Snapshot before = rig.snapshot();
        Snapshot recording = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(500L);

        final int width = before.rectangleWidth;
        final int height = (before.rectangleWidth * 2) / 3;
        resizeContainer(width, height);
        rig.waitUntil("the session sees the other rectangle", 3_000L, () -> rig.session.snapshot().geometryStale);
        SystemClock.sleep(300L);
        Snapshot stale = rig.snapshot();
        assertEquals("no generation was opened for the resize\n" + story(), recording.generation, stale.generation);
        assertEquals("the video keeps its framing", recording.videoCrop, stale.videoCrop);
        assertEquals(recording.videoRotationDegrees, stale.videoRotationDegrees);
        assertEquals(State.RECORDING, state());

        Report refused = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals("pictureError", refused.type);
        assertEquals(CameraXPreviewSession.ERROR_CAPTURE_GEOMETRY_CHANGED, refused.detail);
        assertEquals("the recording goes on", State.RECORDING, state());

        // Ended while resized: the file has the shape it was started with, the idle use cases the new one.
        SystemClock.sleep(700L);
        String path = stopAndAwaitFile();
        assertPlayable(path, recording, 800L, 12_000L);
        Snapshot idle = awaitIdleAfter(recording);
        assertEquals("the resize is applied when the recording has ended\n" + story(), height, idle.rectangleHeight);
        assertEquals(width, idle.rectangleWidth);
        assertFalse(idle.geometryStale);
        assertEquals("one recording generation and one idle generation after it", recording.generation + 1, idle.generation);
        Report picture = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals(story(), "picture", picture.type);
        Picture taken = SessionRig.read(picture.detail, false);
        double wanted = (double) width / height;
        assertEquals(
            "a picture of the new rectangle: " + taken,
            wanted,
            (double) taken.displayedWidth() / taken.displayedHeight(),
            wanted * 0.01
        );
        assertEquals("sample", rig.sampleAndAwait(85).type);
        assertEveryCallSettledOnce();
    }

    /**
     * The idle set that was bound before a recording is the one that comes back after it. Where the
     * analysis stream delivered nothing and samples are taken from the preview view, a recording
     * does not send the next sample through the wait for that stream again.
     */
    @Test
    public void r18_theReducedIdleSetOfBeforeARecordingIsTheOneThatIsBoundAfterIt() throws Exception {
        rig.withholdAnalysisFrames = true;
        rig.startAndAwaitReady(config(false));
        Snapshot first = rig.snapshot();
        assertEquals(BindLadder.Configuration.I0, first.configuration);
        rig.sample(85);
        assertEquals("captureSample did not receive a frame within 2000ms", rig.nextSample(4_000L).detail);
        Snapshot reduced = rig.awaitReadyAfter(first.generation);
        assertEquals(rig.timeline(), GenerationEvidence.Reason.SAMPLE_SOURCE, reduced.reason);
        assertEquals(BindLadder.Configuration.I1, reduced.configuration);

        Snapshot recording = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(1_000L);
        assertPlayable(stopAndAwaitFile(), recording, 300L, 6_000L);
        Snapshot idle = awaitIdleAfter(recording);
        assertEquals(GenerationEvidence.Reason.RECORDING_END, idle.reason);
        assertEquals(
            "the reduced set is bound again, not the one whose stream delivered nothing\n" + story(),
            BindLadder.Configuration.I1,
            idle.configuration
        );
        assertEquals("sample", rig.sampleAndAwait(85).type);
        assertEquals("and nothing is rebound for that sample", idle.generation, rig.snapshot().generation);
        assertEveryCallSettledOnce();
    }

    /**
     * What an app does next: a picture, or a sample, as soon as stopRecordVideo() has answered.
     * Camera1 served both. The stop call is answered when the idle preview shows frames again, so
     * neither meets the rebind that follows a recording.
     */
    @Test
    public void r19_whenTheStopIsAnsweredTheIdlePreviewIsBackAndAPictureOrASampleIsServedAtOnce() throws Exception {
        rig.startAndAwaitReady(config(false));
        for (int round = 0; round < 3; round++) {
            Snapshot recording = startAndAwaitRecording(false, 0L);
            SystemClock.sleep(700L);
            final Snapshot[] atTheAnswer = new Snapshot[1];
            host.atStopResolved = () -> atTheAnswer[0] = rig.session.snapshot();
            String path = stopAndAwaitFile();
            assertNotNull(atTheAnswer[0]);
            assertTrue("round " + round + ": the idle preview shows frames when the stop is answered\n" + story(), atTheAnswer[0].ready);
            assertEquals("round " + round, 0L, atTheAnswer[0].recordingGeneration);
            assertNotEquals("an idle generation after the recording's", recording.generation, atTheAnswer[0].generation);
            Report report = round == 1 ? rig.sampleAndAwait(85) : rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
            assertEquals("round " + round + ": served at once\n" + story(), round == 1 ? "sample" : "picture", report.type);
            assertPlayable(path, recording, 300L, 6_000L);
        }
        assertEveryCallSettledOnce();
    }

    /** How what is shown stops being what a recording was bound with. */
    private enum Change {
        /** The display is turned and the rectangle keeps its dimensions. */
        TURN,
        /** The rectangle gets another shape. */
        SHAPE
    }

    private void change(Change what, Snapshot before) {
        if (what == Change.TURN) {
            rig.rotationOverride = before.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
            rig.onMain(() -> rig.session.requestGeometryCheck());
        } else {
            resizeContainer(before.rectangleWidth, (before.rectangleWidth * 2) / 3);
        }
    }

    private void changeBack(Change what, Snapshot before) {
        if (what == Change.TURN) {
            rig.rotationOverride = before.viewPortRotation;
            rig.onMain(() -> rig.session.requestGeometryCheck());
        } else {
            resizeContainer(before.rectangleWidth, before.rectangleHeight);
        }
    }

    private void awaitStale(boolean stale) {
        rig.waitUntil(
            stale ? "the session sees that the geometry has changed" : "the geometry is the recording's again",
            3_000L,
            () -> rig.session.snapshot().geometryStale == stale
        );
    }

    /** Asks for a flash mode whose change the test holds, and for a picture, which then waits for it. */
    private void aPictureThatWaitsForTheFlash(String mode) {
        rig.torchHandling = Handling.HOLD;
        rig.setFlashMode(mode);
        rig.waitUntil("the change waits for the camera", 2_000L, () -> rig.session.snapshot().flashChangePending);
        rig.capture(StillCaptureOptions.of(null, null, null));
        rig.waitUntil("the picture waits for the change", 2_000L, () -> rig.session.snapshot().captureWaitsForFlash);
    }

    private void theFlashAnswers() {
        rig.lastTorchRequest().answer.succeed(null);
        assertEquals("the flash call has its own answer\n" + story(), "flash", rig.nextFlash(SessionRig.READY_TIMEOUT_MS).type);
    }

    /** The one report of a picture that waited: refused for the geometry, and nothing was asked of the camera. */
    private void assertRefusedBeforeTheShutter(String what, long shutterBefore) {
        Report refused = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(what + "\n" + story(), "pictureError", refused.type);
        assertEquals(what, CameraXPreviewSession.ERROR_CAPTURE_GEOMETRY_CHANGED, refused.detail);
        rig.expectNothing(700L);
        assertEquals(what + ": the camera was not asked for a picture", shutterBefore, rig.snapshot().shutterCalls);
        assertFalse(what + ": nothing waits any more", rig.snapshot().captureWaitsForFlash || rig.snapshot().captureWaitsForControls);
    }

    /**
     * D13 for a picture that waited. It was accepted while the geometry was the recording's, and
     * waits for a flash mode change; the display is turned, or the rectangle gets another shape,
     * before the camera answers. Seams: the flash unit, its held answers, and the turn.
     */
    @Test
    public void r20_aPictureThatWaitedForTheFlashIsRefusedWhenTheGeometryOfTheRecordingChangedMeanwhile() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        rig.startAndAwaitReady(config(false));
        for (Change what : Change.values()) {
            rig.torchHandling = Handling.SUCCEED;
            Snapshot before = rig.snapshot();
            Snapshot recording = startAndAwaitRecording(false, 0L);

            // Nothing changes while it waits: it is taken.
            long shutter = rig.snapshot().shutterCalls;
            aPictureThatWaitsForTheFlash("torch");
            theFlashAnswers();
            assertEquals(what + ", unchanged\n" + story(), "picture", rig.next(SessionRig.READY_TIMEOUT_MS).type);
            assertEquals(shutter + 1, rig.snapshot().shutterCalls);

            // The geometry changes while it waits: it is refused, once, and the recording goes on.
            aPictureThatWaitsForTheFlash("off");
            change(what, before);
            awaitStale(true);
            rig.expectNothing(300L);
            assertEquals("no shutter while it waits", shutter + 1, rig.snapshot().shutterCalls);
            theFlashAnswers();
            assertRefusedBeforeTheShutter(what + ", changed", shutter + 1);
            assertEquals(State.RECORDING, state());
            assertEquals("no generation was opened for it", recording.generation, rig.snapshot().generation);

            // Changed back, a picture can be taken: nothing was left behind by the one that was refused.
            changeBack(what, before);
            awaitStale(false);
            assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
            assertEquals(shutter + 2, rig.snapshot().shutterCalls);

            // The recording ends while the picture waits: the idle use cases wait for the picture too.
            aPictureThatWaitsForTheFlash("torch");
            change(what, before);
            awaitStale(true);
            SystemClock.sleep(500L);
            String stop = stopRecording();
            awaitState(State.IDLE, SETTLE_MS);
            assertEquals("the generation stays bound for the picture", recording.generation, rig.snapshot().generation);
            assertUnsettled(stop);
            rig.torchHandling = Handling.SUCCEED;
            theFlashAnswers();
            assertRefusedBeforeTheShutter(what + ", changed and ended", shutter + 2);
            String path = awaitFileOf(stop);
            Snapshot idle = awaitIdleAfter(recording);
            assertEquals("one idle generation, bound once", recording.generation + 1, idle.generation);
            assertFalse(idle.geometryStale);
            assertPlayable(path, recording, 1_000L, 25_000L);
            assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
            assertEquals("sample", rig.sampleAndAwait(85).type);
            assertEquals("flash", rig.setFlashModeAndAwait("off").type);
            changeBack(what, before);
            rig.awaitReadyAfter(idle.generation);
        }
        assertEveryCallSettledOnce();
    }

    /**
     * The other wait: the torch was lit before the recording, and the camera has not answered for
     * it on the recording's own use cases when the picture is asked for. The zoom is waited for
     * in the same place. Seams as in r20.
     */
    @Test
    public void r21_aPictureThatWaitedForTheTorchToComeBackIsRefusedWhenTheGeometryOfTheRecordingChangedMeanwhile() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        rig.controlsRestoreTimeoutMs = 20_000L;
        rig.startAndAwaitReady(config(false));
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        for (Change what : new Change[] { null, Change.TURN, Change.SHAPE }) {
            Snapshot before = rig.snapshot();
            rig.torchHandling = Handling.HOLD;
            Snapshot recording = startAndAwaitRecording(false, 0L);
            assertTrue("the torch is being brought back\n" + story(), rig.snapshot().controlsRestoring);
            long shutter = rig.snapshot().shutterCalls;
            rig.capture(StillCaptureOptions.of(null, null, null));
            rig.waitUntil("the picture waits for the torch", 2_000L, () -> rig.session.snapshot().captureWaitsForControls);
            if (what != null) {
                change(what, before);
                awaitStale(true);
            }
            rig.expectNothing(300L);
            assertEquals("no shutter while it waits", shutter, rig.snapshot().shutterCalls);
            rig.lastTorchRequest().answer.succeed(null);
            if (what == null) {
                assertEquals("unchanged\n" + story(), "picture", rig.next(SessionRig.READY_TIMEOUT_MS).type);
                assertEquals(shutter + 1, rig.snapshot().shutterCalls);
            } else {
                assertRefusedBeforeTheShutter(what + ", changed", shutter);
            }
            assertEquals(State.RECORDING, state());
            rig.torchHandling = Handling.SUCCEED;
            SystemClock.sleep(500L);
            assertPlayable(stopAndAwaitFile(), recording, 700L, 15_000L);
            Snapshot idle = awaitIdleAfter(recording);
            assertFalse(idle.geometryStale);
            assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
            if (what != null) {
                changeBack(what, before);
                rig.awaitReadyAfter(idle.generation);
            }
        }
        assertEveryCallSettledOnce();
    }

    /** A picture the camera was asked for already is delivered, whatever is turned right after. */
    @Test
    public void r22_aPictureThatTheCameraWasAskedForBeforeATurnIsDelivered() throws Exception {
        rig.startAndAwaitReady(config(false));
        final Snapshot before = rig.snapshot();
        Snapshot recording = startAndAwaitRecording(false, 0L);
        final long shutter = rig.snapshot().shutterCalls;
        final long[] asked = new long[1];
        rig.onMain(() -> {
            rig.session.takePicture(StillCaptureOptions.of(null, null, null));
            asked[0] = rig.session.snapshot().shutterCalls;
            rig.rotationOverride = before.viewPortRotation == Surface.ROTATION_0 ? Surface.ROTATION_90 : Surface.ROTATION_0;
            rig.session.requestGeometryCheck();
        });
        assertEquals("the camera was asked before the turn", shutter + 1, asked[0]);
        awaitStale(true);
        assertEquals(story(), "picture", rig.next(SessionRig.READY_TIMEOUT_MS).type);
        rig.expectNothing(500L);
        assertEquals(shutter + 1, rig.snapshot().shutterCalls);
        Report refused = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals("the next one is refused", CameraXPreviewSession.ERROR_CAPTURE_GEOMETRY_CHANGED, refused.detail);
        assertEquals(shutter + 1, rig.snapshot().shutterCalls);
        SystemClock.sleep(500L);
        assertPlayable(stopAndAwaitFile(), recording, 700L, 12_000L);
        assertFalse(awaitIdleAfter(recording).geometryStale);
        assertEveryCallSettledOnce();
    }

    /**
     * The light of a recording and the flash mode are two things. A still mode that is set while
     * the recording's light is lit, or on its way, says how pictures are taken: it asks the camera
     * for nothing and does not put the light out, also when it is {@code off}. {@code torch} makes
     * the lamp the caller's, and leaving {@code torch} puts it out. Seams as in r11.
     */
    @Test
    public void r23_aStillFlashModeLeavesTheLightOfARecordingAloneAndTheTorchTakesItOver() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        rig.startAndAwaitReady(config(false));

        // Lit already.
        int requests = rig.torchRequests.size();
        Snapshot recording = startAndAwaitRecording(true, 0L);
        rig.waitUntil("the light is asked for", 2_000L, () -> rig.session.snapshot().recordingLight);
        for (String mode : new String[] { "off", "on", "auto", "off" }) {
            assertEquals(mode, "flash", rig.setFlashModeAndAwait(mode).type);
            assertEquals(mode, rig.snapshot().flashMode);
            assertTrue(mode + ": the light is the recording's still", rig.snapshot().recordingLight);
        }
        assertEquals("nothing was asked of the lamp\n" + rig.torchRequests, requests + 1, rig.torchRequests.size());
        SystemClock.sleep(1_000L); // The first frame comes up to 0.4 s after the start.
        assertPlayable(stopAndAwaitFile(), recording, 500L, 12_000L);
        assertEquals("put out at the end of the recording\n" + rig.torchRequests, requests + 2, rig.torchRequests.size());
        assertFalse(rig.lastTorchRequest().on);
        awaitIdleAfter(recording);

        // Still on its way: the camera answers after the call for "off" has been answered.
        rig.torchHandling = Handling.HOLD;
        requests = rig.torchRequests.size();
        recording = startAndAwaitRecording(true, 0L);
        rig.waitUntil("the light is asked for", 2_000L, () -> rig.session.snapshot().recordingLight);
        TorchRequest onItsWay = rig.lastTorchRequest();
        assertTrue(onItsWay.on);
        assertEquals("flash", rig.setFlashModeAndAwait("off").type);
        assertFalse("answered without waiting for the light", onItsWay.answer.isDone());
        onItsWay.answer.succeed(null);
        SystemClock.sleep(600L);
        assertTrue("lit for the recording that asked for it", rig.snapshot().recordingLight);
        assertEquals("nothing else was asked of the lamp\n" + rig.torchRequests, requests + 1, rig.torchRequests.size());
        rig.torchHandling = Handling.SUCCEED;
        stopAndAwaitFile();
        assertFalse("put out at the end\n" + rig.torchRequests, rig.lastTorchRequest().on);
        awaitIdleAfter(recording);

        // The caller takes the lamp over and puts it out: the recording goes on without its light.
        recording = startAndAwaitRecording(true, 0L);
        rig.waitUntil("the light is asked for", 2_000L, () -> rig.session.snapshot().recordingLight);
        assertEquals("flash", rig.setFlashModeAndAwait("torch").type);
        assertTrue(rig.lastTorchRequest().on);
        assertEquals("flash", rig.setFlashModeAndAwait("off").type);
        assertFalse("out\n" + rig.torchRequests, rig.lastTorchRequest().on);
        assertEquals(State.RECORDING, state());
        SystemClock.sleep(1_000L); // The first frame comes up to 0.4 s after the start.
        assertPlayable(stopAndAwaitFile(), recording, 500L, 12_000L);
        assertFalse(rig.lastTorchRequest().on);
        awaitIdleAfter(recording);
        assertEveryCallSettledOnce();
    }

    /**
     * Audio that was asked for and is not in the file. The recorder reports its end without an
     * error then, and says what became of the audio next to it. Seam: the recording is started
     * without the audio the session gives it, so that a real recorder says, through the session's
     * own listener, that it had none.
     */
    @Test
    public void r24_aRecordingWithoutTheAudioThatWasAskedForIsAFailureAndTheNextOneIsNotAffected() throws Exception {
        rig.audioIsNotGiven = true;
        rig.startAndAwaitReady(config(true));
        String withoutAudio = "rejected " + RecordingResult.ERROR_AUDIO_PREFIX + "AUDIO_STATE_DISABLED";

        // Stopped by the caller.
        Snapshot recording = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(900L);
        assertEquals(1, videoNames().length);
        assertEquals(story(), withoutAudio, await(stopRecording(), SETTLE_MS));
        assertEquals("audio was asked for", 1, rig.audioRequests.get());
        assertEquals(java.util.Arrays.asList(recording.recordingGeneration + ":ERROR_NONE"), events.finalized);
        assertEquals(java.util.Arrays.asList(RecordingResult.AUDIO_STATE_DISABLED), events.audioStates);
        assertEquals("its file is removed, as that of every recording that failed", 0, videoNames().length);
        assertEquals(State.IDLE, state());
        awaitIdleAfter(recording);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);

        // Ended by its limit, and collected later.
        recording = startAndAwaitRecording(false, 1_200L);
        awaitState(State.IDLE, SETTLE_MS);
        awaitIdleAfter(recording);
        assertEquals("ERROR_DURATION_LIMIT_REACHED", events.finalized.get(1).substring(events.finalized.get(1).indexOf(':') + 1));
        assertTrue("kept for the stop", rig.callOnMain(() -> controller.hasRetainedOutcome()));
        assertEquals("sample", rig.sampleAndAwait(85).type);
        assertEquals(story(), withoutAudio, await(stopRecording(), SETTLE_MS));
        assertEquals("rejected " + RecordingController.ERROR_NOT_RECORDING, await(stopRecording(), SETTLE_MS));
        assertEquals(0, videoNames().length);

        // The next one has its audio, as far as its recorder says.
        rig.recorderReport = (real) -> TestRecordEvents.finalizeWith(real, real.getError(), RecordingResult.AUDIO_STATE_ACTIVE);
        recording = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(900L);
        assertPlayable(stopAndAwaitFile(), recording, 600L, 6_000L);
        rig.recorderReport = null;
        awaitIdleAfter(recording);

        // And a preview that was started with disableAudio is not asked about audio it did not want.
        rig.stop();
        rig.startAndAwaitReady(config(false));
        recording = startAndAwaitRecording(false, 0L);
        SystemClock.sleep(900L);
        assertPlayable(stopAndAwaitFile(), recording, 600L, 6_000L);
        assertEquals(RecordingResult.AUDIO_STATE_DISABLED, (int) events.audioStates.get(3));
        assertEquals("not asked for this time", 3, rig.audioRequests.get());
        assertEveryCallSettledOnce();
    }

    /**
     * Every state CameraX has for the audio, reported by a real recorder of a real file through
     * the session's own listener. Seam: the state, and once the error, in the recorder's report.
     */
    @Test
    public void r25_whatTheRecorderSaysOfTheAudioDecidesWhetherItWasRecordedAndAFatalErrorIsNamedFirst() throws Exception {
        rig.audioIsNotGiven = true;
        rig.startAndAwaitReady(config(true));
        String audio = "rejected " + RecordingResult.ERROR_AUDIO_PREFIX;
        String[] expected = {
            "resolved", // AUDIO_STATE_ACTIVE
            audio + "AUDIO_STATE_DISABLED",
            "resolved", // AUDIO_STATE_SOURCE_SILENCED: another app has the microphone; the track goes on, silent
            audio + "AUDIO_STATE_ENCODER_ERROR",
            audio + "AUDIO_STATE_SOURCE_ERROR",
            "resolved" // AUDIO_STATE_MUTED
        };
        for (int state = 0; state <= expected.length; state++) {
            final boolean fatal = state == expected.length;
            final int said = fatal ? RecordingResult.AUDIO_STATE_ENCODER_ERROR : state;
            rig.recorderReport = (real) ->
                TestRecordEvents.finalizeWith(real, fatal ? RecordingResult.ERROR_ENCODING_FAILED : real.getError(), said);
            Snapshot recording = startAndAwaitRecording(false, 0L);
            SystemClock.sleep(700L);
            String outcome = await(stopRecording(), SETTLE_MS);
            String wanted = fatal ? "rejected " + RecordingResult.ERROR_FAILED_PREFIX + "ERROR_ENCODING_FAILED" : expected[state];
            String what = fatal ? "a fatal error with a broken audio encoder" : RecordingResult.nameOfAudioState(state);
            assertEquals(what, said, (int) events.audioStates.get(state));
            if (wanted.equals("resolved")) {
                assertTrue(what + ": " + outcome + "\n" + story(), outcome.startsWith("resolved /"));
                String path = outcome.substring("resolved ".length());
                assertPlayable(path, recording, 400L, 6_000L);
                assertTrue(new File(path).delete());
            } else {
                assertEquals(what + "\n" + story(), wanted, outcome);
                assertEquals(what + ": its file is removed", 0, videoNames().length);
            }
            awaitIdleAfter(recording);
        }
        assertEveryCallSettledOnce();
    }

    private static void write(File file, String content) throws IOException {
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
            out.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static String read(File file) throws IOException {
        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
            byte[] content = new byte[256];
            int read = in.read(content);
            return new String(content, 0, Math.max(0, read), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    /**
     * The videos lie in a cache directory, where the system and the app remove files. What is
     * handed out is what the recorder left; what somebody else put there is not deleted; and the
     * late end of a recording that lost its file does not reach the file of another one, also not
     * after the activity was made again. The files, their identity and the recorders are real.
     */
    @Test
    public void r26_aVideoThatWasRemovedOrReplacedInTheCacheIsNotHandedOutAndNeverCostsAnotherVideo() throws Exception {
        rig.startAndAwaitReady(config(false));
        String gone = "rejected " + RecordingResult.ERROR_NO_OUTPUT;

        // Kept after its limit, and changed before it is collected: removed, replaced, cut short.
        for (String fate : new String[] { "removed", "replaced", "cut short" }) {
            Snapshot recording = startAndAwaitRecording(false, 1_000L);
            awaitState(State.IDLE, SETTLE_MS);
            awaitIdleAfter(recording);
            assertEquals(fate, 1, videoNames().length);
            File video = new File(videos, videoNames()[0]);
            if (!fate.equals("cut short")) {
                assertTrue(video.delete());
            }
            if (!fate.equals("removed")) {
                write(video, "of somebody else");
            }
            assertEquals(fate + "\n" + story(), gone, await(stopRecording(), SETTLE_MS));
            assertEquals("rejected " + RecordingController.ERROR_NOT_RECORDING, await(stopRecording(), SETTLE_MS));
            assertEquals(fate + ": what is there now is left alone", !fate.equals("removed"), video.exists());
            if (video.exists()) {
                assertEquals("of somebody else", read(video));
                assertTrue(video.delete());
            }
            assertFalse("the name is free again", VideoFileStore.isHeld(video));
        }

        // A recorder that has not reported, a file that is removed, and an activity that is made again.
        events.withholdFinalize = true;
        startAndAwaitRecording(false, 0L);
        SystemClock.sleep(800L);
        final File first = new File(videos, videoNames()[0]);
        assertEquals("rejected " + RecordingController.ERROR_FINALIZE_TIMEOUT, await(stopRecording(), SETTLE_MS));
        rig.waitUntil("the recorder finalised", 8_000L, () -> !events.withheld.isEmpty());
        assertTrue(first.delete());
        final Events former = events;
        rig.onMain(() -> controller.onDestroy());
        rig.stop();
        controller = new RecordingController(host, new VideoFileStore(videos));
        events = new Events(controller);
        rig.recordingListener = events;
        rig.startAndAwaitReady(config(false));
        Snapshot second = startAndAwaitRecording(false, 0L);
        assertEquals(1, videoNames().length);
        assertNotEquals("the name is still the first recording's\n" + story(), first.getName(), videoNames()[0]);
        SystemClock.sleep(500L);
        rig.onMain(() -> former.deliverWithheld());
        SystemClock.sleep(500L);
        assertEquals("the second recording's file is there", 1, videoNames().length);
        assertPlayable(stopAndAwaitFile(), second, 700L, 8_000L);
        assertFalse("and the first name is free now", VideoFileStore.isHeld(first));
        assertEveryCallSettledOnce();
    }

    // ------------------------------------------------------------------ a preview that leaves

    /** How a preview goes. */
    private enum Departure {
        PAUSE,
        PREVIEW_STOP,
        DESTROY
    }

    /** As the plugin does it, in one turn of the main thread: the recording is told first, then the camera goes. */
    private void depart(Departure how) {
        rig.onMain(() -> {
            CameraXPreviewSession leaving = rig.session;
            switch (how) {
                case PAUSE:
                    controller.onHostPause(leaving);
                    leaving.onHostPause();
                    break;
                case PREVIEW_STOP:
                    rig.session = null;
                    controller.onPreviewStopping(leaving);
                    leaving.close(false);
                    break;
                default:
                    rig.session = null;
                    controller.onDestroy();
                    leaving.close(true);
                    break;
            }
        });
    }

    /** The resume, the next start, or the next activity: a ready preview after {@link #depart}. */
    private Snapshot comeBack(Departure how, Snapshot before) {
        if (how == Departure.PAUSE) {
            rig.onMain(() -> {
                controller.onHostResume();
                rig.session.onHostResume();
            });
            return rig.awaitReadyAfter(before.generation);
        }
        if (how == Departure.DESTROY) {
            controller = new RecordingController(host, new VideoFileStore(videos));
            events = new Events(controller);
            rig.recordingListener = events;
        }
        rig.startAndAwaitReady(config(false));
        return rig.snapshot();
    }

    /**
     * Until the recorder has something to finish, and 600 ms more. How long an encoder takes to its
     * first frame depends on the machine; the file has its first bytes when that frame is there.
     */
    private void recordForAWhile() {
        rig.waitUntil("the recorder has written its first frame", 8_000L, () -> {
            File[] files = videos.listFiles();
            boolean all = files != null && files.length > 0;
            for (File file : files != null ? files : new File[0]) {
                all &= file.length() > 0L;
            }
            return all;
        });
        SystemClock.sleep(600L);
    }

    private void recordsAndIsPlayable() throws Exception {
        Snapshot recording = startAndAwaitRecording(false, 0L);
        recordForAWhile();
        assertPlayable(stopAndAwaitFile(), recording, 500L, 8_000L);
        awaitIdleAfter(recording);
    }

    /**
     * The recording use cases are bound and have not shown a frame when the preview goes. The
     * recording is given up, and the camera is not bound once more for a preview that is on its
     * way out: the resume, or the next start, binds the idle use cases, once. Seam: the first
     * frame of the recording use cases is held, and reported when the preview has gone.
     */
    @Test
    public void r27_aPreviewThatLeavesWhileARecordingIsPreparedBindsNothingOnItsWayOut() throws Exception {
        rig.startAndAwaitReady(config(false));
        for (Departure how : Departure.values()) {
            int held = rig.heldStreaming.size();
            int recorders = rig.recorderStarts.get();
            rig.holdStreaming.set(1);
            String start = startRecording(true, 0L);
            rig.waitUntil("the recording use cases are bound, their first frame is held", SETTLE_MS, () -> rig.heldStreaming.size() > held);
            assertEquals(how + "\n" + story(), State.PREPARING, state());
            Snapshot preparing = rig.snapshot();
            assertNotEquals(how + ": the recording's generation", 0L, preparing.recordingGeneration);
            int binds = rig.bindAttempts.size();
            int filesBefore = videoNames().length;

            depart(how);
            assertEquals(how + ": nothing is bound on the way out\n" + story(), binds, rig.bindAttempts.size());
            assertEquals(
                how.toString(),
                "rejected " +
                    (how == Departure.PAUSE
                        ? RecordingController.ERROR_PAUSED_BEFORE_STARTED
                        : RecordingController.ERROR_STOPPED_BEFORE_STARTED),
                await(start, 1_000L)
            );
            // The frame that was held is reported now, to a generation that is gone.
            rig.onMain(() -> rig.heldStreaming.get(held).run());
            SystemClock.sleep(600L);
            assertEquals(how + ": no recorder is started late", recorders, rig.recorderStarts.get());
            assertEquals(how + ": and nothing is bound late", binds, rig.bindAttempts.size());
            assertEquals(how.toString(), filesBefore, videoNames().length);
            assertEquals(State.IDLE, state());

            Snapshot back = comeBack(how, preparing);
            assertEquals(how + ": bound once\n" + story(), binds + 1, rig.bindAttempts.size());
            assertEquals(BindLadder.Configuration.I0, back.configuration);
            assertEquals(0L, back.recordingGeneration);
            if (how == Departure.PAUSE) {
                assertEquals(GenerationEvidence.Reason.RESUME, back.reason);
            }
            recordsAndIsPlayable();
        }
        assertEveryCallSettledOnce();
    }

    /**
     * The same three ways out of a recording that runs, with its light. The recorder is asked to
     * stop before its camera goes, the lamp is put out, nothing is bound on the way out, and the
     * recorder's Finalize, which comes later, binds nothing either. Seams: the flash unit and its
     * answers, and the moment the Finalize is reported.
     */
    @Test
    public void r28_aPreviewThatLeavesARunningRecordingPutsItsLightOutAndIsBoundOnceWhenItIsBack() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        rig.startAndAwaitReady(config(false));
        for (Departure how : Departure.values()) {
            Snapshot recording = startAndAwaitRecording(true, 0L);
            rig.waitUntil("the light is asked for", 2_000L, () -> rig.session.snapshot().recordingLight);
            recordForAWhile();
            int binds = rig.bindAttempts.size();
            final Events former = events;
            int reported = former.finalized.size();
            former.withholdFinalize = true;

            depart(how);
            assertFalse(how + ": the lamp is out\n" + rig.torchRequests, rig.lastTorchRequest().on);
            int torchRequests = rig.torchRequests.size();
            rig.waitUntil("the recorder has finalised", 8_000L, () -> former.finalized.size() > reported);
            assertEquals(how + ": nothing is bound on the way out\n" + story(), binds, rig.bindAttempts.size());

            Snapshot back = comeBack(how, recording);
            former.withholdFinalize = false;
            rig.onMain(() -> former.deliverWithheld());
            SystemClock.sleep(400L);
            assertEquals(how + ": bound once, by whoever brought it back\n" + story(), binds + 1, rig.bindAttempts.size());
            assertEquals(back.generation, rig.snapshot().generation);
            assertEquals(how + ": the lamp is left alone", torchRequests, rig.torchRequests.size());
            if (how != Departure.DESTROY) {
                assertPlayable(stopAndAwaitFile(), recording, 600L, 8_000L);
            }
            recordsAndIsPlayable();
        }
        assertEveryCallSettledOnce();
    }

    // ------------------------------------------------------------------ a picture in flight when the recording ends

    /** How a picture ends that was in flight, or waited, when the recording ended. */
    private enum StillEnd {
        DELIVERED,
        PROCESSING_FAILS,
        CAMERA_REPORTS_AN_ERROR,
        /** The picture waits for a flash mode change, and the request for it throws once that is answered. */
        SHUTTER_THROWS
    }

    /** Steps of the storage that fail when the test says so. */
    private static final class FailingIo extends StillImageProcessor.Io {

        volatile boolean fail;

        @Override
        void writeJpeg(Bitmap bitmap, int quality, File target) throws IOException {
            if (fail) {
                throw new IOException("test: no space left on device");
            }
            super.writeJpeg(bitmap, quality, target);
        }
    }

    /** Asks for a picture that stays in flight. @return what ends it the way {@code how} says */
    private Runnable aPictureInFlight(StillEnd how, FailingIo io) throws InterruptedException {
        switch (how) {
            case CAMERA_REPORTS_AN_ERROR:
                final List<Runnable> answers = Collections.synchronizedList(new ArrayList<Runnable>());
                rig.shutter = (executor, callback) ->
                    answers.add(() ->
                        executor.execute(() ->
                            callback.onError(
                                new androidx.camera.core.ImageCaptureException(
                                    androidx.camera.core.ImageCapture.ERROR_CAPTURE_FAILED,
                                    "test: the camera failed",
                                    null
                                )
                            )
                        )
                    );
                rig.capture(StillCaptureOptions.of(null, null, null));
                assertEquals("the camera was asked", 1, answers.size());
                return () -> {
                    rig.shutter = null;
                    answers.get(0).run();
                };
            case SHUTTER_THROWS:
                aPictureThatWaitsForTheFlash("on".equals(rig.snapshot().flashMode) ? "off" : "torch");
                rig.shutter = (executor, callback) -> {
                    rig.shutter = null;
                    throw new IllegalStateException("test: the shutter does not work");
                };
                return () -> {
                    rig.torchHandling = Handling.SUCCEED;
                    theFlashAnswers();
                };
            default:
                CountDownLatch reached = new CountDownLatch(1);
                CountDownLatch release = new CountDownLatch(1);
                holdTheNextPicture(reached, release);
                io.fail = how == StillEnd.PROCESSING_FAILS;
                rig.capture(StillCaptureOptions.of(null, null, null));
                assertTrue("the picture is in flight", reached.await(10, TimeUnit.SECONDS));
                return release::countDown;
        }
    }

    /** The recording is over and its use cases are still bound, for the picture: no other work is let on them. */
    private void assertNothingIsServedOnWhatIsLeft(String label, Snapshot recording) {
        Snapshot left = rig.snapshot();
        assertEquals(label + ": the recording's generation stays bound for the picture\n" + story(), recording.generation, left.generation);
        assertEquals(label + ": and is nobody's recording any more", 0L, left.recordingClaim);
        Report sample = rig.sampleAndAwait(85);
        assertEquals(label + ": a sample is not taken from what the recording left\n" + story(), "sampleError", sample.type);
        assertEquals(CameraXPreviewSession.ERROR_PREVIEW_NOT_READY, sample.detail);
        assertEquals(CameraXPreviewSession.ERROR_PREVIEW_NOT_READY, rig.callOnMain(() -> rig.session.notReadyToRecord()));
    }

    private void afterThePicture(StillEnd how, FailingIo io) {
        io.fail = false;
        rig.shutter = null;
        rig.torchHandling = Handling.SUCCEED;
        if (how == StillEnd.SHUTTER_THROWS) {
            assertEquals("flash", rig.setFlashModeAndAwait("off").type);
        }
        assertEquals(how + "\n" + story(), "picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals(how + "\n" + story(), "sample", rig.sampleAndAwait(85).type);
    }

    /**
     * A stop call that ends a recording while a picture is in flight. The idle use cases wait for
     * the picture, and so does the answer: it is given when the idle preview is back, however the
     * picture ended. Seams: the picture is held, its storage fails, the camera reports an error
     * for it, or the request for it throws.
     */
    @Test
    public void r29_aStopUnderAPictureInFlightIsAnsweredWhenTheIdlePreviewIsBackHoweverThePictureEnds() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        FailingIo io = new FailingIo();
        rig.io = io;
        rig.startAndAwaitReady(config(false));
        for (StillEnd how : StillEnd.values()) {
            Snapshot recording = startAndAwaitRecording(false, 0L);
            recordForAWhile();
            Runnable end = aPictureInFlight(how, io);
            final Snapshot[] atTheAnswer = new Snapshot[1];
            host.atStopResolved = () -> atTheAnswer[0] = rig.session.snapshot();
            String stop = stopRecording();
            awaitState(State.IDLE, SETTLE_MS);
            SystemClock.sleep(300L);
            assertUnsettled(stop);
            assertNothingIsServedOnWhatIsLeft(how.toString(), recording);
            assertEquals("rejected " + RecordingController.ERROR_STOP_IN_PROGRESS, await(stopRecording(), SETTLE_MS));
            assertEquals("rejected " + RecordingController.ERROR_ALREADY_RECORDING, await(startRecording(false, 0L), SETTLE_MS));
            assertUnsettled(stop);

            end.run();
            String path = awaitFileOf(stop);
            Report picture = rig.next(SessionRig.READY_TIMEOUT_MS);
            assertEquals(how + "\n" + story(), how == StillEnd.DELIVERED ? "picture" : "pictureError", picture.type);
            assertTrue(how + ": answered by the preview, not by the limit\n" + story(), lastAnswer().contains("the idle preview is back"));
            assertTrue(how + ": the idle preview shows frames at the answer", atTheAnswer[0].ready);
            assertEquals(how.toString(), 0L, atTheAnswer[0].recordingGeneration);
            assertEquals(how + ": one idle generation, bound once", recording.generation + 1, atTheAnswer[0].generation);
            assertEquals(GenerationEvidence.Reason.RECORDING_END, atTheAnswer[0].reason);
            assertPlayable(path, recording, 500L, 15_000L);
            afterThePicture(how, io);
        }
        assertEveryCallSettledOnce();
    }

    /**
     * The same when the recording ends by itself. Nobody waits for it, so nothing but the picture
     * can bring the idle use cases back; and until it has, neither a sample nor a recording is
     * let onto what the recording left. Seams as in r29, and the moment the Finalize is reported.
     */
    @Test
    public void r30_theIdlePreviewReturnsAfterAPictureThatOutlivedAnAutomaticEndHoweverThePictureEnds() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        FailingIo io = new FailingIo();
        rig.io = io;
        rig.startAndAwaitReady(config(false));
        for (StillEnd how : StillEnd.values()) {
            // How long a recorder takes to its duration limit depends on the machine; a picture waits
            // for its own limits. So the Finalize is reported when the picture is in flight.
            Events current = events;
            int reported = current.finalized.size();
            current.withholdFinalize = true;
            Snapshot recording = startAndAwaitRecording(false, 1_500L);
            rig.waitUntil("the recorder has ended by itself", 20_000L, () -> current.finalized.size() > reported);
            Runnable end = aPictureInFlight(how, io);
            current.withholdFinalize = false;
            rig.onMain(() -> current.deliverWithheld());
            awaitState(State.IDLE, SETTLE_MS);
            assertNothingIsServedOnWhatIsLeft(how.toString(), recording);
            end.run();
            Report picture = rig.next(SessionRig.READY_TIMEOUT_MS);
            assertEquals(how + "\n" + story(), how == StillEnd.DELIVERED ? "picture" : "pictureError", picture.type);
            Snapshot idle = awaitIdleAfter(recording);
            assertEquals(how + ": one idle generation, bound once", recording.generation + 1, idle.generation);
            assertPlayable(stopAndAwaitFile(), recording, 500L, 8_000L);
            afterThePicture(how, io);
        }
        assertEveryCallSettledOnce();
    }

    /**
     * The picture that the idle use cases wait for is stored, and its file is gone when it is
     * delivered. The picture is rejected, and that ends the wait like any other end of a picture:
     * the preview comes back and the stop call gets its video. Seam: the main thread is held
     * between the posted delivery and its processing.
     */
    @Test
    public void r38_aStoredPictureThatIsGoneAtItsDeliveryStillBringsTheIdlePreviewBack() throws Exception {
        rig.startAndAwaitReady(new CameraXPreviewSession.Config(false, FULL, true, true, false, false, false, true));
        List<String> filesBefore = rig.pluginFiles();
        Snapshot recording = startAndAwaitRecording(false, 0L);
        recordForAWhile();
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        holdTheNextPicture(reached, release);
        final CountDownLatch posted = new CountDownLatch(1);
        rig.deliveryPosted = posted;
        rig.capture(StillCaptureOptions.of(null, null, null));
        assertTrue("the picture is in flight", reached.await(10, TimeUnit.SECONDS));
        String stop = stopRecording();
        awaitState(State.IDLE, SETTLE_MS);
        SystemClock.sleep(300L);
        assertUnsettled(stop);

        final List<String> removed = new ArrayList<>();
        rig.onMain(() -> {
            release.countDown();
            try {
                assertTrue(posted.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            for (String name : rig.pluginFiles()) {
                if (!filesBefore.contains(name) && new File(rig.pictures(), name).delete()) {
                    removed.add(name);
                }
            }
        });
        rig.deliveryPosted = null;
        assertEquals("the finished picture was there, and was removed", 1, removed.size());
        Report picture = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(story(), "pictureError", picture.type);
        assertEquals("failed to take picture: the picture file was removed or changed before it was delivered", picture.detail);
        assertPlayable(awaitFileOf(stop), recording, 500L, 15_000L);
        assertTrue(story(), lastAnswer().contains("the idle preview is back"));
        assertEquals(recording.generation + 1, rig.snapshot().generation);
        Report next = rig.captureAndAwait(StillCaptureOptions.of(null, null, null));
        assertEquals("picture", next.type);
        assertTrue(new File(next.detail).delete());
        assertEveryCallSettledOnce();
    }

    /**
     * A picture that waits for the flash is refused before it gets as far as the shutter, because
     * the preview is not ready at that moment: the recording is over, and the camera has asked for
     * another surface meanwhile. The recording left the idle use cases to this picture as well, so
     * its refusal brings them back. Seams: the held answer of the torch, and the surface request
     * that is made void and not served.
     */
    @Test
    public void r39_aPictureThatIsRefusedAfterItsWaitBringsTheIdlePreviewBack() throws Exception {
        rig.flashUnitOverride = true;
        rig.torchHandling = Handling.SUCCEED;
        rig.startAndAwaitReady(config(false));
        Snapshot recording = startAndAwaitRecording(false, 0L);
        recordForAWhile();
        long shutter = rig.snapshot().shutterCalls;
        aPictureThatWaitsForTheFlash("torch");
        String stop = stopRecording();
        awaitState(State.IDLE, SETTLE_MS);

        rig.holdSurfaceRequests.set(1);
        int requests = rig.surfaceRequests.size();
        assertTrue(rig.callOnMain(() -> rig.surfaceRequests.get(requests - 1).invalidate()));
        rig.waitUntil("the preview is not ready any more", 2_000L, () -> !rig.session.isPreviewReady());
        assertEquals("the recording's generation is still bound", recording.generation, rig.snapshot().generation);
        assertUnsettled(stop);

        rig.torchHandling = Handling.SUCCEED;
        theFlashAnswers();
        Report refused = rig.next(SessionRig.READY_TIMEOUT_MS);
        assertEquals(story(), "pictureError", refused.type);
        assertEquals(CaptureCoordinator.ERROR_PREVIEW_NOT_READY, refused.detail);
        assertPlayable(awaitFileOf(stop), recording, 500L, 15_000L);
        assertTrue(story(), lastAnswer().contains("the idle preview is back"));
        Snapshot idle = awaitIdleAfter(recording);
        assertEquals("one idle generation, bound once", recording.generation + 1, idle.generation);
        assertEquals("the camera was not asked for a picture", shutter, idle.shutterCalls);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals("sample", rig.sampleAndAwait(85).type);
        assertEveryCallSettledOnce();
    }

    /** What the controller said last about a stop call that waited for the preview. */
    private String lastAnswer() {
        String last = "";
        synchronized (host.lines) {
            for (String line : host.lines) {
                if (line.contains("the stop call is answered:")) {
                    last = line;
                }
            }
        }
        return last;
    }

    private int answersThatWaited() {
        int count = 0;
        synchronized (host.lines) {
            for (String line : host.lines) {
                if (line.contains("is answered when the idle preview is back")) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * A picture that does not end. The answer has one limit, from the end of the recording, and is
     * given then; what comes later - the picture's failure, the idle preview - finds nothing of
     * this recording left, and does not touch the next one. Seam: the camera's answer is held.
     */
    @Test
    public void r31_aPictureThatDoesNotEndKeepsTheAnswerForItsLimitAndNoLonger() throws Exception {
        FailingIo io = new FailingIo();
        rig.io = io;
        rig.startAndAwaitReady(config(false));
        Snapshot recording = startAndAwaitRecording(false, 0L);
        recordForAWhile();
        Runnable end = aPictureInFlight(StillEnd.CAMERA_REPORTS_AN_ERROR, io);
        String stop = stopRecording();
        awaitState(State.IDLE, SETTLE_MS);
        long over = SystemClock.uptimeMillis();
        String path = awaitFileOf(stop);
        long waited = SystemClock.uptimeMillis() - over;
        assertTrue(
            "the limit, once: " + waited + " ms",
            waited > RecordingController.HANDOVER_TIMEOUT_MS - 400L && waited < RecordingController.HANDOVER_TIMEOUT_MS + 1_500L
        );
        assertTrue(lastAnswer(), lastAnswer().contains("was not back within"));
        assertPlayable(path, recording, 500L, 8_000L);
        assertNothingIsServedOnWhatIsLeft("after the limit", recording);

        end.run();
        assertEquals("pictureError", rig.next(SessionRig.READY_TIMEOUT_MS).type);
        Snapshot idle = awaitIdleAfter(recording);
        assertEquals(recording.generation + 1, idle.generation);
        recordsAndIsPlayable();
        assertEveryCallSettledOnce();
    }

    // ------------------------------------------------------------------ an idle preview that does not return, or returns another way

    /**
     * The idle use cases cannot be bound when the recording is over: both sets are refused, or the
     * device cannot say which cameras it has. That is known before the stop call could begin to
     * wait: it gets its file at once, and nothing is left behind to answer it again. A resume
     * brings the preview back. Seams: the refused binds and the lens query.
     */
    @Test
    public void r32_anIdlePreviewThatCannotBeBoundDoesNotKeepTheAnswer() throws Exception {
        rig.startAndAwaitReady(config(false));
        int hostReports = 0;
        for (boolean lensQuery : new boolean[] { false, true }) {
            String label = lensQuery ? "the lens query fails" : "neither set can be bound";
            Snapshot recording = startAndAwaitRecording(false, 0L);
            recordForAWhile();
            int waits = answersThatWaited();
            if (lensQuery) {
                rig.lensQueryFailure = new IllegalStateException("test: the cameras cannot be asked");
            } else {
                rig.failI0 = true;
                rig.failI1 = true;
            }
            String stop = stopRecording();
            awaitState(State.IDLE, SETTLE_MS);
            long over = SystemClock.uptimeMillis();
            String path = awaitFileOf(stop);
            long waited = SystemClock.uptimeMillis() - over;
            assertTrue(label + ": at once, not after " + waited + " ms\n" + story(), waited < 1_000L);
            assertEquals(label + ": no wait was begun\n" + story(), waits, answersThatWaited());
            assertTrue(rig.callOnMain(() -> controller.isIdle()));
            assertPlayable(path, recording, 500L, 8_000L);
            Snapshot failed = rig.snapshot();
            assertTrue(label, failed.failed);
            assertEquals(label + ": the host was told once", ++hostReports, rig.hostReports("previewFailed"));
            assertEquals(
                label + ": nothing is left to collect, and there is no camera",
                "rejected " + RecordingController.ERROR_NOT_RUNNING,
                await(stopRecording(), SETTLE_MS)
            );

            rig.lensQueryFailure = null;
            rig.failI0 = false;
            rig.failI1 = false;
            depart(Departure.PAUSE);
            comeBack(Departure.PAUSE, failed);
            recordsAndIsPlayable();
        }
        assertEveryCallSettledOnce();
    }

    /** The full idle set is refused and the reduced one is not: that preview is waited for like any other. Seams: the refusal, the held frame. */
    @Test
    public void r33_theAnswerWaitsForTheReducedIdleSetWhenTheFullOneIsRefused() throws Exception {
        rig.startAndAwaitReady(config(false));
        Snapshot recording = startAndAwaitRecording(false, 0L);
        recordForAWhile();
        rig.failI0 = true;
        int held = rig.heldStreaming.size();
        rig.holdStreaming.set(1);
        String stop = stopRecording();
        rig.waitUntil("the reduced set is bound, its first frame is held", SETTLE_MS, () -> rig.heldStreaming.size() > held);
        SystemClock.sleep(500L);
        assertUnsettled(stop);
        assertFalse(rig.callOnMain(() -> controller.isIdle()));
        rig.onMain(() -> rig.heldStreaming.get(held).run());
        assertPlayable(awaitFileOf(stop), recording, 500L, 8_000L);
        Snapshot idle = rig.snapshot();
        assertEquals(BindLadder.Configuration.I1, idle.configuration);
        assertTrue(idle.ready);
        assertTrue(lastAnswer(), lastAnswer().contains("the idle preview is back"));
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals("the reduced set samples the view", "sample", rig.sampleAndAwait(85).type);
        assertEveryCallSettledOnce();
    }

    /**
     * What ends the wait for the idle preview before it is back: a pause, a stop of the preview, a
     * destroyed host, and the limit. The file is given once, at once; a second stop call meanwhile
     * is turned away; and the frame that comes too late, or the timer that was not needed, answers
     * nothing of the recording that follows. Seam: the first frame of the idle use cases is held.
     */
    @Test
    public void r34_whateverEndsTheWaitForTheIdlePreviewGivesTheFileOnceAndNothingOfItReachesTheNextRecording() throws Exception {
        rig.startAndAwaitReady(config(false));
        for (Departure how : new Departure[] { Departure.PAUSE, Departure.PREVIEW_STOP, null, Departure.DESTROY }) {
            String label = how == null ? "the limit" : how.toString();
            Snapshot recording = startAndAwaitRecording(false, 0L);
            recordForAWhile();
            int held = rig.heldStreaming.size();
            rig.holdStreaming.set(1);
            String stop = stopRecording();
            rig.waitUntil("the idle use cases are bound, their first frame is held", SETTLE_MS, () -> rig.heldStreaming.size() > held);
            assertUnsettled(stop);
            assertEquals("rejected " + RecordingController.ERROR_STOP_IN_PROGRESS, await(stopRecording(), SETTLE_MS));
            Snapshot returning = rig.snapshot();
            int binds = rig.bindAttempts.size();
            if (how != null) {
                depart(how);
                assertTrue(label + ": the answer is there already\n" + story(), host.settled.containsKey(stop));
                assertEquals(label + ": nothing is bound on the way out", binds, rig.bindAttempts.size());
            }
            assertPlayable(awaitFileOf(stop), recording, 500L, 8_000L);
            rig.onMain(() -> rig.heldStreaming.get(held).run());
            if (how == null) {
                assertTrue(lastAnswer(), lastAnswer().contains("was not back within"));
                rig.waitUntil("the late frame makes the preview ready", 2_000L, () -> rig.session.snapshot().ready);
                assertEquals(returning.generation, rig.snapshot().generation);
            } else {
                comeBack(how, returning);
            }
            // The next recording is under way when a timer of the last one would fire.
            Snapshot next = startAndAwaitRecording(false, 0L);
            String nextStop = null;
            if (how != null) {
                SystemClock.sleep(RecordingController.HANDOVER_TIMEOUT_MS + 300L);
                assertEquals(label, State.RECORDING, state());
            } else {
                recordForAWhile();
            }
            nextStop = stopRecording();
            assertPlayable(awaitFileOf(nextStop), next, 500L, 15_000L);
            awaitIdleAfter(next);
        }
        assertEveryCallSettledOnce();
    }

    /**
     * A camera that is lost for good. The recording loses its camera, the host is paused and
     * resumed before the recorder has finished, and the preview that the stop call then waits for
     * fails as well - a second failure with no frame since the first. The answer does not wait for
     * its limit. Seams: the camera's state, the moment of the Finalize, and the held frame.
     */
    @Test
    public void r35_aPreviewThatFailsAgainWhileTheAnswerWaitsForItGivesTheAnswerAtOnce() throws Exception {
        final androidx.lifecycle.MutableLiveData<androidx.camera.core.CameraState> first = rig.callOnMain(() ->
            new androidx.lifecycle.MutableLiveData<androidx.camera.core.CameraState>()
        );
        rig.cameraStateOverride = first;
        rig.startAndAwaitReady(config(false));
        Snapshot recording = startAndAwaitRecording(false, 0L);
        recordForAWhile();
        events.withholdFinalize = true;
        rig.onMain(() -> first.setValue(fatalCameraState()));
        assertEquals("the recording lost its camera", State.FINALIZING, state());
        assertEquals(1, rig.hostReports("previewFailed"));
        String stop = stopRecording();
        assertUnsettled(stop);

        rig.cameraStateOverride = null;
        int held = rig.heldStreaming.size();
        rig.holdStreaming.set(1);
        Snapshot failed = rig.snapshot();
        depart(Departure.PAUSE);
        rig.onMain(() -> {
            controller.onHostResume();
            rig.session.onHostResume();
        });
        rig.waitUntil("the resumed preview is bound, its first frame is held", SETTLE_MS, () -> rig.heldStreaming.size() > held);
        assertTrue(rig.snapshot().generation > failed.generation);
        rig.waitUntil("the recorder has finalised", 4_500L, () -> !events.withheld.isEmpty());
        events.withholdFinalize = false;
        rig.onMain(() -> events.deliverWithheld());
        assertUnsettled(stop);

        // The frame arrives from a camera that has failed: the resumed preview fails before it was ready.
        final androidx.lifecycle.MutableLiveData<androidx.camera.core.CameraState> second = rig.callOnMain(() -> {
            androidx.lifecycle.MutableLiveData<androidx.camera.core.CameraState> state = new androidx.lifecycle.MutableLiveData<>();
            state.setValue(fatalCameraState());
            return state;
        });
        rig.cameraStateOverride = second;
        long before = SystemClock.uptimeMillis();
        rig.onMain(() -> rig.heldStreaming.get(held).run());
        assertTrue(rig.snapshot().failed);
        await(stop, SETTLE_MS);
        long waited = SystemClock.uptimeMillis() - before;
        assertTrue("at once, not after " + waited + " ms\n" + story(), waited < 1_000L);
        assertEquals("the host was told of the first failure only", 1, rig.hostReports("previewFailed"));

        rig.cameraStateOverride = null;
        Snapshot failedAgain = rig.snapshot();
        depart(Departure.PAUSE);
        comeBack(Departure.PAUSE, failedAgain);
        recordsAndIsPlayable();
        assertEveryCallSettledOnce();
    }

    private static androidx.camera.core.CameraState fatalCameraState() {
        return androidx.camera.core.CameraState.create(
            androidx.camera.core.CameraState.Type.CLOSING,
            androidx.camera.core.CameraState.StateError.create(androidx.camera.core.CameraState.ERROR_CAMERA_FATAL_ERROR)
        );
    }

    // ------------------------------------------------------------------ the two ends

    /**
     * A recording that ended by its limit keeps what it left, and hands it to a stop call at once -
     * also while the idle use cases are still being bound, and also when there is no preview at
     * all. Meanwhile the camera says that it is not ready, as during any rebind, and serves again
     * when it is. Seam: the first frame of the idle use cases is held.
     */
    @Test
    public void r36_afterAnAutomaticEndTheFileIsCollectedAtOnceWhileTheCameraIsNotReadyYet() throws Exception {
        rig.startAndAwaitReady(config(false));
        Snapshot recording = startAndAwaitRecording(false, 1_200L);
        int held = rig.heldStreaming.size();
        rig.holdStreaming.set(1);
        rig.waitUntil("the idle use cases are bound, their first frame is held", SETTLE_MS, () -> rig.heldStreaming.size() > held);
        assertEquals(State.IDLE, state());
        assertFalse(rig.ready());

        final boolean[] inTheCall = new boolean[1];
        final String stop = "stop" + (++calls);
        issued.add(stop);
        rig.onMain(() -> {
            controller.stop(stop, true);
            inTheCall[0] = host.settled.containsKey(stop);
        });
        assertTrue("collected inside the call\n" + story(), inTheCall[0]);
        assertPlayable(awaitFileOf(stop), recording, 500L, 4_000L);
        assertEquals("collected once", "rejected " + RecordingController.ERROR_NOT_RECORDING, await(stopRecording(), SETTLE_MS));

        String notReady = CameraXPreviewSession.ERROR_PREVIEW_NOT_READY;
        assertEquals(notReady, rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).detail);
        assertEquals(notReady, rig.sampleAndAwait(85).detail);
        assertEquals("rejected " + notReady, await(startRecording(false, 0L), SETTLE_MS));
        assertNotNull("a flip is refused", rig.callOnMain(() -> rig.session.checkCanFlip()));

        rig.onMain(() -> rig.heldStreaming.get(held).run());
        awaitIdleAfter(recording);
        assertEquals("picture", rig.captureAndAwait(StillCaptureOptions.of(null, null, null)).type);
        assertEquals("sample", rig.sampleAndAwait(85).type);

        // Without a preview: what the limit left is still handed out, once.
        Snapshot last = startAndAwaitRecording(false, 1_200L);
        awaitState(State.IDLE, SETTLE_MS);
        depart(Departure.PREVIEW_STOP);
        assertPlayable(stopAndAwaitFile(), last, 500L, 4_000L);
        assertEquals("rejected " + RecordingController.ERROR_NOT_RUNNING, await(stopRecording(), SETTLE_MS));
        assertEveryCallSettledOnce();
    }

    /**
     * STOP-READY: the very next call after the answer of an explicit stop is served. Each of the
     * four is made from inside the answer of a recording of its own.
     */
    @Test
    public void r37_thePictureTheSampleTheSwitchAndTheRecordingThatFollowAStopAtOnceAreEachServed() throws Exception {
        rig.startAndAwaitReady(config(false));
        final String[] refused = new String[1];

        Snapshot recording = startAndAwaitRecording(false, 0L);
        recordForAWhile();
        host.atStopResolved = () -> rig.session.takePicture(StillCaptureOptions.of(null, null, null));
        assertPlayable(stopAndAwaitFile(), recording, 500L, 6_000L);
        assertEquals("a picture\n" + story(), "picture", rig.next(SessionRig.READY_TIMEOUT_MS).type);

        recording = startAndAwaitRecording(false, 0L);
        recordForAWhile();
        host.atStopResolved = () -> rig.session.takeSample(85);
        assertPlayable(stopAndAwaitFile(), recording, 500L, 6_000L);
        assertEquals("a sample\n" + story(), "sample", rig.nextSample(6_000L).type);

        if (rig.lenses()[1] > 0) {
            recording = startAndAwaitRecording(false, 0L);
            recordForAWhile();
            host.atStopResolved = () -> {
                refused[0] = controller.isIdle() ? rig.session.checkCanFlip() : RecordingController.ERROR_FLIP_WHILE_RECORDING;
                if (refused[0] == null) {
                    rig.session.flip();
                }
            };
            assertPlayable(stopAndAwaitFile(), recording, 500L, 6_000L);
            assertNull("a switch of the camera\n" + story(), refused[0]);
            assertEquals("flipped", rig.next(SessionRig.READY_TIMEOUT_MS).type);
            assertTrue(rig.snapshot().front);
        }

        recording = startAndAwaitRecording(false, 0L);
        recordForAWhile();
        final String next = "start" + (++calls);
        issued.add(next);
        host.atStopResolved = () -> controller.start(next, false, 0L, rig.session);
        assertPlayable(stopAndAwaitFile(), recording, 500L, 6_000L);
        assertEquals("another recording\n" + story(), "resolved", await(next, SETTLE_MS));
        Snapshot second = rig.snapshot();
        recordForAWhile();
        assertPlayable(stopAndAwaitFile(), second, 500L, 6_000L);
        assertEveryCallSettledOnce();
    }

    private void resizeContainer(final int width, final int height) {
        rig.onMain(() -> {
            View container = rig.session.getContainer();
            ViewGroup.LayoutParams params = container.getLayoutParams();
            params.width = width;
            params.height = height;
            container.setLayoutParams(params);
        });
    }
}
