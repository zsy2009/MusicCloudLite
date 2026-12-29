package org.musiccloud.lite;

import android.content.Context;
import android.net.Network;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLConnection;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.SSLException;

/**
 * 极简 MusicCloud HTTP 客户端：
 * - 普通接口使用 Authorization: Bearer；仅 song_info/stream 使用 URL token（与服务端一致）。
 * - access 过期时单飞 refresh 并重试一次；refresh 失效则清会话。
 * - 流媒体由 openStream 自行追加 token，token 不会出现在 MediaItem、通知或日志中。
 * - 使用 HttpURLConnection，不引入 OkHttp / Kotlin 运行时。
 */
final class ApiClient {
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int JSON_READ_TIMEOUT_MS = 20_000;
    private static final int STREAM_HEADERS_TIMEOUT_MS = 65_000;
    private static final int DOWNLOAD_HEADERS_TIMEOUT_MS = 20_000;
    private static final int COVER_READ_TIMEOUT_MS = 15_000;
    private static final int MAX_COVER_BYTES = 4 * 1024 * 1024;
    private static final int MAX_JSON_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ERROR_BYTES = 16 * 1024;
    private static final String USER_AGENT = "MusicCloudLite/" + BuildConfig.VERSION_NAME;

    private static volatile ApiClient instance;

    /** 生产环境使用 Network.openConnection 绑定 Wi-Fi；测试可注入不绑定套接字的实现。 */
    interface ConnectionFactory {
        HttpURLConnection open(URL url, Network network) throws IOException;
    }

    /** 在连接建立阶段通知调用方，便于 Wi-Fi 断开时立即 disconnect 尚未返回响应头的请求。 */
    interface ConnectionObserver {
        void onConnection(HttpURLConnection connection);
    }

    private final SessionVault auth;
    private final Object refreshLock = new Object();
    private volatile ConnectionFactory connectionFactory = (url, network) -> {
        if (network != null) {
            // 绑定到 Wi-Fi 网络；失败即抛出，绝不回退到默认网络（可能是移动网络）。
            URLConnection opened = network.openConnection(url);
            if (!(opened instanceof HttpURLConnection)) throw new IOException("网络连接类型不受支持。");
            return (HttpURLConnection) opened;
        }
        return (HttpURLConnection) url.openConnection();
    };
    private volatile boolean offlineForTests;
    private volatile Tokens tokens;
    private volatile long userId;
    private volatile String username = "";

    static ApiClient get(Context context) {
        ApiClient local = instance;
        if (local == null) {
            synchronized (ApiClient.class) {
                local = instance;
                if (local == null) {
                    local = new ApiClient(context.getApplicationContext());
                    instance = local;
                }
            }
        }
        return local;
    }

    /** 仅供本地 JVM/Robolectric 测试注入内存会话实现；生产流程只通过 get(Context) 创建。 */
    static void setForTests(ApiClient client) {
        instance = client;
    }

    /** 仅供测试注入传输实现（生产始终使用 Network.openConnection 绑定 Wi-Fi）。 */
    void setConnectionFactoryForTests(ConnectionFactory factory) {
        if (factory != null) {
            this.connectionFactory = factory;
            return;
        }
        this.connectionFactory = (url, network) -> {
            if (network != null) return (HttpURLConnection) network.openConnection(url);
            return (HttpURLConnection) url.openConnection();
        };
    }

    /** 仅供测试模拟断网/离线重启；生产代码不会调用。 */
    void setOfflineForTests(boolean offline) {
        this.offlineForTests = offline;
    }

    private ApiClient(Context context) {
        this(new AuthStore(context));
    }

    /** 包内可见：供 JVM/Robolectric 协议测试注入内存会话存储。 */
    ApiClient(SessionVault vault) {
        auth = vault;
        Tokens restored = auth.readTokens();
        tokens = restored;
        if (restored != null) {
            userId = auth.readUserId();
            username = auth.readUsername();
        }
    }

    boolean hasLocalSession() {
        return tokens != null && userId > 0;
    }

    long userId() {
        return userId;
    }

    String username() {
        return username;
    }

    void signOut() {
        expire();
    }

