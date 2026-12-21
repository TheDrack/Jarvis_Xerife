package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;

/**
 * Full-screen calibration pattern: border, grid, centre cross, corner
 * markers, grey ramp, colour bars and focus text at several sizes.
 * The cyan inset is the Jarvis digital zoom/alignment preset, so the user
 * can see exactly what the preset does before saving it. Hardware
 * keystone/focus/zoom remain manufacturer controls; this pattern is the
 * reference to adjust them against.
 */
final class CalibrationView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    CalibrationView(Context ctx) {
        super(ctx);
        setFocusable(true);
        setBackgroundColor(Color.BLACK);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float zoom = State.projectorZoom(getContext());
        float ox = State.projectorOffsetX(getContext());
        float oy = State.projectorOffsetY(getContext());

        // Grey ramp (top) and colour bars (bottom): brightness/contrast/colour.
        for (int i = 0; i < 10; i++) {
            int g = Math.round(255f * i / 9f);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.rgb(g, g, g));
            canvas.drawRect(w * i / 10f, 0, w * (i + 1) / 10f, h * 0.08f, paint);
        }
        int[] colours = {Color.WHITE, Color.YELLOW, Color.CYAN, Color.GREEN,
                Color.MAGENTA, Color.RED, Color.BLUE, Color.BLACK};
        for (int i = 0; i < colours.length; i++) {
            paint.setColor(colours[i]);
            canvas.drawRect(w * i / (float) colours.length, h * 0.92f,
                    w * (i + 1) / (float) colours.length, h, paint);
        }

        // Grid every 10% + border + centre cross: alignment/keystone.
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2f);
        paint.setColor(Color.rgb(90, 90, 90));
        for (int i = 1; i < 10; i++) {
            canvas.drawLine(w * i / 10f, h * 0.08f, w * i / 10f, h * 0.92f, paint);
            canvas.drawLine(0, h * i / 10f, w, h * i / 10f, paint);
        }
        paint.setColor(Color.WHITE);
        paint.setStrokeWidth(4f);
        canvas.drawRect(2, h * 0.08f + 2, w - 2, h * 0.92f - 2, paint);
        canvas.drawLine(w / 2f - 60, h / 2f, w / 2f + 60, h / 2f, paint);
        canvas.drawLine(w / 2f, h / 2f - 60, w / 2f, h / 2f + 60, paint);
        canvas.drawCircle(w / 2f, h / 2f, Math.min(w, h) * 0.18f, paint);

        // Corner markers: trapezoid/keystone is visible when these skew.
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.rgb(0, 200, 255));
        float m = 26f, top = h * 0.08f, bottom = h * 0.92f;
        canvas.drawRect(0, top, m, top + m, paint);
        canvas.drawRect(w - m, top, w, top + m, paint);
        canvas.drawRect(0, bottom - m, m, bottom, paint);
        canvas.drawRect(w - m, bottom - m, w, bottom, paint);

        // Jarvis digital preset inset (cyan): zoom + alignment offset.
        float insetW = w * zoom, insetH = (bottom - top) * zoom;
        float left = (w - insetW) / 2f + ox;
        float insetTop = top + ((bottom - top) - insetH) / 2f + oy;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(3f);
        paint.setColor(Color.rgb(0, 255, 220));
        canvas.drawRect(left, insetTop, left + insetW, insetTop + insetH, paint);

        // Focus text: sharp at centre and corners when focus is right.
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.WHITE);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(42f);
        canvas.drawText("JARVIS  FOCO  1024x600", w / 2f, h * 0.30f, paint);
        paint.setTextSize(24f);
        canvas.drawText("alinhamento • keystone • zoom • brilho", w / 2f, h * 0.38f, paint);
        paint.setTextSize(16f);
        canvas.drawText("preset " + State.projectorPreset(getContext())
                        + "  zoom digital " + Math.round(zoom * 100) + "%"
                        + "  deslocamento " + Math.round(ox) + "," + Math.round(oy)
                        + "   •   Voltar sai do padrão",
                w / 2f, h * 0.68f, paint);
        paint.setTextSize(20f);
        paint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText("TL", 34, top + 24, paint);
        paint.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText("TR", w - 34, top + 24, paint);
        canvas.drawText("BR", w - 34, bottom - 10, paint);
        paint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText("BL", 34, bottom - 10, paint);
    }
}
