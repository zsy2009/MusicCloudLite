package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LyricsTest {
    @Test
    public void parsesMillisecondsMultipleTagsMetadataAndSortsStably() {
        String lrc = "[ti:晨雾]\r\n[ar:林间电台]\r\n[al:清晨]\r\n"
                + "[00:01.5]第一行\r\n"
                + "[00:00.50][00:02.000]副歌\r\n"
                + "[00:01.050]第二行\r\n"
                + "[00:01.050]同一时刻\r\n"
                + "[00:02:25]冒号厘秒\r\n";
        Lyrics lyrics = Lyrics.parse(lrc);
        assertTrue(lyrics.timed);
        assertEquals(6, lyrics.lines.size());
        long[] expectedTimes = {500, 1050, 1050, 1500, 2000, 2250};
        for (int i = 0; i < expectedTimes.length; i++) {
            assertEquals("第 " + i + " 行时间", expectedTimes[i], lyrics.lines.get(i).timeMs);
        }
        assertEquals("副歌", lyrics.lines.get(0).text);
        assertEquals("第二行", lyrics.lines.get(1).text);
        assertEquals("同一时刻", lyrics.lines.get(2).text);
        assertEquals("第一行", lyrics.lines.get(3).text);
        assertEquals("副歌", lyrics.lines.get(4).text);
        assertEquals("冒号厘秒", lyrics.lines.get(5).text);
        // 同时刻按输入顺序稳定排序，不合并不同行文本。
        assertTrue(lyrics.lines.get(1).row < lyrics.lines.get(2).row);
    }

    @Test
    public void offsetMatchesMusicCloudConventionPositiveShiftsEarlier() {
        Lyrics positive = Lyrics.parse("[offset:500]\n[00:01.00]提前\n[00:03.000]第二句\n");
        assertTrue(positive.timed);
        assertEquals(500, positive.lines.get(0).timeMs);
        assertEquals(2500, positive.lines.get(1).timeMs);

        Lyrics negative = Lyrics.parse("[offset:-250]\n[00:01.00]延后\n[00:03.000]更晚\n");
        assertEquals(1250, negative.lines.get(0).timeMs);
        assertEquals(3250, negative.lines.get(1).timeMs);

        Lyrics clamped = Lyrics.parse("[offset:1000]\n[00:00.100]钳制为零\n");
        assertEquals(0, clamped.lines.get(0).timeMs);

        Lyrics invalid = Lyrics.parse("[offset:abc]\n[00:01.00]兜底\n");
        assertEquals(1000, invalid.lines.get(0).timeMs);
    }

    @Test
    public void plainTextHasNoTimelineAndIncludesAllNonEmptyLines() {
        Lyrics lyrics = Lyrics.parse("夜航\n\n船灯在海上摇晃\n我们数着浪花\n");
        assertFalse(lyrics.timed);
        assertEquals(3, lyrics.lines.size());
        assertEquals("夜航", lyrics.lines.get(0).text);
        assertEquals("船灯在海上摇晃", lyrics.lines.get(1).text);
        assertEquals(-1, lyrics.lines.get(0).timeMs);
        assertEquals(-1, lyrics.indexAt(0));
        assertEquals(-1, lyrics.indexAt(999_999));
    }

    @Test
    public void mixedTimedAndPlainKeepsOnlyTimedLinesLikeFullClient() {
        Lyrics lyrics = Lyrics.parse("标题\n[00:01.00]有时间的歌词\n没有时间的说明\n[00:02.00]第二句\n");
        assertTrue(lyrics.timed);
        assertEquals(2, lyrics.lines.size());
        assertEquals("有时间的歌词", lyrics.lines.get(0).text);
        assertEquals("第二句", lyrics.lines.get(1).text);
    }

    @Test
    public void emptyOrMetadataOnlyLyricsAreEmpty() {
        assertTrue(Lyrics.parse(null).isEmpty());
        assertTrue(Lyrics.parse("").isEmpty());
        assertTrue(Lyrics.parse("  \r\n\n").isEmpty());
        assertTrue(Lyrics.parse("[ti:标题]\n[ar:歌手]\n[by:制作]\n").isEmpty());
        assertTrue(Lyrics.EMPTY.isEmpty());
        assertFalse(Lyrics.EMPTY.timed);
        assertEquals(-1, Lyrics.EMPTY.indexAt(1000));
    }

    @Test
    public void indexAtUsesBinarySearchBoundaries() {
        Lyrics lyrics = Lyrics.parse("[00:01.00]A\n[00:02.00]B\n[00:02.00]C\n[00:04.00]D\n");
        assertEquals(4, lyrics.lines.size());
        assertEquals(-1, lyrics.indexAt(-500));
        assertEquals(-1, lyrics.indexAt(999));
        assertEquals(0, lyrics.indexAt(1000));
        assertEquals(0, lyrics.indexAt(1999));
        assertEquals(2, lyrics.indexAt(2000));
        assertEquals(2, lyrics.indexAt(2500));
        assertEquals(3, lyrics.indexAt(4000));
        assertEquals(3, lyrics.indexAt(99_999));
    }

    @Test
    public void handlesBomLongLabelsAndChineseEnglishText() {
        Lyrics lyrics = Lyrics.parse("\uFEFF[00:00.000]Hello 世界\n[01:02.345]第二行 with English\n");
        assertTrue(lyrics.timed);
        assertEquals(2, lyrics.lines.size());
        assertEquals("Hello 世界", lyrics.lines.get(0).text);
        assertEquals(62_345, lyrics.lines.get(1).timeMs);
        assertEquals("第二行 with English", lyrics.lines.get(1).text);
    }
}
