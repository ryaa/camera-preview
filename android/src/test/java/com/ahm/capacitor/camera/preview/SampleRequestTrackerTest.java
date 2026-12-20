package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.ahm.capacitor.camera.preview.SampleCallGate.Settlement;
import com.ahm.capacitor.camera.preview.SampleCallGate.Verdict;
import com.ahm.capacitor.camera.preview.SampleRequestTracker.Claim;
import com.ahm.capacitor.camera.preview.SampleRequestTracker.Expiry;
import com.ahm.capacitor.camera.preview.SampleRequestTracker.Request;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * Who owns a {@code captureSample()} request (SMP-U01 to SMP-U06, and the stream verdict of
 * BND-U03): the tracker of one analysis stream together with the gate of the session's one call.
 *
 * <p>A frame here is a counting fake: every frame handed to the tracker has to be closed exactly
 * once, whatever happens to it.
 */
public class SampleRequestTrackerTest {

    /** A frame that counts how often it was closed and what was copied out of it. */
    private static final class FakeFrame {

        final String content;
        final AtomicInteger closed = new AtomicInteger();
        final AtomicInteger copied = new AtomicInteger();

        FakeFrame(String content) {
            this.content = content;
        }
    }

    private long now = 1_000L;
    private final OperationDeadline.Clock clock = () -> now;
    private final SampleCallGate gate = new SampleCallGate(clock);
    private final List<String> rejections = new ArrayList<>();
    private final List<FakeFrame> frames = new ArrayList<>();

    private Request admit(SampleRequestTracker tracker) {
        Request request = gate.admit(true, true, true, 85, tracker, rejections::add);
        assertNotNull("admitted; rejections so far " + rejections, request);
        if (tracker != null) {
            tracker.admit(request);
        }
        return request;
    }

    private Claim<String> deliver(SampleRequestTracker tracker, String content) {
        final FakeFrame frame = new FakeFrame(content);
        frames.add(frame);
        return tracker.onFrame(now, frame.closed::incrementAndGet, () -> {
            frame.copied.incrementAndGet();
            return frame.content;
        });
    }

    private void assertEveryFrameClosedOnce() {
        for (FakeFrame frame : frames) {
            assertEquals("frame " + frame.content + " closed exactly once", 1, frame.closed.get());
        }
    }

    // ------------------------------------------------------------------ SMP-U01

    @Test
    public void oneRequestAndTwoFramesGiveOneResultAndTheSecondFrameIsClosed() {
        SampleRequestTracker tracker = new SampleRequestTracker();
        Request request = admit(tracker);

        Claim<String> first = deliver(tracker, "first");
        Claim<String> second = deliver(tracker, "second");

        assertNotNull(first);
        assertSame(request, first.request);
        assertEquals("first", first.copy);
        assertNull("the second frame finds nothing to claim", second);
        assertEquals("the idle frame was not copied", 0, frames.get(1).copied.get());
        assertEveryFrameClosedOnce();

        assertEquals(Verdict.RESOLVE, gate.onResult(request.token).verdict);
        assertEquals("a second result of the same request settles nothing", Verdict.IGNORED, gate.onResult(request.token).verdict);
        assertFalse(gate.isInFlight());
    }

    @Test
    public void aFrameThatArrivesBeforeAnyRequestIsClosedAndClaimsNothingLater() {
        SampleRequestTracker tracker = new SampleRequestTracker();

        assertNull(deliver(tracker, "idle"));
        Request request = admit(tracker);

        assertTrue("the request still waits: an earlier frame cannot serve it", tracker.isPending());
        Claim<String> claim = deliver(tracker, "after");
        assertSame(request, claim.request);
        assertEquals("after", claim.copy);
        assertEveryFrameClosedOnce();
    }