    /** 登录并读取 /users/me；只有两步都成功且能安全保存时才保留会话。 */
    void signIn(String rawUsername, String password) throws IOException {
        String name = rawUsername == null ? "" : rawUsername.trim();
        if (name.isEmpty() || password == null || password.isEmpty()) {
            throw new IOException("请输入用户名和密码。");
        }
        Raw login = send(Endpoint.api("/api/auth/login"), "POST",
                json("username", name, "password", password), null, null);
        checkStatus(login);
        Tokens next = Tokens.parse(objectValue(parseJson(login.body)));
        if (next == null) throw new IOException("服务器未返回有效的登录状态。");

        Raw profileRaw = send(Endpoint.api("/api/users/me"), "GET", null, next.access, null);
        if (profileRaw.status == 401) throw new SessionExpiredException();
        checkStatus(profileRaw);
        JSONObject profile = objectValue(parseJson(profileRaw.body));
        long id = profile.optLong("UserID", 0);
        if (id <= 0) throw new IOException("服务器返回的账号信息不完整。");
        String actualName = Json.text(profile, "Username");
        if (actualName.isEmpty()) actualName = name;

        auth.saveSession(next, id, actualName);
        tokens = next;
        userId = id;
        username = actualName;
    }

    /** 在线恢复：校验本地会话并更新账号信息；网络失败时保留会话供离线模式使用。 */
    void restoreOnline() throws IOException {
        checkOnlineForTests();
        if (tokens == null || userId <= 0) throw new SessionExpiredException();
        JSONObject profile = objectValue(authorizedValue("GET", "/api/users/me", null, false, null));
        long id = profile.optLong("UserID", userId);
        String name = Json.text(profile, "Username");
        if (id > 0) userId = id;
        if (!name.isEmpty()) username = name;
        auth.saveProfile(userId, username);
    }

    List<Song> songs() throws IOException {
        checkOnlineForTests();
        Object value = authorizedValue("GET", "/api/songs", null, false, null);
        if (!(value instanceof JSONArray)) throw new IOException("服务器返回的列表格式有误。");
        JSONArray array = (JSONArray) value;
        List<Song> songs = new ArrayList<>(array.length());
        for (int i = 0; i < array.length(); i++) {
            Song song = Song.parse(array.optJSONObject(i));
            if (song != null) songs.add(song);
        }
        return Collections.unmodifiableList(songs);
    }

    SongInfo songInfo(long songId) throws IOException {
        checkOnlineForTests();
        Object value = authorizedValue("GET", "/api/song_info/" + songId, null, true, null);
        return SongInfo.parse(objectValue(value));
    }

    /** GET /api/lyrics/{song_id}（仅 Bearer 鉴权，不接受 query token）；无歌词返回空字符串。 */
    String lyrics(long songId, Network network) throws IOException {
        checkOnlineForTests();
        Object value = authorizedValue("GET", "/api/lyrics/" + songId, null, false, network);
        JSONObject object = objectValue(value);
        if (object.isNull("lyrics")) return "";
        return object.optString("lyrics", "");
    }

    private void checkOnlineForTests() throws IOException {
        if (offlineForTests) throw new UnknownHostException("offline-test");
    }

    /** 仅供 MediaItem 使用的无令牌 URL；真正的 token 由 openStream 注入。 */
    URL streamUri(long songId, String quality, int generation) throws IOException {
        return Endpoint.streamUrl(songId, quality, generation);
    }

    /**
     * 打开音频流。首次播放/拖动定位会显式把 Range 结束端写成 Long.MAX_VALUE，
     * 因为服务端对开放区间 bytes=N- 只返回 2MB 分片。
     *
     * @param rangeStart 起始字节；小于 0 表示不带 Range
     * @param rangeEnd   结束字节；小于 0 时使用 Long.MAX_VALUE（仅在 rangeStart >= 0 时有效）
     * @param bodyReadTimeoutMs 收到响应头后的读超时
     */
    StreamConnection openStream(long songId, String quality, long rangeStart, long rangeEnd,
                                int bodyReadTimeoutMs) throws IOException {
        return openStreamInternal(songId, quality, rangeStart, rangeEnd, bodyReadTimeoutMs, null, false, null);
    }

    /**
     * 打开离线缓存下载用的音频响应：不发送 Range、只接受 HTTP 200，并必须在指定 Wi-Fi 网络上建立连接。
     * 返回的 StreamConnection 保留原始 X-MusicCloud-Quality / Content-Length 是否存在，供调用方严格校验。
     */
    StreamConnection openDownloadStream(long songId, Network network, ConnectionObserver observer) throws IOException {
        if (network == null) throw new IOException("未绑定 Wi-Fi 网络，已停止下载。");
        return openStreamInternal(songId, AudioQuality.ORIGINAL, -1, -1, 30_000, network, true, observer);
    }

