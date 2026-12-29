package org.musiccloud.lite;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;

import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;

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
import org.robolectric.shadows.ShadowContentResolver;
import org.robolectric.shadows.ShadowNetworkCapabilities;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * SAF 自选文件夹端到端测试（Robolectric API 28 + 进程内 fake DocumentsProvider，非真机）：
 *  - 通过 DocumentsContract/ContentResolver 创建临时文档、写入、校验长度、改名/提交、记录 URI；
 *  - content:// 播放（Media3 ContentDataSource）、拖动定位与切歌；
 *  - 权限撤销时保留索引、不清库、不写回内置；恢复授权后可读；
 *  - 删除与清空只处理本应用/本账号创建的文档，不触碰个人文件、子目录和其它账号文件。
 *
 * 真机仍需验证：系统文件选择器返回、真实 ExternalStorageProvider、存储卷挂载/拔出广播、可定位 FD、FAT/exFAT。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class SafCacheTest {
    private static final long OWNER = 42;
    private static final long OTHER_OWNER = 7;

    private Context app;
    private File physicalRoot;
    private FakeDocumentsProvider provider;
    private Uri treeUri;
    private String treeKey;
    private DownloadStore store;
    private ApiClient api;
    private ServiceController<PlaybackService> controller;
    private ServiceController<DownloadService> downloadController;
    private final AtomicReference<PlayerSnapshot> latest = new AtomicReference<>();

    @Before
    public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        DownloadStore.resetForTests();
        ImageLoader.resetForTests();
        app.deleteDatabase("lite_cache.db");
        deleteRecursively(CacheStorage.ownerDirectory(app, OWNER));
        deleteRecursively(CacheStorage.ownerDirectory(app, OTHER_OWNER));
        physicalRoot = new File(app.getCacheDir(), "saf-tree-" + System.nanoTime());
        provider = new FakeDocumentsProvider(physicalRoot);
        provider.initTree();
        ProviderInfo info = new ProviderInfo();
        info.authority = FakeDocumentsProvider.AUTHORITY;
        info.exported = true;
        provider.attachInfo(app, info);
        ShadowContentResolver.registerProviderInternal(FakeDocumentsProvider.AUTHORITY, provider);
        treeUri = FakeDocumentsProvider.treeUri();
        treeKey = CacheLocation.treeKey(treeUri);
        app.getContentResolver().takePersistableUriPermission(treeUri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);

        MemoryVault vault = new MemoryVault(new Tokens("test-access", "test-refresh"), OWNER, "lite");
        api = new ApiClient(vault);
        ApiClient.setForTests(api);
        store = DownloadStore.get(app);
        store.deleteAll(OWNER);
        store.deleteAll(OTHER_OWNER);
    }

    @After
    public void tearDown() {
        try {
            if (controller != null) controller.destroy();
        } catch (RuntimeException ignored) {
            // 已销毁。
        }
        try {
            if (downloadController != null) downloadController.destroy();
        } catch (RuntimeException ignored) {
            // 已销毁。
        }
        try {
            app.getContentResolver().releasePersistableUriPermission(treeUri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (RuntimeException ignored) {
            // 可能已释放。
        }
        ApiClient.setForTests(null);
        DownloadEvents.resetForTests();
        DownloadStore.resetForTests();
        ImageLoader.resetForTests();
        deleteRecursively(physicalRoot);
        if (app != null) {
            deleteRecursively(CacheStorage.ownerDirectory(app, OWNER));
            deleteRecursively(CacheStorage.ownerDirectory(app, OTHER_OWNER));
        }
    }

    @Test
    public void safWriteCommitContentPlaybackSeekSwitchAndSafeClear() throws Exception {
        // 清空前的个人文件、子目录与其它账号缓存准备。
        assertTrue(new File(physicalRoot, "我的歌.mp3").isFile());
        assertTrue(new File(physicalRoot, "album/inner.txt").isFile());
        assertEquals("personal-audio", provider.readFile("primary:MusicCloudLiteTest/我的歌.mp3"));

        // 用应用自己的 Writer 写入 101、102 与其它账号 7 的文件；验证临时文档、长度与提交/改名。
        byte[] wav101 = wavBytes(30.0);
        byte[] wav102 = wavBytes(30.0);
        final String[] partial101 = new String[1];
        String final101 = writeSaf(OWNER, 101, wav101, partial101);
        assertNotNull(partial101[0]);
        assertTrue("写入阶段应为 .part 临时文档", partial101[0].contains("MCLite_42_101_original.wav.part"));
        assertFalse("提交后临时文档应被改名/清理", provider.docExists(partial101[0]));
        assertTrue(final101.startsWith(treeUri.toString() + "/"));
        assertTrue(provider.displayName(final101).startsWith("MCLite_42_101_original"));
        assertEquals(wav101.length, provider.size(final101));
        assertEquals("", CacheFiles.inspectEntry(app, inlineEntry(OWNER, treeKey, final101, wav101.length, 101)).detail);
        String final102 = writeSaf(OWNER, 102, wav102, null);
        String otherOwnerFinal = writeSaf(OTHER_OWNER, 101, wav101, null);
        assertTrue(provider.displayName(otherOwnerFinal).startsWith("MCLite_7_101_original"));

        // 建立两条 DONE 索引并验证按位置/账号可读。
        CacheEntry entry101 = insertDone(OWNER, 101, "晨雾", treeKey, final101, wav101.length);
        CacheEntry entry102 = insertDone(OWNER, 102, "夜航", treeKey, final102, wav102.length);
        assertEquals(2, store.cachedForSong(OWNER, 101).size() + store.cachedForSong(OWNER, 102).size());
        assertEquals(CacheFiles.EntryStatus.READY, CacheFiles.inspectEntry(app, entry101).status);
        assertEquals("content", CacheFiles.playableUri(entry101).getScheme());

        // 直接验证 LiteDataSource 的 content:// 分支（整首 + 带偏移 Range；ContentDataSource 可定位读取）。
        AtomicReference<Integer> observed = new AtomicReference<>(-1);
        LiteDataSource.Factory factory = new LiteDataSource.Factory(api, app, (g, songId, quality) -> observed.set(g));
        DataSource whole = factory.createDataSource();
        try {
            long length = whole.open(new DataSpec.Builder().setUri(CacheFiles.playableUri(entry101)).build());
            if (length != C.LENGTH_UNSET) assertEquals(wav101.length, length);
            assertArrayEquals(wav101, readAll(whole));
            assertEquals(CacheFiles.playableUri(entry101), whole.getUri());
        } finally {
            whole.close();
        }
        DataSource ranged = factory.createDataSource();
        try {
            ranged.open(new DataSpec.Builder().setUri(CacheFiles.playableUri(entry101))
                    .setPosition(1024).setLength(2048).build());
            byte[] part = readAll(ranged);
            assertEquals(2048, part.length);
            assertArrayEquals(Arrays.copyOfRange(wav101, 1024, 3072), part);
        } finally {
            ranged.close();
        }

        // 真实 PlaybackService 播放 content:// 缓存 WAV、拖动与切歌（不经过文件路径/HTTP）。
        controller = Robolectric.buildService(PlaybackService.class);
        PlaybackService service = controller.create().get();
        service.setListener(latest::set);
        Song song101 = new Song(101, "晨雾", "林间电台", "清晨", "", 2_000);
        Song song102 = new Song(102, "夜航", "北岸", "潮汐", "", 2_000);
        service.play(new ArrayList<>(Arrays.asList(song101, song102)), 0, "original", true);
        waitFor(() -> latest.get() != null && latest.get().playing, 20_000);
        assertTrue(latest.get().usingCache);
        assertEquals(entry101.id, latest.get().localEntryId);
        assertEquals("original", latest.get().actualQuality);
        assertEquals(101, latest.get().song.id);
        service.seekTo(500);
        waitFor(() -> latest.get().positionMs >= 400, 5_000);
        service.next();
        waitFor(() -> latest.get().song.id == 102 && latest.get().usingCache && latest.get().playing, 20_000);
        assertEquals(entry102.id, latest.get().localEntryId);
        service.stopPlayback();
        waitFor(() -> latest.get() != null && latest.get().idle(), 5_000);
        controller.destroy();
        controller = null;

        // 个人文件、子目录与其它账号文件始终完好。
        assertTrue(new File(physicalRoot, "我的歌.mp3").isFile());
        assertEquals("personal-audio", provider.readFile("primary:MusicCloudLiteTest/我的歌.mp3"));
        assertTrue(new File(physicalRoot, "album/inner.txt").isFile());
        assertTrue(provider.docExists(otherOwnerFinal));

        // 删除单条：只删记录到的 102 文档，且仅在无其它 DONE 时清理离线资源（这里无资源）。
        assertTrue(CacheFiles.deleteEntry(app, OWNER, entry102));
        assertNotNull(store.remove(OWNER, entry102.id));
        assertFalse(provider.docExists(final102));
        assertTrue(provider.docExists(final101));
        assertTrue(provider.docExists(otherOwnerFinal));
        assertTrue(new File(physicalRoot, "我的歌.mp3").isFile());

        // 清空当前账号：只删 MCLite_42_ 前缀的文档；不递归删除 album 目录，不误删个人/其它账号文件。
        CacheEntry still101 = store.find(OWNER, entry101.id);
        List<CacheEntry> remaining = new ArrayList<>();
        remaining.add(still101);
        List<Long> failed = CacheFiles.clearLocation(app, OWNER, treeKey, remaining);
        assertTrue("清空应全部成功", failed.isEmpty());
        store.deleteIds(OWNER, Arrays.asList(still101.id));
        assertTrue(store.entries(OWNER).isEmpty());
        assertFalse("当前账号的缓存文档应被删除", provider.docExists(final101));
        assertTrue("个人文件必须保留", provider.docExists("primary:MusicCloudLiteTest/我的歌.mp3"));
        assertTrue("其它个人文件必须保留", provider.docExists("primary:MusicCloudLiteTest/personal.txt"));
        assertTrue("子目录必须保留", new File(physicalRoot, "album/inner.txt").isFile());
        assertTrue("其它账号缓存必须保留", provider.docExists(otherOwnerFinal));
        assertEquals("personal-audio", provider.readFile("primary:MusicCloudLiteTest/我的歌.mp3"));
    }

    @Test
    public void revokedPermissionKeepsIndexBlocksDeleteAndClearThenRecovers() throws Exception {
        byte[] wav = wavBytes(30.0);
        String finalUri = writeSaf(OWNER, 101, wav, null);
        CacheEntry entry = insertDone(OWNER, 101, "晨雾", treeKey, finalUri, wav.length);
        assertEquals(CacheFiles.EntryStatus.READY, CacheFiles.inspectEntry(app, entry).status);
        assertEquals(1, store.cachedForSong(OWNER, 101).size());

        // 模拟用户撤销文件夹授权 / 提供商不可访问：索引与文件保留，不写回内置、不误删。
        app.getContentResolver().releasePersistableUriPermission(treeUri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        CacheLocation.Availability lost = CacheLocation.inspect(app, OWNER, treeKey);
        assertEquals(CacheLocation.Code.PERMISSION_LOST, lost.code);
        assertFalse(lost.readable());
        assertEquals(CacheFiles.EntryStatus.LOCATION_UNAVAILABLE, CacheFiles.inspectEntry(app, entry).status);
        assertEquals("授权失效时不得返回可播放缓存", 0, store.cachedForSong(OWNER, 101).size());
        assertEquals("授权失效时不下发 prune 删除", 0, store.pruneMissing(OWNER).size());
        assertNotNull("索引必须保留", store.find(OWNER, entry.id));
        assertEquals("DONE 行仍保留", CacheEntry.DONE, store.find(OWNER, entry.id).state);
        assertFalse("不得把文件转存到内置目录", CacheStorage.ownerDirectory(app, OWNER).exists());
        assertTrue("文件仍在 SAF 树中", provider.docExists(finalUri));
        assertFalse("授权失效时拒绝删除文件", CacheFiles.deleteEntry(app, OWNER, entry));
        List<Long> failed = CacheFiles.clearLocation(app, OWNER, treeKey, Arrays.asList(entry));
        assertEquals("授权失效时拒绝清空", 1, failed.size());
        assertTrue("拒绝清空后文档必须保留", provider.docExists(finalUri));
        assertNotNull("拒绝清空后索引必须保留", store.find(OWNER, entry.id));

        // 重新授权同一棵树：恢复识别，索引仍有效，可播放/删除。
        app.getContentResolver().takePersistableUriPermission(treeUri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        assertEquals(CacheLocation.Code.READY, CacheLocation.inspect(app, OWNER, treeKey).code);
        assertEquals(1, store.cachedForSong(OWNER, 101).size());
        assertEquals(0, store.pruneMissing(OWNER).size());
        assertTrue(CacheFiles.deleteEntry(app, OWNER, entry));
        assertFalse(provider.docExists(finalUri));
        assertNotNull(store.remove(OWNER, entry.id));
    }

    @Test
    public void unavailableTreeDoesNotWriteInternalAndRecoversWhenTreeReturns() throws Exception {
        // 删除树根后（模拟整个文件夹被移除）：位置不可用，不落内置。
        deleteRecursively(physicalRoot);
        physicalRoot.mkdirs();
        provider.resetRoot(); // 目录还在但根文档暂时消失
        CacheLocation.Availability missing = CacheLocation.inspect(app, OWNER, treeKey);
        assertFalse(missing.readable());
        byte[] wav = wavBytes(30.0);
        try {
            CacheFiles.openWriter(app, OWNER, treeKey, 101, "audio/wav", null);
            fail("树根不可用时必须拒绝写入");
        } catch (IOException expected) {
            // 明确失败，不写内置。
        }
        assertFalse("不可用时绝不能写回内置目录", CacheStorage.ownerDirectory(app, OWNER).exists());
        assertTrue(provider.listAppDocs(OWNER).isEmpty());

        // 重新创建根目录文档后恢复。
        provider.restoreRoot();
        CacheLocation.Availability back = CacheLocation.inspect(app, OWNER, treeKey);
        assertTrue(back.writable());
        String uri = writeSaf(OWNER, 101, wav, null);
        assertTrue(provider.docExists(uri));
    }

    @Test
    public void providerSanityDirectContentResolverWrite() throws Exception {
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, FakeDocumentsProvider.TREE_ID);
        Bundle in = new Bundle();
        in.putParcelable("uri", parent);
        in.putString("_display_name", "probe.bin");
        in.putString("mime_type", "application/octet-stream");
        Bundle out = app.getContentResolver().call(parent, "android:createDocument", null, in);
        Uri doc = out.getParcelable("uri");
        assertNotNull(doc);
        try (OutputStream output = app.getContentResolver().openOutputStream(doc, "w")) {
            assertNotNull(output);
            output.write(new byte[]{1, 2, 3, 4});
            output.flush();
        }
        assertEquals(4, provider.size(doc.toString()));
        assertEquals(4, provider.docFile(doc.toString()).length());
    }

    @Test
    public void safCommitNeverOverwritesExistingSameNameDocument() throws Exception {
        // 一些第三方 provider 的 rename 可能覆盖同名文档；AOSP 9 使用 buildUniqueFile，但不能把安全性寄托在 provider 行为上。
        provider.renameOverwrites = true;
        String personalName = "MCLite_42_101_original.wav";
        byte[] personalBytes = "personal-file-must-survive".getBytes(StandardCharsets.UTF_8);
        String personalId = provider.putPersonalFile(personalName, personalBytes);
        byte[] wav = wavBytes(2.0);
        String[] partial = new String[1];
        String finalUri = writeSaf(OWNER, 101, wav, partial);

        assertNotEquals("不得复用已存在的同名个人文档", provider.docUriOf(personalId).toString(), finalUri);
        assertEquals("个人文件内容必须原样保留", "personal-file-must-survive", provider.readFile(personalId));
        assertTrue("新建缓存文档必须可读且长度一致", provider.docExists(finalUri)
                && provider.size(finalUri) == wav.length);
        String finalName = provider.displayName(finalUri);
        assertTrue("新文档仍应带当前账号前缀：" + finalName,
                finalName.startsWith(CacheFiles.treeOwnerPrefix(OWNER)));
        assertNotEquals("provider 应为新文档生成不冲突名称", personalName, finalName);
        assertFalse("临时文档应已清理", partial[0] != null && provider.docExists(partial[0]));
        assertTrue("旧个人文档仍在", provider.docExists(personalId));
    }

    @Test
    public void reviewPersonalNameSurvivesClear() throws Exception {
        String personal = provider.putPersonalFile("MCLite_42_101_original.wav", new byte[]{3, 4, 5});
        byte[] data = new byte[]{1, 2, 3, 4};
        String audio = writeSaf(OWNER, 101, data, null);
        assertTrue(provider.docExists(personal));
        assertNotEquals(provider.docUriOf(personal).toString(), audio);
        insertDone(OWNER, 101, "test", treeKey, audio, data.length);
        CacheFiles.clearLocation(app, OWNER, treeKey, store.entries(OWNER));
        assertFalse(provider.docExists(audio));
        assertTrue("untracked same-name file was deleted by clearLocation", provider.docExists(personal));
    }

    @Test
    public void reviewPersonalPartialSurvivesCleanup() throws Exception {
        String personal = provider.putPersonalFile("MCLite_42_notes.part", new byte[]{4, 5});
        assertTrue(provider.docExists(personal));
        CacheFiles.cleanupLocationPartials(app, OWNER, treeKey);
        assertTrue("untracked partial was deleted by cleanupLocationPartials", provider.docExists(personal));
    }

    private String externalDeleteAndRefresh() throws Exception {
        String old = writeSaf(OWNER, 101, new byte[]{1, 2, 3, 4}, null);
        insertDone(OWNER, 101, "A", treeKey, old, 4);
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), Uri.parse(old)));
        assertFalse(provider.docExists(old));
        CacheRefresh.Snapshot updated = CacheRefresh.load(app, OWNER);
        assertEquals(1, updated.pruned.size());
        assertNull(store.findOriginal(OWNER, 101));
        System.out.println("TRACKED_AFTER_PRUNE=" + store.isTrackedSafDocument(OWNER, treeKey, old));
        return old;
    }

    @Test
    public void codexRetryAfterExternalRemoval() throws Exception {
        externalDeleteAndRefresh();
        Song song = new Song(101, "A", "artist", "", "", 2000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, treeKey));
        CacheEntry row = store.findOriginal(OWNER, 101);
        assertTrue(store.markRunning(OWNER, row.id, "original"));
        String second = writeSaf(OWNER, 101, new byte[]{1, 2, 3, 4}, null);
        assertTrue(store.finishDone(OWNER, row.id, second, 4, "audio/wav", "original"));
        assertTrue(provider.docExists(second));
    }

    @Test
    public void codexPersonalReuseAfterRemoval() throws Exception {
        String old = externalDeleteAndRefresh();
        String other = writeSaf(OWNER, 102, new byte[]{9, 8, 7, 6}, null);
        insertDone(OWNER, 102, "B", treeKey, other, 4);
        String mine = provider.putPersonalFile("MCLite_42_101_original.wav", new byte[]{8, 7, 6, 5, 4, 3, 2});
        assertEquals(old, provider.docUriOf(mine).toString());
        assertTrue(provider.docExists(mine));
        CacheFiles.clearLocation(app, OWNER, treeKey, store.entries(OWNER));
        assertFalse(provider.docExists(other));
        assertTrue("personal replacement deleted after index was pruned", provider.docExists(mine));
    }

    @Test
    public void codexOrdinaryDeleteThenRetry() throws Exception {
        String old = writeSaf(OWNER, 101, new byte[]{1, 2, 3, 4}, null);
        CacheEntry first = insertDone(OWNER, 101, "A", treeKey, old, 4);
        assertTrue(CacheFiles.deleteEntry(app, OWNER, first));
        assertNotNull(store.remove(OWNER, first.id));
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, old));
        String second = writeSaf(OWNER, 101, new byte[]{1, 2, 3, 4}, null);
        insertDone(OWNER, 101, "A", treeKey, second, 4);
        assertTrue(provider.docExists(second));
    }

    @Test
    public void codexReplacementWhileStillIndexed() throws Exception {
        String old = writeSaf(OWNER, 101, new byte[]{1, 2, 3, 4}, null);
        insertDone(OWNER, 101, "A", treeKey, old, 4);
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), Uri.parse(old)));
        String mine = provider.putPersonalFile("MCLite_42_101_original.wav", new byte[]{8, 7, 6, 5, 4, 3, 2});
        assertEquals(old, provider.docUriOf(mine).toString());
        CacheRefresh.Snapshot s = CacheRefresh.load(app, OWNER);
        CacheEntry row = store.findOriginal(OWNER, 101);
        System.out.println("SCAN_STATE=" + s.fileStates.get(row.id).status);
        CacheFiles.clearLocation(app, OWNER, treeKey, store.entries(OWNER));
        assertTrue("replacement with different length incorrectly removed", provider.docExists(mine));
    }

    @Test
    public void sameLengthReplacementIsNeverDeletedByDeleteOrClear() throws Exception {
        String old = writeSaf(OWNER, 101, new byte[]{1, 2, 3, 4}, null);
        CacheEntry entry = insertDone(OWNER, 101, "A", treeKey, old, 4);
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), Uri.parse(old)));
        String mine = provider.putPersonalFile("MCLite_42_101_original.wav", new byte[]{9, 8, 7, 6});
        assertEquals(old, provider.docUriOf(mine).toString());
        assertEquals(4, provider.size(provider.docUriOf(mine).toString()));

        CacheRefresh.Snapshot scan = CacheRefresh.load(app, OWNER);
        assertEquals("同长度替换按大小扫描仍为 READY，必须由删除前摘要校验拦截",
                CacheFiles.EntryStatus.READY, scan.fileStates.get(entry.id).status);
        assertNotNull(store.findOriginal(OWNER, 101));
        assertFalse("单条删除必须拒绝同长度替换文件", CacheFiles.deleteEntry(app, OWNER, entry));
        assertTrue(provider.docExists(mine));
        CacheFiles.ClearOutcome clear = CacheFiles.clearLocationChecked(app, OWNER, treeKey, store.entries(OWNER));
        assertTrue("同长度替换清空必须报告未清理", clear.failed.contains(entry.id));
        assertTrue(clear.ownershipUnverified);
        assertTrue("被替换的个人文件必须保留", provider.docExists(mine));
        assertTrue("无法核实归属时保留登记与索引", store.isTrackedSafDocument(OWNER, treeKey, old)
                && store.find(OWNER, entry.id) != null);

        // 撤销权限与恢复权限不能绕过内容身份校验。
        app.getContentResolver().releasePersistableUriPermission(treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        assertFalse(CacheFiles.deleteEntry(app, OWNER, entry));
        assertTrue(provider.docExists(mine));
        app.getContentResolver().takePersistableUriPermission(treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        assertFalse("恢复权限后仍应识别为被替换文件", CacheFiles.deleteEntry(app, OWNER, entry));
        assertTrue(provider.docExists(mine));
    }

    @Test
    public void emptyReplacementIsNotPrunedOrDeleted() throws Exception {
        String old = writeSaf(OWNER, 101, new byte[]{1, 2, 3, 4}, null);
        CacheEntry entry = insertDone(OWNER, 101, "A", treeKey, old, 4);
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), Uri.parse(old)));
        String mine = provider.putPersonalFile("MCLite_42_101_original.wav", new byte[0]);
        assertEquals(old, provider.docUriOf(mine).toString());
        assertEquals(0, provider.size(provider.docUriOf(mine).toString()));

        CacheRefresh.Snapshot scan = CacheRefresh.load(app, OWNER);
        assertEquals(CacheFiles.EntryStatus.CORRUPT, scan.fileStates.get(entry.id).status);
        assertTrue("空文件不是“明确不存在”，不得自动清理索引/归属", scan.pruned.isEmpty());
        assertNotNull(store.find(OWNER, entry.id));
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, old, DownloadStore.DOC_FINAL));
        assertFalse(CacheFiles.deleteEntry(app, OWNER, entry));
        CacheFiles.ClearOutcome clear = CacheFiles.clearLocationChecked(app, OWNER, treeKey, store.entries(OWNER));
        assertTrue(clear.failed.contains(entry.id));
        assertTrue(clear.ownershipUnverified);
        assertTrue("空替换文件必须保留", provider.docExists(mine));
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, old));
    }

    @Test
    public void providerQueryOrReadFailureKeepsOwnershipThenRecovers() throws Exception {
        String uri = writeSaf(OWNER, 101, new byte[]{1, 2, 3, 4}, null);
        CacheEntry entry = insertDone(OWNER, 101, "A", treeKey, uri, 4);
        provider.failFileQueries = true;
        try {
            CacheRefresh.Snapshot scan = CacheRefresh.load(app, OWNER);
            assertTrue("查询异常不得被当作不存在而清理", scan.pruned.isEmpty());
            assertEquals(CacheFiles.EntryStatus.IO_ERROR, scan.fileStates.get(entry.id).status);
        assertNotNull(store.find(OWNER, entry.id));
            assertTrue(store.isTrackedSafDocument(OWNER, treeKey, uri, DownloadStore.DOC_FINAL));
            assertFalse("查询异常时不得删除文件", CacheFiles.deleteEntry(app, OWNER, entry));
            CacheFiles.ClearOutcome clear = CacheFiles.clearLocationChecked(app, OWNER, treeKey, store.entries(OWNER));
            assertTrue(clear.failed.contains(entry.id));
            assertTrue(clear.ownershipUnverified);
            assertTrue(provider.docExists(uri));
            assertTrue(store.isTrackedSafDocument(OWNER, treeKey, uri));
        } finally {
            provider.failFileQueries = false;
        }
        provider.failFileStreams = true;
        try {
            assertFalse("内容读取异常时不得删除文件", CacheFiles.deleteEntry(app, OWNER, entry));
            CacheFiles.ClearOutcome clear = CacheFiles.clearLocationChecked(app, OWNER, treeKey, store.entries(OWNER));
            assertTrue(clear.failed.contains(entry.id));
            assertTrue(clear.ownershipUnverified);
            assertTrue(provider.docExists(uri));
            assertTrue(store.isTrackedSafDocument(OWNER, treeKey, uri));
        } finally {
            provider.failFileStreams = false;
        }
        assertTrue("provider 恢复后可正常删除", CacheFiles.deleteEntry(app, OWNER, entry));
        assertFalse(provider.docExists(uri));
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, uri));
    }

    @Test
    public void cardRemovalKeepsOwnershipAndRecovers() throws Exception {
        String uri = writeSaf(OWNER, 101, new byte[]{1, 2, 3, 4}, null);
        CacheEntry entry = insertDone(OWNER, 101, "A", treeKey, uri, 4);
        provider.resetRoot();
        try {
            CacheRefresh.Snapshot scan = CacheRefresh.load(app, OWNER);
            assertTrue("拔卡/树根缺失不得清理索引/归属", scan.pruned.isEmpty());
            assertEquals(CacheFiles.EntryStatus.LOCATION_UNAVAILABLE, scan.fileStates.get(entry.id).status);
        assertNotNull(store.find(OWNER, entry.id));
            assertTrue(store.isTrackedSafDocument(OWNER, treeKey, uri, DownloadStore.DOC_FINAL));
            assertFalse(CacheFiles.deleteEntry(app, OWNER, entry));
            CacheFiles.ClearOutcome clear = CacheFiles.clearLocationChecked(app, OWNER, treeKey, store.entries(OWNER));
            assertTrue(clear.failed.contains(entry.id));
            assertTrue(provider.docExists(uri));
        } finally {
            provider.restoreRoot();
        }
        CacheRefresh.Snapshot recovered = CacheRefresh.load(app, OWNER);
        assertTrue(recovered.pruned.isEmpty());
        assertEquals(CacheFiles.EntryStatus.READY, recovered.fileStates.get(entry.id).status);
        assertTrue("重新挂载/授权恢复后可正常删除", CacheFiles.deleteEntry(app, OWNER, entry));
        assertFalse(provider.docExists(uri));
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, uri));
    }

    @Test
    public void redownloadAfterExternalRemovalWithoutRefreshPlaysAndLeavesNoResidue() throws Exception {
        byte[] wav = wavBytes(2.0);
        String old = writeSaf(OWNER, 101, wav, null);
        CacheEntry entry = insertDone(OWNER, 101, "A", treeKey, old, wav.length);
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), Uri.parse(old)));

        Song song = new Song(101, "A", "artist", "", "", 2_000);
        assertEquals("未刷新时重新入队应探测到缺失并撤销旧归属",
                DownloadStore.ENQUEUE_REQUEUED, store.enqueueOriginal(OWNER, song, treeKey));
        CacheEntry requeued = store.findOriginal(OWNER, 101);
        assertEquals(CacheEntry.QUEUED, requeued.state);
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, old));
        assertTrue(store.markRunning(OWNER, requeued.id, "original"));
        String second = writeSaf(OWNER, 101, wav, null);
        assertEquals("provider 复用同一 URI 时仍应提交成功", old, second);
        assertTrue(store.finishDone(OWNER, requeued.id, second, wav.length, "audio/wav", "original"));
        CacheEntry done = store.findOriginal(OWNER, 101);
        assertEquals(CacheEntry.DONE, done.state);
        assertEquals(second, done.path);
        assertFalse("新 DONE 行应关联新的归属 token", done.docToken.isEmpty());
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, second, DownloadStore.DOC_FINAL));
        assertEquals(1, store.trackedSafDocuments(OWNER, treeKey, 0).size());
        for (String appDoc : provider.listAppDocs(OWNER)) {
            assertFalse("不得残留临时文档：" + appDoc, appDoc.endsWith(".part"));
        }
        assertEquals(1, provider.listAppDocs(OWNER).size());

        controller = Robolectric.buildService(PlaybackService.class);
        PlaybackService service = controller.create().get();
        service.setListener(latest::set);
        service.play(new ArrayList<>(Collections.singletonList(song)), 0, "original", true);
        waitFor(() -> latest.get() != null && latest.get().playing, 20_000);
        assertTrue(latest.get().usingCache);
        assertEquals(done.id, latest.get().localEntryId);
        service.stopPlayback();
        waitFor(() -> latest.get() != null && latest.get().idle(), 5_000);
        controller.destroy();
        controller = null;

        CacheFiles.ClearOutcome clear = CacheFiles.clearLocationChecked(app, OWNER, treeKey, store.entries(OWNER));
        assertTrue(clear.failed.isEmpty());
        store.deleteIds(OWNER, Arrays.asList(done.id));
        assertFalse(provider.docExists(second));
        assertTrue(store.trackedSafDocuments(OWNER, treeKey, 0).isEmpty());
        assertTrue(provider.listAppDocs(OWNER).isEmpty());
        assertNotNull(entry);
    }

    @Test
    public void stalePruneSnapshotDoesNotRevokeNewOwnership() throws Exception {
        byte[] data = new byte[]{1, 2, 3, 4};
        String old = writeSaf(OWNER, 101, data, null);
        CacheEntry oldSnapshot = insertDone(OWNER, 101, "A", treeKey, old, 4);
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), Uri.parse(old)));
        Song song = new Song(101, "A", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_REQUEUED, store.enqueueOriginal(OWNER, song, treeKey));
        CacheEntry row = store.findOriginal(OWNER, 101);
        assertTrue(store.markRunning(OWNER, row.id, "original"));
        String second = writeSaf(OWNER, 101, data, null);
        assertTrue(store.finishDone(OWNER, row.id, second, 4, "audio/wav", "original"));
        CacheEntry current = store.findOriginal(OWNER, 101);
        assertNotEquals("新登记应有新的 token", oldSnapshot.docToken, current.docToken);
        assertFalse(current.docToken.isEmpty());

        List<CacheEntry> removed = store.removeConfirmedMissing(OWNER, Collections.singletonList(oldSnapshot));
        assertTrue("旧扫描快照不得删除新 DONE 行", removed.isEmpty());
        assertNotNull("新索引必须保留", store.findOriginal(OWNER, 101));
        assertTrue("旧扫描不得撤销新归属",
                store.isTrackedSafDocument(OWNER, treeKey, second, DownloadStore.DOC_FINAL));
        assertTrue(provider.docExists(second));
    }

    @Test
    public void clearSnapshotDoesNotDeleteConcurrentlyCompletedNewRow() throws Exception {
        byte[] data = new byte[]{1, 2, 3, 4};
        String first = writeSaf(OWNER, 101, data, null);
        CacheEntry firstEntry = insertDone(OWNER, 101, "A", treeKey, first, 4);
        List<CacheEntry> snapshot = Collections.singletonList(firstEntry);

        // 模拟清空拿到快照之后，另一任务完成：新文件 + 新 DONE 行。
        String later = writeSaf(OWNER, 102, data, null);
        CacheEntry laterEntry = insertDone(OWNER, 102, "B", treeKey, later, 4);
        CacheFiles.ClearOutcome clear = CacheFiles.clearLocationChecked(app, OWNER, treeKey, snapshot);
        assertTrue(clear.failed.isEmpty());
        assertFalse("快照内的旧缓存应被清理", provider.docExists(first));
        assertTrue("快照之外刚完成的新文件不得被旧清空删除", provider.docExists(later));
        assertTrue("新行归属必须保留",
                store.isTrackedSafDocument(OWNER, treeKey, later, DownloadStore.DOC_FINAL));
        assertEquals("旧快照的索引可按快照安全删除", 1, store.deleteIdsIfUnchanged(OWNER, snapshot));
        assertNull("快照内的旧索引应被删除", store.find(OWNER, firstEntry.id));
        assertNotNull("新行不能被旧快照的清理删除", store.find(OWNER, laterEntry.id));
        assertEquals(1, store.entries(OWNER).size());
    }

    @Test
    public void clearDuringCommitBeforeFinishDoneKeepsOwnershipAndFinishBindsToken() throws Exception {
        byte[] data = new byte[]{1, 2, 3, 4};
        // 普通 rename 路径：提交完成但 finishDone 尚未执行。
        Song song = new Song(150, "A", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, treeKey));
        CacheEntry running = store.findOriginal(OWNER, 150);
        assertTrue(store.markRunning(OWNER, running.id, "original"));
        AtomicReference<String> partial = new AtomicReference<>();
        CacheFiles.Writer writer = CacheFiles.openWriter(app, OWNER, treeKey, 150, "audio/wav", path -> {
            partial.set(path);
            store.updatePartialPath(OWNER, running.id, path);
        });
        String finalUri;
        try {
            writer.outputStream().write(data);
            finalUri = writer.commit(4);
        } catch (IOException failure) {
            writer.discard();
            throw failure;
        }
        CacheEntry inFlight = store.findOriginal(OWNER, 150);
        assertEquals(CacheEntry.RUNNING, inFlight.state);
        assertEquals("", inFlight.path);
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, finalUri, DownloadStore.DOC_FINAL));
        provider.deleteCalls.set(0);
        CacheFiles.ClearOutcome early = CacheFiles.clearLocationChecked(app, OWNER, treeKey,
                Collections.singletonList(inFlight));
        assertTrue("RUNNING 行不得被当作已清理", early.failed.contains(inFlight.id));
        assertTrue(early.ownershipUnverified);
        assertTrue("在途成品文件不得被清空撤销或删除", provider.docExists(finalUri));
        assertTrue("在途成品归属必须保留给 finishDone 绑定",
                store.isTrackedSafDocument(OWNER, treeKey, finalUri, DownloadStore.DOC_FINAL));
        assertNotNull(store.find(OWNER, inFlight.id));
        assertEquals("在途窗口不执行物理删除", 0, provider.deleteCalls.get());
        assertTrue(store.finishDone(OWNER, inFlight.id, finalUri, 4, "audio/wav", "original"));
        CacheEntry done = store.findOriginal(OWNER, 150);
        assertFalse("finishDone 必须绑定未被撤销的最终归属 token", done.docToken.isEmpty());
        CacheFiles.ClearOutcome later = CacheFiles.clearLocationChecked(app, OWNER, treeKey,
                Collections.singletonList(done));
        assertTrue("绑定完成后可正常清空", later.failed.isEmpty());
        assertFalse(provider.docExists(finalUri));
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, finalUri));
        assertEquals(1, store.deleteIdsIfUnchanged(OWNER, Collections.singletonList(done)));

        // 复制回退路径：提交成功前会提前清理临时路径，运行行可能已无 path/partial_path。
        String personal = provider.putPersonalFile("MCLite_42_151_original.wav", new byte[]{9, 9});
        Song copySong = new Song(151, "B", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, copySong, treeKey));
        CacheEntry copyRunning = store.findOriginal(OWNER, 151);
        assertTrue(store.markRunning(OWNER, copyRunning.id, "original"));
        CacheFiles.Writer copyWriter = CacheFiles.openWriter(app, OWNER, treeKey, 151, "audio/wav", path ->
                store.updatePartialPath(OWNER, copyRunning.id, path));
        String copyFinal;
        try {
            copyWriter.outputStream().write(data);
            copyFinal = copyWriter.commit(4);
        } catch (IOException failure) {
            copyWriter.discard();
            throw failure;
        }
        assertNotEquals("同名个人文件存在时必须复制到新文档", provider.docUriOf(personal).toString(), copyFinal);
        CacheEntry copyInFlight = store.findOriginal(OWNER, 151);
        assertEquals(CacheEntry.RUNNING, copyInFlight.state);
        assertEquals("", copyInFlight.path);
        assertEquals("复制回退成功后临时路径已提前清理", "", copyInFlight.partialPath);
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, copyFinal, DownloadStore.DOC_FINAL));
        provider.deleteCalls.set(0);
        CacheFiles.ClearOutcome copyEarly = CacheFiles.clearLocationChecked(app, OWNER, treeKey,
                Collections.singletonList(copyInFlight));
        assertTrue("路径已清空的 RUNNING 行仍不得被当作已清理", copyEarly.failed.contains(copyInFlight.id));
        assertTrue("复制得到的在途成品不得被当作孤儿撤销", provider.docExists(copyFinal));
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, copyFinal, DownloadStore.DOC_FINAL));
        assertEquals("在途复制成品不执行物理删除", 0, provider.deleteCalls.get());
        assertTrue(store.finishDone(OWNER, copyInFlight.id, copyFinal, 4, "audio/wav", "original"));
        CacheEntry copyDone = store.findOriginal(OWNER, 151);
        assertFalse(copyDone.docToken.isEmpty());
        CacheFiles.ClearOutcome copyLater = CacheFiles.clearLocationChecked(app, OWNER, treeKey,
                Collections.singletonList(copyDone));
        assertTrue(copyLater.failed.isEmpty());
        assertFalse(provider.docExists(copyFinal));
        assertEquals(1, store.deleteIdsIfUnchanged(OWNER, Collections.singletonList(copyDone)));
        assertTrue("同名个人文件必须始终保留", provider.docExists(personal));
    }

    @Test
    public void clearRefusesDoneRowWithResidualPartialAndKeepsFinalDocument() throws Exception {
        String uri = writeSaf(OWNER, 152, new byte[]{1, 2, 3, 4}, null);
        CacheEntry row = insertDone(OWNER, 152, "A", treeKey, uri, 4);
        store.getWritableDatabase().execSQL("UPDATE cache SET partial_path=? WHERE id=?",
                new Object[]{uri, row.id});
        CacheEntry inconsistent = store.find(OWNER, row.id);
        assertEquals(CacheEntry.DONE, inconsistent.state);
        assertEquals(uri, inconsistent.partialPath);
        provider.deleteCalls.set(0);
        CacheFiles.ClearOutcome clear = CacheFiles.clearLocationChecked(app, OWNER, treeKey,
                Collections.singletonList(inconsistent));
        assertTrue("DONE 残留 partial_path 与单删一样按身份不完整保留", clear.failed.contains(row.id));
        assertTrue(clear.ownershipUnverified);
        assertTrue(clear.legacyRetainedFiles.isEmpty());
        assertTrue("不得先删成品再留下永久失败行", provider.docExists(uri));
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, uri, DownloadStore.DOC_FINAL));
        assertNotNull(store.find(OWNER, row.id));
        assertEquals(0, provider.deleteCalls.get());
    }

    @Test
    public void legacyPendingPartialClearRemovesOnlyRecordAndPreservesFile() throws Exception {
        String old = prepareV3(true);
        CacheEntry running = store.findOriginal(OWNER, 101);
        store.getWritableDatabase().execSQL("UPDATE cache SET state=? WHERE id=?",
                new Object[]{CacheEntry.WAITING_WIFI, running.id});
        CacheEntry pending = store.find(OWNER, running.id);
        assertEquals(CacheEntry.WAITING_WIFI, pending.state);
        provider.deleteCalls.set(0);
        CacheFiles.ClearOutcome clear = CacheFiles.clearLocationChecked(app, OWNER, treeKey,
                Collections.singletonList(pending));
        assertTrue("旧版临时文件可显式清空并保留文件", clear.failed.isEmpty());
        assertTrue(clear.ownershipUnverified);
        assertEquals(Collections.singletonList("MCLite_42_101_original.wav.part"), clear.legacyRetainedFiles);
        assertTrue("旧版临时文件必须原样保留", provider.docExists(old));
        assertEquals("旧版临时文件不得被物理删除", 0, provider.deleteCalls.get());
        assertFalse("只应移除旧版临时归属", store.isTrackedSafDocument(OWNER, treeKey, old,
                DownloadStore.DOC_PARTIAL));
        assertEquals(1, store.deleteIdsIfUnchanged(OWNER, Collections.singletonList(pending)));
        assertNull(store.find(OWNER, pending.id));
    }

    @Test
    public void legacyPendingPartialSingleDeleteRemovesOnlyRecordAndPreservesFile() throws Exception {
        String old = prepareV3(true);
        CacheEntry running = store.findOriginal(OWNER, 101);
        store.getWritableDatabase().execSQL("UPDATE cache SET state=? WHERE id=?",
                new Object[]{CacheEntry.WAITING_WIFI, running.id});
        CacheEntry pending = store.find(OWNER, running.id);
        provider.deleteCalls.set(0);
        CacheFiles.DeleteResult result = CacheFiles.deleteEntryChecked(app, OWNER, pending);
        assertTrue(result.ok);
        assertTrue(result.recordOnly);
        assertTrue(result.ownershipUnverified);
        assertEquals("MCLite_42_101_original.wav.part", result.retainedFile);
        assertTrue("旧版临时文件必须原样保留", provider.docExists(old));
        assertEquals("旧版临时单删不得发出删除请求", 0, provider.deleteCalls.get());
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, old, DownloadStore.DOC_PARTIAL));
        assertNotNull(store.find(OWNER, pending.id));
        assertNotNull(store.removeIfUnchanged(OWNER, pending));
    }

    @Test
    public void replacedTrackedPartialIsPreservedByCleanup() throws Exception {
        Song song = new Song(101, "A", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, treeKey));
        CacheEntry running = store.findOriginal(OWNER, 101);
        assertTrue(store.markRunning(OWNER, running.id, "original"));
        AtomicReference<String> partial = new AtomicReference<>();
        CacheFiles.Writer writer = CacheFiles.openWriter(app, OWNER, treeKey, 101, "audio/wav",
                path -> {
                    partial.set(path);
                    store.updatePartialPath(OWNER, running.id, path);
                });
        try {
            writer.outputStream().write(new byte[]{1, 2, 3, 4});
            writer.outputStream().flush();
            String owned = partial.get();
            assertTrue(provider.docExists(owned));
            assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), Uri.parse(owned)));
            String mine = provider.putPersonalFile("MCLite_42_101_original.wav.part", new byte[]{9, 8, 7, 6});
            assertEquals(owned, provider.docUriOf(mine).toString());

            CacheFiles.cleanupLocationPartials(app, OWNER, treeKey);
            assertTrue("被替换的登记临时文件不得被清理", provider.docExists(mine));
            assertTrue("无法核实时保留临时归属与创建记录",
                    store.isTrackedSafDocument(OWNER, treeKey, owned, DownloadStore.DOC_PARTIAL));
            CacheFiles.ClearOutcome clear = CacheFiles.clearLocationChecked(app, OWNER, treeKey, store.entries(OWNER));
            assertTrue(clear.failed.contains(running.id));
            assertTrue(clear.ownershipUnverified);
            assertTrue(provider.docExists(mine));
        } finally {
            writer.discard();
        }
    }

    @Test
    public void renameKeepingSameUriStillTracksIdentityAndClearsSafely() throws Exception {
        provider.renameKeepsUri = true;
        byte[] data = new byte[]{1, 2, 3, 4};
        String[] partial = new String[1];
        String finalUri = writeSaf(OWNER, 101, data, partial);
        assertEquals("provider 保持同一 URI 时仍应提交成功", partial[0], finalUri);
        CacheEntry entry = insertDone(OWNER, 101, "A", treeKey, finalUri, data.length);
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, finalUri, DownloadStore.DOC_FINAL));
        assertEquals(1, store.trackedSafDocuments(OWNER, treeKey, 0).size());
        assertTrue(CacheFiles.deleteEntry(app, OWNER, entry));
        assertFalse(provider.docExists(finalUri));
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, finalUri));
    }

    @Test
    public void reCacheAfterReplacementUsesNewUriAndKeepsReplacement() throws Exception {
        String old = writeSaf(OWNER, 101, new byte[]{1, 2, 3, 4}, null);
        insertDone(OWNER, 101, "A", treeKey, old, 4);
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), Uri.parse(old)));
        String mine = provider.putPersonalFile("MCLite_42_101_original.wav", new byte[]{8, 7, 6, 5, 4, 3, 2});
        assertEquals(old, provider.docUriOf(mine).toString());
        CacheRefresh.Snapshot scan = CacheRefresh.load(app, OWNER);
        assertEquals(CacheFiles.EntryStatus.CORRUPT, scan.fileStates.get(store.findOriginal(OWNER, 101).id).status);

        // 应用重试：探测到长度不符 → 重新入队；下载走复制回退到新 URI，不覆盖同名个人文件。
        Song song = new Song(101, "A", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_REQUEUED, store.enqueueOriginal(OWNER, song, treeKey));
        CacheEntry row = store.findOriginal(OWNER, 101);
        assertTrue(store.markRunning(OWNER, row.id, "original"));
        String second = writeSaf(OWNER, 101, new byte[]{1, 2, 3, 4}, null);
        assertNotEquals("同名个人文件存在时必须走新 URI", old, second);
        assertTrue(store.finishDone(OWNER, row.id, second, 4, "audio/wav", "original"));
        assertTrue("个人替换文件必须原样保留", provider.docExists(mine));
        assertTrue("新缓存文档存在", provider.docExists(second));
        CacheEntry done = store.findOriginal(OWNER, 101);
        assertEquals(second, done.path);
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, second, DownloadStore.DOC_FINAL));

        CacheFiles.ClearOutcome clear = CacheFiles.clearLocationChecked(app, OWNER, treeKey, store.entries(OWNER));
        assertFalse("新缓存应被清理", provider.docExists(second));
        assertTrue("被替换的旧路径个人文件必须保留", provider.docExists(mine));
        assertFalse("旧失效归属应被撤销", store.isTrackedSafDocument(OWNER, treeKey, old));
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, second));
        assertTrue("存在被替换旧文件时应提示归属无法核实", clear.ownershipUnverified);
    }

    @Test public void independentUpgradePartialReplacement() throws Exception {
        String old=prepareV3(true);
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(),Uri.parse(old)));
        String mine=provider.putPersonalFile("MCLite_42_101_original.wav.part",new byte[]{8,7,6,5,4,3,2});
        assertEquals(old,provider.docUriOf(mine).toString());
        CacheFiles.cleanupPartials(app,OWNER,store.entries(OWNER));
        assertTrue("upgraded partial replacement deleted",provider.docExists(mine));
    }
    @Test public void independentUpgradeFinalWithPreservedTime() throws Exception {
        String old=prepareV3(false);
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(),Uri.parse(old)));
        String mine=provider.putPersonalFile("MCLite_42_101_original.wav",new byte[]{9,8,7,6});
        assertEquals(old,provider.docUriOf(mine).toString());
        assertTrue(provider.docFile(old).setLastModified(store.findOriginal(OWNER,101).updatedAt-86400000L));
        CacheFiles.clearLocationChecked(app,OWNER,treeKey,store.entries(OWNER));
        assertTrue("upgraded final replacement deleted",provider.docExists(mine));
    }
    @Test public void independentTransientReadFileNotFound() throws Exception {
        String old=writeSaf(OWNER,101,new byte[]{1,2,3,4},null);
        CacheEntry row=insertDone(OWNER,101,"A",treeKey,old,4);
        assertTrue(provider.docExists(old));
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(),Uri.parse(old)));
        String mine=provider.putPersonalFile("MCLite_42_101_original.wav",new byte[]{8,7,6,5});
        assertEquals(old,provider.docUriOf(mine).toString());
        Shadows.shadowOf(app.getContentResolver()).registerInputStreamSupplier(Uri.parse(old),()->new InputStream(){
            @Override public int read() throws IOException {throw new FileNotFoundException("temporary open/read failure");}
        });
        assertTrue(CacheFiles.inspectEntry(app,row).ready());
        boolean ok=CacheFiles.deleteEntry(app,OWNER,row);
        assertTrue("read failure deleted existing document",provider.docExists(old));
        assertFalse(ok);
    }
    @Test public void independentLongerPartialReplacement() throws Exception {
        Song song = new Song(101,"A","x","","",2000);
        assertEquals(DownloadStore.ENQUEUE_ADDED,store.enqueueOriginal(OWNER,song,treeKey));
        CacheEntry row=store.findOriginal(OWNER,101);
        assertTrue(store.markRunning(OWNER,row.id,"original"));
        AtomicReference<String> path=new AtomicReference<>();
        CacheFiles.Writer writer=CacheFiles.openWriter(app,OWNER,treeKey,101,"audio/wav",p->{path.set(p);store.updatePartialPath(OWNER,row.id,p);});
        writer.outputStream().write(new byte[]{1,2,3,4});
        writer.outputStream().close();
        String old=path.get();
        assertEquals(4L,store.findTrackedSafDocument(OWNER,treeKey,old).size);
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(),Uri.parse(old)));
        String mine=provider.putPersonalFile("MCLite_42_101_original.wav.part",new byte[]{1,2,3,4,8,7,6,5});
        assertEquals(old,provider.docUriOf(mine).toString());
        CacheFiles.cleanupPartials(app,OWNER,store.entries(OWNER));
        assertTrue("longer partial replacement deleted",provider.docExists(mine));
    }
    @Test public void independentNewFinalWithPreservedTime() throws Exception {
        String old=writeSaf(OWNER,101,new byte[]{1,2,3,4},null);
        CacheEntry row=insertDone(OWNER,101,"A",treeKey,old,4);
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(),Uri.parse(old)));
        String mine=provider.putPersonalFile("MCLite_42_101_original.wav",new byte[]{9,8,7,6});
        assertEquals(old,provider.docUriOf(mine).toString());
        assertTrue(provider.docFile(old).setLastModified(row.updatedAt-86400000L));
        CacheFiles.clearLocationChecked(app,OWNER,treeKey,store.entries(OWNER));
        assertTrue("new final replacement deleted",provider.docExists(mine));
    }

    @Test
    public void legacyPartialRedownloadAllocatesNewDocumentAndIsNeverDeleted() throws Exception {
        String old = prepareV3(true);
        provider.deleteCalls.set(0);
        CacheFiles.cleanupPartials(app, OWNER, store.entries(OWNER));
        assertTrue("旧版临时文件无内容凭据，不得自动删除", provider.docExists(old));
        assertTrue("有创建行时保留归属等待重排",
                store.isTrackedSafDocument(OWNER, treeKey, old, DownloadStore.DOC_PARTIAL));
        assertEquals("清理不得发起删除请求", 0, provider.deleteCalls.get());

        CacheEntry before = store.findOriginal(OWNER, 101);
        assertEquals(CacheEntry.RUNNING, before.state);
        assertEquals(1, store.requeueRunning(OWNER));
        CacheEntry queued = store.findOriginal(OWNER, 101);
        assertEquals(CacheEntry.QUEUED, queued.state);
        assertEquals("", queued.partialPath);
        assertTrue(store.markRunning(OWNER, queued.id, "original"));
        AtomicReference<String> newPartial = new AtomicReference<>();
        CacheFiles.Writer writer = CacheFiles.openWriter(app, OWNER, treeKey, 101, "audio/wav", path -> {
            newPartial.set(path);
            store.updatePartialPath(OWNER, queued.id, path);
        });
        String finalUri;
        try {
            writer.outputStream().write(new byte[]{1, 2, 3, 4});
            finalUri = writer.commit(4);
        } catch (IOException failure) {
            writer.discard();
            throw failure;
        }
        assertNotEquals("重新下载必须分配新的临时文档", old, newPartial.get());
        assertNotEquals("旧版残留文件占名时新最终文档也必须使用新 URI", old, finalUri);
        assertTrue(store.finishDone(OWNER, queued.id, finalUri, 4, "audio/wav", "original"));
        assertTrue("旧版临时文件仍保留", provider.docExists(old));
        assertTrue("新最终缓存必须存在", provider.docExists(finalUri));
        assertFalse("新临时文档应已提交", provider.docExists(newPartial.get()));
        CacheEntry done = store.findOriginal(OWNER, 101);
        assertEquals(CacheEntry.DONE, done.state);
        assertEquals(finalUri, done.path);
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, finalUri, DownloadStore.DOC_FINAL));
        assertTrue("旧版孤儿登记仍在，等待下次清理只撤销归属",
                store.isTrackedSafDocument(OWNER, treeKey, old, DownloadStore.DOC_PARTIAL));

        provider.deleteCalls.set(0);
        CacheFiles.cleanupPartials(app, OWNER, store.entries(OWNER));
        assertTrue("旧版文件必须继续保留", provider.docExists(old));
        assertFalse("无创建行的旧版孤儿只撤销归属", store.isTrackedSafDocument(OWNER, treeKey, old));
        assertEquals("清理旧版孤儿不得发出删除请求", 0, provider.deleteCalls.get());
        assertTrue("新最终文档不受影响", provider.docExists(finalUri));
    }

    @Test
    public void legacyFinalClearOnlyRemovesRecordAndRecacheUsesNewDocument() throws Exception {
        String old = prepareV3(false);
        CacheEntry snapshot = store.findOriginal(OWNER, 101);
        assertEquals(CacheEntry.DONE, snapshot.state);
        provider.deleteCalls.set(0);
        CacheFiles.ClearOutcome clear = CacheFiles.clearLocationChecked(app, OWNER, treeKey,
                Collections.singletonList(snapshot));
        assertTrue("旧版成品可仅移除记录，不应作为失败保留", clear.failed.isEmpty());
        assertTrue(clear.ownershipUnverified);
        assertEquals(Collections.singletonList("MCLite_42_101_original.wav"), clear.legacyRetainedFiles);
        assertTrue("旧版成品文件必须保留", provider.docExists(old));
        assertEquals("不得对旧版成品发出删除请求", 0, provider.deleteCalls.get());
        assertFalse("旧版登记应从归属表移除", store.isTrackedSafDocument(OWNER, treeKey, old));
        assertEquals(1, store.deleteIdsIfUnchanged(OWNER, Collections.singletonList(snapshot)));
        assertNull(store.find(OWNER, snapshot.id));

        Song song = new Song(101, "A", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, treeKey));
        CacheEntry row = store.findOriginal(OWNER, 101);
        assertTrue(store.markRunning(OWNER, row.id, "original"));
        String replacement = writeSaf(OWNER, 101, new byte[]{1, 2, 3, 4}, null);
        assertNotEquals("旧成品占名时重下必须使用新 URI", old, replacement);
        assertTrue("旧版保留文件不得被覆盖", provider.docExists(old));
        assertTrue(provider.docExists(replacement));
        assertTrue(store.finishDone(OWNER, row.id, replacement, 4, "audio/wav", "original"));
        CacheEntry done = store.findOriginal(OWNER, 101);
        assertEquals(replacement, done.path);
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, replacement, DownloadStore.DOC_FINAL));

        CacheFiles.ClearOutcome finalClear = CacheFiles.clearLocationChecked(app, OWNER, treeKey,
                Collections.singletonList(done));
        assertTrue("新成品应正常清理", finalClear.failed.isEmpty());
        assertFalse(provider.docExists(replacement));
        assertTrue("重新缓存也不得删除旧版保留文件", provider.docExists(old));
        assertTrue(finalClear.legacyRetainedFiles.isEmpty());
        assertFalse(finalClear.ownershipUnverified);
    }

    @Test
    public void legacyFinalSingleDeleteKeepsFileAndReturnsRecordOnlyNotice() throws Exception {
        String old = prepareV3(false);
        CacheEntry row = store.findOriginal(OWNER, 101);
        provider.deleteCalls.set(0);
        CacheFiles.DeleteResult result = CacheFiles.deleteEntryChecked(app, OWNER, row);
        assertTrue(result.ok);
        assertTrue(result.recordOnly);
        assertTrue(result.ownershipUnverified);
        assertEquals("MCLite_42_101_original.wav", result.retainedFile);
        assertTrue(provider.docExists(old));
        assertEquals(0, provider.deleteCalls.get());
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, old));
        assertNotNull(store.find(OWNER, row.id));
        assertNotNull(store.removeIfUnchanged(OWNER, row));
    }

    @Test
    public void confirmedMissingOnlyReconcilesRecordsWithoutDeleteCalls() throws Exception {
        byte[] data = new byte[]{1, 2, 3, 4};
        String singleUri = writeSaf(OWNER, 101, data, null);
        CacheEntry single = insertDone(OWNER, 101, "A", treeKey, singleUri, 4);
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), Uri.parse(singleUri)));
        provider.deleteCalls.set(0);
        CacheFiles.DeleteResult deleted = CacheFiles.deleteEntryChecked(app, OWNER, single);
        assertTrue(deleted.ok);
        assertFalse(deleted.recordOnly);
        assertEquals("确认不存在时不得调用删除接口", 0, provider.deleteCalls.get());
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, singleUri));
        assertNotNull(store.removeIfUnchanged(OWNER, single));

        String clearUri = writeSaf(OWNER, 102, data, null);
        CacheEntry clearRow = insertDone(OWNER, 102, "B", treeKey, clearUri, 4);
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), Uri.parse(clearUri)));
        provider.deleteCalls.set(0);
        CacheFiles.ClearOutcome clear = CacheFiles.clearLocationChecked(app, OWNER, treeKey,
                Collections.singletonList(clearRow));
        assertTrue(clear.failed.isEmpty());
        assertFalse(clear.ownershipUnverified);
        assertTrue(clear.legacyRetainedFiles.isEmpty());
        assertEquals(0, provider.deleteCalls.get());
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, clearUri));
        assertEquals(1, store.deleteIdsIfUnchanged(OWNER, Collections.singletonList(clearRow)));
        assertNull(store.find(OWNER, clearRow.id));

        Song song = new Song(103, "C", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, treeKey));
        CacheEntry running = store.findOriginal(OWNER, 103);
        assertTrue(store.markRunning(OWNER, running.id, "original"));
        AtomicReference<String> partial = new AtomicReference<>();
        CacheFiles.Writer writer = CacheFiles.openWriter(app, OWNER, treeKey, 103, "audio/wav", path -> {
            partial.set(path);
            store.updatePartialPath(OWNER, running.id, path);
        });
        writer.outputStream().write(data);
        writer.outputStream().close();
        String partialUri = partial.get();
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), Uri.parse(partialUri)));
        provider.deleteCalls.set(0);
        CacheFiles.cleanupPartials(app, OWNER, store.entries(OWNER));
        assertEquals("确认临时文档不存在时不得调用删除接口", 0, provider.deleteCalls.get());
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, partialUri, DownloadStore.DOC_PARTIAL));
        CacheEntry after = store.find(OWNER, running.id);
        assertNotNull(after);
        assertEquals("确认临时文档不存在后清理过期 partial_path", "", after.partialPath);
        writer.discard();

        Song rollbackSong = new Song(104, "D", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, rollbackSong, treeKey));
        CacheEntry rollbackRow = store.findOriginal(OWNER, 104);
        assertTrue(store.markRunning(OWNER, rollbackRow.id, "original"));
        AtomicReference<String> rollbackPartial = new AtomicReference<>();
        CacheFiles.Writer rollbackWriter = CacheFiles.openWriter(app, OWNER, treeKey, 104, "audio/wav", path -> {
            rollbackPartial.set(path);
            store.updatePartialPath(OWNER, rollbackRow.id, path);
        });
        rollbackWriter.outputStream().write(data);
        rollbackWriter.outputStream().close();
        String rollbackUri = rollbackPartial.get();
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), Uri.parse(rollbackUri)));
        provider.deleteCalls.set(0);
        rollbackWriter.discard();
        assertFalse("回滚确认临时文档不存在后只撤销归属",
                store.isTrackedSafDocument(OWNER, treeKey, rollbackUri, DownloadStore.DOC_PARTIAL));
        assertEquals("回滚确认不存在时不得发出删除请求", 0, provider.deleteCalls.get());
        assertEquals("回滚确认不存在后清理过期 partial_path", "",
                store.find(OWNER, rollbackRow.id).partialPath);
    }

    @Test
    public void finalReadFailureKeepsOwnershipThenRetryClearSucceeds() throws Exception {
        byte[] data = new byte[]{1, 2, 3, 4};
        String uri = writeSaf(OWNER, 111, data, null);
        CacheEntry row = insertDone(OWNER, 111, "A", treeKey, uri, 4);
        File backing = provider.docFile(uri);
        AtomicInteger opens = new AtomicInteger();
        Shadows.shadowOf(app.getContentResolver()).registerInputStreamSupplier(Uri.parse(uri), () -> {
            if (opens.getAndIncrement() == 0) {
                return new InputStream() {
                    @Override public int read() throws IOException {
                        throw new FileNotFoundException("temporary open/read failure");
                    }
                };
            }
            try {
                return new FileInputStream(backing);
            } catch (IOException failure) {
                throw new RuntimeException(failure);
            }
        });
        provider.deleteCalls.set(0);
        CacheFiles.ClearOutcome first = CacheFiles.clearLocationChecked(app, OWNER, treeKey,
                Collections.singletonList(row));
        assertTrue(first.failed.contains(row.id));
        assertTrue(first.ownershipUnverified);
        assertTrue(first.legacyRetainedFiles.isEmpty());
        assertTrue(provider.docExists(uri));
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, uri, DownloadStore.DOC_FINAL));
        assertNotNull(store.find(OWNER, row.id));
        assertEquals("读取失败时不得执行物理删除", 0, provider.deleteCalls.get());

        CacheFiles.ClearOutcome second = CacheFiles.clearLocationChecked(app, OWNER, treeKey,
                Collections.singletonList(row));
        assertTrue("恢复后重试应完成清理", second.failed.isEmpty());
        assertFalse(second.ownershipUnverified);
        assertFalse(provider.docExists(uri));
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, uri));
        assertEquals("恢复后只发起一次经完整核验的物理删除", 1, provider.deleteCalls.get());
    }

    @Test
    public void partialReadFailureKeepsOwnershipThenCleanupRetryDeletes() throws Exception {
        Song song = new Song(112, "A", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, treeKey));
        CacheEntry running = store.findOriginal(OWNER, 112);
        assertTrue(store.markRunning(OWNER, running.id, "original"));
        AtomicReference<String> partial = new AtomicReference<>();
        CacheFiles.Writer writer = CacheFiles.openWriter(app, OWNER, treeKey, 112, "audio/wav", path -> {
            partial.set(path);
            store.updatePartialPath(OWNER, running.id, path);
        });
        writer.outputStream().write(new byte[]{1, 2, 3, 4});
        writer.outputStream().close();
        String uri = partial.get();
        File backing = provider.docFile(uri);
        AtomicInteger opens = new AtomicInteger();
        Shadows.shadowOf(app.getContentResolver()).registerInputStreamSupplier(Uri.parse(uri), () -> {
            if (opens.getAndIncrement() == 0) {
                return new InputStream() {
                    @Override public int read() throws IOException {
                        throw new FileNotFoundException("temporary partial read failure");
                    }
                };
            }
            try {
                return new FileInputStream(backing);
            } catch (IOException failure) {
                throw new RuntimeException(failure);
            }
        });
        provider.deleteCalls.set(0);
        CacheFiles.cleanupPartials(app, OWNER, store.entries(OWNER));
        assertTrue("临时读取失败时保留文件", provider.docExists(uri));
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, uri, DownloadStore.DOC_PARTIAL));
        assertEquals(uri, store.find(OWNER, running.id).partialPath);
        assertEquals(0, provider.deleteCalls.get());

        CacheFiles.cleanupPartials(app, OWNER, store.entries(OWNER));
        assertFalse("读取恢复后可按完整检查点清理", provider.docExists(uri));
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, uri));
        assertEquals("", store.find(OWNER, running.id).partialPath);
        assertEquals(1, provider.deleteCalls.get());
        writer.discard();
    }

    @Test
    public void writerRollbackKeepsReplacedPartialAndPreservesOnReadFailure() throws Exception {
        Song replacedSong = new Song(113, "A", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, replacedSong, treeKey));
        CacheEntry replacedRow = store.findOriginal(OWNER, 113);
        assertTrue(store.markRunning(OWNER, replacedRow.id, "original"));
        AtomicReference<String> replacedPath = new AtomicReference<>();
        CacheFiles.Writer replacedWriter = CacheFiles.openWriter(app, OWNER, treeKey, 113, "audio/wav", path -> {
            replacedPath.set(path);
            store.updatePartialPath(OWNER, replacedRow.id, path);
        });
        replacedWriter.outputStream().write(new byte[]{1, 2, 3, 4});
        replacedWriter.outputStream().close();
        String replacedUri = replacedPath.get();
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), Uri.parse(replacedUri)));
        String mine = provider.putPersonalFile("MCLite_42_113_original.wav.part",
                new byte[]{1, 2, 3, 4, 8, 7, 6, 5});
        assertEquals(replacedUri, provider.docUriOf(mine).toString());
        provider.deleteCalls.set(0);
        replacedWriter.discard();
        assertTrue("回滚不得删除被替换的临时文件", provider.docExists(mine));
        assertTrue("无法核实时保留归属", store.isTrackedSafDocument(OWNER, treeKey, replacedUri,
                DownloadStore.DOC_PARTIAL));
        assertEquals(0, provider.deleteCalls.get());

        Song readFailureSong = new Song(114, "B", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, readFailureSong, treeKey));
        CacheEntry readFailureRow = store.findOriginal(OWNER, 114);
        assertTrue(store.markRunning(OWNER, readFailureRow.id, "original"));
        AtomicReference<String> readFailurePath = new AtomicReference<>();
        CacheFiles.Writer readFailureWriter = CacheFiles.openWriter(app, OWNER, treeKey, 114, "audio/wav", path -> {
            readFailurePath.set(path);
            store.updatePartialPath(OWNER, readFailureRow.id, path);
        });
        readFailureWriter.outputStream().write(new byte[]{5, 6, 7, 8});
        readFailureWriter.outputStream().close();
        String readFailureUri = readFailurePath.get();
        File backing = provider.docFile(readFailureUri);
        AtomicInteger opens = new AtomicInteger();
        Shadows.shadowOf(app.getContentResolver()).registerInputStreamSupplier(Uri.parse(readFailureUri), () -> {
            if (opens.getAndIncrement() == 0) {
                return new InputStream() {
                    @Override public int read() throws IOException {
                        throw new FileNotFoundException("temporary rollback read failure");
                    }
                };
            }
            try {
                return new FileInputStream(backing);
            } catch (IOException failure) {
                throw new RuntimeException(failure);
            }
        });
        provider.deleteCalls.set(0);
        readFailureWriter.discard();
        assertTrue("回滚读取失败时保留临时文件", provider.docExists(readFailureUri));
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, readFailureUri, DownloadStore.DOC_PARTIAL));
        assertEquals(0, provider.deleteCalls.get());

        CacheFiles.cleanupPartials(app, OWNER, store.entries(OWNER));
        assertTrue("被替换文件继续保留", provider.docExists(mine));
        assertFalse("读取恢复后回滚失败的原文可安全清理", provider.docExists(readFailureUri));
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, readFailureUri));
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, replacedUri, DownloadStore.DOC_PARTIAL));
        assertEquals(1, provider.deleteCalls.get());
    }

    @Test
    public void providerWithoutSizeUsesFullReadForTempDeletionAndLongerReplacementPreserved() throws Exception {
        byte[] data = new byte[]{1, 2, 3, 4};
        Song exactSong = new Song(115, "A", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, exactSong, treeKey));
        CacheEntry exactRow = store.findOriginal(OWNER, 115);
        assertTrue(store.markRunning(OWNER, exactRow.id, "original"));
        AtomicReference<String> exactPath = new AtomicReference<>();
        CacheFiles.Writer exactWriter = CacheFiles.openWriter(app, OWNER, treeKey, 115, "audio/wav", path -> {
            exactPath.set(path);
            store.updatePartialPath(OWNER, exactRow.id, path);
        });
        exactWriter.outputStream().write(data);
        exactWriter.outputStream().close();
        String exactUri = exactPath.get();
        provider.hideFileSizes = true;
        provider.deleteCalls.set(0);
        CacheFiles.cleanupPartials(app, OWNER, store.entries(OWNER));
        assertFalse("不报告大小时仍应完整读到 EOF 并确认检查点", provider.docExists(exactUri));
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, exactUri));
        assertEquals("", store.find(OWNER, exactRow.id).partialPath);
        assertEquals(1, provider.deleteCalls.get());

        provider.hideFileSizes = false;
        Song longerSong = new Song(116, "B", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, longerSong, treeKey));
        CacheEntry longerRow = store.findOriginal(OWNER, 116);
        assertTrue(store.markRunning(OWNER, longerRow.id, "original"));
        AtomicReference<String> longerPath = new AtomicReference<>();
        CacheFiles.Writer longerWriter = CacheFiles.openWriter(app, OWNER, treeKey, 116, "audio/wav", path -> {
            longerPath.set(path);
            store.updatePartialPath(OWNER, longerRow.id, path);
        });
        longerWriter.outputStream().write(data);
        longerWriter.outputStream().close();
        String longerUri = longerPath.get();
        assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), Uri.parse(longerUri)));
        String mine = provider.putPersonalFile("MCLite_42_116_original.wav.part",
                new byte[]{1, 2, 3, 4, 8, 7, 6, 5});
        assertEquals(longerUri, provider.docUriOf(mine).toString());
        provider.hideFileSizes = true;
        provider.deleteCalls.set(0);
        CacheFiles.cleanupPartials(app, OWNER, store.entries(OWNER));
        assertTrue("不报告大小时比检查点长的替换文件仍须保留", provider.docExists(mine));
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, longerUri, DownloadStore.DOC_PARTIAL));
        assertEquals(longerUri, store.find(OWNER, longerRow.id).partialPath);
        assertEquals(0, provider.deleteCalls.get());
        longerWriter.discard();
    }

    @Test
    public void refreshAndPruneDoNotReadFullContent() throws Exception {
        byte[] data = new byte[]{1, 2, 3, 4};
        for (int i = 0; i < 12; i++) {
            String uri = writeSaf(OWNER, 300 + i, data, null);
            insertDone(OWNER, 300 + i, "R" + i, treeKey, uri, data.length);
        }
        provider.contentReads.set(0);
        provider.deleteCalls.set(0);
        assertTrue(store.pruneMissing(OWNER).isEmpty());
        CacheRefresh.Snapshot scan = CacheRefresh.load(app, OWNER);
        assertEquals(12, scan.entries.size());
        for (CacheEntry entry : scan.entries) {
            assertTrue(scan.fileStates.get(entry.id).ready());
            assertTrue(CacheFiles.inspectEntry(app, entry).ready());
        }
        assertEquals("缓存列表刷新/剪除不得读取文件内容计算摘要", 0, provider.contentReads.get());
        assertEquals(0, provider.deleteCalls.get());
    }

    @Test
    public void providerWithoutSizeReadFailureIsNotTreatedAsMissing() throws Exception {
        String uri = writeSaf(OWNER, 117, new byte[]{1, 2, 3, 4}, null);
        CacheEntry row = insertDone(OWNER, 117, "A", treeKey, uri, 4);
        File backing = provider.docFile(uri);
        AtomicInteger opens = new AtomicInteger();
        Shadows.shadowOf(app.getContentResolver()).registerInputStreamSupplier(Uri.parse(uri), () -> {
            if (opens.getAndIncrement() == 0) {
                return new InputStream() {
                    @Override public int read() throws IOException {
                        throw new FileNotFoundException("temporary metadata-read failure");
                    }
                };
            }
            try {
                return new FileInputStream(backing);
            } catch (IOException failure) {
                throw new RuntimeException(failure);
            }
        });
        provider.hideFileSizes = true;
        provider.deleteCalls.set(0);
        CacheRefresh.Snapshot first = CacheRefresh.load(app, OWNER);
        assertTrue("读取失败不得被当作缺失而剪除", first.pruned.isEmpty());
        assertEquals(CacheFiles.EntryStatus.IO_ERROR, first.fileStates.get(row.id).status);
        assertNotNull(store.find(OWNER, row.id));
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, uri, DownloadStore.DOC_FINAL));
        assertEquals(0, provider.deleteCalls.get());

        CacheRefresh.Snapshot second = CacheRefresh.load(app, OWNER);
        assertTrue(second.pruned.isEmpty());
        assertEquals(CacheFiles.EntryStatus.READY, second.fileStates.get(row.id).status);
        assertTrue(provider.docExists(uri));
        assertEquals(0, provider.deleteCalls.get());
    }

    @Test
    public void commitCopyFailureCleansOnlyVerifiedCreatedDocument() throws Exception {
        String personal = provider.putPersonalFile("MCLite_42_141_original.wav", new byte[]{9, 9});
        Song song = new Song(141, "A", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, treeKey));
        CacheEntry running = store.findOriginal(OWNER, 141);
        assertTrue(store.markRunning(OWNER, running.id, "original"));
        AtomicReference<String> partial = new AtomicReference<>();
        CacheFiles.Writer writer = CacheFiles.openWriter(app, OWNER, treeKey, 141, "audio/wav", path -> {
            partial.set(path);
            store.updatePartialPath(OWNER, running.id, path);
        });
        writer.outputStream().write(new byte[]{1, 2, 3, 4});
        writer.outputStream().close();
        String partialUri = partial.get();
        provider.failOutputStreams = true;
        try {
            writer.commit(4);
            fail("复制输出打开失败应使提交失败");
        } catch (IOException | RuntimeException expected) {
            // 预期失败，由回滚路径清理本次创建且已核验的文件。
        } finally {
            provider.failOutputStreams = false;
        }
        assertTrue("个人同名文件必须保留", provider.docExists(personal));
        assertTrue("临时文件在 discard 前仍保留", provider.docExists(partialUri));
        assertEquals(1, store.trackedSafDocuments(OWNER, treeKey, 0).size());
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, partialUri, DownloadStore.DOC_PARTIAL));

        writer.discard();
        assertFalse("恢复写入流后回滚可清理原文临时文件", provider.docExists(partialUri));
        assertTrue("个人同名文件在回滚后仍必须保留", provider.docExists(personal));
        assertTrue(store.trackedSafDocuments(OWNER, treeKey, 0).isEmpty());
        assertEquals(Collections.singletonList("MCLite_42_141_original.wav"), provider.listAppDocs(OWNER));
        assertTrue(store.finishFailed(OWNER, running.id, "test rollback"));
    }

    @Test
    public void serviceClearRemovesLegacyRecordOnlyAndPreservesFile() throws Exception {
        setActiveWifi(false);
        String old = prepareV3(false);
        CacheEntry legacy = store.findOriginal(OWNER, 101);
        assertNotNull(legacy);
        Song marker = new Song(142, "marker", "artist", "", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, marker, treeKey));
        startDownloadService();
        waitFor(() -> {
            CacheEntry pending = store.find(OWNER, 142, "original");
            return pending != null && pending.state == CacheEntry.WAITING_WIFI;
        }, 15_000);
        DownloadService running = DownloadService.instance();
        assertNotNull(running);
        provider.deleteCalls.set(0);
        assertEquals(DownloadService.CLEAR_STARTED, running.clearAndStop(OWNER));
        waitFor(() -> store.entries(OWNER).isEmpty(), 15_000);
        assertTrue("服务清空也必须保留旧版成品文件", provider.docExists(old));
        assertFalse("服务清空只移除旧版记录与失效归属",
                store.isTrackedSafDocument(OWNER, treeKey, old));
        assertEquals("确认旧版归属无法核验时不得发出删除请求", 0, provider.deleteCalls.get());
    }

    @Test
    public void reviewRefreshQueriesFor100Records() throws Exception {
        measureRefreshQueries(100, 100);
    }

    @Test
    public void reviewRefreshQueriesFor1000Records() throws Exception {
        measureRefreshQueries(1000, 1000);
    }

    /**
     * 1.1.0 旧两段扫描实测基线：100 条 → prune 200 + inspect 200 = 400 次 provider.query；
     * 1000 条 → 4000 次。1.1.1 的 CacheRefresh.load 只做一次短锁读索引 + 一次锁外扫描。
     */
    private void measureRefreshQueries(int count, int baseSongId) throws Exception {
        for (int i = 0; i < count; i++) {
            int songId = baseSongId + i;
            String uri = provider.putTrackedFile(OWNER, "MCLite_42_" + songId + "_original.wav", new byte[]{1, 2, 3, 4});
            insertDone(OWNER, songId, "test", treeKey, uri, 4);
        }
        assertEquals(count, store.entries(OWNER).size());

        provider.reviewQueries.set(0);
        List<CacheEntry> pruned = store.pruneMissing(OWNER);
        int pruneQueries = provider.reviewQueries.get();
        assertTrue("所有登记文件都存在，pruneMissing 不应误删索引", pruned.isEmpty());

        provider.reviewQueries.set(0);
        CacheRefresh.Snapshot scan = CacheRefresh.load(app, OWNER);
        int refreshQueries = provider.reviewQueries.get();
        assertEquals(count, scan.entries.size());
        for (CacheEntry entry : scan.entries) {
            assertTrue("刷新应复用同一次文件检查结果", scan.fileStates.get(entry.id).ready());
        }

        // 模拟 MainActivity 渲染：同一位置/树根的探测应复用 Probe 结果，不再新增 provider.query。
        for (CacheEntry entry : scan.entries) scan.probe.availability(entry.location);
        scan.probe.availability(CacheLocation.currentTarget(app, OWNER));
        int uiExtraQueries = provider.reviewQueries.get() - refreshQueries;

        System.out.println("REVIEW_AFTER FILES=" + count + " PRUNE_QUERIES=" + pruneQueries
                + " REFRESH_QUERIES=" + refreshQueries + " UI_EXTRA_QUERIES=" + uiExtraQueries);
        assertTrue("pruneMissing 每文件最多一次文档查询加固定树根探测：" + pruneQueries,
                pruneQueries <= count + 2);
        assertTrue("单次刷新每文件最多一次文档查询加固定树根探测：" + refreshQueries,
                refreshQueries <= count + 2);
        assertEquals("界面渲染不得重复 provider.query", 0, uiExtraQueries);
        assertEquals(count, store.entries(OWNER).size());
        assertEquals(count, store.trackedSafDocuments(OWNER, treeKey, DownloadStore.DOC_FINAL).size());
    }

    @Test
    public void serviceStartupCleansTrackedPartialsOnlyAndKeepsPersonalFiles() throws Exception {
        setActiveWifi(false);
        String personalPart = provider.putPersonalFile("MCLite_42_notes.part", new byte[]{7, 8});
        String personalSameName = provider.putPersonalFile("MCLite_42_101_original.wav", new byte[]{9, 9});
        String personalFinalPart = provider.putPersonalFile("MCLite_42_101_original.wav.part", new byte[]{6});

        Song song = new Song(101, "晨雾", "林间电台", "清晨", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, treeKey));
        CacheEntry running = store.find(OWNER, 101, "original");
        assertNotNull(running);
        assertTrue(store.markRunning(OWNER, running.id, "original"));
        AtomicReference<String> ownedPartial = new AtomicReference<>();
        CacheFiles.Writer writer = CacheFiles.openWriter(app, OWNER, treeKey, 101, "audio/wav",
                path -> {
                    ownedPartial.set(path);
                    store.updatePartialPath(OWNER, running.id, path);
                });
        AtomicReference<String> otherPartial = new AtomicReference<>();
        CacheFiles.Writer otherWriter = null;
        try {
            writer.outputStream().write(new byte[]{1, 2, 3});
            writer.outputStream().flush();
            String partialUri = ownedPartial.get();
            assertNotNull("创建临时文档时应回调精确 URI", partialUri);
            assertTrue(provider.docExists(partialUri));
            assertEquals(partialUri, store.find(OWNER, running.id).partialPath);
            assertTrue("创建后应立即登记归属",
                    store.isTrackedSafDocument(OWNER, treeKey, partialUri, DownloadStore.DOC_PARTIAL));

            // 其它账号的已登记临时文档不属于当前账号清理范围。
            otherWriter = CacheFiles.openWriter(app, OTHER_OWNER, treeKey, 102, "audio/wav", otherPartial::set);
            otherWriter.outputStream().write(new byte[]{4, 5});
            otherWriter.outputStream().flush();
            assertTrue(provider.docExists(otherPartial.get()));

            startDownloadService();
            waitFor(() -> store.find(OWNER, running.id).state == CacheEntry.WAITING_WIFI, 15_000);

            assertFalse("已登记临时文档应由启动清理删除", provider.docExists(partialUri));
            assertFalse("清理后应解除临时文档归属", store.isTrackedSafDocument(OWNER, treeKey, partialUri));
            assertEquals("启动清理后不应残留 partial_path", "", store.find(OWNER, running.id).partialPath);
            assertTrue("个人 .part 文件必须保留", provider.docExists(personalPart));
            assertTrue("个人同名前缀文件必须保留", provider.docExists(personalSameName));
            assertTrue("个人 .wav.part 文件必须保留", provider.docExists(personalFinalPart));
            assertTrue("其它账号的临时文档必须保留", provider.docExists(otherPartial.get()));
            assertTrue("其它账号的归属登记必须保留",
                    store.isTrackedSafDocument(OTHER_OWNER, treeKey, otherPartial.get(), DownloadStore.DOC_PARTIAL));
        } finally {
            if (otherWriter != null) otherWriter.discard();
            writer.discard();
        }
    }

    @Test
    public void serviceClearDeletesTrackedOwnerDocumentsAndKeepsPersonalAndOtherOwner() throws Exception {
        setActiveWifi(false);
        String personalSameName = provider.putPersonalFile("MCLite_42_101_original.wav", new byte[]{3, 4, 5});
        String personalPart = provider.putPersonalFile("MCLite_42_101_original.wav.part", new byte[]{6, 7});
        byte[] wav = wavBytes(2.0);
        String finalUri = writeSaf(OWNER, 101, wav, null);
        CacheEntry entry = insertDone(OWNER, 101, "晨雾", treeKey, finalUri, wav.length);
        String otherUri = writeSaf(OTHER_OWNER, 101, new byte[]{1, 2, 3, 4}, null);
        insertDone(OTHER_OWNER, 101, "其它账号", treeKey, otherUri, 4);
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, finalUri, DownloadStore.DOC_FINAL));
        assertTrue(store.isTrackedSafDocument(OTHER_OWNER, treeKey, otherUri, DownloadStore.DOC_FINAL));

        // 放一个待下载标记任务，确保服务已完成启动清理并进入等待 Wi-Fi 状态后再清空。
        Song marker = new Song(102, "夜航", "北岸", "潮汐", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, marker, treeKey));
        startDownloadService();
        waitFor(() -> store.find(OWNER, 102, "original").state == CacheEntry.WAITING_WIFI, 15_000);
        DownloadService running = DownloadService.instance();
        assertNotNull("下载服务应处于运行状态", running);
        assertEquals(DownloadService.CLEAR_STARTED, running.clearAndStop(OWNER));
        waitFor(() -> store.entries(OWNER).isEmpty(), 15_000);

        assertFalse("本账号已登记缓存文档应被清空", provider.docExists(finalUri));
        assertFalse("清空后应移除本账号归属登记", store.isTrackedSafDocument(OWNER, treeKey, finalUri));
        assertTrue("清空不得删除同名前缀个人文件", provider.docExists(personalSameName));
        assertTrue("清空不得删除个人 .part 文件", provider.docExists(personalPart));
        assertTrue("清空不得删除其它账号缓存", provider.docExists(otherUri));
        assertTrue("其它账号归属登记必须保留",
                store.isTrackedSafDocument(OTHER_OWNER, treeKey, otherUri, DownloadStore.DOC_FINAL));
        assertNotNull("其它账号索引必须保留", store.find(OTHER_OWNER, 101, "original"));
    }

    @Test
    public void serviceClearBlockedWhenTreeDisappearsThenRecovers() throws Exception {
        setActiveWifi(false);
        byte[] wav = wavBytes(2.0);
        String finalUri = writeSaf(OWNER, 101, wav, null);
        CacheEntry entry = insertDone(OWNER, 101, "晨雾", treeKey, finalUri, wav.length);
        Song marker = new Song(102, "夜航", "北岸", "潮汐", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, marker, treeKey));
        startDownloadService();
        waitFor(() -> store.find(OWNER, 102, "original").state == CacheEntry.WAITING_WIFI, 15_000);
        DownloadService running = DownloadService.instance();
        assertNotNull(running);

        provider.resetRoot(); // 模拟清空时拔卡/文件夹短暂消失
        assertEquals("树根不可用时必须拒绝清空", DownloadService.CLEAR_BLOCKED_UNAVAILABLE, running.clearAndStop(OWNER));
        assertNotNull("拒绝清空后索引必须保留", store.find(OWNER, entry.id));
        assertTrue("拒绝清空后文档必须保留", provider.docExists(finalUri));
        assertTrue("拒绝清空后归属登记必须保留",
                store.isTrackedSafDocument(OWNER, treeKey, finalUri, DownloadStore.DOC_FINAL));

        provider.restoreRoot();
        assertEquals(DownloadService.CLEAR_STARTED, running.clearAndStop(OWNER));
        waitFor(() -> store.entries(OWNER).isEmpty(), 15_000);
        assertFalse(provider.docExists(finalUri));
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, finalUri));
    }

    @Test
    public void deleteFailureKeepsOwnershipAndIndexThenRetrySucceeds() throws Exception {
        byte[] wav = wavBytes(2.0);
        String personal = provider.putPersonalFile("MCLite_42_101_original.wav", new byte[]{3, 4, 5});
        String finalUri = writeSaf(OWNER, 101, wav, null);
        CacheEntry entry = insertDone(OWNER, 101, "晨雾", treeKey, finalUri, wav.length);
        provider.failDeletes = true;
        try {
            assertFalse("provider 拒绝删除时单条删除必须报告失败", CacheFiles.deleteEntry(app, OWNER, entry));
            assertTrue("删除失败后文档必须保留", provider.docExists(finalUri));
            assertTrue("删除失败后归属登记必须保留",
                    store.isTrackedSafDocument(OWNER, treeKey, finalUri, DownloadStore.DOC_FINAL));
            assertNotNull("失败时调用方不得移除索引", store.find(OWNER, entry.id));

            List<Long> failed = CacheFiles.clearLocation(app, OWNER, treeKey, store.entries(OWNER));
            assertEquals(Arrays.asList(entry.id), failed);
            assertTrue(provider.docExists(finalUri));
            assertTrue(store.isTrackedSafDocument(OWNER, treeKey, finalUri));
            assertTrue("同名前缀个人文件必须保留", provider.docExists(personal));
        } finally {
            provider.failDeletes = false;
        }

        assertTrue("provider 恢复后重试清空应成功", CacheFiles.clearLocation(app, OWNER, treeKey, store.entries(OWNER)).isEmpty());
        assertFalse(provider.docExists(finalUri));
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, finalUri));
        assertTrue(provider.docExists(personal));
        assertNotNull("clearLocation 只删文件，索引由调用方确认后移除", store.find(OWNER, entry.id));
    }

    @Test
    public void untrackedDocumentIsNeverDeletedEvenIfIndexPointsAtIt() throws Exception {
        byte[] bytes = new byte[]{1, 2, 3, 4};
        String personal = provider.putPersonalFile("MCLite_42_101_original.wav", bytes);
        CacheEntry forged = insertDone(OWNER, 101, "晨雾", treeKey, provider.docUriOf(personal).toString(), bytes.length);

        assertFalse("cache 索引不是归属记录：未登记文档必须拒绝删除", CacheFiles.deleteEntry(app, OWNER, forged));
        assertTrue("未登记文件必须保留", provider.docExists(personal));
        List<Long> failed = CacheFiles.clearLocation(app, OWNER, treeKey, store.entries(OWNER));
        assertEquals(Arrays.asList(forged.id), failed);
        assertTrue("清空也不得删除未登记文件", provider.docExists(personal));
        assertNotNull("未能确认清理时应保留索引并报告失败", store.find(OWNER, forged.id));
    }

    @Test
    public void switchingTargetDoesNotTouchDocumentsAndPartialsInOldSafLocation() throws Exception {
        byte[] wav = wavBytes(2.0);
        String finalUri = writeSaf(OWNER, 101, wav, null);
        CacheEntry entry = insertDone(OWNER, 101, "晨雾", treeKey, finalUri, wav.length);
        AtomicReference<String> partial = new AtomicReference<>();
        CacheFiles.Writer writer = CacheFiles.openWriter(app, OWNER, treeKey, 102, "audio/wav", partial::set);
        try {
            writer.outputStream().write(new byte[]{5, 6, 7});
            writer.outputStream().flush();
            assertTrue(provider.docExists(partial.get()));
            assertTrue(store.isTrackedSafDocument(OWNER, treeKey, partial.get(), DownloadStore.DOC_PARTIAL));

            CacheLocation.setTarget(app, OWNER, CacheLocation.INTERNAL);
            assertEquals(CacheLocation.INTERNAL, CacheLocation.currentTarget(app, OWNER));
            // 切换到内置目录后：启动只探测当前目标；清理当前目标（内置）不得触碰旧 SAF 文档。
            CacheFiles.cleanupLocationPartials(app, OWNER, CacheLocation.INTERNAL);
            assertTrue("切换目标后不得删除旧目录临时文档", provider.docExists(partial.get()));
            assertTrue("切换目标后不得删除旧目录最终文档", provider.docExists(finalUri));
            assertTrue(CacheFiles.clearLocation(app, OWNER, CacheLocation.INTERNAL, store.entries(OWNER)).isEmpty());
            assertTrue(provider.docExists(finalUri));
            assertTrue(provider.docExists(partial.get()));
            assertTrue(store.isTrackedSafDocument(OWNER, treeKey, finalUri, DownloadStore.DOC_FINAL));
            assertTrue(store.isTrackedSafDocument(OWNER, treeKey, partial.get(), DownloadStore.DOC_PARTIAL));
            assertEquals("旧位置索引保持原位置", treeKey, store.find(OWNER, entry.id).location);

            // 只有之后显式清空旧 SAF 位置时，才按登记删除其中的文档（含无索引的登记临时文档）。
            assertTrue(CacheFiles.clearLocation(app, OWNER, treeKey, store.entries(OWNER)).isEmpty());
            assertFalse(provider.docExists(finalUri));
            assertFalse("清空旧位置也应清理已登记临时文档", provider.docExists(partial.get()));
            assertTrue("旧位置登记应清空", store.trackedSafDocuments(OWNER, treeKey, 0).isEmpty());
        } finally {
            writer.discard();
        }
    }

    @Test
    public void playbackOfSafCacheDoesNotQueryProviderOnMainThread() throws Exception {
        byte[] wav = wavBytes(2.0);
        String finalUri = writeSaf(OWNER, 101, wav, null);
        CacheEntry entry = insertDone(OWNER, 101, "晨雾", treeKey, finalUri, wav.length);

        provider.detectMainThreadQueries = true;
        provider.mainThreadQueries.set(0);
        provider.reviewQueries.set(0);
        controller = Robolectric.buildService(PlaybackService.class);
        PlaybackService service = controller.create().get();
        service.setListener(latest::set);
        Song song = new Song(101, "晨雾", "林间电台", "清晨", "", 2_000);
        service.play(new ArrayList<>(Collections.singletonList(song)), 0, "original", true);
        waitFor(() -> latest.get() != null && latest.get().playing, 20_000);
        assertTrue(latest.get().usingCache);
        assertEquals(entry.id, latest.get().localEntryId);
        assertEquals("播放主线程不得执行 provider.query", 0, provider.mainThreadQueries.get());
        service.seekTo(500);
        waitFor(() -> latest.get().positionMs >= 400, 5_000);
        assertEquals("拖动定位也不得在主线程查询 provider", 0, provider.mainThreadQueries.get());
        service.stopPlayback();
        waitFor(() -> latest.get() != null && latest.get().idle(), 5_000);
        controller.destroy();
        controller = null;
    }

    @Test
    public void slowProviderInspectionDoesNotHoldStoreLock() throws Exception {
        byte[] wav = wavBytes(2.0);
        String finalUri = writeSaf(OWNER, 101, wav, null);
        CacheEntry entry = insertDone(OWNER, 101, "晨雾", treeKey, finalUri, wav.length);
        provider.blockQueries = true;
        AtomicReference<List<CacheEntry>> pruned = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread scanner = new Thread(() -> {
            try {
                pruned.set(store.pruneMissing(OWNER));
            } catch (Throwable error) {
                failure.set(error);
            }
        }, "test-slow-prune");
        scanner.start();
        try {
            assertTrue("pruneMissing 应开始执行 provider 查询", provider.queryEntered.await(5, TimeUnit.SECONDS));
            long started = System.nanoTime();
            CacheEntry found = store.find(OWNER, entry.id);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertNotNull("provider 阻塞期间数据库索引查询仍应可用", found);
            assertTrue("对象锁不得覆盖 provider 查询，find 实际耗时 " + elapsedMs + "ms", elapsedMs < 2_000);
        } finally {
            provider.blockQueries = false;
            provider.releaseQueries.countDown();
            scanner.join(10_000);
        }
        assertFalse("pruneMissing 应在 provider 释放后完成", scanner.isAlive());
        assertNull("pruneMissing 不应抛异常", failure.get());
        assertNotNull(pruned.get());
        assertTrue("文件存在时不应误删索引", pruned.get().isEmpty());
        assertEquals(1, store.entries(OWNER).size());
    }

    // ───────────────────────── 测试辅助 ─────────────────────────

    private String prepareV3(boolean partial) throws Exception {
        String name="MCLite_42_101_original.wav"+(partial?".part":"");
        String id=provider.putPersonalFile(name,new byte[]{1,2,3,4});
        String uri=provider.docUriOf(id).toString();
        DownloadStore.resetForTests();
        app.deleteDatabase("lite_cache.db");
        android.database.sqlite.SQLiteDatabase legacy=android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(app.getDatabasePath("lite_cache.db"),null);
        legacy.execSQL("CREATE TABLE cache (id INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER NOT NULL,"
                + "song_id INTEGER NOT NULL,title TEXT NOT NULL,artist TEXT NOT NULL,album TEXT NOT NULL DEFAULT '',"
                + "cover TEXT NOT NULL DEFAULT '',duration_ms INTEGER NOT NULL DEFAULT 0,quality TEXT NOT NULL,"
                + "actual_quality TEXT NOT NULL,state INTEGER NOT NULL DEFAULT 0,bytes INTEGER NOT NULL DEFAULT 0,"
                + "total INTEGER NOT NULL DEFAULT 0,path TEXT NOT NULL DEFAULT '',mime TEXT NOT NULL DEFAULT '',"
                + "error TEXT NOT NULL DEFAULT '',created_at INTEGER NOT NULL,updated_at INTEGER NOT NULL,"
                + "location TEXT NOT NULL DEFAULT 'internal',partial_path TEXT NOT NULL DEFAULT '')");
        legacy.execSQL("CREATE TABLE cache_assets (owner INTEGER NOT NULL,song_id INTEGER NOT NULL,"
                + "lyrics_state INTEGER NOT NULL DEFAULT 0,cover_state INTEGER NOT NULL DEFAULT 0,"
                + "updated_at INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(owner,song_id))");
        legacy.execSQL("CREATE TABLE cache_docs (uri TEXT PRIMARY KEY,owner INTEGER NOT NULL,"
                + "location TEXT NOT NULL,role INTEGER NOT NULL,created_at INTEGER NOT NULL)");
        legacy.execSQL("CREATE UNIQUE INDEX cache_owner_song_quality ON cache(owner,song_id,quality)");
        legacy.execSQL("CREATE INDEX cache_queue ON cache(owner,state,id)");
        legacy.execSQL("CREATE INDEX cache_owner_location ON cache(owner,location,state,id)");
        legacy.execSQL("CREATE INDEX cache_docs_owner_location ON cache_docs(owner,location,role)");
        long now=System.currentTimeMillis();
        legacy.execSQL("INSERT INTO cache(owner,song_id,title,artist,quality,actual_quality,state,bytes,total,path,partial_path,created_at,updated_at,location) VALUES(42,101,'A','x','original','original',?,4,4,?,?,?,?,?)",
            new Object[]{partial?CacheEntry.RUNNING:CacheEntry.DONE,partial?"":uri,partial?uri:"",now,now,treeKey});
        legacy.execSQL("INSERT INTO cache_docs(uri,owner,location,role,created_at) VALUES(?,42,?,?,?)",
            new Object[]{uri,treeKey,partial?DownloadStore.DOC_PARTIAL:DownloadStore.DOC_FINAL,now});
        legacy.setVersion(3);
        legacy.close();
        store=DownloadStore.get(app);
        assertEquals(4,store.getReadableDatabase().getVersion());
        assertTrue(store.findTrackedSafDocument(OWNER,treeKey,uri).digest.isEmpty());
        return uri;
    }

    private void setActiveWifi(boolean wifi) {
        ConnectivityManager connectivity = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network active = connectivity.getActiveNetwork();
        assertNotNull("Robolectric 应有默认活动网络", active);
        NetworkCapabilities capabilities = ShadowNetworkCapabilities.newInstance();
        Shadows.shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        Shadows.shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        Shadows.shadowOf(capabilities).addTransportType(wifi
                ? NetworkCapabilities.TRANSPORT_WIFI : NetworkCapabilities.TRANSPORT_CELLULAR);
        Shadows.shadowOf(connectivity).setNetworkCapabilities(active, capabilities);
    }

    private void startDownloadService() {
        downloadController = Robolectric.buildService(DownloadService.class);
        DownloadService service = downloadController.create().get();
        Intent start = new Intent(app, DownloadService.class)
                .setAction(DownloadService.ACTION_START)
                .putExtra(DownloadService.EXTRA_OWNER, OWNER);
        service.onStartCommand(start, 0, 1);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private String writeSaf(long owner, long songId, byte[] bytes, String[] partialOut) throws IOException {
        AtomicReference<String> partial = new AtomicReference<>();
        CacheFiles.Writer writer = CacheFiles.openWriter(app, owner, treeKey, songId, "audio/wav", partial::set);
        try {
            writer.outputStream().write(bytes);
            String uri = writer.commit(bytes.length);
            if (partialOut != null) partialOut[0] = partial.get();
            return uri;
        } catch (IOException failure) {
            writer.discard();
            throw failure;
        }
    }

    private CacheEntry inlineEntry(long owner, String location, String path, long bytes, long songId) {
        return new CacheEntry(1, owner, songId, "测试", "测试", "", "", 2_000, "original", "original",
                CacheEntry.DONE, bytes, bytes, path, "audio/wav", "", 1, 1, location, "");
    }

    private CacheEntry insertDone(long owner, long songId, String title, String location, String path, long bytes) {
        Song song = new Song(songId, title, "测试歌手", "测试专辑", "", 2_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(owner, song, location));
        CacheEntry queued = null;
        List<CacheEntry> entries = store.entries(owner);
        for (CacheEntry entry : entries) {
            if (entry.songId == songId && entry.state == CacheEntry.QUEUED) queued = entry;
        }
        assertNotNull(queued);
        assertTrue(store.markRunning(owner, queued.id, "original"));
        assertTrue(store.finishDone(owner, queued.id, path, bytes, "audio/wav", "original"));
        CacheEntry done = store.find(owner, queued.id);
        assertEquals(location, done.location);
        return done;
    }

    private void waitFor(Condition condition, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(40));
            if (condition.ok()) return;
            Thread.sleep(25);
        }
        PlayerSnapshot state = latest.get();
        fail("等待 SAF 播放状态超时：" + (state == null ? "null" : "song=" + (state.song == null ? "null" : state.song.id)
                + " playing=" + state.playing + " cache=" + state.usingCache + " error=" + state.error
                + " pos=" + state.positionMs));
    }

    private interface Condition {
        boolean ok();
    }

    private static byte[] readAll(DataSource source) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = source.read(buffer, 0, buffer.length)) != C.RESULT_END_OF_INPUT) {
            if (read > 0) output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static byte[] wavBytes(double seconds) {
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
        return buffer.array();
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
        private String username;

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

    /** 最小 DocumentsProvider 行为模拟：只实现本应用用到的 query/call/openAssetFile/delete。 */
    public static final class FakeDocumentsProvider extends ContentProvider {
        static final String AUTHORITY = "org.musiccloud.lite.testdocuments";
        static final String TREE_ID = "primary:MusicCloudLiteTest";
        // 这些 DocumentsContract 常量在 Android SDK 中为 @hide；客户端实现按 AOSP 9 的字符串协议对接。
        static final String EXTRA_URI = "uri";
        static final String METHOD_CREATE_DOCUMENT = "android:createDocument";
        static final String METHOD_RENAME_DOCUMENT = "android:renameDocument";
        static final String METHOD_DELETE_DOCUMENT = "android:deleteDocument";

        private static final class Doc {
            final String id;
            final String name;
            final String mime;
            final File file;

            Doc(String id, String name, String mime, File file) {
                this.id = id;
                this.name = name;
                this.mime = mime;
                this.file = file;
            }
        }

        private final File rootDir;
        private final Map<String, Doc> docs = new LinkedHashMap<>();
        final AtomicInteger reviewQueries = new AtomicInteger();
        final AtomicInteger mainThreadQueries = new AtomicInteger();
        final AtomicInteger deleteCalls = new AtomicInteger();
        final AtomicInteger contentReads = new AtomicInteger();
        final CountDownLatch queryEntered = new CountDownLatch(1);
        final CountDownLatch releaseQueries = new CountDownLatch(1);
        private boolean rootPresent = true;
        /** 默认模拟 AOSP 的自动唯一命名；设为 true 时让 rename 覆盖同名目标，用于验证客户端不依赖 provider 的善意。 */
        boolean renameOverwrites = false;
        /** 模拟 provider 拒绝删除（抛 SecurityException）；用于验证删除失败时保留归属与索引。 */
        volatile boolean failDeletes = false;
        /** 模拟慢 provider：query 进入后阻塞，直到测试释放，用于验证对象锁外检查。 */
        volatile boolean blockQueries = false;
        /** 记录主线程上发生的 provider.query，用于验证播放主线程不执行耗时存储查询。 */
        volatile boolean detectMainThreadQueries = false;
        /** 模拟文件文档查询异常（根/子目录仍可查询，用于区分权限/树可用与单文档读取失败）。 */
        volatile boolean failFileQueries = false;
        /** 模拟文件内容打开/读取异常。 */
        volatile boolean failFileStreams = false;
        /** 模拟 provider 不报告文档大小，迫使核验完整读取到 EOF。 */
        volatile boolean hideFileSizes = false;
        /** 模拟创建/复制最终文档时输出流打开失败，用于提交失败回滚。 */
        volatile boolean failOutputStreams = false;
        /** 模拟 rename 保持文档 ID/URI 不变（部分 provider 的真实行为）。 */
        boolean renameKeepsUri = false;

        FakeDocumentsProvider(File rootDir) {
            this.rootDir = rootDir;
        }

        static Uri treeUri() {
            return Uri.parse("content://" + AUTHORITY + "/tree/" + Uri.encode(TREE_ID));
        }

        private Uri docUri(String docId) {
            return DocumentsContract.buildDocumentUriUsingTree(treeUri(), docId);
        }

        @Override
        public boolean onCreate() {
            return true;
        }

        void initTree() {
            docs.clear();
            rootDir.mkdirs();
            File personal = new File(rootDir, "我的歌.mp3");
            writeRaw(personal, "personal-audio".getBytes(StandardCharsets.UTF_8));
            File notes = new File(rootDir, "personal.txt");
            writeRaw(notes, "do-not-delete".getBytes(StandardCharsets.UTF_8));
            File album = new File(rootDir, "album");
            album.mkdirs();
            File inner = new File(album, "inner.txt");
            writeRaw(inner, "inner".getBytes(StandardCharsets.UTF_8));
            if (rootPresent) docs.put(TREE_ID, new Doc(TREE_ID, "MusicCloudLiteTest", DocumentsContract.Document.MIME_TYPE_DIR, rootDir));
            docs.put(TREE_ID + "/我的歌.mp3", new Doc(TREE_ID + "/我的歌.mp3", "我的歌.mp3", "audio/mpeg", personal));
            docs.put(TREE_ID + "/personal.txt", new Doc(TREE_ID + "/personal.txt", "personal.txt", "text/plain", notes));
            docs.put(TREE_ID + "/album", new Doc(TREE_ID + "/album", "album", DocumentsContract.Document.MIME_TYPE_DIR, album));
            docs.put(TREE_ID + "/album/inner.txt", new Doc(TREE_ID + "/album/inner.txt", "inner.txt", "text/plain", inner));
        }

        void resetRoot() {
            rootPresent = false;
            docs.remove(TREE_ID);
        }

        void restoreRoot() {
            rootPresent = true;
            docs.put(TREE_ID, new Doc(TREE_ID, "MusicCloudLiteTest", DocumentsContract.Document.MIME_TYPE_DIR, rootDir));
        }

        String putPersonalFile(String name, byte[] bytes) {
            File file = new File(rootDir, name);
            writeRaw(file, bytes);
            String id = TREE_ID + "/" + name;
            docs.put(id, new Doc(id, name, "audio/wav", file));
            registerShadowStreams(docUri(id), file);
            return id;
        }

        /** 直接登记一个已存在文档为应用最终缓存（等价于 Writer 提交后的状态），用于批量查询计数测试。 */
        String putTrackedFile(long owner, String name, byte[] bytes) {
            String id = putPersonalFile(name, bytes);
            Uri uri = docUri(id);
            boolean tracked = DownloadStore.get(getContext()).trackSafDocument(
                    owner, CacheLocation.treeKey(treeUri()), uri.toString(), DownloadStore.DOC_FINAL);
            if (!tracked) throw new IllegalStateException("无法登记测试文档：" + name);
            return uri.toString();
        }

        Uri docUriOf(String id) {
            return docUri(id);
        }

        List<String> listAppDocs(long owner) {
            List<String> result = new ArrayList<>();
            for (Doc doc : docs.values()) {
                if (doc.name.startsWith(CacheFiles.treeOwnerPrefix(owner))) result.add(doc.name);
            }
            return result;
        }

        boolean docExists(String uriOrId) {
            String id = uriOrId.startsWith("content://") ? docId(Uri.parse(uriOrId)) : uriOrId;
            return docs.containsKey(id);
        }

        String displayName(String uri) {
            Doc doc = docs.get(docId(Uri.parse(uri)));
            return doc == null ? "" : doc.name;
        }

        long size(String uri) {
            Doc doc = docs.get(docId(Uri.parse(uri)));
            return doc == null ? -1 : doc.file.length();
        }

        File docFile(String uri) {
            Doc doc = docs.get(docId(Uri.parse(uri)));
            return doc == null ? null : doc.file;
        }

        String readFile(String id) {
            try {
                Doc doc = docs.get(id);
                return doc == null ? null : new String(java.nio.file.Files.readAllBytes(doc.file.toPath()), StandardCharsets.UTF_8);
            } catch (IOException failure) {
                return null;
            }
        }

        private static String docId(Uri uri) {
            List<String> segments = uri.getPathSegments();
            return segments.isEmpty() ? "" : segments.get(segments.size() - 1);
        }

        private static String parentId(String docId) {
            int slash = docId.lastIndexOf('/');
            return slash > 0 ? docId.substring(0, slash) : TREE_ID;
        }

        @Override
        public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
            reviewQueries.incrementAndGet();
            if (detectMainThreadQueries && Looper.myLooper() == Looper.getMainLooper()) {
                mainThreadQueries.incrementAndGet();
            }
            if (blockQueries) {
                queryEntered.countDown();
                try {
                    releaseQueries.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            if (failFileQueries) {
                List<String> failSegments = uri.getPathSegments();
                String failId = failSegments.isEmpty() ? "" : failSegments.get(failSegments.size() - 1);
                if (failId.contains("/") && !"children".equals(failId)) {
                    throw new IllegalStateException("test: document query failed");
                }
            }
            if (!rootPresent && !docs.containsKey(TREE_ID) && uri.getPathSegments().size() >= 2
                    && "children".equals(uri.getPathSegments().get(uri.getPathSegments().size() - 1))) {
                return null;
            }
            String[] columns = projection == null ? new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_FLAGS} : projection;
            MatrixCursor cursor = new MatrixCursor(columns);
            List<String> segments = uri.getPathSegments();
            if (!segments.isEmpty() && "children".equals(segments.get(segments.size() - 1))) {
                String parent;
                int documentIndex = segments.indexOf("document");
                if (documentIndex >= 0 && documentIndex + 1 < segments.size() - 1) {
                    parent = segments.get(documentIndex + 1);
                } else if (segments.size() >= 2) {
                    parent = segments.get(segments.size() - 2);
                } else {
                    parent = TREE_ID;
                }
                for (Doc doc : docs.values()) {
                    if (parent.equals(parentId(doc.id))) addRow(cursor, columns, doc);
                }
                return cursor;
            }
            String docId = docId(uri);
            if ("tree".equals(segments.isEmpty() ? "" : segments.get(0)) && segments.size() == 2) docId = TREE_ID;
            Doc doc = docs.get(docId);
            if (doc != null) addRow(cursor, columns, doc);
            return cursor;
        }

        private void addRow(MatrixCursor cursor, String[] columns, Doc doc) {
            Object[] row = new Object[columns.length];
            for (int i = 0; i < columns.length; i++) {
                switch (columns[i]) {
                    case DocumentsContract.Document.COLUMN_DOCUMENT_ID:
                        row[i] = doc.id;
                        break;
                    case DocumentsContract.Document.COLUMN_DISPLAY_NAME:
                        row[i] = doc.name;
                        break;
                    case DocumentsContract.Document.COLUMN_MIME_TYPE:
                        row[i] = doc.mime;
                        break;
                    case DocumentsContract.Document.COLUMN_SIZE:
                        row[i] = doc.file.isDirectory() || hideFileSizes ? null : doc.file.length();
                        break;
                    case DocumentsContract.Document.COLUMN_FLAGS:
                        row[i] = DocumentsContract.Document.FLAG_SUPPORTS_WRITE
                                | DocumentsContract.Document.FLAG_SUPPORTS_DELETE
                                | DocumentsContract.Document.FLAG_SUPPORTS_RENAME
                                | DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE;
                        break;
                    case DocumentsContract.Document.COLUMN_LAST_MODIFIED:
                        row[i] = doc.file.lastModified();
                        break;
                    default:
                        row[i] = null;
                        break;
                }
            }
            cursor.addRow(row);
        }

        @Override
        public String getType(Uri uri) {
            Doc doc = docs.get(docId(uri));
            return doc == null ? null : doc.mime;
        }

        @Override
        public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
            Doc doc = docs.get(docId(uri));
            if (doc == null || doc.file.isDirectory()) throw new FileNotFoundException(uri.toString());
            if (failFileStreams && !TREE_ID.equals(doc.id)) {
                throw new IllegalStateException("test: document read failed");
            }
            int flags = mode != null && mode.contains("w")
                    ? ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE
                    : ParcelFileDescriptor.MODE_READ_ONLY;
            if (mode != null && mode.contains("rw")) flags = ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE;
            ParcelFileDescriptor pfd = ParcelFileDescriptor.open(doc.file, flags);
            return new AssetFileDescriptor(pfd, 0, mode != null && mode.contains("w") ? 0 : doc.file.length());
        }

        @Override
        public AssetFileDescriptor openAssetFile(Uri uri, String mode, CancellationSignal signal) throws FileNotFoundException {
            return openAssetFile(uri, mode);
        }

        @Override
        public AssetFileDescriptor openTypedAssetFile(Uri uri, String mimeTypeFilter, Bundle opts) throws FileNotFoundException {
            return openAssetFile(uri, "r");
        }

        @Override
        public AssetFileDescriptor openTypedAssetFile(Uri uri, String mimeTypeFilter, Bundle opts, CancellationSignal signal)
                throws FileNotFoundException {
            return openAssetFile(uri, "r");
        }

        @Override
        public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            Doc doc = docs.get(docId(uri));
            if (doc == null || doc.file.isDirectory()) throw new FileNotFoundException(uri.toString());
            if (failFileStreams && !TREE_ID.equals(doc.id)) {
                throw new IllegalStateException("test: document read failed");
            }
            int flags = mode != null && mode.contains("w")
                    ? ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE
                    : ParcelFileDescriptor.MODE_READ_ONLY;
            return ParcelFileDescriptor.open(doc.file, flags);
        }

        @Override
        public Bundle call(String method, String arg, Bundle extras) {
            if (extras == null) extras = new Bundle();
            Uri uri = extras.getParcelable(EXTRA_URI);
            if (METHOD_CREATE_DOCUMENT.equals(method)) {
                String parent = uri == null ? TREE_ID : docId(uri);
                String name = extras.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME, "unnamed");
                String mime = extras.getString(DocumentsContract.Document.COLUMN_MIME_TYPE, "application/octet-stream");
                Doc parentDoc = docs.get(parent);
                if (parentDoc == null || !parentDoc.file.isDirectory()) return new Bundle();
                String unique = name;
                int serial = 1;
                while (hasChild(parent, unique)) unique = name + " (" + (serial++) + ")";
                File target = new File(parentDoc.file, unique);
                try {
                    if (!target.createNewFile()) throw new IOException("create failed");
                } catch (IOException failure) {
                    return new Bundle();
                }
                String id = parent + "/" + unique;
                docs.put(id, new Doc(id, unique, mime, target));
                Uri createdUri = docUri(id);
                registerShadowStreams(createdUri, target);
                Bundle out = new Bundle();
                out.putParcelable(EXTRA_URI, createdUri);
                return out;
            }
            if (METHOD_RENAME_DOCUMENT.equals(method)) {
                if (uri == null) return new Bundle();
                String oldId = docId(uri);
                Doc doc = docs.get(oldId);
                if (doc == null) return new Bundle();
                String requested = extras.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME, doc.name);
                String parent = parentId(oldId);
                String unique = requested;
                if (renameOverwrites) {
                    String targetId = parent + "/" + unique;
                    Doc existing = docs.get(targetId);
                    if (existing != null && !existing.id.equals(oldId)) {
                        existing.file.delete();
                        docs.remove(targetId);
                    }
                } else {
                    int serial = 1;
                    while (!unique.equals(doc.name) && hasChild(parent, unique)) unique = requested + " (" + (serial++) + ")";
                }
                File renamed = new File(doc.file.getParentFile(), unique);
                if (!doc.file.renameTo(renamed)) return new Bundle();
                if (renameKeepsUri) {
                    // 保持原文档 ID/URI，仅更新名称与底层文件；用于验证同 URI rename 的角色/身份迁移。
                    docs.put(oldId, new Doc(oldId, unique, doc.mime, renamed));
                    registerShadowStreams(docUri(oldId), renamed);
                    Bundle same = new Bundle();
                    same.putParcelable(EXTRA_URI, docUri(oldId));
                    return same;
                }
                docs.remove(oldId);
                String id = parent + "/" + unique;
                docs.put(id, new Doc(id, unique, doc.mime, renamed));
                Uri renamedUri = docUri(id);
                registerShadowStreams(renamedUri, renamed);
                Bundle out = new Bundle();
                out.putParcelable(EXTRA_URI, renamedUri);
                return out;
            }
            if (METHOD_DELETE_DOCUMENT.equals(method)) {
                if (uri == null) return new Bundle();
                deleteCalls.incrementAndGet();
                if (failDeletes) throw new SecurityException("test: delete denied");
                Doc doc = docs.remove(docId(uri));
                if (doc != null && !doc.file.isDirectory()) doc.file.delete();
                return new Bundle();
            }
            return super.call(method, arg, extras);
        }

        private boolean hasChild(String parent, String name) {
            for (Doc doc : docs.values()) {
                if (parent.equals(parentId(doc.id)) && name.equals(doc.name)) return true;
            }
            return false;
        }

        /**
         * Robolectric 的 ParcelFileDescriptor 包装层对 ContentResolver.openOutputStream 的 FD 转发不完整；
         * 通过 ShadowContentResolver 的流供应商把 openOutputStream/openInputStream 指向真实文件，
         * 仍由真实 ContentResolver/DocumentsContract 路径完成创建、改名、删除与查询。
         */
        private void registerShadowStreams(Uri uri, File file) {
            if (getContext() == null) return;
            try {
                ShadowContentResolver shadow = Shadows.shadowOf(getContext().getContentResolver());
                shadow.registerOutputStreamSupplier(uri, () -> {
                    if (failOutputStreams) throw new IllegalStateException("test: document write failed");
                    if (failFileStreams) throw new IllegalStateException("test: document read failed");
                    try {
                        return new FileOutputStream(file, false);
                    } catch (IOException failure) {
                        throw new RuntimeException(failure);
                    }
                });
                shadow.registerInputStreamSupplier(uri, () -> {
                    contentReads.incrementAndGet();
                    if (failFileStreams) throw new IllegalStateException("test: document read failed");
                    try {
                        return new FileInputStream(file);
                    } catch (IOException failure) {
                        throw new RuntimeException(failure);
                    }
                });
            } catch (RuntimeException ignored) {
                // 非 Robolectric 环境无此 shadow。
            }
        }

        private static void writeRaw(File target, byte[] bytes) {
            try {
                target.getParentFile().mkdirs();
                try (OutputStream output = new FileOutputStream(target, false)) {
                    output.write(bytes);
                }
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
        }

        @Override
        public Uri insert(Uri uri, ContentValues values) {
            return null;
        }

        @Override
        public int delete(Uri uri, String selection, String[] selectionArgs) {
            return 0;
        }

        @Override
        public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
            return 0;
        }
    }
}
