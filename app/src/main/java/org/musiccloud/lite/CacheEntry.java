package org.musiccloud.lite;

/** 下载队列中的一条离线缓存记录。 */
final class CacheEntry {
    static final int QUEUED = 0;
    static final int RUNNING = 1;
    static final int DONE = 2;
    static final int FAILED = 3;
    /** 已入队但没有可用的 Wi-Fi，等待网络恢复；不持有唤醒锁、不占用下载线程。 */
    static final int WAITING_WIFI = 4;
    /** 目标目录（SD 卡/SAF 文件夹）暂时不可用或空间不足；等待恢复。 */
    static final int WAITING_STORAGE = 5;

    final long id;
    final long owner;
    final long songId;
    final String title;
    final String artist;
    final String album;
    final String cover;
    final long durationMs;
    /** 入队时请求的音质，也是 SQLite 唯一键的一部分；1.1.0 起新任务固定 original。 */
    final String quality;
    /** 响应头 X-MusicCloud-Quality 给出的真实音质；未完成时等于请求音质。 */
    final String actualQuality;
    final int state;
    final long bytes;
    final long total;
    final String path;
    final String mime;
    final String error;
    final long createdAt;
    final long updatedAt;
    /** 缓存位置 key：internal / external:<baseDir> / tree:<treeUri>。 */
    final String location;
    /** 写入中的临时文件（绝对路径或 content:// URI），用于中断后清理；提交后为空。 */
    final String partialPath;
    /** SAF DONE 行关联的 cache_docs.token；空表示未关联（内置/旧记录或未核实）。 */
    final String docToken;

    CacheEntry(long id, long owner, long songId, String title, String artist, String album, String cover,
               long durationMs, String quality, String actualQuality, int state, long bytes, long total,
               String path, String mime, String error, long createdAt, long updatedAt,
               String location, String partialPath) {
        this(id, owner, songId, title, artist, album, cover, durationMs, quality, actualQuality, state,
                bytes, total, path, mime, error, createdAt, updatedAt, location, partialPath, "");
    }

    CacheEntry(long id, long owner, long songId, String title, String artist, String album, String cover,
               long durationMs, String quality, String actualQuality, int state, long bytes, long total,
               String path, String mime, String error, long createdAt, long updatedAt,
               String location, String partialPath, String docToken) {
        this.id = id;
        this.owner = owner;
        this.songId = songId;
        this.title = title == null ? "" : title;
        this.artist = artist == null ? "" : artist;
        this.album = album == null ? "" : album;
        this.cover = cover == null ? "" : cover;
        this.durationMs = Math.max(0, durationMs);
        this.quality = AudioQuality.normalize(quality);
        this.actualQuality = AudioQuality.normalize(
                actualQuality == null || actualQuality.isEmpty() ? this.quality : actualQuality);
        this.state = state;
        this.bytes = Math.max(0, bytes);
        this.total = Math.max(0, total);
        this.path = path == null ? "" : path;
        this.mime = mime == null ? "" : mime;
        this.error = error == null ? "" : error;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.location = location == null || location.isEmpty() ? CacheLocation.INTERNAL : location;
        this.partialPath = partialPath == null ? "" : partialPath;
        this.docToken = docToken == null ? "" : docToken;
    }

    /** 正在排队或正在下载。 */
    boolean active() {
        return state == QUEUED || state == RUNNING;
    }

    boolean waiting() {
        return state == WAITING_WIFI || state == WAITING_STORAGE;
    }

    /** 尚未完成、仍在队列中的任务（含等待 Wi-Fi/存储）。 */
    boolean pending() {
        return active() || waiting();
    }

    boolean done() {
        return state == DONE;
    }

    boolean failed() {
        return state == FAILED;
    }

    /** 运行中的任务只能由服务取消；其余状态可在缓存页删除。 */
    boolean deletable() {
        return state != RUNNING;
    }

    String displayQuality() {
        return state == DONE || state == FAILED ? actualQuality : quality;
    }

    /** 本地原声必须是已完成的 original 缓存，而不是旧版低音质记录。 */
    boolean isOriginalCache() {
        return state == DONE && AudioQuality.ORIGINAL.equals(actualQuality);
    }

    int percent() {
        if (total <= 0) return -1;
        return (int) Math.max(0, Math.min(100, bytes * 100 / total));
    }

    Song asSong() {
        return new Song(songId, title, artist, album, cover, durationMs);
    }

    /** 下载进度通知用的轻量副本：只替换进度相关字段，不触碰文件/数据库。 */
    CacheEntry withProgress(long newBytes, long newTotal, String newActualQuality) {
        return new CacheEntry(id, owner, songId, title, artist, album, cover, durationMs,
                quality, newActualQuality, state, Math.max(0, newBytes), Math.max(0, newTotal),
                path, mime, error, createdAt, updatedAt, location, partialPath, docToken);
    }
}
