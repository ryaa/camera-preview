package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/**
 * Who owns the copy of the preview view that a sample is encoded from, between the thread that made
 * it and the thread that encodes it. A picture here is a counting fake: it must be disposed of
 * exactly once, and never while the thread that took it is still using it.
 */
public class PictureHandoffTest {

    private static final class FakePicture {

        final String name;
        final AtomicInteger disposed = new AtomicInteger();
        volatile boolean inUse;
        volatile boolean disposedWhileInUse;

        FakePicture(String name) {
            this.name = name;
        }

        void dispose() {
            if (inUse) {
                disposedWhileInUse = true;
            }
            disposed.incrementAndGet();
        }
    }

    private final PictureHandoff.Ledger ledger = new PictureHandoff.Ledger();

    private PictureHandoff<FakePicture> handOver(FakePicture picture) {
        return new PictureHandoff<>(picture, FakePicture::dispose, ledger);
    }

    @Test
    public void aPictureThatWasTakenIsDisposedOfByTheOneWhoTookItAndByNobodyElse() {
        FakePicture picture = new FakePicture("a");
        PictureHandoff<FakePicture> handoff = handOver(picture);
        assertEquals(1, ledger.owned());
        assertTrue(handoff.isWaiting());

        FakePicture taken = handoff.take();
        assertSame(picture, taken);
        assertFalse(handoff.isWaiting());
        taken.inUse = true;
        assertFalse("a release after the take leaves the picture to the one who works on it", handoff.release());
        assertEquals(0, picture.disposed.get());
        assertEquals("still owned: it is being worked on", 1, ledger.owned());
        assertNull("it can be taken once", handoff.take());

        taken.inUse = false;
        handoff.done(taken);
        assertEquals(1, picture.disposed.get());
        assertFalse(picture.disposedWhileInUse);
        assertEquals(0, ledger.owned());
        assertFalse(handoff.release());
        handoff.done(null);
        assertEquals("once", 1, picture.disposed.get());
    }

    @Test
    public void aPictureThatWasReleasedWhileItWaitedIsDisposedOfAtOnceAndIsNotThereToTake() {
        FakePicture picture = new FakePicture("b");
        PictureHandoff<FakePicture> handoff = handOver(picture);

        assertTrue(handoff.release());
        assertEquals("at once, by the release itself", 1, picture.disposed.get());
        assertEquals(0, ledger.owned());
        assertFalse(handoff.isWaiting());

        assertNull("the thread that comes for it later finds nothing to do", handoff.take());
        assertFalse("a second release does nothing", handoff.release());
        assertEquals(1, picture.disposed.get());
        assertEquals(1, ledger.everOwned());
    }

