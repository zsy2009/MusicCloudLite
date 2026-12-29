package org.musiccloud.lite;

import android.content.Context;
import android.net.Uri;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.ContentDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.FileDataSource;
import androidx.media3.datasource.TransferListener;

import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * ExoPlayer 的单一 DataSource：
 * - file:// → Media3 FileDataSource，播放应用私有目录与 SD 卡应用专属目录的缓存；
 * - content:// → Media3 ContentDataSource，播放通过系统文件选择器（SAF）保存的缓存；
 * - 本站 /api/stream/ → HttpURLConnection，播放时动态注入 token 并在 401 时刷新；
 * - 首次播放不发送 Range；拖动定位时把 Range 结束端写成 Long.MAX_VALUE，避开服务端 2MB 分片。
 */
@OptIn(markerClass = UnstableApi.class)
final class LiteDataSource implements DataSource {
    interface QualityCallback {
        void onQuality(int generation, long songId, String actualQuality);
    }

    static final class Factory implements DataSource.Factory {
        private final ApiClient api;
        private final Context context;
        private final QualityCallback callback;

        Factory(ApiClient api, Context context, QualityCallback callback) {
            this.api = api;
            this.context = context.getApplicationContext() == null ? context : context.getApplicationContext();
            this.callback = callback;
        }

        @Override
        public DataSource createDataSource() {
            return new LiteDataSource(api, context, callback);
        }
    }

    private static final int MODE_NONE = 0;
    private static final int MODE_FILE = 1;
    private static final int MODE_CONTENT = 2;
    private static final int MODE_STREAM = 3;

    private final ApiClient api;
    private final QualityCallback callback;
    private final FileDataSource file = new FileDataSource();
    private final ContentDataSource content;

    private ApiClient.StreamConnection stream;
    private Uri uri;
    private long bytesRemaining = C.LENGTH_UNSET;
    private int mode = MODE_NONE;

    private LiteDataSource(ApiClient api, Context context, QualityCallback callback) {
        this.api = api;
        this.callback = callback;
        this.content = new ContentDataSource(context);
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
        if (transferListener == null) return;
        file.addTransferListener(transferListener);
        content.addTransferListener(transferListener);
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        close();
        uri = dataSpec.uri;
        Uri current = dataSpec.uri;
        String scheme = current.getScheme() == null ? "file" : current.getScheme();
        if ("file".equals(scheme)) {
            mode = MODE_FILE;
            return file.open(dataSpec);
        }
        if ("content".equals(scheme)) {
            mode = MODE_CONTENT;
            return content.open(dataSpec);
        }
        URL url;
        try {
            url = new URL(current.toString());
        } catch (MalformedURLException invalid) {
            throw new IOException("不支持的播放地址。", invalid);
        }
        if (!Endpoint.isStreamUrl(url)) throw new IOException("不支持的播放地址。");
        long songId = Endpoint.streamSongId(url);
        String quality = Endpoint.streamQuality(url);

        boolean ranged = dataSpec.position > 0 || dataSpec.length != C.LENGTH_UNSET;
        long rangeStart = ranged ? dataSpec.position : -1;
        long rangeEnd = -1;
        if (dataSpec.length != C.LENGTH_UNSET) {
            if (dataSpec.length < 0) throw new IOException("播放范围无效。");
            rangeEnd = dataSpec.position + dataSpec.length - 1;
        }

        stream = api.openStream(songId, quality, rangeStart, rangeEnd, 12_000);
        mode = MODE_STREAM;
        stream.connection.setReadTimeout(12_000);
        long remaining;
        if (stream.status == 206) {
            HttpRanges.ContentRange range = HttpRanges.parseContentRange(
                    stream.connection.getHeaderField("Content-Range"));
            if (range == null) {
                close();
                throw new IOException("服务器返回了无效的分段响应。");
            }
            if (range.start != dataSpec.position) {
                close();
                throw new IOException("服务器返回的音频分段与请求不一致。");
            }
            remaining = range.end - range.start + 1;
        } else {
            remaining = stream.contentLength;
            if (dataSpec.position > 0) {
                skipFully(stream.input, dataSpec.position);
                if (remaining >= 0) remaining = Math.max(0, remaining - dataSpec.position);
            }
        }
        if (dataSpec.length != C.LENGTH_UNSET) {
            remaining = remaining < 0 ? dataSpec.length : Math.min(remaining, dataSpec.length);
        }
        bytesRemaining = remaining;
        if (callback != null) callback.onQuality(Endpoint.streamGeneration(url), songId, stream.actualQuality);
        return bytesRemaining;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (mode == MODE_FILE) return file.read(buffer, offset, length);
        if (mode == MODE_CONTENT) return content.read(buffer, offset, length);
        if (mode != MODE_STREAM || stream == null) throw new IOException("音频流尚未打开。");
        if (bytesRemaining == 0) return C.RESULT_END_OF_INPUT;
        int requested = length;
        if (bytesRemaining != C.LENGTH_UNSET && requested > bytesRemaining) {
            requested = (int) Math.min(Integer.MAX_VALUE, bytesRemaining);
        }
        int read = stream.input.read(buffer, offset, requested);
        if (read == -1) return C.RESULT_END_OF_INPUT;
        if (bytesRemaining != C.LENGTH_UNSET) bytesRemaining -= read;
        return read;
    }

    @Override
    public Uri getUri() {
        return uri;
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        if (mode == MODE_CONTENT) return content.getResponseHeaders();
        return Collections.emptyMap();
    }

    @Override
    public void close() {
        if (mode == MODE_FILE) {
            try {
                file.close();
            } catch (IOException ignored) {
                // 本地文件关闭失败不影响后续播放。
            }
        } else if (mode == MODE_CONTENT) {
            try {
                content.close();
            } catch (IOException ignored) {
                // SAF 数据源关闭失败不阻塞切歌。
            }
        } else if (mode == MODE_STREAM && stream != null) {
            try {
                stream.close();
            } catch (RuntimeException ignored) {
                // 连接已释放。
            }
        }
        mode = MODE_NONE;
        stream = null;
        bytesRemaining = C.LENGTH_UNSET;
        uri = null;
    }

    private static void skipFully(InputStream input, long bytes) throws IOException {
        byte[] scratch = new byte[8 * 1024];
        long left = bytes;
        while (left > 0) {
            int read = input.read(scratch, 0, (int) Math.min(scratch.length, left));
            if (read == -1) throw new IOException("音频响应长度不足。");
            left -= read;
        }
    }
}
