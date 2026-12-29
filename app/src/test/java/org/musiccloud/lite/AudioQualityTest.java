package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public class AudioQualityTest {
    @Test
    public void availableAlwaysStartsWithOriginalAndFollowsServerOrder() {
        SongInfo info = new SongInfo("flac", 96000, 4608000, 24, true,
                Arrays.asList("standard", "hires", "bogus", "high"));
        assertEquals(Arrays.asList("original", "hires", "high", "standard"), AudioQuality.available(info));
        assertEquals(Collections.singletonList("original"), AudioQuality.available(SongInfo.EMPTY));
        assertEquals(Collections.singletonList("original"), AudioQuality.available(null));
    }

    @Test
    public void labelsMatchTheMusicCloudQualityProfiles() {
        assertEquals("Hi-Res · 96kHz/24bit", AudioQuality.label("hires", null));
        assertEquals("无损 · 44.1kHz/16bit", AudioQuality.label("lossless", null));
        assertEquals("高品质 · MP3 320kbps", AudioQuality.label("high", null));
        assertEquals("标准 · AAC 120kbps", AudioQuality.label("standard", null));
    }

    @Test
    public void originalLabelUsesActualSourceMetadata() {
        SongInfo hi = new SongInfo("flac", 96000, 4608000, 24, true, Collections.singletonList("hires"));
        SongInfo cd = new SongInfo("flac", 44100, 1411200, 16, true, Collections.singletonList("lossless"));
        SongInfo mp3 = new SongInfo("mp3", 44100, 320000, 0, false, Collections.singletonList("high"));
        assertEquals("原声 · 96kHz/24bit", AudioQuality.label("original", hi));
        assertEquals("原声 · 44.1kHz/16bit", AudioQuality.label("original", cd));
        assertEquals("原声 · 44.1kHz/320kbps", AudioQuality.label("original", mp3));
        assertEquals("原声 · 随曲目取最高音质", AudioQuality.label("original", SongInfo.EMPTY));
    }

    @Test
    public void unknownKeysAreNormalizedToOriginal() {
        assertEquals("original", AudioQuality.normalize("ultra"));
        assertEquals("original", AudioQuality.normalize(null));
        assertEquals("high", AudioQuality.normalize("high"));
        assertEquals("原声", AudioQuality.shortLabel("ultra"));
        assertEquals("高品质", AudioQuality.shortLabel("high"));
    }
}
