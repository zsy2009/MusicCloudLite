package org.musiccloud.lite;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Rect;
import android.util.DisplayMetrics;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

/**
 * 小屏播放页布局测量（Robolectric，API 28，非真机）：
 * 720×1280 物理屏，逻辑密度 320/360/400/420dpi；测量高度为扣除典型 24dp 状态栏 + 48dp 导航栏后的可用高度。
 * 断言：无 ScrollView；长标题/中英文/缓存标签/回退提示下，进度条、上一首、播放/暂停、下一首与底部两个 48dp 按钮
 * 均在首屏完整可见且互不重叠；媒体舞台按剩余高度收缩为正方形封面/歌词区域。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class PlayerSmallScreenLayoutTest {
    private static final String LONG_TITLE = "沿着海岸线一直走到信号消失的地方（现场版）Live at the Edge of Signal";
    private static final String LONG_ARTIST = "北岸、林间电台、远山、慢车";
    private static final String SOURCE_LINE = "本地 · 原声 · FLAC · 断网回退";
    private static final String STATUS_LINE = "网络不可用，已回退本地缓存（保留进度）。";

    @Test
    @Config(qualifiers = "w360dp-h640dp-320dpi")
    public void playerFitsAt320dpiWithLongTextsAndSystemBars() {
        assertPlayerLayout();
    }

    @Test
    @Config(qualifiers = "w320dp-h569dp-360dpi")
    public void playerFitsAt360dpiWithLongTextsAndSystemBars() {
        assertPlayerLayout();
    }

    @Test
    @Config(qualifiers = "w288dp-h512dp-400dpi")
    public void playerFitsAt400dpiWithLongTextsAndSystemBars() {
        assertPlayerLayout();
    }

    @Test
    @Config(qualifiers = "w274dp-h488dp-420dpi")
    public void playerFitsAt420dpiWithLongTextsAndSystemBars() {
        assertPlayerLayout();
    }

    private void assertPlayerLayout() {
        Context app = RuntimeEnvironment.getApplication();
        Resources resources = app.getResources();
        DisplayMetrics metrics = resources.getDisplayMetrics();
        int widthPx = metrics.widthPixels;
        int screenHeightDp = Math.round(metrics.heightPixels / metrics.density);
        int usableHeightPx = Math.round((screenHeightDp - 72) * metrics.density);
        float density = metrics.density;

        Context themed = new ContextThemeWrapper(app, R.style.LiteTheme);
        View root = LayoutInflater.from(themed).inflate(R.layout.view_player, null, false);
        assertNotNull(root);

        ((TextView) root.findViewById(R.id.playerTitle)).setText(LONG_TITLE);
        ((TextView) root.findViewById(R.id.playerArtist)).setText(LONG_ARTIST);
        TextView source = root.findViewById(R.id.playerSourceTag);
        source.setText(SOURCE_LINE);
        source.setVisibility(View.VISIBLE);
        TextView status = root.findViewById(R.id.playerStatus);
        status.setText(STATUS_LINE);
        status.setVisibility(View.VISIBLE);
        ((TextView) root.findViewById(R.id.playerQualityLabel)).setText("音质·偏好高品质");
        ((TextView) root.findViewById(R.id.playerCacheLabel)).setText("缓存·原声已缓存");
        ((TextView) root.findViewById(R.id.playerTrackIndex)).setText("8 / 1400");
        ((TextView) root.findViewById(R.id.playerPosition)).setText("3:45");
        ((TextView) root.findViewById(R.id.playerDuration)).setText("4:12");

        root.measure(View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(usableHeightPx, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, widthPx, usableHeightPx);

        assertFalse("播放页不应使用 ScrollView", containsScrollView(root));
        assertEquals("布局应严格适配可用高度", usableHeightPx, root.getMeasuredHeight());
        assertEquals(widthPx, root.getMeasuredWidth());

        View title = root.findViewById(R.id.playerTitle);
        View stage = root.findViewById(R.id.playerStage);
        View coverFrame = root.findViewById(R.id.playerCoverFrame);
        View lyricsContainer = root.findViewById(R.id.playerLyricsContainer);
        View seek = root.findViewById(R.id.playerSeek);
        View position = root.findViewById(R.id.playerPosition);
        View prev = root.findViewById(R.id.playerPrev);
        View toggle = root.findViewById(R.id.playerToggle);
        View next = root.findViewById(R.id.playerNext);
        View qualityRow = root.findViewById(R.id.playerQualityRow);
        View cacheRow = root.findViewById(R.id.playerCacheRow);
        View lyricsToggle = root.findViewById(R.id.playerLyricsToggle);
        View coverHint = root.findViewById(R.id.playerCoverHint);

        for (View view : new View[]{title, stage, coverFrame, seek, position, prev, toggle, next,
                qualityRow, cacheRow, lyricsToggle, coverHint, source, status}) {
            assertNotNull(view);
            assertEquals(View.VISIBLE, view.getVisibility());
        }
        assertEquals(View.GONE, lyricsContainer.getVisibility());

        Rect stageRect = rectIn(root, stage);
        Rect titleRect = rectIn(root, title);
        Rect coverRect = rectIn(root, coverFrame);
        Rect seekRect = rectIn(root, seek);
        Rect prevRect = rectIn(root, prev);
        Rect toggleRect = rectIn(root, toggle);
        Rect nextRect = rectIn(root, next);
        Rect qualityRect = rectIn(root, qualityRow);
        Rect cacheRect = rectIn(root, cacheRow);
        Rect sourceRect = rectIn(root, source);
        Rect statusRect = rectIn(root, status);
        Rect toggleLyricsRect = rectIn(root, lyricsToggle);

        // 核心按键：至少 48dp 触摸范围，完整位于首屏内。
        assertTrue("上一首触摸高度应 >= 48dp", prevRect.height() >= dp(resources, 48));
        assertTrue("下一首触摸高度应 >= 48dp", nextRect.height() >= dp(resources, 48));
        assertTrue("上一首触摸宽度应 >= 48dp", prevRect.width() >= dp(resources, 48));
        assertTrue("下一首触摸宽度应 >= 48dp", nextRect.width() >= dp(resources, 48));
        assertTrue("播放/暂停触摸尺寸应 >= 48dp", toggleRect.height() >= dp(resources, 48) && toggleRect.width() >= dp(resources, 48));
        assertTrue("音质按钮高度应 >= 48dp", qualityRect.height() >= dp(resources, 48));
        assertTrue("缓存按钮高度应 >= 48dp", cacheRect.height() >= dp(resources, 48));
        assertTrue("歌词切换按钮高度应 >= 48dp", toggleLyricsRect.height() >= dp(resources, 48));
        assertTrue("歌词切换按钮宽度应 >= 48dp", toggleLyricsRect.width() >= dp(resources, 48));

        for (Rect rect : new Rect[]{titleRect, stageRect, coverRect, seekRect, prevRect, toggleRect, nextRect,
                qualityRect, cacheRect, sourceRect, statusRect, toggleLyricsRect}) {
            assertInside("控件应完整位于首屏内：" + rect, rect, widthPx, usableHeightPx);
        }

        // 控制行、进度与底部按钮互不重叠，且在首屏预算内。
        assertFalse("上一首与播放重叠", Rect.intersects(prevRect, toggleRect));
        assertFalse("播放与下一首重叠", Rect.intersects(toggleRect, nextRect));
        assertFalse("上一首与下一首重叠", Rect.intersects(prevRect, nextRect));
        assertFalse("音质与缓存按钮重叠", Rect.intersects(qualityRect, cacheRect));
        assertTrue("播放键应位于进度条下方", toggleRect.top >= seekRect.bottom);
        assertTrue("底部按钮应位于播放键下方", qualityRect.top >= toggleRect.bottom && cacheRect.top >= toggleRect.bottom);
        assertTrue("进度条应位于媒体舞台下方", seekRect.top >= stageRect.bottom);
        assertTrue("标题应位于媒体舞台下方", titleRect.top >= stageRect.bottom);
        assertTrue("媒体舞台应保留可见高度", stageRect.height() >= dp(resources, 64));
        assertTrue("底部按钮距离屏幕底部应保留内边距", usableHeightPx - Math.max(qualityRect.bottom, cacheRect.bottom) >= dp(resources, 4));

        // 媒体区按剩余高度缩放：封面为正方形并居中，边长 = min(舞台宽, 舞台高)。
        int expectedSide = Math.min(stageRect.width(), stageRect.height());
        assertEquals("封面边长应由可用高度/宽度较小者决定", expectedSide, coverRect.width(), 1);
        assertEquals(expectedSide, coverRect.height(), 1);
        assertTrue("媒体舞台至少应能显示封面", coverRect.height() >= dp(resources, 64));

        // 长标题最多两行并省略；状态/来源各一行；不把控制键挤出首屏。
        TextView titleView = (TextView) title;
        assertTrue("标题最多两行", titleView.getLineCount() <= 2);
        assertTrue("标题高度不应超过两行预算", titleRect.height() <= dp(resources, 52));
        assertTrue("来源行单行并保留高度", sourceRect.height() > 0 && sourceRect.height() <= dp(resources, 22));
        assertTrue("状态行保留高度", statusRect.height() > 0 && statusRect.height() <= dp(resources, 22));

        // 在 420dpi 下仍应保留至少约 64dp 的媒体区域；记录实际尺寸便于报告。
        assertTrue("控制行整体应在首屏内", nextRect.bottom <= usableHeightPx);

        // 切到歌词时，歌词容器与封面共用同一舞台区域，下方核心控件位置不应变化。
        coverFrame.setVisibility(View.GONE);
        lyricsContainer.setVisibility(View.VISIBLE);
        root.measure(View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(usableHeightPx, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, widthPx, usableHeightPx);
        assertEquals("歌词容器应覆盖同一媒体舞台", stageRect, rectIn(root, lyricsContainer));
        assertEquals("切歌词后进度条位置不变", seekRect, rectIn(root, seek));
        assertEquals("切歌词后播放键位置不变", toggleRect, rectIn(root, toggle));
        assertInside("歌词容器应在首屏内", rectIn(root, lyricsContainer), widthPx, usableHeightPx);
    }

    private static int dp(Resources resources, float value) {
        return Math.round(value * resources.getDisplayMetrics().density);
    }

    private static Rect rectIn(View root, View view) {
        int left = 0;
        int top = 0;
        View current = view;
        while (current != null && current != root) {
            left += current.getLeft();
            top += current.getTop();
            if (!(current.getParent() instanceof View)) break;
            current = (View) current.getParent();
        }
        return new Rect(left, top, left + view.getWidth(), top + view.getHeight());
    }

    private static boolean containsScrollView(View view) {
        if (view instanceof ScrollView) return true;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (containsScrollView(group.getChildAt(i))) return true;
            }
        }
        return false;
    }

    private static void assertInside(String message, Rect rect, int width, int height) {
        assertTrue(message + " [left=" + rect.left + ",top=" + rect.top + ",right=" + rect.right + ",bottom=" + rect.bottom
                + ",screen=" + width + "x" + height + "]", rect.left >= 0 && rect.top >= 0
                && rect.right <= width && rect.bottom <= height && rect.width() > 0 && rect.height() > 0);
    }
}
