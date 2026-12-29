package org.musiccloud.lite;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/** 离线缓存清单适配器：展示来源位置、原声/旧缓存、等待原因、离线歌词与封面保存情况。 */
final class CacheAdapter extends BaseAdapter {
    interface Listener {
        void onDeleteClicked(CacheEntry entry);
    }

    static final class RowInfo {
        final String locationText;
        final boolean lyricsSaved;
        final boolean coverSaved;
        final boolean available;
        final String unavailableReason;

        RowInfo(String locationText, boolean lyricsSaved, boolean coverSaved,
                boolean available, String unavailableReason) {
            this.locationText = locationText == null ? "" : locationText;
            this.lyricsSaved = lyricsSaved;
            this.coverSaved = coverSaved;
            this.available = available;
            this.unavailableReason = unavailableReason == null ? "" : unavailableReason;
        }
    }

    private final Context context;
    private final LayoutInflater inflater;
    private final ImageLoader images;
    private final Listener listener;
    private final int thumbnailPx;
    private List<CacheEntry> entries = Collections.emptyList();
    private Map<Long, RowInfo> rowInfos = Collections.emptyMap();
    private boolean allowNetworkCovers = true;

    CacheAdapter(Context context, ImageLoader images, Listener listener) {
        this.context = context;
        this.inflater = LayoutInflater.from(context);
        this.images = images;
        this.listener = listener;
        this.thumbnailPx = Math.round(56 * context.getResources().getDisplayMetrics().density);
    }

    void setData(List<CacheEntry> entries, Map<Long, RowInfo> rowInfos) {
        this.entries = entries == null ? Collections.emptyList() : entries;
        this.rowInfos = rowInfos == null ? Collections.emptyMap() : rowInfos;
        notifyDataSetChanged();
    }

    void setAllowNetworkCovers(boolean allow) {
        if (this.allowNetworkCovers == allow) return;
        this.allowNetworkCovers = allow;
        notifyDataSetChanged();
    }

    @Override
    public int getCount() {
        return entries.size();
    }

    @Override
    public CacheEntry getItem(int position) {
        return entries.get(position);
    }

    @Override
    public long getItemId(int position) {
        return entries.get(position).id;
    }

