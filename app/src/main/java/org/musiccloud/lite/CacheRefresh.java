package org.musiccloud.lite;

import android.content.Context;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 缓存页一次完整刷新/对账使用的单次扫描：
 *  - 从索引读取（数据库短查询）后，目录授权/树根探测按位置复用（CacheFiles.Probe）；
 *  - 每条 DONE 文件只 inspect 一次，不再先 pruneMissing 再全量 inspect 造成两段重复查询；
 *  - 文件检查在 DownloadStore 对象锁外进行，确认缺失后才在短锁内删除索引行。
 * 调用方应在后台线程执行。
 */
final class CacheRefresh {
    private CacheRefresh() { }

    static final class Snapshot {
        final long owner;
        final List<CacheEntry> entries;
        final Map<Long, CacheFiles.EntryState> fileStates;
        final CacheFiles.Probe probe;
        final Map<Long, DownloadStore.AssetState> assetStates;
        final List<CacheEntry> pruned;

        Snapshot(long owner, List<CacheEntry> entries, Map<Long, CacheFiles.EntryState> fileStates,
                 CacheFiles.Probe probe, Map<Long, DownloadStore.AssetState> assetStates,
                 List<CacheEntry> pruned) {
            this.owner = owner;
            this.entries = entries;
            this.fileStates = fileStates;
            this.probe = probe;
            this.assetStates = assetStates;
            this.pruned = pruned;
        }
    }

    static Snapshot load(Context context, long owner) {
        DownloadStore store = DownloadStore.get(context);
        List<CacheEntry> rows = store.entries(owner);
        CacheFiles.Probe probe = new CacheFiles.Probe(context, owner);
        Map<Long, CacheFiles.EntryState> fileStates = new HashMap<>();
        List<CacheEntry> missing = new ArrayList<>();
        for (CacheEntry entry : rows) {
            if (!entry.done()) continue;
            CacheFiles.EntryState state = probe.inspect(entry);
            fileStates.put(entry.id, state);
            if (state.status == CacheFiles.EntryStatus.MISSING) missing.add(entry);
        }
        List<CacheEntry> pruned = Collections.emptyList();
        List<CacheEntry> entries = rows;
        if (!missing.isEmpty()) {
            pruned = store.removeConfirmedMissing(owner, missing);
            if (!pruned.isEmpty()) {
                Set<Long> removedIds = new HashSet<>();
                for (CacheEntry entry : pruned) removedIds.add(entry.id);
                List<CacheEntry> remaining = new ArrayList<>();
                for (CacheEntry entry : rows) {
                    if (!removedIds.contains(entry.id)) remaining.add(entry);
                }
                entries = remaining;
            }
        }
        Map<Long, DownloadStore.AssetState> assetStates;
        try {
            assetStates = store.assetStates(owner);
        } catch (RuntimeException failure) {
            assetStates = Collections.emptyMap();
        }
        return new Snapshot(owner, entries, fileStates, probe, assetStates, pruned);
    }
}