    @Test
    public void aSecondRequestIsRefusedWhileOneIsInFlightWithTheMessageOfTheBridge() {
        SampleRequestTracker tracker = new SampleRequestTracker();
        Request first = admit(tracker);

        Request second = gate.admit(true, true, true, 85, tracker, rejections::add);

        assertNull(second);
        assertEquals(1, rejections.size());
        assertEquals("A capture sample is already in progress", rejections.get(0));
        assertTrue("the first is untouched", gate.isActive(first));
        assertTrue(tracker.isPending());
    }

    @Test
    public void admissionNeedsACameraTheForegroundAndAReadyPreviewInThatOrder() {
        assertNull(gate.admit(false, false, false, 85, null, rejections::add));
        assertNull(gate.admit(true, false, false, 85, null, rejections::add));
        assertNull(gate.admit(true, false, true, 85, null, rejections::add));

        assertEquals(3, rejections.size());
        assertEquals(CaptureCoordinator.ERROR_NO_CAMERA, rejections.get(0));
        assertEquals(CaptureCoordinator.ERROR_NOT_RESUMED, rejections.get(1));
        assertEquals("the message Camera1 gave a sample on a preview that was not ready", "camera preview is not ready", rejections.get(2));
        assertFalse(gate.isInFlight());
    }

    // ------------------------------------------------------------------ SMP-U02

    @Test
    public void anAbortedRequestsLateCompletionIsDroppedAndTheNextRequestIsUnaffected() {
        SampleRequestTracker oldStream = new SampleRequestTracker();
        Request a = admit(oldStream);
        Claim<String> claimedForA = deliver(oldStream, "frame of A");
        assertSame(a, claimedForA.request);

        // A pause: the request is aborted while its frame is being processed; the generation ends.
        assertSame(a, gate.abort());
        assertNull(oldStream.retire());
        assertTrue(a.isCancelled());

        // After the resume: a new generation, a new stream, a new request.
        SampleRequestTracker newStream = new SampleRequestTracker();
        Request b = admit(newStream);
        assertTrue(b.token != a.token);

        // A's processing finishes late, in either way.
        assertEquals(Verdict.IGNORED, gate.onResult(a.token).verdict);
        assertEquals(Verdict.IGNORED, gate.onFailure(a.token, "failed to take snapshot: late").verdict);
        assertEquals(Verdict.IGNORED, gate.onDeadline(a).verdict);

        assertTrue("B is still in flight and still waits for a frame of its own stream", gate.isActive(b));
        assertTrue(newStream.isPending());
        assertNull("a late frame of the old stream is closed and claims nothing", deliver(oldStream, "late frame of the old stream"));
        assertTrue(newStream.isPending());

        Claim<String> claimedForB = deliver(newStream, "frame of B");
        assertSame(b, claimedForB.request);
        assertEquals("frame of B", claimedForB.copy);
        assertEquals(Verdict.RESOLVE, gate.onResult(b.token).verdict);
        assertEveryFrameClosedOnce();
    }

    @Test
    public void anAbortBeforeAnyFrameLeavesNothingPendingAndTheFrameThatFollowsIsOnlyClosed() {
        SampleRequestTracker tracker = new SampleRequestTracker();
        Request request = admit(tracker);

        assertSame(request, gate.abort());

        assertFalse(tracker.isPending());
        assertNull(deliver(tracker, "after the abort"));
        assertEquals(0, frames.get(0).copied.get());
        assertNull("nothing left to abort", gate.abort());
        assertEveryFrameClosedOnce();
    }

    @Test
    public void aFrameClaimedForARequestThatWasCancelledMeanwhileIsClosedWithoutBeingCopied() {
        SampleRequestTracker tracker = new SampleRequestTracker();
        Request request = admit(tracker);
        // The two halves of an abort, with the frame arriving in between: the request is marked
        // cancelled, and the frame takes it before the abort can withdraw it.
        request.cancel();

        Claim<String> claim = deliver(tracker, "raced");

        assertSame(request, claim.request);
        assertNull("nothing is copied for a request nobody waits for", claim.copy);
        assertNull(claim.failure);
        assertEquals(0, frames.get(0).copied.get());
        assertFalse("and the abort then finds that a frame had taken it", tracker.abort(request));
        assertEveryFrameClosedOnce();
    }

