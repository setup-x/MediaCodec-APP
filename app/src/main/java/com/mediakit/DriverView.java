package com.mediakit;

import android.content.Context;
import android.graphics.Canvas;
import android.util.AttributeSet;
import android.view.View;

/**
 * 自绘驱动 View：onDraw 时回调 onUiDraw()，返回 true 则 500ms 后再 invalidate，
 * 持续产生绘制信号。同步模式下用作 requestFrame 的触发源。
 */
public class DriverView extends View {
    public UiNotify notifyCallback = null;

    public interface UiNotify {
        boolean onUiDraw();
    }

    public DriverView(Context context) { super(context); }
    public DriverView(Context context, AttributeSet attrs) { super(context, attrs); }
    public DriverView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        UiNotify n = notifyCallback;
        if (n != null ? n.onUiDraw() : true) {
            postDelayed(new Runnable() {
                @Override public void run() { DriverView.this.invalidate(); }
            }, 500);
        }
    }
}
