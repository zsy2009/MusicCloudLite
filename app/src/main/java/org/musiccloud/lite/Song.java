package org.musiccloud.lite;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 曲库里的最小歌曲模型：只保留播放、音质与缓存所需字段。 */
final class Song {
    final long id;
    final String title;
    final String artist;
    final String album;
    final String cover;
    final long durationMs;

    Song(long id, String title, String artist, String album, String cover, long durationMs) {
        this.id = id;
        this.title = textOr(title, "未知歌曲");
        this.artist = textOr(artist, "未知歌手");
        this.album = album == null ? "" : album;
        this.cover = cover == null ? "" : cover;
        this.durationMs = Math.max(0, durationMs);
    }

    static Song parse(JSONObject item) {
        if (item == null || item.optLong("SongID", 0) < 1) return null;
        List<String> artists = new ArrayList<>();
        JSONArray array = item.optJSONArray("Artists");
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                if (array.isNull(i)) continue;
                String name = array.optString(i, "").trim();
                if (!name.isEmpty()) artists.add(name);
            }
        }
        String artist = artists.isEmpty() ? "未知歌手" : String.join("、", artists);
        String title = Json.text(item, "Title");
        String album = Json.text(item, "Album");
        String cover = Json.text(item, "CoverPath");
        double seconds = item.optDouble("Duration", 0);
        long durationMs = Double.isFinite(seconds) ? Math.max(0, Math.round(seconds * 1000.0)) : 0;
        return new Song(item.optLong("SongID"), title, artist, album, cover, durationMs);
    }

    static Song fromCache(CacheEntry entry) {
        return new Song(entry.songId, entry.title, entry.artist, entry.album, entry.cover, entry.durationMs);
    }

    String subtitle() {
        return album.isEmpty() ? artist : artist + " · " + album;
    }

    boolean matches(String query) {
        if (query == null || query.isEmpty()) return true;
        String needle = query.toLowerCase(Locale.ROOT);
        return title.toLowerCase(Locale.ROOT).contains(needle)
                || artist.toLowerCase(Locale.ROOT).contains(needle)
                || album.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static String textOr(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }
}
