package com.narecord.studio;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/** A deliberately quiet meter: it gives useful input feedback without becoming a second record button. */
public final class AudioMeterView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float level = 0f;
    private float displayed = 0f;

    public AudioMeterView(Context context) {
        super(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    public void setLevel(float value) {
        level = Math.max(0f, Math.min(1f, value));
        displayed = displayed * 0.70f + level * 0.30f;
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float h = getHeight();
        float w = getWidth();
        float barH = Math.max(10f, h * 0.16f);
        float gap = barH * 0.42f;
        float top = (h - (barH * 4 + gap * 3)) / 2f;
        for (int i = 0; i < 4; i++) {
            float threshold = (i + 1) / 4f;
            boolean on = displayed > (threshold - 0.13f);
            paint.setColor(on ? (i >= 3 ? Color.rgb(244, 104, 112) : Color.rgb(110, 76, 255))
                    : Color.rgb(231, 229, 241));
            canvas.drawRoundRect(new RectF(0, top + i * (barH + gap), w, top + i * (barH + gap) + barH),
                    barH / 2f, barH / 2f, paint);
        }
    }
}
