package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Application;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Looper;
import android.view.KeyEvent;

import org.junit.After;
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
import org.robolectric.shadows.ShadowPendingIntent;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 媒体键与上一首语义（Robolectric API 28，离线本地 WAV）：
 *  - 专用 NEXT/PREVIOUS 键每次 ACTION_DOWN(repeatCount=0) 只切一首；长按 repeat 与 ACTION_UP 不重复消费；
 *  - 上一首在播放超过 3 秒后仍直接切到上一首（不重播当前曲）；
 *  - 媒体键路径不启动 Activity（不主动点亮屏幕）；
 *  - PlaybackState 含 skip actions；通知四个动作均为独立 Service PendingIntent，内容 Intent 才是 Activity。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class MediaSessionKeysTest {
    private static final long OWNER = 42;

    private Context app;
    private DownloadStore store;
    private ServiceController<PlaybackService> controller;
    private PlaybackService service;
    private final AtomicReference<PlayerSnapshot> latest = new AtomicReference<>();
    private final List<Song> queue = Arrays.asList(
            new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 60_000),
            new Song(102, "夜航", "北岸", "潮汐", "/covers/cover_102.png", 60_000),
            new Song(103, "雨落窗台", "苏木", "小站", "/covers/cover_103.png", 60_000));

    @Before
    public void setUp() throws Exception {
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
        MemoryVault vault = new MemoryVault(new Tokens("test-access", "test-refresh"), OWNER, "lite");
        ApiClient api = new ApiClient(vault);
        ApiClient.setForTests(api);
        store = DownloadStore.get(app);
        store.deleteAll(OWNER);

        CacheStorage.ensureOwnerDirectory(app, OWNER);
        // 60 秒长音频避免 Robolectric 中播放时钟推进导致测试操作期间自动播完/切歌，确保按键语义可确定验证。
        File shared = new File(CacheStorage.ownerDirectory(app, OWNER), "shared_60s.wav");
        writeWav(shared, 60.0);
        for (Song song : queue) {
            seed(song, shared);
        }

        controller = Robolectric.buildService(PlaybackService.class);
        service = controller.create().get();
        service.setListener(latest::set);
        service.play(new ArrayList<>(queue), 0, "original", true);
        waitFor(() -> latest.get() != null && latest.get().playing, 20_000);
        assertEquals(101, latest.get().song.id);
        assertEquals(0, latest.get().index);
        assertEquals(3, latest.get().queueSize);
    }

    @After
    public void tearDown() {
        try {
            if (controller != null) controller.destroy();
        } catch (RuntimeException ignored) {
            // 已销毁。
        }
        ApiClient.setForTests(null);
        DownloadStore.resetForTests();
        if (app != null) {
            deleteRecursively(CacheStorage.ownerDirectory(app, OWNER));
            deleteRecursively(new File(app.getFilesDir(), OfflineAssets.ROOT));
        }
    }

    @Test
    public void mediaNextPreviousSwitchExactlyOneTrackAndIgnoreRepeatAndKeyUp() throws Exception {
        MediaSession.Callback callback = service.mediaSessionCallbackForTests();
        assertNotNull(callback);

        assertTrue("NEXT DOWN 应被消费", callback.onMediaButtonEvent(mediaIntent(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, 0)));
        waitFor(() -> latest.get().song.id == 102 && latest.get().playing, 15_000);
        assertEquals("一次 NEXT 只前进一首", 1, latest.get().index);

        // 长按自动重复（repeatCount>0）必须被吞掉，不能连切多首。
        assertTrue(callback.onMediaButtonEvent(mediaIntent(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, 1)));
        idle();
        Thread.sleep(100);
        idle();
        assertEquals("重复事件不得再次切歌", 102, latest.get().song.id);

        // ACTION_UP 被消费但不切歌。
        assertTrue(callback.onMediaButtonEvent(mediaIntent(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_UP, 0)));
        idle();
        Thread.sleep(100);
        idle();
        assertEquals("ACTION_UP 不得再次切歌", 102, latest.get().song.id);

        // 连续两次独立短按：每次都只切一首。
        assertTrue(callback.onMediaButtonEvent(mediaIntent(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, 0)));
        waitFor(() -> latest.get().song.id == 103 && latest.get().playing, 15_000);
        assertTrue(callback.onMediaButtonEvent(mediaIntent(KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.ACTION_DOWN, 0)));
        waitFor(() -> latest.get().song.id == 101 && latest.get().playing, 15_000);
        assertEquals("三次独立 NEXT 总共前进三首（列表循环）", 0, latest.get().index);

        assertTrue(callback.onMediaButtonEvent(mediaIntent(KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.ACTION_DOWN, 0)));
        waitFor(() -> latest.get().song.id == 103 && latest.get().playing, 15_000);

        // 播放超过 3 秒后按上一首：必须直接切到上一首，而不是重播当前曲。
        service.seekTo(3_600);
        waitFor(() -> latest.get().positionMs >= 3_400, 5_000);
        assertTrue(callback.onMediaButtonEvent(mediaIntent(KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.ACTION_DOWN, 0)));
        waitFor(() -> latest.get().song.id == 102 && latest.get().playing, 15_000);
        assertEquals(1, latest.get().index);

        // 直接调用系统媒体控制器常用的 onSkipToPrevious（蓝牙/锁屏）同样直接切上一首。
        callback.onSkipToPrevious();
        waitFor(() -> latest.get().song.id == 101 && latest.get().playing, 15_000);

        assertNull("媒体键处理不得启动 Activity（不主动点亮屏幕）",
                Shadows.shadowOf((Application) app).getNextStartedActivity());
    }

    @Test
    public void playbackStateAdvertisesSkipActionsAndPendingIntentsAreDistinctServiceActions() throws Exception {
        MediaSession session = service.mediaSessionForTests();
        assertNotNull(session);
        PlaybackState state = playbackState(session);
        assertNotNull("应发布 PlaybackState", state);
        assertTrue((state.getActions() & PlaybackState.ACTION_SKIP_TO_NEXT) != 0);
        assertTrue((state.getActions() & PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0);
        assertTrue((state.getActions() & PlaybackState.ACTION_PLAY_PAUSE) != 0);
        assertEquals(PlaybackState.STATE_PLAYING, state.getState());

        ShadowPendingIntent prev = Shadows.shadowOf(service.previousActionForTests());
        ShadowPendingIntent toggle = Shadows.shadowOf(service.toggleActionForTests());
        ShadowPendingIntent next = Shadows.shadowOf(service.nextActionForTests());
        ShadowPendingIntent stop = Shadows.shadowOf(service.stopActionForTests());
        ShadowPendingIntent content = Shadows.shadowOf(service.contentIntentForTests());
        for (ShadowPendingIntent action : new ShadowPendingIntent[]{prev, toggle, next, stop}) {
            assertTrue("通知动作必须是 Service PendingIntent", action.isServiceIntent());
            Intent saved = action.getSavedIntent();
            assertNotNull(saved);
            assertEquals(PlaybackService.class.getName(), saved.getComponent().getClassName());
        }
        assertTrue("通知内容点击应打开 Activity", content.isActivityIntent());
        assertEquals(MainActivity.class.getName(), content.getSavedIntent().getComponent().getClassName());
        assertNotEquals(prev.getRequestCode(), next.getRequestCode());
        assertNotEquals(prev.getRequestCode(), toggle.getRequestCode());
        assertNotEquals(next.getRequestCode(), stop.getRequestCode());
        assertFalse(prev.getSavedIntent().getAction().equals(next.getSavedIntent().getAction()));
        assertFalse(toggle.getSavedIntent().getAction().equals(stop.getSavedIntent().getAction()));
    }

    private static PlaybackState playbackState(MediaSession session) throws Exception {
        try {
            Field field = MediaSession.class.getDeclaredField("mPlaybackState");
            field.setAccessible(true);
            return (PlaybackState) field.get(session);
        } catch (NoSuchFieldException missing) {
            return session.getController().getPlaybackState();
        }
    }

    private static Intent mediaIntent(int keyCode, int action, int repeat) {
        KeyEvent event = new KeyEvent(0, 0, action, keyCode, repeat);
        return new Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, event);
    }

    private void seed(Song song, File wav) {
        int result = store.enqueueOriginal(OWNER, song, CacheLocation.INTERNAL);
        assertEquals(DownloadStore.ENQUEUE_ADDED, result);
        CacheEntry queued = store.nextQueued(OWNER);
        assertNotNull(queued);
        assertTrue(store.markRunning(OWNER, queued.id, "original"));
        assertTrue(store.finishDone(OWNER, queued.id, wav.getAbsolutePath(), wav.length(), "audio/wav", "original"));
    }

    private void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void waitFor(Condition condition, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(40));
            if (condition.ok()) return;
            Thread.sleep(25);
        }
        PlayerSnapshot state = latest.get();
        fail("等待媒体键/播放状态超时：" + (state == null ? "null" : "song=" + (state.song == null ? "null" : state.song.id)
                + " index=" + state.index + " playing=" + state.playing + " error=" + state.error
                + " pos=" + state.positionMs));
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

        MemoryVault() { }

        MemoryVault(Tokens tokens, long userId, String username) {
            this.tokens = tokens;
            this.userId = userId;
            this.username = username;
        }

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
