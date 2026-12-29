package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Looper;
import android.view.View;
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
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowContentResolver;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import org.robolectric.shadows.ShadowToast;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * 缓存位置 UI 流程（Robolectric API 28 + mock_server + fake DocumentsProvider）：
 * 缓存页显示当前目录/已用/可用/说明；通过“更改”对话框调用系统文件选择器（记录 ACTION_OPEN_DOCUMENT_TREE），
 * 回调后持久化授权、验证可写可定位读取、把未开始的任务改投新位置；可再切回内置目录。
 * 真实系统选择器与真实 SD 卡仍需真机验收。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, qualifiers = "w360dp-h640dp-xhdpi")
public class MainActivityCacheLocationTest {
    private static final String BASE = "http://127.0.0.1:18080/";
    private static final long OWNER = 42;

    private Context app;
    private ApiClient api;
    private DownloadStore store;
    private File physicalRoot;
    private SafCacheTest.FakeDocumentsProvider provider;
    private Uri treeUri;
    private String treeKey;
    private ActivityController<MainActivity> controller;
    private MainActivity activity;
    private ServiceController<DownloadService> downloadController;

    @Before
    public void setUp() throws Exception {
        Assume.assumeTrue("需要以 -PmusiccloudLiteApiBaseUrl=http://127.0.0.1:18080/ 构建测试变体",
                BASE.equals(BuildConfig.API_BASE_URL));
        Assume.assumeTrue("需要先启动 python tools/mock_server.py --port 18080", serverReachable());
        app = RuntimeEnvironment.getApplication();
        DownloadEvents.resetForTests();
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
        physicalRoot = new File(app.getCacheDir(), "saf-ui-" + System.nanoTime());
        provider = new SafCacheTest.FakeDocumentsProvider(physicalRoot);
        provider.initTree();
        ProviderInfo info = new ProviderInfo();
        info.authority = SafCacheTest.FakeDocumentsProvider.AUTHORITY;
        info.exported = true;
        provider.attachInfo(app, info);
        ShadowContentResolver.registerProviderInternal(SafCacheTest.FakeDocumentsProvider.AUTHORITY, provider);
        treeUri = SafCacheTest.FakeDocumentsProvider.treeUri();
        treeKey = CacheLocation.treeKey(treeUri);

        MemoryVault vault = new MemoryVault();
        api = new ApiClient(vault);
        api.signIn("lite", "test1234");
        ApiClient.setForTests(api);
        store = DownloadStore.get(app);
        store.deleteAll(OWNER);

        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        waitFor(() -> {
            ListView list = activity.findViewById(R.id.songList);
            return list != null && list.getAdapter() != null && list.getAdapter().getCount() == 8;
        }, 15_000);
    }