    private StreamConnection openStreamInternal(long songId, String quality, long rangeStart, long rangeEnd,
                                                int bodyReadTimeoutMs, Network network, boolean download,
                                                ConnectionObserver observer) throws IOException {
        checkOnlineForTests();
        Tokens current = tokens;
        if (current == null) throw new SessionExpiredException();
        String access = current.access;
        String normalized = AudioQuality.normalize(quality);
        for (int attempt = 0; attempt < 2; attempt++) {
            URL url = Endpoint.api("/api/stream/" + songId,
                    "quality", normalized, "token", access);
            HttpURLConnection connection = null;
            try {
                connection = openConnection(url, network);
                if (observer != null) observer.onConnection(connection);
                connection.setReadTimeout(download ? DOWNLOAD_HEADERS_TIMEOUT_MS : STREAM_HEADERS_TIMEOUT_MS);
                if (!download && rangeStart >= 0) {
                    long end = rangeEnd >= 0 ? rangeEnd : Long.MAX_VALUE;
                    connection.setRequestProperty("Range", "bytes=" + rangeStart + "-" + end);
                }
                int status = connection.getResponseCode();
                if (status == 401 && attempt == 0) {
                    connection.disconnect();
                    access = refreshAccess(access, network);
                    continue;
                }
                if (status == 200 || (!download && status == 206)) {
                    String contentType = connection.getContentType();
                    if (!HttpRanges.isAudioMime(contentType)) {
                        connection.disconnect();
                        throw new IOException("服务器未返回音频文件。");
                    }
                    String rawQuality = connection.getHeaderField("X-MusicCloud-Quality");
                    if (rawQuality != null) rawQuality = rawQuality.trim();
                    boolean hasQualityHeader = rawQuality != null && !rawQuality.isEmpty();
                    String actual;
                    if (download) {
                        actual = hasQualityHeader ? rawQuality : "";
                    } else {
                        actual = hasQualityHeader ? AudioQuality.normalize(rawQuality) : normalized;
                    }
                    String contentLengthHeader = connection.getHeaderField("Content-Length");
                    boolean hasContentLength = contentLengthHeader != null && !contentLengthHeader.trim().isEmpty();
                    long contentLength = connection.getContentLengthLong();
                    long total = contentLength;
                    if (status == 206) {
                        HttpRanges.ContentRange range = HttpRanges.parseContentRange(
                                connection.getHeaderField("Content-Range"));
                        if (range != null) {
                            total = range.total;
                            if (contentLength < 0) contentLength = range.end - range.start + 1;
                        }
                    }
                    connection.setReadTimeout(Math.max(1_000, bodyReadTimeoutMs));
                    InputStream input = connection.getInputStream();
                    return new StreamConnection(connection, input, HttpRanges.normalizedMime(contentType),
                            contentLength, total, actual, status, hasQualityHeader, hasContentLength, rawQuality);
                }
                HttpStatusException failure = httpError(connection, status, null);
                connection.disconnect();
                if (status == 401) {
                    expire();
                    throw new SessionExpiredException();
                }
                throw failure;
            } catch (SessionExpiredException | HttpStatusException failure) {
                if (connection != null) connection.disconnect();
                throw failure;
            } catch (IOException failure) {
                if (connection != null) connection.disconnect();
                throw failure;
            }
        }
        throw new SessionExpiredException();
    }

