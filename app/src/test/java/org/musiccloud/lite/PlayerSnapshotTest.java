package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PlayerSnapshotTest {
    private static final Song SONG = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 8_000);

    @Test
    public void idleSnapshotHasNoSong() {
        PlayerSnapshot idle = new PlayerSnapshot(null, -1, 0, false, false, false, false,
                "bogus", "", "", -100, -5);
        assertTrue(idle.idle());
        assertEquals("original", idle.requestedQuality);
        assertEquals("original", idle.effectiveQuality());
        assertEquals(0, idle.positionMs);
        assertEquals(0, idle.durationMs);
    }

    @Test
    public void effectiveQualityPrefersObservedActualThenRequested() {
        PlayerSnapshot pending = new PlayerSnapshot(SONG, 0, 1, true, false, true, false,
                "high", "", "", 0, 8_000);
        assertFalse(pending.idle());
        assertEquals("high", pending.requestedQuality);
        assertEquals("high", pending.effectiveQuality());

        PlayerSnapshot fallback = new PlayerSnapshot(SONG, 0, 1, true, true, false, false,
                "hires", "original", "", 42, 8_000);
        assertEquals("original", fallback.effectiveQuality());

        PlayerSnapshot cached = new PlayerSnapshot(SONG, 0, 1, false, false, false, true,
                "high", "lossless", "", 1_000, 8_000);
        assertEquals("lossless", cached.effectiveQuality());
        assertTrue(cached.usingCache);
    }
}