    @Test
    public void takingAndReleasingOnTwoThreadsNeverBothGetThePictureAndItIsDisposedOfOnce() throws Exception {
        for (int round = 0; round < 2_000; round++) {
            final FakePicture picture = new FakePicture("r" + round);
            final PictureHandoff<FakePicture> handoff = handOver(picture);
            final CountDownLatch go = new CountDownLatch(1);
            final AtomicInteger taken = new AtomicInteger();
            Thread worker = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException interrupted) {
                    return;
                }
                FakePicture mine = handoff.take();
                if (mine != null) {
                    taken.incrementAndGet();
                    mine.inUse = true;
                    Thread.yield();
                    mine.inUse = false;
                    handoff.done(mine);
                }
            });
            worker.start();
            go.countDown();
            boolean released = handoff.release();
            worker.join(TimeUnit.SECONDS.toMillis(5));

            assertEquals("round " + round + ": exactly one of the two got it", 1, taken.get() + (released ? 1 : 0));
            assertEquals("round " + round + ": disposed of once", 1, picture.disposed.get());
            assertFalse("round " + round + ": never under the thread that was using it", picture.disposedWhileInUse);
        }
        assertEquals(0, ledger.owned());
        assertEquals(2_000, ledger.everOwned());
    }

    /**
     * The sample thread is stuck in an encode. Call after call copies the view, waits, and is
     * settled by its deadline. Each settled call gives its copy up: what is owned never exceeds the
     * picture under the encoder and the one that waits, and falls back to one after every timeout.
     */
    @Test
    public void aSampleThreadThatDoesNotComeBackHoldsOnePictureHoweverManyCallsFollow() throws Exception {
        final ThreadPoolExecutor sampleThread = new ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<Runnable>()
        );
        final CountDownLatch encoding = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final List<FakePicture> pictures = new ArrayList<>();
        final AtomicInteger encoded = new AtomicInteger();

        // The first call: its picture reaches the encoder, which then does not return.
        FakePicture first = new FakePicture("first");
        pictures.add(first);
        final PictureHandoff<FakePicture> firstHandoff = handOver(first);
        sampleThread.execute(() -> {
            FakePicture mine = firstHandoff.take();
            if (mine == null) {
                return;
            }
            mine.inUse = true;
            encoding.countDown();
            try {
                finish.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            encoded.incrementAndGet();
            mine.inUse = false;
            firstHandoff.done(mine);
        });
        assertTrue(encoding.await(5, TimeUnit.SECONDS));
        // Its deadline: the picture is under the encoder and stays there.
        assertFalse(firstHandoff.release());
        assertEquals(1, ledger.owned());
        assertEquals(0, first.disposed.get());

        // Twenty more calls while the thread is stuck.
        for (int call = 0; call < 20; call++) {
            FakePicture picture = new FakePicture("retry " + call);
            pictures.add(picture);
            final PictureHandoff<FakePicture> handoff = handOver(picture);
            Runnable encode = () -> {
                FakePicture mine = handoff.take();
                if (mine != null) {
                    encoded.incrementAndGet();
                    handoff.done(mine);
                }
            };
            sampleThread.execute(encode);
            assertEquals("call " + call + ": the one being encoded and the one that waits", 2, ledger.owned());
            // The call's deadline.
            assertTrue("call " + call + ": given up while the thread is still stuck", handoff.release());
            sampleThread.remove(encode);
            assertEquals("call " + call + ": disposed of at once", 1, picture.disposed.get());
            assertEquals("call " + call, 1, ledger.owned());
            assertEquals("call " + call + ": nothing piles up in the queue either", 0, sampleThread.getQueue().size());
        }
        assertEquals("never more than two", 2, ledger.mostOwnedAtOnce());

        // The thread comes back: its own picture is disposed of by it, and a new call is served.
        finish.countDown();
        FakePicture last = new FakePicture("after");
        pictures.add(last);
        final PictureHandoff<FakePicture> lastHandoff = handOver(last);
        final CountDownLatch served = new CountDownLatch(1);
        sampleThread.execute(() -> {
            FakePicture mine = lastHandoff.take();
            if (mine != null) {
                encoded.incrementAndGet();
                lastHandoff.done(mine);
            }
            served.countDown();
        });
        assertTrue(served.await(5, TimeUnit.SECONDS));
        sampleThread.shutdown();
        assertTrue(sampleThread.awaitTermination(5, TimeUnit.SECONDS));

        assertEquals("the stuck one and the one after it; none of the twenty", 2, encoded.get());
        assertEquals(0, ledger.owned());
        assertEquals(22, ledger.everOwned());
        for (FakePicture picture : pictures) {
            assertEquals(picture.name + " disposed of exactly once", 1, picture.disposed.get());
            assertFalse(picture.name + " never under its encoder", picture.disposedWhileInUse);
        }
    }

    @Test
    public void aGenerationThatEndsGivesUpThePictureThatStillWaitsAndAThreadThatWasShutDownRefusesNewWork() {
        ThreadPoolExecutor sampleThread = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<Runnable>());
        sampleThread.shutdown();
        FakePicture picture = new FakePicture("refused");
        PictureHandoff<FakePicture> handoff = handOver(picture);
        boolean refused = false;
        try {
            sampleThread.execute(() -> handoff.done(handoff.take()));
        } catch (RuntimeException rejected) {
            refused = true;
            assertTrue(handoff.release());
        }
        assertTrue(refused);
        assertEquals(1, picture.disposed.get());
        assertEquals(0, ledger.owned());
    }

    @Test(expected = IllegalArgumentException.class)
    public void thereIsNoHandOffWithoutAPicture() {
        handOver(null);
    }
}
