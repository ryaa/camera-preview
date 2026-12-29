package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import android.Manifest;
import android.app.Instrumentation;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.MediaMetadataRetriever;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;
import android.webkit.WebView;
import androidx.lifecycle.Lifecycle;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.ahm.capacitor.camera.preview.PluginHostActivity.PluginUnderTest;
import com.getcapacitor.Bridge;
import com.getcapacitor.JSObject;
import com.getcapacitor.MessageHandler;
import com.getcapacitor.PluginCall;
import com.getcapacitor.util.PermissionHelper;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Recording calls that meet the system's own microphone dialog, on Capacitor's bridge. The dialog
 * pauses the activity and the camera is released for the pause, so what a call is answered depends
 * on when the main thread gets to it - not on when the page made it: a call that Capacitor has
 * received before the pause can still be run after the camera was retired.
 *
 * <p>{@code startRecordVideo}, {@code stopRecordVideo}, {@code startRecordVideo}, sent one behind
 * the other while the first asks for the microphone, in both orders the main thread can run them
 * in, with the dialog denied and granted. And the rule for a second start while the first one,
 * which nobody cancelled, waits for its answer.
 *
 * <p>The cases need a test APK that declares {@code RECORD_AUDIO} - built with
 * {@code -PcameraPreviewMicrophoneDialogTests} - and a microphone permission nobody has answered
 * yet: each case is run alone, in an instrumentation run of its own, after the package was
 * installed anew without its runtime permissions. On the ordinary test APK they are skipped.
 */
@RunWith(AndroidJUnit4.class)
public class CameraPreviewMicrophoneDialogTest {

    private static final String TAG = "CameraXPreviewSession";
    private static final long SETTLE_MS = 20_000L;

    /** The longest the plugin thread is held by a test: longer than the dialog takes to come up. */
    private static final long HOLD_S = 60L;

    private static final String[] ALLOW_IDS = { ":id/permission_allow_foreground_only_button", ":id/permission_allow_button" };
    private static final String[] ALLOW_TEXTS = { "While using the app", "Allow" };
    private static final String[] DENY_IDS = { ":id/permission_deny_button", ":id/permission_deny_and_dont_ask_again_button" };
    private static final String[] DENY_TEXTS = { "Don't allow", "Don\u2019t allow" };

    private static final String ACCEPTED = "recording #\\d+ accepted";
    private static final String ASKS = "recording #\\d+ asks for the microphone";
    private static final String ANSWER_IGNORED = "a microphone permission answer with no recording waiting for it; ignored";

    /** A call of the page, sent through the bridge's own message handler, that remembers what it was told. */
    private final class Call extends PluginCall {

        final List<String> settled = Collections.synchronizedList(new ArrayList<String>());

        Call(MessageHandler handler, String method) {
            super(handler, "CameraPreview", "call-" + (++calls), method, new JSObject());
        }

        @Override
        public void resolve() {
            settled.add("resolved");
            super.resolve();
        }

        @Override
        public void resolve(JSObject data) {
            settled.add("resolved " + data);
            super.resolve(data);
        }

        @Override
        public void reject(String message, String code, Exception exception, JSObject data) {
            settled.add("rejected " + message);
            super.reject(message, code, exception, data);
        }

        String await() {
            waitUntil(getMethodName() + " is settled", SETTLE_MS, () -> !settled.isEmpty());
            return settled.get(0);
        }

        List<String> answers() {
            return new ArrayList<>(settled);
        }
    }

    private interface Condition {
        boolean holds();
    }

    private interface Reading<T> {
        T read() throws Exception;
    }

    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private int calls;
    private ActivityScenario<PluginHostActivity> scenario;
    private PluginHostActivity activity;
    private Bridge bridge;
    private PluginUnderTest plugin;
    private RecordingController controller;
    private String mark;

    /** The window of the dialog that was answered last: a dialog that is going away is not taken for the next one. */
    private int answeredWindow = -1;

