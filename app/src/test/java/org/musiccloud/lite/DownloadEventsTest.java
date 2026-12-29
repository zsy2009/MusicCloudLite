package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * 下载通知类型回归：传输字节进度使用 TYPE_PROGRESS（仅内存副本），
 * 结构/状态变化使用 TYPE_CHANGED；进度事件不应混入需要全量刷新的“变化”通知。
 */
public class DownloadEventsTest {
    private DownloadEvents.Listener listener;

    @After
    public void tearDown() {
        if (listener != null) DownloadEvents.unregister(listener);
    }

    @Test
    public void progressEventCarriesMemoryCopyAndIsTypedProgressOnly() {
        List<Integer> types = new ArrayList<>();
        List<CacheEntry> payloads = new ArrayList<>();
        listener = (type, progress) -> {
            types.add(type);
            payloads.add(progress);
        };
        DownloadEvents.register(listener);

        CacheEntry running = new CacheEntry(9, 42, 101, "晨雾", "林间电台", "清晨", "/covers/cover_101.png",
                2_000, "original", "original", CacheEntry.RUNNING, 0, 0, "", "audio/wav", "",
                1, 2, "tree:content://documents/tree/x", "content://documents/tree/x/document/a.part");
        CacheEntry progress = running.withProgress(2_048, 4_096, "original");
        DownloadEvents.notifyProgress(progress);

        assertEquals("进度通知只应派发一次", 1, types.size());
        assertEquals(Integer.valueOf(DownloadEvents.TYPE_PROGRESS), types.get(0));
        CacheEntry delivered = payloads.get(0);
        assertEquals(9, delivered.id);
        assertEquals(42, delivered.owner);
        assertEquals(101, delivered.songId);
        assertEquals(CacheEntry.RUNNING, delivered.state);
        assertEquals(2_048, delivered.bytes);
        assertEquals(4_096, delivered.total);
        assertEquals("original", delivered.actualQuality);
        assertEquals("audio/wav", delivered.mime);
        assertEquals("tree:content://documents/tree/x", delivered.location);
        assertEquals("content://documents/tree/x/document/a.part", delivered.partialPath);
        assertEquals(50, delivered.percent());
        assertEquals("进度副本不得改变原对象", 0, running.bytes);
        assertEquals("进度副本不得改变原对象", 0, running.total);
        assertTrue("进度副本不写入最终路径", delivered.path.isEmpty());
    }

    @Test
    public void changedEventIsTypedChangedAndUnregisterStopsDelivery() {
        List<Integer> types = new ArrayList<>();
        List<CacheEntry> payloads = new ArrayList<>();
        listener = (type, progress) -> {
            types.add(type);
            payloads.add(progress);
        };
        DownloadEvents.register(listener);

        DownloadEvents.notifyChanged();
        assertEquals(1, types.size());
        assertEquals(Integer.valueOf(DownloadEvents.TYPE_CHANGED), types.get(0));
        assertNull("结构变化通知不携带进度副本", payloads.get(0));

        DownloadEvents.unregister(listener);
        listener = null;
        DownloadEvents.notifyChanged();
        DownloadEvents.notifyProgress(new CacheEntry(1, 42, 101, "t", "a", "", "", 0,
                "original", "original", CacheEntry.RUNNING, 1, 2, "", "", "", 0, 0, CacheLocation.INTERNAL, ""));
        assertEquals("注销后不应再收到通知", 1, types.size());
    }

    @Test
    public void clearResultEventCarriesRetainedLegacyNamesAndIsTypedSeparately() {
        List<Integer> types = new ArrayList<>();
        List<CacheEntry> payloads = new ArrayList<>();
        listener = (type, progress) -> {
            types.add(type);
            payloads.add(progress);
        };
        DownloadEvents.register(listener);

        List<String> names = new ArrayList<>();
        names.add("MCLite_42_101_original.wav");
        DownloadEvents.ClearResult result = new DownloadEvents.ClearResult(42, true, true, 0, names);
        names.add("mutated-after-publish");
        DownloadEvents.notifyClearResult(result);

        assertEquals(1, types.size());
        assertEquals(Integer.valueOf(DownloadEvents.TYPE_CLEAR_RESULT), types.get(0));
        assertNull("清空结果事件不携带进度副本", payloads.get(0));
        DownloadEvents.ClearResult delivered = DownloadEvents.lastClearResult();
        assertTrue(delivered.allOk);
        assertTrue(delivered.ownershipUnverified);
        assertEquals(0, delivered.failedCount);
        assertEquals("保留文件列表应复制发布", 1, delivered.legacyRetainedFiles.size());
        assertEquals("MCLite_42_101_original.wav", delivered.legacyRetainedFiles.get(0));
        assertNotNull("没有活动界面消费时保留结果供恢复后补发", DownloadEvents.pendingClearResult(42));
        assertNull("其它账号不得消费该结果", DownloadEvents.pendingClearResult(7));
        DownloadEvents.acknowledgeClearResult(delivered);
        assertNull("确认消费后不再重复提示", DownloadEvents.pendingClearResult(42));
    }
}
