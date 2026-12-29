package org.musiccloud.lite;

import android.content.Context;
import android.graphics.Typeface;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.TextView;

import java.util.Collections;
import java.util.List;

/** 歌词 ListView 适配器：仅当前行绿色加粗；仅当行号变化时才刷新高亮。 */
final class LyricAdapter extends BaseAdapter {
    private final Context context;
    private final LayoutInflater inflater;
    private final int colorActive;
    private final int colorNormal;
    private final Typeface medium;
    private List<Lyrics.Line> lines = Collections.emptyList();
    private int activeIndex = -1;

    LyricAdapter(Context context) {
        this.context = context;
        this.inflater = LayoutInflater.from(context);
        this.colorActive = context.getColor(R.color.primary);
        this.colorNormal = context.getColor(R.color.on_variant);
        this.medium = Typeface.create("sans-serif-medium", Typeface.BOLD);
    }

    void setLyrics(Lyrics lyrics) {
        this.lines = lyrics == null || lyrics.lines == null ? Collections.emptyList() : lyrics.lines;
        this.activeIndex = -1;
        notifyDataSetChanged();
    }

    int activeIndex() {
        return activeIndex;
    }

    /** 返回是否发生了高亮行变化。 */
    boolean setActiveIndex(int index) {
        if (index == activeIndex) return false;
        activeIndex = index;
        notifyDataSetChanged();
        return true;
    }

    @Override
    public int getCount() {
        return lines.size();
    }

    @Override
    public Lyrics.Line getItem(int position) {
        return lines.get(position);
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        TextView row;
        if (convertView instanceof TextView) {
            row = (TextView) convertView;
        } else {
            row = (TextView) inflater.inflate(R.layout.item_lyric, parent, false);
        }
        Lyrics.Line line = lines.get(position);
        row.setText(line.text);
        boolean active = position == activeIndex;
        row.setTextColor(active ? colorActive : colorNormal);
        row.setTypeface(active ? medium : Typeface.DEFAULT);
        row.setContentDescription(active ? context.getString(R.string.lyrics_current_line, line.text) : line.text);
        return row;
    }
}