    /**
     * 抓取封面原图（同源 /covers/ 或 /custom-covers/，无鉴权）。404/非图片/过大返回 null；
     * 其他网络/服务错误抛 IOException，交给调用方决定是否重试。
     */
    byte[] fetchCover(String coverPath, Network network) throws IOException {
        checkOnlineForTests();
        String resolved = Endpoint.resolveCover(coverPath);
        if (resolved == null) return null;
        URL url = new URL(resolved);
        HttpURLConnection connection = openConnection(url, network);
        try {
            connection.setReadTimeout(COVER_READ_TIMEOUT_MS);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept", "image/*");
            int status = connection.getResponseCode();
            if (status == 404) return null;
            if (status != 200) throw new HttpStatusException(status, "");
            String contentType = connection.getContentType();
            if (contentType != null && !contentType.toLowerCase(Locale.ROOT).startsWith("image/")) return null;
            long declared = connection.getContentLengthLong();
            if (declared > MAX_COVER_BYTES) return null;
            try (InputStream input = connection.getInputStream()) {
                return readBytesLimited(input, MAX_COVER_BYTES);
            }
        } finally {
            connection.disconnect();
        }
    }

    // ───────────────────────── 鉴权请求 ─────────────────────────

    private Object authorizedValue(String method, String path, JSONObject body, boolean queryToken, Network network)
            throws IOException {
        Tokens current = tokens;
        if (current == null) throw new SessionExpiredException();
        URL url = queryToken ? Endpoint.api(path, "token", current.access) : Endpoint.api(path);
        Raw raw = send(url, method, body, queryToken ? null : current.access, network);
        if (raw.status == 401) {
            String refreshed = refreshAccess(current.access, network);
            URL retryUrl = queryToken ? Endpoint.api(path, "token", refreshed) : Endpoint.api(path);
            raw = send(retryUrl, method, body, queryToken ? null : refreshed, network);
            if (raw.status == 401) {
                expire();
                throw new SessionExpiredException();
            }
        }
        checkStatus(raw);
        if (raw.body.trim().isEmpty()) return new JSONObject();
        return parseJson(raw.body);
    }

    private String refreshAccess(String failedAccess, Network network) throws IOException {
        synchronized (refreshLock) {
            Tokens current = tokens;
            if (current == null) throw new SessionExpiredException();
            if (failedAccess != null && !failedAccess.equals(current.access)) return current.access;
            Raw raw = send(Endpoint.api("/api/auth/refresh"), "POST",
                    json("refresh_token", current.refresh), null, network);
            if (raw.status == 401 || raw.status == 403 || raw.status == 404) {
                expire();
                throw new SessionExpiredException();
            }
            checkStatus(raw);
            Tokens next = Tokens.parse(objectValue(parseJson(raw.body)));
            if (next == null) throw new IOException("服务器未返回有效的登录状态。");
            tokens = next;
            try {
                auth.saveTokens(next);
            } catch (IOException ignored) {
                // 刷新后的令牌已在内存生效；写入失败不应中断当前请求，重启后重新登录即可。
            }
            return next.access;
        }
    }

    private void expire() {
        tokens = null;
        userId = 0;
        username = "";
        auth.clear();
    }

    // ───────────────────────── HTTP 基础 ─────────────────────────

    private Raw send(URL url, String method, JSONObject body, String bearer, Network network) throws IOException {
        checkOnlineForTests();
        if (!Endpoint.allowed(url)) throw new IOException("服务地址未被允许。");
        HttpURLConnection connection = openConnection(url, network);
        try {
            connection.setReadTimeout(JSON_READ_TIMEOUT_MS);
            connection.setRequestMethod(method);
            connection.setRequestProperty("Accept", "application/json");
            if (bearer != null) connection.setRequestProperty("Authorization", "Bearer " + bearer);
            if (body != null) {
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                // JSON 请求体都很小，使用默认缓冲写而不是流式写：
                // JDK/部分 Android 实现下，流式 POST 收到 401 时会丢弃错误响应体（HttpRetryException），
                // 导致无法读取服务端的 detail 文案。
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(payload);
                    output.flush();
                }
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String text = stream == null ? "" : readLimited(stream, status >= 400 ? MAX_ERROR_BYTES : MAX_JSON_BYTES);
            return new Raw(status, text);
        } finally {
            connection.disconnect();
        }
    }

    private HttpURLConnection openConnection(URL url, Network network) throws IOException {
        HttpURLConnection connection;
        try {
            connection = connectionFactory.open(url, network);
        } catch (SecurityException denied) {
            throw new IOException("无法使用 Wi-Fi 网络建立连接。", denied);
        }
        if (connection == null) throw new IOException("无法建立网络连接。");
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestProperty("User-Agent", USER_AGENT);
        connection.setRequestProperty("Accept-Encoding", "identity");
        return connection;
    }

    private static void checkStatus(Raw raw) throws HttpStatusException {
        if (raw.status >= 200 && raw.status < 300) return;
        throw new HttpStatusException(raw.status, errorDetail(raw.body));
    }

    private HttpStatusException httpError(HttpURLConnection connection, int status, String fallback) {
        String body = "";
        try (InputStream error = connection.getErrorStream()) {
            if (error != null) body = readLimited(error, MAX_ERROR_BYTES);
        } catch (IOException ignored) {
            // 使用状态码兜底。
        }
        String detail = errorDetail(body);
        return new HttpStatusException(status, detail.isEmpty() ? fallback : detail);
    }

    private static Object parseJson(String body) throws IOException {
        try {
            return new JSONTokener(body).nextValue();
        } catch (JSONException invalid) {
            throw new IOException("服务器返回的数据格式有误。", invalid);
        }
    }

    private static JSONObject objectValue(Object value) throws IOException {
        if (value instanceof JSONObject) return (JSONObject) value;
        throw new IOException("服务器返回的数据格式有误。");
    }

    private static String errorDetail(String body) {
        if (body == null || body.trim().isEmpty()) return "";
        try {
            Object parsed = new JSONTokener(body).nextValue();
            if (!(parsed instanceof JSONObject)) return "";
            Object detail = ((JSONObject) parsed).opt("detail");
            if (detail instanceof String) return ((String) detail).trim();
            if (detail instanceof JSONObject) {
                JSONObject object = (JSONObject) detail;
                String message = Json.text(object, "message");
                if (message.isEmpty()) message = Json.text(object, "reason");
                return message.trim();
            }
            if (detail instanceof JSONArray) {
                JSONArray array = (JSONArray) detail;
                for (int i = 0; i < array.length(); i++) {
                    Object item = array.opt(i);
                    if (item instanceof String) return ((String) item).trim();
                    if (item instanceof JSONObject) {
                        String message = Json.text((JSONObject) item, "msg");
                        if (message.isEmpty()) message = Json.text((JSONObject) item, "message");
                        if (!message.isEmpty()) return message.trim();
                    }
                }
            }
        } catch (JSONException ignored) {
            // 非 JSON 错误体没有可展示的 detail。
        }
        return "";
    }

    private static String readLimited(InputStream input, int maxBytes) throws IOException {
        try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8 * 1024];
            int read;
            int total = 0;
            while ((read = stream.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) throw new IOException("服务器返回的数据过大。");
                output.write(buffer, 0, read);
            }
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static byte[] readBytesLimited(InputStream input, int maxBytes) throws IOException {
        try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8 * 1024];
            int read;
            int total = 0;
            while ((read = stream.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) return null;
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    private static JSONObject json(Object... pairs) {
        JSONObject object = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) object.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException error) {
            throw new IllegalArgumentException(error);
        }
        return object;
    }

    static String describe(Throwable error) {
        if (error instanceof SessionExpiredException) return "登录已过期，请重新登录。";
        if (error instanceof HttpStatusException) {
            HttpStatusException failure = (HttpStatusException) error;
            String message = failure.getMessage() == null ? "" : failure.getMessage().trim();
            if ("Invalid username or password".equals(message)) return "用户名或密码错误。";
            if ("Account is disabled".equals(message)) return "账号已被禁用。";
            if ("Invalid or expired refresh token".equals(message)) return "登录已过期，请重新登录。";
            if ("Audio quality is temporarily unavailable".equals(message)) return "所选音质暂不可用，请稍后重试或切换原声。";
            if ("Song not found".equals(message)) return "歌曲不存在或已被移除。";
            if ("File missing on disk".equals(message)) return "音频文件不存在。";
            if (message.matches(".*[\\u4E00-\\u9FFF].*")) return message;
            return "服务器请求失败（HTTP " + failure.status + "）。";
        }
        if (error instanceof SSLException) return "服务器证书验证失败。";
        if (error instanceof SocketTimeoutException) return "连接超时，请检查网络后重试。";
        if (error instanceof UnknownHostException || error instanceof ConnectException) {
            return "无法连接 MusicCloud 服务器，请检查网络后重试。";
        }
        String message = error == null ? "" : error.getMessage();
        if (message != null && message.matches(".*[\\u4E00-\\u9FFF].*")) return message;
        return "请求失败，请检查网络后重试。";
    }

    private static final class Raw {
        final int status;
        final String body;

        Raw(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    /** 打开的音频响应；调用方必须 close()。 */
    static final class StreamConnection implements Closeable {
        final HttpURLConnection connection;
        final InputStream input;
        final String mime;
        final long contentLength;
        final long totalLength;
        final String actualQuality;
        final int status;
        final boolean hasQualityHeader;
        final boolean hasContentLength;
        final String rawQuality;
        private volatile boolean closed;

        StreamConnection(HttpURLConnection connection, InputStream input, String mime,
                         long contentLength, long totalLength, String actualQuality, int status,
                         boolean hasQualityHeader, boolean hasContentLength, String rawQuality) {
            this.connection = connection;
            this.input = input;
            this.mime = mime;
            this.contentLength = contentLength;
            this.totalLength = totalLength;
            this.actualQuality = actualQuality;
            this.status = status;
            this.hasQualityHeader = hasQualityHeader;
            this.hasContentLength = hasContentLength;
            this.rawQuality = rawQuality;
        }

        int percent(long bytes) {
            if (totalLength <= 0) return -1;
            return (int) Math.max(0, Math.min(100, bytes * 100 / totalLength));
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            try {
                input.close();
            } catch (IOException ignored) {
                // 连接随后统一断开。
            }
            connection.disconnect();
        }
    }
}
