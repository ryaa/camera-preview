package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The names of recordings: the rule the plugin has always had - the first of {@code videoTmp.mp4},
 * {@code videoTmp_1.mp4}, ... that is free - and what is new about taking one: it is taken by
 * creating the file, so nothing that exists is written over, and held until its recording lets go
 * of it, so no two recordings share a name even when a file is removed under its recorder. And
 * what is deleted: only what is certainly the recording's own.
 */
public class VideoFileStoreTest {

    /** What Android is asked for through {@code stat()} is asked here through the file key. */
    static final VideoFileStore.FileIdentity FILE_KEY = new VideoFileStore.FileIdentity() {
        @Override
        public Object of(File file) {
            try {
                return Files.readAttributes(file.toPath(), BasicFileAttributes.class).fileKey();
            } catch (IOException missing) {
                return null;
            }
        }
    };

    /**
     * An identity a test decides about: whether a file system gives the number of a deleted file
     * to the next one is not something a test may depend on.
     */
    private static final class FakeIdentity implements VideoFileStore.FileIdentity {

        Object value = "first";

        @Override
        public Object of(File file) {
            return file.exists() ? value : null;
        }
    }

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static void write(File file, int bytes) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(new byte[bytes]);
        }
    }

    @Test
    public void theNamesAreTheOldOnes_inTheOldOrder() throws IOException {
        VideoFileStore store = new VideoFileStore(folder.getRoot(), FILE_KEY);
        assertEquals("videoTmp.mp4", store.reserve().file().getName());
        assertEquals("videoTmp_1.mp4", store.reserve().file().getName());
        assertEquals("videoTmp_2.mp4", store.reserve().file().getName());
        assertEquals("videoTmp.mp4", VideoFileStore.nameAt(0));
        assertEquals("videoTmp_10.mp4", VideoFileStore.nameAt(10));
    }

    @Test
    public void aReservedNameIsAnEmptyFileInTheDirectory_withAnAbsolutePath() throws IOException {
        File reserved = new VideoFileStore(folder.getRoot(), FILE_KEY).reserve().file();
        assertTrue(reserved.isFile());
        assertEquals(0L, reserved.length());
        assertTrue(reserved.isAbsolute());
        assertEquals(folder.getRoot(), reserved.getParentFile());
    }

    @Test
    public void aFileThatExistsIsNeverGivenOutAgain_norWrittenOver() throws IOException {
        File earlier = new File(folder.getRoot(), "videoTmp.mp4");
        byte[] content = { 1, 2, 3, 4 };
        try (FileOutputStream out = new FileOutputStream(earlier)) {
            out.write(content);
        }
        VideoFileStore store = new VideoFileStore(folder.getRoot(), FILE_KEY);
        assertEquals("videoTmp_1.mp4", store.reserve().file().getName());
        assertArrayEquals("the earlier video is untouched", content, Files.readAllBytes(earlier.toPath()));
        assertEquals(4L, earlier.length());
    }

    @Test
    public void aNameThatBecameFreeIsUsedAgain_andOnlyThen() throws IOException {
        VideoFileStore store = new VideoFileStore(folder.getRoot(), FILE_KEY);
        RecordingController.Output first = store.reserve();
        RecordingController.Output second = store.reserve();
        first.release();
        assertEquals("its file is still there", "videoTmp_2.mp4", store.reserve().file().getName());
        assertTrue(first.file().delete());
        assertEquals("the first free name, as before", "videoTmp.mp4", store.reserve().file().getName());
        assertEquals("videoTmp_3.mp4", store.reserve().file().getName());
        assertTrue(second.file().isFile());
    }

    /** The cache may be emptied while a recorder has not finished: its name is not free for that. */
    @Test
    public void aNameWhoseFileWasRemoved_isNotFreeWhileItsRecordingHoldsIt_whicheverStoreIsAsked() throws IOException {
        VideoFileStore store = new VideoFileStore(folder.getRoot(), FILE_KEY);
        RecordingController.Output first = store.reserve();
        assertTrue(first.file().delete());
        assertTrue(VideoFileStore.isHeld(first.file()));
        assertEquals("videoTmp_1.mp4", store.reserve().file().getName());
        assertEquals(
            "another controller's store",
            "videoTmp_2.mp4",
            new VideoFileStore(folder.getRoot(), FILE_KEY).reserve().file().getName()
        );
        assertEquals("is gone already", first.discard());
        assertFalse(VideoFileStore.isHeld(first.file()));
        assertEquals("videoTmp.mp4", store.reserve().file().getName());
    }

    @Test
    public void onlyTheRecordingsOwnFileIsDeleted() throws IOException {
        FakeIdentity identity = new FakeIdentity();
        VideoFileStore store = new VideoFileStore(folder.getRoot(), identity);

        RecordingController.Output own = store.reserve();
        write(own.file(), 10);
        assertEquals("is deleted", own.discard());
        assertFalse(own.file().exists());

        // Somebody else, not a recording, put a file where the reserved one was.
        RecordingController.Output replaced = store.reserve();
        identity.value = "another";
        write(replaced.file(), 10);
        assertEquals("is left alone: it is not certain to be this recording's", replaced.discard());
        assertTrue(replaced.file().isFile());

        // The recording let go of it: it is the app's.
        RecordingController.Output handedOut = store.reserve();
        write(handedOut.file(), 10);
        handedOut.release();
        assertEquals("is left alone: it is not certain to be this recording's", handedOut.discard());
        assertTrue(handedOut.file().isFile());

        // Which file it is could not be told when it was reserved, or cannot be told now.
        identity.value = null;
        RecordingController.Output unknown = store.reserve();
        assertEquals("is left alone: it is not certain to be this recording's", unknown.discard());
        assertTrue(unknown.file().isFile());
    }

    /** The reserved file was removed before the recorder opened the path: the one it finished is the recording's. */
    @Test
    public void whatTheRecorderFinished_isTheRecordingsOwn_alsoWhenItIsNotTheReservedFile() throws IOException {
        FakeIdentity identity = new FakeIdentity();
        RecordingController.Output output = new VideoFileStore(folder.getRoot(), identity).reserve();
        assertTrue(output.file().delete());
        assertFalse("nothing was written", output.complete());
        identity.value = "written by the recorder";
        write(output.file(), 100);
        assertTrue(output.complete());
        assertTrue(output.isIntact());
        assertEquals("is deleted", output.discard());
    }

    @Test
    public void aFinishedFileIsIntact_untilItIsRemovedEmptiedCutShortOrReplaced() throws IOException {
        FakeIdentity identity = new FakeIdentity();
        RecordingController.Output output = new VideoFileStore(folder.getRoot(), identity).reserve();
        assertFalse("an empty file is no video", output.complete());
        write(output.file(), 100);
        assertTrue(output.complete());
        assertTrue(output.isIntact());

        for (int length : new int[] { 0, 1, 99 }) {
            try (RandomAccessFile cut = new RandomAccessFile(output.file(), "rw")) {
                cut.setLength(length);
            }
            assertFalse("cut to " + length, output.isIntact());
            write(output.file(), 100);
            assertTrue(output.isIntact());
        }

        identity.value = "another";
        assertFalse("another file of the same length", output.isIntact());
        identity.value = "first";
        assertTrue(output.isIntact());

        assertTrue(output.file().delete());
        assertFalse(output.isIntact());
        assertTrue(output.file().mkdir());
        assertFalse("a directory is no video", output.isIntact());
    }

    /** Recorders that never report their end cannot make the list of held names grow without a bound. */
    @Test
    public void theNamesThatAreHeldAreBounded_theOldestIsLetGo_andItsFileIsNotDeletedAnyMore() throws IOException {
        VideoFileStore store = new VideoFileStore(folder.getRoot(), FILE_KEY);
        List<RecordingController.Output> outputs = new ArrayList<>();
        for (int i = 0; i <= VideoFileStore.MAX_HELD; i++) {
            outputs.add(store.reserve());
        }
        RecordingController.Output oldest = outputs.get(0);
        assertFalse(VideoFileStore.isHeld(oldest.file()));
        assertTrue(VideoFileStore.isHeld(outputs.get(1).file()));
        assertTrue(VideoFileStore.isHeld(outputs.get(VideoFileStore.MAX_HELD).file()));
        assertEquals("is left alone: it is not certain to be this recording's", oldest.discard());
        assertTrue(oldest.file().isFile());
        for (RecordingController.Output output : outputs) {
            output.release();
        }
        assertFalse(VideoFileStore.isHeld(outputs.get(1).file()));
    }

    @Test
    public void twoStoresOfOneDirectory_neverShareAName() throws IOException {
        VideoFileStore one = new VideoFileStore(folder.getRoot(), FILE_KEY);
        VideoFileStore other = new VideoFileStore(folder.getRoot(), FILE_KEY);
        Set<String> names = new HashSet<>();
        for (int i = 0; i < 20; i++) {
            assertTrue(names.add(one.reserve().file().getName()));
            assertTrue(names.add(other.reserve().file().getName()));
        }
        assertEquals(40, folder.getRoot().list().length);
    }

    @Test
    public void aMissingDirectoryIsCreated_andOneThatCannotBeIsAnError() throws IOException {
        File below = new File(folder.getRoot(), "a/b");
        assertEquals("videoTmp.mp4", new VideoFileStore(below, FILE_KEY).reserve().file().getName());
        assertTrue(below.isDirectory());

        File occupied = folder.newFile("occupied");
        try {
            new VideoFileStore(new File(occupied, "below"), FILE_KEY).reserve();
            fail("a directory below a file cannot be created");
        } catch (IOException expected) {
            assertEquals("the directory for the video cannot be created", expected.getMessage());
        }
        try {
            new VideoFileStore(null, FILE_KEY).reserve();
            fail("no directory");
        } catch (IOException expected) {
            assertEquals("there is no directory for the video", expected.getMessage());
        }
    }
}
