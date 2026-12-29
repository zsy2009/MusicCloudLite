package org.musiccloud.lite;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.FrameLayout;

/**
 * 在播放页剩余高度/宽度中取较小边作为正方形边长，使封面/歌词区域随小屏可用高度缩放。
 * 仅用于 view_player 的封面舞台，不参与复杂绘制。
 */
public final class SquareFrameLayout extends FrameLayout {
    public SquareFrameLayout(Context context) {
        super(context);
    }

    public SquareFrameLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public SquareFrameLayout(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int height = MeasureSpec.getSize(heightMeasureSpec);
        int widthMode = MeasureSpec.getMode(widthMeasureSpec);
        int heightMode = MeasureSpec.getMode(heightMeasureSpec);
        int side;
        if (widthMode == MeasureSpec.UNSPECIFIED && heightMode == MeasureSpec.UNSPECIFIED) {
            side = Math.round(240 * getResources().getDisplayMetrics().density);
        } else if (widthMode == MeasureSpec.UNSPECIFIED) {
            side = height;
        } else if (heightMode == MeasureSpec.UNSPECIFIED) {
            side = width;
        } else {
            side = Math.min(width, height);
        }
        side = Math.max(0, side);
        int exact = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY);
        super.onMeasure(exact, exact);
        setMeasuredDimension(side, side);
    }
}
