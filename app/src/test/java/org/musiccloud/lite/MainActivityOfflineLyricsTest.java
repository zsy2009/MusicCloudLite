package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Looper;
import android.view.View;
import android.widget.ImageView;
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
 * 断网重启场景（Robolectric API 28）：启动时 restoreOnline 失败 -> 离线库；离线播放缓存 WAV；
 * 已保存歌词/小封面在无网络下可读并显示（不发起在线歌词/封面请求）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, qualifiers = "w360dp-h640dp-xhdpi")
public class MainActivityOfflineLyricsTest {
    private static final String BASE = "http://127.0.0.1:18080/";
    private static final long OWNER = 42;
    private static final String CACHED_LYRICS =
            "[00:00.00]离线歌词第一行\n[00:01.00]离线歌词第二行\n[00:02.00]离线歌词第三行\n";

    private Context app;
    private ApiClient api;
    private DownloadStore store;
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
        ConnectivityManager connectivity = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network active = connectivity.getActiveNetwork();
        if (active != null) {
            NetworkCapabilities capabilities = ShadowNetworkCapabilities.newInstance();
            Shadows.shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            Shadows.shadowOf(connectivity).setNetworkCapabilities(active, capabilities);
        }
        MemoryVault vault = new MemoryVault();
        api = new ApiClient(vault);
        // 先用 mock 登录（只用于生成会话），随后模拟断网启动。
        api.signIn("lite", "test1234");
        ApiClient.setForTests(api);
        store = DownloadStore.get(app);
        store.deleteAll(OWNER);
        seedCachedSongWithAssets();
        api.setOfflineForTests(true);

        serviceController = Robolectric.buildService(PlaybackService.class);
        playbackService = serviceController.create().get();
        Shadows.shadowOf((android.app.Application) app).setComponentNameAndServiceForBindService(
                new ComponentName(app, PlaybackService.class), playbackService.new LocalBinder());

        activityController = Robolectric.buildActivity(MainActivity.class).setup();
        activity = activityController.get();
        // restoreOnline 失败但有 DONE 缓存 -> 进入离线模式，离线库只有缓存的 1 首。
        waitFor(() -> activity.findViewById(R.id.offlineBanner) != null
                && activity.findViewById(R.id.offlineBanner).getVisibility() == View.VISIBLE, 15_000);
        waitFor(() -> {
            ListView list = activity.findViewById(R.id.songList);
            return list != null && list.getAdapter() != null && list.getAdapter().getCount() == 1;
        }, 10_000);
    }

    @After
    public void tearDown() {
        if (api != null) api.setOfflineForTests(false);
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
    public void offlineRestartPlaysCachedSongAndShowsSavedLyricsAndCover() throws Exception {
        Song song = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 2_000);
        playbackService.play(Collections.singletonList(song), 0, "original", true);
        waitFor(() -> activity.findViewById(R.id.miniPlayerContainer) != null
                && activity.findViewById(R.id.miniPlayerContainer).getVisibility() == View.VISIBLE, 10_000);
        activity.findViewById(R.id.miniPlayer).performClick();
        idle();
        waitFor(() -> activity.findViewById(R.id.playerTitle) != null
                && "晨雾".equals(((TextView) activity.findViewById(R.id.playerTitle)).getText().toString()), 10_000);
        waitFor(() -> playbackService.snapshot().playing, 15_000);
        String source = ((TextView) activity.findViewById(R.id.playerSourceTag)).getText().toString();
        assertTrue("断网时离线播放应显示本地原声：" + source, source.contains("本地 · 原声"));
        assertFalse("离线队列播放不应标记为网络回退", playbackService.snapshot().cacheFallback);

        // 点击封面看歌词：必须直接读已保存 LRC，不依赖网络（ApiClient 已被置为离线）。
        activity.findViewById(R.id.playerCoverFrame).performClick();
        idle();
        waitFor(() -> {
            ListView list = activity.findViewById(R.id.playerLyrics);
            return list != null && list.getAdapter() != null && list.getAdapter().getCount() == 3;
        }, 10_000);
        ListView list = activity.findViewById(R.id.playerLyrics);
        TextView first = (TextView) list.getAdapter().getView(0, null, list);
        assertEquals("离线歌词第一行", first.getText().toString());
        assertEquals("离线歌词应可同步高亮", 0, activity.lyricActiveIndexForTests());
        assertTrue("断网时仍能看到已保存歌词", activity.lyricsVisibleForTests());

        // 小封面：优先读取 files/cache_assets 下的本地 JPEG，不访问网络。
        waitFor(() -> {
            ImageView cover = activity.findViewById(R.id.playerCover);
            return cover != null && cover.getDrawable() != null;
        }, 10_000);
        ImageView cover = activity.findViewById(R.id.playerCover);
        assertNotNull("离线小封面应能加载", cover.getDrawable());
        assertTrue(OfflineAssets.coverFile(app, OWNER, 101).isFile());

        // 音频缓存仍为 DONE 且本地可读；歌词/封面状态保持已保存。
        CacheEntry done = store.find(OWNER, 101, "original");
        assertNotNull(done);
        assertEquals(CacheEntry.DONE, done.state);
        assertEquals(DownloadStore.ASSET_SAVED, store.assetState(OWNER, 101).lyricsState);
        assertEquals(DownloadStore.ASSET_SAVED, store.assetState(OWNER, 101).coverState);
    }

    private void seedCachedSongWithAssets() throws Exception {
        CacheStorage.ensureOwnerDirectory(app, OWNER);
        File wav = new File(CacheStorage.ownerDirectory(app, OWNER), "101_original.wav");
        writeWav(wav, 2.0);
        Song song = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, CacheLocation.INTERNAL));
        CacheEntry queued = store.nextQueued(OWNER);
        assertNotNull(queued);
        assertTrue(store.markRunning(OWNER, queued.id, "original"));
        assertTrue(store.finishDone(OWNER, queued.id, wav.getAbsolutePath(), wav.length(), "audio/wav", "original"));

        OfflineAssets.saveLyricsFile(app, OWNER, 101, CACHED_LYRICS);
        store.saveLyricsState(OWNER, 101, DownloadStore.ASSET_SAVED);
        Bitmap cover = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
        cover.eraseColor(Color.rgb(40, 120, 90));
        OfflineAssets.saveCoverBitmap(app, OWNER, 101, cover);
        cover.recycle();
        store.saveCoverState(OWNER, 101, DownloadStore.ASSET_SAVED);
    }

    private void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void waitFor(BooleanSupplier condition, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            idle();
            if (condition.getAsBoolean()) return;
            Thread.sleep(25);
        }
        fail("等待离线歌词/封面界面超时");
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
            buffer.putShort((short) (Math.sin(2 * Math.PI * 440 * i / sampleRate) * 8_000));
        }
        try (FileOutputStream output = new FileOutputStream(target)) {
            output.write(buffer.array());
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