    // ------------------------------------------------------------------ SMP-U03

    @Test
    public void theAnalyzerIsInstalledOnceAndReleasedOnlyWhenTheStreamHasBeenIdleSince() {
        SampleRequestTracker tracker = new SampleRequestTracker();
        assertTrue("the first request installs it", tracker.claimAnalyzerInstall());
        Request first = admit(tracker);
        long afterFirst = tracker.activitySeq();
        assertFalse("it is installed already", tracker.claimAnalyzerInstall());

        assertFalse("not while the request waits for a frame", tracker.releaseIfIdle(afterFirst));
        deliver(tracker, "one");
        assertEquals(Verdict.RESOLVE, gate.onResult(first.token).verdict);

        // A second request inside the idle window: the release scheduled after the first is stale.
        Request second = admit(tracker);
        deliver(tracker, "two");
        assertEquals(Verdict.RESOLVE, gate.onResult(second.token).verdict);
        assertFalse("a release scheduled before a newer request does nothing", tracker.releaseIfIdle(afterFirst));
        assertTrue(tracker.isAnalyzerInstalled());

        assertTrue("the release scheduled after the last request clears it", tracker.releaseIfIdle(tracker.activitySeq()));
        assertFalse(tracker.isAnalyzerInstalled());
        assertFalse("once", tracker.releaseIfIdle(tracker.activitySeq()));

        assertTrue("the next request installs it again", tracker.claimAnalyzerInstall());
    }

    @Test
    public void aReleaseOfAGenerationThatHasEndedDoesNothing() {
        SampleRequestTracker tracker = new SampleRequestTracker();
        tracker.claimAnalyzerInstall();
        Request request = admit(tracker);
        deliver(tracker, "one");
        gate.onResult(request.token);
        long seq = tracker.activitySeq();

        tracker.retire();

        assertFalse("the generation's analyzer was cleared when it ended; this timer is stale", tracker.releaseIfIdle(seq));
        assertFalse("and nothing is installed on a stream that has ended", tracker.claimAnalyzerInstall());
        try {
            tracker.admit(new Request(99L, 85, now));
            fail("a request must not be admitted to a stream that has ended");
        } catch (IllegalStateException expected) {
            assertTrue(tracker.isRetired());
        }
    }

    @Test
    public void endingAGenerationCancelsTheRequestThatStillWaitedAndLaterFramesAreOnlyClosed() {
        SampleRequestTracker tracker = new SampleRequestTracker();
        Request request = admit(tracker);

        assertSame(request, tracker.retire());

        assertTrue(request.isCancelled());
        assertNull(deliver(tracker, "after the end"));
        assertEveryFrameClosedOnce();
    }

    // ------------------------------------------------------------------ SMP-U04

    @Test
    public void aDeadlineWithNoFrameClaimedRejectsOnceWithTheNoFrameMessage() {
        SampleRequestTracker tracker = new SampleRequestTracker();
        Request request = admit(tracker);
        assertEquals(1_000L + 2_000L, request.deadlineAtMs);

        now = request.deadlineAtMs - 1;
        assertEquals("not yet: a wake-up that fires early settles nothing", Verdict.IGNORED, gate.onDeadline(request).verdict);
        assertTrue(gate.isActive(request));

        now = request.deadlineAtMs;
        Settlement settlement = gate.onDeadline(request);

        assertEquals(Verdict.REJECT, settlement.verdict);
        assertEquals("captureSample did not receive a frame within 2000ms", settlement.message);
        assertEquals("this stream has never delivered a frame", Expiry.NO_FRAME_EVER, settlement.expiry);
        assertFalse(gate.isInFlight());
        assertEquals("once", Verdict.IGNORED, gate.onDeadline(request).verdict);

        // A frame that arrives afterwards is closed and settles nothing.
        assertNull(deliver(tracker, "too late"));
        assertEquals(0, frames.get(0).copied.get());
        assertEveryFrameClosedOnce();
        assertEquals(Verdict.IGNORED, gate.onResult(request.token).verdict);
    }

