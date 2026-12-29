package org.musiccloud.lite;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 极简 LRC 解析器（纯 Java，不依赖第三方库）。
 * 支持 [mm:ss]、[mm:ss.xx]、[mm:ss.xxx]、[mm:ss:xx]，一行多个时间标签、[offset:±ms] 与无时间轴纯文本。
 * 与完整版 MusicCloud 的解析语义一致：调整后时间 = max(0, 原始时间 - offset)；正 offset 让歌词提前。
 * 只要有一行带时间标签，就只保留带时间轴的行；重复时间稳定排序、不合并；空/仅元数据返回 EMPTY。
 */
final class Lyrics {
    static final class Line {
        /** 毫秒；纯文本行为 -1。 */
        final long timeMs;
        final String text;
        /** 原歌词中的物理行号，便于同一行多时间标签时保持顺序。 */
        final int row;

        Line(long timeMs, String text, int row) {
            this.timeMs = timeMs;
            this.text = text == null ? "" : text;
            this.row = row;
        }
    }

    static final Lyrics EMPTY = new Lyrics(Collections.emptyList(), false);

    final List<Line> lines;
    final boolean timed;

    private Lyrics(List<Line> lines, boolean timed) {
        this.lines = Collections.unmodifiableList(lines);
        this.timed = timed;
    }

    static Lyrics parse(String lrc) {
        if (lrc == null) return EMPTY;
        String source = lrc;
        if (source.startsWith("\uFEFF")) source = source.substring(1);
        if (source.trim().isEmpty()) return EMPTY;
        long offset = 0;
        Matcher offsetTag = OFFSET.matcher(source);
        if (offsetTag.find()) {
            try {
                offset = Long.parseLong(offsetTag.group(1));
            } catch (NumberFormatException ignored) {
                offset = 0;
            }
        }
        List<Line> timedLines = new ArrayList<>();
        List<Line> plainLines = new ArrayList<>();
        String[] rows = source.split("\\r\\n|\\n|\\r", -1);
        for (int index = 0; index < rows.length; index++) {
            String line = rows[index];
            List<Long> times = new ArrayList<>();
            Matcher tags = TIME.matcher(line);
            int end = 0;
            while (tags.find() && line.substring(end, tags.start()).trim().isEmpty()) {
                String fraction = tags.group(3);
                long milliseconds = fraction == null ? 0 : Long.parseLong((fraction + "00").substring(0, 3));
                long base = Long.parseLong(tags.group(1)) * 60_000L + Long.parseLong(tags.group(2)) * 1_000L;
                times.add(Math.max(0, base + milliseconds - offset));
                end = tags.end();
            }
            String words = line.substring(end).trim();
            if (times.isEmpty() && METADATA.matcher(words).matches()) continue;
            if (words.isEmpty()) continue;
            if (times.isEmpty()) {
                plainLines.add(new Line(-1, words, index));
            } else {
                for (long time : times) timedLines.add(new Line(time, words, index));
            }
        }
        if (timedLines.isEmpty() && plainLines.isEmpty()) return EMPTY;
        if (timedLines.isEmpty()) return new Lyrics(plainLines, false);
        timedLines.sort(Comparator.comparingLong(line -> line.timeMs));
        return new Lyrics(timedLines, true);
    }

    boolean isEmpty() {
        return lines.isEmpty();
    }

    /** 当前播放位置对应的高亮行；纯文本或首行时间之前返回 -1。 */
    int indexAt(long positionMs) {
        if (!timed || lines.isEmpty()) return -1;
        long position = Math.max(0, positionMs);
        int low = 0;
        int high = lines.size() - 1;
        int result = -1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            if (lines.get(middle).timeMs <= position) {
                result = middle;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return result;
    }

    private static final Pattern TIME =
            Pattern.compile("\\[(\\d{1,5}):(\\d{1,2})(?:[.:](\\d{1,3}))?]");
    private static final Pattern OFFSET =
            Pattern.compile("(?im)^\\s*\\[offset:([+-]?\\d{1,8})]\\s*$");
    private static final Pattern METADATA = Pattern.compile("\\[[A-Za-z]+:.*]");
}
