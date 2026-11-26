package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The rules by which a capture's file is owned and given up, with real files and with file ids
 * that are handed out in a chosen order - so that two captures ask for the same name exactly when
 * the test wants them to.
 */
public class PictureFileTest {

    private static final String PREFIX = "cpcp_capture_";
    private static final String SUFFIX = ".jpg";
    private static final byte[] OLD = "the first capture".getBytes();
    private static final byte[] NEW = "the capture that came later".getBytes();

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private File directory;

    @Before
    public void setUp() throws IOException {
        directory = folder.newFolder("pictures");
    }

    /** Hands out the given ids in order, then fails the test. */
    private static PictureFile.Ids ids(String... ids) {
        final List<String> left = new ArrayList<>(Arrays.asList(ids));
        return (length) -> {
            if (left.isEmpty()) {
                throw new AssertionError("more ids were asked for than the test provided");
            }
            return left.remove(0);
        };
    }

    private File reserve(PictureFile picture, String... ids) throws IOException {
        return picture.reserve(directory, PREFIX, 8, SUFFIX, ids(ids), ids.length);
    }

    private static void write(File file, byte[] bytes) throws IOException {
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(bytes);
        } finally {
            out.close();
        }
    }

    private static byte[] read(File file) throws IOException {
        return Files.readAllBytes(file.toPath());
    }

    private String[] names() {
        String[] names = directory.list();
        Arrays.sort(names);
        return names;
    }

    // ------------------------------------------------------------------ reservation

    @Test
    public void aNameIsReservedByCreatingItsFile() throws IOException {
        PictureFile picture = new PictureFile();

        File file = reserve(picture, "00aa11bb");

        assertEquals("cpcp_capture_00aa11bb.jpg", file.getName());
        assertTrue(file.isFile());
        assertEquals(file, picture.owned());
    }

    @Test
    public void aNameThatIsTakenIsNotTouchedAndAnotherIdIsTried() throws IOException {
        File earlier = new File(directory, PREFIX + "00aa11bb" + SUFFIX);
        write(earlier, OLD);
        PictureFile picture = new PictureFile();

        File file = reserve(picture, "00aa11bb", "00aa11bb", "0badc0de");

        assertEquals("cpcp_capture_0badc0de.jpg", file.getName());
        assertArrayEquals(OLD, read(earlier));
    }

    @Test
    public void whenNoNameIsFreeTheReservationFailsAndNothingIsOwned() throws IOException {
        File earlier = new File(directory, PREFIX + "deadbeef" + SUFFIX);
        write(earlier, OLD);
        PictureFile picture = new PictureFile();

        try {
            reserve(picture, "deadbeef", "deadbeef", "deadbeef");
            fail("a name was made up");
        } catch (IOException expected) {
            assertEquals(PictureFile.NO_FREE_NAME, expected.getMessage());
        }

        assertNull(picture.owned());
        picture.cancel();
        assertArrayEquals("cancelling a capture that owns nothing removes nothing", OLD, read(earlier));
    }

    // ------------------------------------------------------------------ a finished picture that is waiting to be delivered

    /**
     * The first capture has written its picture and is waiting for delivery when it is cancelled.
     * Its file goes, the name is free, and a later capture takes exactly that name. A second
     * cancellation of the first capture - the clean-up of a callback that was already on its way -
     * must not remove the later capture's picture.
     */
    @Test
    public void aStaleCleanUpAfterTheNameWasReusedLeavesTheLaterPictureAlone() throws IOException {
        PictureFile first = new PictureFile();
        first.beginWork();
        File firstFile = reserve(first, "0a0b0c0d");
        write(firstFile, OLD);
        first.endWork();

        first.cancel();
        assertFalse("the undelivered picture is removed at once", firstFile.exists());
        assertNull(first.owned());

        PictureFile second = new PictureFile();
        second.beginWork();
        File secondFile = reserve(second, "0a0b0c0d");
        assertEquals("the very same name", firstFile, secondFile);
        write(secondFile, NEW);
        second.endWork();

        // Stale clean-up of the first capture, in every form it can take.
        first.cancel();
        first.cancel();
        first.endWork();
        first.remove();
        try {
            first.stopIfCancelled();
            fail("a cancelled capture went on");
        } catch (IOException expected) {
            assertEquals(PictureFile.CANCELLED, expected.getMessage());
        }

        assertTrue("the later picture is still there", secondFile.isFile());
        assertArrayEquals("and holds what the later capture wrote", NEW, read(secondFile));
        assertEquals(secondFile, second.owned());
        assertArrayEquals(new String[] { "cpcp_capture_0a0b0c0d.jpg" }, names());
    }

    // ------------------------------------------------------------------ a picture that is still being written

    /**
     * The first capture is cancelled while its thread is writing. Its file must stay where it is:
     * if the name were given up now, a later capture could reserve it and the first thread, still
     * writing, would write over the later picture - and then remove it. The later capture is
     * offered the same name and has to take another.
     */
    @Test
    public void aCaptureCancelledWhileItWritesKeepsItsNameUntilItsOwnThreadLetsGo() throws IOException {
        PictureFile first = new PictureFile();
        first.beginWork();
        File firstFile = reserve(first, "0a0b0c0d");
        FileOutputStream stillOpen = new FileOutputStream(firstFile);
        stillOpen.write(OLD, 0, 5);

        first.cancel();

        assertTrue("the file is left to the thread that is writing it", firstFile.exists());
        assertEquals(firstFile, first.owned());

        // A later capture is offered the same id first.
        PictureFile second = new PictureFile();
        second.beginWork();
        File secondFile = reserve(second, "0a0b0c0d", "0e0f0a0b");
        assertNotEquals("the name is still taken", firstFile, secondFile);
        write(secondFile, NEW);
        second.endWork();

        // The first thread finishes its write and reaches its next step.
        stillOpen.write(OLD, 5, OLD.length - 5);
        stillOpen.close();
        try {
            first.stopIfCancelled();
            fail("a cancelled capture went on");
        } catch (IOException expected) {
            assertEquals(PictureFile.CANCELLED, expected.getMessage());
        }
        first.endWork();

        assertFalse("now the first capture's file is gone", firstFile.exists());
        assertNull(first.owned());
        assertArrayEquals(NEW, read(secondFile));
        assertArrayEquals(new String[] { "cpcp_capture_0e0f0a0b.jpg" }, names());

        // The name is free again; a third capture takes it, and the first capture's stale
        // clean-up leaves it alone.
        PictureFile third = new PictureFile();
        third.beginWork();
        File thirdFile = reserve(third, "0a0b0c0d");
        write(thirdFile, NEW);
        third.endWork();
        first.cancel();
        first.remove();
        first.endWork();
        assertEquals(firstFile, thirdFile);
        assertArrayEquals(NEW, read(thirdFile));
    }

    /** A cancellation after the thread's last step is honoured when the thread finishes. */
    @Test
    public void aCancellationThatArrivesAfterTheLastStepRemovesTheFileWhenTheWorkEnds() throws IOException {
        PictureFile picture = new PictureFile();
        picture.beginWork();
        File file = reserve(picture, "0a0b0c0d");
        write(file, OLD);
        picture.stopIfCancelled();

        picture.cancel();
        assertTrue(file.exists());

        picture.endWork();
        assertFalse(file.exists());
        assertNull(picture.owned());
    }

    @Test
    public void aCaptureCancelledBeforeItReservesCreatesNoFile() throws IOException {
        PictureFile picture = new PictureFile();
        picture.beginWork();
        picture.cancel();

        try {
            reserve(picture, "0a0b0c0d");
            fail("a cancelled capture reserved a name");
        } catch (IOException expected) {
            assertEquals(PictureFile.CANCELLED, expected.getMessage());
        }

        assertEquals(0, names().length);
    }

    // ------------------------------------------------------------------ delivery

    /** Once the picture has been delivered it is the caller's: no later clean-up removes it. */
    @Test
    public void aDeliveredPictureIsNeverRemovedByItsCapture() throws IOException {
        PictureFile picture = new PictureFile();
        picture.beginWork();
        File file = reserve(picture, "0a0b0c0d");
        write(file, OLD);
        picture.endWork();

        picture.handOver();

        assertNull(picture.owned());
        picture.cancel();
        picture.remove();
        picture.endWork();
        assertArrayEquals(OLD, read(file));
    }

    @Test
    public void aTemporaryFileIsRemovedOnceAndTheSecondRemovalDoesNothing() throws IOException {
        PictureFile picture = new PictureFile();
        picture.beginWork();
        File file = picture.reserve(directory, "cpcp_tmp_", 16, SUFFIX, ids("0123456789abcdef"), 1);
        write(file, OLD);

        picture.remove();
        assertFalse(file.exists());

        // The name is reused by another capture before the first one's work has ended.
        PictureFile other = new PictureFile();
        File otherFile = other.reserve(directory, "cpcp_tmp_", 16, SUFFIX, ids("0123456789abcdef"), 1);
        write(otherFile, NEW);
        picture.remove();
        picture.endWork();
        picture.cancel();

        assertArrayEquals(NEW, read(otherFile));
    }
}
