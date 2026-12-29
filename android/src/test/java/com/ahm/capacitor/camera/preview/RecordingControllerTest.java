package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.ahm.capacitor.camera.preview.RecordingController.State;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The recording state machine without a camera: what every accepted call is told, how often, and
 * what becomes of the file. The host, the session and the recorder are stand-ins that count.
 *
 * <p>Names carry the ids of the test plan (REC-U01 to REC-U12). What the session does when a
 * recording ends - binding the idle use cases again, putting a light out - is tested with a
 * camera; here it is one call, {@code onRecordingEnded}, and the tests count it.
 */
public class RecordingControllerTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private FakeHost host;
    private FakeCamera camera;
    private File directory;
    private RecordingController controller;

    @Before
    public void setUp() throws IOException {
        host = new FakeHost();
        camera = new FakeCamera();
        directory = folder.newFolder("cache");
        controller = new RecordingController(host, new VideoFileStore(directory, VideoFileStoreTest.FILE_KEY));
    }

    // ------------------------------------------------------------------ stand-ins

    /** Counts what each call was told and keeps the timers, which run only when a test says so. */
    private static final class FakeHost implements RecordingController.Host {

        final List<String> settlements = new ArrayList<>();
        final List<String> log = new ArrayList<>();
        final List<FakeTimer> timers = new ArrayList<>();
        boolean declared = true;
        boolean granted = true;
        int requests;
        RuntimeException requestFailure;
        Runnable onRequest;
        Runnable onSettlement;
        long now;

        @Override
        public void resolveStart(String callbackId) {
            settle(callbackId + " resolved");
        }

        @Override
        public void resolveStop(String callbackId, String videoFilePath) {
            settle(callbackId + " resolved " + new File(videoFilePath).getName());
        }

        @Override
        public void reject(String callbackId, String message) {
            settle(callbackId + " rejected " + message);
        }

        private void settle(String what) {
            settlements.add(what);
            Runnable then = onSettlement;
            onSettlement = null;
            if (then != null) {
                then.run();
            }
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
            requests++;
            if (requestFailure != null) {
                throw requestFailure;
            }
            if (onRequest != null) {
                onRequest.run();
            }
        }

        @Override
        public Object schedule(Runnable task, long delayMs) {
            FakeTimer timer = new FakeTimer(task, now + delayMs);
            timers.add(timer);
            return timer;
        }

        @Override
        public void cancel(Object scheduled) {
            ((FakeTimer) scheduled).cancelled = true;
        }

        @Override
        public void log(String line) {
            log.add(line);
        }

        /** Lets {@code ms} pass and runs what became due, in order. */
        void advance(long ms) {
            long end = now + ms;
            while (true) {
                FakeTimer next = null;
                for (FakeTimer timer : timers) {
                    if (!timer.cancelled && !timer.ran && timer.due <= end && (next == null || timer.due < next.due)) {
                        next = timer;
                    }
                }
                if (next == null) {
                    break;
                }
                now = next.due;
                next.ran = true;
                next.task.run();
            }
            now = end;
        }

        int liveTimers() {
            int live = 0;
            for (FakeTimer timer : timers) {
                if (!timer.cancelled && !timer.ran) {
                    live++;
                }
            }
            return live;
        }

        /** Runs every timer that was cancelled or has run already, as a late timer would. */
        void fireStaleTimers() {
            for (FakeTimer timer : new ArrayList<>(timers)) {
                if (timer.cancelled || timer.ran) {
                    timer.task.run();
                }
            }
        }

        List<String> settlementsOf(String callbackId) {
            List<String> own = new ArrayList<>();
            for (String settlement : settlements) {
                if (settlement.startsWith(callbackId + " ")) {
                    own.add(settlement);
                }
            }
            return own;
        }
    }

    private static final class FakeTimer {

        final Runnable task;
        final long due;
        boolean cancelled;
        boolean ran;

        FakeTimer(Runnable task, long due) {
            this.task = task;
            this.due = due;
        }
    }

    private static final class FakeHandle implements RecordingController.Handle {

        int stops;
        int closes;
        RuntimeException stopFailure;
        RuntimeException closeFailure;
        /** Runs inside {@code stop()}, once: a recorder that finalises before the call returns. */
        Runnable duringStop;

        @Override
        public void stop() {
            stops++;
            Runnable then = duringStop;
            duringStop = null;
            if (then != null) {
                then.run();
            }
            if (stopFailure != null) {
                throw stopFailure;
            }
        }

        @Override
        public void close() {
            closes++;
            if (closeFailure != null) {
                throw closeFailure;
            }
        }
    }

    private static final class FakeCamera implements RecordingController.Camera {

        String notReady;
        String busy;
        boolean audioDisabled;
        final List<Long> binds = new ArrayList<>();
        final List<String> starts = new ArrayList<>();
        final List<Long> ended = new ArrayList<>();
        /** The same calls with what they said about the preview: whether it stays. */
        final List<String> handedBack = new ArrayList<>();
        final List<String> recorders = new ArrayList<>();
        RuntimeException bindFailure;
        RuntimeException startFailure;
        Runnable duringStart;
        FakeHandle handle = new FakeHandle();
        File file;
        /** What {@code onRecordingEnded} answers: the idle use cases are being bound again. */
        boolean previewComingBack;

        @Override
        public String notReadyToRecord() {
            return notReady;
        }

        @Override
        public String busy() {
            return busy;
        }

        @Override
        public boolean isAudioDisabled() {
            return audioDisabled;
        }

        @Override
        public void bindRecordingSet(long id) {
            binds.add(id);
            if (bindFailure != null) {
                throw bindFailure;
            }
        }

        @Override
        public RecordingController.Handle startRecorder(long id, File output, long durationLimitMs, boolean audio) {
            recorders.add("#" + id + " limit=" + durationLimitMs + " audio=" + audio);
            file = output;
            if (duringStart != null) {
                duringStart.run();
            }
            if (startFailure != null) {
                throw startFailure;
            }
            return handle;
        }

        @Override
        public void onRecordingStarted(long id, boolean withFlash) {
            starts.add("#" + id + " withFlash=" + withFlash);
        }

        @Override
        public boolean onRecordingEnded(long id, boolean previewStays) {
            ended.add(id);
            handedBack.add("#" + id + (previewStays ? " stays" : " leaves"));
            // As the session does: nothing is bound for a preview that is leaving.
            return previewStays && previewComingBack;
        }
    }

    // ------------------------------------------------------------------ helpers

    private static void write(File file, int bytes) {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(new byte[bytes]);
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    /** The recorder's Finalize, with the audio as it is when nothing went wrong with it. */
    private void finalized(long id, int error) {
        controller.onFinalized(id, error, camera.audioDisabled ? RecordingResult.AUDIO_STATE_DISABLED : RecordingResult.AUDIO_STATE_ACTIVE);
    }

    /** start → the recording use cases are ready → the recorder is started. Leaves STARTING. */
    private long startToStarting(String callbackId) {
        controller.start(callbackId, false, 0, camera);
        long id = controller.currentId();
        controller.onRecordingSetReady(camera, id);
        assertEquals(State.STARTING, controller.state());
        return id;
    }

    /** ... and the recorder said Start. Leaves RECORDING with a file that has something in it. */
    private long startToRecording(String callbackId) {
        long id = startToStarting(callbackId);
        controller.onStarted(id);
        assertEquals(State.RECORDING, controller.state());
        write(camera.file, 2048);
        return id;
    }

    private void assertSettledOnce(String callbackId, String expected) {
        assertEquals(
            "what " + callbackId + " was told, each time",
            Arrays.asList(callbackId + " " + expected),
            host.settlementsOf(callbackId)
        );
    }

    private void assertIdleAndClean(long id) {
        assertEquals(State.IDLE, controller.state());
        assertEquals("no timer of the recording is left", 0, host.liveTimers());
        assertEquals("the camera was handed back once", 1, count(camera.ended, id));
        int settled = host.settlements.size();
        host.fireStaleTimers();
        assertEquals("a late timer settles nothing", settled, host.settlements.size());
        assertEquals("a late timer changes no state", State.IDLE, controller.state());
        assertEquals("a late timer does not hand the camera back again", 1, count(camera.ended, id));
    }

    private static int count(List<Long> list, long value) {
        int n = 0;
        for (long each : list) {
            if (each == value) {
                n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ REC-U01: the plain cycle

    @Test
    public void recU01_startStartedStopFinalize_eachCallSettlesOnce() {
        controller.start("s1", true, 1500, camera);
        assertEquals(State.PREPARING, controller.state());
        long id = controller.currentId();
        assertEquals("the recording use cases are asked for once", Arrays.asList(id), camera.binds);
        assertTrue("nothing is settled before the recorder has started", host.settlements.isEmpty());

        controller.onRecordingSetReady(camera, id);
        assertEquals(State.STARTING, controller.state());
        assertEquals(Arrays.asList("#" + id + " limit=1500 audio=true"), camera.recorders);
        assertEquals("the first free name", "videoTmp.mp4", camera.file.getName());
        assertTrue("the name is taken by creating the file", camera.file.isFile());
        assertTrue("still nothing settled: the recorder has not said Start", host.settlements.isEmpty());

        controller.onStarted(id);
        assertEquals(State.RECORDING, controller.state());
        assertSettledOnce("s1", "resolved");
        assertEquals("withFlash reaches the camera at Start", Arrays.asList("#" + id + " withFlash=true"), camera.starts);

        write(camera.file, 4096);
        controller.stop("p1");
        assertEquals(State.FINALIZING, controller.state());
        assertEquals(1, camera.handle.stops);
        assertTrue("the stop call waits for Finalize", host.settlementsOf("p1").isEmpty());

        finalized(id, RecordingResult.ERROR_NONE);
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        assertSettledOnce("s1", "resolved");
        assertFalse("the outcome went to the call that waited, nothing is retained", controller.hasRetainedOutcome());
        assertTrue("the video is not deleted", camera.file.isFile());
        assertIdleAndClean(id);

        // Whatever comes later for that recording is nobody's.
        controller.onStarted(id);
        finalized(id, RecordingResult.ERROR_NONE);
        assertEquals(2, host.settlements.size());
        assertTrue(camera.file.isFile());
        controller.stop("p2");
        assertSettledOnce("p2", "rejected no video recording in progress");
    }

    @Test
    public void omittedOrNegativeDurationMeansNoLimit_andDisableAudioRecordsWithoutSound() {
        camera.audioDisabled = true;
        host.granted = false;
        host.declared = false;
        controller.start("s1", false, -5, camera);
        controller.onRecordingSetReady(camera, controller.currentId());
        assertEquals("no limit, no audio", Arrays.asList("#1 limit=0 audio=false"), camera.recorders);
        assertEquals("the microphone is not asked for when audio is disabled", 0, host.requests);
    }

    // ------------------------------------------------------------------ admission

    @Test
    public void start_withoutACamera_orBeforeReadiness_orWhileTheCameraIsBusy_isTurnedAwayAndTouchesNothing() {
        controller.start("s1", false, 0, null);
        assertSettledOnce("s1", "rejected Camera is not running");

        camera.notReady = "camera preview is not ready";
        controller.start("s2", false, 0, camera);
        assertSettledOnce("s2", "rejected camera preview is not ready");

        camera.notReady = null;
        camera.busy = "video recording cannot start while a capture is in progress";
        controller.start("s3", false, 0, camera);
        assertSettledOnce("s3", "rejected video recording cannot start while a capture is in progress");

        assertEquals(State.IDLE, controller.state());
        assertEquals(0L, controller.currentId());
        assertTrue("no camera work for a start that was turned away", camera.binds.isEmpty());
        assertTrue("and no hand-back for a recording that never was", camera.ended.isEmpty());
        assertEquals(0, host.timers.size());
    }

    @Test
    public void aSecondStart_isRejectedInEveryStateThatIsNotIdle_andChangesNothing() {
        host.granted = false;
        controller.start("s1", false, 0, camera);
        assertEquals(State.AWAITING_PERMISSION, controller.state());
        controller.start("d1", false, 0, camera);
        host.granted = true;
        controller.onMicrophoneAnswer();
        assertEquals(State.PREPARING, controller.state());
        controller.start("d2", false, 0, camera);
        long id = controller.currentId();
        controller.onRecordingSetReady(camera, id);
        controller.start("d3", false, 0, camera);
        controller.onStarted(id);
        controller.start("d4", false, 0, camera);
        write(camera.file, 10);
        controller.stop("p1");
        controller.start("d5", false, 0, camera);
        for (String duplicate : Arrays.asList("d1", "d2", "d3", "d4", "d5")) {
            assertSettledOnce(duplicate, "rejected a video recording is already in progress");
        }
        assertEquals("one recording, one bind, one recorder", 1, camera.binds.size());
        assertEquals(1, camera.recorders.size());
        assertEquals(1, host.requests);
        finalized(id, RecordingResult.ERROR_NONE);
        assertSettledOnce("s1", "resolved");
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        assertIdleAndClean(id);
    }

    // ------------------------------------------------------------------ REC-U02, U03, U12: the preview goes, the recording stays

    @Test
    public void recU02_previewStopWhileRecording_theStopCallIsNotSweptAndResolvesOnFinalize() {
        long id = startToRecording("s1");
        controller.stop("p1");
        controller.onPreviewStopping(camera);
        controller.onHostPause(camera);
        assertTrue("stop() of the preview and a pause leave the stop call alone", host.settlementsOf("p1").isEmpty());
        assertEquals("the recorder is asked to stop once", 1, camera.handle.stops);
        finalized(id, RecordingResult.ERROR_SOURCE_INACTIVE);
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        assertIdleAndClean(id);
    }

    @Test
    public void recU02_previewStopFirst_thenStopRecordVideo_getsTheFile() {
        long id = startToRecording("s1");
        controller.onPreviewStopping(camera);
        assertEquals("the recorder's stop is requested before the camera goes", 1, camera.handle.stops);
        assertEquals(State.FINALIZING, controller.state());
        controller.stop("p1");
        assertEquals("not asked twice", 1, camera.handle.stops);
        controller.stop("p2");
        assertSettledOnce("p2", "rejected a video recording stop is already in progress");
        finalized(id, RecordingResult.ERROR_NONE);
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        assertIdleAndClean(id);
    }

    @Test
    public void recU03_pauseWhileRecording_thenSourceInactiveWithAFile_isRetainedAndCollectedOnce() {
        long id = startToRecording("s1");
        controller.onHostPause(camera);
        assertEquals(State.FINALIZING, controller.state());
        assertEquals(1, camera.handle.stops);
        finalized(id, RecordingResult.ERROR_SOURCE_INACTIVE);
        assertTrue(controller.hasRetainedOutcome());
        assertIdleAndClean(id);
        assertEquals("nothing was told to anybody but the start", 1, host.settlements.size());

        controller.stop("p1");
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        controller.stop("p2");
        assertSettledOnce("p2", "rejected no video recording in progress");
        assertTrue(new File(directory, "videoTmp.mp4").isFile());
    }

    @Test
    public void recU12_pauseThenResumeBeforeFinalize_theOutcomeIsRetainedAndReturned() {
        long id = startToRecording("s1");
        controller.onHostPause(camera);
        // The host resumes and its preview is ready again before the recorder has finished.
        controller.onPreviewReady(camera);
        assertEquals("a ready preview starts nothing while a recording is finalising", 1, camera.binds.size());
        assertEquals(State.FINALIZING, controller.state());
        finalized(id, RecordingResult.ERROR_NONE);
        assertIdleAndClean(id);
        controller.stop("p1");
        assertSettledOnce("p1", "resolved videoTmp.mp4");
    }

    // ------------------------------------------------------------------ the answer of a stop call and the idle preview

    /** A recording that was stopped has finished, and the idle use cases are being bound again. */
    private long endWithTheStopCallWaitingForThePreview() {
        long id = startToRecording("s1");
        controller.stop("p1");
        camera.previewComingBack = true;
        finalized(id, RecordingResult.ERROR_NONE);
        assertTrue("not answered while the idle use cases are being bound", host.settlementsOf("p1").isEmpty());
        assertTrue(controller.isHandingOver());
        return id;
    }

    private void assertNothingElseAnswers() {
        assertFalse(controller.isHandingOver());
        assertEquals("the timer of the wait is gone", 0, host.liveTimers());
        int settled = host.settlements.size();
        controller.onPreviewReady(camera);
        controller.onHostPause(camera);
        controller.onPreviewStopping(camera);
        controller.onPreviewFailed(camera, "late");
        host.fireStaleTimers();
        assertEquals("nothing is answered a second time", settled, host.settlements.size());
    }

    @Test
    public void theStopCallIsAnsweredWhenTheIdlePreviewIsBack_andUntilThenTheRecordingIsNotOverForTheApp() {
        long id = endWithTheStopCallWaitingForThePreview();
        assertEquals("the recording itself is over", State.IDLE, controller.state());
        assertEquals(0L, controller.currentId());
        assertFalse("flip() and captureSample() are still turned away", controller.isIdle());
        assertFalse("the answer is the call's own, not a retained one", controller.hasRetainedOutcome());
        assertEquals("the camera was handed back, once", 1, count(camera.ended, id));

        controller.stop("p2");
        assertSettledOnce("p2", "rejected " + RecordingController.ERROR_STOP_IN_PROGRESS);
        controller.start("s2", false, 0, camera);
        assertSettledOnce("s2", "rejected " + RecordingController.ERROR_ALREADY_RECORDING);
        controller.onPreviewReady(new FakeCamera());
        controller.onHostPause(new FakeCamera());
        assertTrue("another session's preview answers nothing", host.settlementsOf("p1").isEmpty());

        controller.onPreviewReady(camera);
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        assertTrue(controller.isIdle());
        assertNothingElseAnswers();
        assertEquals(1, count(camera.ended, id));
        controller.stop("p3");
        assertSettledOnce("p3", "rejected " + RecordingController.ERROR_NOT_RECORDING);
        assertSettledOnce("s1", "resolved");
    }

    @Test
    public void aPauseDuringTheWaitForThePreview_answersTheStopCallAtOnceWithTheFile() {
        endWithTheStopCallWaitingForThePreview();
        controller.onHostPause(camera);
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        assertNothingElseAnswers();
    }

    @Test
    public void aStopOfThePreviewDuringTheWait_answersTheStopCallAtOnceWithTheFile() {
        endWithTheStopCallWaitingForThePreview();
        controller.onPreviewStopping(camera);
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        assertNothingElseAnswers();
    }

    @Test
    public void aPreviewThatFailsDuringTheWait_answersTheStopCallAtOnceWithTheFile() {
        endWithTheStopCallWaitingForThePreview();
        controller.onPreviewFailed(camera, "the camera was lost");
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        assertNothingElseAnswers();
    }

    @Test
    public void aDestroyedHostDuringTheWait_givesTheStopCallItsFile_notTheRejectionOfAnUnfinishedRecording() {
        endWithTheStopCallWaitingForThePreview();
        controller.onDestroy();
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        assertTrue(camera.file.isFile());
        assertNothingElseAnswers();
    }

    @Test
    public void aPreviewThatDoesNotComeBack_answersTheStopCallAtTheBound() {
        endWithTheStopCallWaitingForThePreview();
        host.advance(RecordingController.HANDOVER_TIMEOUT_MS - 1);
        assertTrue(host.settlementsOf("p1").isEmpty());
        host.advance(1);
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        assertNothingElseAnswers();
    }

    @Test
    public void theBoundOfAnEarlierWait_answersNothingOfALaterStopCall() {
        endWithTheStopCallWaitingForThePreview();
        controller.onPreviewReady(camera);
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        camera.handle = new FakeHandle();
        long second = startToRecording("s2");
        controller.stop("p2");
        finalized(second, RecordingResult.ERROR_NONE);
        assertTrue(controller.isHandingOver());
        host.fireStaleTimers();
        assertTrue("the bound of the first wait is not the second's", host.settlementsOf("p2").isEmpty());
        assertTrue(controller.isHandingOver());
        controller.onPreviewReady(camera);
        assertSettledOnce("p2", "resolved videoTmp_1.mp4");
    }

    @Test
    public void anErrorWaitsTheSameWay_andARecordingThatEndedByItselfIsRetainedWithoutAnyWait() {
        long id = startToRecording("s1");
        controller.stop("p1");
        camera.previewComingBack = true;
        finalized(id, RecordingResult.ERROR_ENCODING_FAILED);
        assertTrue(host.settlementsOf("p1").isEmpty());
        assertFalse("the file of a failed recording is deleted when it fails", camera.file.exists());
        controller.onPreviewReady(camera);
        assertSettledOnce("p1", "rejected " + RecordingResult.ERROR_FAILED_PREFIX + "ERROR_ENCODING_FAILED");

        // Nobody waits for a recording that ends by itself: its outcome is retained at once.
        camera.handle = new FakeHandle();
        long second = startToRecording("s2");
        finalized(second, RecordingResult.ERROR_DURATION_LIMIT_REACHED);
        assertFalse(controller.isHandingOver());
        assertTrue(controller.hasRetainedOutcome());
        assertTrue("flip() and captureSample() are served again", controller.isIdle());
        controller.stop("p2");
        assertEquals(1, host.settlementsOf("p2").size());
        assertTrue(host.settlementsOf("p2").toString(), host.settlementsOf("p2").get(0).startsWith("p2 resolved videoTmp"));
    }

    @Test
    public void aCallMadeFromInsideTheAnswer_findsNoStopCallWaiting_andTheNextRecordingIsAccepted() {
        endWithTheStopCallWaitingForThePreview();
        camera.handle = new FakeHandle();
        host.onSettlement = new Runnable() {
            @Override
            public void run() {
                assertFalse(controller.isHandingOver());
                assertTrue(controller.isIdle());
                controller.start("s2", false, 0, camera);
            }
        };
        controller.onPreviewReady(camera);
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        assertEquals("the start made from inside the answer was accepted", State.PREPARING, controller.state());
        assertTrue(host.settlementsOf("s2").isEmpty());
        assertEquals(2, camera.binds.size());
    }

    // ------------------------------------------------------------------ a preview that is leaving

    /** What takes the camera away in the same turn in which the recording is told. */
    private enum Departure {
        PAUSE,
        STOP,
        DESTROY
    }

    private void depart(Departure departure) {
        switch (departure) {
            case PAUSE:
                controller.onHostPause(camera);
                return;
            case STOP:
                controller.onPreviewStopping(camera);
                return;
            default:
                controller.onDestroy();
        }
    }

    /** How far the recording had come, and how its recorder answers. */
    private enum Reached {
        PREPARING,
        PREPARING_WITH_A_STOP_CALL,
        STARTING_AND_FINALISED_INSIDE_STOP,
        STARTING_AND_THE_RECORDER_CANNOT_BE_STOPPED,
        RECORDING_AND_FINALISED_INSIDE_STOP,
        RECORDING_AND_THE_RECORDER_CANNOT_BE_STOPPED
    }

    private long reach(Reached reached) {
        switch (reached) {
            case PREPARING:
            case PREPARING_WITH_A_STOP_CALL:
                controller.start("s1", false, 0, camera);
                assertEquals(State.PREPARING, controller.state());
                return controller.currentId();
            case STARTING_AND_FINALISED_INSIDE_STOP:
            case STARTING_AND_THE_RECORDER_CANNOT_BE_STOPPED:
                startToStarting("s1");
                break;
            default:
                startToRecording("s1");
        }
        final long id = controller.currentId();
        if (reached == Reached.STARTING_AND_FINALISED_INSIDE_STOP || reached == Reached.RECORDING_AND_FINALISED_INSIDE_STOP) {
            camera.handle.duringStop = new Runnable() {
                @Override
                public void run() {
                    finalized(id, RecordingResult.ERROR_NONE);
                }
            };
        } else {
            camera.handle.stopFailure = new IllegalStateException("stop");
            camera.handle.closeFailure = new IllegalStateException("close");
        }
        return id;
    }

    /**
     * The camera of a preview that is paused, stopped or destroyed goes in the same turn. Whatever
     * ends inside that turn hands it back as a camera that is leaving: nothing is to be bound on it.
     */
    @Test
    public void aRecordingThatEndsWhileItsPreviewLeaves_saysSoWhenItHandsTheCameraBack_onceAndSettlesOnce() throws IOException {
        for (Departure departure : Departure.values()) {
            for (Reached reached : Reached.values()) {
                String label = departure + " while " + reached;
                host = new FakeHost();
                camera = new FakeCamera();
                camera.previewComingBack = true;
                controller = new RecordingController(
                    host,
                    new VideoFileStore(folder.newFolder(departure + "-" + reached), VideoFileStoreTest.FILE_KEY)
                );
                long id = reach(reached);
                if (reached == Reached.PREPARING_WITH_A_STOP_CALL) {
                    // Ends the recording by itself, with the preview staying; the departure finds none.
                    controller.stop("p1");
                    assertEquals(label, Arrays.asList("#" + id + " stays"), camera.handedBack);
                    depart(departure);
                    assertEquals(label + ": handed back once", 1, camera.handedBack.size());
                    assertEquals(label, 1, host.settlementsOf("p1").size());
                } else {
                    depart(departure);
                    assertEquals(label, Arrays.asList("#" + id + " leaves"), camera.handedBack);
                }
                assertEquals(label, 1, host.settlementsOf("s1").size());
                assertEquals(label, State.IDLE, controller.state());
                assertFalse(label + ": nobody waits for a preview that is gone", controller.isHandingOver());
                assertEquals(label, 0, host.liveTimers());
                int settled = host.settlements.size();
                host.fireStaleTimers();
                finalized(id, RecordingResult.ERROR_NONE);
                assertEquals(label + ": nothing is settled by what comes late", settled, host.settlements.size());
                assertEquals(label + ": nor is the camera handed back again", 1, camera.handedBack.size());
            }
        }
    }

    @Test
    public void aRecordingThatWaitsForTheMicrophoneWhenItsPreviewIsStoppedOrDestroyed_handsBackACameraThatLeaves() {
        for (Departure departure : new Departure[] { Departure.STOP, Departure.DESTROY }) {
            host = new FakeHost();
            host.granted = false;
            camera = new FakeCamera();
            controller = new RecordingController(host, new VideoFileStore(directory, VideoFileStoreTest.FILE_KEY));
            controller.start("s1", false, 0, camera);
            assertEquals(State.AWAITING_PERMISSION, controller.state());
            depart(departure);
            assertEquals(departure.toString(), Arrays.asList("#1 leaves"), camera.handedBack);
            assertSettledOnce("s1", "rejected " + RecordingController.ERROR_STOPPED_BEFORE_STARTED);
        }
    }

    /** Only the turn of the departure says so: what ends at any other time is the session's to decide about. */
    @Test
    public void everyOtherEndOfARecording_handsBackACameraWhosePreviewStays() {
        // The recorder finalises after the turn of the pause: the session knows by then that it is paused.
        long id = startToRecording("s1");
        controller.onHostPause(camera);
        assertTrue("the recorder has not finished yet", camera.handedBack.isEmpty());
        finalized(id, RecordingResult.ERROR_NONE);
        controller.onHostResume();
        controller.stop("p1");

        id = startToRecording("s2");
        controller.stop("p2");
        finalized(id, RecordingResult.ERROR_NONE);

        id = startToRecording("s3");
        finalized(id, RecordingResult.ERROR_DURATION_LIMIT_REACHED);

        id = startToRecording("s4");
        controller.stop("p4");
        host.advance(RecordingController.RECORD_FINALIZE_TIMEOUT_MS);

        controller.start("s5", false, 0, camera);
        controller.stop("p5");

        controller.start("s6", false, 0, camera);
        controller.onRecordingSetFailed(camera, controller.currentId(), "no such set");

        controller.start("s7", false, 0, camera);
        host.advance(RecordingController.PREPARE_TIMEOUT_MS);

        camera.bindFailure = new IllegalStateException("bind");
        controller.start("s8", false, 0, camera);
        camera.bindFailure = null;

        camera.startFailure = new IllegalStateException("start");
        controller.start("s9", false, 0, camera);
        controller.onRecordingSetReady(camera, controller.currentId());
        camera.startFailure = null;

        controller.start("s10", false, 0, camera);
        controller.onPreviewFailed(camera, "the camera was lost");

        List<String> expected = new ArrayList<>();
        for (int n = 1; n <= 10; n++) {
            expected.add("#" + n + " stays");
        }
        assertEquals(expected, camera.handedBack);
    }

    // ------------------------------------------------------------------ an idle preview that does not come back

    /**
     * The session says that nothing is coming back when the idle use cases could not be bound: the
     * answer is given in the turn of the Finalize, and no timer is armed for it.
     */
    @Test
    public void aStopCallWithNoPreviewToWaitFor_isAnsweredInTheTurnOfTheFinalize_withoutATimer() {
        for (int error : new int[] { RecordingResult.ERROR_NONE, RecordingResult.ERROR_ENCODING_FAILED }) {
            host = new FakeHost();
            camera = new FakeCamera();
            controller = new RecordingController(host, new VideoFileStore(directory, VideoFileStoreTest.FILE_KEY));
            long id = startToRecording("s1");
            controller.stop("p1");
            int timers = host.timers.size();
            finalized(id, error);
            assertEquals(1, host.settlementsOf("p1").size());
            assertFalse(controller.isHandingOver());
            assertEquals("no bound was armed for a wait that never began", timers, host.timers.size());
            assertNothingElseAnswers();
        }
    }

    /** What ended one wait is not taken for the end of the next one. */
    @Test
    public void whatEndedAnEarlierWait_endsNoLaterOne() {
        for (String ended : new String[] { "ready", "failed", "timeout" }) {
            host = new FakeHost();
            camera = new FakeCamera();
            controller = new RecordingController(host, new VideoFileStore(directory, VideoFileStoreTest.FILE_KEY));
            endWithTheStopCallWaitingForThePreview();
            if (ended.equals("ready")) {
                controller.onPreviewReady(camera);
            } else if (ended.equals("failed")) {
                controller.onPreviewFailed(camera, "the camera was lost");
            } else {
                host.advance(RecordingController.HANDOVER_TIMEOUT_MS);
            }
            assertEquals(ended, 1, host.settlementsOf("p1").size());

            camera.handle = new FakeHandle();
            long second = startToRecording("s2");
            controller.stop("p2");
            finalized(second, RecordingResult.ERROR_NONE);
            assertTrue(ended, controller.isHandingOver());
            host.fireStaleTimers();
            finalized(second, RecordingResult.ERROR_NONE);
            finalized(second - 1, RecordingResult.ERROR_NONE);
            assertTrue(ended + ": the second wait goes on", host.settlementsOf("p2").isEmpty());
            controller.stop("p3");
            assertSettledOnce("p3", "rejected " + RecordingController.ERROR_STOP_IN_PROGRESS);
            controller.onPreviewReady(camera);
            assertEquals(ended, 1, host.settlementsOf("p2").size());
            assertEquals(ended, 1, host.settlementsOf("p1").size());
            assertNothingElseAnswers();
        }
    }

    // ------------------------------------------------------------------ REC-U04: identity

    @Test
    public void recU04_eventsOfAnotherRecordingAreIgnored_andSoAreTheSessionsOwnChanges() {
        long id = startToStarting("s1");
        controller.onStarted(id + 1);
        controller.onStarted(id - 1);
        finalized(id + 7, RecordingResult.ERROR_ENCODING_FAILED);
        assertEquals(State.STARTING, controller.state());
        assertTrue(host.settlements.isEmpty());
        assertTrue("another recording's Finalize deletes nothing of this one", camera.file.isFile());

        controller.onStarted(id);
        write(camera.file, 100);
        // A rebind of the preview, a readiness report or an answer for another id change nothing.
        controller.onPreviewReady(camera);
        controller.onRecordingSetReady(camera, id);
        controller.onRecordingSetFailed(camera, id, "late");
        controller.onRecordingSetReady(new FakeCamera(), id);
        controller.onHostPause(new FakeCamera());
        controller.onPreviewStopping(new FakeCamera());
        controller.onPreviewFailed(new FakeCamera(), "another session");
        assertEquals(State.RECORDING, controller.state());
        assertEquals(1, camera.recorders.size());
        assertEquals(0, camera.handle.stops);
        assertSettledOnce("s1", "resolved");
    }

    @Test
    public void anOldRecordingsEventsAfterANewOneBegan_touchNeitherTheNewCallNorItsFile() {
        long first = startToRecording("s1");
        controller.stop("p1");
        host.advance(RecordingController.RECORD_FINALIZE_TIMEOUT_MS);
        assertSettledOnce("p1", "rejected video recording did not finalise within 5000ms");
        File firstFile = camera.file;

        camera.handle = new FakeHandle();
        long second = startToRecording("s2");
        File secondFile = camera.file;
        assertNotEquals("the name of a file whose recorder may still write it stays taken", firstFile.getName(), secondFile.getName());
        assertEquals("videoTmp_1.mp4", secondFile.getName());

        controller.onStarted(first);
        finalized(first, RecordingResult.ERROR_NONE);
        assertFalse("the old recording's late Finalize deletes its own file", firstFile.exists());
        assertTrue("and not the new one's", secondFile.isFile());
        assertEquals(State.RECORDING, controller.state());
        assertEquals("the new recording is not stopped by it", 0, camera.handle.stops);

        controller.stop("p2");
        finalized(second, RecordingResult.ERROR_NONE);
        assertSettledOnce("p2", "resolved videoTmp_1.mp4");
        assertSettledOnce("s2", "resolved");
        assertEquals(1, count(camera.ended, second));
    }

    @Test
    public void aTimerOfAnEarlierRecordingThatFiresAllTheSame_doesNothingToTheRecordingThatIsCurrent() {
        // The first recording went through every state that arms a deadline, and ended: its
        // timers are cancelled. They fire all the same, in each state a deadline acts in.
        long first = startToRecording("s1");
        controller.stop("p1");
        finalized(first, RecordingResult.ERROR_NONE);
        assertSettledOnce("p1", "resolved videoTmp.mp4");

        camera.handle = new FakeHandle();
        long second = startToStarting("s2");
        host.fireStaleTimers();
        assertEquals("the start deadline of the first recording does not cancel the second start", State.STARTING, controller.state());
        assertTrue(host.settlementsOf("s2").isEmpty());
        assertEquals(0, camera.handle.stops);

        controller.onStarted(second);
        write(camera.file, 2048);
        controller.stop("p2");
        assertEquals(State.FINALIZING, controller.state());
        host.fireStaleTimers();
        assertEquals("nor does its finalise deadline give the second recording up", State.FINALIZING, controller.state());
        assertTrue(host.settlementsOf("p2").isEmpty());
        assertEquals(0, controller.abandonedCount());
        assertEquals("the second recording is not closed by it", 0, camera.handle.closes);

        finalized(second, RecordingResult.ERROR_NONE);
        assertSettledOnce("s2", "resolved");
        assertSettledOnce("p2", "resolved videoTmp_1.mp4");
        assertIdleAndClean(second);
    }

    // ------------------------------------------------------------------ REC-U05: the finalise deadline

    @Test
    public void recU05_noFinalize_theDeadlineIsAnErrorAndTheCleanupRunsOnce_aLateFinalizeOnlyDeletesItsFile() {
        long id = startToRecording("s1");
        controller.stop("p1");
        host.advance(RecordingController.RECORD_FINALIZE_TIMEOUT_MS - 1);
        assertTrue(host.settlementsOf("p1").isEmpty());
        host.advance(1);
        assertSettledOnce("p1", "rejected video recording did not finalise within 5000ms");
        assertEquals("the recording is closed at the deadline", 1, camera.handle.closes);
        assertTrue("its file is not deleted while its recorder may still write it", camera.file.isFile());
        assertEquals(1, controller.abandonedCount());
        assertIdleAndClean(id);

        finalized(id, RecordingResult.ERROR_NONE);
        assertFalse("the late Finalize deletes the file nobody was given", camera.file.exists());
        assertEquals(0, controller.abandonedCount());
        assertEquals("and hands nothing back a second time", 1, count(camera.ended, id));
        assertFalse(controller.hasRetainedOutcome());
        assertEquals("nothing more is settled", 2, host.settlements.size());
        finalized(id, RecordingResult.ERROR_NONE);
        assertEquals(2, host.settlements.size());
    }

    @Test
    public void recU05_theDeadlineWithoutAStopCall_isRetainedAsAnError() {
        long id = startToRecording("s1");
        controller.onPreviewStopping(camera);
        host.advance(RecordingController.RECORD_FINALIZE_TIMEOUT_MS);
        assertIdleAndClean(id);
        assertTrue(controller.hasRetainedOutcome());
        controller.stop("p1");
        assertSettledOnce("p1", "rejected video recording did not finalise within 5000ms");
        controller.stop("p2");
        assertSettledOnce("p2", "rejected no video recording in progress");
    }

    @Test
    public void abandonedRecordingsAreBounded_andAForgottenOnesFileIsLeftAlone() {
        List<File> files = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < RecordingController.MAX_ABANDONED + 2; i++) {
            camera.handle = new FakeHandle();
            ids.add(startToRecording("s" + i));
            files.add(camera.file);
            controller.onPreviewStopping(camera);
            host.advance(RecordingController.RECORD_FINALIZE_TIMEOUT_MS);
        }
        assertEquals(RecordingController.MAX_ABANDONED, controller.abandonedCount());
        finalized(ids.get(0), RecordingResult.ERROR_NONE);
        assertTrue("a recording that was forgotten keeps its file", files.get(0).isFile());
        finalized(ids.get(ids.size() - 1), RecordingResult.ERROR_NONE);
        assertFalse(files.get(files.size() - 1).exists());
    }

    // ------------------------------------------------------------------ REC-U06: stop in every state

    @Test
    public void recU06_stopWithNothingRecorded_andStopTwice() {
        controller.stop("p0");
        assertSettledOnce("p0", "rejected no video recording in progress");

        long id = startToRecording("s1");
        controller.stop("p1");
        controller.stop("p2");
        controller.stop("p3");
        assertSettledOnce("p2", "rejected a video recording stop is already in progress");
        assertSettledOnce("p3", "rejected a video recording stop is already in progress");
        assertEquals("the recorder is asked once", 1, camera.handle.stops);
        finalized(id, RecordingResult.ERROR_NONE);
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        controller.stop("p4");
        assertSettledOnce("p4", "rejected no video recording in progress");
    }

    @Test
    public void recU06_stopWhilePreparing_cancelsTheStart_andBothCallsAreRejected() {
        controller.start("s1", false, 0, camera);
        long id = controller.currentId();
        controller.stop("p1");
        assertSettledOnce("s1", "rejected video recording was stopped before it started");
        assertSettledOnce("p1", "rejected no video recording in progress");
        assertIdleAndClean(id);
        // The recording use cases that were asked for become ready after all: nothing starts.
        controller.onRecordingSetReady(camera, id);
        assertTrue(camera.recorders.isEmpty());
        assertEquals(State.IDLE, controller.state());
        assertFalse(controller.hasRetainedOutcome());
    }

    @Test
    public void recU06_stopWhileStarting_stopsTheRecorder_andItsFileIsNeverAVideo() {
        long id = startToStarting("s1");
        controller.stop("p1");
        assertSettledOnce("s1", "rejected video recording was stopped before it started");
        assertSettledOnce("p1", "rejected no video recording in progress");
        assertEquals(State.FINALIZING, controller.state());
        assertEquals(1, camera.handle.stops);

        // The recorder says Start after all, and writes a perfectly good file.
        controller.onStarted(id);
        write(camera.file, 5000);
        controller.stop("p2");
        assertSettledOnce("p2", "rejected no video recording in progress");
        controller.start("s2", false, 0, camera);
        assertSettledOnce("s2", "rejected a video recording is already in progress");
        finalized(id, RecordingResult.ERROR_NONE);
        assertFalse("a cancelled start is never a video", camera.file.exists());
        assertFalse("and never a retained outcome", controller.hasRetainedOutcome());
        assertSettledOnce("s1", "rejected video recording was stopped before it started");
        assertIdleAndClean(id);
        controller.stop("p3");
        assertSettledOnce("p3", "rejected no video recording in progress");
    }

    // ------------------------------------------------------------------ REC-U07: the microphone permission

    @Test
    public void recU07_theStartIsClaimedBeforeTheDialog_pauseIsIgnored_denialRejectsAndLeavesEverythingUsable() {
        host.granted = false;
        host.onRequest = new Runnable() {
            @Override
            public void run() {
                assertEquals("claimed before the dialog is asked for", State.AWAITING_PERMISSION, controller.state());
            }
        };
        controller.start("s1", false, 0, camera);
        long id = controller.currentId();
        assertEquals(1, host.requests);
        assertTrue("no camera work before the answer", camera.binds.isEmpty());
        controller.start("s2", false, 0, camera);
        assertSettledOnce("s2", "rejected a video recording is already in progress");

        // The dialog pauses the host and its preview; the controller does not take that for an end.
        controller.onHostPause(camera);
        camera.notReady = "camera preview is not ready";
        assertEquals(State.AWAITING_PERMISSION, controller.state());
        assertTrue(host.settlementsOf("s1").isEmpty());

        controller.onMicrophoneAnswer();
        assertSettledOnce("s1", "rejected Permission failed: user denied access to microphone.");
        assertIdleAndClean(id);
        assertTrue(camera.binds.isEmpty());

        // The preview comes back and the next recording, with the permission, is an ordinary one.
        camera.notReady = null;
        host.granted = true;
        long next = startToRecording("s3");
        assertNotEquals(id, next);
        assertSettledOnce("s3", "resolved");
        assertEquals("not asked again once granted", 1, host.requests);
    }

    @Test
    public void recU07_grantedBeforeTheHostResumed_waitsForTheReadyPreview_thenBinds() {
        host.granted = false;
        controller.start("s1", false, 0, camera);
        long id = controller.currentId();
        controller.onHostPause(camera);
        camera.notReady = "camera preview is not ready";
        host.granted = true;
        controller.onMicrophoneAnswer();
        assertEquals(State.PREPARING, controller.state());
        assertTrue("the preview is not back yet: nothing is bound", camera.binds.isEmpty());
        controller.onPreviewReady(camera);
        assertTrue("a report that is not true yet binds nothing", camera.binds.isEmpty());

        camera.notReady = null;
        controller.onPreviewReady(camera);
        assertEquals(Arrays.asList(id), camera.binds);
        controller.onPreviewReady(camera);
        assertEquals("bound once", 1, camera.binds.size());
        controller.onRecordingSetReady(camera, id);
        controller.onStarted(id);
        assertSettledOnce("s1", "resolved");
        assertEquals(Arrays.asList("#" + id + " limit=0 audio=true"), camera.recorders);
    }

    @Test
    public void recU07_theHostResumedBeforeTheAnswer_bindsAtOnceWhenThePreviewIsReady() {
        host.granted = false;
        controller.start("s1", false, 0, camera);
        long id = controller.currentId();
        controller.onHostPause(camera);
        controller.onPreviewReady(camera);
        assertTrue("a ready preview binds nothing before the answer", camera.binds.isEmpty());
        host.granted = true;
        controller.onMicrophoneAnswer();
        assertEquals(Arrays.asList(id), camera.binds);
    }

    @Test
    public void recU07_afterTheGrant_aPreviewThatNeverComesBack_endsAtTheDeadline() {
        host.granted = false;
        controller.start("s1", false, 0, camera);
        long id = controller.currentId();
        camera.notReady = "camera preview is not ready";
        host.granted = true;
        controller.onMicrophoneAnswer();
        host.advance(RecordingController.PREPARE_TIMEOUT_MS);
        assertSettledOnce("s1", "rejected failed to start video recording: the camera was not ready within 10000ms");
        assertIdleAndClean(id);
    }

    @Test
    public void recU07_afterTheGrant_aCameraThatIsBusy_rejectsTheStart() {
        host.granted = false;
        controller.start("s1", false, 0, camera);
        long id = controller.currentId();
        camera.busy = "video recording cannot start while a capture is in progress";
        host.granted = true;
        controller.onMicrophoneAnswer();
        assertSettledOnce("s1", "rejected video recording cannot start while a capture is in progress");
        assertTrue(camera.binds.isEmpty());
        assertIdleAndClean(id);
    }

    @Test
    public void recU07_aCancelledStart_isNotStartedByItsLateAnswer_andALateAnswerDoesNotResolveANewCall() {
        host.granted = false;
        controller.start("s1", false, 0, camera);
        long first = controller.currentId();
        controller.onPreviewStopping(camera);
        assertSettledOnce("s1", "rejected camera stopped before the recording started");
        assertIdleAndClean(first);

        // The user answers the dialog of the start that is gone.
        host.granted = true;
        controller.onMicrophoneAnswer();
        assertEquals(State.IDLE, controller.state());
        assertTrue("the old recording is not started", camera.binds.isEmpty());
        assertEquals(1, host.settlements.size());

        // A new start does not need the dialog any more; an answer that arrives now is nobody's.
        controller.start("s2", false, 0, camera);
        long second = controller.currentId();
        controller.onMicrophoneAnswer();
        assertEquals(State.PREPARING, controller.state());
        assertEquals("bound once, by the start itself", Arrays.asList(second), camera.binds);
        assertTrue("and the answer resolves nothing", host.settlementsOf("s2").isEmpty());
    }

    @Test
    public void recU07_aPermissionThatIsNotDeclared_isRejectedAtOnce_withoutADialog() {
        host.granted = false;
        host.declared = false;
        controller.start("s1", false, 0, camera);
        assertSettledOnce("s1", "rejected " + RecordingController.ERROR_MICROPHONE_NOT_DECLARED);
        assertEquals(0, host.requests);
        assertTrue("an audio recording is not silently made silent", camera.recorders.isEmpty());
        assertTrue(camera.binds.isEmpty());
        assertIdleAndClean(1);
        // The same host can record without audio.
        camera.audioDisabled = true;
        startToRecording("s2");
        assertEquals(Arrays.asList("#2 limit=0 audio=false"), camera.recorders);
    }

    @Test
    public void recU07_aRequestThatThrows_rejectsOnce_andARequestAnsweredFromInsideItself_isHandledOnce() {
        host.granted = false;
        host.requestFailure = new IllegalStateException("launcher is not registered");
        controller.start("s1", false, 0, camera);
        assertSettledOnce("s1", "rejected failed to start video recording: IllegalStateException: launcher is not registered");
        assertIdleAndClean(1);

        host.requestFailure = null;
        host.onRequest = new Runnable() {
            @Override
            public void run() {
                host.granted = true;
                controller.onMicrophoneAnswer();
            }
        };
        controller.start("s2", false, 0, camera);
        assertEquals(State.PREPARING, controller.state());
        assertEquals(Arrays.asList(2L), camera.binds);
        assertTrue(host.settlementsOf("s2").isEmpty());
    }

    @Test
    public void recU07_previewStopAndStopRecordVideoDuringTheDialog_cancelTheStart() {
        host.granted = false;
        controller.start("s1", false, 0, camera);
        controller.stop("p1");
        assertSettledOnce("s1", "rejected video recording was stopped before it started");
        assertSettledOnce("p1", "rejected no video recording in progress");
        assertIdleAndClean(1);
    }

    // ------------------------------------------------------------------ REC-U08: every Finalize class

    @Test
    public void recU08_everyFinalizeClass_inRecording_withAStopCallWaiting() {
        Object[][] cases = {
            { RecordingResult.ERROR_NONE, 100, "resolved", true },
            { RecordingResult.ERROR_DURATION_LIMIT_REACHED, 100, "resolved", true },
            { RecordingResult.ERROR_FILE_SIZE_LIMIT_REACHED, 100, "resolved", true },
            { RecordingResult.ERROR_SOURCE_INACTIVE, 100, "resolved", true },
            { RecordingResult.ERROR_INSUFFICIENT_STORAGE, 100, "resolved", true },
            { RecordingResult.ERROR_NONE, 0, "rejected video recording failed: the output file is missing or empty", false },
            {
                RecordingResult.ERROR_DURATION_LIMIT_REACHED,
                -1,
                "rejected video recording failed: the output file is missing or empty",
                false
            },
            { RecordingResult.ERROR_SOURCE_INACTIVE, 0, "rejected video recording failed: ERROR_SOURCE_INACTIVE", false },
            { RecordingResult.ERROR_SOURCE_INACTIVE, -1, "rejected video recording failed: ERROR_SOURCE_INACTIVE", false },
            { RecordingResult.ERROR_INSUFFICIENT_STORAGE, 0, "rejected video recording failed: ERROR_INSUFFICIENT_STORAGE", false },
            { RecordingResult.ERROR_UNKNOWN, 100, "rejected video recording failed: ERROR_UNKNOWN", false },
            { RecordingResult.ERROR_RECORDER_ERROR, 100, "rejected video recording failed: ERROR_RECORDER_ERROR", false },
            { RecordingResult.ERROR_ENCODING_FAILED, 100, "rejected video recording failed: ERROR_ENCODING_FAILED", false },
            { RecordingResult.ERROR_NO_VALID_DATA, 0, "rejected video recording failed: ERROR_NO_VALID_DATA", false },
            { RecordingResult.ERROR_INVALID_OUTPUT_OPTIONS, 100, "rejected video recording failed: ERROR_INVALID_OUTPUT_OPTIONS", false },
            {
                RecordingResult.ERROR_RECORDING_GARBAGE_COLLECTED,
                100,
                "rejected video recording failed: ERROR_RECORDING_GARBAGE_COLLECTED",
                false
            },
            { 77, 100, "rejected video recording failed: error 77", false }
        };
        int n = 0;
        for (Object[] each : cases) {
            String start = "s" + n;
            String stop = "p" + n;
            n++;
            camera.handle = new FakeHandle();
            long id = startToRecording(start);
            File file = camera.file;
            int bytes = (Integer) each[1];
            if (bytes < 0) {
                assertTrue(file.delete());
            } else {
                write(file, bytes);
            }
            controller.stop(stop);
            finalized(id, (Integer) each[0]);
            String label = RecordingResult.nameOf((Integer) each[0]) + " with " + bytes + " bytes";
            boolean kept = (Boolean) each[3];
            assertEquals(label, Arrays.asList(stop + " " + each[2] + (kept ? " " + file.getName() : "")), host.settlementsOf(stop));
            assertEquals(label + ": a video is kept, anything else is deleted", kept, file.exists());
            assertFalse(label, controller.hasRetainedOutcome());
            assertIdleAndClean(id);
            if (kept) {
                // Out of the way of the next case, which expects the first free name again.
                assertTrue(file.delete());
            }
        }
    }

    // ------------------------------------------------------------------ REC-U09: the recorder cannot be started

    @Test
    public void recU09_startingTheRecorderThrows_oneRejection_noFileLeft_idle_andTheNextStartIsAccepted() {
        Object[][] cases = {
            {
                new SecurityException(
                    "Attempted to enable audio for recording but application does not have RECORD_AUDIO permission granted."
                ),
                "microphone permission is not granted"
            },
            {
                new IllegalStateException("A recording is already in progress"),
                "IllegalStateException: A recording is already in progress"
            },
            { new IllegalArgumentException("bad output"), "IllegalArgumentException: bad output" },
            { new RuntimeException(), "RuntimeException" }
        };
        int n = 0;
        for (Object[] each : cases) {
            String start = "s" + n++;
            camera.startFailure = (RuntimeException) each[0];
            controller.start(start, false, 0, camera);
            long id = controller.currentId();
            controller.onRecordingSetReady(camera, id);
            assertSettledOnce(start, "rejected failed to start video recording: " + each[1]);
            assertFalse("the file that was reserved is gone", camera.file.exists());
            assertEquals("no file is left in the directory", 0, directory.list().length);
            assertFalse(controller.hasRetainedOutcome());
            assertIdleAndClean(id);
        }
        camera.startFailure = null;
        long id = startToRecording("ok");
        assertSettledOnce("ok", "resolved");
        assertEquals("videoTmp.mp4", camera.file.getName());
        assertEquals(n + 1, id);
    }

    @Test
    public void recU09_aDirectoryThatCannotTakeTheFile_rejectsOnce_beforeAnyRecorderExists() throws IOException {
        File notADirectory = folder.newFile("occupied");
        controller = new RecordingController(host, new VideoFileStore(new File(notADirectory, "below"), VideoFileStoreTest.FILE_KEY));
        controller.start("s1", false, 0, camera);
        controller.onRecordingSetReady(camera, controller.currentId());
        assertSettledOnce("s1", "rejected failed to start video recording: IOException: the directory for the video cannot be created");
        assertTrue(camera.recorders.isEmpty());
        assertIdleAndClean(1);
    }

    // ------------------------------------------------------------------ REC-U10: the recording ends by itself

    @Test
    public void recU10_anAutomaticEnd_isRetained_handsTheCameraBackOnce_andIsCollectedLater() {
        int[] codes = {
            RecordingResult.ERROR_DURATION_LIMIT_REACHED,
            RecordingResult.ERROR_FILE_SIZE_LIMIT_REACHED,
            RecordingResult.ERROR_SOURCE_INACTIVE
        };
        int n = 0;
        for (int code : codes) {
            String start = "s" + n;
            String stop = "p" + n;
            n++;
            camera.handle = new FakeHandle();
            long id = startToRecording(start);
            File file = camera.file;
            finalized(id, code);
            String label = RecordingResult.nameOf(code);
            assertTrue(label, controller.hasRetainedOutcome());
            assertEquals(label + ": the recorder is not asked to stop what has ended", 0, camera.handle.stops);
            assertIdleAndClean(id);
            assertTrue(label + ": nothing but the start was settled", host.settlementsOf(stop).isEmpty());
            controller.stop(stop);
            assertSettledOnce(stop, "resolved " + file.getName());
            assertFalse(controller.hasRetainedOutcome());
            assertTrue(file.delete());
        }
    }

    @Test
    public void recU10_anAutomaticErrorIsRetainedToo_andItsFileIsDeleted() {
        long id = startToRecording("s1");
        finalized(id, RecordingResult.ERROR_ENCODING_FAILED);
        assertFalse(camera.file.exists());
        assertIdleAndClean(id);
        controller.stop("p1");
        assertSettledOnce("p1", "rejected video recording failed: ERROR_ENCODING_FAILED");
        controller.stop("p2");
        assertSettledOnce("p2", "rejected no video recording in progress");
    }

    // ------------------------------------------------------------------ retained outcome and its replacement

    @Test
    public void aStartThatIsTurnedAway_doesNotLoseTheRetainedOutcome_andAnAcceptedOneReplacesItWithoutDeletingTheFile() {
        long first = startToRecording("s1");
        File firstFile = camera.file;
        finalized(first, RecordingResult.ERROR_DURATION_LIMIT_REACHED);
        assertTrue(controller.hasRetainedOutcome());

        controller.start("r1", false, 0, null);
        camera.notReady = "camera preview is not ready";
        controller.start("r2", false, 0, camera);
        camera.notReady = null;
        camera.busy = "video recording cannot start while a capture sample is in progress";
        controller.start("r3", false, 0, camera);
        camera.busy = null;
        assertTrue("three starts were turned away; the outcome is still there", controller.hasRetainedOutcome());

        camera.handle = new FakeHandle();
        long second = startToRecording("s2");
        assertFalse("an accepted start replaces it", controller.hasRetainedOutcome());
        assertTrue("the video nobody collected is not deleted", firstFile.isFile());
        assertEquals("and its name is not given to the new recording", "videoTmp_1.mp4", camera.file.getName());
        controller.stop("p2");
        finalized(second, RecordingResult.ERROR_NONE);
        assertSettledOnce("p2", "resolved videoTmp_1.mp4");
    }

    // ------------------------------------------------------------------ REC-U11: every way back to idle is the same one

    @Test
    public void recU11_startingEndsByFinalize_theStartIsRejectedWithTheMappedError_andTheFileIsDeleted() {
        int[] codes = {
            RecordingResult.ERROR_NO_VALID_DATA,
            RecordingResult.ERROR_SOURCE_INACTIVE,
            RecordingResult.ERROR_NONE,
            RecordingResult.ERROR_INVALID_OUTPUT_OPTIONS
        };
        int n = 0;
        for (int code : codes) {
            String start = "s" + n++;
            long id = startToStarting(start);
            write(camera.file, 300);
            finalized(id, code);
            assertSettledOnce(start, "rejected video recording failed: " + RecordingResult.nameOf(code));
            assertFalse("finalised before it started: never a video", camera.file.exists());
            assertFalse(controller.hasRetainedOutcome());
            assertIdleAndClean(id);
        }
    }

    @Test
    public void recU11_theStartTimeout_thenFinalize_andTheStartTimeout_thenTheDeadline() {
        long id = startToStarting("s1");
        host.advance(RecordingController.RECORD_START_TIMEOUT_MS - 1);
        assertTrue(host.settlements.isEmpty());
        host.advance(1);
        assertSettledOnce("s1", "rejected video recording did not start within 5000ms");
        assertEquals(State.FINALIZING, controller.state());
        assertEquals("the recorder that never started is stopped", 1, camera.handle.stops);
        write(camera.file, 900);
        finalized(id, RecordingResult.ERROR_NONE);
        assertFalse(camera.file.exists());
        assertFalse(controller.hasRetainedOutcome());
        assertIdleAndClean(id);

        camera.handle = new FakeHandle();
        long second = startToStarting("s2");
        File file = camera.file;
        host.advance(RecordingController.RECORD_START_TIMEOUT_MS);
        assertSettledOnce("s2", "rejected video recording did not start within 5000ms");
        host.advance(RecordingController.RECORD_FINALIZE_TIMEOUT_MS);
        assertEquals(1, camera.handle.closes);
        assertFalse("nothing to collect from a start that timed out", controller.hasRetainedOutcome());
        assertIdleAndClean(second);
        assertTrue(file.isFile());
        finalized(second, RecordingResult.ERROR_SOURCE_INACTIVE);
        assertFalse(file.exists());
    }

    @Test
    public void recU11_aFailedBind_aLateRecordingSet_andAFailedPreview_eachRejectTheStartOnce() {
        controller.start("s1", false, 0, camera);
        long id = controller.currentId();
        controller.onRecordingSetFailed(
            camera,
            id,
            "the camera cannot record video with this preview: IllegalArgumentException: No supported surface combination"
        );
        assertSettledOnce(
            "s1",
            "rejected failed to start video recording: the camera cannot record video with this preview: IllegalArgumentException: No supported surface combination"
        );
        assertIdleAndClean(id);

        controller.start("s2", false, 0, camera);
        id = controller.currentId();
        host.advance(RecordingController.PREPARE_TIMEOUT_MS);
        assertSettledOnce("s2", "rejected failed to start video recording: the camera was not ready within 10000ms");
        assertIdleAndClean(id);
        controller.onRecordingSetReady(camera, id);
        assertTrue("use cases that are ready too late start nothing", camera.recorders.isEmpty());

        controller.start("s3", false, 0, camera);
        id = controller.currentId();
        controller.onPreviewFailed(camera, "the camera failed: 3");
        assertSettledOnce("s3", "rejected failed to start video recording: the camera failed: 3");
        assertIdleAndClean(id);

        camera.bindFailure = new IllegalStateException("no lifecycle");
        controller.start("s4", false, 0, camera);
        assertSettledOnce("s4", "rejected failed to start video recording: IllegalStateException: no lifecycle");
        assertIdleAndClean(4);
    }

    @Test
    public void recU11_pauseAndPreviewStop_beforeTheRecordingStarted() {
        controller.start("s1", false, 0, camera);
        controller.onHostPause(camera);
        assertSettledOnce("s1", "rejected camera preview was paused before the recording started");
        assertIdleAndClean(1);

        controller.start("s2", false, 0, camera);
        controller.onPreviewStopping(camera);
        assertSettledOnce("s2", "rejected camera stopped before the recording started");
        assertIdleAndClean(2);

        long id = startToStarting("s3");
        controller.onHostPause(camera);
        assertSettledOnce("s3", "rejected camera preview was paused before the recording started");
        assertEquals(State.FINALIZING, controller.state());
        assertEquals(1, camera.handle.stops);
        finalized(id, RecordingResult.ERROR_SOURCE_INACTIVE);
        assertFalse(camera.file.exists());
        assertIdleAndClean(id);

        camera.handle = new FakeHandle();
        id = startToStarting("s4");
        controller.onPreviewStopping(camera);
        assertSettledOnce("s4", "rejected camera stopped before the recording started");
        controller.onPreviewFailed(camera, "late");
        controller.onHostPause(camera);
        assertEquals("asked to stop once", 1, camera.handle.stops);
        host.advance(RecordingController.RECORD_FINALIZE_TIMEOUT_MS);
        assertIdleAndClean(id);
        assertFalse(controller.hasRetainedOutcome());
    }

    @Test
    public void recU11_aFailedPreviewWhileRecording_keepsWhatWasRecorded() {
        long id = startToRecording("s1");
        controller.onPreviewFailed(camera, "the camera failed: 4");
        assertEquals(State.FINALIZING, controller.state());
        assertEquals(1, camera.handle.stops);
        finalized(id, RecordingResult.ERROR_SOURCE_INACTIVE);
        assertIdleAndClean(id);
        controller.stop("p1");
        assertSettledOnce("p1", "resolved videoTmp.mp4");
    }

    // ------------------------------------------------------------------ the recorder's own failures

    @Test
    public void stopThatThrows_closesInstead_andStillWaitsForFinalize() {
        long id = startToRecording("s1");
        camera.handle.stopFailure = new IllegalStateException("already stopped");
        controller.stop("p1");
        assertEquals(1, camera.handle.closes);
        assertEquals(State.FINALIZING, controller.state());
        assertTrue(host.settlementsOf("p1").isEmpty());
        finalized(id, RecordingResult.ERROR_NONE);
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        assertIdleAndClean(id);
    }

    @Test
    public void stopAndCloseBothThrow_theCallIsRejectedAtOnce_andNothingHangs() {
        long id = startToRecording("s1");
        camera.handle.stopFailure = new IllegalStateException("broken");
        camera.handle.closeFailure = new IllegalStateException("also broken");
        controller.stop("p1");
        assertSettledOnce("p1", "rejected failed to stop video recording: IllegalStateException: broken");
        assertIdleAndClean(id);
        assertTrue("the file is left to the recorder, which may still write it", camera.file.isFile());
        finalized(id, RecordingResult.ERROR_NONE);
        assertFalse(camera.file.exists());

        // The same failure when the preview is paused, with no call waiting: retained as an error.
        camera.handle = new FakeHandle();
        camera.handle.stopFailure = new IllegalStateException("broken");
        camera.handle.closeFailure = new IllegalStateException("also broken");
        long second = startToRecording("s2");
        controller.onHostPause(camera);
        assertIdleAndClean(second);
        controller.stop("p2");
        assertSettledOnce("p2", "rejected failed to stop video recording: IllegalStateException: broken");
    }

    @Test
    public void closeThatThrowsAtTheDeadline_doesNotKeepTheCallWaiting() {
        long id = startToRecording("s1");
        controller.stop("p1");
        camera.handle.closeFailure = new IllegalStateException("broken");
        host.advance(RecordingController.RECORD_FINALIZE_TIMEOUT_MS);
        assertSettledOnce("p1", "rejected video recording did not finalise within 5000ms");
        assertIdleAndClean(id);
    }

    // ------------------------------------------------------------------ events from inside a call

    @Test
    public void startSaidFromInsideTheRecordersStart_resolvesOnce_andTheHandleIsKept() {
        controller.start("s1", false, 0, camera);
        final long id = controller.currentId();
        camera.duringStart = new Runnable() {
            @Override
            public void run() {
                controller.onStarted(id);
            }
        };
        controller.onRecordingSetReady(camera, id);
        assertEquals(State.RECORDING, controller.state());
        assertSettledOnce("s1", "resolved");
        write(camera.file, 10);
        controller.stop("p1");
        assertEquals("the handle that came back after the event is the one that is stopped", 1, camera.handle.stops);
        finalized(id, RecordingResult.ERROR_NONE);
        assertSettledOnce("p1", "resolved videoTmp.mp4");
    }

    @Test
    public void finalizeSaidFromInsideTheRecordersStart_rejectsOnce_andTheLateHandleIsClosed() {
        controller.start("s1", false, 0, camera);
        final long id = controller.currentId();
        camera.duringStart = new Runnable() {
            @Override
            public void run() {
                finalized(id, RecordingResult.ERROR_INVALID_OUTPUT_OPTIONS);
            }
        };
        controller.onRecordingSetReady(camera, id);
        assertSettledOnce("s1", "rejected video recording failed: ERROR_INVALID_OUTPUT_OPTIONS");
        assertEquals("the recording that came back for a start that is over is closed", 1, camera.handle.closes);
        assertEquals(0, camera.handle.stops);
        assertFalse(camera.file.exists());
        assertIdleAndClean(id);
    }

    @Test
    public void aStopWantedBeforeTheHandleExists_isCarriedOutWhenItDoes() {
        controller.start("s1", false, 0, camera);
        final long id = controller.currentId();
        camera.duringStart = new Runnable() {
            @Override
            public void run() {
                controller.onPreviewStopping(camera);
            }
        };
        controller.onRecordingSetReady(camera, id);
        assertSettledOnce("s1", "rejected camera stopped before the recording started");
        assertEquals("stopped as soon as there was something to stop", 1, camera.handle.stops);
        assertEquals(State.FINALIZING, controller.state());
        finalized(id, RecordingResult.ERROR_NO_VALID_DATA);
        assertIdleAndClean(id);
    }

    @Test
    public void aCallMadeFromInsideASettlement_findsTheControllerIdleAndTheCameraHandedBack() {
        final long id = startToRecording("s1");
        controller.stop("p1");
        final List<String> seen = new ArrayList<>();
        host.onSettlement = new Runnable() {
            @Override
            public void run() {
                seen.add(controller.state() + " ended=" + camera.ended);
                camera.handle = new FakeHandle();
                controller.start("s2", false, 0, camera);
            }
        };
        finalized(id, RecordingResult.ERROR_NONE);
        assertEquals(Arrays.asList("IDLE ended=[" + id + "]"), seen);
        assertSettledOnce("p1", "resolved videoTmp.mp4");
        assertEquals("the start made from inside the settlement is an ordinary, accepted one", State.PREPARING, controller.state());
        assertEquals(id + 1, controller.currentId());
        assertEquals("the hand-back of the first recording does not end the second", 0, count(camera.ended, id + 1));
        controller.onRecordingSetReady(camera, id + 1);
        controller.onStarted(id + 1);
        assertSettledOnce("s2", "resolved");
    }

    // ------------------------------------------------------------------ destroy

    @Test
    public void destroy_inEveryState_settlesWhatWaits_once_andNothingAfterwards() {
        // Awaiting the permission.
        host.granted = false;
        controller.start("a", false, 0, camera);
        controller.onDestroy();
        assertSettledOnce("a", "rejected camera stopped before the recording started");
        assertEquals(State.IDLE, controller.state());

        // Preparing.
        setUpAgain();
        controller.start("b", false, 0, camera);
        controller.onDestroy();
        assertSettledOnce("b", "rejected camera stopped before the recording started");

        // Starting: the recorder is stopped; its file is deleted when it finalises.
        setUpAgain();
        long id = startToStarting("c");
        FakeHost hostOfC = host;
        controller.onDestroy();
        assertSettledOnce("c", "rejected camera stopped before the recording started");
        assertEquals(1, camera.handle.stops);
        assertEquals(State.IDLE, controller.state());
        assertEquals(0, host.liveTimers());
        controller.onStarted(id);
        write(camera.file, 50);
        finalized(id, RecordingResult.ERROR_NONE);
        assertFalse(camera.file.exists());
        assertEquals("nothing is told to a host that is gone", 1, hostOfC.settlements.size());

        // Recording, nobody waiting: stopped; the video it leaves is not deleted.
        setUpAgain();
        id = startToRecording("d");
        controller.onDestroy();
        assertEquals(1, camera.handle.stops);
        assertSettledOnce("d", "resolved");
        assertFalse(controller.hasRetainedOutcome());
        finalized(id, RecordingResult.ERROR_SOURCE_INACTIVE);
        assertTrue(camera.file.isFile());
        assertEquals(1, host.settlements.size());
        assertEquals(1, count(camera.ended, id));

        // Finalising with a stop call waiting.
        setUpAgain();
        id = startToRecording("e");
        controller.stop("p");
        controller.onDestroy();
        assertSettledOnce("p", "rejected camera preview was destroyed before the recording was finalised");
        assertEquals(0, host.liveTimers());
        finalized(id, RecordingResult.ERROR_NONE);
        assertEquals(2, host.settlements.size());
        assertTrue(camera.file.isFile());

        // Afterwards nothing is accepted and nothing is collected.
        controller.start("late", false, 0, camera);
        controller.stop("late-stop");
        assertTrue("a destroyed controller tells its host nothing", host.settlementsOf("late").isEmpty());
        assertEquals(State.IDLE, controller.state());
    }

    @Test
    public void destroy_dropsARetainedOutcome_butNotItsFile() {
        long id = startToRecording("s1");
        finalized(id, RecordingResult.ERROR_DURATION_LIMIT_REACHED);
        assertTrue(controller.hasRetainedOutcome());
        controller.onDestroy();
        assertFalse(controller.hasRetainedOutcome());
        assertTrue(camera.file.isFile());
    }

    /**
     * Without a preview and with nothing left by a recording, a stop is rejected as every call
     * without a camera always was. With a preview it is told that nothing is recording. What a
     * recording left is handed out either way, once.
     */
    @Test
    public void stopWithNothingRecording_saysWhetherACameraIsRunning_andARetainedOutcomeNeedsNone() {
        controller.stop("x1", false);
        assertSettledOnce("x1", "rejected " + RecordingController.ERROR_NOT_RUNNING);
        controller.stop("x2", true);
        assertSettledOnce("x2", "rejected " + RecordingController.ERROR_NOT_RECORDING);

        long id = startToRecording("s1");
        controller.onPreviewStopping(camera);
        finalized(id, RecordingResult.ERROR_NONE);
        assertTrue(controller.hasRetainedOutcome());
        controller.stop("x3", false);
        assertSettledOnce("x3", "resolved " + camera.file.getName());
        controller.stop("x4", false);
        assertSettledOnce("x4", "rejected " + RecordingController.ERROR_NOT_RUNNING);
    }

    /**
     * A recording that ends by itself was never told to stop. It is closed when its Finalize has
     * been handled - once, after the outcome is decided - so that the recorder's object does not
     * report itself as leaked when it is collected. One that was stopped is closed the same way,
     * and a close that throws changes nothing.
     */
    @Test
    public void aFinalizedRecordingIsClosedOnce_whetherItWasStoppedOrEndedByItself() {
        long id = startToRecording("s1");
        finalized(id, RecordingResult.ERROR_DURATION_LIMIT_REACHED);
        assertEquals("never asked to stop", 0, camera.handle.stops);
        assertEquals(1, camera.handle.closes);
        assertTrue(controller.hasRetainedOutcome());
        finalized(id, RecordingResult.ERROR_DURATION_LIMIT_REACHED);
        assertEquals("a repeated Finalize closes nothing again", 1, camera.handle.closes);

        setUpAgain();
        id = startToRecording("s2");
        camera.handle.closeFailure = new IllegalStateException("already closed");
        controller.stop("x2");
        finalized(id, RecordingResult.ERROR_NONE);
        assertEquals(1, camera.handle.stops);
        assertEquals(1, camera.handle.closes);
        assertSettledOnce("x2", "resolved " + camera.file.getName());
        assertIdleAndClean(id);
    }

    private void setUpAgain() {
        host = new FakeHost();
        camera = new FakeCamera();
        for (File file : directory.listFiles()) {
            assertTrue(file.delete());
        }
        controller = new RecordingController(host, new VideoFileStore(directory, VideoFileStoreTest.FILE_KEY));
    }

    // ------------------------------------------------------------------ whose file it is

    private static final String NO_OUTPUT = "rejected " + RecordingResult.ERROR_NO_OUTPUT;

    /** A recording from its start to a file that is handed out; the plugin is usable. */
    private void assertTheNextRecordingWorks(String name) {
        camera.previewComingBack = false;
        camera.handle = new FakeHandle();
        long id = startToRecording(name);
        controller.stop(name + "-stop");
        finalized(id, RecordingResult.ERROR_NONE);
        assertSettledOnce(name, "resolved");
        assertSettledOnce(name + "-stop", "resolved " + camera.file.getName());
        assertTrue(camera.file.length() > 0);
        assertFalse(controller.hasRetainedOutcome());
        assertEquals(State.IDLE, controller.state());
    }

    private static byte[] contentOf(File file) throws IOException {
        return java.nio.file.Files.readAllBytes(file.toPath());
    }

    /**
     * The cache was emptied between the Finalize deadline of one recording and its late Finalize,
     * and another recording was made and handed out meanwhile.
     */
    @Test
    public void recU05_aLateFinalize_neverReachesTheFileOfALaterRecording_alsoWhenItsOwnFileWasRemoved() throws IOException {
        long first = startToRecording("s1");
        File firstFile = camera.file;
        controller.stop("p1");
        host.advance(RecordingController.RECORD_FINALIZE_TIMEOUT_MS);
        assertTrue(firstFile.delete());

        long second = startToRecording("s2");
        File secondFile = camera.file;
        assertEquals("the name of a recorder that has not finished is not given out", "videoTmp_1.mp4", secondFile.getName());
        controller.stop("p2");
        finalized(second, RecordingResult.ERROR_NONE);
        assertSettledOnce("p2", "resolved videoTmp_1.mp4");
        byte[] handedOut = contentOf(secondFile);

        finalized(first, RecordingResult.ERROR_NONE);
        assertArrayEquals(handedOut, contentOf(secondFile));
        assertSettledOnce("p1", "rejected " + RecordingController.ERROR_FINALIZE_TIMEOUT);
        assertEquals(0, controller.abandonedCount());
        assertNotNull(
            firstContaining(host.log, "recording #" + first + " finalised late (ERROR_NONE); its file videoTmp.mp4 is gone already")
        );

        assertTheNextRecordingWorks("s3");
        assertEquals("and now its name is free", "videoTmp.mp4", camera.file.getName());
    }

    /** A recorder that opens its path late writes a file of its own again: that one is not deleted, and nobody's. */
    @Test
    public void recU05_aFileThatAppearsUnderTheNameAfterwards_isLeftAlone() throws IOException {
        long first = startToRecording("s1");
        File file = camera.file;
        controller.stop("p1");
        host.advance(RecordingController.RECORD_FINALIZE_TIMEOUT_MS);
        // Kept open under another name, so that the new file cannot be given the same inode.
        File other = new File(folder.getRoot(), "moved.mp4");
        assertTrue(file.renameTo(other));
        write(file, 77);
        finalized(first, RecordingResult.ERROR_NONE);
        assertEquals("it is not certain whose it is", 77L, file.length());
        assertTheNextRecordingWorks("s2");
        assertEquals("a name in use is not given out", "videoTmp_1.mp4", camera.file.getName());
    }

    /** The activity, and the plugin with it, is created anew while a recorder of the old one has not finished. */
    @Test
    public void recU05_aControllerCreatedAnew_doesNotGiveOutTheNameOfARecorderThatIsStillWriting() throws IOException {
        State[] states = { State.STARTING, State.RECORDING, State.FINALIZING };
        for (State state : states) {
            setUpAgain();
            RecordingController old = controller;
            FakeCamera oldCamera = camera;
            long first = state == State.STARTING ? startToStarting("a") : startToRecording("a");
            if (state == State.FINALIZING) {
                controller.stop("pa");
            }
            assertEquals(state, controller.state());
            File firstFile = oldCamera.file;
            controller.onDestroy();
            assertTrue(firstFile.delete());

            FakeHost newHost = new FakeHost();
            host = newHost;
            camera = new FakeCamera();
            controller = new RecordingController(newHost, new VideoFileStore(directory, VideoFileStoreTest.FILE_KEY));
            long second = startToRecording("b");
            File secondFile = camera.file;
            assertNotEquals(state + ": the name is held", firstFile, secondFile);
            controller.stop("pb");
            finalized(second, RecordingResult.ERROR_NONE);
            assertSettledOnce("pb", "resolved " + secondFile.getName());
            byte[] handedOut = contentOf(secondFile);

            // The old recorder reports to the old controller, which knows the same ids.
            old.onFinalized(first, RecordingResult.ERROR_NONE, RecordingResult.AUDIO_STATE_ACTIVE);
            assertArrayEquals(state.toString(), handedOut, contentOf(secondFile));
            assertEquals(0, old.abandonedCount());
            assertFalse("the name is free again", VideoFileStore.isHeld(firstFile));
        }
    }

    /** What a destroyed host left keeps its file, as before; only the name is let go of. */
    @Test
    public void recU05_afterTheHostWasDestroyed_theLateFinalizeKeepsARecording_andDeletesACancelledStart() {
        long id = startToRecording("s1");
        File kept = camera.file;
        controller.onDestroy();
        assertTrue(VideoFileStore.isHeld(kept));
        finalized(id, RecordingResult.ERROR_NONE);
        assertTrue(kept.isFile());
        assertFalse(VideoFileStore.isHeld(kept));

        setUpAgain();
        id = startToStarting("s2");
        File cancelled = camera.file;
        controller.onDestroy();
        assertTrue("its recorder may still write it", cancelled.isFile());
        finalized(id, RecordingResult.ERROR_NO_VALID_DATA);
        assertFalse(cancelled.exists());
    }

    private interface Harm {
        void to(File video) throws IOException;
    }

    private static final Harm REMOVED = new Harm() {
        @Override
        public void to(File video) {
            assertTrue(video.delete());
        }
    };

    private static Harm cutTo(final long length) {
        return new Harm() {
            @Override
            public void to(File video) throws IOException {
                try (RandomAccessFile cut = new RandomAccessFile(video, "rw")) {
                    cut.setLength(length);
                }
            }
        };
    }

    /** Collected long after it was finished: from a cache directory that may have been emptied since. */
    @Test
    public void recU10_aRetainedVideoThatIsNotThereAnyMore_isOneRejection_andTheNextRecordingWorks() throws IOException {
        for (Harm harm : new Harm[] { REMOVED, cutTo(0), cutTo(1), cutTo(2047) }) {
            setUpAgain();
            long id = startToRecording("s1");
            finalized(id, RecordingResult.ERROR_DURATION_LIMIT_REACHED);
            assertTrue(controller.hasRetainedOutcome());
            harm.to(camera.file);
            boolean left = camera.file.exists();
            controller.stop("p1");
            controller.stop("p2");
            assertSettledOnce("p1", NO_OUTPUT);
            assertSettledOnce("p2", "rejected " + RecordingController.ERROR_NOT_RECORDING);
            assertEquals("somebody changed it, and may have put a file of their own there: it is left", left, camera.file.exists());
            assertFalse("but its name is not held any more", VideoFileStore.isHeld(camera.file));
            assertTheNextRecordingWorks("s2");
            assertEquals(left ? "videoTmp_1.mp4" : "videoTmp.mp4", camera.file.getName());
        }
    }

    /** The stop call waits for the idle preview; its answer is about the file as it is when it is given. */
    @Test
    public void aVideoThatIsLostWhileTheStopCallWaitsForThePreview_isOneRejection_andTheNextRecordingWorks() throws IOException {
        for (Harm harm : new Harm[] { REMOVED, cutTo(0), cutTo(1000) }) {
            setUpAgain();
            camera.previewComingBack = true;
            long id = startToRecording("s1");
            controller.stop("p1");
            finalized(id, RecordingResult.ERROR_NONE);
            assertTrue(controller.isHandingOver());
            harm.to(camera.file);
            controller.onPreviewReady(camera);
            assertSettledOnce("p1", NO_OUTPUT);
            assertFalse(controller.isHandingOver());
            assertTheNextRecordingWorks("s2");
        }
    }

    /** A retained video nobody collected keeps its file and gives up its name, not the other way round. */
    @Test
    public void anOutcomeThatIsGivenUp_letsGoOfItsName_andNoneIsHeldAfterwards() {
        long id = startToRecording("s1");
        File uncollected = camera.file;
        finalized(id, RecordingResult.ERROR_DURATION_LIMIT_REACHED);
        assertTrue("held while it can be collected", VideoFileStore.isHeld(uncollected));
        assertTheNextRecordingWorks("s2");
        assertFalse(VideoFileStore.isHeld(uncollected));
        assertTrue(uncollected.isFile());
        assertFalse("handed out: the app's", VideoFileStore.isHeld(camera.file));

        id = startToRecording("s3");
        File retained = camera.file;
        finalized(id, RecordingResult.ERROR_DURATION_LIMIT_REACHED);
        controller.onDestroy();
        assertFalse(VideoFileStore.isHeld(retained));
        assertTrue(retained.isFile());
    }

    // ------------------------------------------------------------------ whose answer it is

    /** The order of a device: the dialog pauses the host, and its answer comes before the host is resumed. */
    private void dialogPausesTheHost() {
        controller.onHostPause(camera);
        camera.notReady = "camera preview is not ready";
    }

    private void theHostIsBack() {
        controller.onHostResume();
        camera.notReady = null;
        controller.onPreviewReady(camera);
    }

    private void assertStartsAndRecords(String call) {
        long id = controller.currentId();
        assertEquals(State.PREPARING, controller.state());
        controller.onRecordingSetReady(camera, id);
        controller.onStarted(id);
        assertSettledOnce(call, "resolved");
        write(camera.file, 100);
        controller.stop(call + "-stop");
        finalized(id, RecordingResult.ERROR_NONE);
        assertSettledOnce(call + "-stop", "resolved " + camera.file.getName());
        assertIdleAndClean(id);
    }

    @Test
    public void recU07_aDenialOfACancelledStart_doesNotRejectTheNextOne_whichIsAskedForItself() {
        host.granted = false;
        controller.start("s1", false, 0, camera);
        long first = controller.currentId();
        controller.stop("p1");
        assertSettledOnce("s1", "rejected " + RecordingController.ERROR_CANCELLED_BEFORE_STARTED);
        controller.start("s2", false, 0, camera);
        assertEquals("one request is open; the system would turn a second one away at once", 1, host.requests);
        assertEquals("and it is still the first recording's", first, controller.microphoneRequestOf());

        dialogPausesTheHost();
        controller.onMicrophoneAnswer();
        assertTrue("the denial was not about s2", host.settlementsOf("s2").isEmpty());
        assertEquals(State.AWAITING_PERMISSION, controller.state());
        assertEquals("s2 is asked for", 2, host.requests);
        assertEquals(controller.currentId(), controller.microphoneRequestOf());
        theHostIsBack();
        assertTrue("a ready preview is no answer", camera.binds.isEmpty());

        dialogPausesTheHost();
        host.granted = true;
        controller.onMicrophoneAnswer();
        assertEquals(State.PREPARING, controller.state());
        theHostIsBack();
        assertStartsAndRecords("s2");
        assertSettledOnce("s1", "rejected " + RecordingController.ERROR_CANCELLED_BEFORE_STARTED);
        assertEquals(0L, controller.microphoneRequestOf());
    }

    @Test
    public void recU07_aDenialOfTheNextStartItself_rejectsIt_once() {
        host.granted = false;
        controller.start("s1", false, 0, camera);
        controller.stop("p1");
        controller.start("s2", false, 0, camera);
        controller.onMicrophoneAnswer();
        controller.onMicrophoneAnswer();
        assertSettledOnce("s2", "rejected " + RecordingController.ERROR_MICROPHONE_DENIED);
        assertEquals(2, host.requests);
        assertEquals(State.IDLE, controller.state());
        controller.onMicrophoneAnswer();
        assertSettledOnce("s2", "rejected " + RecordingController.ERROR_MICROPHONE_DENIED);
    }

    @Test
    public void recU07_aGrantForACancelledStart_isAGrantForTheNextOne_withoutASecondDialog() {
        host.granted = false;
        controller.start("s1", false, 0, camera);
        controller.stop("p1");
        controller.start("s2", false, 0, camera);
        dialogPausesTheHost();
        host.granted = true;
        controller.onMicrophoneAnswer();
        assertEquals(1, host.requests);
        assertEquals("it waits for the preview, not for another answer", State.PREPARING, controller.state());
        assertTrue(camera.binds.isEmpty());
        theHostIsBack();
        assertStartsAndRecords("s2");
        assertSettledOnce("s1", "rejected " + RecordingController.ERROR_CANCELLED_BEFORE_STARTED);
    }

    @Test
    public void recU07_severalCancelledStarts_leaveOneRequestOpen_andOnlyTheOneThatWaitsIsAskedForNext() {
        host.granted = false;
        for (int i = 1; i <= 4; i++) {
            controller.start("s" + i, false, 0, camera);
            controller.stop("p" + i);
        }
        assertEquals(1, host.requests);
        controller.onMicrophoneAnswer();
        assertEquals("nobody waits: nobody is asked for", 1, host.requests);
        assertEquals(0L, controller.microphoneRequestOf());
        controller.start("s5", false, 0, camera);
        assertEquals("the old one is answered: the next recording asks at once", 2, host.requests);
        for (int i = 1; i <= 4; i++) {
            assertEquals(1, host.settlementsOf("s" + i).size());
            assertEquals(1, host.settlementsOf("p" + i).size());
        }
    }

    /** Neither a recording without audio nor one with the permission granted has anything to do with an open request. */
    @Test
    public void recU07_anOpenRequest_holdsUpNoRecordingThatNeedsNone() {
        host.granted = false;
        controller.start("s1", false, 0, camera);
        controller.stop("p1");
        camera.audioDisabled = true;
        startToRecording("silent");
        assertSettledOnce("silent", "resolved");
        controller.onMicrophoneAnswer();
        assertEquals("an answer changes nothing for it", State.RECORDING, controller.state());
        controller.stop("silent-stop");
        finalized(controller.currentId(), RecordingResult.ERROR_NONE);
        assertSettledOnce("silent-stop", "resolved videoTmp.mp4");

        setUpAgain();
        host.granted = false;
        controller.start("s1", false, 0, camera);
        controller.stop("p1");
        host.granted = true; // in the system settings, say
        startToRecording("granted");
        assertSettledOnce("granted", "resolved");
        assertEquals(1, host.requests);
    }

    @Test
    public void recU07_aRequestThatCannotBeMade_leavesNoneOpen_alsoWhenItIsMadeAfterAnothersAnswer() {
        host.granted = false;
        host.requestFailure = new IllegalStateException("launcher is not registered");
        controller.start("s1", false, 0, camera);
        assertEquals(1, host.settlementsOf("s1").size());
        assertEquals(0L, controller.microphoneRequestOf());

        host.requestFailure = null;
        controller.start("s2", false, 0, camera);
        assertEquals("the next one may ask", 2, host.requests);
        controller.stop("p2");
        controller.start("s3", false, 0, camera);
        host.requestFailure = new IllegalStateException("launcher is not registered");
        controller.onMicrophoneAnswer(); // s2 was denied; s3 cannot be asked for
        assertSettledOnce("s3", "rejected failed to start video recording: IllegalStateException: launcher is not registered");
        assertEquals(0L, controller.microphoneRequestOf());
        assertEquals(State.IDLE, controller.state());

        host.requestFailure = null;
        host.granted = true;
        assertTheNextRecordingWorks("s4");
    }

    @Test
    public void recU07_aRequestThatIsNeverAnswered_endsTheWait_andIsStillNotTakenForAnothersLater() {
        host.granted = false;
        controller.start("s1", false, 0, camera);
        long first = controller.currentId();
        host.advance(RecordingController.MICROPHONE_ANSWER_TIMEOUT_MS - 1);
        assertTrue(host.settlementsOf("s1").isEmpty());
        // The dialog is up, for as long as the user likes.
        controller.onHostPause(camera);
        host.advance(10 * RecordingController.MICROPHONE_ANSWER_TIMEOUT_MS);
        assertTrue("a pause is not timed", host.settlementsOf("s1").isEmpty());
        // Back without an answer.
        controller.onHostResume();
        host.advance(RecordingController.MICROPHONE_ANSWER_TIMEOUT_MS);
        assertSettledOnce(
            "s1",
            "rejected failed to start video recording: the microphone permission request was not answered within 10000ms"
        );
        assertIdleAndClean(first);

        controller.start("s2", false, 0, camera);
        assertEquals("the first request is still open", 1, host.requests);
        host.advance(RecordingController.MICROPHONE_ANSWER_TIMEOUT_MS);
        assertEquals("nothing hangs on it", 1, host.settlementsOf("s2").size());

        controller.start("s3", false, 0, camera);
        controller.onMicrophoneAnswer(); // of s1, at last, and denied
        assertTrue(host.settlementsOf("s3").isEmpty());
        assertEquals(2, host.requests);
        host.granted = true;
        controller.onMicrophoneAnswer();
        assertStartsAndRecords("s3");
    }

    @Test
    public void recU07_aHostThatIsDestroyedWithARequestOpen_settlesWhatWaits_andTheAnswerIsNobodys() {
        host.granted = false;
        controller.start("s1", false, 0, camera);
        controller.stop("p1");
        controller.start("s2", false, 0, camera);
        controller.onDestroy();
        assertSettledOnce("s1", "rejected " + RecordingController.ERROR_CANCELLED_BEFORE_STARTED);
        assertSettledOnce("s2", "rejected " + RecordingController.ERROR_STOPPED_BEFORE_STARTED);
        int settled = host.settlements.size();
        controller.onMicrophoneAnswer();
        host.advance(10 * RecordingController.MICROPHONE_ANSWER_TIMEOUT_MS);
        assertEquals(settled, host.settlements.size());
        assertEquals("nobody is asked for any more", 1, host.requests);
    }

    // ------------------------------------------------------------------ whose call it is

    private interface Cancellation {
        void run();
    }

    /**
     * A recorder that finalises before {@code stop()} returns, a caller that starts another
     * recording as soon as it is told that the first one was cancelled: every way a start is given
     * up while its recorder starts is over by then, and must not reach the second one's call.
     */
    @Test
    public void recU11_aFinalizeFromInsideStop_settlesTheCancelledStartWithItsOwnReason_andNeverTheNextOnesCall() {
        Object[][] ways = {
            { "stopRecordVideo", RecordingController.ERROR_CANCELLED_BEFORE_STARTED, (Cancellation) () -> controller.stop("p1") },
            { "pause", RecordingController.ERROR_PAUSED_BEFORE_STARTED, (Cancellation) () -> controller.onHostPause(camera) },
            { "stop", RecordingController.ERROR_STOPPED_BEFORE_STARTED, (Cancellation) () -> controller.onPreviewStopping(camera) },
            { "failed preview", "failed to start video recording: lost", (Cancellation) () -> controller.onPreviewFailed(camera, "lost") },
            {
                "start deadline",
                RecordingController.ERROR_START_TIMEOUT,
                (Cancellation) () -> host.advance(RecordingController.RECORD_START_TIMEOUT_MS)
            }
        };
        for (Object[] way : ways) {
            setUpAgain();
            final long first = startToStarting("s1");
            final File firstFile = camera.file;
            camera.handle.duringStop = () -> finalized(first, RecordingResult.ERROR_NO_VALID_DATA);
            host.onSettlement = () -> controller.start("s2", false, 0, camera);
            ((Cancellation) way[2]).run();

            assertSettledOnce("s1", "rejected " + way[1]);
            assertTrue(way[0] + ": nobody has answered s2 yet", host.settlementsOf("s2").isEmpty());
            assertFalse(firstFile.exists());
            long second = controller.currentId();
            assertNotEquals(first, second);
            controller.onRecordingSetReady(camera, second);
            controller.onStarted(second);
            assertSettledOnce("s2", "resolved");
            write(camera.file, 10);
            controller.stop("p2");
            finalized(second, RecordingResult.ERROR_NONE);
            assertSettledOnce("p2", "resolved " + camera.file.getName());
            assertEquals("handed back once for each", 1, count(camera.ended, first));
            assertEquals(1, count(camera.ended, second));
            assertEquals(0, host.liveTimers());
        }
    }

    @Test
    public void recU11_destroyWithAFinalizeFromInsideStop_settlesOnce_andTheCallMadeMeanwhileIsTurnedAway() {
        final long first = startToStarting("s1");
        camera.handle.duringStop = () -> finalized(first, RecordingResult.ERROR_NO_VALID_DATA);
        host.onSettlement = () -> controller.start("s2", false, 0, camera);
        controller.onDestroy();
        assertSettledOnce("s1", "rejected " + RecordingController.ERROR_STOPPED_BEFORE_STARTED);
        assertSettledOnce("s2", "rejected " + RecordingController.ERROR_NOT_RUNNING);
        assertFalse(camera.file.exists());
        assertEquals(0, controller.abandonedCount());
    }

    /** The same for a recording that had started: its stop call is answered inside stop(), and the next start begins there. */
    @Test
    public void aFinalizeFromInsideStop_ofARunningRecording_answersItsStopCall_andLeavesTheNextRecordingAlone() {
        final long first = startToRecording("s1");
        File firstFile = camera.file;
        camera.handle.duringStop = () -> finalized(first, RecordingResult.ERROR_NONE);
        host.onSettlement = () -> controller.start("s2", false, 0, camera);
        controller.stop("p1");
        assertSettledOnce("p1", "resolved " + firstFile.getName());
        assertEquals(State.PREPARING, controller.state());
        assertStartsAndRecords("s2");
        assertTrue(firstFile.isFile());
    }

    // ------------------------------------------------------------------ audio that was asked for

    @Test
    public void audioThatWasAskedForAndLost_rejectsTheStop_waitingOrLater_andTheNextRecordingWorks() {
        int[] lost = {
            RecordingResult.AUDIO_STATE_DISABLED,
            RecordingResult.AUDIO_STATE_ENCODER_ERROR,
            RecordingResult.AUDIO_STATE_SOURCE_ERROR
        };
        for (int state : lost) {
            String message = "rejected " + RecordingResult.ERROR_AUDIO_PREFIX + RecordingResult.nameOfAudioState(state);

            // An ordinary stop.
            setUpAgain();
            long id = startToRecording("s1");
            controller.stop("p1");
            controller.onFinalized(id, RecordingResult.ERROR_NONE, state);
            assertSettledOnce("p1", message);
            assertFalse("a failed recording leaves no file", camera.file.exists());
            assertIdleAndClean(id);
            assertTheNextRecordingWorks("s2");

            // The duration limit, collected later, and once.
            id = startToRecording("s3");
            controller.onFinalized(id, RecordingResult.ERROR_DURATION_LIMIT_REACHED, state);
            assertTrue("kept for the call that collects it", controller.hasRetainedOutcome());
            controller.stop("p3");
            controller.stop("p4");
            assertSettledOnce("p3", message);
            assertSettledOnce("p4", "rejected " + RecordingController.ERROR_NOT_RECORDING);
            assertTheNextRecordingWorks("s5");

            // A stop call that waits for the preview gets the same answer.
            camera.previewComingBack = true;
            id = startToRecording("s6");
            controller.stop("p6");
            controller.onFinalized(id, RecordingResult.ERROR_NONE, state);
            assertTrue(host.settlementsOf("p6").isEmpty());
            controller.onPreviewReady(camera);
            assertSettledOnce("p6", message);
            assertTheNextRecordingWorks("s7");
        }
    }

    @Test
    public void audioThatIsSilencedOrMuted_andARecordingWithoutAudio_areVideos() {
        for (int state : new int[] { RecordingResult.AUDIO_STATE_SOURCE_SILENCED, RecordingResult.AUDIO_STATE_MUTED }) {
            setUpAgain();
            long id = startToRecording("s1");
            controller.stop("p1");
            controller.onFinalized(id, RecordingResult.ERROR_NONE, state);
            assertSettledOnce("p1", "resolved videoTmp.mp4");
        }
        setUpAgain();
        camera.audioDisabled = true;
        long id = startToRecording("silent");
        controller.stop("silent-stop");
        controller.onFinalized(id, RecordingResult.ERROR_NONE, RecordingResult.AUDIO_STATE_DISABLED);
        assertSettledOnce("silent-stop", "resolved videoTmp.mp4");
    }

    /** A cancelled start, a failed recording and a recording that was given up say that, and not something about audio. */
    @Test
    public void lostAudio_changesNothingAboutWhatEndedTheRecordingOtherwise() {
        int lost = RecordingResult.AUDIO_STATE_SOURCE_ERROR;
        long id = startToStarting("s1");
        controller.stop("p1");
        controller.onFinalized(id, RecordingResult.ERROR_NONE, lost);
        assertSettledOnce("s1", "rejected " + RecordingController.ERROR_CANCELLED_BEFORE_STARTED);
        assertSettledOnce("p1", "rejected " + RecordingController.ERROR_NOT_RECORDING);
        assertFalse(controller.hasRetainedOutcome());

        id = startToRecording("s2");
        controller.stop("p2");
        controller.onFinalized(id, RecordingResult.ERROR_ENCODING_FAILED, lost);
        assertSettledOnce("p2", "rejected video recording failed: ERROR_ENCODING_FAILED");

        id = startToRecording("s3");
        controller.stop("p3");
        host.advance(RecordingController.RECORD_FINALIZE_TIMEOUT_MS);
        controller.onFinalized(id, RecordingResult.ERROR_NONE, lost);
        assertSettledOnce("p3", "rejected " + RecordingController.ERROR_FINALIZE_TIMEOUT);
        assertFalse(camera.file.exists());
        assertFalse(controller.hasRetainedOutcome());
    }

    // ------------------------------------------------------------------ the log the device tests count

    @Test
    public void everySettlementIsLoggedOnce_withTheRecordingItBelongsTo() {
        long id = startToRecording("s1");
        controller.stop("p1");
        finalized(id, RecordingResult.ERROR_NONE);
        int startResolved = 0;
        int stopResolved = 0;
        for (String line : host.log) {
            if (line.equals("recording #" + id + " start resolved")) {
                startResolved++;
            }
            if (line.equals("recording: stop resolved videoTmp.mp4")) {
                stopResolved++;
            }
        }
        assertEquals(1, startResolved);
        assertEquals(1, stopResolved);
        assertNotNull(host.log);
        assertNull("no path in the log, only the name", firstContaining(host.log, directory.getAbsolutePath()));
    }

    private static String firstContaining(List<String> lines, String text) {
        for (String line : lines) {
            if (line.contains(text)) {
                return line;
            }
        }
        return null;
    }
}
