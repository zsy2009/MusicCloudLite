package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.os.Looper;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ListView;
import android.widget.TextView;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowNetworkCapabilities;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.function.BooleanSupplier;

/**
 * 主界面播放页 UI 流程：登录 → 真实 PlaybackService（Robolectric 中运行 ExoPlayer）→ 播放已缓存 WAV →
 * 点击迷你播放条打开全屏播放页 → 校验标题/音质/缓存标签/封面占位 → 暂停/继续 → 返回曲库。
 *
 * 需要先启动：python tools/mock_server.py --port 18080
 * 然后：gradle :app:testDebugUnitTest -PmusiccloudLiteApiBaseUrl=http://127.0.0.1:18080/ --tests '*MainActivityPlayerTest'
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class MainActivityPlayerTest {
    private static final String BASE = "http://127.0.0.1:18080/";
    private static final long OWNER = 42;

    private Context app;
    private File wav;
    private ServiceController<PlaybackService> serviceController;
    private PlaybackService playbackService;
    private ActivityController<MainActivity> activityController;
    private MainActivity activity;

    @Before
    public void setUp() throws Exception {
        Assume.assumeTrue("需要以 -PmusiccloudLiteApiBaseUrl=http://127.0.0.1:18080/ 构建测试变体",
                BASE.equals(BuildConfig.API_BASE_URL));
        Assume.assumeTrue("需要先启动 python tools/mock_server.py --port 18080", serverReachable());
        app = RuntimeEnvironment.getApplication();
        DownloadStore.resetForTests();
        ImageLoader.resetForTests();
        app.deleteDatabase("lite_cache.db");
        deleteRecursively(CacheStorage.ownerDirectory(app, OWNER));
        deleteRecursively(new File(app.getFilesDir(), OfflineAssets.ROOT));
        app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).edit().clear().commit();
        app.getSharedPreferences("lite_auth", Context.MODE_PRIVATE).edit().clear().commit();
        android.net.ConnectivityManager connectivity = (android.net.ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        android.net.Network active = connectivity.getActiveNetwork();
        if (active != null) {
            android.net.NetworkCapabilities capabilities = ShadowNetworkCapabilities.newInstance();
            Shadows.shadowOf(capabilities).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
            Shadows.shadowOf(connectivity).setNetworkCapabilities(active, capabilities);
        }

        MemoryVault vault = new MemoryVault();
        ApiClient api = new ApiClient(vault);
        ApiClient.setForTests(api);

        // 预置一首已缓存 WAV（真实 ExoPlayer 可在 Robolectric 中解码），避免播放页测试依赖具体解码器实现。
        // 使用 30s 长音频，防止 Robolectric 下播放时钟快进使测试操作期间 2s 音频已播完而偶发失败。
        CacheStorage.ensureOwnerDirectory(app, OWNER);
        wav = new File(CacheStorage.ownerDirectory(app, OWNER), "101_original.wav");
        writeWav(wav, 30.0);
        DownloadStore store = DownloadStore.get(app);
        store.deleteAll(OWNER);
        Song song = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 2_000);
        store.enqueue(OWNER, song, "original");
        CacheEntry queued = store.nextQueued(OWNER);
        store.markRunning(OWNER, queued.id, queued.quality);
        store.finishDone(OWNER, queued.id, wav.getAbsolutePath(), wav.length(), "audio/wav", "original");

        serviceController = Robolectric.buildService(PlaybackService.class);
        playbackService = serviceController.create().get();
        PlaybackService.LocalBinder binder = playbackService.new LocalBinder();
        Shadows.shadowOf((android.app.Application) app).setComponentNameAndServiceForBindService(
                new ComponentName(app, PlaybackService.class), binder);

        activityController = Robolectric.buildActivity(MainActivity.class).setup();
        activity = activityController.get();
        idle();
    }

    @After
    public void tearDown() {
        try {
            if (activityController != null) activityController.pause().stop().destroy();
        } catch (RuntimeException ignored) {
            // 清理失败不覆盖测试结果。
        }
        try {
            if (serviceController != null) serviceController.destroy();
        } catch (RuntimeException ignored) {
            // 清理失败不覆盖测试结果。
        }
        if (playbackService != null) {
            try {
                playbackService.stopPlayback();
            } catch (RuntimeException ignored) {
                // 已销毁。
            }
        }
        ApiClient.setForTests(null);
        DownloadStore.resetForTests();
        ImageLoader.resetForTests();
        if (app != null) {
            try {
                DownloadStore.get(app).deleteAll(OWNER);
            } catch (RuntimeException ignored) {
                // 数据库可能已关闭。
            }
            deleteRecursively(CacheStorage.ownerDirectory(app, OWNER));
            deleteRecursively(new File(app.getFilesDir(), OfflineAssets.ROOT));
        }
    }

    @Test
    public void playerOverlayShowsQualityAndCacheStateAndControlsPlayback() throws Exception {
        EditText username = activity.findViewById(R.id.loginUsername);
        EditText password = activity.findViewById(R.id.loginPassword);
        TextView loginButton = activity.findViewById(R.id.loginButton);
        username.setText("lite");
        password.setText("test1234");
        loginButton.performClick();
        waitFor(() -> {
            android.widget.ListView list = activity.findViewById(R.id.songList);
            return list != null && list.getAdapter() != null && list.getAdapter().getCount() == 8;
        });
        idle();

        // 通过真实服务播放已缓存 WAV；Activity 通过 Binder 监听并显示迷你播放条。
        Song song = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 2_000);
        playbackService.play(Collections.singletonList(song), 0, "original", true);
        waitFor(() -> activity.findViewById(R.id.miniPlayerContainer) != null
                && activity.findViewById(R.id.miniPlayerContainer).getVisibility() == View.VISIBLE);
        assertEquals("晨雾", ((TextView) activity.findViewById(R.id.miniTitle)).getText().toString());
        ImageButton miniToggle = activity.findViewById(R.id.miniToggle);
        assertEquals("暂停", miniToggle.getContentDescription().toString());

        activity.findViewById(R.id.miniPlayer).performClick();
        idle();
        waitFor(() -> activity.findViewById(R.id.playerTitle) != null);
        assertEquals("晨雾", ((TextView) activity.findViewById(R.id.playerTitle)).getText().toString());
        assertEquals("林间电台", ((TextView) activity.findViewById(R.id.playerArtist)).getText().toString());
        assertEquals(View.VISIBLE, activity.findViewById(R.id.playerSourceTag).getVisibility());
        String sourceLine = ((TextView) activity.findViewById(R.id.playerSourceTag)).getText().toString();
        assertTrue("来源行应显示本地原声与文件规格：" + sourceLine,
                sourceLine.contains("本地 · 原声") && sourceLine.contains("WAV"));

        // 音质按钮显示在线偏好（与本地原声来源分开），缓存标签来自本地索引。
        assertEquals("音质·偏好原声", ((TextView) activity.findViewById(R.id.playerQualityLabel)).getText().toString());
        TextView cacheLabel = activity.findViewById(R.id.playerCacheLabel);
        waitFor(() -> cacheLabel.getText().toString().contains("原声已缓存"));
        assertTrue(cacheLabel.getText().toString().contains("缓存"));
        assertEquals("1 / 1", ((TextView) activity.findViewById(R.id.playerTrackIndex)).getText().toString());
        // 封面/歌词共用舞台：默认封面可见、歌词容器隐藏，顶部有明确的“歌词”按钮。
        assertEquals(View.VISIBLE, activity.findViewById(R.id.playerCoverFrame).getVisibility());
        assertEquals(View.GONE, activity.findViewById(R.id.playerLyricsContainer).getVisibility());
        assertEquals("歌词", ((TextView) activity.findViewById(R.id.playerLyricsToggle)).getText().toString());

        ImageButton toggle = activity.findViewById(R.id.playerToggle);
        assertEquals("暂停", toggle.getContentDescription().toString());
        toggle.performClick();
        waitFor(() -> "播放".equals(activity.findViewById(R.id.playerToggle).getContentDescription().toString()));
        toggle.performClick();
        waitFor(() -> "暂停".equals(activity.findViewById(R.id.playerToggle).getContentDescription().toString()));
        waitFor(() -> playbackService.snapshot().playing);

        // 返回曲库后播放页移除，迷你播放条仍在。
        activity.findViewById(R.id.playerBack).performClick();
        idle();
        assertNull(activity.findViewById(R.id.playerTitle));
        assertNotNull(activity.findViewById(R.id.miniPlayerContainer));
        assertEquals(View.VISIBLE, activity.findViewById(R.id.miniPlayerContainer).getVisibility());
        assertTrue(playbackService.snapshot().playing);

        playbackService.stopPlayback();
        waitFor(() -> playbackService.snapshot().idle());
        idle();
        waitFor(() -> activity.findViewById(R.id.miniPlayerContainer).getVisibility() == View.GONE);
    }

    @Test
    public void qualityDialogSelectsOnlineHighAndUiCacheActionsAlwaysQueueOriginal() throws Exception {
        EditText username = activity.findViewById(R.id.loginUsername);
        EditText password = activity.findViewById(R.id.loginPassword);
        TextView loginButton = activity.findViewById(R.id.loginButton);
        username.setText("lite");
        password.setText("test1234");
        loginButton.performClick();
        waitFor(() -> {
            ListView list = activity.findViewById(R.id.songList);
            return list != null && list.getAdapter() != null && list.getAdapter().getCount() == 8;
        });
        idle();

        DownloadStore store = DownloadStore.get(app);
        Song onlineSong = new Song(115, "在线切换测试", "测试", "异常", "/covers/cover_102.png", 8_000);
        assertNull("测试曲 115 初始不应有缓存", store.find(OWNER, 115, "original"));
        playbackService.play(Collections.singletonList(onlineSong), 0, "original", false);
        // 立即暂停在 0 位置再打开播放页，避免 Robolectric 的 ExoPlayer 时钟快进导致切音质时恰好跨过 8s 测试 WAV 尾部。
        playbackService.toggle();
        waitFor(() -> {
            PlayerSnapshot state = playbackService.snapshot();
            return state != null && state.song != null && state.song.id == 115
                    && !state.usingCache && !state.playing && !state.playWhenReady && state.error.isEmpty();
        }, 5_000);

        waitFor(() -> activity.findViewById(R.id.miniPlayerContainer) != null
                && activity.findViewById(R.id.miniPlayerContainer).getVisibility() == View.VISIBLE);
        activity.findViewById(R.id.miniPlayer).performClick();
        idle();
        waitFor(() -> activity.findViewById(R.id.playerTitle) != null
                && "在线切换测试".equals(((TextView) activity.findViewById(R.id.playerTitle)).getText().toString()));
        playbackService.seekTo(0);
        waitFor(() -> playbackService.snapshot().positionMs < 500, 5_000);

        // 打开原生音质对话框，选择“高品质 · MP3 320kbps”（Mock 对 115 返回 high 的 WAV 流）。
        activity.findViewById(R.id.playerQualityRow).performClick();
        waitFor(() -> {
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            if (dialog == null || !dialog.isShowing()) return false;
            CharSequence[] items = Shadows.shadowOf(dialog).getItems();
            if (items == null) return false;
            for (CharSequence item : items) {
                if (item.toString().contains("高品质")) return true;
            }
            return false;
        });
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        CharSequence[] items = Shadows.shadowOf(dialog).getItems();
        int highIndex = -1;
        for (int i = 0; i < items.length; i++) {
            if (items[i].toString().contains("高品质")) {
                highIndex = i;
                break;
            }
        }
        assertTrue("音质对话框应列出当前曲可用的高品质项", highIndex >= 0);
        Shadows.shadowOf(dialog).clickOnItem(highIndex);
        long switchDeadline = System.currentTimeMillis() + 30_000;
        PlayerSnapshot switched = null;
        boolean switchDone = false;
        while (System.currentTimeMillis() < switchDeadline) {
            idle();
            switched = playbackService.snapshot();
            String savedPref = app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
                    .getString(Prefs.QUALITY, "");
            switchDone = switched != null && "high".equals(switched.onlinePreference)
                    && "high".equals(switched.requestedQuality)
                    && !switched.usingCache && !switched.playing && !switched.playWhenReady
                    && switched.error.isEmpty()
                    && "high".equals(savedPref);
            if (switchDone) break;
            Thread.sleep(25);
        }
        if (!switchDone) {
            PlayerSnapshot s = switched;
            fail("在线高品质切换未完成；items=" + java.util.Arrays.toString(items)
                    + " pref=" + app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).getString(Prefs.QUALITY, "")
                    + (s == null ? " snapshot=null" : " song=" + (s.song == null ? "null" : s.song.id)
                    + " onlinePref=" + s.onlinePreference + " req=" + s.requestedQuality
                    + " actual=" + s.actualQuality + " usingCache=" + s.usingCache
                    + " playing=" + s.playing + " buffering=" + s.buffering
                    + " playWhenReady=" + s.playWhenReady + " error=" + s.error));
        }
        assertEquals("暂停中切音质必须保持暂停意图", false, playbackService.snapshot().playWhenReady);
        assertFalse("暂停中切音质不得自动开播", playbackService.snapshot().playing);
        // 恢复播放：从 0 位置在线播放 high；Mock 对 115 的 high 返回 WAV。
        activity.findViewById(R.id.playerToggle).performClick();
        waitFor(() -> {
            PlayerSnapshot state = playbackService.snapshot();
            return state != null && "high".equals(state.requestedQuality)
                    && "high".equals(state.actualQuality) && state.playing && state.error.isEmpty()
                    && !state.usingCache;
        }, 20_000);
        assertTrue("切换在线高品质不应创建本地原声记录", store.find(OWNER, 115, "original") == null);

        // 播放页缓存按钮：当前在线偏好已经是 high，但新缓存仍必须只入队 original。
        TextView cacheLabel = activity.findViewById(R.id.playerCacheLabel);
        assertTrue("未缓存时播放页按钮应提示加入原声：" + cacheLabel.getText(),
                cacheLabel.getText().toString().contains("加入原声"));
        activity.findViewById(R.id.playerCacheRow).performClick();
        waitFor(() -> store.find(OWNER, 115, "original") != null, 15_000);
        CacheEntry fromPlayer = store.find(OWNER, 115, "original");
        assertNotNull(fromPlayer);
        assertEquals("original", fromPlayer.quality);
        assertEquals("original", fromPlayer.actualQuality);
        assertNull("即使在线偏好为 high，也不得创建 high 缓存任务", store.find(OWNER, 115, "high"));

        // 曲库行缓存按钮走同一个 handler：同样固定入队 original。
        activity.findViewById(R.id.playerBack).performClick();
        idle();
        playbackService.stopPlayback();
        waitFor(() -> playbackService.snapshot() != null && playbackService.snapshot().idle());
        idle();
        waitFor(() -> activity.findViewById(R.id.songList) != null);
        ListView list = activity.findViewById(R.id.songList);
        waitFor(() -> list.getAdapter() != null && list.getAdapter().getCount() == 8);
        View row102 = list.getAdapter().getView(1, null, list);
        assertEquals("夜航", ((TextView) row102.findViewById(R.id.songTitle)).getText().toString());
        row102.findViewById(R.id.songCacheAction).performClick();
        waitFor(() -> store.find(OWNER, 102, "original") != null, 15_000);
        CacheEntry fromRow = store.find(OWNER, 102, "original");
        assertNotNull(fromRow);
        assertEquals("original", fromRow.quality);
        assertEquals("original", fromRow.actualQuality);
        assertNull("曲库行缓存按钮不得创建 high 缓存任务", store.find(OWNER, 102, "high"));
        assertEquals("在线偏好仍保持 high", "high",
                app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).getString(Prefs.QUALITY, ""));
    }

    private void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void waitFor(BooleanSupplier condition) throws Exception {
        waitFor(condition, 20_000);
    }

    private void waitFor(BooleanSupplier condition, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            idle();
            if (condition.getAsBoolean()) return;
            Thread.sleep(25);
        }
        fail("等待播放器界面状态超时");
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
            short value = (short) (Math.sin(2 * Math.PI * 440 * i / sampleRate) * 8_000);
            buffer.putShort(value);
        }
        try (FileOutputStream output = new FileOutputStream(target)) {
            output.write(buffer.array());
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
