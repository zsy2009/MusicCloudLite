package org.musiccloud.lite;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.View;
import android.widget.ImageView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 封面加载器：仅内存 LRU（4MB 上限）+ 2 个后台线程；不预取、不建额外磁盘缓存。
 * 已缓存歌曲优先读取离线保存的小封面（files/cache_assets），断网也能显示；否则再按需网络加载。
 * 列表只解码 144px 缩略图，播放页最多 640px，统一使用 RGB_565 降低一半位图内存。
 */
final class ImageLoader {
    private static volatile ImageLoader instance;

    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_FETCH_BYTES = 8 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int READ_TIMEOUT_MS = 12_000;

    private final LruCache<String, Bitmap> memory = new LruCache<String, Bitmap>(MAX_BYTES) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getAllocationByteCount();
        }
    };
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor workers;
    private final Context context;

    static ImageLoader get(Context context) {
        ImageLoader local = instance;
        if (local == null) {
            synchronized (ImageLoader.class) {
                local = instance;
                if (local == null) {
                    local = new ImageLoader(context.getApplicationContext() == null
                            ? context : context.getApplicationContext());
                    instance = local;
                }
            }
        }
        return local;
    }

    /** 仅测试使用：丢弃旧 Application 上下文持有的 LRU 与线程池。 */
    static void resetForTests() {
        synchronized (ImageLoader.class) {
            if (instance != null) {
                instance.memory.evictAll();
                instance.workers.shutdownNow();
                instance = null;
            }
        }
    }

    private ImageLoader(Context context) {
        this.context = context;
        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "lite-cover-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        workers = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(32), factory, new ThreadPoolExecutor.DiscardOldestPolicy());
    }

    void load(String coverPath, ImageView image, ImageView placeholder, int targetPx) {
        String url = Endpoint.resolveCover(coverPath);
        if (url == null) {
            clear(image, placeholder);
            return;
        }
        request(url, null, image, placeholder, targetPx);
    }

    /** 已缓存歌曲的封面：优先本地小封面；离线或没有本地封面时仅在允许网络且在线时加载远端。 */
    void loadSong(long owner, long songId, String coverPath, ImageView image, ImageView placeholder,
                  int targetPx, boolean allowNetwork) {
        File local = owner > 0 && songId > 0 ? OfflineAssets.coverFile(context, owner, songId) : null;
        if (local != null && local.isFile() && local.length() > 0) {
            request("file:" + local.getAbsolutePath(), local, image, placeholder, targetPx);
            return;
        }
        if (!allowNetwork) {
            clear(image, placeholder);
            return;
        }
        load(coverPath, image, placeholder, targetPx);
    }

    private void request(String url, File localFile, ImageView image, ImageView placeholder, int targetPx) {
        if (url == null) {
            clear(image, placeholder);
            return;
        }
        int size = Math.max(48, Math.min(targetPx, 1024));
        String key = url + "|" + size;
        Object previous = image.getTag(R.id.tag_cover_request);
        if (previous instanceof Request && key.equals(((Request) previous).key)) return;
        if (previous instanceof Request) ((Request) previous).cancelled = true;

        Request request = new Request(key, url, localFile, size, image, placeholder);
        image.setTag(R.id.tag_cover_request, request);
        Bitmap cached = memory.get(key);
        if (cached != null) {
            show(image, placeholder, cached);
            return;
        }
        showPlaceholder(image, placeholder);
        workers.execute(() -> fetch(request));
    }

    void clear(ImageView image, ImageView placeholder) {
        Object previous = image.getTag(R.id.tag_cover_request);
        if (previous instanceof Request) {
            ((Request) previous).cancelled = true;
            image.setTag(R.id.tag_cover_request, null);
        }
        showPlaceholder(image, placeholder);
    }

    /** Activity 进入后台或系统内存紧张时丢弃全部位图缓存。 */
    void trim() {
        memory.evictAll();
    }

    int cacheBytes() {
        return memory.size();
    }

    private void fetch(Request request) {
        if (request.cancelled) return;
        try {
            if (request.localFile != null) {
                if (!request.localFile.isFile() || request.localFile.length() <= 0
                        || request.localFile.length() > MAX_FETCH_BYTES) return;
                byte[] bytes;
                try (InputStream input = new FileInputStream(request.localFile)) {
                    bytes = readLimited(input);
                }
                if (bytes == null || request.cancelled) return;
                Bitmap bitmap = decode(bytes, request.sizePx);
                if (bitmap == null || request.cancelled) return;
                memory.put(request.key, bitmap);
                main.post(() -> {
                    if (!request.cancelled && request.image.getTag(R.id.tag_cover_request) == request) {
                        show(request.image, request.placeholder, bitmap);
                    }
                });
                return;
            }
            URL url = new URL(request.url);
            if (!Endpoint.allowed(url)) return;
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "MusicCloudLite/" + BuildConfig.VERSION_NAME);
            connection.setRequestProperty("Accept-Encoding", "identity");
            try {
                int status = connection.getResponseCode();
                if (status != 200) return;
                String contentType = connection.getContentType();
                if (contentType != null && !contentType.toLowerCase(java.util.Locale.ROOT).startsWith("image/")) return;
                long declared = connection.getContentLengthLong();
                if (declared > MAX_FETCH_BYTES) return;
                byte[] bytes = readLimited(connection.getInputStream());
                if (bytes == null || request.cancelled) return;
                Bitmap bitmap = decode(bytes, request.sizePx);
                if (bitmap == null || request.cancelled) return;
                memory.put(request.key, bitmap);
                main.post(() -> {
                    if (!request.cancelled && request.image.getTag(R.id.tag_cover_request) == request) {
                        show(request.image, request.placeholder, bitmap);
                    }
                });
            } finally {
                connection.disconnect();
            }
        } catch (OutOfMemoryError pressure) {
            memory.evictAll();
        } catch (IOException | RuntimeException ignored) {
            // 封面失败不影响列表与播放，保持占位图。
            main.post(() -> {
                if (request.image.getTag(R.id.tag_cover_request) == request) {
                    request.image.setTag(R.id.tag_cover_request, null);
                }
            });
        }
    }

    private static byte[] readLimited(InputStream stream) throws IOException {
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8 * 1024];
            int read;
            int total = 0;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > MAX_FETCH_BYTES) return null;
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    private static Bitmap decode(byte[] bytes, int sizePx) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        int minEdge = Math.min(bounds.outWidth, bounds.outHeight);
        if (minEdge <= 0) return null;
        int sample = 1;
        while (minEdge / (sample * 2) >= sizePx) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        options.inDither = false;
        options.inScaled = false;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
    }

    private static void show(ImageView image, ImageView placeholder, Bitmap bitmap) {
        image.setImageBitmap(bitmap);
        image.setVisibility(View.VISIBLE);
        placeholder.setVisibility(View.GONE);
    }

    private static void showPlaceholder(ImageView image, ImageView placeholder) {
        image.setImageDrawable(null);
        image.setVisibility(View.INVISIBLE);
        placeholder.setVisibility(View.VISIBLE);
    }

    private static final class Request {
        final String key;
        final String url;
        final File localFile;
        final int sizePx;
        final ImageView image;
        final ImageView placeholder;
        volatile boolean cancelled;

        Request(String key, String url, File localFile, int sizePx, ImageView image, ImageView placeholder) {
            this.key = key;
            this.url = url;
            this.localFile = localFile;
            this.sizePx = sizePx;
            this.image = image;
            this.placeholder = placeholder;
        }
    }
}
