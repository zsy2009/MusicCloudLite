package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.ContentValues;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowNetworkCapabilities;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;

/**
 * PlaybackService 集成测试（Robolectric API 28 + mock_server）：
 *  - 本地原声优先、旧版低音质保留、在线偏好独立、主动切换在线音质不删除缓存；
 *  - 在线流失败临时回退本地（cacheFallback）保留进度与暂停意图，后续 B 曲恢复在线；
 *  - 503 降级 original 不修改偏好；
 *  - 本地/在线加载真实 ExoPlayer（WAV）。
 *
 * 需要先启动：python tools/mock_server.py --port 18080 --throttle-ms 5
 * 然后：gradle :app:testDebugUnitTest -PmusiccloudLiteApiBaseUrl=http://127.0.0.1:18080/ --tests '*PlaybackServiceIntegrationTest'
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class PlaybackServiceIntegrationTest {
    private static final String BASE = "http://127.0.0.1:18080/";
    private static final long OWNER = 42;

    private Context app;
    private DownloadStore store;
    private ServiceController<PlaybackService> controller;
    private PlaybackService service;
    private final AtomicReference<PlayerSnapshot> latest = new AtomicReference<>();

    @Before
    public void setUp() throws Exception {
        Assume.assumeTrue("需要以 -PmusiccloudLiteApiBaseUrl=http://127.0.0.1:18080/ 构建测试变体",
                BASE.equals(BuildConfig.API_BASE_URL));
        Assume.assumeTrue("需要先启动 python tools/mock_server.py --port 18080", serverReachable());
        app = RuntimeEnvironment.getApplication();
        DownloadStore.resetForTests();
        ImageLoader.resetForTests();
        ConnectivityManager connectivity = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network active = connectivity.getActiveNetwork();
        if (active != null) {
            NetworkCapabilities capabilities = ShadowNetworkCapabilities.newInstance();
            Shadows.shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            Shadows.shadowOf(connectivity).setNetworkCapabilities(active, capabilities);
        }
        app.deleteDatabase("lite_cache.db");
        deleteRecursively(CacheStorage.ownerDirectory(app, OWNER));
        deleteRecursively(new File(app.getFilesDir(), OfflineAssets.ROOT));
        app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).edit().clear().commit();
        setMockSlow(0);
        MemoryVault vault = new MemoryVault();
        ApiClient api = new ApiClient(vault);
        api.signIn("lite", "test1234");
        ApiClient.setForTests(api);
        store = DownloadStore.get(app);
        store.deleteAll(OWNER);
    }

    @After
    public void tearDown() {
        try {
            setMockSlow(0);
        } catch (Exception ignored) {
            // mock 可能已停止。
        }
        try {
            if (controller != null) controller.destroy();
        } catch (RuntimeException ignored) {
            // 已销毁。
        }
        if (store != null) {
            try {
                store.deleteAll(OWNER);
            } catch (RuntimeException ignored) {
                // 测试环境可能已关闭数据库。
            }
        }
        if (app != null) {
            deleteRecursively(CacheStorage.ownerDirectory(app, OWNER));
            deleteRecursively(new File(app.getFilesDir(), OfflineAssets.ROOT));
        }
        ApiClient.setForTests(null);
        DownloadStore.resetForTests();
    }

    @Test
    public void playsCachedWavPausesResumesSeeksAndStops() throws Exception {
        CacheEntry original = seed(101, "晨雾", "original", "original", 2.0);
        start();
        Song song = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 2_000);
        service.play(Collections.singletonList(song), 0, "original", true);
        waitFor(() -> {
            PlayerSnapshot state = latest.get();
            return state != null && (!state.error.isEmpty() || state.playing);
        }, 15_000);
        PlayerSnapshot playing = latest.get();
        assertEquals("播放不应报错：" + playing.error, "", playing.error);
        assertTrue("应进入 playing 状态", playing.playing);
        assertTrue("默认应使用本地原声缓存", playing.usingCache);
        assertTrue(playing.localOriginal());
        assertEquals("original", playing.actualQuality);
        assertEquals("original", playing.requestedQuality);
        assertEquals("晨雾", playing.song.title);
        assertEquals(1, playing.queueSize);
        assertEquals(2_000, playing.durationMs);
        assertEquals(original.id, playing.localEntryId);
        assertEquals("audio/wav", playing.localMime);
        assertEquals("WAV", playing.localFormatLabel());
        assertTrue(playing.queueCacheOnly);
        assertFalse(playing.cacheFallback);

        service.toggle();
        waitFor(() -> latest.get() != null && !latest.get().playing && !latest.get().playWhenReady, 5_000);
        assertFalse(latest.get().playing);
        assertTrue("暂停不应产生播放错误：" + latest.get().error, latest.get().error.isEmpty());

        service.toggle();
        waitFor(() -> latest.get() != null && latest.get().playing, 10_000);
        assertTrue(latest.get().playing);
        assertEquals("", latest.get().error);

        service.seekTo(500);
        waitFor(() -> latest.get() != null && latest.get().positionMs >= 400, 5_000);

        service.stopPlayback();
        waitFor(() -> latest.get() != null && latest.get().idle(), 5_000);
        assertTrue(latest.get().idle());
        assertFalse(latest.get().usingCache);
        assertFalse(latest.get().queueCacheOnly);
    }

    @Test
    public void streamsOriginalWavOverHttpAndReportsActualQuality() throws Exception {
        start();
        Song song = new Song(105, "褪色照片", "远山", "回声", "/covers/cover_105.png", 8_000);
        service.play(Collections.singletonList(song), 0, "original", false);
        waitFor(() -> {
            PlayerSnapshot state = latest.get();
            return state != null && (!state.error.isEmpty() || state.playing);
        }, 25_000);
        PlayerSnapshot playing = latest.get();
        assertEquals("在线播放不应报错：" + playing.error, "", playing.error);
        assertTrue("应开始在线播放", playing.playing);
        assertFalse("在线流不应标记为离线缓存", playing.usingCache);
        assertFalse(playing.cacheFallback);
        assertEquals(105, playing.song.id);
        assertEquals("original", playing.requestedQuality);
        assertEquals("original", playing.actualQuality);
        assertEquals("original", playing.onlinePreference);
        assertEquals(8_000, playing.durationMs);
        assertEquals(-1, playing.localEntryId);

        service.stopPlayback();
        waitFor(() -> latest.get() != null && latest.get().idle(), 5_000);
    }

    @Test
    public void localOriginalPreferredWhenOnlinePrefIsHighAndManualOnlineSwitchKeepsOriginalCache() throws Exception {
        CacheEntry original = seed(115, "在线切换测试", "original", "original", 2.0);
        start();
        Song song = new Song(115, "在线切换测试", "测试", "异常", "/covers/cover_102.png", 2_000);
        service.play(Collections.singletonList(song), 0, "high", false);
        waitFor(() -> {
            PlayerSnapshot state = latest.get();
            return state != null && (state.playing || !state.error.isEmpty());
        }, 15_000);
        PlayerSnapshot local = latest.get();
        assertEquals("默认优先有效本地原声，不受在线偏好影响：" + local.error, "", local.error);
        assertTrue(local.usingCache);
        assertTrue(local.localOriginal());
        assertEquals(original.id, local.localEntryId);
        assertEquals("high", local.onlinePreference);

        // 主动切到在线高品质：当前曲强制在线流，保持进度/播放，不删除或改写本地原声。
        service.selectOnlineQuality(115, "high");
        waitFor(() -> {
            PlayerSnapshot state = latest.get();
            return state != null && !state.usingCache && "high".equals(state.requestedQuality)
                    && "high".equals(state.actualQuality) && (state.playing || !state.error.isEmpty());
        }, 25_000);
        PlayerSnapshot online = latest.get();
        assertEquals("主动切换在线音质不应报错：" + online.error, "", online.error);
        assertFalse(online.usingCache);
        assertTrue(online.playing);
        assertEquals("high", online.requestedQuality);
        assertEquals("high", online.actualQuality);
        assertEquals("high", online.onlinePreference);
        assertEquals(-1, online.localEntryId);
        CacheEntry stillCached = store.find(OWNER, original.id);
        assertNotNull("本地原声记录必须保留", stillCached);
        assertEquals(CacheEntry.DONE, stillCached.state);
        assertTrue("本地原声文件必须保留", new File(original.path).isFile());
        JSONArray log = mockStreamLog();
        boolean sawHigh = false;
        for (int i = 0; i < log.length(); i++) {
            JSONObject record = log.getJSONObject(i);
            if (record.optInt("song") == 115 && "high".equals(record.optString("requested"))) sawHigh = true;
        }
        assertTrue("应真实请求在线 high", sawHigh);

        // 选择本地原声：切回本地，在线偏好仍保持 high。
        service.selectLocalEntry(115, original.id);
        waitFor(() -> {
            PlayerSnapshot state = latest.get();
            return state != null && state.usingCache && state.localEntryId == original.id
                    && state.localOriginal() && (state.playing || !state.error.isEmpty());
        }, 15_000);
        PlayerSnapshot back = latest.get();
        assertEquals("切回本地原声不应报错：" + back.error, "", back.error);
        assertTrue(back.usingCache);
        assertTrue(back.localOriginal());
        assertEquals("high", back.onlinePreference);
        assertTrue(back.playing);
        service.stopPlayback();
        waitFor(() -> latest.get() != null && latest.get().idle(), 5_000);
    }

    @Test
    public void missingCachedFileIsLazilyValidatedThenFallsBackToOnline() throws Exception {
        CacheEntry original = seed(101, "晨雾", "original", "original", 2.0);
        assertTrue("测试前提：缓存文件先被外部删除", new File(original.path).delete());
        assertFalse(new File(original.path).exists());
        assertNotNull("索引尚未对账时仍为 DONE", store.find(OWNER, original.id));
        start();

        Song song = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 2_000);
        service.play(Collections.singletonList(song), 0, "original", false);
        // 主线程不预检文件：先按索引尝试本地候选，ExoPlayer 加载失败后回退在线流。
        waitFor(() -> {
            PlayerSnapshot state = latest.get();
            return state != null && state.song != null && state.song.id == 101
                    && !state.usingCache && state.error.isEmpty() && state.playing;
        }, 25_000);
        PlayerSnapshot playing = latest.get();
        assertFalse("失效本地文件不得继续冒充正在播放缓存", playing.usingCache);
        assertFalse("在线回退不应标记为旧版缓存回退", playing.cacheFallback);
        assertEquals("", playing.error);
        assertEquals("original", playing.actualQuality);
        assertEquals("original", playing.requestedQuality);
        assertEquals(-1, playing.localEntryId);
        service.stopPlayback();
        waitFor(() -> latest.get() != null && latest.get().idle(), 5_000);
    }

    @Test
    public void nonOriginal503FallsBackToOriginalWithoutChangingPreference() throws Exception {
        start();
        Song song = new Song(105, "褪色照片", "远山", "回声", "/covers/cover_105.png", 8_000);
        service.play(Collections.singletonList(song), 0, "high", false);
        waitFor(() -> {
            PlayerSnapshot state = latest.get();
            return state != null && ("original".equals(state.actualQuality) && state.playing
                    || !state.error.isEmpty());
        }, 25_000);
        PlayerSnapshot state = latest.get();
        assertEquals("503 降级后不应报错：" + state.error, "", state.error);
        assertTrue(state.playing);
        assertFalse(state.usingCache);
        assertEquals("high", state.onlinePreference);
        assertEquals("original", state.requestedQuality);
        assertEquals("original", state.actualQuality);
        service.stopPlayback();
        waitFor(() -> latest.get() != null && latest.get().idle(), 5_000);
    }

    @Test
    public void fallbackPreservesPauseAndAutoNextStreamsUncachedSong() throws Exception {
        CacheEntry legacy = seed(114, "慢速失败", "high", "high", 2.0);
        start();
        Song a = new Song(114, "慢速失败", "测试", "异常", "", 2_000);
        Song b = new Song(105, "褪色照片", "远山", "回声", "/covers/cover_105.png", 8_000);
        service.play(Arrays.asList(a, b), 0, "original", false);
        // A 曲没有原声，只有旧版低音质缓存 -> 在线 original；在 700ms 失败前暂停。
        waitFor(() -> latest.get() != null && !latest.get().idle() && latest.get().playWhenReady && latest.get().error.isEmpty(), 5_000);
        service.toggle();
        waitFor(() -> {
            PlayerSnapshot state = latest.get();
            return state != null && state.usingCache && state.cacheFallback && !state.playWhenReady && !state.playing;
        }, 15_000);
        PlayerSnapshot pausedFallback = latest.get();
        assertEquals("回退本地后应保持暂停意图", false, pausedFallback.playWhenReady);
        assertFalse("回退本地后不得突然开播", pausedFallback.playing);
        assertEquals("", pausedFallback.error);
        assertTrue(pausedFallback.usingCache);
        assertTrue(pausedFallback.cacheFallback);
        assertFalse(pausedFallback.localOriginal());
        assertEquals("high", pausedFallback.actualQuality);
        assertEquals(legacy.id, pausedFallback.localEntryId);
        assertEquals("original", pausedFallback.onlinePreference);

        // 继续播放本地 A；播完自动下一首 B（无缓存）必须恢复在线播放。
        service.toggle();
        waitFor(() -> latest.get() != null && latest.get().playing && latest.get().usingCache, 8_000);
        waitFor(() -> {
            PlayerSnapshot state = latest.get();
            return state != null && state.song != null && state.song.id == 105
                    && !state.usingCache && state.error.isEmpty() && state.playing;
        }, 25_000);
        PlayerSnapshot bState = latest.get();
        assertEquals(105, bState.song.id);
        assertFalse("自动下一首 B 应在线播放", bState.usingCache);
        assertFalse(bState.cacheFallback);
        assertEquals("original", bState.requestedQuality);
        service.stopPlayback();
        waitFor(() -> latest.get() != null && latest.get().idle(), 5_000);
    }

    @Test
    public void manualNextAfterFallbackStreamsUncachedSong() throws Exception {
        seed(114, "慢速失败", "high", "high", 2.0);
        start();
        Song a = new Song(114, "慢速失败", "测试", "异常", "", 2_000);
        Song b = new Song(105, "褪色照片", "远山", "回声", "/covers/cover_105.png", 8_000);
        service.play(Arrays.asList(a, b), 0, "original", false);
        waitFor(() -> {
            PlayerSnapshot state = latest.get();
            return state != null && state.usingCache && state.cacheFallback && state.playing;
        }, 20_000);
        assertTrue("A 曲应临时回退本地低音质缓存", latest.get().usingCache);
        service.next();
        waitFor(() -> {
            PlayerSnapshot state = latest.get();
            return state != null && state.song != null && state.song.id == 105
                    && !state.usingCache && state.error.isEmpty() && state.playing;
        }, 25_000);
        PlayerSnapshot bState = latest.get();
        assertFalse("手动下一首 B 应在线播放，不受 A 回退的 forceCache 影响", bState.usingCache);
        assertFalse(bState.cacheFallback);
        assertEquals("original", bState.requestedQuality);
        assertEquals("original", bState.onlinePreference);
        service.stopPlayback();
        waitFor(() -> latest.get() != null && latest.get().idle(), 5_000);
    }

    // ───────────────────────── 辅助 ─────────────────────────

    private void start() {
        controller = Robolectric.buildService(PlaybackService.class);
        service = controller.create().get();
        service.setListener(latest::set);
        assertNotNull(latest.get());
        assertTrue(latest.get().idle());
    }

    private CacheEntry seed(long songId, String title, String requestedQuality, String actualQuality, double seconds)
            throws Exception {
        CacheStorage.ensureOwnerDirectory(app, OWNER);
        File wav = new File(CacheStorage.ownerDirectory(app, OWNER), songId + "_" + requestedQuality + ".wav");
        writeWav(wav, seconds);
        Song song = new Song(songId, title, "测试歌手", "测试专辑", "", Math.round(seconds * 1000));
        int result = store.enqueueOriginal(OWNER, song, CacheLocation.INTERNAL);
        assertEquals(DownloadStore.ENQUEUE_ADDED, result);
        CacheEntry queued = store.nextQueued(OWNER);
        assertNotNull(queued);
        assertEquals(songId, queued.songId);
        assertTrue(store.markRunning(OWNER, queued.id, "original"));
        assertTrue(store.finishDone(OWNER, queued.id, wav.getAbsolutePath(), wav.length(), "audio/wav", actualQuality));
        if (!"original".equals(requestedQuality)) {
            SQLiteDatabase db = store.getWritableDatabase();
            ContentValues values = new ContentValues();
            values.put("quality", requestedQuality);
            db.update("cache", values, "id=?", new String[]{Long.toString(queued.id)});
        }
        return store.find(OWNER, queued.id);
    }

    private void waitFor(Condition condition, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(40));
            if (condition.ok()) return;
            Thread.sleep(25);
        }
        PlayerSnapshot state = latest.get();
        fail("等待播放状态超时：" + (state == null ? "null" : "song=" + (state.song == null ? "null" : state.song.id)
                + " playing=" + state.playing + " pwr=" + state.playWhenReady + " cache=" + state.usingCache
                + " fallback=" + state.cacheFallback + " req=" + state.requestedQuality
                + " actual=" + state.actualQuality + " error=" + state.error + " pos=" + state.positionMs
                + " | " + (service == null ? "service=null" : service.debugErrorStateForTests())));
    }

    private interface Condition {
        boolean ok();
    }

    private static void writeWav(File target, double seconds) throws IOException {
        int sampleRate = 44_100;
        int samples = (int) (sampleRate * seconds);
        int dataSize = samples * 2;
        ByteBuffer buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(36 + dataSize);
        buffer.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buffer.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(16);
        buffer.putShort((short) 1);
        buffer.putShort((short) 1);
        buffer.putInt(sampleRate);
        buffer.putInt(sampleRate * 2);
        buffer.putShort((short) 2);
        buffer.putShort((short) 16);
        buffer.put("data".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(dataSize);
        for (int i = 0; i < samples; i++) {
            double t = (double) i / sampleRate;
            short value = (short) (Math.sin(2 * Math.PI * 440 * t) * 8_000);
            buffer.putShort(value);
        }
        try (FileOutputStream output = new FileOutputStream(target)) {
            output.write(buffer.array());
        }
    }

    private static String readBody(HttpURLConnection connection) throws IOException {
        InputStream input = connection.getResponseCode() >= 400 ? connection.getErrorStream() : connection.getInputStream();
        if (input == null) return "";
        try (InputStream stream = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = stream.read(buffer)) != -1) output.write(buffer, 0, read);
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    private JSONArray mockStreamLog() throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(BASE + "mock/state").openConnection();
        connection.setConnectTimeout(2_000);
        connection.setReadTimeout(2_000);
        try {
            assertEquals(200, connection.getResponseCode());
            return new JSONObject(readBody(connection)).optJSONArray("stream_log");
        } finally {
            connection.disconnect();
        }
    }

    private void setMockSlow(int ms) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(BASE + "mock/slow").openConnection();
        connection.setConnectTimeout(2_000);
        connection.setReadTimeout(2_000);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        try (OutputStream output = connection.getOutputStream()) {
            output.write(("{\"ms\":" + ms + "}").getBytes(StandardCharsets.UTF_8));
        }
        try {
            connection.getResponseCode();
        } finally {
            connection.disconnect();
        }
    }

    private static boolean serverReachable() {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(BASE + "api/songs").openConnection();
            connection.setConnectTimeout(1_500);
            connection.setReadTimeout(1_500);
            connection.setInstanceFollowRedirects(false);
            return connection.getResponseCode() == 401;
        } catch (IOException unavailable) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursively(child);
            }
        }
        file.delete();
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
