package org.musiccloud.lite;

import android.content.Context;
import android.content.res.ColorStateList;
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

/** 曲库 ListView 适配器，使用 ViewHolder 复用行视图。 */
final class SongAdapter extends BaseAdapter {
    interface Listener {
        void onCacheClicked(Song song);
    }

    static final int STATUS_NONE = 0;
    static final int STATUS_ACTIVE = 1;
    static final int STATUS_CACHED = 2;
    static final int STATUS_WAITING = 3;
    /** 仅有旧版低音质缓存：可继续播放，缓存按钮用于另存原声。 */
    static final int STATUS_LEGACY = 4;
    /** 已缓存，但所在 SD 卡/文件夹当前不可用；保留索引，恢复后可播放。 */
    static final int STATUS_UNAVAILABLE = 5;

    private final Context context;
    private final LayoutInflater inflater;
    private final ImageLoader images;
    private final Listener listener;
    private final int thumbnailPx;
    private final long owner;
    private boolean allowNetworkCovers;
    private final int colorOnSurface;
    private final int colorPrimary;
    private final int colorOnVariant;
    private final int colorError;
    private List<Song> songs = Collections.emptyList();
    private Map<Long, Integer> statuses = Collections.emptyMap();
    private long playingSongId = -1;

    SongAdapter(Context context, ImageLoader images, long owner, boolean allowNetworkCovers, Listener listener) {
        this.context = context;
        this.inflater = LayoutInflater.from(context);
        this.images = images;
        this.owner = owner;
        this.allowNetworkCovers = allowNetworkCovers;
        this.listener = listener;
        this.thumbnailPx = Math.round(56 * context.getResources().getDisplayMetrics().density);
        this.colorOnSurface = context.getColor(R.color.on_surface);
        this.colorPrimary = context.getColor(R.color.primary);
        this.colorOnVariant = context.getColor(R.color.on_variant);
        this.colorError = context.getColor(R.color.error);
    }

    void setData(List<Song> songs, Map<Long, Integer> statuses, long playingSongId) {
        this.songs = songs == null ? Collections.emptyList() : songs;
        this.statuses = statuses == null ? Collections.emptyMap() : statuses;
        this.playingSongId = playingSongId;
        notifyDataSetChanged();
    }

    void setAllowNetworkCovers(boolean allow) {
        if (this.allowNetworkCovers == allow) return;
        this.allowNetworkCovers = allow;
        notifyDataSetChanged();
    }

    @Override
    public int getCount() {
        return songs.size();
    }

    @Override
    public Song getItem(int position) {
        return songs.get(position);
    }

    @Override
    public long getItemId(int position) {
        return songs.get(position).id;
    }

    @Override
    public boolean hasStableIds() {
        return true;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        Holder holder;
        if (convertView == null) {
            convertView = inflater.inflate(R.layout.item_song, parent, false);
            holder = new Holder(convertView);
            convertView.setTag(holder);
        } else {
            holder = (Holder) convertView.getTag();
        }
        Song song = songs.get(position);
        holder.title.setText(song.title);
        holder.title.setTextColor(song.id == playingSongId ? colorPrimary : colorOnSurface);
        holder.subtitle.setText(song.subtitle());
        holder.duration.setText(song.durationMs > 0 ? Formats.clock(song.durationMs) : "");

        int status = statuses.getOrDefault(song.id, STATUS_NONE);
        holder.download.setVisibility(status == STATUS_NONE ? View.VISIBLE : View.GONE);
        holder.progress.setVisibility(status == STATUS_ACTIVE ? View.VISIBLE : View.GONE);
        boolean cachedIcon = status == STATUS_CACHED || status == STATUS_LEGACY || status == STATUS_UNAVAILABLE;
        holder.cached.setVisibility(cachedIcon ? View.VISIBLE : View.GONE);
        holder.cached.setImageTintList(ColorStateList.valueOf(status == STATUS_CACHED ? colorPrimary : colorOnVariant));
        holder.waiting.setVisibility(status == STATUS_WAITING ? View.VISIBLE : View.GONE);
        holder.legacyBadge.setVisibility(status == STATUS_LEGACY ? View.VISIBLE : View.GONE);

        String description;
        switch (status) {
            case STATUS_CACHED:
                description = context.getString(R.string.content_cache_cached_original);
                break;
            case STATUS_ACTIVE:
                description = context.getString(R.string.content_cache_active);
                break;
            case STATUS_WAITING:
                description = context.getString(R.string.content_cache_waiting);
                break;
            case STATUS_LEGACY:
                description = context.getString(R.string.content_cache_legacy);
                break;
            case STATUS_UNAVAILABLE:
                description = context.getString(R.string.content_cache_unavailable);
                break;
            default:
                description = context.getString(R.string.content_cache_action);
                break;
        }
        holder.cacheAction.setContentDescription(description + "：" + song.title);
        holder.cacheAction.setOnClickListener(view -> {
            if (listener != null) listener.onCacheClicked(song);
        });

        images.loadSong(owner, song.id, song.cover, holder.cover, holder.coverPlaceholder, thumbnailPx, allowNetworkCovers);
        return convertView;
    }

    private static final class Holder {
        final ImageView cover;
        final ImageView coverPlaceholder;
        final TextView title;
        final TextView subtitle;
        final TextView duration;
        final View cacheAction;
        final ImageButton download;
        final ProgressBar progress;
        final ImageView cached;
        final ImageView waiting;
        final TextView legacyBadge;

        Holder(View row) {
            cover = row.findViewById(R.id.songCover);
            coverPlaceholder = row.findViewById(R.id.songCoverPlaceholder);
            title = row.findViewById(R.id.songTitle);
            subtitle = row.findViewById(R.id.songSubtitle);
            duration = row.findViewById(R.id.songDuration);
            cacheAction = row.findViewById(R.id.songCacheAction);
            download = row.findViewById(R.id.songDownload);
            progress = row.findViewById(R.id.songProgress);
            cached = row.findViewById(R.id.songCached);
            waiting = row.findViewById(R.id.songWaiting);
            legacyBadge = row.findViewById(R.id.songLegacyBadge);
        }
    }
}
