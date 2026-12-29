package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.Manifest;
import android.app.Instrumentation;
import android.content.pm.ActivityInfo;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.ViewGroup;
import android.webkit.WebView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.ahm.capacitor.camera.preview.PluginHostActivity.PluginUnderTest;
import com.getcapacitor.Bridge;
import com.getcapacitor.JSObject;
import com.getcapacitor.MessageHandler;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.MethodSorters;

/**
 * The plugin class on Capacitor's own bridge, with its two queues: a call arrives on the bridge's
 * plugin thread and goes on on the main thread. The activity can be destroyed while the call is on
 * either of them, and the bridge still runs what it had queued. The view that holds the WebView
 * outlives the activity, so a start that is let through then finds everything it needs: it would
 * put a preview into that view and keep a call, a thread and a display listener that nothing ends.
 *
 * <p>The bridge, its thread, the WebView, the plugin and the camera are real. Stand-ins: whether
 * the camera permission is granted, and when a request for it is answered.
 */
@RunWith(AndroidJUnit4.class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class CameraPreviewBridgeTest {

    private static final long SETTLE_MS = 20_000L;

    /** The longest a plugin thread is held by a test: longer than anything the test does meanwhile. */
    private static final long HOLD_S = 60L;

    /** What a {@code stop()} without a preview has always been answered. */
    private static final String ALREADY_STOPPED = "camera already stopped";
    private static final String STILL_THREAD = "camera-preview-still";

    /** Where the call is when the activity is destroyed. */
    private enum Queued {
        /** The plugin thread has passed it on; its step on the main thread is queued behind the destruction. */
        ON_THE_MAIN_THREAD,
        /** The plugin thread has not looked at it. */
        ON_THE_PLUGIN_THREAD
    }

    /** A call of the page, sent through the bridge's own message handler, that remembers what it was told. */
    private final class Call extends PluginCall {

        final List<String> settled = Collections.synchronizedList(new ArrayList<String>());

        Call(MessageHandler handler, String method, JSObject options) {
            super(handler, "CameraPreview", "call-" + (++calls), method, options);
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
    private ViewGroup parent;
    private int childrenBefore;
    private int orientationBefore;
    private int stillThreadsBefore;

    @Before
    public void setUp() throws Exception {
        shell("pm grant " + instrumentation.getTargetContext().getPackageName() + " android.permission.CAMERA");
        shell("input keyevent KEYCODE_WAKEUP");
        shell("wm dismiss-keyguard");
        // What an earlier test left behind is that test's failure, not this one's.
        long deadline = SystemClock.uptimeMillis() + 3_000L;
        while (stillThreads() > 0 && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50L);
        }
        stillThreadsBefore = stillThreads();
        launch();
    }

    @After
    public void tearDown() {
        PluginHostActivity.next = null;
        if (scenario != null) {
            scenario.close();
        }
        File[] left = instrumentation.getTargetContext().getCacheDir().listFiles();
        if (left != null) {
            for (File file : left) {
                if (file.getName().startsWith(VideoFileStore.BASE_NAME) || file.getName().startsWith(StillImageProcessor.RESULT_PREFIX)) {
                    file.delete();
                }
            }
        }
    }

    private void launch() {
        scenario = ActivityScenario.launch(PluginHostActivity.class);
        adopt();
        childrenBefore = onMain(() -> parent.getChildCount());
        orientationBefore = onMain(() -> activity.getRequestedOrientation());
    }

    /** The activity the scenario has now, its bridge, its plugin and the view that holds its WebView. */
    private void adopt() {
        scenario.onActivity((current) -> activity = current);
        bridge = activity.getBridge();
        plugin = activity.plugin;
        final WebView webView = bridge.getWebView();
        waitUntil("the WebView is laid out", 10_000L, () -> webView.getWidth() > 0 && webView.getHeight() > 0);
        parent = onMain(() -> (ViewGroup) webView.getParent());
        assertNotNull(parent);
    }

    // ------------------------------------------------------------------ what the page does

    private Call call(String method, JSObject options) {
        try {
            Field handler = Bridge.class.getDeclaredField("msgHandler");
            handler.setAccessible(true);
            return new Call((MessageHandler) handler.get(bridge), method, options);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private void send(Call call) {
        bridge.callPluginMethod("CameraPreview", call.getMethodName(), call);
    }

    private Call sent(String method) {
        Call call = call(method, new JSObject());
        send(call);
        return call;
    }

    /** A start that would change everything a start can change of its host. */
    private static JSObject startOptions() {
        JSObject options = new JSObject();
        options.put("lockAndroidOrientation", true);
        options.put("enableZoom", true);
        options.put("disableAudio", true);
        return options;
    }

    // ------------------------------------------------------------------ the destruction

    /** Destroys the activity while {@code queued} are on their way, and lets both queues run empty. */
    private void destroyWith(Queued where, final Call... queued) throws Exception {
        final Bridge former = bridge;
        final CountDownLatch passed = new CountDownLatch(1);
        if (where == Queued.ON_THE_MAIN_THREAD) {
            final AtomicReference<Boolean> inTime = new AtomicReference<>(false);
            activity.atDestroy = () -> {
                // The main thread is in here until the plugin thread is through with the calls:
                // what they posted to it runs when the destruction is over.
                for (Call call : queued) {
                    former.callPluginMethod("CameraPreview", call.getMethodName(), call);
                }
                former.execute(passed::countDown);
                inTime.set(await(passed));
            };
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.DESTROYED);
            assertTrue("the plugin thread had passed the calls on before the bridge was told", inTime.get());
        } else {
            final CountDownLatch release = new CountDownLatch(1);
            former.execute(() -> await(release));
            for (Call call : queued) {
                former.callPluginMethod("CameraPreview", call.getMethodName(), call);
            }
            former.execute(passed::countDown);
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.DESTROYED);
            for (Call call : queued) {
                assertTrue("not looked at yet: " + call.settled, call.settled.isEmpty());
            }
            release.countDown();
            assertTrue("the plugin thread ran what was queued on it", await(passed));
        }
        // Behind everything the calls posted.
        onMain(() -> null);
        SystemClock.sleep(700L);
        assertNotNull("the view that held the WebView still does", onMain(() -> former.getWebView().getParent()));
    }

    private static boolean await(CountDownLatch latch) {
        return await(latch, 10L);
    }

    private static boolean await(CountDownLatch latch, long seconds) {
        try {
            return latch.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Nothing of the destroyed host was changed, and nothing that a session owns exists. */
    private void assertNothingStarted(String label) {
        assertNull(label + ": no session, so no provider was asked for, no display is listened to and no timer runs", session());
        assertEquals(label + ": no view was added", childrenBefore, (int) onMain(() -> parent.getChildCount()));
        assertEquals(label + ": no thread for stills", stillThreadsBefore, stillThreads());
        assertFalse(
            label + ": the orientation was not locked",
            onMain(() -> activity.getRequestedOrientation()) == ActivityInfo.SCREEN_ORIENTATION_LOCKED
        );
    }

    private void assertSettledOnceAndNotSaved(String label, final Call call, String expected) {
        assertEquals(label + ": " + call.getMethodName(), Collections.singletonList(expected), new ArrayList<>(call.settled));
        assertNull(
            label + ": " + call.getMethodName() + " is not saved for anybody",
            onMain(() -> bridge.getSavedCall(call.getCallbackId()))
        );
    }

    // ------------------------------------------------------------------ tests

    /** Neither queue is emptied by the destruction; what comes out of them finds the plugin closed for good. */
    @Test
    public void cb01_aStartThatIsQueuedWhenTheActivityIsDestroyedStartsNothingAndIsNotKept() throws Exception {
        for (Queued where : Queued.values()) {
            if (where != Queued.ON_THE_MAIN_THREAD) {
                launch();
            }
            Call start = call("start", startOptions());
            destroyWith(where, start);
            assertNothingStarted(where.toString());
            assertSettledOnceAndNotSaved(where.toString(), start, "rejected " + CameraXPreviewSession.ERROR_DESTROYED_BEFORE_OPERATION);
        }
        // An activity that comes after it is an ordinary one.
        launch();
        aPreviewStartsRecordsAndStops();
    }

    /** The permission dialog can be answered after the activity that asked is gone. */
    @Test
    public void cb02_aCameraPermissionThatIsAnsweredAfterTheDestructionStartsNothing() throws Exception {
        for (PermissionState answer : new PermissionState[] { PermissionState.GRANTED, PermissionState.DENIED }) {
            if (answer != PermissionState.GRANTED) {
                launch();
            }
            plugin.cameraPermission = PermissionState.PROMPT;
            final Call start = call("start", startOptions());
            send(start);
            waitUntil("the permission is asked for", 5_000L, () -> plugin.cameraRequests == 1);
            destroyWith(Queued.ON_THE_MAIN_THREAD);
            assertTrue("nobody has answered it yet: " + start.settled, start.settled.isEmpty());

            plugin.cameraPermission = answer;
            answerTheCameraPermission(start);
            SystemClock.sleep(700L);
            assertNothingStarted("answered " + answer);
            assertSettledOnceAndNotSaved(
                "answered " + answer,
                start,
                "rejected " +
                    (answer == PermissionState.GRANTED
                        ? CameraXPreviewSession.ERROR_DESTROYED_BEFORE_OPERATION
                        : "Permission failed: user denied access to camera.")
            );
        }
    }

    /** A start without the permission that is looked at after the destruction asks nobody for it. */
    @Test
    public void cb03_aStartWithoutThePermissionAsksForNothingAfterTheDestruction() throws Exception {
        plugin.cameraPermission = PermissionState.PROMPT;
        Call start = call("start", startOptions());
        destroyWith(Queued.ON_THE_PLUGIN_THREAD, start);
        assertEquals("the system was not asked", 0, plugin.cameraRequests);
        assertNothingStarted("not granted");
        assertSettledOnceAndNotSaved("not granted", start, "rejected " + CameraXPreviewSession.ERROR_DESTROYED_BEFORE_OPERATION);
    }

    /** The recording controller lets go of the bridge at the destruction: a call saved for it after that is saved for good. */
    @Test
    public void cb04_recordingCallsThatAreQueuedWhenTheActivityIsDestroyedAreSettledAndNotKept() throws Exception {
        for (Queued where : Queued.values()) {
            for (boolean withPreview : new boolean[] { false, true }) {
                if (where != Queued.ON_THE_MAIN_THREAD || withPreview) {
                    launch();
                }
                String label = where + (withPreview ? ", with a preview" : ", without a preview");
                CameraXPreviewSession running = null;
                if (withPreview) {
                    Call start = call("start", startOptions());
                    send(start);
                    assertEquals(label, "resolved", start.await());
                    running = session();
                }
                Call record = call("startRecordVideo", new JSObject());
                Call stop = call("stopRecordVideo", new JSObject());
                destroyWith(where, record, stop);
                assertSettledOnceAndNotSaved(label, record, "rejected " + RecordingController.ERROR_STOPPED_BEFORE_STARTED);
                assertSettledOnceAndNotSaved(label, stop, "rejected " + RecordingController.ERROR_DESTROYED);
                if (withPreview) {
                    assertEnded(label, running);
                }
            }
        }
    }

    /**
     * The preview that runs when the activity goes is closed as it always was, once: its calls are
     * settled once each, its view, its thread and its camera are gone. The start that comes behind
     * it does not make another one.
     */
    @Test
    public void cb05_theRunningPreviewIsClosedOnceAndAStartBehindItMakesNoOther() throws Exception {
        Call start = call("start", startOptions());
        send(start);
        assertEquals("resolved", start.await());
        final CameraXPreviewSession running = session();
        assertNotNull(running);
        assertEquals("resolved", sent("startRecordVideo").await());
        final Call stopRecording = call("stopRecordVideo", new JSObject());
        Call capture = call("capture", new JSObject());
        Call second = call("start", startOptions());
        send(stopRecording);
        send(capture);
        destroyWith(Queued.ON_THE_MAIN_THREAD, second);

        assertEnded("the running preview", running);
        assertSettledOnceAndNotSaved("the start", start, "resolved");
        assertSettledOnceAndNotSaved("the second start", second, "rejected " + CameraXPreviewSession.ERROR_DESTROYED_BEFORE_OPERATION);
        for (Call waited : new Call[] { stopRecording, capture }) {
            assertEquals(waited.getMethodName() + ": settled once: " + waited.settled, 1, waited.settled.size());
            assertNull(onMain(() -> bridge.getSavedCall(waited.getCallbackId())));
        }
        launch();
        aPreviewStartsRecordsAndStops();
    }

    /** A start in the background is still a start: it is made when the activity is destroyed, not when it is paused. */
    @Test
    public void cb06_aStartOfAPausedActivityWaitsForItsResume() throws Exception {
        for (boolean askedFirst : new boolean[] { false, true }) {
            if (askedFirst) {
                launch();
                plugin.cameraPermission = PermissionState.PROMPT;
            }
            Call start = call("start", startOptions());
            if (askedFirst) {
                // As with the system's dialog, which pauses the activity and is answered before the resume.
                send(start);
                waitUntil("the permission is asked for", 5_000L, () -> plugin.cameraRequests == 1);
            }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED);
            if (askedFirst) {
                plugin.cameraPermission = PermissionState.GRANTED;
                answerTheCameraPermission(start);
            } else {
                send(start);
            }
            SystemClock.sleep(700L);
            assertTrue("it waits: " + start.settled, start.settled.isEmpty());
            assertNotNull("with its session", session());
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED);
            assertEquals("resolved", start.await());
            assertEquals("resolved", sent("stop").await());
            assertEquals(childrenBefore, (int) onMain(() -> parent.getChildCount()));
        }
    }

    /** A host may give one plugin object to the bridge of its next activity ({@code Bridge.Builder.addPluginInstance}). */
    @Test
    public void cb07_aPluginObjectThatIsGivenToTheNextBridgeWorksThere() throws Exception {
        Call start = call("start", startOptions());
        send(start);
        assertEquals("resolved", start.await());
        PluginUnderTest kept = plugin;
        destroyWith(Queued.ON_THE_MAIN_THREAD);
        PluginHostActivity.next = kept;
        launch();
        assertTrue("the same object", plugin == kept);
        aPreviewStartsRecordsAndStops();
    }

    /**
     * The plugin thread is not held up by the main thread: the activity can be destroyed while a
     * start is being looked at there, after it was found alive. The test holds it where it looks
     * up the permission. Whoever is asked for the permission after that is asked on behalf of an
     * activity that is gone, and Capacitor saves the call for an answer that cannot come. So the
     * permission is asked for on the main thread, where the activity is destroyed, and not before
     * a look at the activity there.
     */
    @Test
    public void cb08_aStartThatIsBeingLookedAtWhenTheActivityIsDestroyedAsksForNothingAndIsNotKept() throws Exception {
        for (PermissionState found : new PermissionState[] { PermissionState.PROMPT, PermissionState.GRANTED }) {
            if (found != PermissionState.PROMPT) {
                launch();
            }
            plugin.cameraPermission = found;
            final CountDownLatch lookingUp = new CountDownLatch(1);
            final CountDownLatch destroyed = new CountDownLatch(1);
            final AtomicReference<Thread> asker = new AtomicReference<>();
            plugin.atCameraLookup = () -> {
                asker.set(Thread.currentThread());
                lookingUp.countDown();
                await(destroyed);
            };
            final Call start = call("start", startOptions());
            send(start);
            assertTrue(found + ": the permission is being looked up", await(lookingUp));
            assertTrue(
                found + ": by the plugin thread, which the destruction does not wait for",
                asker.get() != Looper.getMainLooper().getThread()
            );
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.DESTROYED);
            assertTrue(found + ": the look-up was held until the activity was gone: " + start.settled, start.settled.isEmpty());
            destroyed.countDown();
            waitUntil(found + ": the start went on", 5_000L, () -> !start.settled.isEmpty() || plugin.cameraRequests > 0);
            onMain(() -> null);
            SystemClock.sleep(700L);
            assertEquals(found + ": nobody was asked for the permission", 0, plugin.cameraRequests);
            assertNothingStarted(found.toString());
            assertSettledOnceAndNotSaved(found.toString(), start, "rejected " + CameraXPreviewSession.ERROR_DESTROYED_BEFORE_OPERATION);
        }

        // The plugin thread found the activity alive and the permission missing while the main
        // thread was in the destruction already, before the bridge was told of it.
        launch();
        plugin.cameraPermission = PermissionState.PROMPT;
        Call late = call("start", startOptions());
        destroyWith(Queued.ON_THE_MAIN_THREAD, late);
        assertEquals("in the destruction: nobody was asked for the permission", 0, plugin.cameraRequests);
        assertNothingStarted("in the destruction");
        assertSettledOnceAndNotSaved("in the destruction", late, "rejected " + CameraXPreviewSession.ERROR_DESTROYED_BEFORE_OPERATION);

        // An activity that stays is asked, on the main thread, and its start goes on with the answer.
        launch();
        plugin.cameraPermission = PermissionState.PROMPT;
        Call asked = call("start", startOptions());
        send(asked);
        waitUntil("the permission is asked for", 5_000L, () -> plugin.cameraRequests == 1);
        assertTrue("on the main thread", plugin.cameraRequestThread == Looper.getMainLooper().getThread());
        assertTrue("it waits for the answer: " + asked.settled, asked.settled.isEmpty());
        plugin.cameraPermission = PermissionState.GRANTED;
        answerTheCameraPermission(asked);
        assertEquals("resolved", asked.await());
        assertEquals("resolved", sent("stop").await());
    }

    /**
     * The host of cb07 again, with calls of the old page still on their way when the next bridge is
     * given the plugin object. The plugin is open again then, for the calls of that bridge: what
     * was sent for the activity before it changes nothing of this one and is not kept by it. The
     * calls of its own page are served as ever, a start in the background included.
     */
    @Test
    public void cb09_aCallOfTheOldPageIsNotServedByTheNextBridge() throws Exception {
        anOldPageMeetsTheNextBridge(Queued.ON_THE_MAIN_THREAD, true);
        aPreviewStartsRecordsAndStops();

        scenario.close();
        launch();
        anOldPageMeetsTheNextBridge(Queued.ON_THE_PLUGIN_THREAD, true);
        aPreviewStartsRecordsAndStops();

        scenario.close();
        launch();
        anOldPageMeetsTheNextBridge(Queued.ON_THE_PLUGIN_THREAD, false);
        scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED);
        Call paused = call("start", startOptions());
        send(paused);
        SystemClock.sleep(700L);
        assertTrue("a start of the next page waits in the background: " + paused.settled, paused.settled.isEmpty());
        assertNotNull("with its session", session());
        scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED);
        assertEquals("resolved", paused.await());
        assertEquals("resolved", sent("stop").await());
        assertEquals(childrenBefore, (int) onMain(() -> parent.getChildCount()));
    }

    /**
     * Sends a start, a recording and its stop through the bridge of this activity, and has the
     * next activity's bridge load the same plugin object before the main thread has run them
     * ({@code ON_THE_MAIN_THREAD}: the activity is replaced in one step of the main thread, as by a
     * change of configuration) or before the plugin thread has looked at them
     * ({@code ON_THE_PLUGIN_THREAD}: that thread, which every plugin shares, is busy until then).
     */
    private void anOldPageMeetsTheNextBridge(Queued where, boolean granted) throws Exception {
        final String label = where + (granted ? ", with the permission" : ", without the permission");
        final PluginUnderTest kept = plugin;
        final Bridge former = bridge;
        final PluginHostActivity gone = activity;
        if (!granted) {
            kept.cameraPermission = PermissionState.PROMPT;
        }
        final Call[] old = {
            call("start", startOptions()),
            call("startRecordVideo", new JSObject()),
            call("stopRecordVideo", new JSObject())
        };
        final String[] answers = {
            CameraXPreviewSession.ERROR_DESTROYED_BEFORE_OPERATION,
            RecordingController.ERROR_STOPPED_BEFORE_STARTED,
            RecordingController.ERROR_DESTROYED
        };
        final CountDownLatch passed = new CountDownLatch(1);
        if (where == Queued.ON_THE_MAIN_THREAD) {
            final AtomicReference<Boolean> inTime = new AtomicReference<>(false);
            activity.atDestroy = () -> {
                PluginHostActivity.next = kept;
                for (Call call : old) {
                    former.callPluginMethod("CameraPreview", call.getMethodName(), call);
                }
                former.execute(passed::countDown);
                inTime.set(await(passed));
            };
            scenario.recreate();
            assertTrue(label + ": the plugin thread had passed the calls on before the bridge was told", inTime.get());
            // The view of this activity is laid out as that of the one before it: the count of then is kept.
            adopt();
        } else {
            final CountDownLatch release = new CountDownLatch(1);
            former.execute(() -> await(release));
            for (Call call : old) {
                former.callPluginMethod("CameraPreview", call.getMethodName(), call);
            }
            former.execute(passed::countDown);
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.DESTROYED);
            PluginHostActivity.next = kept;
            launch();
            for (Call call : old) {
                assertTrue(label + ": not looked at before the next bridge had the plugin: " + call.settled, call.settled.isEmpty());
            }
            release.countDown();
            assertTrue(label + ": the old plugin thread ran what was queued on it", await(passed));
        }
        assertTrue(
            label + ": the same object, with another bridge and another activity",
            plugin == kept && bridge != former && activity != gone
        );
        onMain(() -> null);
        SystemClock.sleep(700L);

        assertEquals(label + ": this activity was not asked for a permission", 0, kept.cameraRequests);
        assertNothingStarted(label);
        assertFalse(
            label + ": the orientation of the activity that is gone was not locked",
            onMain(() -> gone.getRequestedOrientation()) == ActivityInfo.SCREEN_ORIENTATION_LOCKED
        );
        for (int i = 0; i < old.length; i++) {
            final Call call = old[i];
            assertSettledOnceAndNotSaved(label, call, "rejected " + answers[i]);
            assertNull(
                label + ": " + call.getMethodName() + " is not saved by the bridge that is gone",
                onMain(() -> former.getSavedCall(call.getCallbackId()))
            );
        }
        kept.cameraPermission = null;
    }

    // ------------------------------------------------------------------ the calls that work on a session

    /**
     * A {@code stop()} of the old page that the plugin gets to see only when the next page has a
     * preview: that preview is not the one it was sent to stop.
     */
    @Test
    public void cb10_anOldStopLeavesTheReadyPreviewOfTheNextPageAlone() throws Exception {
        aReadyPreview("the old page", startOptionsOfAPage());
        final Bridge former = bridge;
        final Call old = call("stop", new JSObject());
        Runnable release = theNextBridgeHasThePluginBefore("an old stop", old);
        final CameraXPreviewSession fresh = aReadyPreview("the next page", startOptionsOfAPage());

        assertAnOldCallChangesNothing("an old stop, a ready preview", release, old, ALREADY_STOPPED, fresh, former);

        // The page's own stop is the one that ends it, and the page goes on as any other.
        assertEquals("resolved", sent("stop").await());
        assertEnded("the next page's own stop", fresh);
        assertEquals(childrenBefore, (int) onMain(() -> parent.getChildCount()));
        aPreviewStartsRecordsAndStops();
    }

    /** The same stop while the next page waits for its preview: its start is neither answered nor ended by it. */
    @Test
    public void cb11_anOldStopLeavesTheStartThatTheNextPageWaitsForAlone() throws Exception {
        aReadyPreview("the old page", startOptionsOfAPage());
        final Bridge former = bridge;
        final Call old = call("stop", new JSObject());
        Runnable release = theNextBridgeHasThePluginBefore("an old stop", old);
        // In the background a start waits, with its session, for the resume (cb06).
        scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED);
        final Call start = call("start", startOptionsOfAPage());
        send(start);
        final CountDownLatch looked = new CountDownLatch(1);
        bridge.execute(looked::countDown);
        assertTrue("the plugin thread of the next bridge has passed the start on", await(looked));
        onMain(() -> null);
        final CameraXPreviewSession waiting = session();
        assertNotNull("the start of the next page has its session", waiting);
        assertTrue("and waits for the resume: " + start.settled, start.settled.isEmpty());
        assertEquals("it is the call the plugin waits with", Collections.singletonList("start"), onMain(this::waitingCalls));
        assertNotNull("and it is saved", onMain(() -> bridge.getSavedCall(start.getCallbackId())));

        assertAnOldCallChangesNothing("an old stop, a start that waits", release, old, ALREADY_STOPPED, waiting, former);
        assertTrue("the start still waits: " + start.settled, start.settled.isEmpty());

        scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED);
        assertEquals("resolved", start.await());
        assertTrue("with the session it had", session() == waiting && onMain(() -> waiting.isPreviewReady()));
        assertEquals("resolved", sent("stop").await());
        assertEquals("the start was answered once", Collections.singletonList("resolved"), new ArrayList<>(start.settled));
        assertEnded("the next page's own stop", waiting);
        aPreviewStartsRecordsAndStops();
    }

    @Test
    public void cb12_anOldFlipIsNotServedByTheNextPage() throws Exception {
        anOldCallMeetsTheReadyPreviewOfTheNextPage("flip", new JSObject());
        assertEquals("the page's own flip", "resolved", sent("flip").await());
        assertEquals("resolved", sent("stop").await());
    }

    @Test
    public void cb13_anOldSetOpacityIsNotServedByTheNextPage() throws Exception {
        JSObject half = new JSObject();
        half.put("opacity", 0.5);
        final CameraXPreviewSession fresh = anOldCallMeetsTheReadyPreviewOfTheNextPage("setOpacity", half);
        assertEquals("the preview of the next page is as opaque as it was", 1f, (float) onMain(() -> fresh.snapshot().viewAlpha), 0f);
        Call own = call("setOpacity", half);
        send(own);
        assertEquals("the page's own setOpacity", "resolved", own.await());
        assertEquals("is the one that changes it", 0.5f, (float) onMain(() -> fresh.snapshot().viewAlpha), 0f);
        assertEquals("resolved", sent("stop").await());
    }

    @Test
    public void cb14_anOldCaptureIsNotServedByTheNextPage() throws Exception {
        anOldCallMeetsTheReadyPreviewOfTheNextPage("capture", new JSObject());
        int picturesBefore = onMain(this::resultFiles);
        String picture = sent("capture").await();
        assertTrue("the page's own capture: " + brief(picture), picture.startsWith("resolved {\"value\":"));
        assertEquals("makes the one picture there is", picturesBefore + 1, (int) onMain(this::resultFiles));
        assertEquals("resolved", sent("stop").await());
    }

    @Test
    public void cb15_anOldCaptureSampleIsNotServedByTheNextPage() throws Exception {
        anOldCallMeetsTheReadyPreviewOfTheNextPage("captureSample", new JSObject());
        String sample = sent("captureSample").await();
        assertTrue("the page's own captureSample: " + brief(sample), sample.startsWith("resolved {\"value\":"));
        assertEquals("resolved", sent("stop").await());
    }

    @Test
    public void cb16_anOldGetSupportedFlashModesIsNotServedByTheNextPage() throws Exception {
        anOldCallMeetsTheReadyPreviewOfTheNextPage("getSupportedFlashModes", new JSObject());
        String modes = sent("getSupportedFlashModes").await();
        assertTrue("the page's own getSupportedFlashModes: " + modes, modes.startsWith("resolved {\"result\":["));
        assertEquals("resolved", sent("stop").await());
    }

    @Test
    public void cb17_anOldSetFlashModeIsNotServedByTheNextPage() throws Exception {
        JSObject on = new JSObject();
        on.put("flashMode", "on");
        anOldCallMeetsTheReadyPreviewOfTheNextPage("setFlashMode", on);
        Call own = call("setFlashMode", on);
        send(own);
        // What a lens answers depends on its flash unit; that it is asked does not.
        String answer = own.await();
        assertFalse(
            "the page's own setFlashMode is its lens's to answer: " + answer,
            answer.equals("rejected " + CameraPreview.ERROR_NOT_RUNNING)
        );
        assertEquals("resolved", sent("stop").await());
        assertEquals("once: " + own.settled, 1, own.settled.size());
    }

    /**
     * Capacitor calls the permission callback with the call it saved for the answer, and it has
     * none when the answer comes to a bridge that did not ask. The callback is called here as
     * Capacitor calls it then: with null.
     */
    @Test
    public void cb18_aCameraPermissionAnswerWithoutACallThrowsNothingAndChangesNothing() throws Exception {
        aPermissionAnswerWithoutACall(false);
    }

    /**
     * The same through Capacitor's own step from the answer to the callback
     * ({@code Plugin.triggerPermissionCallback}). It catches what the callback throws and prints
     * it, so to a caller a callback that failed there looks like one that did not: what it printed
     * is read.
     */
    @Test
    public void cb19_capacitorsAnswerWithoutASavedCallFindsACallbackThatDoesNotThrow() throws Exception {
        aPermissionAnswerWithoutACall(true);
    }

    /**
     * The seven calls of cb10 to cb17 on the other queue: the old plugin thread has passed them on,
     * and their step on the main thread comes when the next bridge has the plugin (as in cb09,
     * {@code ON_THE_MAIN_THREAD}). The next page cannot have a session by then, so each is answered
     * as it always was without one, once, and none is kept.
     */
    @Test
    public void cb20_theOldCallsThatWaitOnTheMainThreadAreAnsweredOnceAndFindNoSession() throws Exception {
        final CameraXPreviewSession gone = aReadyPreview("the old page", new JSObject());
        final PluginUnderTest kept = plugin;
        final Bridge former = bridge;
        JSObject half = new JSObject();
        half.put("opacity", 0.5);
        JSObject on = new JSObject();
        on.put("flashMode", "on");
        final Call[] old = {
            call("flip", new JSObject()),
            call("setOpacity", half),
            call("capture", new JSObject()),
            call("captureSample", new JSObject()),
            call("stop", new JSObject()),
            call("getSupportedFlashModes", new JSObject()),
            call("setFlashMode", on)
        };
        final CountDownLatch passed = new CountDownLatch(1);
        final AtomicReference<Boolean> inTime = new AtomicReference<>(false);
        activity.atDestroy = () -> {
            PluginHostActivity.next = kept;
            for (Call call : old) {
                former.callPluginMethod("CameraPreview", call.getMethodName(), call);
            }
            former.execute(passed::countDown);
            inTime.set(await(passed));
        };
        scenario.recreate();
        assertTrue("the plugin thread had passed the calls on before the bridge was told", inTime.get());
        adopt();
        assertTrue("the same object, with another bridge", plugin == kept && bridge != former);
        onMain(() -> null);

        assertEnded("the old page's preview", gone);
        assertNothingStarted("the next page");
        for (final Call call : old) {
            String message = "stop".equals(call.getMethodName()) ? ALREADY_STOPPED : CameraPreview.ERROR_NOT_RUNNING;
            assertSettledOnceAndNotSaved("on the main thread", call, "rejected " + message);
            assertNull(
                call.getMethodName() + " is not saved by the bridge that is gone",
                onMain(() -> former.getSavedCall(call.getCallbackId()))
            );
        }
        assertEquals("the plugin waits with no call", Collections.emptyList(), onMain(this::waitingCalls));
        aPreviewStartsRecordsAndStops();
    }

    /**
     * A call of the old page that works on a session, kept on the old bridge's plugin thread until
     * the next page has a preview that it could work on.
     *
     * @return the preview of the next page, which the call has left as it was
     */
    private CameraXPreviewSession anOldCallMeetsTheReadyPreviewOfTheNextPage(String method, JSObject options) throws Exception {
        // The old page could make the call: it has a preview of its own.
        aReadyPreview("the old page", startOptionsOfAPage());
        final Bridge former = bridge;
        final Call old = call(method, options);
        Runnable release = theNextBridgeHasThePluginBefore("an old " + method, old);
        final CameraXPreviewSession fresh = aReadyPreview("the next page", startOptionsOfAPage());
        assertAnOldCallChangesNothing("an old " + method, release, old, CameraPreview.ERROR_NOT_RUNNING, fresh, former);
        return fresh;
    }

    /**
     * Sends {@code old} through the bridge of this activity while its plugin thread is kept busy,
     * destroys the activity and has the bridge of the next one load the same plugin object: the
     * calls are where cb09 has them with {@code ON_THE_PLUGIN_THREAD}, and stay there for as long
     * as the test needs - until the next page has a preview, or waits for one.
     *
     * @return lets the old plugin thread go on, and returns when it and the main thread have run
     *         everything the calls had queued
     */
    private Runnable theNextBridgeHasThePluginBefore(final String label, final Call... old) {
        final PluginUnderTest kept = plugin;
        final Bridge former = bridge;
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch passed = new CountDownLatch(1);
        former.execute(() -> {
            held.countDown();
            await(release, HOLD_S);
        });
        for (Call call : old) {
            former.callPluginMethod("CameraPreview", call.getMethodName(), call);
        }
        former.execute(passed::countDown);
        assertTrue(label + ": the plugin thread of the old bridge is kept busy", await(held));
        scenario.moveToState(androidx.lifecycle.Lifecycle.State.DESTROYED);
        PluginHostActivity.next = kept;
        launch();
        assertTrue(label + ": the same object, with another bridge", plugin == kept && bridge != former);
        return () -> {
            for (Call call : old) {
                assertTrue(label + ": not looked at until now: " + call.settled, call.settled.isEmpty());
            }
            assertEquals(label + ": the old plugin thread was kept until now", 1L, passed.getCount());
            release.countDown();
            assertTrue(label + ": the old plugin thread ran what was queued on it", await(passed));
            // Behind everything the calls posted to the main thread.
            onMain(() -> null);
        };
    }

    /**
     * What a call of the page before leaves when the next bridge had the plugin before the call was
     * looked at: its own answer, once, in its own step of the main thread - and nothing else. The
     * preview of the next page, its view, the calls the plugin waits with and the calls both
     * bridges have saved are what they were.
     */
    private void assertAnOldCallChangesNothing(
        String label,
        Runnable release,
        final Call old,
        String message,
        CameraXPreviewSession page,
        Bridge former
    ) {
        final String before = stateOf(page, bridge, former);
        release.run();
        List<String> atOnce = new ArrayList<>(old.settled);
        // Only a call that was let through is still on its way now. Its end is waited for, so that
        // what it did to the page is in what is compared.
        long deadline = SystemClock.uptimeMillis() + SETTLE_MS;
        while (old.settled.isEmpty() && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(20L);
        }
        onMain(() -> null);
        final String after = stateOf(page, bridge, former);

        List<String> expected = Collections.singletonList("rejected " + message);
        List<String> wrong = new ArrayList<>();
        if (!atOnce.equals(expected)) {
            wrong.add("its answer in its step of the main thread was " + brief(atOnce.toString()));
        }
        if (!new ArrayList<>(old.settled).equals(expected)) {
            wrong.add("its answers are " + brief(old.settled.toString()));
        }
        if (!before.equals(after)) {
            wrong.add("the next page was [" + before + "] and is [" + after + "]");
        }
        assertTrue(label + ": one \"" + message + "\" and nothing else was expected, but " + wrong, wrong.isEmpty());
    }

    /**
     * Everything of a page's preview that a call can change, and of the plugin and its bridges that
     * a call can leave behind, read in one step of the main thread. {@code page} is the session
     * the plugin is expected to have, null for none.
     */
    private String stateOf(final CameraXPreviewSession page, final Bridge... bridges) {
        return onMain(() -> {
            StringBuilder text = new StringBuilder();
            if (page == null) {
                text.append(session() == null ? "no session" : "A SESSION");
            } else {
                CameraXPreviewSession.Snapshot now = page.snapshot();
                text.append(session() == page ? "the plugin's session" : "NOT THE PLUGIN'S SESSION");
                text.append(", generation ").append(now.generation).append('.').append(now.slot);
                text.append(now.front ? ", front lens" : ", rear lens");
                text.append(now.ready ? ", ready" : ", not ready");
                text.append(", alpha ").append(now.viewAlpha).append(" of ").append(now.opacity);
                text.append(", flash ").append(now.flashMode).append(now.flashChangePending ? " (changing)" : "");
                text.append(", shutter calls ").append(now.shutterCalls).append(now.captureParked ? " (one waits)" : "");
                text
                    .append(", pictures of the view ")
                    .append(now.viewPicturesEver)
                    .append(now.sampleInFlight ? " (a sample is on its way)" : "");
                text.append(", container at ").append(now.containerIndex);
            }
            text.append(", views ").append(parent.getChildCount());
            text.append(", orientation ").append(activity.getRequestedOrientation());
            text.append(", pictures ").append(resultFiles());
            text.append(", camera requests ").append(plugin.cameraRequests);
            text.append(", the plugin waits with ").append(waitingCalls());
            for (Bridge each : bridges) {
                text.append(", saved ").append(savedCallsOf(each));
            }
            return text.toString();
        });
    }

    /** The calls the plugin keeps the id of, to answer them later. */
    private List<String> waitingCalls() throws ReflectiveOperationException {
        List<String> waiting = new ArrayList<>();
        for (String name : new String[] {
            "cameraStartCallbackId",
            "cameraFlipCallbackId",
            "captureCallbackId",
            "snapshotCallbackId",
            "flashModeCallbackId"
        }) {
            Field field = CameraPreview.class.getDeclaredField(name);
            field.setAccessible(true);
            PendingCallSlot slot = (PendingCallSlot) field.get(plugin);
            if (slot.isPending()) {
                waiting.add(slot.getName());
            }
        }
        return waiting;
    }

    /** The ids of the calls a bridge has saved for anybody. */
    private static TreeSet<String> savedCallsOf(Bridge bridge) throws ReflectiveOperationException {
        Field field = Bridge.class.getDeclaredField("savedCalls");
        field.setAccessible(true);
        TreeSet<String> ids = new TreeSet<>();
        for (Object id : ((Map<?, ?>) field.get(bridge)).keySet()) {
            ids.add(String.valueOf(id));
        }
        return ids;
    }

    /** How many pictures there are in the cache, where a preview with {@code storeToFile} puts them. */
    private int resultFiles() {
        File[] pictures = activity.getCacheDir().listFiles((directory, name) -> name.startsWith(StillImageProcessor.RESULT_PREFIX));
        return pictures != null ? pictures.length : 0;
    }

    private static String brief(String text) {
        return text.length() > 160 ? text.substring(0, 160) + "\u2026 (" + text.length() + " characters)" : text;
    }

    /** A start that would change everything a start can change of its host, of a page that sets the alpha of its preview and gets its pictures as files. */
    private static JSObject startOptionsOfAPage() {
        JSObject options = startOptions();
        options.put("enableOpacity", true);
        options.put("storeToFile", true);
        return options;
    }

    private CameraXPreviewSession aReadyPreview(String label, JSObject options) {
        Call start = call("start", options);
        send(start);
        assertEquals(label, "resolved", start.await());
        CameraXPreviewSession running = session();
        assertNotNull(label, running);
        return running;
    }

    /**
     * The permission callback without a call, with the permission in both states and with and
     * without a preview: it throws nothing, and the session, the view, the calls the plugin waits
     * with and the calls the bridge has saved are what they were.
     */
    private void aPermissionAnswerWithoutACall(boolean throughCapacitor) throws Exception {
        for (boolean running : new boolean[] { false, true }) {
            final CameraXPreviewSession preview = running ? aReadyPreview("a preview", startOptionsOfAPage()) : null;
            for (PermissionState state : new PermissionState[] { PermissionState.GRANTED, PermissionState.DENIED }) {
                String label = (running ? "with a preview" : "without a preview") + ", the permission " + state;
                plugin.cameraPermission = state;
                String before = stateOf(preview, bridge);
                String thrown = throughCapacitor ? whatCapacitorPrintsOfTheCallbackWithoutACall() : whatTheCallbackThrowsWithoutACall();
                onMain(() -> null);
                plugin.cameraPermission = null;
                assertEquals(label + ": the callback threw", "nothing", thrown);
                assertEquals(label + ": nothing changed", before, stateOf(preview, bridge));
            }
            if (running) {
                assertTrue("the preview shows what it showed", onMain(() -> preview.isPreviewReady()));
                assertEquals("resolved", sent("stop").await());
                assertEnded("its own stop", preview);
            } else {
                assertNothingStarted("without a preview");
            }
        }
    }

    /** @return "nothing", or what {@code handleCameraPermissionResult(null)} threw */
    private String whatTheCallbackThrowsWithoutACall() throws Exception {
        final Method callback = CameraPreview.class.getDeclaredMethod("handleCameraPermissionResult", PluginCall.class);
        callback.setAccessible(true);
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                callback.invoke(plugin, (Object) null);
            } catch (InvocationTargetException exception) {
                thrown.set(exception.getCause());
            } catch (Throwable problem) {
                thrown.set(problem);
            }
        });
        return thrown.get() == null ? "nothing" : String.valueOf(thrown.get());
    }

    /**
     * Has Capacitor pass an answer on for which it has no call saved, as it does for the launcher
     * of a permission request, and reads what it printed meanwhile: it prints the stack trace of
     * whatever the callback throws, and throws nothing itself.
     *
     * @return "nothing", or what was printed of a callback that threw
     */
    private String whatCapacitorPrintsOfTheCallbackWithoutACall() throws Exception {
        final Method trigger = Plugin.class.getDeclaredMethod("triggerPermissionCallback", Method.class, Map.class);
        trigger.setAccessible(true);
        final Method callback = CameraPreview.class.getDeclaredMethod("handleCameraPermissionResult", PluginCall.class);
        final Method savedFor = Bridge.class.getDeclaredMethod("getPermissionCall", String.class);
        savedFor.setAccessible(true);
        // The answer itself is the grant in both cases: Capacitor notes a denial in the preferences
        // of the app, and the callback reads the state of the permission, not this.
        final Map<String, Boolean> answer = new HashMap<>();
        answer.put(Manifest.permission.CAMERA, true);
        final ByteArrayOutputStream printed = new ByteArrayOutputStream();
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final AtomicReference<Object> saved = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            PrintStream err = System.err;
            System.setErr(new PrintStream(printed, true));
            try {
                saved.set(savedFor.invoke(bridge, "CameraPreview"));
                trigger.invoke(plugin, callback, answer);
            } catch (Throwable problem) {
                thrown.set(problem);
            } finally {
                System.setErr(err);
            }
        });
        assertNull("Capacitor has no call saved for a camera permission answer", saved.get());
        assertNull("Capacitor's own step threw nothing", thrown.get());
        String text = printed.toString();
        return text.contains("InvocationTargetException") || text.contains("handleCameraPermissionResult") ? brief(text.trim()) : "nothing";
    }

    // ------------------------------------------------------------------ helpers

    /** @return how much is in the longest video of this test, which begins with none */
    private long longestVideo() {
        long longest = 0L;
        File[] videos = onMain(() -> activity.getCacheDir().listFiles((directory, name) -> name.startsWith("videoTmp")));
        for (File video : videos != null ? videos : new File[0]) {
            longest = Math.max(longest, video.length());
        }
        return longest;
    }

    private void aPreviewStartsRecordsAndStops() throws Exception {
        Call start = call("start", startOptions());
        send(start);
        assertEquals("resolved", start.await());
        assertEquals("resolved {\"value\":true}", sent("isCameraStarted").await());
        assertEquals("the preview's view", childrenBefore + 1, (int) onMain(() -> parent.getChildCount()));
        assertEquals("resolved", sent("startRecordVideo").await());
        // How long an encoder takes to its first frame depends on the machine.
        waitUntil("the recorder has written its first frame", 8_000L, () -> longestVideo() > 0L);
        SystemClock.sleep(600L);
        String recorded = sent("stopRecordVideo").await();
        assertTrue(recorded, recorded.startsWith("resolved {\"videoFilePath\":"));
        String picture = sent("capture").await();
        assertTrue(picture.substring(0, Math.min(80, picture.length())), picture.startsWith("resolved {\"value\":"));
        assertEquals("resolved", sent("stop").await());
        assertNull(session());
        assertEquals(childrenBefore, (int) onMain(() -> parent.getChildCount()));
        assertEquals("the orientation is the activity's again", orientationBefore, (int) onMain(() -> activity.getRequestedOrientation()));
    }

    private void assertEnded(String label, final CameraXPreviewSession ended) {
        assertNull(label + ": the plugin has no session", session());
        assertFalse(label + ": it shows nothing", ended.isPreviewReady());
        assertNull(label + ": its container is out of the view", onMain(() -> ended.getContainer().getParent()));
        waitUntil(label + ": its still thread has ended", 5_000L, () -> stillThreads() == stillThreadsBefore);
    }

    /** What Capacitor does with the answer: it calls the plugin's callback, on the main thread, with the call it saved. */
    private void answerTheCameraPermission(final PluginCall saved) throws Exception {
        final Method callback = CameraPreview.class.getDeclaredMethod("handleCameraPermissionResult", PluginCall.class);
        callback.setAccessible(true);
        onMain(() -> callback.invoke(plugin, saved));
        onMain(() -> null);
    }

    private CameraXPreviewSession session() {
        try {
            Field field = CameraPreview.class.getDeclaredField("session");
            field.setAccessible(true);
            return (CameraXPreviewSession) field.get(plugin);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static int stillThreads() {
        int count = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (STILL_THREAD.equals(thread.getName())) {
                count++;
            }
        }
        return count;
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

    private void shell(String command) throws Exception {
        ParcelFileDescriptor output = instrumentation.getUiAutomation().executeShellCommand(command);
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(output)) {
            byte[] buffer = new byte[1024];
            while (in.read(buffer) >= 0) {
                // Drained, so that the command has finished before the test goes on.
            }
        }
    }
}
