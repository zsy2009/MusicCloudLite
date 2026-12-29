package org.musiccloud.lite;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 下载与流媒体共用的 MIME / Content-Range 纯函数，便于单元测试。 */
final class HttpRanges {
    private static final Pattern CONTENT_RANGE =
            Pattern.compile("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", Pattern.CASE_INSENSITIVE);

    private HttpRanges() { }

    static final class ContentRange {
        final long start;
        final long end;
        /** -1 表示服务端没有给出总长度。 */
        final long total;

        ContentRange(long start, long end, long total) {
            this.start = start;
            this.end = end;
            this.total = total;
        }
    }

    static ContentRange parseContentRange(String header) {
        if (header == null) return null;
        Matcher matcher = CONTENT_RANGE.matcher(header.trim());
        if (!matcher.matches()) return null;
        try {
            long start = Long.parseLong(matcher.group(1));
            long end = Long.parseLong(matcher.group(2));
            long total = "*".equals(matcher.group(3)) ? -1 : Long.parseLong(matcher.group(3));
            if (end < start || (total >= 0 && end >= total)) return null;
            return new ContentRange(start, end, total);
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    static String normalizedMime(String header) {
        if (header == null) return "";
        int semicolon = header.indexOf(';');
        String value = semicolon >= 0 ? header.substring(0, semicolon) : header;
        return value.trim().toLowerCase(Locale.ROOT);
    }

    static boolean isAudioMime(String header) {
        return normalizedMime(header).startsWith("audio/");
    }

    /** 只从服务端 MIME 生成白名单扩展名，绝不使用歌名拼路径。 */
    static String extensionForMime(String header) {
        switch (normalizedMime(header)) {
            case "audio/mpeg":
            case "audio/mp3":
                return "mp3";
            case "audio/flac":
            case "audio/x-flac":
                return "flac";
            case "audio/mp4":
            case "audio/m4a":
            case "audio/x-m4a":
                return "m4a";
            case "audio/aac":
                return "aac";
            case "audio/wav":
            case "audio/x-wav":
            case "audio/wave":
                return "wav";
            case "audio/ogg":
                return "ogg";
            case "audio/opus":
                return "opus";
            case "audio/webm":
                return "webm";
            default:
                return "audio";
        }
    }
}
