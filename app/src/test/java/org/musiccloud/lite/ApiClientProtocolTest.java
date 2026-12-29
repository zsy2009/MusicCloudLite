package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 真实 HTTP 协议集成测试：进程内启动一个最小 MusicCloud 服务（纯 ServerSocket，无第三方依赖），
 * 验证登录、Bearer/query token 两种鉴权、401 自动 refresh、refresh 轮换、503、
 * 服务端静默回退 original、Range，以及 MediaItem URI 不含 token。
 *
 * 默认构建指向生产地址时会自动跳过；完整验证命令：
 *   gradle :app:testDebugUnitTest -PmusiccloudLiteApiBaseUrl=http://127.0.0.1:18081/
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class ApiClientProtocolTest {
    private static final String BASE = "http://127.0.0.1:18081/";
    private static final int PORT = 18081;
    private static final int AUDIO_SIZE = 65_536;
    private static final byte[] AUDIO = audioBytes();

    private final Object authLock = new Object();
    private String access = "access-1";
    private String refresh = "refresh-1";
    private int serial = 1;
    private boolean accessValid = true;
    private boolean refreshValid = true;
    private int refreshes;
    private int lyricsRequests;
    private final List<String> streamRequests = Collections.synchronizedList(new ArrayList<>());

    private ServerSocket serverSocket;
    private Thread serverThread;
    private volatile boolean running;

    private MemoryVault vault;
    private ApiClient api;

    @Before
    public void setUp() throws Exception {
        Assume.assumeTrue("需要以 -PmusiccloudLiteApiBaseUrl=http://127.0.0.1:18081/ 构建测试变体",
                BASE.equals(BuildConfig.API_BASE_URL));
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress("127.0.0.1", PORT));
        running = true;
        serverThread = new Thread(this::acceptLoop, "lite-protocol-test-server");
        serverThread.setDaemon(true);
        serverThread.start();
        vault = new MemoryVault();
        api = new ApiClient(vault);
    }

    @After
    public void tearDown() throws Exception {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // 已关闭。
            }
            serverSocket = null;
        }
        if (serverThread != null) {
            serverThread.join(2000);
            serverThread = null;
        }
    }

    @Test
    public void signInParsesProfileAndCatalogWithDefensiveFallbacks() throws Exception {
        api.signIn(" lite ", "test1234");
        assertTrue(api.hasLocalSession());
        assertEquals(42, api.userId());
        assertEquals("lite", api.username());
        assertEquals("access-2", vault.readTokens().access);
        assertEquals("refresh-2", vault.readTokens().refresh);

        List<Song> songs = api.songs();
        assertEquals(2, songs.size());
        Song first = songs.get(0);
        assertEquals(101, first.id);
        assertEquals("晨雾", first.title);
        assertEquals("林间电台、北岸", first.artist);
        assertEquals("清晨", first.album);
        assertEquals("/covers/cover_101.png", first.cover);
        assertEquals(8_000, first.durationMs);
        assertTrue(first.matches("林间"));
        assertTrue(first.matches("清晨"));
        assertFalse(first.matches("不存在"));
        assertEquals("林间电台、北岸 · 清晨", first.subtitle());

        Song second = songs.get(1);
        assertEquals(102, second.id);
        assertEquals("未知歌曲", second.title);
        assertEquals("未知歌手", second.artist);
        assertEquals("", second.album);
        assertEquals("", second.cover);
        assertEquals(8_900, second.durationMs);
        assertEquals("未知歌手", second.subtitle());

        SongInfo info = api.songInfo(101);
        assertEquals("flac", info.codec);
        assertEquals(96_000, info.sampleRate);
        assertEquals(24, info.bitsPerSample);
        assertTrue(info.lossless);
        assertEquals(2, info.available.size());
        assertEquals("original", info.available.get(0));
        assertEquals("high", info.available.get(1));
    }

    @Test
    public void wrongPasswordFailsWithoutSavingASession() {
        try {
            api.signIn("lite", "wrong-password");
            fail("错误密码必须失败");
        } catch (HttpStatusException failure) {
            assertEquals(401, failure.status);
            assertEquals("用户名或密码错误。", ApiClient.describe(failure));
        } catch (Exception unexpected) {
            fail("应抛出 HttpStatusException：" + unexpected);
        }
        assertFalse(api.hasLocalSession());
        assertNull(vault.readTokens());
    }

    @Test
    public void mediaUriNeverContainsTokenAndStreamsSupportRangeAndQualityFallback() throws Exception {
        api.signIn("lite", "test1234");
        String uri = api.streamUri(101, "high", 5).toString();
        assertFalse(uri.contains("token="));
        assertTrue(uri.contains("quality=high"));
        assertTrue(uri.contains("gen=5"));

        try (ApiClient.StreamConnection full = api.openStream(101, "original", -1, -1, 5_000)) {
            assertEquals(200, full.status);
            assertEquals("original", full.actualQuality);
            assertEquals("audio/flac", full.mime);
            assertEquals(AUDIO_SIZE, full.contentLength);
            assertEquals(AUDIO_SIZE, full.totalLength);
            assertEquals(100, full.percent(AUDIO_SIZE));
            assertArrayEquals(AUDIO, readAll(full.input));
        }

        try (ApiClient.StreamConnection range = api.openStream(101, "original", 1024, 2047, 5_000)) {
            assertEquals(206, range.status);
            assertEquals(1024, range.contentLength);
            assertEquals(AUDIO_SIZE, range.totalLength);
            byte[] part = readAll(range.input);
            assertEquals(1024, part.length);
            assertEquals(AUDIO[1024] & 0xFF, part[0] & 0xFF);
            assertEquals(AUDIO[2047] & 0xFF, part[1023] & 0xFF);
            assertTrue(lastStreamRequest().contains("range=1024-2047"));
        }

        // 服务端对不存在的 hires 静默回退 original，客户端以响应头为准。
        try (ApiClient.StreamConnection fallback = api.openStream(101, "hires", -1, -1, 5_000)) {
            assertEquals(200, fallback.status);
            assertEquals("original", fallback.actualQuality);
            assertEquals("audio/flac", fallback.mime);
        }

        try {
            api.openStream(101, "high", -1, -1, 5_000).close();
            fail("503 应抛 HttpStatusException");
        } catch (HttpStatusException failure) {
            assertEquals(503, failure.status);
            assertEquals("所选音质暂不可用，请稍后重试或切换原声。", ApiClient.describe(failure));
        }
        assertTrue(api.streamUri(101, "high", 6).toString().endsWith("quality=high&gen=6"));
    }

    @Test
    public void expiredAccessIsRefreshedOnceAndRotatedTokensArePersisted() throws Exception {
        api.signIn("lite", "test1234");
        assertEquals("access-2", vault.readTokens().access);
        api.songs();

        expireAccess();
        List<Song> songs = api.songs();
        assertEquals(2, songs.size());
        assertEquals(1, refreshes);
        assertEquals("access-3", vault.readTokens().access);
        assertEquals("refresh-3", vault.readTokens().refresh);
        assertTrue(api.hasLocalSession());

        expireAccess();
        try (ApiClient.StreamConnection stream = api.openStream(101, "original", -1, -1, 5_000)) {
            assertEquals(200, stream.status);
        }
        assertEquals(2, refreshes);
        assertEquals("access-4", vault.readTokens().access);
    }

    @Test
    public void invalidRefreshClearsSessionAndThrowsSessionExpired() throws Exception {
        api.signIn("lite", "test1234");
        api.songs();
        expireAll();
        try {
            api.songs();
            fail("refresh 失败必须要求重新登录");
        } catch (SessionExpiredException expected) {
            assertEquals("登录已过期，请重新登录。", ApiClient.describe(expected));
        }
        assertFalse(api.hasLocalSession());
        assertNull(vault.readTokens());
        assertEquals(0, api.userId());
    }

    @Test
    public void lyricsUseBearerOnlyEmptyLyricsAndCoverFetch() throws Exception {
        api.signIn("lite", "test1234");
        assertEquals("[00:00.00]晨雾\n[00:01.00]第二句", api.lyrics(101, null));
        assertEquals("", api.lyrics(102, null));
        assertTrue(lyricsRequests > 0);

        byte[] cover = api.fetchCover("/covers/cover_101.png", null);
        assertNotNull(cover);
        assertTrue(cover.length > 4);
        assertEquals("PNGD", new String(cover, 0, 4, StandardCharsets.US_ASCII));
        assertNull(api.fetchCover("/covers/cover_404.png", null));

        expireAccess();
        // 歌词接口同样走 Bearer + 401 refresh 重放，不能使用 query token。
        assertEquals("[00:00.00]晨雾\n[00:01.00]第二句", api.lyrics(101, null));
        assertEquals(1, refreshes);
        expireAll();
        try {
            api.lyrics(101, null);
            fail("refresh 失效后歌词请求应要求重新登录");
        } catch (SessionExpiredException expected) {
            assertEquals("登录已过期，请重新登录。", ApiClient.describe(expected));
        }
    }

    // ───────────── 极简测试 HTTP 服务 ─────────────

    private void acceptLoop() {
        while (running) {
            try (Socket socket = serverSocket.accept()) {
                socket.setSoTimeout(5_000);
                TestRequest request = readRequest(socket.getInputStream());
                if (request == null) continue;
                TestResponse response;
                try {
                    response = handle(request);
                } catch (Exception failure) {
                    response = json(500, detail("test server error: " + failure));
                }
                writeResponse(socket.getOutputStream(), response);
            } catch (SocketException closed) {
                if (!running) return;
            } catch (IOException ignored) {
                // 单个测试连接失败不应终止测试服务；下一次请求会继续被接受。
            }
        }
    }

    private TestResponse handle(TestRequest request) throws Exception {
        String path = request.path;
        Map<String, String> query = request.query;
        if ("/api/auth/login".equals(path) && "POST".equals(request.method)) {
            JSONObject body = new JSONObject(new String(request.body, StandardCharsets.UTF_8));
            if ("lite".equals(body.optString("username")) && "test1234".equals(body.optString("password"))) {
                synchronized (authLock) {
                    return json(200, issueTokensLocked());
                }
            }
            return json(401, detail("Invalid username or password"));
        }
        if ("/api/auth/refresh".equals(path) && "POST".equals(request.method)) {
            JSONObject body = new JSONObject(new String(request.body, StandardCharsets.UTF_8));
            String token = body.optString("refresh_token");
            synchronized (authLock) {
                if (!refreshValid || !refresh.equals(token)) {
                    return json(401, detail("Invalid or expired refresh token"));
                }
                refreshes++;
                return json(200, issueTokensLocked());
            }
        }
        if ("/api/users/me".equals(path)) {
            String error = bearerError(request);
            if (error != null) return json(401, detail(error));
            JSONObject me = new JSONObject();
            me.put("UserID", 42);
            me.put("Username", "lite");
            me.put("Nickname", "Lite Tester");
            return json(200, me);
        }
        if ("/api/songs".equals(path)) {
            String error = bearerError(request);
            if (error != null) return json(401, detail(error));
            JSONArray songs = new JSONArray();
            JSONObject first = new JSONObject();
            first.put("SongID", 101);
            first.put("Title", "晨雾");
            first.put("Artists", new JSONArray(new String[]{"林间电台", "北岸"}));
            first.put("Album", "清晨");
            first.put("CoverPath", "/covers/cover_101.png");
            first.put("Duration", 8);
            first.put("AddedAt", JSONObject.NULL);
            songs.put(first);
            JSONObject second = new JSONObject();
            second.put("SongID", 102);
            second.put("Title", JSONObject.NULL);
            second.put("Artists", new JSONArray());
            second.put("Album", JSONObject.NULL);
            second.put("CoverPath", JSONObject.NULL);
            second.put("Duration", 8.9);
            songs.put(second);
            return json(200, songs);
        }
        if (path.startsWith("/api/song_info/")) {
            String error = queryTokenError(request);
            if (error != null) return json(401, detail(error));
            String raw = path.substring("/api/song_info/".length());
            if (!"101".equals(raw)) return json(404, detail("Song not found"));
            JSONObject info = new JSONObject();
            info.put("codec_name", "flac");
            info.put("sample_rate", 96_000);
            info.put("bit_rate", 4_608_000);
            info.put("bits_per_sample", 24);
            info.put("is_lossless", true);
            info.put("available_qualities", new JSONArray(new String[]{"original", "high"}));
            return json(200, info);
        }
        if (path.startsWith("/api/stream/")) {
            return handleStream(request);
        }
        if (path.startsWith("/api/lyrics/")) {
            String error = bearerError(request);
            if (error != null) return json(401, detail(error));
            synchronized (authLock) {
                lyricsRequests++;
            }
            String raw = path.substring("/api/lyrics/".length());
            if ("101".equals(raw)) {
                JSONObject object = new JSONObject();
                object.put("song_id", 101);
                object.put("lyrics", "[00:00.00]晨雾\n[00:01.00]第二句");
                object.put("source", "default");
                return json(200, object);
            }
            if ("102".equals(raw)) {
                JSONObject object = new JSONObject();
                object.put("song_id", 102);
                object.put("lyrics", JSONObject.NULL);
                object.put("source", "default");
                return json(200, object);
            }
            return json(404, detail("Song not found"));
        }
        if ("/covers/cover_101.png".equals(path)) {
            return new TestResponse(200, "image/png", "PNGDATA".getBytes(StandardCharsets.US_ASCII));
        }
        if ("/covers/cover_404.png".equals(path)) {
            return json(404, detail("Not Found"));
        }
        return json(404, detail("Not Found"));
    }

    private TestResponse handleStream(TestRequest request) throws Exception {
        Map<String, String> query = request.query;
        String requested = query.getOrDefault("quality", "original");
        if (!AudioQuality.isKnown(requested)) return json(422, detail("invalid quality"));
        String error = queryTokenError(request);
        if (error != null) return json(401, detail(error));
        if (!"101".equals(request.path.substring("/api/stream/".length()))) {
            return json(404, detail("Song not found"));
        }
        if ("high".equals(requested)) {
            return json(503, detail("Audio quality is temporarily unavailable"));
        }
        // 101 只有 original/high；hires 静默回退 original，与原项目后端一致。
        String actual = "high".equals(requested) ? "high" : "original";
        String mime = "high".equals(actual) ? "audio/mpeg" : "audio/flac";
        int start = 0;
        int end = AUDIO.length - 1;
        int status = 200;
        String rangeHeader = request.headers.get("range");
        if (rangeHeader != null) {
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("bytes=(\\d+)-(\\d*)").matcher(rangeHeader.trim());
            if (!matcher.matches()) return json(416, detail("Range not satisfiable"));
            start = Integer.parseInt(matcher.group(1));
            end = matcher.group(2).isEmpty() ? AUDIO.length - 1 : Integer.parseInt(matcher.group(2));
            end = Math.min(end, AUDIO.length - 1);
            if (start > end || start >= AUDIO.length) {
                TestResponse invalid = new TestResponse(416, "application/json; charset=utf-8",
                        detail("Range not satisfiable").toString().getBytes(StandardCharsets.UTF_8));
                invalid.headers.put("Content-Range", "bytes */" + AUDIO.length);
                return invalid;
            }
            status = 206;
        }
        byte[] body = new byte[end - start + 1];
        System.arraycopy(AUDIO, start, body, 0, body.length);
        TestResponse response = new TestResponse(status, mime, body);
        response.headers.put("Accept-Ranges", "bytes");
        response.headers.put("X-MusicCloud-Quality", actual);
        if (status == 206) {
            response.headers.put("Content-Range", "bytes " + start + "-" + end + "/" + AUDIO.length);
        }
        streamRequests.add("quality=" + requested + " actual=" + actual + " range=" + start + "-" + end);
        return response;
    }

    private String bearerError(TestRequest request) {
        String header = request.headers.get("authorization");
        if (header == null || !header.startsWith("Bearer ")) return "Missing authorization header";
        String token = header.substring(7).trim();
        synchronized (authLock) {
            return accessValid && access.equals(token) ? null : "Invalid token";
        }
    }

    private String queryTokenError(TestRequest request) {
        String token = request.query.get("token");
        if (token == null || token.isEmpty()) return "Missing media token";
        synchronized (authLock) {
            return accessValid && access.equals(token) ? null : "Invalid token";
        }
    }

    private JSONObject issueTokensLocked() throws Exception {
        serial++;
        access = "access-" + serial;
        refresh = "refresh-" + serial;
        accessValid = true;
        refreshValid = true;
        JSONObject tokens = new JSONObject();
        tokens.put("access_token", access);
        tokens.put("refresh_token", refresh);
        tokens.put("token_type", "bearer");
        tokens.put("role", "User");
        return tokens;
    }

    private void expireAccess() {
        synchronized (authLock) {
            accessValid = false;
        }
    }

    private void expireAll() {
        synchronized (authLock) {
            accessValid = false;
            refreshValid = false;
        }
    }

    private String lastStreamRequest() {
        synchronized (streamRequests) {
            return streamRequests.isEmpty() ? "" : streamRequests.get(streamRequests.size() - 1);
        }
    }

    private static TestResponse json(int status, Object payload) {
        return new TestResponse(status, "application/json; charset=utf-8",
                payload.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static JSONObject detail(String message) {
        JSONObject object = new JSONObject();
        try {
            object.put("detail", message);
        } catch (org.json.JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return object;
    }

    private static void writeResponse(OutputStream raw, TestResponse response) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(response.status).append(' ').append(reason(response.status)).append("\r\n");
        head.append("Content-Type: ").append(response.contentType).append("\r\n");
        for (Map.Entry<String, String> header : response.headers.entrySet()) {
            head.append(header.getKey()).append(": ").append(header.getValue()).append("\r\n");
        }
        head.append("Content-Length: ").append(response.body.length).append("\r\n");
        head.append("Connection: close\r\n\r\n");
        raw.write(head.toString().getBytes(StandardCharsets.US_ASCII));
        raw.write(response.body);
        raw.flush();
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 206: return "Partial Content";
            case 401: return "Unauthorized";
            case 404: return "Not Found";
            case 416: return "Range Not Satisfiable";
            case 422: return "Unprocessable Entity";
            case 503: return "Service Unavailable";
            default: return "Error";
        }
    }

    private static TestRequest readRequest(InputStream raw) throws IOException {
        BufferedInputStream input = new BufferedInputStream(raw);
        String requestLine = readLine(input);
        if (requestLine == null || requestLine.isEmpty()) return null;
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) return null;
        Map<String, String> headers = new HashMap<>();
        while (true) {
            String line = readLine(input);
            if (line == null || line.isEmpty()) break;
            int colon = line.indexOf(':');
            if (colon > 0) headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    line.substring(colon + 1).trim());
        }
        int length = 0;
        try {
            length = Math.max(0, Integer.parseInt(headers.getOrDefault("content-length", "0")));
        } catch (NumberFormatException ignored) {
            length = 0;
        }
        byte[] body = new byte[length];
        int read = 0;
        while (read < length) {
            int count = input.read(body, read, length - read);
            if (count == -1) break;
            read += count;
        }
        String target = parts[1];
        String path = target;
        Map<String, String> query = new HashMap<>();
        int question = target.indexOf('?');
        if (question >= 0) {
            path = target.substring(0, question);
            for (String pair : target.substring(question + 1).split("&")) {
                int equals = pair.indexOf('=');
                String key = equals >= 0 ? pair.substring(0, equals) : pair;
                String value = equals >= 0 ? pair.substring(equals + 1) : "";
                query.put(URLDecoder.decode(key, StandardCharsets.UTF_8), URLDecoder.decode(value, StandardCharsets.UTF_8));
            }
        }
        return new TestRequest(parts[0], path, query, headers, body);
    }

    private static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int previous = -1;
        while (true) {
            int current = input.read();
            if (current == -1) return buffer.size() == 0 ? null : buffer.toString(StandardCharsets.UTF_8.name());
            if (current == '\n') {
                byte[] bytes = buffer.toByteArray();
                int length = bytes.length;
                if (length > 0 && bytes[length - 1] == '\r') length--;
                return new String(bytes, 0, length, StandardCharsets.UTF_8);
            }
            buffer.write(current);
            previous = current;
            if (buffer.size() > 32 * 1024) throw new IOException("HTTP header too large");
        }
    }

    private static byte[] audioBytes() {
        byte[] bytes = new byte[AUDIO_SIZE];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) ((i * 31 + 7) & 0xFF);
        return bytes;
    }

    private static byte[] readAll(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
        return output.toByteArray();
    }

    private static void assertArrayEquals(byte[] expected, byte[] actual) {
        assertEquals(expected.length, actual.length);
        for (int i = 0; i < expected.length; i++) {
            if (expected[i] != actual[i]) fail("音频字节不一致 @" + i);
        }
    }

    private static final class TestRequest {
        final String method;
        final String path;
        final Map<String, String> query;
        final Map<String, String> headers;
        final byte[] body;

        TestRequest(String method, String path, Map<String, String> query,
                    Map<String, String> headers, byte[] body) {
            this.method = method;
            this.path = path;
            this.query = query;
            this.headers = headers;
            this.body = body;
        }
    }

    private static final class TestResponse {
        final int status;
        final String contentType;
        final byte[] body;
        final Map<String, String> headers = new LinkedHashMap<>();

        TestResponse(int status, String contentType, byte[] body) {
            this.status = status;
            this.contentType = contentType;
            this.body = body;
        }
    }

    private static final class MemoryVault implements SessionVault {
        private Tokens tokens;
        private long userId;
        private String username = "";

        @Override
        public Tokens readTokens() {
            return tokens;
        }

        @Override
        public long readUserId() {
            return userId;
        }

        @Override
        public String readUsername() {
            return username;
        }

        @Override
        public void saveSession(Tokens tokens, long userId, String username) {
            this.tokens = tokens;
            this.userId = userId;
            this.username = username;
        }

        @Override
        public void saveTokens(Tokens tokens) {
            this.tokens = tokens;
        }

        @Override
        public void saveProfile(long userId, String username) {
            this.userId = userId;
            this.username = username;
        }

        @Override
        public void clear() {
            tokens = null;
            userId = 0;
            username = "";
        }
    }
}
