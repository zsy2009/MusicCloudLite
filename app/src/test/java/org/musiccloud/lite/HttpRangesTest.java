package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HttpRangesTest {
    @Test
    public void parsesClosedAndOpenEndedContentRanges() {
        HttpRanges.ContentRange range = HttpRanges.parseContentRange("bytes 0-99/1000");
        assertNotNull(range);
        assertEquals(0, range.start);
        assertEquals(99, range.end);
        assertEquals(1000, range.total);

        HttpRanges.ContentRange unknownTotal = HttpRanges.parseContentRange("  BYTES 500-999/* ");
        assertNotNull(unknownTotal);
        assertEquals(500, unknownTotal.start);
        assertEquals(-1, unknownTotal.total);

        HttpRanges.ContentRange single = HttpRanges.parseContentRange("bytes 7-7/8");
        assertNotNull(single);
        assertEquals(7, single.end);
    }

    @Test
    public void rejectsMalformedOrImpossibleRanges() {
        assertNull(HttpRanges.parseContentRange(null));
        assertNull(HttpRanges.parseContentRange("bytes */100"));
        assertNull(HttpRanges.parseContentRange("bytes 5-4/10"));
        assertNull(HttpRanges.parseContentRange("bytes 0-10/10"));
        assertNull(HttpRanges.parseContentRange("items 0-10/20"));
        assertNull(HttpRanges.parseContentRange("bytes 0-10/not-a-number"));
    }

    @Test
    public void normalizesMimeAndRecognizesAudioOnly() {
        assertEquals("audio/mpeg", HttpRanges.normalizedMime("Audio/MPEG; charset=utf-8"));
        assertTrue(HttpRanges.isAudioMime("audio/flac"));
        assertTrue(HttpRanges.isAudioMime("AUDIO/MP4; codecs=mp4a.40.2"));
        assertFalse(HttpRanges.isAudioMime("text/html"));
        assertFalse(HttpRanges.isAudioMime(null));
    }

    @Test
    public void mapsServerMimeToSafeWhitepathExtensions() {
        assertEquals("flac", HttpRanges.extensionForMime("audio/flac"));
        assertEquals("mp3", HttpRanges.extensionForMime("audio/mpeg"));
        assertEquals("m4a", HttpRanges.extensionForMime("audio/mp4"));
        assertEquals("aac", HttpRanges.extensionForMime("audio/aac"));
        assertEquals("wav", HttpRanges.extensionForMime("audio/x-wav"));
        assertEquals("ogg", HttpRanges.extensionForMime("audio/ogg"));
        assertEquals("audio", HttpRanges.extensionForMime("audio/unknown"));
        assertEquals("audio", HttpRanges.extensionForMime("../../etc/passwd"));
    }
}