    // ------------------------------------------------------------------ SMP-U06

    @Test
    public void aDeadlineAfterAFrameWasClaimedRejectsWithTheDidNotCompleteMessageAndTheLateResultIsDropped() {
        SampleRequestTracker tracker = new SampleRequestTracker();
        Request request = admit(tracker);
        Claim<String> claim = deliver(tracker, "claimed in time");
        assertSame(request, claim.request);

        now = request.deadlineAtMs;
        Settlement settlement = gate.onDeadline(request);

        assertEquals(Verdict.REJECT, settlement.verdict);
        assertEquals("captureSample did not complete within 2000ms", settlement.message);
        assertEquals(Expiry.NOT_COMPLETED, settlement.expiry);
        assertTrue("the encoder may stop: nobody waits for this result", request.isCancelled());

        assertEquals("the result that arrives afterwards is dropped", Verdict.IGNORED, gate.onResult(request.token).verdict);
        assertEveryFrameClosedOnce();
    }

    @Test
    public void whicheverOfTheClaimAndTheExpiryComesFirstExactlyOneMessageResultsAndItSaysWhatHappened() {
        // The claim first.
        SampleRequestTracker claimFirst = new SampleRequestTracker();
        Request one = admit(claimFirst);
        assertNotNull(deliver(claimFirst, "frame"));
        now = one.deadlineAtMs;
        Settlement afterClaim = gate.onDeadline(one);
        assertEquals("captureSample did not complete within 2000ms", afterClaim.message);

        // The expiry first.
        SampleRequestTracker expiryFirst = new SampleRequestTracker();
        Request two = admit(expiryFirst);
        now = two.deadlineAtMs;
        Settlement beforeClaim = gate.onDeadline(two);
        assertEquals("captureSample did not receive a frame within 2000ms", beforeClaim.message);
        assertNull("the frame finds the request gone", deliver(expiryFirst, "frame"));

        assertEveryFrameClosedOnce();
    }

