package org.musiccloud.lite;

import android.content.Context;

import java.io.File;

/** 缓存文件全部落在 filesDir/audio_cache/<owner>/，不需要任何存储权限。 */
final class CacheStorage {
    static final String ROOT = "audio_cache";

    private CacheStorage() { }

    static File root(Context context) {
        return new File(context.getFilesDir(), ROOT);
    }

    static File ownerDirectory(Context context, long owner) {
        if (owner <= 0) throw new IllegalArgumentException("owner must be positive");
        return new File(root(context), Long.toString(owner));
    }

    static File partialFile(Context context, long owner, long songId, String quality) {
        return new File(ownerDirectory(context, owner),
                songId + "_" + AudioQuality.normalize(quality) + ".part");
    }

    static File finalFile(Context context, long owner, long songId, String quality, String mime) {
        return new File(ownerDirectory(context, owner),
                songId + "_" + AudioQuality.normalize(quality) + "." + HttpRanges.extensionForMime(mime));
    }

    static void ensureOwnerDirectory(Context context, long owner) throws java.io.IOException {
        File directory = ownerDirectory(context, owner);
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new java.io.IOException("无法创建缓存目录。");
        }
    }

    static void deleteEntryFiles(Context context, long owner, CacheEntry entry) {
        if (entry == null) return;
        if (entry.path != null && !entry.path.isEmpty()) {
            File saved = new File(entry.path);
            if (isInsideOwnerDirectory(context, owner, saved)) saved.delete();
        }
        File partial = partialFile(context, owner, entry.songId, entry.quality);
        if (partial.exists()) partial.delete();
    }

    static void deleteOwnerDirectory(Context context, long owner) {
        File directory = ownerDirectory(context, owner);
        // 只清理本应用的普通缓存文件，不递归删除未知子目录。
        File[] children = directory.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isFile()) child.delete();
            }
        }
        directory.delete();
    }

    /** 启动新队列前清理上次中断留下的半成品；离线缓存不做字节级续传。 */
    static void cleanupPartials(Context context, long owner) {
        File[] children = ownerDirectory(context, owner).listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isFile() && child.getName().endsWith(".part")) child.delete();
        }
    }

    private static boolean isInsideOwnerDirectory(Context context, long owner, File file) {
        try {
            String rootPath = ownerDirectory(context, owner).getCanonicalPath() + File.separator;
            return file.getCanonicalPath().startsWith(rootPath);
        } catch (java.io.IOException invalid) {
            return false;
        }
    }

}
