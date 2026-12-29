package org.musiccloud.lite;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Network;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 离线歌词与小尺寸封面（应用私有 files/cache_assets/<owner>/，拔卡/断网仍可读）。
 * 仅在音频缓存成功（DONE）后尽力保存；任何歌词/封面失败都不影响音频缓存状态。
 * 文件名：<songId>.lrc、<songId>.cover.jpg；状态记录在 cache_assets 表（0 未知/可重试，1 已保存，2 确认无）。
 */
final class OfflineAssets {
    static final String ROOT = "cache_assets";
    static final int COVER_MAX_SIDE = 512;
    private static final int COVER_QUALITY = 80;
    private static final int MAX_LYRICS_BYTES = 512 * 1024;
    private static final AtomicLong GENERATION = new AtomicLong();
    private static final Object FILE_LOCK = new Object();

    private OfflineAssets() { }

    /** 清空/注销时调用，使进行中的后台抓取放弃写入。 */
    static void invalidate() {
        GENERATION.incrementAndGet();
    }

    static File ownerDirectory(Context context, long owner) {
        if (owner <= 0) throw new IllegalArgumentException("owner must be positive");
        return new File(new File(context.getFilesDir(), ROOT), Long.toString(owner));
    }

    static File lyricsFile(Context context, long owner, long songId) {
        return new File(ownerDirectory(context, owner), songId + ".lrc");
    }

    static File coverFile(Context context, long owner, long songId) {
        return new File(ownerDirectory(context, owner), songId + ".cover.jpg");
    }

    static boolean hasLyricsFile(Context context, long owner, long songId) {
        File file = lyricsFile(context, owner, songId);
        return file.isFile() && file.length() > 0;
    }

    static boolean hasCoverFile(Context context, long owner, long songId) {
        File file = coverFile(context, owner, songId);
        return file.isFile() && file.length() > 0;
    }

