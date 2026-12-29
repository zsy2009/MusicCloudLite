package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class FormatsTest {
    @Test
    public void clockHandlesMinutesAndHours() {
        assertEquals("0:00", Formats.clock(0));
        assertEquals("0:00", Formats.clock(-5));
        assertEquals("1:05", Formats.clock(65_000));
        assertEquals("59:59", Formats.clock(3_599_000));
        assertEquals("1:00:00", Formats.clock(3_600_000));
        assertEquals("1:01:01", Formats.clock(3_661_000));
    }

    @Test
    public void bytesUseCompactUnits() {
        assertEquals("0 B", Formats.bytes(0));
        assertEquals("1023 B", Formats.bytes(1023));
        assertEquals("1.0 KB", Formats.bytes(1024));
        assertEquals("1.0 MB", Formats.bytes(1024 * 1024));
        assertEquals("1.00 GB", Formats.bytes(1024L * 1024 * 1024));
    }
}
