package org.musiccloud.lite;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 同一进程内的下载状态通知；UI 与下载服务不通过广播或额外进程通信。
 * 结构/状态变化（入队、完成、失败、等待、清空）发 TYPE_CHANGED 触发一次完整刷新；
 * 传输中的字节进度发 TYPE_PROGRESS，UI 只就地更新任务行，不做文件/provider 扫描。
 */
final class DownloadEvents {
    static final int TYPE_CHANGED = 0;
    static final int TYPE_PROGRESS = 1;
    /** 服务异步清空完成：结果通过 lastClearResult() 读取，随后还会发 TYPE_CHANGED 触发刷新。 */
    static final int TYPE_CLEAR_RESULT = 2;

    interface Listener {
        void onDownloadEvent(int type, CacheEntry progress);
    }

    /** 服务清空结果：失败条目数、归属无法核实以及因旧版缺摘要而保留的文件名。 */
    static final class ClearResult {
        final long owner;
        final boolean allOk;
        final boolean ownershipUnverified;
        final int failedCount;
        final List<String> legacyRetainedFiles;

        ClearResult(boolean allOk, boolean ownershipUnverified, int failedCount,
                    List<String> legacyRetainedFiles) {
            this(0, allOk, ownershipUnverified, failedCount, legacyRetainedFiles);
        }

        ClearResult(long owner, boolean allOk, boolean ownershipUnverified, int failedCount,
                    List<String> legacyRetainedFiles) {
            this.owner = owner;
            this.allOk = allOk;
            this.ownershipUnverified = ownershipUnverified;
            this.failedCount = Math.max(0, failedCount);
            this.legacyRetainedFiles = legacyRetainedFiles == null
                    ? new ArrayList<>() : new ArrayList<>(legacyRetainedFiles);
        }
    }

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile ClearResult lastClearResult;
    /** 尚未被活动界面消费的服务清空结果：Activity 退后台/重建后仍可补发保留名单。 */
    private static ClearResult pendingClearResult;

    private DownloadEvents() { }

    static void register(Listener listener) {
        if (listener != null) LISTENERS.addIfAbsent(listener);
    }

    static void unregister(Listener listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    static void notifyChanged() {
        dispatch(TYPE_CHANGED, null);
    }

    static void notifyProgress(CacheEntry progress) {
        if (progress != null) dispatch(TYPE_PROGRESS, progress);
    }

    static void notifyClearResult(ClearResult result) {
        if (result == null) return;
        synchronized (DownloadEvents.class) {
            lastClearResult = result;
            pendingClearResult = result;
        }
        dispatch(TYPE_CLEAR_RESULT, null);
    }

    static ClearResult lastClearResult() {
        return lastClearResult;
    }

    /** 仅当结果属于当前账号时返回待消费结果。 */
    static ClearResult pendingClearResult(long owner) {
        if (owner <= 0) return null;
        synchronized (DownloadEvents.class) {
            return pendingClearResult != null && pendingClearResult.owner == owner
                    ? pendingClearResult : null;
        }
    }

    static void acknowledgeClearResult(ClearResult result) {
        if (result == null) return;
        synchronized (DownloadEvents.class) {
            if (pendingClearResult == result) pendingClearResult = null;
        }
    }

    /** 仅测试使用：隔离不同测试类之间的服务清空结果。 */
    static void resetForTests() {
        synchronized (DownloadEvents.class) {
            lastClearResult = null;
            pendingClearResult = null;
        }
    }

    private static void dispatch(int type, CacheEntry progress) {
        for (Listener listener : LISTENERS) {
            try {
                listener.onDownloadEvent(type, progress);
            } catch (RuntimeException ignored) {
                // 单个界面回调失败不应中断下载服务。
            }
        }
    }
}
