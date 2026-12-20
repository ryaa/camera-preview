package com.ahm.capacitor.camera.preview;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Framework-free owner of one picture on its way from the thread that copied it to the thread that
 * is to work on it.
 *
 * <p>A sample that is taken from the preview view is copied on the main thread and encoded on the
 * sample thread. Between the two the copy waits in that thread's queue - a full-screen picture of
 * some thirteen megabytes - and it waits for as long as the thread is busy. A call that is settled
 * meanwhile, by its deadline or by anything that ends it, has no use for its copy, and the next call
 * brings another one. So the copy has exactly one owner at any time, and whoever settles the call can
 * give it up without waiting for the sample thread:
 *
 * <ul>
 *   <li>Until the sample thread {@linkplain #take takes} it, the picture belongs to the hand-off.
 *       {@link #release} disposes of it at once, on whatever thread, however long the sample thread
 *       stays busy with something else.
 *   <li>Once taken, it belongs to the sample thread alone, which disposes of it when it has
 *       finished ({@link #done}). A release that comes then does nothing: a picture is never
 *       disposed of under the code that is reading it.
 *   <li>Taking and releasing are one atomic exchange of the same reference, so exactly one of them
 *       gets the picture and it is disposed of exactly once.
 * </ul>
 *
 * <p>A {@link Ledger} counts the pictures that are owned by somebody. With one call in flight per
 * session, and every settled call releasing its copy, a sample thread that never comes back holds
 * the one picture it was working on, and one more waits at most.
 */
final class PictureHandoff<P> {

    /** Gives a picture's memory back. */
    interface Disposer<P> {
        void dispose(P picture);
    }

    /** How many pictures are owned - handed over and not yet disposed of - and how many were at most. */
    static final class Ledger {

        private final AtomicInteger owned = new AtomicInteger();
        private final AtomicInteger mostAtOnce = new AtomicInteger();
        private final AtomicInteger everOwned = new AtomicInteger();

        private void added() {
            everOwned.incrementAndGet();
            int now = owned.incrementAndGet();
            int most;
            do {
                most = mostAtOnce.get();
            } while (now > most && !mostAtOnce.compareAndSet(most, now));
        }

        private void disposed() {
            owned.decrementAndGet();
        }

        /** @return the pictures owned now: waiting for the sample thread, or being worked on by it */
        int owned() {
            return owned.get();
        }

        /** @return the largest number that were ever owned at the same time */
        int mostOwnedAtOnce() {
            return mostAtOnce.get();
        }

        /** @return how many pictures were handed over in all */
        int everOwned() {
            return everOwned.get();
        }
    }

    private final AtomicReference<P> waiting;
    private final Disposer<P> disposer;
    private final Ledger ledger;

    PictureHandoff(P picture, Disposer<P> disposer, Ledger ledger) {
        if (picture == null) {
            throw new IllegalArgumentException("no picture");
        }
        this.waiting = new AtomicReference<>(picture);
        this.disposer = disposer;
        this.ledger = ledger;
        ledger.added();
    }

    /**
     * The sample thread starts to work on the picture.
     *
     * @return the picture, which is now the caller's to finish with {@link #done}; null when it
     *         was released before, in which case there is nothing to do
     */
    P take() {
        return waiting.getAndSet(null);
    }

    /** The sample thread has finished with the picture it took, whatever came of it. */
    void done(P taken) {
        if (taken != null) {
            dispose(taken);
        }
    }

    /**
     * Nobody will use the picture: its call was settled, or its generation ended, or it could not
     * be queued.
     *
     * @return true when the picture was still waiting and has been disposed of by this call; false
     *         when the sample thread has taken it - it disposes of it itself - or it was released
     *         before
     */
    boolean release() {
        P picture = waiting.getAndSet(null);
        if (picture == null) {
            return false;
        }
        dispose(picture);
        return true;
    }

    /** @return true while the picture waits for the sample thread */
    boolean isWaiting() {
        return waiting.get() != null;
    }

    private void dispose(P picture) {
        try {
            disposer.dispose(picture);
        } finally {
            ledger.disposed();
        }
    }
}