    @Before
    public void setUp() throws Exception {
        Context context = instrumentation.getTargetContext();
        assumeTrue(
            "the test APK does not declare RECORD_AUDIO: it was built without -PcameraPreviewMicrophoneDialogTests",
            PermissionHelper.hasDefinedPermission(context, Manifest.permission.RECORD_AUDIO)
        );
        assertFalse(
            "the microphone permission is granted already: a case of this class is run alone, on a package installed anew",
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        );
        shell("pm grant " + context.getPackageName() + " android.permission.CAMERA");
        shell("input keyevent KEYCODE_WAKEUP");
        shell("wm dismiss-keyguard");
        scenario = ActivityScenario.launch(PluginHostActivity.class);
        scenario.onActivity((current) -> activity = current);
        bridge = activity.getBridge();
        plugin = activity.plugin;
        final WebView webView = bridge.getWebView();
        waitUntil("the WebView is laid out", 10_000L, () -> webView.getWidth() > 0 && webView.getHeight() > 0);
        assertFalse(
            "the microphone dialog was answered before: a case of this class is run alone, on a package installed anew",
            onMain(() -> activity.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO))
        );
        Field field = CameraPreview.class.getDeclaredField("recording");
        field.setAccessible(true);
        controller = (RecordingController) field.get(plugin);
        mark = "microphone-dialog-test-" + SystemClock.elapsedRealtimeNanos();
        Log.i(TAG, mark);
    }

    @After
    public void tearDown() {
        if (scenario != null) {
            scenario.close();
        }
        File[] left = instrumentation.getTargetContext().getCacheDir().listFiles();
        if (left != null) {
            for (File file : left) {
                if (file.getName().startsWith(VideoFileStore.BASE_NAME)) {
                    file.delete();
                }
            }
        }
    }

    // ------------------------------------------------------------------ start, stop, start

    /** All three are run before the dialog pauses the activity; the dialog of the cancelled start is answered "Don't allow". */
    @Test
    public void md1_theSecondStartIsAdmittedBeforeThePauseAndAsksForItselfAfterADenial() throws Exception {
        startStopStart(false, false);
    }

    /** All three are run before the pause; the dialog of the cancelled start is answered "While using the app". */
    @Test
    public void md2_theSecondStartIsAdmittedBeforeThePauseAndRecordsAfterTheGrant() throws Exception {
        startStopStart(false, true);
    }

    /** The stop and the second start were sent before the pause and are run after the camera was retired; "Don't allow". */
    @Test
    public void md3_theSecondStartIsRunAfterTheCameraWasRetiredAndTheDenialIsNobodys() throws Exception {
        startStopStart(true, false);
    }

    /** The stop and the second start are run after the camera was retired; "While using the app". */
    @Test
    public void md4_theSecondStartIsRunAfterTheCameraWasRetiredAndTheGrantIsNobodys() throws Exception {
        startStopStart(true, true);
    }

    /**
     * @param afterTheRetirement false: the main thread is kept until all three calls are queued on
     *        it, so it runs them in one piece before anything of the dialog. true: the plugin
     *        thread is kept behind the first call until the dialog has paused the activity and the
     *        camera is retired; the other two were sent before that and are run after it
     * @param grant how the dialog of the first start is answered
     */
    private void startStopStart(boolean afterTheRetirement, boolean grant) throws Exception {
        final CameraXPreviewSession preview = aReadyPreview();
        final Call first = call("startRecordVideo");
        final Call cancel = call("stopRecordVideo");
        final Call second = call("startRecordVideo");
        final CountDownLatch passed = new CountDownLatch(1);

        if (!afterTheRetirement) {
            final AtomicReference<Boolean> inTime = new AtomicReference<>(false);
            instrumentation.runOnMainSync(() -> {
                send(first);
                send(cancel);
                send(second);
                bridge.execute(passed::countDown);
                inTime.set(await(passed, 10L));
            });
            assertTrue("the plugin thread had passed the three calls on while the main thread was kept", inTime.get());
        } else {
            final CountDownLatch release = new CountDownLatch(1);
            send(first);
            bridge.execute(() -> await(release, HOLD_S));
            send(cancel);
            send(second);
            bridge.execute(passed::countDown);
            waitUntil("the dialog has paused the activity and the camera is retired", 15_000L, () ->
                onMain(() -> !resumed() && !preview.hasCamera())
            );
            assertTrue(
                "nothing was answered before the pause: " + first.settled + cancel.settled + second.settled,
                first.settled.isEmpty() && cancel.settled.isEmpty() && second.settled.isEmpty()
            );
            assertEquals("the plugin thread was kept until now", 1L, passed.getCount());
            release.countDown();
            assertTrue("the plugin thread ran what was queued on it", await(passed, 10L));
        }
        // Behind the three steps on the main thread.
        onMain(() -> null);

        // The first two are answered in their own steps, the same in both orders.
        assertEquals("the first start", rejected(RecordingController.ERROR_CANCELLED_BEFORE_STARTED), first.answers());
        assertEquals("the stop that cancelled it", rejected(RecordingController.ERROR_NOT_RECORDING), cancel.answers());
        assertEquals("the request of the first start is the one that is open", 1L, (long) onMain(() -> controller.microphoneRequestOf()));
        if (!afterTheRetirement) {
            assertTrue("the second start waits for the answer: " + second.settled, second.settled.isEmpty());
            assertEquals("it is the recording that waits", 2L, (long) onMain(() -> controller.currentId()));
        } else {
            assertEquals("the second start", rejected(RecordingController.ERROR_NOT_RUNNING), second.answers());
            assertEquals("no recording waits", 0L, (long) onMain(() -> controller.currentId()));
            assertTrue(
                "the camera was retired before the stop was run: " + lines(),
                position("retired g\\d+", 1) < position("recording: stop rejected: ", 1)
            );
        }
        assertEquals("one request so far", 1, count(ASKS));

        assertTrue(
            "the system's dialog is up",
            awaitButton(15_000L, grant ? ALLOW_IDS : DENY_IDS, grant ? ALLOW_TEXTS : DENY_TEXTS) != null
        );
        waitUntil("the dialog has paused the activity and the camera is retired", 15_000L, () ->
            onMain(() -> !resumed() && !preview.hasCamera())
        );
        if (!afterTheRetirement) {
            assertTrue("it was accepted before the activity was paused: " + lines(), position(ACCEPTED, 2) < position("host paused", 1));
            assertTrue("and it still waits: " + second.settled, second.settled.isEmpty());
        }
        assertTrue("its button was pressed", click(grant ? ALLOW_IDS : DENY_IDS, grant ? ALLOW_TEXTS : DENY_TEXTS));

        final Call recorded;
        if (!afterTheRetirement) {
            if (!grant) {
                // The denial was for a recording that had been given up: the one that waits asks for itself.
                waitUntil("the second start asks for itself", 10_000L, () -> onMain(() -> controller.microphoneRequestOf()) == 2L);
                assertTrue("and still waits: " + second.settled, second.settled.isEmpty());
                assertTrue("its own dialog was answered", click(ALLOW_IDS, ALLOW_TEXTS));
            }
            recorded = second;
        } else {
            waitUntil("the activity is resumed and its preview is ready again", SETTLE_MS, () ->
                onMain(() -> resumed() && preview.isPreviewReady())
            );
            onMain(() -> null);
            // The answer is nobody's. Before anything else is asked of the plugin:
            assertEquals("the answer was ignored, once", 1, count(ANSWER_IGNORED));
            assertEquals("no recording was accepted for it", 1, count(ACCEPTED));
            assertEquals("nobody was asked again", 1, count(ASKS));
            assertEquals("no request is open", 0L, (long) onMain(() -> controller.microphoneRequestOf()));
            assertEquals("no recording waits", 0L, (long) onMain(() -> controller.currentId()));
            assertTrue("the controller is idle", onMain(() -> controller.isIdle()));
            assertTrue("no dialog is up: the activity has the window", noDialogIsUp());
            assertEquals(
                "the three calls were answered once each",
                3,
                first.settled.size() + cancel.settled.size() + second.settled.size()
            );
            assertEquals(
                "the microphone is " + (grant ? "granted" : "not granted"),
                grant,
                instrumentation.getTargetContext().checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
            );

            // A start of the page now, with the preview back.
            recorded = call("startRecordVideo");
            send(recorded);
            if (!grant) {
                // The system has an answer for the cancelled start only; this one is asked about.
                waitUntil("the new start asks for the microphone", 10_000L, () -> onMain(() -> controller.microphoneRequestOf()) == 2L);
                assertTrue("its dialog was answered", click(ALLOW_IDS, ALLOW_TEXTS));
            }
        }

        assertEquals("the start that records", "resolved", recorded.await());
        assertEquals("is recording #2", 2L, (long) onMain(() -> controller.currentId()));
        assertUsable(stopAfterAMoment());

        onMain(() -> null);
        assertEquals("the first start was answered once", rejected(RecordingController.ERROR_CANCELLED_BEFORE_STARTED), first.answers());
        assertEquals("the stop was answered once", rejected(RecordingController.ERROR_NOT_RECORDING), cancel.answers());
        assertEquals("the start that records was answered once", Collections.singletonList("resolved"), recorded.answers());
        if (afterTheRetirement) {
            assertEquals("the second start was answered once", rejected(RecordingController.ERROR_NOT_RUNNING), second.answers());
        }
        assertEquals("two recordings were accepted", 2, count(ACCEPTED));
        // Granted: nobody is asked twice. Denied: the recording that records asked for itself.
        assertEquals("microphone requests", grant ? 1 : 2, count(ASKS));
        assertEquals("answers that were nobody's", afterTheRetirement ? 1 : 0, count(ANSWER_IGNORED));
        assertIdle();
        assertEquals("resolved", sent("stop").await());
    }

    // ------------------------------------------------------------------ a second start while the first waits

    /** The first start is not cancelled; "While using the app". */
    @Test
    public void md5_aSecondStartWhileTheFirstWaitsIsADuplicateAndTheFirstRecordsAfterTheGrant() throws Exception {
        aDuplicateStart(true);
    }

    /** The first start is not cancelled; "Don't allow". */
    @Test
    public void md6_aSecondStartWhileTheFirstWaitsIsADuplicateAndTheFirstIsDenied() throws Exception {
        aDuplicateStart(false);
    }

    /**
     * A start right behind the first, run before the dialog pauses the activity, and another while
     * the dialog is up and the camera is retired: both are the duplicates they always were, and
     * the first is answered by the dialog.
     */
    private void aDuplicateStart(boolean grant) throws Exception {
        final CameraXPreviewSession preview = aReadyPreview();
        final Call first = call("startRecordVideo");
        final Call early = call("startRecordVideo");
        final CountDownLatch passed = new CountDownLatch(1);
        final AtomicReference<Boolean> inTime = new AtomicReference<>(false);
        instrumentation.runOnMainSync(() -> {
            send(first);
            send(early);
            bridge.execute(passed::countDown);
            inTime.set(await(passed, 10L));
        });
        assertTrue("the plugin thread had passed the two calls on while the main thread was kept", inTime.get());
        onMain(() -> null);
        assertEquals("a second start before the pause", rejected(RecordingController.ERROR_ALREADY_RECORDING), early.answers());

        assertTrue(
            "the system's dialog is up",
            awaitButton(15_000L, grant ? ALLOW_IDS : DENY_IDS, grant ? ALLOW_TEXTS : DENY_TEXTS) != null
        );
        waitUntil("the dialog has paused the activity and the camera is retired", 15_000L, () ->
            onMain(() -> !resumed() && !preview.hasCamera())
        );
        assertTrue(
            "it was run before the activity was paused: " + lines(),
            position("recording: start rejected: ", 1) < position("host paused", 1)
        );
        Call late = sent("startRecordVideo");
        assertEquals("a second start while the dialog is up", "rejected " + RecordingController.ERROR_ALREADY_RECORDING, late.await());
        assertTrue("the first start waits: " + first.settled, first.settled.isEmpty());
        assertEquals(
            "it is the recording that waits, with its request",
            "1 1",
            onMain(() -> controller.currentId() + " " + controller.microphoneRequestOf())
        );

        assertTrue("its button was pressed", click(grant ? ALLOW_IDS : DENY_IDS, grant ? ALLOW_TEXTS : DENY_TEXTS));
        if (grant) {
            assertEquals("the first start", "resolved", first.await());
            assertUsable(stopAfterAMoment());
        } else {
            assertEquals("the first start", "rejected " + RecordingController.ERROR_MICROPHONE_DENIED, first.await());
            waitUntil("the activity is resumed and its preview is ready again", SETTLE_MS, () ->
                onMain(() -> resumed() && preview.isPreviewReady())
            );
            assertEquals(
                "there is nothing to stop",
                "rejected " + RecordingController.ERROR_NOT_RECORDING,
                sent("stopRecordVideo").await()
            );
        }
        onMain(() -> null);
        assertEquals("the first start was answered once: " + first.settled, 1, first.settled.size());
        assertEquals("the duplicates were answered once each", 2, early.settled.size() + late.settled.size());
        assertEquals("one recording was accepted", 1, count(ACCEPTED));
        assertEquals("one request was made", 1, count(ASKS));
        assertEquals("its answer was the first start's", 0, count(ANSWER_IGNORED));
        assertIdle();
        assertEquals("resolved", sent("stop").await());
    }

    // ------------------------------------------------------------------ what the page does

    private Call call(String method) {
        try {
            Field handler = Bridge.class.getDeclaredField("msgHandler");
            handler.setAccessible(true);
            return new Call((MessageHandler) handler.get(bridge), method);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private void send(Call call) {
        bridge.callPluginMethod("CameraPreview", call.getMethodName(), call);
    }

    private Call sent(String method) {
        Call call = call(method);
        send(call);
        return call;
    }

    /** A preview whose recordings have audio: the options of a start that names none. */
    private CameraXPreviewSession aReadyPreview() throws Exception {
        assertEquals("resolved", sent("start").await());
        Field field = CameraPreview.class.getDeclaredField("session");
        field.setAccessible(true);
        CameraXPreviewSession preview = (CameraXPreviewSession) field.get(plugin);
        assertNotNull(preview);
        assertTrue("the preview is ready", onMain(() -> preview.isPreviewReady()));
        return preview;
    }

    /** Lets the recording that has started go on for a moment and stops it. */
    private String stopAfterAMoment() {
        // How long an encoder takes to its first frame depends on the machine.
        waitUntil("the recorder has written its first frame", 8_000L, () -> longestVideo() > 0L);
        SystemClock.sleep(600L);
        return sent("stopRecordVideo").await();
    }

    /** The answer of a stop names a file that a player can open as a video. */
    private void assertUsable(String stopped) throws Exception {
        assertTrue(stopped, stopped.startsWith("resolved {\"videoFilePath\":"));
        File video = new File(new JSONObject(stopped.substring("resolved ".length())).getString("videoFilePath"));
        assertTrue("the file is there and has something in it: " + video.getName(), video.length() > 0L);
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(video.getPath());
            assertEquals("it has a video track", "yes", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO));
            String duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            assertTrue("it has a duration: " + duration, duration != null && Long.parseLong(duration) > 0L);
        } finally {
            retriever.release();
        }
    }

    private void assertIdle() {
        assertEquals(
            "nothing records, nothing waits and no request is open",
            "idle true, recording 0, request 0",
            onMain(
                () ->
                    "idle " +
                    controller.isIdle() +
                    ", recording " +
                    controller.currentId() +
                    ", request " +
                    controller.microphoneRequestOf()
            )
        );
    }

    private static List<String> rejected(String message) {
        return Collections.singletonList("rejected " + message);
    }

    private boolean resumed() {
        return activity.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED);
    }

    private long longestVideo() {
        long longest = 0L;
        File[] videos = activity.getCacheDir().listFiles((directory, name) -> name.startsWith(VideoFileStore.BASE_NAME));
        for (File video : videos != null ? videos : new File[0]) {
            longest = Math.max(longest, video.length());
        }
        return longest;
    }

    // ------------------------------------------------------------------ the log of the plugin since this test began

    /** The lines the plugin has logged since the mark of this test, without what the log puts before them. */
    private List<String> lines() {
        try {
            List<String> since = null;
            for (String line : shell("logcat -d -v raw -s " + TAG + ":V").split("\n")) {
                if (line.contains(mark)) {
                    since = new ArrayList<>();
                } else if (since != null) {
                    since.add(line.trim());
                }
            }
            if (since == null) {
                throw new AssertionError("the mark of this test is not in the log any more");
            }
            return since;
        } catch (Exception exception) {
            throw new AssertionError(exception);
        }
    }

    private int count(String pattern) {
        Pattern wanted = Pattern.compile(pattern);
        int found = 0;
        for (String line : lines()) {
            if (wanted.matcher(line).find()) {
                found++;
            }
        }
        return found;
    }

    /** @return where the {@code nth} line that matches is among the lines since the mark; fails when there is none */
    private int position(String pattern, int nth) {
        Pattern wanted = Pattern.compile(pattern);
        List<String> all = lines();
        int found = 0;
        for (int i = 0; i < all.size(); i++) {
            if (wanted.matcher(all.get(i)).find() && ++found == nth) {
                return i;
            }
        }
        fail("no line " + nth + " of \"" + pattern + "\" in " + all);
        return -1;
    }

    // ------------------------------------------------------------------ the system's dialog

    private AccessibilityNodeInfo awaitButton(long timeoutMs, String[] ids, String[] texts) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (true) {
            AccessibilityNodeInfo found = find(instrumentation.getUiAutomation().getRootInActiveWindow(), ids, texts);
            if (found != null && found.getWindowId() == answeredWindow) {
                found = null;
            }
            if (found != null || SystemClock.uptimeMillis() > deadline) {
                return found;
            }
            SystemClock.sleep(100L);
        }
    }

    /** Presses the button of the dialog that is up; it is looked for again when the press did not take. */
    private boolean click(String[] ids, String[] texts) {
        long deadline = SystemClock.uptimeMillis() + 15_000L;
        while (SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo button = awaitButton(2_000L, ids, texts);
            if (button != null && button.isEnabled() && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                answeredWindow = button.getWindowId();
                return true;
            }
            SystemClock.sleep(100L);
        }
        return false;
    }

    /** The window that is active is this app's, and none of the dialog's buttons is in it. */
    private boolean noDialogIsUp() {
        AccessibilityNodeInfo root = instrumentation.getUiAutomation().getRootInActiveWindow();
        return (
            root != null &&
            instrumentation.getTargetContext().getPackageName().contentEquals(root.getPackageName()) &&
            find(root, ALLOW_IDS, ALLOW_TEXTS) == null &&
            find(root, DENY_IDS, DENY_TEXTS) == null
        );
    }

    private static AccessibilityNodeInfo find(AccessibilityNodeInfo node, String[] ids, String[] texts) {
        if (node == null) {
            return null;
        }
        String id = node.getViewIdResourceName();
        CharSequence text = node.getText();
        for (String wanted : ids) {
            if (id != null && id.endsWith(wanted)) {
                return node;
            }
        }
        for (String wanted : texts) {
            if (text != null && text.toString().equalsIgnoreCase(wanted)) {
                return node;
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = find(node.getChild(i), ids, texts);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ helpers

    private static boolean await(CountDownLatch latch, long seconds) {
        try {
            return latch.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private <T> T onMain(final Reading<T> reading) {
        final AtomicReference<T> value = new AtomicReference<>();
        final AtomicReference<Exception> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                value.set(reading.read());
            } catch (Exception exception) {
                failure.set(exception);
            }
        });
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
        return value.get();
    }

    private static void waitUntil(String what, long timeoutMs, Condition condition) {
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        while (!condition.holds()) {
            if (SystemClock.uptimeMillis() > deadline) {
                fail("not within " + timeoutMs + " ms: " + what);
            }
            SystemClock.sleep(20L);
        }
    }

    private String shell(String command) throws Exception {
        ParcelFileDescriptor output = instrumentation.getUiAutomation().executeShellCommand(command);
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(output)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                all.write(buffer, 0, read);
            }
        }
        return all.toString("UTF-8");
    }
}
