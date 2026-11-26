package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.ahm.capacitor.camera.preview.ExifPolicy.Treatment;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;

/** Which tags are copied, rewritten and dropped (design revision 3, I.1; META-U01). */
public class ExifPolicyTest {

    @Test
    public void theCaptureDescriptionIsCopied() {
        for (String tag : new String[] {
            "Make",
            "Model",
            "DateTime",
            "DateTimeOriginal",
            "DateTimeDigitized",
            "SubSecTimeOriginal",
            "OffsetTimeOriginal",
            "ExposureTime",
            "FNumber",
            "PhotographicSensitivity",
            "ExposureBiasValue",
            "MeteringMode",
            "Flash",
            "FocalLength",
            "FocalLengthIn35mmFilm",
            "WhiteBalance",
            "ExposureMode",
            "SceneCaptureType",
            "DigitalZoomRatio"
        }) {
            assertEquals(tag, Treatment.COPIED, ExifPolicy.treatmentOf(tag));
            assertTrue(tag, ExifPolicy.copiedTags().contains(tag));
        }
    }

    @Test
    public void locationIsCopiedWhenPresentAndNeverInvented() {
        for (String tag : new String[] {
            "GPSLatitude",
            "GPSLatitudeRef",
            "GPSLongitude",
            "GPSLongitudeRef",
            "GPSAltitude",
            "GPSTimeStamp",
            "GPSDateStamp"
        }) {
            assertEquals(tag, Treatment.COPIED, ExifPolicy.treatmentOf(tag));
        }
        for (String tag : ExifPolicy.GPS_TAGS) {
            assertTrue(tag, tag.startsWith("GPS"));
        }
    }

    @Test
    public void orientationAndPixelDimensionsDescribeTheOutput() {
        assertEquals(Treatment.REWRITTEN, ExifPolicy.treatmentOf("Orientation"));
        assertEquals(Treatment.REWRITTEN, ExifPolicy.treatmentOf("PixelXDimension"));
        assertEquals(Treatment.REWRITTEN, ExifPolicy.treatmentOf("PixelYDimension"));
        assertEquals(Treatment.REWRITTEN, ExifPolicy.treatmentOf("ImageWidth"));
        assertEquals(Treatment.REWRITTEN, ExifPolicy.treatmentOf("ImageLength"));
        assertFalse("never copied from the source", ExifPolicy.copiedTags().contains("Orientation"));
        assertFalse(ExifPolicy.copiedTags().contains("PixelXDimension"));
    }

    @Test
    public void whatDescribesTheUncroppedFrameOrIsVendorDataIsDropped() {
        for (String tag : ExifPolicy.DROPPED_TAGS) {
            assertEquals(tag, Treatment.DROPPED, ExifPolicy.treatmentOf(tag));
        }
        assertEquals(Treatment.DROPPED, ExifPolicy.treatmentOf("MakerNote"));
        assertEquals(Treatment.DROPPED, ExifPolicy.treatmentOf("SubjectArea"));
        assertEquals(Treatment.DROPPED, ExifPolicy.treatmentOf("JPEGInterchangeFormat"));
    }

    @Test
    public void anythingNotListedIsDropped() {
        assertEquals(Treatment.DROPPED, ExifPolicy.treatmentOf("Software"));
        assertEquals(Treatment.DROPPED, ExifPolicy.treatmentOf("ImageDescription"));
        assertEquals(Treatment.DROPPED, ExifPolicy.treatmentOf("SomethingAVendorInvented"));
        assertEquals(Treatment.DROPPED, ExifPolicy.treatmentOf(""));
    }

    @Test
    public void theThreeSetsDoNotOverlap() {
        List<String> copied = ExifPolicy.copiedTags();
        Set<String> seen = new HashSet<>(copied);
        assertEquals("no tag is copied twice", copied.size(), seen.size());
        for (String tag : ExifPolicy.REWRITTEN_TAGS) {
            assertFalse(tag, seen.contains(tag));
        }
        for (String tag : ExifPolicy.REWRITTEN_WHEN_PRESENT_TAGS) {
            assertFalse(tag, seen.contains(tag));
        }
        for (String tag : ExifPolicy.DROPPED_TAGS) {
            assertFalse(tag, seen.contains(tag));
            assertFalse(tag, ExifPolicy.REWRITTEN_TAGS.contains(tag));
        }
    }

    @Test
    public void normalisedOutputWritesNoExifAtAll() {
        assertFalse(ExifPolicy.writesExif(false));
        assertTrue(ExifPolicy.writesExif(true));
    }
}
