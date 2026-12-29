package com.ahm.capacitor.camera.preview;

import java.io.File;
import java.io.IOException;

/**
 * The one file a capture's processing may own, and the rules by which that ownership ends.
 *
 * <p>A file name is reserved by creating the file, and only if no file of that name exists; so a
 * picture that was returned earlier is never written over. From then on this object owns the file
 * until exactly one of two things happens:
 *
 * <ul>
 *   <li>the result is delivered and the file becomes the caller's ({@link #handOver()}) - or the
 *       file turns out to have been changed by somebody else, and is nobody's here any more - or
 *   <li>the file is removed ({@link #cancel()}, {@link #stopIfCancelled()}, {@link #endWork()},
 *       {@link #remove()}).
 * </ul>
 *
 * <p>After either, nothing is owned, and every later call - a second cancellation, a late clean-up
 * from a callback that was already on its way - touches nothing. That matters because a name is
 * free again once its file is gone, and another capture may have taken it.
 *
 * <p>Cancelling is not the same as giving the name up. While the thread that does the work may be
 * writing ({@link #beginWork()} … {@link #endWork()}), a cancellation only leaves a mark: the file
 * stays, and with it the name stays taken, because a name released under a writer could be
 * reserved by another capture and then written over by this one. The working thread removes the
 * file itself, at a moment it is not writing: at its next step, or when it finishes.
 *
 * <p>All methods may be called from any thread.
 */
final class PictureFile {

    /** Where file ids come from; a test hands out chosen ones. */
    interface Ids {
        String next(int length);
    }

    static final String CANCELLED = "the capture was aborted";
    static final String NO_FREE_NAME = "no free picture file name was found";

    private final VideoFileStore.FileIdentity identity;
    private File file;
    private boolean cancelled;
    private boolean working;
    /** What {@link #complete()} noted: how long the finished file is, and which one; null when that cannot be told. */
    private long finishedLength;
    private Object finishedFile;

    PictureFile() {
        this(VideoFileStore.INODE);
    }

    PictureFile(VideoFileStore.FileIdentity identity) {
        this.identity = identity;
    }

    /** The working thread starts: from now until {@link #endWork()} it may write to the file. */
    synchronized void beginWork() {
        working = true;
    }

    /**
     * The working thread has finished and writes nothing more. A cancellation that arrived after
     * its last step is honoured here.
     */
    synchronized void endWork() {
        working = false;
        if (cancelled) {
            relinquish();
        }
    }

    /**
     * Reserves a new name: the file is created here, and only if no file of that name exists. A
     * name that is taken - by a picture returned earlier, or by another capture that is still
     * writing - is never touched; another id is tried.
     *
     * @throws IOException when the capture was cancelled, the directory cannot be used, or no free
     *         name was found in {@code attempts} tries
     */
    File reserve(File directory, String prefix, int idLength, String suffix, Ids ids, int attempts) throws IOException {
        stopIfCancelled();
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("the cache directory is not available");
        }
        for (int attempt = 0; attempt < attempts; attempt++) {
            File candidate = new File(directory, prefix + ids.next(idLength) + suffix);
            if (candidate.createNewFile()) {
                synchronized (this) {
                    file = candidate;
                }
                stopIfCancelled();
                return candidate;
            }
        }
        throw new IOException(NO_FREE_NAME);
    }

    /**
     * Called by the working thread between its steps. When the capture was cancelled meanwhile,
     * the file is removed here - by the thread that was writing it - and the work ends.
     */
    void stopIfCancelled() throws IOException {
        synchronized (this) {
            if (!cancelled) {
                return;
            }
            relinquish();
        }
        throw new IOException(CANCELLED);
    }

    /**
     * Nobody will receive the result. If no thread is working, the file is removed now; if one is,
     * the file and its name are left to that thread (see the class comment).
     */
    synchronized void cancel() {
        cancelled = true;
        if (!working) {
            relinquish();
        }
    }

    /**
     * The working thread has written everything the picture consists of, its metadata included:
     * notes what the file is now, for {@link #handOver()}.
     */
    synchronized void complete() {
        if (file != null) {
            finishedLength = file.length();
            finishedFile = identity.of(file);
        }
    }

    /**
     * The result is being delivered: the file is the caller's now and is not touched again. It has
     * lain in a directory that the system and the app may clean up, so it is compared with what
     * {@link #complete()} noted. Whatever differs from that is not deleted: a file of the same name
     * may be somebody else's, and a file system can give it the number of the one that is gone.
     *
     * @return whether the file is there as it was finished; false when it is missing, empty, of
     *         another length or another file, or when no finished file was owned
     */
    synchronized boolean handOver() {
        File delivered = file;
        file = null;
        return (
            delivered != null &&
            finishedLength > 0L &&
            delivered.length() == finishedLength &&
            (finishedFile == null || finishedFile.equals(identity.of(delivered)))
        );
    }

    /** The working thread is done with a file that was never meant to stay (a temporary one). */
    synchronized void remove() {
        relinquish();
    }

    /** @return the file that is owned now, while it exists; otherwise null */
    synchronized File owned() {
        return file != null && file.exists() ? file : null;
    }

    synchronized boolean isCancelled() {
        return cancelled;
    }

    private void relinquish() {
        File owned = file;
        file = null;
        if (owned != null && owned.exists() && !owned.delete()) {
            // Nothing more can be done here; the name is recognisable, and a temporary file is
            // removed at the next start.
            owned.deleteOnExit();
        }
    }
}
