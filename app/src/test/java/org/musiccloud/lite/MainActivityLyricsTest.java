package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.ComponentName;
import android.content.Context;
import android.graphics.Rect;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Looper;
import android.view.View;
import android.widget.BaseAdapter;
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
import org.robolectric.shadows.ShadowNetworkCapabilities;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * 播放页歌词 UI 集成测试（Robolectric API 28 + mock_server，真实 PlaybackService + 本地 WAV）：
 *  - 点击封面切换歌词、点击歌词/顶部按钮返回封面；切换前后进度条与播放键位置不变；
 *  - LRC 当前行高亮、拖动/跳转跟随、滚动；暂停后 ticker 停止，不再无意义刷新；
 *  - 快速切歌丢弃旧歌词请求；无歌词显示“暂无歌词”。
 *
 * 需要先启动：python tools/mock_server.py --port 18080 --throttle-ms 5
 * 然后：gradle :app:testDebugUnitTest -PmusiccloudLiteApiBaseUrl=http://127.0.0.1:18080/ --tests '*MainActivityLyricsTest'
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, qualifiers = "w360dp-h640dp-xhdpi")
public class MainActivityLyricsTest {
    private static final String BASE = "http://127.0.0.1:18080/";
    private static final long OWNER = 42;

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
            // 故意不声明 VALIDATED/WIFI：在线播放不需要 Wi-Fi 限制，且避免触发旧缓存回填网络请求。
            Shadows.shadowOf(connectivity).setNetworkCapabilities(active, capabilities);
        }
        MemoryVault vault = new MemoryVault();
        api = new ApiClient(vault);
        api.signIn("lite", "test1234");
        ApiClient.setForTests(api);
        store = DownloadStore.get(app);
        store.deleteAll(OWNER);
        seed(101, "晨雾", 60.0);
        seed(102, "夜航", 2.0);
        seed(103, "雨落窗台", 2.0);

        serviceController = Robolectric.buildService(PlaybackService.class);
        playbackService = serviceController.create().get();
        Shadows.shadowOf((android.app.Application) app).setComponentNameAndServiceForBindService(
                new ComponentName(app, PlaybackService.class), playbackService.new LocalBinder());

        activityController = Robolectric.buildActivity(MainActivity.class).setup();
        activity = activityController.get();
        waitFor(() -> {
            ListView list = activity.findViewById(R.id.songList);
            return list != null && list.getAdapter() != null && list.getAdapter().getCount() == 8;
        }, 15_000);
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
    public void coverToLyricsHighlightsFollowsProgressAndReturnsWithoutMovingControls() throws Exception {
        openPlayerWithQueue();
        // 先暂停，避免 Robolectric 中快速推进的 ExoPlayer 时钟在测试期间自动循环/切歌；
        // 暂停后 ticker 应停止，拖动/seek 仍能驱动歌词高亮。
        playbackService.toggle();
        waitFor(() -> !playbackService.snapshot().playing && !playbackService.snapshot().playWhenReady, 5_000);
        // 推进一次主线程时钟，让暂停前已排队的 500ms ticker 执行完并自行停止。
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(800));
        waitFor(() -> !activity.tickerScheduledForTests(), 3_000);
        layoutActivity();
        Rect seekBefore = rectOf(R.id.playerSeek);
        Rect prevBefore = rectOf(R.id.playerPrev);
        Rect toggleBefore = rectOf(R.id.playerToggle);
        Rect nextBefore = rectOf(R.id.playerNext);

        // 点击封面切到歌词；加载期间显示“正在加载歌词…”，随后显示 LRC 行。
        activity.findViewById(R.id.playerCoverFrame).performClick();
        idle();
        assertTrue(activity.lyricsVisibleForTests());
        assertEquals(View.GONE, activity.findViewById(R.id.playerCoverFrame).getVisibility());
        assertEquals(View.VISIBLE, activity.findViewById(R.id.playerLyricsContainer).getVisibility());
        assertEquals("封面", ((TextView) activity.findViewById(R.id.playerLyricsToggle)).getText().toString());
        waitFor(() -> lyricAdapter().getCount() == 10, 15_000);
        layoutActivity();

        // 暂停状态下用 seekTo 精确驱动高亮。
        playbackService.seekTo(0);
        waitFor(() -> activity.lyricActiveIndexForTests() == 0, 5_000);
        assertEquals("晨雾漫过山脊", lyricText(0));
        assertEquals("当前行应为绿色高亮", activity.getColor(R.color.primary), lyricColor(0));
        assertFalse("非当前行不得高亮", lyricColor(1) == activity.getColor(R.color.primary));

        playbackService.seekTo(3_600);
        waitFor(() -> activity.lyricActiveIndexForTests() == 4, 5_000);
        assertEquals("远方传来回声", lyricText(4));
        assertEquals(activity.getColor(R.color.primary), lyricColor(4));

        playbackService.seekTo(7_250);
        waitFor(() -> activity.lyricActiveIndexForTests() == 9, 5_000);
        assertEquals("晨雾散去", lyricText(9));
        layoutActivity();
        idle();
        ListView lyricList = activity.findViewById(R.id.playerLyrics);
        assertTrue("高亮行变化时应滚动跟随（首行应已滚出）", lyricList.getFirstVisiblePosition() > 0);

        // 暂停状态保持期间不应再有 ticker 刷新。
        int activeBefore = activity.lyricActiveIndexForTests();
        Thread.sleep(700);
        idle();
        assertFalse("暂停后不应继续 500ms ticker 刷新", activity.tickerScheduledForTests());
        assertEquals(activeBefore, activity.lyricActiveIndexForTests());

        // 点击歌词行返回封面；下方进度条和三个播放键位置完全不变。
        ListView list = activity.findViewById(R.id.playerLyrics);
        View firstChild = list.getChildAt(0);
        list.performItemClick(firstChild, 0, list.getAdapter().getItemId(0));
        idle();
        assertFalse(activity.lyricsVisibleForTests());
        assertEquals(View.VISIBLE, activity.findViewById(R.id.playerCoverFrame).getVisibility());
        assertEquals(View.GONE, activity.findViewById(R.id.playerLyricsContainer).getVisibility());
        assertEquals("歌词", ((TextView) activity.findViewById(R.id.playerLyricsToggle)).getText().toString());
        layoutActivity();
        assertEquals("切换歌词前后进度条位置不变", seekBefore, rectOf(R.id.playerSeek));
        assertEquals("切换歌词前后上一首位置不变", prevBefore, rectOf(R.id.playerPrev));
        assertEquals("切换歌词前后播放键位置不变", toggleBefore, rectOf(R.id.playerToggle));
        assertEquals("切换歌词前后下一首位置不变", nextBefore, rectOf(R.id.playerNext));
    }

    @Test
    public void rapidSongSwitchDiscardsStaleLyricsAndNoLyricsShowsEmptyState() throws Exception {
        openPlayerWithQueue();
        activity.findViewById(R.id.playerLyricsToggle).performClick();
        idle();
        assertTrue(activity.lyricsVisibleForTests());
        // 101 的歌词接口延迟 450ms；立刻切到 102（纯文本、无延迟），旧请求返回后必须被丢弃。
        Song second = new Song(102, "夜航", "北岸", "潮汐", "/covers/cover_102.png", 2_000);
        playbackService.play(Collections.singletonList(second), 0, "original", true);
        waitFor(() -> "夜航".equals(((TextView) activity.findViewById(R.id.playerTitle)).getText().toString())
                && lyricAdapter().getCount() == 3, 15_000);
        // 等待超过 101 的延迟，确保迟到的回调没有覆盖 102 的歌词。
        Thread.sleep(900);
        idle();
        assertEquals("切歌后不得串入上一首歌词", 3, lyricAdapter().getCount());
        assertEquals("夜航", lyricText(0));
        assertEquals("船灯在海上摇晃", lyricText(1));
        assertEquals("我们数着浪花", lyricText(2));
        assertTrue("纯文本歌词不应高亮任何行", activity.lyricActiveIndexForTests() == -1);
        assertEquals(activity.getColor(R.color.on_variant), lyricColor(0));
        assertEquals("封面隐藏/歌词容器可见状态保持", View.VISIBLE,
                activity.findViewById(R.id.playerLyricsContainer).getVisibility());

        // 切到 103：mock 返回 lyrics=null -> “暂无歌词”，音频仍正常播放。
        Song noLyrics = new Song(103, "雨落窗台", "苏木", "小站", "/covers/cover_103.png", 2_000);
        playbackService.play(Collections.singletonList(noLyrics), 0, "original", true);
        waitFor(() -> "雨落窗台".equals(((TextView) activity.findViewById(R.id.playerTitle)).getText().toString()), 10_000);
        waitFor(() -> activity.findViewById(R.id.playerLyricsStatus).getVisibility() == View.VISIBLE
                && "暂无歌词".equals(((TextView) activity.findViewById(R.id.playerLyricsStatus)).getText().toString()), 15_000);
        assertEquals(View.GONE, activity.findViewById(R.id.playerLyrics).getVisibility());
        assertFalse("无歌词不应阻塞本地播放", playbackService.snapshot().idle());
        assertTrue(playbackService.snapshot().playing || playbackService.snapshot().buffering);
    }

    // ───────────────────────── 辅助 ─────────────────────────

    private void openPlayerWithQueue() throws Exception {
        Song song101 = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 60_000);
        // 使用单曲队列，避免 Robolectric 中音频时钟推进导致在测试操作期间自动切到下一首。
        playbackService.play(Collections.singletonList(song101), 0, "original", true);
        waitFor(() -> activity.findViewById(R.id.miniPlayerContainer) != null
                && activity.findViewById(R.id.miniPlayerContainer).getVisibility() == View.VISIBLE, 15_000);
        activity.findViewById(R.id.miniPlayer).performClick();
        idle();
        waitFor(() -> activity.findViewById(R.id.playerTitle) != null
                && "晨雾".equals(((TextView) activity.findViewById(R.id.playerTitle)).getText().toString()), 10_000);
        waitFor(() -> playbackService.snapshot().playing, 15_000);
        layoutActivity();
    }

    private void seed(long songId, String title, double seconds) throws Exception {
        CacheStorage.ensureOwnerDirectory(app, OWNER);
        File wav = new File(CacheStorage.ownerDirectory(app, OWNER), songId + "_original.wav");
        writeWav(wav, seconds);
        Song song = new Song(songId, title, "测试歌手", "测试专辑", "", Math.round(seconds * 1000));
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, CacheLocation.INTERNAL));
        CacheEntry queued = store.nextQueued(OWNER);
        assertNotNull(queued);
        assertTrue(store.markRunning(OWNER, queued.id, "original"));
        assertTrue(store.finishDone(OWNER, queued.id, wav.getAbsolutePath(), wav.length(), "audio/wav", "original"));
    }

    private BaseAdapter lyricAdapter() {
        ListView list = activity.findViewById(R.id.playerLyrics);
        return (BaseAdapter) list.getAdapter();
    }

    private String lyricText(int position) {
        ListView list = activity.findViewById(R.id.playerLyrics);
        TextView row = (TextView) list.getAdapter().getView(position, null, list);
        return row.getText().toString();
    }

    private int lyricColor(int position) {
        ListView list = activity.findViewById(R.id.playerLyrics);
        TextView row = (TextView) list.getAdapter().getView(position, null, list);
        return row.getCurrentTextColor();
    }

    private void layoutActivity() {
        View decor = activity.getWindow().getDecorView();
        int width = activity.getResources().getDisplayMetrics().widthPixels;
        int height = activity.getResources().getDisplayMetrics().heightPixels;
        decor.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        decor.layout(0, 0, width, height);
    }

    private Rect rectOf(int id) {
        View root = activity.findViewById(R.id.root);
        View view = activity.findViewById(id);
        assertNotNull(view);
        int left = 0;
        int top = 0;
        View current = view;
        while (current != null && current != root) {
            left += current.getLeft();
            top += current.getTop();
            if (!(current.getParent() instanceof View)) break;
            current = (View) current.getParent();
        }
        return new Rect(left, top, left + view.getWidth(), top + view.getHeight());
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
        String extra = "";
        try {
            ListView list = activity == null ? null : activity.findViewById(R.id.playerLyrics);
            TextView status = activity == null ? null : activity.findViewById(R.id.playerLyricsStatus);
            extra = " adapter=" + (list == null || list.getAdapter() == null ? "null" : list.getAdapter().getCount())
                    + " status=" + (status == null ? "null" : status.getText())
                    + " state=" + (activity == null ? "null" : activity.lyricActiveIndexForTests())
                    + " playing=" + (playbackService == null ? "null" : playbackService.snapshot().playing)
                    + " pwr=" + (playbackService == null ? "null" : playbackService.snapshot().playWhenReady)
                    + " buf=" + (playbackService == null ? "null" : playbackService.snapshot().buffering)
                    + " pos=" + (playbackService == null ? "null" : playbackService.snapshot().positionMs)
                    + " err=" + (playbackService == null ? "null" : playbackService.snapshot().error)
                    + " ticker=" + (activity == null ? "null" : activity.tickerScheduledForTests());
        } catch (RuntimeException ignored) {
            // 诊断信息失败不覆盖原始超时。
        }
        fail("等待歌词/播放界面状态超时" + extra);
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
