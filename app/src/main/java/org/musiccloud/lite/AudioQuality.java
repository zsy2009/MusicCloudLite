package org.musiccloud.lite;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 与 MusicCloud 服务端 audio_quality.py 对齐的音质键和展示文案。
 * 服务端始终会在请求项不可用时回退 original，并以 X-MusicCloud-Quality 告知实际音质。
 */
final class AudioQuality {
    static final String ORIGINAL = "original";
    static final String HIRES = "hires";
    static final String LOSSLESS = "lossless";
    static final String HIGH = "high";
    static final String STANDARD = "standard";

    static final List<String> ORDER = Collections.unmodifiableList(Arrays.asList(
            ORIGINAL, HIRES, LOSSLESS, HIGH, STANDARD));

    private AudioQuality() { }

    static boolean isKnown(String key) {
        return key != null && ORDER.contains(key);
    }

    static String normalize(String key) {
        return isKnown(key) ? key : ORIGINAL;
    }

    /** 当前曲目可选项：original 恒在首位，其余按服务端下发顺序并遵循固定优先级。 */
    static List<String> available(SongInfo info) {
        List<String> result = new ArrayList<>();
        result.add(ORIGINAL);
        if (info != null) {
            for (String key : ORDER) {
                if (!ORIGINAL.equals(key) && info.available.contains(key)) result.add(key);
            }
        }
        return result;
    }

    static String label(String key, SongInfo info) {
        switch (normalize(key)) {
            case HIRES:
                return "Hi-Res · 96kHz/24bit";
            case LOSSLESS:
                return "无损 · 44.1kHz/16bit";
            case HIGH:
                return "高品质 · MP3 320kbps";
            case STANDARD:
                return "标准 · AAC 120kbps";
            default:
                String source = sourceDescription(info);
                return source.isEmpty() ? "原声 · 随曲目取最高音质" : "原声 · " + source;
        }
    }

    static String shortLabel(String key) {
        switch (normalize(key)) {
            case HIRES:
                return "Hi-Res";
            case LOSSLESS:
                return "无损";
            case HIGH:
                return "高品质";
            case STANDARD:
                return "标准";
            default:
                return "原声";
        }
    }

    static String sourceDescription(SongInfo info) {
        if (info == null) return "";
        List<String> parts = new ArrayList<>();
        if (info.sampleRate > 0) {
            parts.add(BigDecimal.valueOf(info.sampleRate, 3).stripTrailingZeros().toPlainString() + "kHz");
        }
        if (info.bitsPerSample > 0 && info.lossless) {
            parts.add(info.bitsPerSample + "bit");
        } else if (info.bitRate > 0) {
            parts.add(Math.round(info.bitRate / 1000.0) + "kbps");
        }
        return String.join("/", parts);
    }
}
