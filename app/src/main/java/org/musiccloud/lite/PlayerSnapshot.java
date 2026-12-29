package org.musiccloud.lite;

/** 播放服务暴露给界面的只读快照，避免界面直接依赖 ExoPlayer 对象。 */
final class PlayerSnapshot {
    final Song song;
    final int index;
    final int queueSize;
    final boolean playWhenReady;
    final boolean playing;
    final boolean buffering;
    /** 当前正在播放的是本地缓存文件（file:// 或 SAF content://）。 */
    final boolean usingCache;
    /** 本次加载向服务端请求的音质；本地播放时为本地缓存的实际音质。 */
    final String requestedQuality;
    /** 服务端 X-MusicCloud-Quality 或本地缓存记录的实际音质。 */
    final String actualQuality;
    final String error;
    final long positionMs;
    final long durationMs;
    /** 用户在当前账号上保存的在线音质偏好（与本地缓存无关）。 */
    final String onlinePreference;
    /** 在线流失败后临时回退到本地缓存（仅当前曲，不改变队列模式）。 */
    final boolean cacheFallback;
    /** 用户从离线缓存页主动发起的仅本地队列播放。 */
    final boolean queueCacheOnly;
    /** 当前本地缓存条目 id；在线播放时为 -1。 */
    final long localEntryId;
    /** 本地文件 MIME（audio/flac、audio/mpeg 等），用于区分本地文件规格。 */
    final String localMime;

    PlayerSnapshot(Song song, int index, int queueSize, boolean playWhenReady, boolean playing,
                   boolean buffering, boolean usingCache, String requestedQuality, String actualQuality,
                   String error, long positionMs, long durationMs) {
        this(song, index, queueSize, playWhenReady, playing, buffering, usingCache, requestedQuality,
                actualQuality, error, positionMs, durationMs, requestedQuality, false, false, -1, "");
    }

    PlayerSnapshot(Song song, int index, int queueSize, boolean playWhenReady, boolean playing,
                   boolean buffering, boolean usingCache, String requestedQuality, String actualQuality,
                   String error, long positionMs, long durationMs, String onlinePreference,
                   boolean cacheFallback, boolean queueCacheOnly, long localEntryId, String localMime) {
        this.song = song;
        this.index = index;
        this.queueSize = queueSize;
        this.playWhenReady = playWhenReady;
        this.playing = playing;
        this.buffering = buffering;
        this.usingCache = usingCache;
        this.requestedQuality = AudioQuality.normalize(requestedQuality);
        this.actualQuality = actualQuality == null ? "" : actualQuality;
        this.error = error == null ? "" : error;
        this.positionMs = Math.max(0, positionMs);
        this.durationMs = Math.max(0, durationMs);
        this.onlinePreference = AudioQuality.normalize(onlinePreference);
        this.cacheFallback = cacheFallback;
        this.queueCacheOnly = queueCacheOnly;
        this.localEntryId = localEntryId;
        this.localMime = localMime == null ? "" : localMime;
    }

    boolean idle() {
        return song == null;
    }

    String effectiveQuality() {
        return AudioQuality.isKnown(actualQuality) ? actualQuality : requestedQuality;
    }

    boolean localOriginal() {
        return usingCache && AudioQuality.ORIGINAL.equals(actualQuality);
    }

    /** 本地文件规格的简短描述（依据已记录的 MIME，不猜测文件名）。 */
    String localFormatLabel() {
        return formatForMime(localMime);
    }

    static String formatForMime(String rawMime) {
        String mime = HttpRanges.normalizedMime(rawMime);
        switch (mime) {
            case "audio/flac":
            case "audio/x-flac":
                return "FLAC";
            case "audio/mpeg":
            case "audio/mp3":
                return "MP3";
            case "audio/mp4":
            case "audio/m4a":
            case "audio/x-m4a":
                return "M4A";
            case "audio/aac":
                return "AAC";
            case "audio/wav":
            case "audio/x-wav":
            case "audio/wave":
                return "WAV";
            case "audio/ogg":
                return "OGG";
            case "audio/opus":
                return "OPUS";
            case "audio/webm":
                return "WEBM";
            default:
                return "";
        }
    }
}