    @After
    public void tearDown() {
        try {
            if (downloadController != null) downloadController.destroy();
        } catch (RuntimeException ignored) {
            // 服务已停止。
        }
        downloadController = null;
        DownloadEvents.resetForTests();
        try {
            if (controller != null) controller.pause().stop().destroy();
        } catch (RuntimeException ignored) {
            // 清理失败不覆盖测试结果。
        }
        try {
            app.getContentResolver().releasePersistableUriPermission(treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (RuntimeException ignored) {
            // 可能未授予。
        }
        ApiClient.setForTests(null);
        DownloadStore.resetForTests();
        ImageLoader.resetForTests();
        deleteRecursively(physicalRoot);
        if (app != null) {
            deleteRecursively(CacheStorage.ownerDirectory(app, OWNER));
            deleteRecursively(new File(app.getFilesDir(), OfflineAssets.ROOT));
        }
    }

    @Test
    public void cachePageShowsLocationAndTreeSelectionPersistsAndRetargetsPendingTasks() throws Exception {
        Song pending = new Song(101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, pending, CacheLocation.INTERNAL));

        activity.findViewById(R.id.homeCache).performClick();
        idle();
        waitFor(() -> activity.findViewById(R.id.cacheLocationName) != null
                && ((TextView) activity.findViewById(R.id.cacheLocationName)).getText().toString().contains("内置应用目录"), 10_000);
        waitFor(() -> {
            ListView list = activity.findViewById(R.id.cacheList);
            return list != null && list.getAdapter() != null && list.getAdapter().getCount() == 1;
        }, 10_000);
        TextView name = activity.findViewById(R.id.cacheLocationName);
        TextView detail = activity.findViewById(R.id.cacheLocationDetail);
        assertTrue("应显示当前目录路径：" + detail.getText(), detail.getText().toString().contains("目录："));
        assertTrue("应显示已用/可用空间：" + detail.getText(),
                detail.getText().toString().contains("已用") && detail.getText().toString().contains("可用"));
        TextView hint = activity.findViewById(R.id.cacheLocationHint);
        assertTrue("应说明可见性/卸载差异", hint.getText().toString().contains("卸载") && hint.getText().toString().contains("文件管理器"));

        // 点击“缓存位置”行 -> 原生单选对话框；选择“选择 SD 卡或其它文件夹…”会启动系统文件选择器 Intent。
        activity.findViewById(R.id.cacheLocationRow).performClick();
        idle();
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull("应弹出缓存位置选择对话框", dialog);
        CharSequence[] items = Shadows.shadowOf(dialog).getItems();
        assertNotNull(items);
        assertTrue(items.length >= 2);
        assertEquals("内置应用目录（应用私有；卸载会删除）", items[0].toString());
        boolean hasTreeOption = false;
        for (CharSequence item : items) {
            if (item.toString().contains("系统文件选择器")) hasTreeOption = true;
        }
        assertTrue("应提供系统文件选择器选项", hasTreeOption);
        Shadows.shadowOf(dialog).clickOnItem(items.length - 1);
        idle();
        ShadowActivity.IntentForResult startedForResult = Shadows.shadowOf(activity).getNextStartedActivityForResult();
        Intent started = startedForResult == null ? null : startedForResult.intent;
        assertNotNull("应启动系统文件选择器", started);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, started.getAction());
        assertTrue((started.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0);
        assertTrue((started.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0);

        // 模拟系统文件选择器返回所选目录。
        Intent result = new Intent();
        result.setData(treeUri);
        result.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        activity.onActivityResult(MainActivity.REQUEST_OPEN_TREE, Activity.RESULT_OK, result);
        waitFor(() -> treeKey.equals(CacheLocation.currentTarget(app, OWNER)), 10_000);
        waitFor(() -> ((TextView) activity.findViewById(R.id.cacheLocationName)).getText().toString().contains("MusicCloudLiteTest"), 10_000);
        waitFor(() -> {
            CacheEntry row = store.find(OWNER, 101, "original");
            return row != null && treeKey.equals(row.location);
        }, 10_000);
        assertTrue("选择目录后应保存长期读写授权", CacheLocation.writable(app, OWNER, treeKey));
        assertTrue("应保留所选树 URI 的持久授权", hasPersistedPermission(treeUri));
        assertTrue("探针临时文件必须清理", provider.listAppDocs(OWNER).isEmpty());
        assertTrue("个人文件必须保留", provider.docExists("primary:MusicCloudLiteTest/我的歌.mp3"));
        String detailAfter = ((TextView) activity.findViewById(R.id.cacheLocationDetail)).getText().toString();
        assertTrue("位置详情应显示所选目录 URI/路径：" + detailAfter, detailAfter.contains("content://") || detailAfter.contains("目录："));
        assertTrue("自选文件夹应显示可用空间未知或可用空间", detailAfter.contains("可用空间未知") || detailAfter.contains("可用"));

        // 再次打开对话框切回内置目录：尚未开始的任务改投内置，已完成文件不动。
        activity.findViewById(R.id.cacheLocationRow).performClick();
        idle();
        AlertDialog second = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(second);
        assertTrue("当前自选文件夹应被标记/列为可重新选择", Shadows.shadowOf(second).getItems()[Shadows.shadowOf(second).getItems().length - 1]
                .toString().contains("当前自选文件夹"));
        Shadows.shadowOf(second).clickOnItem(0);
        waitFor(() -> CacheLocation.INTERNAL.equals(CacheLocation.currentTarget(app, OWNER)), 10_000);
        waitFor(() -> {
            CacheEntry row = store.find(OWNER, 101, "original");
            return row != null && CacheLocation.INTERNAL.equals(row.location);
        }, 10_000);
        waitFor(() -> ((TextView) activity.findViewById(R.id.cacheLocationName)).getText().toString().contains("内置应用目录"), 10_000);
    }

    @Test
    public void downloadProgressUpdatesRunningRowInPlaceWithoutProviderQuery() throws Exception {
        app.getContentResolver().takePersistableUriPermission(treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        CacheLocation.setTarget(app, OWNER, treeKey);
        Song song = new Song(101, "晨雾", "林间电台", "清晨", "", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, treeKey));
        CacheEntry queued = store.find(OWNER, 101, "original");
        assertNotNull(queued);
        assertTrue(store.markRunning(OWNER, queued.id, "original"));
        CacheEntry running = store.find(OWNER, queued.id);
        assertNotNull(running);
        assertEquals(CacheEntry.RUNNING, running.state);
        CacheFiles.Writer writer = CacheFiles.openWriter(app, OWNER, treeKey, 101, "audio/wav",
                path -> store.updatePartialPath(OWNER, queued.id, path));
        try {
            writer.outputStream().write(new byte[2_048]);
            writer.outputStream().flush();

            activity.findViewById(R.id.homeCache).performClick();
            idle();
            waitFor(() -> activity.findViewById(R.id.cacheLocationName) != null
                    && ((TextView) activity.findViewById(R.id.cacheLocationName)).getText().toString().contains("MusicCloudLiteTest"), 10_000);
            ListView list = activity.findViewById(R.id.cacheList);
            waitFor(() -> list.getAdapter() != null && list.getAdapter().getCount() == 1, 10_000);
            // 等首轮完整刷新与任何已排队的后续刷新安静下来，再开始计数。
            for (int i = 0; i < 6; i++) {
                idle();
                Thread.sleep(80);
            }
            provider.reviewQueries.set(0);

            String before = cacheRowMeta(list);
            assertTrue("运行中任务应显示正在缓存状态：" + before, before.contains("正在缓存"));

            CacheEntry progress = running.withProgress(2_048, 4_096, "original");
            DownloadEvents.notifyProgress(progress);
            idle();
            String after = cacheRowMeta(list);
            assertNotEquals("进度事件应就地更新运行行，而不是等待整页刷新", before, after);
            assertTrue("应显示新的进度百分比：" + after, after.contains("50%"));
            assertTrue("应显示新的已完成/总字节：" + after, after.contains("2.0 KB") && after.contains("4.0 KB"));
            assertEquals("进度增量更新不得触发任何 provider.query/全量刷新", 0, provider.reviewQueries.get());
        } finally {
            writer.discard();
        }
    }

    @Test
    public void legacyClearInUiKeepsFileRemovesRecordAndListsRetainedName() throws Exception {
        String uri = prepareLegacyUiCache(101, new byte[]{1, 2, 3, 4});
        openCacheAndAssertLegacyRetained(uri);
    }

    @Test
    public void serviceClearInUiKeepsLegacyFileAndReportsRetainedName() throws Exception {
        String uri = prepareLegacyUiCache(101, new byte[]{1, 2, 3, 4});
        Song marker = new Song(102, "夜航", "北岸", "潮汐", "", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, marker, treeKey));
        downloadController = Robolectric.buildService(DownloadService.class);
        DownloadService service = downloadController.create().get();
        Intent start = new Intent(app, DownloadService.class)
                .setAction(DownloadService.ACTION_START)
                .putExtra(DownloadService.EXTRA_OWNER, OWNER);
        service.onStartCommand(start, 0, 1);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        waitFor(() -> DownloadService.instance() == service, 5_000);
        openCacheAndAssertLegacyRetained(uri);
    }

    @Test
    public void legacyDeleteInUiKeepsFileRemovesRecordAndShowsFileName() throws Exception {
        String uri = prepareLegacyUiCache(101, new byte[]{1, 2, 3, 4});
        ListView list = openLegacyCachePage();
        provider.deleteCalls.set(0);
        View row = list.getAdapter().getView(0, null, list);
        assertNotNull("旧版缓存行应已显示", row);
        View delete = row.findViewById(R.id.cacheRowDelete);
        assertNotNull(delete);
        delete.performClick();
        idle();
        AlertDialog confirm = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull("应弹出单删确认框", confirm);
        CharSequence confirmMessage = Shadows.shadowOf(confirm).getMessage();
        assertTrue("旧版单删确认必须说明只移除记录：" + confirmMessage,
                confirmMessage != null && confirmMessage.toString().contains("仅移除缓存记录"));
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        idle();
        waitFor(() -> store.entries(OWNER).isEmpty()
                && ShadowToast.getTextOfLatestToast() != null
                && ShadowToast.getTextOfLatestToast().contains("MCLite_42_101_original.wav"), 15_000);

        String latestToast = ShadowToast.getTextOfLatestToast();
        assertTrue("提示应明确保留的文件名：" + latestToast, latestToast.contains("MCLite_42_101_original.wav"));
        assertTrue("提示应说明仅移除缓存记录：" + latestToast, latestToast.contains("仅移除对应缓存记录"));
        assertTrue("旧版成品文件必须保留", provider.docExists(uri));
        assertEquals("旧版单删不得发出删除请求", 0, provider.deleteCalls.get());
        assertFalse("旧版归属应已移除", store.isTrackedSafDocument(OWNER, treeKey, uri));
    }

    @Test
    public void pendingClearResultIsReplayedAfterActivityReturnsFromBackground() throws Exception {
        controller.pause().stop();
        DownloadEvents.notifyClearResult(new DownloadEvents.ClearResult(OWNER, true, true, 0,
                Collections.singletonList("MCLite_42_101_original.wav")));
        assertNotNull("退后台时结果必须尚未被消费", DownloadEvents.pendingClearResult(OWNER));
        controller.start().resume();
        idle();
        waitFor(MainActivityCacheLocationTest::retainedLegacyDialogShown, 10_000);

        AlertDialog retained = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(retained);
        assertEquals("已保留旧版缓存文件", Shadows.shadowOf(retained).getTitle().toString());
        CharSequence message = Shadows.shadowOf(retained).getMessage();
        assertNotNull(message);
        assertTrue("恢复后必须补发保留文件名单：" + message,
                message.toString().contains("MCLite_42_101_original.wav"));
        assertNull("补发后不得重复提示", DownloadEvents.pendingClearResult(OWNER));
    }

    @Test
    public void newPendingTempDeleteUsesNormalConfirmAndFullVerification() throws Exception {
        String partialUri = prepareNewPendingUiCache(101, new byte[]{1, 2, 3, 4});
        ListView list = openLegacyCachePage();
        provider.deleteCalls.set(0);
        View row = list.getAdapter().getView(0, null, list);
        assertNotNull(row);
        row.findViewById(R.id.cacheRowDelete).performClick();
        idle();
        AlertDialog confirm = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(confirm);
        CharSequence message = Shadows.shadowOf(confirm).getMessage();
        assertNotNull(message);
        assertFalse("新式临时文件不得误标为旧版保留：" + message,
                message.toString().contains("仅移除缓存记录"));
        assertTrue("新式临时文件应显示正常删除确认：" + message, message.toString().contains("将释放"));
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        idle();
        waitFor(() -> store.entries(OWNER).isEmpty(), 15_000);
        assertFalse("完整长度与摘要核验通过后应删除临时文件", provider.docExists(partialUri));
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, partialUri, DownloadStore.DOC_PARTIAL));
        assertEquals("只应发起一次经完整核验的物理删除", 1, provider.deleteCalls.get());
    }

    @Test
    public void legacyPendingTempDeleteInUiKeepsFileAndOnlyRemovesRecord() throws Exception {
        String partialUri = prepareNewPendingUiCache(101, new byte[]{1, 2, 3, 4});
        store.getWritableDatabase().execSQL("UPDATE cache_docs SET token='', size=-1, digest='' WHERE uri=?",
                new Object[]{partialUri});
        assertTrue(store.findTrackedSafDocument(OWNER, treeKey, partialUri).digest.isEmpty());
        ListView list = openLegacyCachePage();
        provider.deleteCalls.set(0);
        View row = list.getAdapter().getView(0, null, list);
        assertNotNull(row);
        row.findViewById(R.id.cacheRowDelete).performClick();
        idle();
        AlertDialog confirm = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(confirm);
        CharSequence message = Shadows.shadowOf(confirm).getMessage();
        assertNotNull(message);
        assertTrue("旧版 pending 确认必须说明仅移除缓存记录：" + message,
                message.toString().contains("仅移除缓存记录"));
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        idle();
        waitFor(() -> store.entries(OWNER).isEmpty()
                && ShadowToast.getTextOfLatestToast() != null
                && ShadowToast.getTextOfLatestToast().contains("MCLite_42_101_original.wav.part"), 15_000);
        String toast = ShadowToast.getTextOfLatestToast();
        assertTrue("提示应说明保留的临时文件名：" + toast, toast.contains("MCLite_42_101_original.wav.part"));
        assertTrue("提示应说明仅移除对应缓存记录：" + toast, toast.contains("仅移除对应缓存记录"));
        assertTrue("旧版临时文件必须保留", provider.docExists(partialUri));
        assertEquals("旧版临时单删不得发出删除请求", 0, provider.deleteCalls.get());
        assertFalse(store.isTrackedSafDocument(OWNER, treeKey, partialUri, DownloadStore.DOC_PARTIAL));
    }

    private String prepareNewPendingUiCache(int songId, byte[] data) throws Exception {
        app.getContentResolver().takePersistableUriPermission(treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        CacheLocation.setTarget(app, OWNER, treeKey);
        Song song = new Song(songId, "晨雾", "林间电台", "清晨", "", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, treeKey));
        CacheEntry queued = store.findOriginal(OWNER, songId);
        assertTrue(store.markRunning(OWNER, queued.id, "original"));
        AtomicReference<String> partial = new AtomicReference<>();
        CacheFiles.Writer writer = CacheFiles.openWriter(app, OWNER, treeKey, songId, "audio/wav", path -> {
            partial.set(path);
            store.updatePartialPath(OWNER, queued.id, path);
        });
        writer.outputStream().write(data);
        writer.outputStream().close();
        String uri = partial.get();
        assertNotNull(uri);
        assertTrue(store.isTrackedSafDocument(OWNER, treeKey, uri, DownloadStore.DOC_PARTIAL));
        // 让运行中的临时任务成为可点击删除的 pending 行，同时保留 partial_path 与检查点。
        store.getWritableDatabase().execSQL("UPDATE cache SET state=? WHERE id=?",
                new Object[]{CacheEntry.WAITING_WIFI, queued.id});
        assertTrue(provider.docExists(uri));
        return uri;
    }

    private String prepareLegacyUiCache(int songId, byte[] data) throws Exception {
        app.getContentResolver().takePersistableUriPermission(treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        CacheLocation.setTarget(app, OWNER, treeKey);
        Song song = new Song(songId, "晨雾", "林间电台", "清晨", "", 8_000);
        assertEquals(DownloadStore.ENQUEUE_ADDED, store.enqueueOriginal(OWNER, song, treeKey));
        CacheEntry queued = store.findOriginal(OWNER, songId);
        assertTrue(store.markRunning(OWNER, queued.id, "original"));
        CacheFiles.Writer writer = CacheFiles.openWriter(app, OWNER, treeKey, songId, "audio/wav", null);
        writer.outputStream().write(data);
        String uri = writer.commit(data.length);
        assertTrue(store.finishDone(OWNER, queued.id, uri, data.length, "audio/wav", "original"));
        // 模拟从旧版数据库迁移得到的完整缓存：行与归属都没有历史摘要/token。
        store.getWritableDatabase().execSQL("UPDATE cache SET doc_token='' WHERE id=?",
                new Object[]{queued.id});
        store.getWritableDatabase().execSQL("UPDATE cache_docs SET token='', size=-1, digest='' WHERE uri=?",
                new Object[]{uri});
        assertTrue(store.findTrackedSafDocument(OWNER, treeKey, uri).digest.isEmpty());
        assertTrue(provider.docExists(uri));
        return uri;
    }

    private void openCacheAndAssertLegacyRetained(String uri) throws Exception {
        openLegacyCachePage();
        provider.deleteCalls.set(0);
        activity.findViewById(R.id.cacheClear).performClick();
        idle();
        AlertDialog confirm = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull("应弹出清空确认框", confirm);
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        idle();
        waitFor(() -> store.entries(OWNER).isEmpty() && retainedLegacyDialogShown(), 15_000);

        AlertDialog retained = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(retained);
        assertEquals("已保留旧版缓存文件", Shadows.shadowOf(retained).getTitle().toString());
        CharSequence message = Shadows.shadowOf(retained).getMessage();
        assertNotNull(message);
        assertTrue("必须明确告知保留的文件名：" + message,
                message.toString().contains("MCLite_42_101_original.wav"));
        assertTrue("必须说明文件已原样保留：" + message, message.toString().contains("已原样保留"));
        assertTrue("旧版成品文件必须保留", provider.docExists(uri));
        assertEquals("旧版文件仅移除记录，不得发出删除请求", 0, provider.deleteCalls.get());
        assertFalse("旧版归属应已移除", store.isTrackedSafDocument(OWNER, treeKey, uri));
    }

    private ListView openLegacyCachePage() throws Exception {
        activity.findViewById(R.id.homeCache).performClick();
        idle();
        ListView list = activity.findViewById(R.id.cacheList);
        waitFor(() -> list != null && list.getAdapter() != null && list.getAdapter().getCount() >= 1
                && activity.findViewById(R.id.cacheLocationName) != null
                && ((TextView) activity.findViewById(R.id.cacheLocationName)).getText().toString()
                .contains("MusicCloudLiteTest")
                && activity.findViewById(R.id.cacheClear) != null
                && activity.findViewById(R.id.cacheClear).isEnabled(), 15_000);
        return list;
    }

    private static boolean retainedLegacyDialogShown() {
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        CharSequence title = dialog == null ? null : Shadows.shadowOf(dialog).getTitle();
        return dialog != null && dialog.isShowing() && title != null
                && "已保留旧版缓存文件".contentEquals(title);
    }

    private static String cacheRowMeta(ListView list) {
        View row = list.getAdapter().getView(0, null, list);
        TextView meta = row.findViewById(R.id.cacheRowMeta);
        return meta.getText().toString();
    }

    private static boolean hasPersistedPermission(Uri uri) {
        for (android.content.UriPermission permission : RuntimeEnvironment.getApplication().getContentResolver().getPersistedUriPermissions()) {
            if (permission.getUri().toString().equals(uri.toString()) && permission.isReadPermission() && permission.isWritePermission()) {
                return true;
            }
        }
        return false;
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
        fail("等待缓存位置界面状态超时");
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
