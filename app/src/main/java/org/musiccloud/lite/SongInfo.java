package org.musiccloud.lite;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** /api/song_info/{id} 的音频技术信息与可用音质。 */
final class SongInfo {
    static final SongInfo EMPTY = new SongInfo("", 0, 0, 0, false, Collections.emptyList());

    final String codec;
    final int sampleRate;
    final long bitRate;
    final int bitsPerSample;
    final boolean lossless;
    final List<String> available;

    SongInfo(String codec, int sampleRate, long bitRate, int bitsPerSample, boolean lossless, List<String> available) {
        this.codec = codec == null ? "" : codec;
        this.sampleRate = Math.max(0, sampleRate);
        this.bitRate = Math.max(0, bitRate);
        this.bitsPerSample = Math.max(0, bitsPerSample);
        this.lossless = lossless;
        this.available = Collections.unmodifiableList(new ArrayList<>(available));
    }

    static SongInfo parse(JSONObject object) {
        if (object == null) return EMPTY;
        List<String> keys = new ArrayList<>();
        JSONArray array = object.optJSONArray("available_qualities");
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                if (array.isNull(i)) continue;
                String key = array.optString(i, "");
                if (AudioQuality.isKnown(key) && !keys.contains(key)) keys.add(key);
            }
        }
        return new SongInfo(
                Json.text(object, "codec_name"),
                object.optInt("sample_rate", 0),
                object.optLong("bit_rate", 0),
                object.optInt("bits_per_sample", 0),
                object.optBoolean("is_lossless", false),
                keys);
    }
}