    @Test
    public void theClaimAndTheExpiryRacingOnTwoThreadsNeverBothTakeTheRequest() throws Exception {
        for (int round = 0; round < 2_000; round++) {
            final SampleRequestTracker tracker = new SampleRequestTracker();
            final Request request = new Request(round + 1L, 85, 0L);
            tracker.admit(request);
            final CountDownLatch go = new CountDownLatch(1);
            final AtomicInteger claims = new AtomicInteger();
            final AtomicInteger closes = new AtomicInteger();
            Thread sampleThread = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException interrupted) {
                    return;
                }
                if (tracker.onFrame(0L, closes::incrementAndGet, () -> "copy") != null) {
                    claims.incrementAndGet();
                }
            });
            sampleThread.start();
            go.countDown();
            Expiry expiry = tracker.expire(request);
            sampleThread.join(TimeUnit.SECONDS.toMillis(5));

            assertEquals(1, closes.get());
            if (expiry == Expiry.NOT_COMPLETED) {
                assertEquals("round " + round + ": the deadline says a frame was claimed, so one was", 1, claims.get());
            } else {
                assertEquals("round " + round + ": the deadline says no frame was claimed, so none was", 0, claims.get());
            }
        }
    }

    @Test
    public void aResultHandledAfterTheDeadlineDoesNotResolveAlthoughTheWakeUpHasNotRun() {
        SampleRequestTracker tracker = new SampleRequestTracker();
        Request request = admit(tracker);
        deliver(tracker, "frame");

        // The result reaches the main thread after the deadline, ahead of the timer in the queue.
        now = request.deadlineAtMs + 3;
        Settlement settlement = gate.onResult(request.token);

        assertEquals(Verdict.REJECT, settlement.verdict);
        assertEquals("captureSample did not complete within 2000ms", settlement.message);
        assertEquals("and the wake-up then finds nothing", Verdict.IGNORED, gate.onDeadline(request).verdict);
    }

    @Test
    public void aResultJustBeforeTheDeadlineResolvesAndTheWakeUpThenFindsNothing() {
        SampleRequestTracker tracker = new SampleRequestTracker();
        Request request = admit(tracker);
        deliver(tracker, "frame");

        now = request.deadlineAtMs - 1;
        assertEquals(Verdict.RESOLVE, gate.onResult(request.token).verdict);

        now = request.deadlineAtMs;
        assertEquals(Verdict.IGNORED, gate.onDeadline(request).verdict);
    }

    @Test
    public void theDeadlineOfAnEarlierRequestNeverSettlesALaterOne() {
        SampleRequestTracker tracker = new SampleRequestTracker();
        Request a = admit(tracker);
        deliver(tracker, "a");
        assertEquals(Verdict.RESOLVE, gate.onResult(a.token).verdict);

        now += 1_500L;
        Request b = admit(tracker);

        // A's wake-up was not cancelled in time and fires when A's deadline passes.
        now = a.deadlineAtMs;
        assertEquals(Verdict.IGNORED, gate.onDeadline(a).verdict);
        assertTrue(gate.isActive(b));
        assertTrue(tracker.isPending());
        assertEquals("B has its own deadline, measured from its own admission", a.deadlineAtMs + 1_500L, b.deadlineAtMs);
    }

    // ------------------------------------------------------------------ SMP-U05

    @Test
    public void everyPathClosesItsFrame() {
        SampleRequestTracker tracker = new SampleRequestTracker();

        // Nobody waits.
        assertNull(deliver(tracker, "idle"));

        // Claimed and copied.
        Request copied = admit(tracker);
        assertNotNull(deliver(tracker, "claimed"));
        gate.onResult(copied.token);

        // Claimed, and copying it fails.
        Request failing = admit(tracker);
        final FakeFrame broken = new FakeFrame("broken");
        frames.add(broken);
        Claim<String> failed = tracker.onFrame(now, broken.closed::incrementAndGet, () -> {
            throw new IllegalStateException("the buffer could not be read");
        });
        assertSame(failing, failed.request);
        assertNull(failed.copy);
        assertEquals("the buffer could not be read", failed.failure.getMessage());
        assertEquals(Verdict.REJECT, gate.onFailure(failing.token, "failed to take snapshot: IllegalStateException").verdict);

        // Claimed, and copying it runs out of memory.
        Request tooLarge = admit(tracker);
        final FakeFrame huge = new FakeFrame("huge");
        frames.add(huge);
        Claim<String> outOfMemory = tracker.onFrame(now, huge.closed::incrementAndGet, () -> {
            throw new OutOfMemoryError("test");
        });
        assertTrue(outOfMemory.failure instanceof OutOfMemoryError);
        gate.onFailure(tooLarge.token, "failed to take snapshot: OutOfMemoryError");

        // Claimed for a request that was cancelled.
        Request cancelled = admit(tracker);
        cancelled.cancel();
        assertNotNull(deliver(tracker, "for a cancelled request"));
        gate.abort();

        // After the deadline.
        Request expired = admit(tracker);
        now = expired.deadlineAtMs;
        gate.onDeadline(expired);
        assertNull(deliver(tracker, "after the deadline"));

        // After the generation has ended.
        tracker.retire();
        assertNull(deliver(tracker, "after the end"));

        assertEquals(7, frames.size());
        assertEveryFrameClosedOnce();
    }

    // ------------------------------------------------------------------ BND-U03: is the stream dead, or stalled?

    @Test
    public void aDeadlineOnAStreamThatNeverDeliveredAFrameSaysSoAndOneThatHasDeliveredBeforeDoesNot() {
        // Never a frame: the verdict the session answers by binding the reduced set.
        SampleRequestTracker dead = new SampleRequestTracker();
        Request first = admit(dead);
        now = first.deadlineAtMs;
        Settlement never = gate.onDeadline(first);
        assertEquals(Expiry.NO_FRAME_EVER, never.expiry);
        assertEquals("captureSample did not receive a frame within 2000ms", never.message);
        assertFalse(dead.hasSeenFrame());

        // A stream that worked and then stalled: the same message, and no such verdict.
        SampleRequestTracker stalled = new SampleRequestTracker();
        Request served = admit(stalled);
        deliver(stalled, "a frame");
        assertEquals(Verdict.RESOLVE, gate.onResult(served.token).verdict);
        Request waiting = admit(stalled);
        now = waiting.deadlineAtMs;
        Settlement later = gate.onDeadline(waiting);
        assertEquals(Expiry.NO_FRAME, later.expiry);
        assertEquals("captureSample did not receive a frame within 2000ms", later.message);

        // An idle frame counts as well: the stream is alive although nobody claimed that frame.
        SampleRequestTracker idleOnly = new SampleRequestTracker();
        deliver(idleOnly, "idle");
        Request afterIdle = admit(idleOnly);
        now = afterIdle.deadlineAtMs;
        assertEquals(Expiry.NO_FRAME, gate.onDeadline(afterIdle).expiry);

        // A slow encode is neither: a frame was claimed.
        SampleRequestTracker slow = new SampleRequestTracker();
        Request encoding = admit(slow);
        deliver(slow, "claimed");
        now = encoding.deadlineAtMs;
        assertEquals(Expiry.NOT_COMPLETED, gate.onDeadline(encoding).expiry);
    }

    // ------------------------------------------------------------------ the deadline is a point in time for a frame too

    /**
     * The main thread is busy when the deadline passes, so the deadline's wake-up runs late; a
     * frame arrives in between. Just before the deadline it is in time and is claimed. At the
     * deadline, and after it, it is not: it is closed without being copied, the call is rejected
     * for not having received a frame, and a stream whose first frame this was has still never
     * delivered one in time.
     */
    @Test
    public void aFrameThatArrivesBeforeADelayedWakeUpIsJudgedByItsOwnArrivalTime() {
        // Just before the deadline: claimed and copied; what is late then is the result.
        SampleRequestTracker inTime = new SampleRequestTracker();
        Request first = admit(inTime);
        now = first.deadlineAtMs - 1;
        Claim<String> claim = deliver(inTime, "one millisecond early");
        assertNotNull(claim);
        assertSame(first, claim.request);
        assertEquals("one millisecond early", claim.copy);
        now = first.deadlineAtMs + 10;
        Settlement late = gate.onResult(first.token);
        assertEquals("captureSample did not complete within 2000ms", late.message);
        assertEquals(Expiry.NOT_COMPLETED, late.expiry);
        assertEquals("once", Verdict.IGNORED, gate.onDeadline(first).verdict);

        // Exactly at the deadline, and after it: the wake-up has not run, the frame comes first.
        for (long lateBy : new long[] { 0L, 1L, 10L, 500L }) {
            SampleRequestTracker tracker = new SampleRequestTracker();
            Request request = admit(tracker);
            now = request.deadlineAtMs + lateBy;
            assertTrue(request.isPastDeadline(now));
            int before = frames.size();
            assertNull("late by " + lateBy + " ms: not claimed", deliver(tracker, "late by " + lateBy));
            assertEquals("late by " + lateBy + " ms: not copied", 0, frames.get(before).copied.get());
            assertEquals("late by " + lateBy + " ms: closed", 1, frames.get(before).closed.get());
            assertTrue("the request still waits for its deadline to be handled", tracker.isPending());
            assertTrue(gate.isActive(request));

            now = request.deadlineAtMs + lateBy + 20;
            Settlement settlement = gate.onDeadline(request);
            assertEquals("late by " + lateBy + " ms", Verdict.REJECT, settlement.verdict);
            assertEquals("late by " + lateBy + " ms", "captureSample did not receive a frame within 2000ms", settlement.message);
            assertEquals("late by " + lateBy + " ms: no frame came in time on this stream", Expiry.NO_FRAME_EVER, settlement.expiry);
            assertTrue(request.isCancelled());
            assertFalse(tracker.isPending());
            assertEquals("once", Verdict.IGNORED, gate.onDeadline(request).verdict);
            assertEquals("a result for it, should one come, is dropped", Verdict.IGNORED, gate.onResult(request.token).verdict);
            assertTrue("the stream has delivered a frame by now", tracker.hasSeenFrame());
        }
        assertEveryFrameClosedOnce();
    }

    @Test
    public void aLateFrameAndThenALateResultHandlerGiveTheNoFrameMessageToo() {
        // What handles the deadline can be the wake-up or a result; here nothing was encoded, but
        // a failure reported for the request after its deadline must find the same answer.
        SampleRequestTracker tracker = new SampleRequestTracker();
        Request request = admit(tracker);
        now = request.deadlineAtMs;
        assertNull(deliver(tracker, "at the deadline"));
        now = request.deadlineAtMs + 5;
        Settlement settlement = gate.onFailure(request.token, "anything");
        assertEquals("captureSample did not receive a frame within 2000ms", settlement.message);
        assertEquals(Expiry.NO_FRAME_EVER, settlement.expiry);
        assertEveryFrameClosedOnce();
    }

    @Test
    public void aLateFrameOnAStreamThatDeliveredBeforeIsAStallAndNeverTheDeadStreamVerdict() {
        // A frame nobody waited for, then a request whose only frame comes too late.
        SampleRequestTracker idleBefore = new SampleRequestTracker();
        deliver(idleBefore, "idle, before the request");
        Request afterIdle = admit(idleBefore);
        now = afterIdle.deadlineAtMs + 3;
        assertNull(deliver(idleBefore, "late"));
        now = afterIdle.deadlineAtMs + 30;
        Settlement stalled = gate.onDeadline(afterIdle);
        assertEquals("captureSample did not receive a frame within 2000ms", stalled.message);
        assertEquals("this stream has delivered before: it stalled", Expiry.NO_FRAME, stalled.expiry);

        // A served request, then one whose only frame comes too late.
        SampleRequestTracker servedBefore = new SampleRequestTracker();
        Request served = admit(servedBefore);
        assertNotNull(deliver(servedBefore, "served"));
        assertEquals(Verdict.RESOLVE, gate.onResult(served.token).verdict);
        Request waiting = admit(servedBefore);
        now = waiting.deadlineAtMs;
        assertNull(deliver(servedBefore, "late"));
        assertEquals(Expiry.NO_FRAME, gate.onDeadline(waiting).expiry);
        assertEveryFrameClosedOnce();
    }

    @Test
    public void theWakeUpFirstAndThenALateFrameLeavesTheNextRequestUntouchedAndServedAtOnce() {
        SampleRequestTracker tracker = new SampleRequestTracker();
        Request expired = admit(tracker);
        now = expired.deadlineAtMs;
        assertEquals(Expiry.NO_FRAME_EVER, gate.onDeadline(expired).expiry);
        // The next call is admitted in the same turn; the frame that was too late for the first
        // arrives now and is in time for this one.
        Request next = admit(tracker);
        Claim<String> claim = deliver(tracker, "first frame of the stream");
        assertNotNull(claim);
        assertSame(next, claim.request);
        assertEquals(1, frames.get(0).copied.get());
        assertEquals(Verdict.RESOLVE, gate.onResult(next.token).verdict);
        assertEquals("the expired request stays settled", Verdict.IGNORED, gate.onResult(expired.token).verdict);

        // And the other order: the late frame first, the wake-up second, the next call third.
        SampleRequestTracker other = new SampleRequestTracker();
        Request one = admit(other);
        now = one.deadlineAtMs + 1;
        assertNull(deliver(other, "late for one"));
        assertEquals(Expiry.NO_FRAME_EVER, gate.onDeadline(one).expiry);
        Request two = admit(other);
        assertNotNull("the next frame serves the next call", deliver(other, "for two"));
        assertEquals(Verdict.RESOLVE, gate.onResult(two.token).verdict);
        // A third call on the same stream that then gets nothing: the stream has delivered in time
        // meanwhile, so this is a stall.
        Request three = admit(other);
        now = three.deadlineAtMs;
        assertEquals(Expiry.NO_FRAME, gate.onDeadline(three).expiry);
        assertEveryFrameClosedOnce();
    }

    @Test
    public void aLateFrameOfAGenerationThatHasEndedIsOnlyClosed() {
        SampleRequestTracker ended = new SampleRequestTracker();
        Request request = admit(ended);
        assertSame(request, gate.abort());
        ended.retire();
        now = request.deadlineAtMs + 100;
        assertNull(deliver(ended, "stale and late"));
        assertEquals(0, frames.get(0).copied.get());
        assertEquals(Verdict.IGNORED, gate.onDeadline(request).verdict);
        assertEveryFrameClosedOnce();
    }

    @Test
    public void aLateFrameRacingTheWakeUpOnTwoThreadsIsNeverClaimedAndNeverChangesTheVerdict() throws Exception {
        for (int round = 0; round < 2_000; round++) {
            final SampleRequestTracker tracker = new SampleRequestTracker();
            final Request request = new Request(round + 1L, 85, 0L);
            tracker.admit(request);
            final CountDownLatch go = new CountDownLatch(1);
            final AtomicInteger claims = new AtomicInteger();
            final AtomicInteger copies = new AtomicInteger();
            final AtomicInteger closes = new AtomicInteger();
            Thread sampleThread = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException interrupted) {
                    return;
                }
                // At the deadline exactly: too late.
                if (
                    tracker.onFrame(request.deadlineAtMs, closes::incrementAndGet, () -> {
                        copies.incrementAndGet();
                        return "copy";
                    }) !=
                    null
                ) {
                    claims.incrementAndGet();
                }
            });
            sampleThread.start();
            go.countDown();
            Expiry expiry = tracker.expire(request);
            sampleThread.join(TimeUnit.SECONDS.toMillis(5));

            assertEquals("round " + round, 1, closes.get());
            assertEquals("round " + round + ": never claimed", 0, claims.get());
            assertEquals("round " + round + ": never copied", 0, copies.get());
            assertEquals("round " + round + ": whichever ran first", Expiry.NO_FRAME_EVER, expiry);
        }
    }

    // ------------------------------------------------------------------ the sample taken from the preview view

    @Test
    public void aRequestServedFromThePreviewViewCanOnlyBeLateNeverWithoutAFrame() {
        Request request = admit(null);

        now = request.deadlineAtMs;
        Settlement settlement = gate.onDeadline(request);

        assertEquals("captureSample did not complete within 2000ms", settlement.message);
        assertEquals(Expiry.NOT_COMPLETED, settlement.expiry);
        assertTrue(request.isCancelled());
        assertEquals(Verdict.IGNORED, gate.onResult(request.token).verdict);
    }

    @Test
    public void aFailureBeforeAnyFrameWithdrawsTheRequestFromItsStream() {
        SampleRequestTracker tracker = new SampleRequestTracker();
        Request request = admit(tracker);

        Settlement settlement = gate.onFailure(request.token, "failed to start the snapshot: IllegalStateException");

        assertEquals(Verdict.REJECT, settlement.verdict);
        assertEquals("failed to start the snapshot: IllegalStateException", settlement.message);
        assertNull("it was not a deadline", settlement.expiry);
        assertFalse("nothing stays pending for a call that is settled", tracker.isPending());
        assertNull(deliver(tracker, "afterwards"));
        Request next = admit(tracker);
        assertNotNull(deliver(tracker, "for the next"));
        assertEquals(Verdict.RESOLVE, gate.onResult(next.token).verdict);
        assertEveryFrameClosedOnce();
    }
}
