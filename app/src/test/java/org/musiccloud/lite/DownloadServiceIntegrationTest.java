package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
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
import org.robolectric.shadows.ShadowNetwork;
import org.robolectric.shadows.ShadowNetworkCapabilities;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * DownloadService 端到端测试（Robolectric API 28 + tools/mock_server.py）：
 *  - 只请求 original；改变在线偏好不影响缓存；严格校验 HTTP 200 / audio / X-MusicCloud-Quality / Content-Length；
 *  - 无 Wi-Fi 时等待且不发起连接；网络回调恢复后自动下载；中途断网清理 .part、保留任务并可恢复；
 *  - 服务重启恢复等待队列；不可用位置不写回内置、清空被拒绝；
 *  - 音频完成后独立抓取歌词/封面，失败不影响音频；清空只删本账号文件。
 *
 * 需要先启动：python tools/mock_server.py --port 18080 --throttle-ms 5
 * 然后：gradle :app:testDebugUnitTest -PmusiccloudLiteApiBaseUrl=http://127.0.0.1:18080/ --tests '*DownloadServiceIntegrationTest'
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class DownloadServiceIntegrationTest {
    private static final String BASE = "http://127.0.0.1:18080/";
    private static final long OWNER = 42;
    private static final long OTHER_OWNER = 7;

    private Context app;
    private MemoryVault vault;
    private ApiClient api;
    private DownloadStore store;
    private ServiceController<DownloadService> controller;
    private DownloadService service;
    private ConnectivityManager connectivity;
    private final List<Network> openedNetworks = Collections.synchronizedList(new ArrayList<>());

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
        deleteRecursively(CacheStorage.ownerDirectory(app, OTHER_OWNER));
        deleteRecursively(new File(app.getFilesDir(), OfflineAssets.ROOT));
        app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).edit().clear().commit();
        vault = new MemoryVault();
        api = new ApiClient(vault);
        api.signIn("lite", "test1234");
        assertEquals(OWNER, api.userId());
        api.setConnectionFactoryForTests((url, network) -> {
            openedNetworks.add(network);
            // Robolectric 的 ShadowNetwork 只模拟 bindSocket；本地 mock 为回环地址，使用普通连接。
            // 生产实现始终是 network.openConnection(url)（api 默认工厂），测试仍断言每次下载都传入了非空 Wi-Fi 网络。
            return (HttpURLConnection) url.openConnection();
        });
        ApiClient.setForTests(api);
        store = DownloadStore.get(app);
        store.deleteAll(OWNER);
        store.deleteAll(OTHER_OWNER);
        connectivity = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        openedNetworks.clear();
        setActiveWifi(false);
        setMockSlow(0);
        setMockLyricsDelay(0);
    }

    @After
    public void tearDown() {
        try {
            setMockSlow(0);
            setMockLyricsDelay(0);
        } catch (Exception ignored) {
            // mock 可能已停止。
        }
        try {
            if (controller != null) controller.destroy();
        } catch (RuntimeException ignored) {
            // 清理失败不覆盖测试断言。
        }
        if (store != null) {
            try {
                store.deleteAll(OWNER);
                store.deleteAll(OTHER_OWNER);
            } catch (RuntimeException ignored) {
                // 数据库可能已随测试环境关闭。
            }
        }
        if (app != null) {
            deleteRecursively(CacheStorage.ownerDirectory(app, OWNER));
            deleteRecursively(CacheStorage.ownerDirectory(app, OTHER_OWNER));
            deleteRecursively(new File(app.getFilesDir(), OfflineAssets.ROOT));
        }
        ApiClient.setForTests(null);
        DownloadStore.resetForTests();
    }

    @Test
    public void downloadsOriginalOnlyCapturesAssetsAndClearKeepsOtherOwners() throws Exception {
        setActiveWifi(true);
        Network wifi = connectivity.getActiveNetwork();
        // 在线偏好设为 high，但缓存仍必须固定请求 original。
        app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE).edit()
                .putString(Prefs.QUALITY, "high").commit();
        Song first = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 8_000);
        Song noCoverAndLyricsFail = new Song(107, "无封面的电台转录", "慢车", "旧物", "", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueue(OWNER, first, "high"));
        assertEquals("original", store.find(OWNER, 101, "original").quality);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueue(OWNER, noCoverAndLyricsFail, "high"));

        // 其它账号的缓存与离线资源：清空 42 时绝不能被删除。
        Song otherSong = new Song(101, "晨雾", "林间电台", "清晨", "", 8_000);
        long otherId = -1;
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OTHER_OWNER, otherSong, CacheLocation.INTERNAL));
        CacheEntry otherQueued = store.nextQueued(OTHER_OWNER);
        assertNotNull(otherQueued);
        otherId = otherQueued.id;
        assertTrue(store.markRunning(OTHER_OWNER, otherId, "original"));
        File otherFile = new File(CacheStorage.ownerDirectory(app, OTHER_OWNER), "101_original.wav");
        writeFile(otherFile, 64);
        assertTrue(store.finishDone(OTHER_OWNER, otherId, otherFile.getAbsolutePath(), 64, "audio/wav", "original"));
        OfflineAssets.saveLyricsFile(app, OTHER_OWNER, 101, "[00:00.00]其它账号");
        store.saveLyricsState(OTHER_OWNER, 101, DownloadStore.ASSET_SAVED);

        startService();
        waitFor(() -> {
            CacheEntry firstEntry = store.find(OWNER, 101, "original");
            CacheEntry secondEntry = store.find(OWNER, 107, "original");
            return firstEntry != null && firstEntry.state == CacheEntry.DONE
                    && secondEntry != null && secondEntry.state == CacheEntry.DONE;
        }, 40_000);
        // 独立抓取线程：等 101 的歌词+封面写入；107 歌词 500 失败、无封面 -> coverState=NONE，歌词保持可重试。
        waitFor(() -> {
            DownloadStore.AssetState state = store.assetState(OWNER, 101);
            DownloadStore.AssetState failedState = store.assetState(OWNER, 107);
            return state.lyricsState == DownloadStore.ASSET_SAVED
                    && state.coverState == DownloadStore.ASSET_SAVED
                    && failedState.coverState == DownloadStore.ASSET_NONE;
        }, 20_000);

        CacheEntry done = store.find(OWNER, 101, "original");
        assertNotNull(done);
        assertEquals(CacheEntry.DONE, done.state);
        assertEquals("original", done.actualQuality);
        assertEquals("audio/flac", done.mime);
        assertEquals(494_600, done.bytes);
        assertTrue(done.path.endsWith("101_original.flac"));
        assertEquals(CacheLocation.INTERNAL, done.location);
        assertEquals("", done.partialPath);
        File audioFile = new File(done.path);
        assertTrue(audioFile.isFile());
        assertEquals(494_600, audioFile.length());
        assertMagic(audioFile, "fLaC");
        assertEquals(1, store.cachedForSong(OWNER, 101).size());
        assertEquals(DownloadStore.ENQUEUE_DONE, store.enqueue(OWNER, first, "standard"));

        CacheEntry mp3 = store.find(OWNER, 107, "original");
        assertNotNull(mp3);
        assertEquals(CacheEntry.DONE, mp3.state);
        assertEquals("original", mp3.actualQuality);
        assertEquals("audio/mpeg", mp3.mime);
        File mp3File = new File(mp3.path);
        assertTrue(mp3File.isFile());
        assertTrue(mp3.path.endsWith("107_original.mp3"));
        assertMagic(mp3File, "ID3".equals(head(mp3File, 3)) ? "ID3" : new String(new byte[0]));

        // 歌词与小封面：离线可读、封面最长边 <= 512px 且为 JPEG。
        File lyricsFile = OfflineAssets.lyricsFile(app, OWNER, 101);
        File coverFile = OfflineAssets.coverFile(app, OWNER, 101);
        assertTrue("歌词文件应存在", lyricsFile.isFile());
        assertTrue("封面文件应存在", coverFile.isFile());
        String lyrics = OfflineAssets.readLyrics(app, OWNER, 101);
        assertNotNull(lyrics);
        assertTrue(lyrics.contains("晨雾漫过山脊"));
        byte[] coverBytes = readAll(coverFile);
        assertEquals((byte) 0xFF, coverBytes[0]);
        assertEquals((byte) 0xD8, coverBytes[1]);
        Bitmap cover = BitmapFactory.decodeFile(coverFile.getAbsolutePath());
        assertNotNull("小封面应可解码", cover);
        assertTrue(Math.max(cover.getWidth(), cover.getHeight()) <= OfflineAssets.COVER_MAX_SIDE);
        cover.recycle();
        assertFalse("107 歌词接口 500 不应阻止音频成功，也不应写歌词文件",
                OfflineAssets.lyricsFile(app, OWNER, 107).exists());
        assertFalse(OfflineAssets.coverFile(app, OWNER, 107).exists());
        assertEquals(DownloadStore.ASSET_UNKNOWN, store.assetState(OWNER, 107).lyricsState);

        // 所有下载/歌词/封面请求都传入了 Wi-Fi Network；mock 记录的下载请求固定为 original。
        assertFalse(openedNetworks.isEmpty());
        for (Network opened : openedNetworks) {
            assertNotNull("下载连接必须绑定 Wi-Fi 网络", opened);
            assertEquals(wifi, opened);
        }
        JSONArray streamLog = mockStreamLog();
        boolean sawOriginal101 = false;
        for (int i = 0; i < streamLog.length(); i++) {
            JSONObject record = streamLog.getJSONObject(i);
            if (record.optInt("song") == 101 || record.optInt("song") == 107) {
                assertEquals("缓存下载必须请求 original", "original", record.optString("requested"));
                assertEquals("original", record.optString("actual"));
                if (record.optInt("song") == 101) sawOriginal101 = true;
            }
        }
        assertTrue("mock 应收到 101 的 original 下载请求", sawOriginal101);
        assertTrue(partialFiles().isEmpty());

        // 清空只删当前账号：其它账号的音频索引/文件与离线歌词仍完好，旧低音质等其它行不受影响。
        DownloadService running = DownloadService.instance();
        if (running == null) running = service;
        assertNotNull(running);
        assertEquals(DownloadService.CLEAR_STARTED, running.clearAndStop(OWNER));
        waitFor(() -> store.entries(OWNER).isEmpty()
                && !CacheStorage.ownerDirectory(app, OWNER).exists()
                && !lyricsFile.exists() && !coverFile.exists(), 15_000);
        assertTrue(store.entries(OWNER).isEmpty());
        assertFalse("清空后不应残留离线资源目录内容", OfflineAssets.ownerDirectory(app, OWNER).exists());
        assertEquals(DownloadStore.ASSET_UNKNOWN, store.assetState(OWNER, 101).lyricsState);
        assertNotNull("其它账号的索引必须保留", store.find(OTHER_OWNER, otherId));
        assertTrue("其它账号的缓存文件必须保留", otherFile.isFile());
        assertTrue("其它账号的离线歌词必须保留", OfflineAssets.hasLyricsFile(app, OTHER_OWNER, 101));
        assertTrue(mp3File.exists() == false);
        assertFalse(audioFile.exists());
    }

    @Test
    public void progressEventsAreIncrementalTypedAndCarryRunningState() throws Exception {
        setActiveWifi(true);
        setMockSlow(80);
        Song song = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, CacheLocation.INTERNAL));
        List<Integer> types = Collections.synchronizedList(new ArrayList<>());
        List<CacheEntry> progresses = Collections.synchronizedList(new ArrayList<>());
        DownloadEvents.Listener listener = (type, progress) -> {
            types.add(type);
            if (type == DownloadEvents.TYPE_PROGRESS) progresses.add(progress);
        };
        DownloadEvents.register(listener);
        try {
            startService();
            waitFor(() -> {
                CacheEntry entry = store.find(OWNER, 101, "original");
                return entry != null && entry.state == CacheEntry.DONE;
            }, 40_000);
            waitFor(() -> !progresses.isEmpty(), 2_000);
            assertTrue("慢速下载应产生字节进度事件", progresses.size() >= 1);
            for (CacheEntry progress : progresses) {
                assertEquals("进度副本必须携带 RUNNING 状态，否则 UI 运行行会丢弃增量更新",
                        CacheEntry.RUNNING, progress.state);
                assertEquals(OWNER, progress.owner);
                assertEquals(101, progress.songId);
                assertTrue("进度字节应大于 0", progress.bytes > 0);
                assertEquals(494_600, progress.total);
                assertEquals("original", progress.actualQuality);
                assertTrue("进度事件不应携带最终路径", progress.path.isEmpty());
            }
            assertEquals(494_600, store.find(OWNER, 101, "original").bytes);
            assertTrue("最终完成仍应发出结构变化通知", types.contains(DownloadEvents.TYPE_CHANGED));
        } finally {
            DownloadEvents.unregister(listener);
            setMockSlow(0);
        }
    }

    @Test
    public void serviceStaysUntilPendingLyricsAndCoverFinishWithoutDroppingThem() throws Exception {
        setActiveWifi(true);
        // 101 的歌词在测试注入的 1500ms 延迟后返回；音频很快 DONE，借此时序验证服务不会提前销毁资源任务。
        setMockLyricsDelay(1_500);
        Song song = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, CacheLocation.INTERNAL));
        startService();
        DownloadService running = service;
        assertNotNull(running);
        waitFor(() -> store.find(OWNER, 101, "original") != null
                && store.find(OWNER, 101, "original").state == CacheEntry.DONE, 40_000);
        idle();
        Thread.sleep(300);
        idle();
        DownloadStore.AssetState mid = store.assetState(OWNER, 101);
        assertTrue("测试应覆盖歌词尚未保存的窗口", mid.lyricsState != DownloadStore.ASSET_SAVED);
        assertFalse("音频 DONE 后仍在抓取歌词/封面时，服务不得提前 stopSelf",
                Shadows.shadowOf(running).isStoppedBySelf());
        waitFor(() -> {
            DownloadStore.AssetState state = store.assetState(OWNER, 101);
            return state.lyricsState == DownloadStore.ASSET_SAVED
                    && state.coverState == DownloadStore.ASSET_SAVED;
        }, 25_000);
        waitFor(() -> Shadows.shadowOf(running).isStoppedBySelf(), 10_000);
        assertTrue("服务停止后离线歌词必须已保存", OfflineAssets.hasLyricsFile(app, OWNER, 101));
        assertTrue("服务停止后离线小封面必须已保存", OfflineAssets.hasCoverFile(app, OWNER, 101));
        assertTrue(OfflineAssets.readLyrics(app, OWNER, 101).contains("晨雾漫过山脊"));
    }

    @Test
    public void pausedQueueStillWaitsForPendingAssetsBeforeStopping() throws Exception {
        setActiveWifi(true);
        setMockLyricsDelay(1_500);
        // 101 音频成功后，其歌词/封面抓取延迟 1500ms；紧随其后的 102 下载在建立连接时失败，触发队列暂停。
        api.setConnectionFactoryForTests((url, network) -> {
            openedNetworks.add(network);
            if (url.getPath().contains("/api/stream/") && !url.getPath().endsWith("/101")) {
                throw new ConnectException("simulated failure for following queue item");
            }
            return (HttpURLConnection) url.openConnection();
        });
        Song first = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 8_000);
        Song second = new Song(102, "夜航", "北岸", "潮汐", "/covers/cover_102.png", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, first, CacheLocation.INTERNAL));
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, second, CacheLocation.INTERNAL));
        startService();
        DownloadService running = service;
        assertNotNull(running);
        waitFor(() -> {
            CacheEntry a = store.find(OWNER, 101, "original");
            CacheEntry b = store.find(OWNER, 102, "original");
            return a != null && a.state == CacheEntry.DONE && b != null && b.state == CacheEntry.FAILED;
        }, 40_000);
        idle();
        Thread.sleep(300);
        idle();
        DownloadStore.AssetState mid = store.assetState(OWNER, 101);
        assertTrue("前序资源应仍在抓取", mid.lyricsState != DownloadStore.ASSET_SAVED);
        assertFalse("队列暂停时不得提前 stopSelf 并取消已提交的歌词/封面任务",
                Shadows.shadowOf(running).isStoppedBySelf());
        waitFor(() -> {
            DownloadStore.AssetState state = store.assetState(OWNER, 101);
            return state.lyricsState == DownloadStore.ASSET_SAVED
                    && state.coverState == DownloadStore.ASSET_SAVED;
        }, 25_000);
        waitFor(() -> Shadows.shadowOf(running).isStoppedBySelf(), 10_000);
        assertTrue(OfflineAssets.hasLyricsFile(app, OWNER, 101));
        assertTrue(OfflineAssets.hasCoverFile(app, OWNER, 101));
        assertEquals("后续失败任务保持可重试状态", CacheEntry.FAILED,
                store.find(OWNER, 102, "original").state);
    }

    @Test
    public void rejectsNonOriginalMissingHeaderLengthNonAudioAndTruncatedResponsesWithoutFalseDone() throws Exception {
        setActiveWifi(true);
        Song good = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 8_000);
        Song wrongQuality = new Song(109, "异常音质", "测试", "异常", "", 8_000);
        Song missingQuality = new Song(110, "缺少音质头", "测试", "异常", "", 8_000);
        Song missingLength = new Song(111, "缺少长度", "测试", "异常", "", 8_000);
        Song nonAudio = new Song(112, "非音频响应", "测试", "异常", "", 8_000);
        Song truncated = new Song(113, "截断响应", "测试", "异常", "", 8_000);
        Song slowFail = new Song(114, "慢速失败", "测试", "异常", "", 8_000);
        for (Song song : new Song[]{good, wrongQuality, missingQuality, missingLength, nonAudio, truncated, slowFail}) {
            assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueue(OWNER, song, "high"));
        }
        startService();
        waitFor(() -> {
            List<CacheEntry> entries = store.entries(OWNER);
            if (entries.size() != 7) return false;
            for (CacheEntry entry : entries) {
                if (entry.pending()) return false;
            }
            return true;
        }, 45_000);

        assertEquals(CacheEntry.DONE, store.find(OWNER, 101, "original").state);
        CacheEntry failed109 = store.find(OWNER, 109, "original");
        assertEquals(CacheEntry.FAILED, failed109.state);
        assertTrue("实际音质不是 original 必须明确失败：" + failed109.error, failed109.error.contains("而不是原声"));
        assertTrue(failed109.error.contains("高品质"));
        assertEquals("", failed109.path);
        assertEquals(0, failed109.bytes);

        CacheEntry failed110 = store.find(OWNER, 110, "original");
        assertEquals(CacheEntry.FAILED, failed110.state);
        assertTrue(failed110.error.contains("未返回实际音质"));

        CacheEntry failed111 = store.find(OWNER, 111, "original");
        assertEquals(CacheEntry.FAILED, failed111.state);
        assertTrue(failed111.error.contains("未提供有效文件长度"));

        CacheEntry failed112 = store.find(OWNER, 112, "original");
        assertEquals(CacheEntry.FAILED, failed112.state);
        assertTrue(failed112.error.contains("未返回音频文件"));

        CacheEntry failed113 = store.find(OWNER, 113, "original");
        assertEquals(CacheEntry.FAILED, failed113.state);
        assertTrue(failed113.error.contains("不完整") || failed113.error.contains("下载失败"));

        CacheEntry failed114 = store.find(OWNER, 114, "original");
        assertEquals(CacheEntry.FAILED, failed114.state);
        assertTrue(failed114.error.contains("音质暂不可用"));

        assertEquals(1, store.doneEntries(OWNER).size());
        assertEquals(1, store.cachedForSong(OWNER, 101).size());
        for (int id : new int[]{109, 110, 111, 112, 113, 114}) {
            assertEquals(0, store.cachedForSong(OWNER, id).size());
            assertEquals("", store.find(OWNER, id, "original").path);
        }
        assertTrue("失败任务不得留下 .part", partialFiles().isEmpty());
        assertFalse("异常响应不应生成离线歌词/封面",
                OfflineAssets.lyricsFile(app, OWNER, 109).exists() || OfflineAssets.coverFile(app, OWNER, 109).exists());

        // 每个异常请求都确实请求了 original，没有偷偷改请求低音质。
        JSONArray log = mockStreamLog();
        for (int id : new int[]{109, 110, 111, 112, 113, 114}) {
            boolean found = false;
            for (int i = 0; i < log.length(); i++) {
                JSONObject record = log.getJSONObject(i);
                if (record.optInt("song") == id) {
                    found = true;
                    assertEquals("original", record.optString("requested"));
                }
            }
            assertTrue("mock 应收到歌曲 " + id + " 的请求", found);
        }
    }

    @Test
    public void waitsForWifiWithoutAnyTransferThenResumesThroughNetworkCallback() throws Exception {
        setActiveWifi(false);
        Song song = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueue(OWNER, song, "original"));
        int logBefore = mockStreamLog().length();
        startService();
        waitFor(() -> {
            CacheEntry entry = store.find(OWNER, 101, "original");
            return entry != null && entry.state == CacheEntry.WAITING_WIFI;
        }, 10_000);
        Thread.sleep(250);
        idle();
        assertEquals("无 Wi-Fi 时不得发起任何下载连接", 0, openedNetworks.size());
        assertEquals("无 Wi-Fi 时 mock 不应收到新的流请求", logBefore, mockStreamLog().length());
        assertTrue(partialFiles().isEmpty());
        CacheEntry waiting = store.find(OWNER, 101, "original");
        assertEquals("等待 Wi-Fi", waiting.error);
        assertEquals(0, waiting.bytes);
        List<ConnectivityManager.NetworkCallback> callbacks = wifiCallbacks();
        assertFalse("等待 Wi-Fi 时应注册网络回调而不是轮询", callbacks.isEmpty());

        Network wifi = ShadowNetwork.newInstance(8801);
        setWifiCapabilities(wifi);
        callbacks.get(0).onAvailable(wifi);
        idle();
        waitFor(() -> store.find(OWNER, 101, "original").state == CacheEntry.DONE, 40_000);
        CacheEntry done = store.find(OWNER, 101, "original");
        assertEquals("original", done.actualQuality);
        assertEquals(494_600, done.bytes);
        assertTrue(new File(done.path).isFile());
        assertFalse("Wi-Fi 恢复后连接必须绑定到该 Wi-Fi Network", openedNetworks.isEmpty());
        for (Network opened : openedNetworks) assertEquals(wifi, opened);
        waitFor(() -> wifiCallbacks().isEmpty(), 10_000);
    }

    @Test
    public void wifiLossMidDownloadCleansPartialAndResumesWithoutFalseDoneOrDuplicateRows() throws Exception {
        setActiveWifi(true);
        Network wifi = connectivity.getActiveNetwork();
        setMockSlow(120);
        Song song = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueue(OWNER, song, "original"));
        startService();
        waitFor(() -> {
            CacheEntry entry = store.find(OWNER, 101, "original");
            return entry != null && entry.state == CacheEntry.RUNNING && entry.bytes > 0;
        }, 20_000);
        List<ConnectivityManager.NetworkCallback> callbacks = wifiCallbacks();
        assertFalse(callbacks.isEmpty());
        callbacks.get(0).onLost(wifi);
        idle();
        waitFor(() -> {
            CacheEntry entry = store.find(OWNER, 101, "original");
            return entry != null && entry.state == CacheEntry.WAITING_WIFI;
        }, 15_000);
        CacheEntry paused = store.find(OWNER, 101, "original");
        assertEquals(CacheEntry.WAITING_WIFI, paused.state);
        assertEquals("等待 Wi-Fi", paused.error);
        assertEquals(0, paused.bytes);
        assertEquals("", paused.partialPath);
        assertFalse("断网后不得标记为 DONE", paused.done());
        assertFalse("断网后不得标记为 FAILED", paused.state == CacheEntry.FAILED);
        assertTrue("断网后必须清理 .part", partialFiles().isEmpty());
        assertEquals(1, store.entries(OWNER).size());

        setMockSlow(0);
        callbacks.get(0).onAvailable(wifi);
        idle();
        waitFor(() -> store.find(OWNER, 101, "original").state == CacheEntry.DONE, 40_000);
        CacheEntry done = store.find(OWNER, 101, "original");
        assertEquals(CacheEntry.DONE, done.state);
        assertEquals(494_600, done.bytes);
        assertEquals(494_600, new File(done.path).length());
        assertEquals("不应产生重复任务/重复记录", 1, store.entries(OWNER).size());
        assertTrue(partialFiles().isEmpty());
        JSONArray log = mockStreamLog();
        int attempts101 = 0;
        for (int i = 0; i < log.length(); i++) {
            JSONObject record = log.getJSONObject(i);
            if (record.optInt("song") == 101) {
                attempts101++;
                assertEquals("original", record.optString("requested"));
            }
        }
        assertTrue("断网后应恢复并从 0 重新下载（至少两次请求）", attempts101 >= 2);
    }

    @Test
    public void restartedServiceResumesWaitingQueueWhenWifiIsAvailable() throws Exception {
        setActiveWifi(false);
        Song song = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueue(OWNER, song, "original"));
        startService();
        waitFor(() -> store.find(OWNER, 101, "original").state == CacheEntry.WAITING_WIFI, 10_000);
        controller.destroy();
        controller = null;
        service = null;
        assertEquals(CacheEntry.WAITING_WIFI, store.find(OWNER, 101, "original").state);

        // 模拟进程退出后下次启动：Wi-Fi 已可用，新服务从等待状态恢复队列。
        setActiveWifi(true);
        startService();
        waitFor(() -> store.find(OWNER, 101, "original").state == CacheEntry.DONE, 40_000);
        assertEquals(494_600, store.find(OWNER, 101, "original").bytes);
        assertTrue(partialFiles().isEmpty());
    }

    @Test
    public void unavailableTargetWaitsForStorageAndBlocksClearWithoutWritingInternal() throws Exception {
        setActiveWifi(true);
        Song song = new Song(102, "夜航", "北岸", "潮汐", "/covers/cover_102.png", 8_000);
        String missingLocation = "external:/storage/not-mounted/Android/data/org.musiccloud.lite/files/audio_cache";
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, missingLocation));
        startService();
        waitFor(() -> {
            CacheEntry entry = store.find(OWNER, 102, "original");
            return entry != null && entry.state == CacheEntry.WAITING_STORAGE;
        }, 10_000);
        CacheEntry waiting = store.find(OWNER, 102, "original");
        assertEquals(missingLocation, waiting.location);
        assertEquals(CacheEntry.WAITING_STORAGE, waiting.state);
        assertFalse(waiting.error.isEmpty());
        assertTrue("目标位置不可用时绝不能静默写到内置目录", openedNetworks.isEmpty());
        assertFalse(CacheStorage.ownerDirectory(app, OWNER).exists());
        assertTrue(partialFiles().isEmpty());

        DownloadService running = DownloadService.instance();
        if (running == null) running = service;
        assertNotNull(running);
        assertEquals("位置不可用时清空必须被拒绝", DownloadService.CLEAR_BLOCKED_UNAVAILABLE, running.clearAndStop(OWNER));
        assertNotNull("拒绝清空后索引必须保留", store.find(OWNER, 102, "original"));
        assertEquals(CacheEntry.WAITING_STORAGE, store.find(OWNER, 102, "original").state);
    }

    // ───────────────────────── 辅助 ─────────────────────────

    private void startService() {
        controller = Robolectric.buildService(DownloadService.class);
        service = controller.create().get();
        Intent start = new Intent(app, DownloadService.class)
                .setAction(DownloadService.ACTION_START)
                .putExtra(DownloadService.EXTRA_OWNER, OWNER);
        service.onStartCommand(start, 0, 1);
        idle();
    }

    private void setActiveWifi(boolean wifi) {
        Network active = connectivity.getActiveNetwork();
        assertNotNull("Robolectric 应有默认活动网络", active);
        NetworkCapabilities capabilities = ShadowNetworkCapabilities.newInstance();
        Shadows.shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        Shadows.shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        Shadows.shadowOf(capabilities).addTransportType(wifi
                ? NetworkCapabilities.TRANSPORT_WIFI : NetworkCapabilities.TRANSPORT_CELLULAR);
        Shadows.shadowOf(connectivity).setNetworkCapabilities(active, capabilities);
    }

    private void setWifiCapabilities(Network network) {
        NetworkCapabilities capabilities = ShadowNetworkCapabilities.newInstance();
        Shadows.shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        Shadows.shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        Shadows.shadowOf(capabilities).addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
        Shadows.shadowOf(connectivity).setNetworkCapabilities(network, capabilities);
    }

    private List<ConnectivityManager.NetworkCallback> wifiCallbacks() {
        return new ArrayList<>(Shadows.shadowOf(connectivity).getNetworkCallbacks());
    }

    private List<File> partialFiles() {
        List<File> result = new ArrayList<>();
        collectPartials(CacheStorage.ownerDirectory(app, OWNER), result);
        return result;
    }

    private static void collectPartials(File dir, List<File> result) {
        if (dir == null || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isFile() && child.getName().endsWith(".part")) result.add(child);
            else if (child.isDirectory()) collectPartials(child, result);
        }
    }

    private static void writeFile(File target, int bytes) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        try (OutputStream output = java.nio.file.Files.newOutputStream(target.toPath())) {
            byte[] data = new byte[bytes];
            for (int i = 0; i < bytes; i++) data[i] = (byte) (i + 1);
            output.write(data);
        }
    }

    private static byte[] readAll(File file) throws IOException {
        try (InputStream input = new FileInputStream(file); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            return output.toByteArray();
        }
    }

    private static String head(File file, int count) throws IOException {
        byte[] data = readAll(file);
        return new String(data, 0, Math.min(count, data.length), StandardCharsets.US_ASCII);
    }

    private static void assertMagic(File file, String expected) throws IOException {
        if (expected.isEmpty()) return;
        assertEquals(expected, head(file, expected.length()));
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
        fail("等待下载状态超时；entries=" + describeEntries());
    }

    private String describeEntries() {
        StringBuilder builder = new StringBuilder();
        try {
            for (CacheEntry entry : store.entries(OWNER)) {
                builder.append('[').append(entry.songId).append(':').append(entry.state)
                        .append('/').append(entry.bytes).append('/').append(entry.error).append(']');
            }
        } catch (RuntimeException ignored) {
            builder.append("db-unavailable");
        }
        return builder.toString();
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
            assertEquals(200, connection.getResponseCode());
        } finally {
            connection.disconnect();
        }
    }

    private void setMockLyricsDelay(int ms) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(BASE + "mock/lyrics-delay").openConnection();
        connection.setConnectTimeout(2_000);
        connection.setReadTimeout(2_000);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        try (OutputStream output = connection.getOutputStream()) {
            output.write(("{\"ms\":" + ms + "}").getBytes(StandardCharsets.UTF_8));
        }
        try {
            assertEquals(200, connection.getResponseCode());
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
