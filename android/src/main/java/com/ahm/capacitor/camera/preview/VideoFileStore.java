package com.ahm.capacitor.camera.preview;

import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStat;
import java.io.File;
import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;

/**
 * Where recordings are written: {@code videoTmp.mp4}, {@code videoTmp_1.mp4},
 * {@code videoTmp_2.mp4}, ... in one directory of the app - its cache, as it always was.
 *
 * <p>The name is the first one that is free, which is the rule the plugin has always had. Free
 * means two things here:
 *
 * <ul>
 *   <li><b>No file has it.</b> The file is created in the same step that finds the name free, so
 *       two recordings can never be given the same one.
 *   <li><b>No recording has it.</b> The directory is a cache: the system, or the app, may remove a
 *       file at any time, also one whose recorder has not finished. Its name would look free then,
 *       and the late end of the first recording would reach the file of a second one. So a name is
 *       held, apart from the file, from {@link #reserve()} until its recording lets go of it. The
 *       names are held for the whole process, because a recorder can outlive the activity - and the
 *       controller - that started it.
 * </ul>
 *
 * <p>A file is deleted only when it is certainly the recording's own: the recording still holds
 * the name, and the file is the one it reserved, or the one its recorder finished. Anything else
 * is left where it is. A file too many in a cache directory does no harm; a video that was
 * already handed out and then disappears does.
 */
final class VideoFileStore implements RecordingController.Files {

    static final String BASE_NAME = "videoTmp";
    static final String EXTENSION = ".mp4";
    /** More names than this are not tried: a directory that refuses every one of them is not usable. */
    static final int MAX_NAMES = 100_000;
    /**
     * More names than this are not held. A name stays held only while its recording is under way,
     * waits to be collected or has a recorder that never reported its end; the oldest is let go.
     */
    static final int MAX_HELD = 64;

    /** Tells a file from another one that has the same path. */
    interface FileIdentity {
        /** @return equal values for the same file; null when there is no file, or when it cannot be told */
        Object of(File file);
    }

    /**
     * The device and the inode the path leads to. A file system may give the number of a deleted
     * file to a new one, so this alone would not prove that a file is still the same: it is asked
     * in addition to the held name, which keeps every other recording away from the path.
     */
    static final FileIdentity INODE = new FileIdentity() {
        @Override
        public Object of(File file) {
            try {
                StructStat stat = Os.stat(file.getPath());
                return stat == null ? null : stat.st_dev + ":" + stat.st_ino;
            } catch (ErrnoException missingOrUnreadable) {
                return null;
            }
        }
    };

    /** The names recordings of this process hold: path to holder, the oldest first. Guarded by itself. */
    private static final LinkedHashMap<String, Reserved> HELD = new LinkedHashMap<>();

    private final File directory;
    private final FileIdentity identity;

    VideoFileStore(File directory) {
        this(directory, INODE);
    }

    VideoFileStore(File directory, FileIdentity identity) {
        this.directory = directory;
        this.identity = identity;
    }

    /** @return the name tried at {@code index}: the plain one first, then the numbered ones from 1 */
    static String nameAt(int index) {
        return index == 0 ? BASE_NAME + EXTENSION : BASE_NAME + "_" + index + EXTENSION;
    }

    /** @return whether a recording of this process holds the name of {@code file} */
    static boolean isHeld(File file) {
        synchronized (HELD) {
            return HELD.containsKey(file.getAbsolutePath());
        }
    }

    @Override
    public RecordingController.Output reserve() throws IOException {
        if (directory == null) {
            throw new IOException("there is no directory for the video");
        }
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("the directory for the video cannot be created");
        }
        synchronized (HELD) {
            for (int index = 0; index < MAX_NAMES; index++) {
                File candidate = new File(directory, nameAt(index));
                if (HELD.containsKey(candidate.getAbsolutePath()) || !candidate.createNewFile()) {
                    continue;
                }
                Reserved reserved = new Reserved(candidate, identity);
                HELD.put(candidate.getAbsolutePath(), reserved);
                if (HELD.size() > MAX_HELD) {
                    Iterator<Reserved> oldest = HELD.values().iterator();
                    oldest.next();
                    oldest.remove();
                }
                return reserved;
            }
        }
        throw new IOException("no free name for the video");
    }

    /** One reserved file. It refers to nothing but the file, so holding its name holds no plugin. */
    private static final class Reserved implements RecordingController.Output {

        private final File file;
        private final FileIdentity identity;
        /** Which file is this recording's: the reserved one, later the one its recorder finished. */
        private Object own;
        private long finishedLength;

        Reserved(File file, FileIdentity identity) {
            this.file = file;
            this.identity = identity;
            this.own = identity.of(file);
        }

        @Override
        public File file() {
            return file;
        }

        @Override
        public boolean complete() {
            if (!RecordingResult.isUsable(file)) {
                return false;
            }
            // Asked again: when the reserved file was removed before the recorder opened its path,
            // the recorder has created another. No other recording can have, the name being held.
            own = identity.of(file);
            finishedLength = file.length();
            return true;
        }

        @Override
        public boolean isIntact() {
            Object now = identity.of(file);
            return RecordingResult.isUsable(file) && file.length() >= finishedLength && (own == null ? now == null : own.equals(now));
        }

        @Override
        public String discard() {
            boolean held = letGo();
            if (!file.exists()) {
                return "is gone already";
            }
            if (!held || own == null || !own.equals(identity.of(file))) {
                return "is left alone: it is not certain to be this recording's";
            }
            return file.delete() ? "is deleted" : "could not be deleted";
        }

        @Override
        public void release() {
            letGo();
        }

        /** @return whether the name was still held by this recording */
        private boolean letGo() {
            synchronized (HELD) {
                String path = file.getAbsolutePath();
                if (HELD.get(path) != this) {
                    return false;
                }
                HELD.remove(path);
                return true;
            }
        }
    }
}