    /** 读取已保存歌词；不存在或读取失败返回 null。 */
    static String readLyrics(Context context, long owner, long songId) {
        File file = lyricsFile(context, owner, songId);
        if (!file.isFile() || file.length() <= 0 || file.length() > MAX_LYRICS_BYTES) return null;
        try (InputStream input = new FileInputStream(file);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8 * 1024];
            int read;
            int total = 0;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > MAX_LYRICS_BYTES) return null;
                output.write(buffer, 0, read);
            }
            return output.toString(StandardCharsets.UTF_8.name());
        } catch (IOException failure) {
            return null;
        }
    }

    static void saveLyricsFile(Context context, long owner, long songId, String text) throws IOException {
        if (text == null || text.trim().isEmpty()) return;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_LYRICS_BYTES) bytes = java.util.Arrays.copyOf(bytes, MAX_LYRICS_BYTES);
        synchronized (FILE_LOCK) {
            writeAtomic(lyricsFile(context, owner, songId), bytes);
        }
    }

    private static void writeAtomic(File target, byte[] bytes) throws IOException {
        File directory = target.getParentFile();
        if (directory == null || (!directory.isDirectory() && !directory.mkdirs())) {
            throw new IOException("无法创建离线资源目录。");
        }
        File temporary = new File(directory, target.getName() + "." + System.nanoTime() + ".tmp");
        try {
            try (FileOutputStream output = new FileOutputStream(temporary, false)) {
                output.write(bytes);
                output.flush();
                try {
                    output.getFD().sync();
                } catch (IOException ignored) {
                    // 某些文件系统不支持 sync；关闭即可。
                }
            }
            if (target.exists() && !target.delete()) {
                throw new IOException("无法替换离线资源文件。");
            }
            if (!temporary.renameTo(target)) throw new IOException("无法保存离线资源文件。");
        } finally {
            if (temporary.exists()) temporary.delete();
        }
    }

    /**
     * 尽力抓取并保存歌词与小封面。绝不影响调用方音频缓存结果；失败状态留待后续 Wi-Fi 下回填。
     * 必须传入绑定的 Wi-Fi Network（下载服务）或当前 Wi-Fi 网络；网络失败时保留可重试状态。
     */
    static void capture(ApiClient api, Context context, long owner, Song song, Network network) {
        if (api == null || context == null || song == null || owner <= 0) return;
        long generation = GENERATION.get();
        Context app = context.getApplicationContext() == null ? context : context.getApplicationContext();
        DownloadStore store;
        try {
            store = DownloadStore.get(app);
        } catch (RuntimeException failure) {
            return;
        }
        DownloadStore.AssetState state;
        try {
            state = store.assetState(owner, song.id);
        } catch (RuntimeException failure) {
            state = new DownloadStore.AssetState(DownloadStore.ASSET_UNKNOWN, DownloadStore.ASSET_UNKNOWN);
        }

        // 歌词
        boolean lyricsDone = state.lyricsState == DownloadStore.ASSET_NONE
                || (state.lyricsState == DownloadStore.ASSET_SAVED && hasLyricsFile(app, owner, song.id));
        if (!lyricsDone) {
            try {
                String text = api.lyrics(song.id, network);
                if (generation == GENERATION.get()) {
                    if (text != null && !text.trim().isEmpty()) {
                        saveLyricsFile(app, owner, song.id, text);
                        if (generation == GENERATION.get()) store.saveLyricsState(owner, song.id, DownloadStore.ASSET_SAVED);
                    } else {
                        store.saveLyricsState(owner, song.id, DownloadStore.ASSET_NONE);
                    }
                }
            } catch (SessionExpiredException expired) {
                return;
            } catch (Exception | OutOfMemoryError ignored) {
                // 网络失败/解析失败：保留状态 0，下次 Wi-Fi 回填；绝不抛出。
            }
        }

        // 小封面
        boolean coverDone = state.coverState == DownloadStore.ASSET_NONE
                || (state.coverState == DownloadStore.ASSET_SAVED && hasCoverFile(app, owner, song.id));
        if (song.cover.isEmpty()) {
            if (!coverDone && generation == GENERATION.get()) store.saveCoverState(owner, song.id, DownloadStore.ASSET_NONE);
            return;
        }
        if (coverDone) return;
        Bitmap bitmap = null;
        try {
            byte[] bytes = api.fetchCover(song.cover, network);
            if (bytes == null || bytes.length == 0) {
                if (generation == GENERATION.get()) store.saveCoverState(owner, song.id, DownloadStore.ASSET_NONE);
                return;
            }
            bitmap = decodeCover(bytes, COVER_MAX_SIDE);
            if (bitmap == null) {
                if (generation == GENERATION.get()) store.saveCoverState(owner, song.id, DownloadStore.ASSET_NONE);
                return;
            }
            if (generation != GENERATION.get()) return;
            saveCoverBitmap(app, owner, song.id, bitmap);
            if (generation == GENERATION.get()) store.saveCoverState(owner, song.id, DownloadStore.ASSET_SAVED);
        } catch (SessionExpiredException expired) {
            // 忽略：歌词/封面失败不影响音频。
        } catch (Exception | OutOfMemoryError ignored) {
            // 保留状态 0 等待下次回填。
        } finally {
            if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
        }
    }

    static Bitmap decodeCover(byte[] bytes, int maxSide) {
        if (bytes == null || bytes.length == 0) return null;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        int width = bounds.outWidth;
        int height = bounds.outHeight;
        if (width <= 0 || height <= 0) return null;
        int sample = 1;
        int longest = Math.max(width, height);
        while (longest / (sample * 2) >= maxSide) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        options.inDither = false;
        options.inScaled = false;
        Bitmap decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (decoded == null) return null;
        int decodedWidth = decoded.getWidth();
        int decodedHeight = decoded.getHeight();
        int decodedLongest = Math.max(decodedWidth, decodedHeight);
        if (decodedLongest > maxSide) {
            float scale = maxSide / (float) decodedLongest;
            int targetWidth = Math.max(1, Math.round(decodedWidth * scale));
            int targetHeight = Math.max(1, Math.round(decodedHeight * scale));
            Bitmap scaled = Bitmap.createScaledBitmap(decoded, targetWidth, targetHeight, true);
            if (scaled != decoded) decoded.recycle();
            decoded = scaled;
        }
        return decoded;
    }

    static void saveCoverBitmap(Context context, long owner, long songId, Bitmap bitmap) throws IOException {
        if (bitmap == null) return;
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, COVER_QUALITY, encoded)) {
            throw new IOException("无法压缩封面。");
        }
        synchronized (FILE_LOCK) {
            writeAtomic(coverFile(context, owner, songId), encoded.toByteArray());
        }
    }

    static void deleteSongFiles(Context context, long owner, long songId) {
        lyricsFile(context, owner, songId).delete();
        coverFile(context, owner, songId).delete();
    }

    static void deleteOwnerFiles(Context context, long owner) {
        File directory = ownerDirectory(context, owner);
        File[] files = directory.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isFile()) file.delete();
            }
        }
        directory.delete();
    }

    /** 清空当前账号的离线歌词/封面及状态（只删本账号目录内的普通文件）。 */
    static void deleteOwner(Context context, long owner) {
        invalidate();
        deleteOwnerFiles(context, owner);
        try {
            DownloadStore.get(context).deleteAllAssetRows(owner);
        } catch (RuntimeException ignored) {
            // 数据库不可用时由下次清空/对账处理。
        }
    }

    /** 删除某首歌的歌词/封面及状态（当该歌曲已无任何 DONE 缓存时调用）。 */
    static void deleteSong(Context context, long owner, long songId) {
        deleteSongFiles(context, owner, songId);
        try {
            DownloadStore.get(context).deleteAssetRow(owner, songId);
        } catch (RuntimeException ignored) {
            // 忽略。
        }
    }

    /** 清理已无 DONE 音频对应的孤儿歌词/封面文件与状态行。 */
    static void cleanupOrphans(Context context, long owner) {
        DownloadStore store;
        try {
            store = DownloadStore.get(context);
        } catch (RuntimeException failure) {
            return;
        }
        File directory = ownerDirectory(context, owner);
        File[] files = directory.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (!file.isFile()) continue;
            String name = file.getName();
            long songId = parseSongId(name);
            if (songId <= 0) {
                if (name.endsWith(".tmp")) file.delete();
                continue;
            }
            boolean done;
            try {
                done = store.hasDone(owner, songId);
            } catch (RuntimeException failure) {
                done = true;
            }
            if (!done) {
                deleteSongFiles(context, owner, songId);
                try {
                    store.deleteAssetRow(owner, songId);
                } catch (RuntimeException ignored) {
                    // 忽略。
                }
            }
        }
        directory.delete();
    }

    private static long parseSongId(String name) {
        int dot = name.indexOf('.');
        if (dot <= 0) return -1;
        String prefix = name.substring(0, dot);
        if (!prefix.matches("[0-9]{1,18}")) return -1;
        try {
            return Long.parseLong(prefix);
        } catch (NumberFormatException invalid) {
            return -1;
        }
    }
}