    @Override
    public boolean hasStableIds() {
        return true;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        Holder holder;
        if (convertView == null) {
            convertView = inflater.inflate(R.layout.item_cache, parent, false);
            holder = new Holder(convertView);
            convertView.setTag(holder);
        } else {
            holder = (Holder) convertView.getTag();
        }
        CacheEntry entry = entries.get(position);
        RowInfo info = rowInfos.get(entry.id);
        if (info == null) {
            info = new RowInfo(CacheLocation.shortLabel(context, entry.location),
                    OfflineAssets.hasLyricsFile(context, entry.owner, entry.songId),
                    OfflineAssets.hasCoverFile(context, entry.owner, entry.songId), true, "");
        }
        holder.title.setText(entry.title.isEmpty() ? context.getString(R.string.unknown_title) : entry.title);
        holder.title.setTextColor(context.getColor(R.color.on_surface));
        holder.progress.setVisibility(View.GONE);
        holder.error.setVisibility(View.GONE);
        holder.error.setText("");
        boolean deleteVisible = entry.deletable();
        holder.delete.setVisibility(deleteVisible ? View.VISIBLE : View.INVISIBLE);
        holder.delete.setEnabled(deleteVisible);
        holder.delete.setContentDescription(context.getString(R.string.content_delete_cache) + "：" + entry.title);
        holder.delete.setOnClickListener(view -> {
            if (listener != null) listener.onDeleteClicked(entry);
        });

        String artist = entry.artist.isEmpty() ? context.getString(R.string.unknown_artist) : entry.artist;
        String qualityTag;
        if (entry.done()) {
            qualityTag = entry.isOriginalCache()
                    ? context.getString(R.string.cache_quality_original)
                    : context.getString(R.string.cache_quality_legacy, AudioQuality.shortLabel(entry.actualQuality));
        } else {
            qualityTag = context.getString(R.string.cache_quality_original);
        }
        String location = info.locationText.isEmpty()
                ? CacheLocation.shortLabel(context, entry.location) : info.locationText;

        if (entry.done()) {
            if (!info.available) {
                holder.meta.setText(artist + " · " + qualityTag + " · " + Formats.bytes(entry.bytes)
                        + "\n" + location + " · " + context.getString(R.string.cache_location_unavailable_short, info.unavailableReason));
            } else {
                String lyrics = info.lyricsSaved
                        ? context.getString(R.string.cache_asset_lyrics_saved)
                        : context.getString(R.string.cache_asset_lyrics_missing);
                String cover = info.coverSaved
                        ? context.getString(R.string.cache_asset_cover_saved)
                        : context.getString(R.string.cache_asset_cover_missing);
                holder.meta.setText(artist + " · " + qualityTag + " · " + Formats.bytes(entry.bytes)
                        + "\n" + location + " · " + lyrics + " · " + cover);
            }
        } else if (entry.state == CacheEntry.RUNNING) {
            int percent = entry.percent();
            if (percent >= 0) {
                holder.meta.setText(artist + " · " + context.getString(R.string.cache_state_running, percent)
                        + " · " + Formats.bytes(entry.bytes) + " / " + Formats.bytes(entry.total)
                        + "\n" + location + " · " + qualityTag);
                holder.progress.setIndeterminate(false);
                holder.progress.setProgress(percent);
                holder.progress.setVisibility(View.VISIBLE);
            } else {
                holder.meta.setText(artist + " · " + context.getString(R.string.cache_state_running_unknown)
                        + "\n" + location + " · " + qualityTag);
                holder.progress.setVisibility(View.GONE);
            }
        } else if (entry.state == CacheEntry.QUEUED) {
            holder.meta.setText(artist + " · " + context.getString(R.string.cache_state_queued)
                    + "\n" + location + " · " + qualityTag);
        } else if (entry.state == CacheEntry.WAITING_WIFI) {
            holder.meta.setText(artist + " · " + context.getString(R.string.cache_state_waiting_wifi)
                    + "\n" + location + " · " + context.getString(R.string.cache_waiting_wifi_hint));
        } else if (entry.state == CacheEntry.WAITING_STORAGE) {
            String reason = entry.error.isEmpty() ? context.getString(R.string.location_reason_provider) : entry.error;
            holder.meta.setText(artist + " · " + context.getString(R.string.cache_state_waiting_storage)
                    + "\n" + location + " · " + reason);
        } else {
            holder.meta.setText(artist + " · " + context.getString(R.string.cache_state_failed_short)
                    + "\n" + location);
            holder.error.setText(entry.error.isEmpty() ? context.getString(R.string.player_cache_failed) : entry.error);
            holder.error.setVisibility(View.VISIBLE);
        }

        images.loadSong(entry.owner, entry.songId, entry.cover, holder.cover, holder.coverPlaceholder,
                thumbnailPx, allowNetworkCovers);
        return convertView;
    }

    private static final class Holder {
        final ImageView cover;
        final ImageView coverPlaceholder;
        final TextView title;
        final TextView meta;
        final ProgressBar progress;
        final TextView error;
        final ImageButton delete;

        Holder(View row) {
            cover = row.findViewById(R.id.cacheCover);
            coverPlaceholder = row.findViewById(R.id.cacheCoverPlaceholder);
            title = row.findViewById(R.id.cacheRowTitle);
            meta = row.findViewById(R.id.cacheRowMeta);
            progress = row.findViewById(R.id.cacheRowProgress);
            error = row.findViewById(R.id.cacheRowError);
            delete = row.findViewById(R.id.cacheRowDelete);
        }
    }
}
