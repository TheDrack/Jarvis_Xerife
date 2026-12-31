package com.thedrackjesus.jarvisremotehid;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * Simbolos universais desenhados em canvas, sem depender de
 * fonte ou emoji: Power (circulo aberto com traco vertical no
 * topo) e sleep (lua crescente). O caractere anterior nao
 * renderizava no Redmi 12 do Comandante.
 */
final class CornerIconDrawable extends Drawable {
    static final int POWER = 0;
    static final int SLEEP = 1;

    private final int kind;
    private final int intrinsicSize;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private int color = Color.WHITE;
    private int alpha = 255;

    CornerIconDrawable(int kind, int intrinsicSize) {
        this.kind = kind;
        this.intrinsicSize = Math.max(1, intrinsicSize);
    }

    void setColor(int color) {
        this.color = color;
        invalidateSelf();
    }

    @Override public int getIntrinsicWidth() {
        return intrinsicSize;
    }

    @Override public int getIntrinsicHeight() {
        return intrinsicSize;
    }

    @Override public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        float size = Math.min(bounds.width(), bounds.height());
        if (size <= 0) return;
        float left = bounds.left + (bounds.width() - size) / 2f;
        float top = bounds.top + (bounds.height() - size) / 2f;

        paint.reset();
        paint.setAntiAlias(true);
        paint.setColor(color);
        paint.setAlpha(alpha);
        if (kind == POWER) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(size * CornerIconGeometry.POWER_STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            RectF arc = new RectF(
                    left + size * CornerIconGeometry.POWER_ARC_LEFT,
                    top + size * CornerIconGeometry.POWER_ARC_TOP,
                    left + size * CornerIconGeometry.POWER_ARC_RIGHT,
                    top + size * CornerIconGeometry.POWER_ARC_BOTTOM);
            canvas.drawArc(arc,
                    CornerIconGeometry.POWER_ARC_START_DEGREES,
                    CornerIconGeometry.POWER_ARC_SWEEP_DEGREES,
                    false, paint);
            float stemX = left + size * CornerIconGeometry.POWER_STEM_X;
            canvas.drawLine(stemX,
                    top + size * CornerIconGeometry.POWER_STEM_TOP,
                    stemX,
                    top + size * CornerIconGeometry.POWER_STEM_BOTTOM,
                    paint);
        } else {
            paint.setStyle(Paint.Style.FILL);
            path.reset();
            path.moveTo(left + size * CornerIconGeometry.SLEEP_START_X,
                    top + size * CornerIconGeometry.SLEEP_START_Y);
            for (float[] c : CornerIconGeometry.SLEEP_CUBICS) {
                path.cubicTo(left + size * c[0], top + size * c[1],
                        left + size * c[2], top + size * c[3],
                        left + size * c[4], top + size * c[5]);
            }
            path.close();
            canvas.drawPath(path, paint);
        }
    }

    @Override public void setAlpha(int alpha) {
        this.alpha = Math.max(0, Math.min(255, alpha));
        invalidateSelf();
    }

    @Override public void setColorFilter(ColorFilter colorFilter) {
        paint.setColorFilter(colorFilter);
        invalidateSelf();
    }

    @Override public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
