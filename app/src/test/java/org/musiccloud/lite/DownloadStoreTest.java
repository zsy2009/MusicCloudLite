package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class DownloadStoreTest {
    private Context context;
    private DownloadStore store;
    private Song song;
    private File file;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.deleteDatabase("lite_cache.db");
        deleteRecursively(CacheStorage.ownerDirectory(context, 42));
        deleteRecursively(CacheStorage.ownerDirectory(context, 7));
        store = new DownloadStore(context);
        song = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 8_000);
        file = new File(context.getFilesDir(), "cache-test-" + System.nanoTime() + ".mp3");
    }

    @After
    public void tearDown() {
        if (file != null) file.delete();
        if (store != null) store.close();
        context.deleteDatabase("lite_cache.db");
        deleteRecursively(CacheStorage.ownerDirectory(context, 42));
        deleteRecursively(CacheStorage.ownerDirectory(context, 7));
    }

    private static void writeFile(File target, int bytes) throws Exception {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        try (FileOutputStream output = new FileOutputStream(target)) {
            output.write("0123456789abcdefghijklmnopqrstuvwxyz".substring(0, Math.min(bytes, 36))
                    .getBytes(StandardCharsets.UTF_8));
        }
    }

    private File ownerFile(long owner, String name, int bytes) throws Exception {
        File target = new File(CacheStorage.ownerDirectory(context, owner), name);
        writeFile(target, bytes);
        return target;
    }

    @Test
    public void enqueueAlwaysRequestsOriginalAndRunsThroughFailRetryDone() throws Exception {
        // 即使调用方传入在线音质，新缓存任务也必须固定请求 original。
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueue(42, song, "high"));
        assertEquals(DownloadStore.ENQUEUE_ACTIVE, store.enqueue(42, song, "high"));

        CacheEntry queued = store.nextQueued(42);
        assertNotNull(queued);
        assertEquals(CacheEntry.QUEUED, queued.state);
        assertEquals("original", queued.quality);
        assertEquals("original", queued.actualQuality);
        assertEquals(CacheLocation.INTERNAL, queued.location);

        assertTrue(store.markRunning(42, queued.id, queued.quality));
        assertTrue(store.updatePartialPath(42, queued.id, "partial.tmp"));
        store.updateProgress(queued.id, 10, 20, "original");
        CacheEntry running = store.find(42, queued.id);
        assertNotNull(running);
        assertEquals(CacheEntry.RUNNING, running.state);
        assertEquals("original", running.actualQuality);
        assertEquals(50, running.percent());
        assertEquals("partial.tmp", running.partialPath);
        assertTrue(store.hasUnfinished(42));

        assertTrue(store.finishFailed(42, queued.id, "网络不可用"));
        CacheEntry failed = store.find(42, queued.id);
        assertEquals(CacheEntry.FAILED, failed.state);
        assertEquals("网络不可用", failed.error);
        assertEquals(0, failed.bytes);
        assertEquals("", failed.partialPath);
        assertFalse(store.hasUnfinished(42));
        assertEquals(DownloadStore.ENQUEUE_REQUEUED, store.enqueue(42, song, "standard"));

        assertTrue(store.markRunning(42, queued.id, queued.quality));
        File target = ownerFile(42, "101_original.mp3", 16);
        assertTrue(store.finishDone(42, queued.id, target.getAbsolutePath(), 16, "audio/mpeg", "original"));
        CacheEntry done = store.find(42, queued.id);
        assertEquals(CacheEntry.DONE, done.state);
        assertEquals("original", done.quality);
        assertEquals("original", done.actualQuality);
        assertEquals("original", done.displayQuality());
        assertTrue(done.isOriginalCache());
        assertEquals(16, done.bytes);
        assertEquals(16, done.total);
        assertEquals("", done.partialPath);
        assertFalse(store.hasUnfinished(42));
        assertEquals(DownloadStore.ENQUEUE_DONE, store.enqueue(42, song, "high"));
        assertEquals(1, store.cachedForSong(42, 101).size());
        assertEquals(1, store.doneEntries(42).size());
    }

    @Test
    public void ownersAreIsolatedAndDeleteAllOnlyTouchesOneOwner() {
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueue(42, song, "original"));
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueue(7, song, "original"));
        assertEquals(1, store.entries(42).size());
        assertEquals(1, store.entries(7).size());

        store.saveLyricsState(42, 101, DownloadStore.ASSET_SAVED);
        store.saveCoverState(7, 101, DownloadStore.ASSET_SAVED);
        store.deleteAll(42);
        assertEquals(0, store.entries(42).size());
        assertEquals(1, store.entries(7).size());
        assertEquals(DownloadStore.ASSET_UNKNOWN, store.assetState(42, 101).lyricsState);
        assertEquals(DownloadStore.ASSET_SAVED, store.assetState(7, 101).coverState);
    }

    @Test
    public void removingRunningIsRejectedButFailedAndWaitingCanBeRemoved() {
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueue(42, song, "standard"));
        CacheEntry queued = store.nextQueued(42);
        assertTrue(store.markRunning(42, queued.id, queued.quality));
        assertNull("运行中的任务不可直接删除", store.remove(42, queued.id));
        assertTrue(store.markWaitingWifi(42, queued.id, "等待 Wi-Fi"));
        assertNotNull("等待 Wi-Fi 的任务可取消", store.remove(42, queued.id));
        assertNull(store.find(42, queued.id));

        Song second = new Song(102, "夜航", "北岸", "潮汐", "", 8_000);
        store.enqueue(42, second, "original");
        CacheEntry next = store.nextQueued(42);
        store.markRunning(42, next.id, next.quality);
        assertTrue(store.finishFailed(42, next.id, "连接超时"));
        CacheEntry removed = store.remove(42, next.id);
        assertNotNull(removed);
        assertEquals(next.id, removed.id);
        assertNull(store.remove(42, next.id));
    }

    @Test
    public void waitingStatesRequeueAndRetargetOnlyPendingRows() throws Exception {
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueue(42, song, "original"));
        CacheEntry queued = store.nextQueued(42);
        assertTrue(store.markRunning(42, queued.id, queued.quality));
        assertTrue(store.markWaitingWifi(42, queued.id, "等待 Wi-Fi"));
        CacheEntry waiting = store.find(42, queued.id);
        assertEquals(CacheEntry.WAITING_WIFI, waiting.state);
        assertEquals("等待 Wi-Fi", waiting.error);
        assertEquals(0, waiting.bytes);
        assertTrue(store.hasUnfinished(42));
        assertEquals(1, store.requeueWaitingWifi(42));
        assertEquals(CacheEntry.QUEUED, store.find(42, queued.id).state);

        assertTrue(store.markRunning(42, queued.id, queued.quality));
        assertTrue(store.markWaitingStorage(42, queued.id, "SD 卡未挂载"));
        assertEquals(CacheEntry.WAITING_STORAGE, store.find(42, queued.id).state);
        assertEquals(1, store.requeueWaitingStorage(42, CacheLocation.INTERNAL));
        assertEquals(CacheEntry.QUEUED, store.find(42, queued.id).state);

        // DONE 行不随缓存位置改变而移动；排队/等待任务改投新位置。
        assertTrue(store.markRunning(42, queued.id, queued.quality));
        File target = ownerFile(42, "101_original.wav", 12);
        assertTrue(store.finishDone(42, queued.id, target.getAbsolutePath(), 12, "audio/wav", "original"));
        Song second = new Song(102, "夜航", "北岸", "潮汐", "", 8_000);
        store.enqueue(42, second, "original");
        CacheEntry pending = store.nextQueued(42);
        assertEquals(1, store.retargetPending(42, "external:/not-mounted/base"));
        CacheEntry moved = store.find(42, pending.id);
        assertEquals("external:/not-mounted/base", moved.location);
        assertEquals(CacheEntry.QUEUED, moved.state);
        CacheEntry done = store.find(42, queued.id);
        assertEquals(CacheLocation.INTERNAL, done.location);
        assertEquals(CacheEntry.DONE, done.state);
    }

    @Test
    public void requeueRunningRecoversAndPruneOnlyRemovesConfirmedMissingFiles() throws Exception {
        Song second = new Song(102, "夜航", "北岸", "潮汐", "", 8_000);
        store.enqueue(42, song, "original");
        store.enqueue(42, second, "original");
        CacheEntry first = store.nextQueued(42);
        assertTrue(store.markRunning(42, first.id, first.quality));
        assertEquals(1, store.requeueRunning(42));
        CacheEntry recovered = store.nextQueued(42);
        assertNotNull(recovered);
        assertEquals(first.id, recovered.id);
        assertEquals(CacheEntry.QUEUED, recovered.state);

        assertTrue(store.markRunning(42, first.id, first.quality));
        File target = ownerFile(42, "101_original.mp3", 8);
        assertTrue(store.finishDone(42, first.id, target.getAbsolutePath(), 8, "audio/mpeg", "original"));
        assertEquals(1, store.doneEntries(42).size());
        assertTrue(target.delete());
        assertEquals(0, store.cachedForSong(42, 101).size());
        assertEquals(1, store.pruneMissing(42).size());
        assertNull(store.find(42, first.id));

        // 文件长度与记录不一致：视为损坏，不自动删索引，但不再作为可播放缓存。
        store.enqueue(42, song, "original");
        CacheEntry secondTask = store.nextQueued(42);
        assertTrue(store.markRunning(42, secondTask.id, secondTask.quality));
        File corrupt = ownerFile(42, "101_original.wav", 10);
        assertTrue(store.finishDone(42, secondTask.id, corrupt.getAbsolutePath(), 10, "audio/wav", "original"));
        writeFile(corrupt, 4);
        assertEquals(0, store.cachedForSong(42, 101).size());
        assertEquals(0, store.doneEntries(42).size());
        assertEquals(0, store.pruneMissing(42).size());
        assertNotNull(store.find(42, secondTask.id));
        assertEquals(CacheFiles.EntryStatus.CORRUPT, CacheFiles.inspectEntry(context, store.find(42, secondTask.id)).status);
    }

    @Test
    public void pruneKeepsDoneRowsWhenLocationIsUnavailable() {
        Song second = new Song(102, "夜航", "北岸", "潮汐", "", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(42, second, "external:/definitely/not/mounted/base"));
        CacheEntry task = store.nextQueued(42);
        assertTrue(store.markRunning(42, task.id, task.quality));
        assertTrue(store.finishDone(42, task.id, "/definitely/not/mounted/base/42/102_original.flac",
                100, "audio/flac", "original"));
        assertEquals(0, store.cachedForSong(42, 102).size());
        assertEquals(0, store.doneEntries(42).size());
        assertEquals("位置不可用时不得清理索引", 0, store.pruneMissing(42).size());
        CacheEntry kept = store.find(42, task.id);
        assertNotNull(kept);
        assertEquals(CacheEntry.DONE, kept.state);
        assertEquals("external:/definitely/not/mounted/base", kept.location);
        assertEquals(DownloadStore.ENQUEUE_UNAVAILABLE, store.enqueueOriginal(42, second, CacheLocation.INTERNAL));
    }

    @Test
    public void assetStatesAreStoredPerOwnerAndSong() {
        store.saveLyricsState(42, 101, DownloadStore.ASSET_SAVED);
        store.saveCoverState(42, 101, DownloadStore.ASSET_NONE);
        DownloadStore.AssetState state = store.assetState(42, 101);
        assertEquals(DownloadStore.ASSET_SAVED, state.lyricsState);
        assertEquals(DownloadStore.ASSET_NONE, state.coverState);
        assertEquals(1, store.assetStates(42).size());
        assertEquals(DownloadStore.ASSET_UNKNOWN, store.assetState(42, 102).lyricsState);
        store.deleteAssetRow(42, 101);
        assertEquals(DownloadStore.ASSET_UNKNOWN, store.assetState(42, 101).lyricsState);
        assertEquals(0, store.assetStates(42).size());
    }

    @Test
    public void upgradesV1DatabaseInPlaceWithoutLosingOldCacheOrRenamingLegacyQuality() throws Exception {
        store.close();
        context.deleteDatabase("lite_cache.db");
        deleteRecursively(CacheStorage.ownerDirectory(context, 42));
        deleteRecursively(CacheStorage.ownerDirectory(context, 7));
        File originalFile = ownerFile(42, "101_original.wav", 16);
        File legacyFile = ownerFile(42, "102_high.mp3", 8);
        File lowOriginalFile = ownerFile(42, "105_original.wav", 12);
        File otherOwnerFile = ownerFile(7, "101_high.mp3", 9);

        SQLiteDatabase legacy = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("lite_cache.db"), null);
        legacy.execSQL("CREATE TABLE cache (id INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER NOT NULL,"
                + "song_id INTEGER NOT NULL,title TEXT NOT NULL,artist TEXT NOT NULL,album TEXT NOT NULL DEFAULT '',"
                + "cover TEXT NOT NULL DEFAULT '',duration_ms INTEGER NOT NULL DEFAULT 0,quality TEXT NOT NULL,"
                + "actual_quality TEXT NOT NULL,state INTEGER NOT NULL DEFAULT 0,bytes INTEGER NOT NULL DEFAULT 0,"
                + "total INTEGER NOT NULL DEFAULT 0,path TEXT NOT NULL DEFAULT '',mime TEXT NOT NULL DEFAULT '',"
                + "error TEXT NOT NULL DEFAULT '',created_at INTEGER NOT NULL,updated_at INTEGER NOT NULL)");
        legacy.execSQL("CREATE UNIQUE INDEX cache_owner_song_quality ON cache(owner,song_id,quality)");
        legacy.execSQL("CREATE INDEX cache_queue ON cache(owner,state,id)");
        long now = 1_700_000_000_000L;
        // 旧版原声 DONE：必须原样保留。
        insertV1(legacy, 42, 101, "晨雾", "original", "original", CacheEntry.DONE, 16, 16,
                originalFile.getAbsolutePath(), "audio/wav", "", now);
        // 旧版低音质 DONE：必须保留且不得改名为原声。
        insertV1(legacy, 42, 102, "夜航", "high", "high", CacheEntry.DONE, 8, 8,
                legacyFile.getAbsolutePath(), "audio/mpeg", "", now);
        // 旧版未完成的低音质任务：升级后失败并提示重新缓存原声。
        insertV1(legacy, 42, 103, "雨落窗台", "hires", "hires", CacheEntry.QUEUED, 0, 0, "", "", "", now);
        // 旧版运行中的原声任务：恢复为排队。
        insertV1(legacy, 42, 104, "旧磁带", "original", "original", CacheEntry.RUNNING, 5, 10, "", "", "", now);
        // 旧版 original 请求但实际返回低音质的 DONE：按实际音质归类，不冒充原声。
        insertV1(legacy, 42, 105, "褪色照片", "original", "high", CacheEntry.DONE, 12, 12,
                lowOriginalFile.getAbsolutePath(), "audio/wav", "", now);
        // 其它账号的旧缓存。
        insertV1(legacy, 7, 101, "晨雾", "high", "high", CacheEntry.DONE, 9, 9,
                otherOwnerFile.getAbsolutePath(), "audio/mpeg", "", now);
        legacy.setVersion(1);
        legacy.close();

        store = new DownloadStore(context);
        assertEquals(DownloadStore.DB_VERSION, store.getReadableDatabase().getVersion());
        assertEquals(6, store.entries(42).size() + store.entries(7).size());

        CacheEntry oldOriginal = store.find(42, 101, "original");
        assertNotNull(oldOriginal);
        assertEquals(CacheEntry.DONE, oldOriginal.state);
        assertEquals(CacheLocation.INTERNAL, oldOriginal.location);
        assertEquals(originalFile.getAbsolutePath(), oldOriginal.path);
        assertTrue(oldOriginal.isOriginalCache());
        assertEquals(1, store.cachedForSong(42, 101).size());

        CacheEntry oldLegacy = store.find(42, 102, "high");
        assertNotNull("旧低音质 DONE 行必须保留", oldLegacy);
        assertEquals(CacheEntry.DONE, oldLegacy.state);
        assertEquals("high", oldLegacy.quality);
        assertEquals("high", oldLegacy.actualQuality);
        assertFalse(oldLegacy.isOriginalCache());
        assertEquals(legacyFile.getAbsolutePath(), oldLegacy.path);
        assertTrue(legacyFile.isFile());

        CacheEntry cancelled = store.find(42, 103, "hires");
        assertNotNull(cancelled);
        assertEquals(CacheEntry.FAILED, cancelled.state);
        assertTrue(cancelled.error.contains("旧版低音质缓存任务已取消"));
        assertEquals("", cancelled.path);

        CacheEntry recovered = store.find(42, 104, "original");
        assertNotNull(recovered);
        assertEquals(CacheEntry.QUEUED, recovered.state);

        CacheEntry demoted = store.find(42, 105, "high");
        assertNotNull("旧版误标为 original 的低音质记录应按实际音质归类", demoted);
        assertEquals("high", demoted.quality);
        assertEquals("high", demoted.actualQuality);
        assertEquals(CacheEntry.DONE, demoted.state);
        assertEquals(lowOriginalFile.getAbsolutePath(), demoted.path);
        assertNull(store.find(42, 105, "original"));
        assertEquals(0, store.pruneMissing(42).size());

        CacheEntry other = store.find(7, 101, "high");
        assertNotNull(other);
        assertEquals(CacheEntry.DONE, other.state);
        assertTrue(otherOwnerFile.isFile());

        // 旧低音质 DONE 保留的同时，允许另存原声；原声缓存不重复下载。
        Song legacySong = new Song(102, "夜航", "北岸", "潮汐", "/covers/cover_102.png", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(42, legacySong, CacheLocation.INTERNAL));
        CacheEntry newOriginal = store.find(42, 102, "original");
        assertNotNull(newOriginal);
        assertEquals(CacheEntry.QUEUED, newOriginal.state);
        assertEquals(2, store.entries(42).stream().filter(e -> e.songId == 102).count());
        assertEquals(DownloadStore.ENQUEUE_DONE, store.enqueue(42, new Song(101, "晨雾", "林间电台", "清晨", "", 8_000), "original"));

        // 再次打开不会再迁移或丢数据。
        store.close();
        store = new DownloadStore(context);
        assertEquals(DownloadStore.DB_VERSION, store.getReadableDatabase().getVersion());
        assertNotNull(store.find(42, 101, "original"));
        assertNotNull(store.find(42, 102, "high"));
        assertNotNull(store.find(42, 105, "high"));
        try (Cursor cursor = store.getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM cache_assets", null)) {
            assertTrue(cursor.moveToFirst());
            assertEquals(0, cursor.getInt(0));
        }
    }

    @Test
    public void safDocumentRegistryTracksMovesAndRejectsCrossOwnerConflicts() throws Exception {
        String treeUri = "content://org.musiccloud.lite.testdocuments/tree/primary%3AMusicCloudLiteTest";
        String location = "tree:" + treeUri;
        String first = treeUri + "/document/primary%3AMusicCloudLiteTest%2FMCLite_42_101_original.wav";
        String second = treeUri + "/document/primary%3AMusicCloudLiteTest%2FMCLite_42_101_original%20(1).wav";
        String third = treeUri + "/document/primary%3AMusicCloudLiteTest%2FMCLite_42_102_original.wav";

        assertFalse("位置不在树下的 URI 不得登记",
                store.trackSafDocument(42, location, "content://evil/x", DownloadStore.DOC_FINAL));
        assertTrue(store.trackSafDocument(42, location, first, DownloadStore.DOC_PARTIAL));
        assertTrue("同归属重复登记应幂等", store.trackSafDocument(42, location, first, DownloadStore.DOC_PARTIAL));
        assertFalse("同一 URI 不得被其它账号抢占", store.trackSafDocument(7, location, first, DownloadStore.DOC_PARTIAL));
        assertTrue(store.isTrackedSafDocument(42, location, first, DownloadStore.DOC_PARTIAL));
        assertFalse(store.isTrackedSafDocument(42, location, first, DownloadStore.DOC_FINAL));

        assertTrue("重命名后应把归属迁移到 provider 返回的新 URI",
                store.moveSafDocument(42, location, first, second, DownloadStore.DOC_FINAL));
        assertFalse(store.isTrackedSafDocument(42, location, first));
        assertTrue(store.isTrackedSafDocument(42, location, second, DownloadStore.DOC_FINAL));
        assertFalse("旧 URI 迁移后不得继续匹配",
                store.moveSafDocument(42, location, first, second, DownloadStore.DOC_FINAL));

        assertTrue(store.trackSafDocument(42, location, third, DownloadStore.DOC_FINAL));
        assertFalse("新 URI 已归属其它文档时不得覆盖",
                store.moveSafDocument(42, location, second, third, DownloadStore.DOC_FINAL));
        assertTrue("冲突失败后原登记保持不变", store.isTrackedSafDocument(42, location, second, DownloadStore.DOC_FINAL));
        assertTrue("冲突失败后目标登记保持不变", store.isTrackedSafDocument(42, location, third, DownloadStore.DOC_FINAL));

        String fourth = treeUri + "/document/primary%3AMusicCloudLiteTest%2FMCLite_42_103_original.wav";
        assertTrue(store.trackSafDocument(42, location, fourth, DownloadStore.DOC_PARTIAL));
        assertTrue("provider rename 返回同一 URI 时应迁移角色",
                store.moveSafDocument(42, location, fourth, fourth, DownloadStore.DOC_FINAL));
        assertTrue("同一 URI 应转为最终文档归属",
                store.isTrackedSafDocument(42, location, fourth, DownloadStore.DOC_FINAL));
        assertFalse(store.isTrackedSafDocument(42, location, fourth, DownloadStore.DOC_PARTIAL));
        assertTrue(store.untrackSafDocument(42, location, fourth));

        assertTrue(store.untrackSafDocument(42, location, second));
        assertFalse(store.isTrackedSafDocument(42, location, second));
        assertFalse("未登记 URI 的 untrack 不应成功", store.untrackSafDocument(42, location, second));
        assertEquals(1, store.trackedSafDocuments(42, location, 0).size());
        assertTrue(store.trackedSafDocuments(42, location, DownloadStore.DOC_PARTIAL).isEmpty());
    }

    @Test
    public void upgradesV2DatabaseRegistersOnlyDocumentedSafUris() throws Exception {
        store.close();
        context.deleteDatabase("lite_cache.db");
        {
            String treeUri = "content://org.musiccloud.lite.testdocuments/tree/primary%3AMusicCloudLiteTest";
            String location = "tree:" + treeUri;
            String finalUri = treeUri + "/document/primary%3AMusicCloudLiteTest%2FMCLite_42_101_original.wav";
            String partialUri = treeUri + "/document/primary%3AMusicCloudLiteTest%2FMCLite_42_101_original.wav.part";
            String secondUri = treeUri + "/document/primary%3AMusicCloudLiteTest%2FMCLite_42_102_original.wav";
            String otherUri = treeUri + "/document/primary%3AMusicCloudLiteTest%2FMCLite_7_101_original.wav";
            String untrackedUri = treeUri + "/document/primary%3AMusicCloudLiteTest%2FMCLite_42_notes.wav";
            String wrongTreeUri = "content://org.musiccloud.lite.testdocuments/tree/primary%3AOtherTree/document/x.wav";
            File internalFile = ownerFile(42, "101_original.wav", 16);

            SQLiteDatabase legacy = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("lite_cache.db"), null);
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
            legacy.execSQL("CREATE UNIQUE INDEX cache_owner_song_quality ON cache(owner,song_id,quality)");
            legacy.execSQL("CREATE INDEX cache_queue ON cache(owner,state,id)");
            legacy.execSQL("CREATE INDEX cache_owner_location ON cache(owner,location,state,id)");
            long now = 1_700_000_000_000L;
            insertV2(legacy, 42, 101, "晨雾", location, finalUri, partialUri, 4, now);
            insertV2(legacy, 42, 102, "夜航", location, secondUri, "", 4, now);
            insertV2(legacy, 7, 101, "其它账号", location, otherUri, "", 4, now);
            insertV2(legacy, 42, 103, "错树路径", location, wrongTreeUri, "", 4, now);
            insertV1(legacy, 42, 104, "内置旧缓存", "original", "original", CacheEntry.DONE, 16, 16,
                    internalFile.getAbsolutePath(), "audio/wav", "", now);
            legacy.execSQL("UPDATE cache SET location=?, partial_path=? WHERE song_id=?",
                    new Object[]{CacheLocation.INTERNAL, "", 104});
            legacy.setVersion(2);
            legacy.close();

            store = new DownloadStore(context);
            assertEquals(DownloadStore.DB_VERSION, store.getReadableDatabase().getVersion());
            assertEquals("v2 旧索引必须全部保留", 5, store.entries(42).size() + store.entries(7).size());
            assertEquals(1, store.cachedForSong(42, 104).size());

            assertTrue("旧 DONE path 应补登记为最终文档",
                    store.isTrackedSafDocument(42, location, finalUri, DownloadStore.DOC_FINAL));
            assertTrue("旧 partial_path 应补登记为临时文档",
                    store.isTrackedSafDocument(42, location, partialUri, DownloadStore.DOC_PARTIAL));
            assertTrue("其它账号旧缓存应登记到其账号名下",
                    store.isTrackedSafDocument(7, location, otherUri, DownloadStore.DOC_FINAL));
            assertFalse("迁移不得按目录扫描登记未被索引引用的文件",
                    store.isTrackedSafDocument(42, location, untrackedUri));
            assertFalse("位置与路径不匹配的索引不得登记", store.isTrackedSafDocument(42, location, wrongTreeUri));
            assertFalse("内置路径不得登记为 SAF 文档", store.isTrackedSafDocument(42, CacheLocation.INTERNAL,
                    internalFile.getAbsolutePath()));
            assertEquals(3, store.trackedSafDocuments(42, location, 0).size());
            assertEquals(1, store.trackedSafDocuments(42, location, DownloadStore.DOC_PARTIAL).size());
            assertEquals(1, store.trackedSafDocuments(7, location, 0).size());
            assertEquals("旧 SAF 临时文件索引值保持原样", partialUri, store.find(42, 101, "original").partialPath);

            // 再次打开不会重复迁移，也不丢登记。
            store.close();
            store = new DownloadStore(context);
            assertEquals(DownloadStore.DB_VERSION, store.getReadableDatabase().getVersion());
            assertEquals(3, store.trackedSafDocuments(42, location, 0).size());
            assertTrue(store.isTrackedSafDocument(42, location, finalUri, DownloadStore.DOC_FINAL));
        }
    }

    @Test
    public void upgradesV3DatabaseKeepsOwnershipRowsWithLegacyUnknownIdentity() throws Exception {
        store.close();
        context.deleteDatabase("lite_cache.db");
        String treeUri = "content://org.musiccloud.lite.testdocuments/tree/primary%3AMusicCloudLiteTest";
        String location = "tree:" + treeUri;
        String finalUri = treeUri + "/document/primary%3AMusicCloudLiteTest%2FMCLite_42_101_original.wav";
        String partialUri = finalUri + ".part";
        long now = 1_700_000_000_000L;

        SQLiteDatabase legacy = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("lite_cache.db"), null);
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
        insertV2(legacy, 42, 101, "晨雾", location, finalUri, partialUri, 4, now);
        ContentValues finalDoc = new ContentValues();
        finalDoc.put("uri", finalUri);
        finalDoc.put("owner", 42);
        finalDoc.put("location", location);
        finalDoc.put("role", DownloadStore.DOC_FINAL);
        finalDoc.put("created_at", now);
        legacy.insertOrThrow("cache_docs", null, finalDoc);
        ContentValues partialDoc = new ContentValues();
        partialDoc.put("uri", partialUri);
        partialDoc.put("owner", 42);
        partialDoc.put("location", location);
        partialDoc.put("role", DownloadStore.DOC_PARTIAL);
        partialDoc.put("created_at", now);
        legacy.insertOrThrow("cache_docs", null, partialDoc);
        legacy.setVersion(3);
        legacy.close();

        store = new DownloadStore(context);
        assertEquals(DownloadStore.DB_VERSION, store.getReadableDatabase().getVersion());
        CacheEntry row = store.find(42, 101, "original");
        assertNotNull(row);
        assertEquals(CacheEntry.DONE, row.state);
        assertEquals(finalUri, row.path);
        assertEquals("旧行没有 doc_token，保持空值等待保守核验", "", row.docToken);
        DownloadStore.TrackedDocument document = store.findTrackedSafDocument(42, location, finalUri);
        assertNotNull("v3 归属记录必须保留", document);
        assertEquals(DownloadStore.DOC_FINAL, document.role);
        assertEquals("旧登记 token 保持空值", "", document.token);
        assertEquals(DownloadStore.DOC_SIZE_UNKNOWN, document.size);
        assertEquals("旧登记摘要保持空值", "", document.digest);
        assertTrue(store.isTrackedSafDocument(42, location, partialUri, DownloadStore.DOC_PARTIAL));
        assertEquals(2, store.trackedSafDocuments(42, location, 0).size());

        store.close();
        store = new DownloadStore(context);
        assertEquals(DownloadStore.DB_VERSION, store.getReadableDatabase().getVersion());
        assertEquals(2, store.trackedSafDocuments(42, location, 0).size());
        assertEquals("", store.find(42, 101, "original").docToken);
    }

    private static void insertV2(SQLiteDatabase db, long owner, long songId, String title,
                                 String location, String path, String partialPath, long bytes, long now) {
        ContentValues values = new ContentValues();
        values.put("owner", owner);
        values.put("song_id", songId);
        values.put("title", title);
        values.put("artist", "测试歌手");
        values.put("album", "测试专辑");
        values.put("cover", "");
        values.put("duration_ms", 8000);
        values.put("quality", "original");
        values.put("actual_quality", "original");
        values.put("state", CacheEntry.DONE);
        values.put("bytes", bytes);
        values.put("total", bytes);
        values.put("path", path);
        values.put("mime", "audio/wav");
        values.put("error", "");
        values.put("created_at", now);
        values.put("updated_at", now);
        values.put("location", location);
        values.put("partial_path", partialPath);
        db.insertOrThrow("cache", null, values);
    }

    private static void insertV1(SQLiteDatabase db, long owner, long songId, String title,
                                 String quality, String actual, int state, long bytes, long total,
                                 String path, String mime, String error, long now) {
        ContentValues values = new ContentValues();
        values.put("owner", owner);
        values.put("song_id", songId);
        values.put("title", title);
        values.put("artist", "测试歌手");
        values.put("album", "测试专辑");
        values.put("cover", "");
        values.put("duration_ms", 8000);
        values.put("quality", quality);
        values.put("actual_quality", actual);
        values.put("state", state);
        values.put("bytes", bytes);
        values.put("total", total);
        values.put("path", path);
        values.put("mime", mime);
        values.put("error", error);
        values.put("created_at", now);
        values.put("updated_at", now);
        db.insertOrThrow("cache", null, values);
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
}
