package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/**
 * Laser-pointer cursor overlay (v4.14 prototype): a classic mouse
 * arrow drawn over any app, moved from the phone page at
 * /laser (gyroscope) via authenticated LAN endpoints. The window is
 * NOT_TOUCHABLE and NOT_FOCUSABLE, so it never steals input from the
 * video/app underneath; hiding it is the rollback. Position is stored
 * normalized (0..1) so the phone page does not need the resolution.
 */
final class LaserCursor {
    // v4.37: pointer leaves the screen when unused. The overlay
    // auto-hides after 4s without move/click/scroll activity and
    // reappears on the next move/show/flash, position preserved.
    // This covers the Wi-Fi fallback and the web laser even if the
    // phone app dies; HID itself is never disconnected for this.
    static final long AUTO_HIDE_MS = 4000;
    private static final int SIZE = 64;
    // The arrow tip inside the overlay window. Window position is the
    // click coordinate minus this offset, so the visible tip is exact.
    private static final int TIP_X = 6;
    private static final int TIP_Y = 6;
    private static View view;
    private static WindowManager.LayoutParams params;
    private static final LaserMotion motion = new LaserMotion();
    private static int screenW = 1024;
    private static int screenH = 600;
    private static long lastMoveTs;
    private static boolean frameScheduled;
    private static int frameGeneration;
    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static Context appContext;
    private static final Runnable autoHide = new Runnable() {
        @Override public void run() {
            Context ctx = appContext;
            if (ctx != null && isShowing()) {
                hide(ctx);
                State.log(ctx, "laser_auto_hide idle_ms=" + AUTO_HIDE_MS);
            }
        }
    };

    private LaserCursor() {}

    /** Pointer activity: reset the 4s auto-hide countdown. */
    static void touch(Context ctx) {
        if (ctx != null) appContext = ctx.getApplicationContext();
        handler.removeCallbacks(autoHide);
        handler.postDelayed(autoHide, AUTO_HIDE_MS);
    }

    static synchronized boolean isShowing() {
        return view != null;
    }

    // x()/y() are the position actually displayed (and clicked).
    static double x() { return motion.displayX(); }
    static double y() { return motion.displayY(); }
    static double targetX() { return motion.targetX(); }
    static double targetY() { return motion.targetY(); }
    static synchronized int pixelX() {
        return (int) Math.round(motion.displayX() * (screenW - 1));
    }
    static synchronized int pixelY() {
        return (int) Math.round(motion.displayY() * (screenH - 1));
    }
    static synchronized long lastMoveTs() { return lastMoveTs; }

    static boolean show(final Context ctx) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final boolean[] result = new boolean[1];
            final java.util.concurrent.CountDownLatch done =
                    new java.util.concurrent.CountDownLatch(1);
            handler.post(new Runnable() {
                @Override public void run() {
                    result[0] = show(ctx);
                    done.countDown();
                }
            });
            try { done.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (Exception ignored) {}
            return result[0];
        }
        return showOnMain(ctx);
    }

    private static synchronized boolean showOnMain(Context ctx) {
        if (view != null) { touch(ctx); return true; }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && !Settings.canDrawOverlays(ctx)) {
            return false;
        }
        try {
            WindowManager wm = (WindowManager)
                    ctx.getSystemService(Context.WINDOW_SERVICE);
            DisplayMetrics dm = new DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            if (dm.widthPixels > 0) screenW = dm.widthPixels;
            if (dm.heightPixels > 0) screenH = dm.heightPixels;
            CursorView cursor = new CursorView(ctx);
            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            params = new WindowManager.LayoutParams(
                    SIZE, SIZE, type,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.START;
            placeLocked(cursor);
            wm.addView(cursor, params);
            view = cursor;
            scheduleFrameLocked(ctx);
            touch(ctx);
            State.log(ctx, "laser_show " + screenW + "x" + screenH);
            return true;
        } catch (Exception e) {
            State.log(ctx, "laser_show_failed " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
            view = null;
            params = null;
            return false;
        }
    }

    static void hide(final Context ctx) {
        handler.removeCallbacks(autoHide);
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post(new Runnable() {
                @Override public void run() { hide(ctx); }
            });
            return;
        }
        synchronized (LaserCursor.class) {
            frameScheduled = false;
            frameGeneration++;
            if (view != null) {
                try {
                    WindowManager wm = (WindowManager)
                            ctx.getSystemService(Context.WINDOW_SERVICE);
                    wm.removeView(view);
                } catch (Exception ignored) {
                }
                view = null;
                params = null;
            }
        }
    }

    /** Move to normalized coordinates; auto-shows when overlay is allowed. */
    static boolean move(Context ctx, double nx, double ny) {
        return move(ctx, nx, ny, 55.0);
    }

    /**
     * Latest packet wins. It only replaces the interpolation target;
     * Choreographer moves the visible arrow on display frames, so a
     * 30-60 Hz packet stream no longer becomes a staircase.
     */
    static boolean move(final Context ctx, double nx, double ny, double smooth) {
        touch(ctx);
        motion.setTarget(nx, ny, smooth, System.nanoTime());
        synchronized (LaserCursor.class) {
            lastMoveTs = System.currentTimeMillis();
        }
        if (!isShowing()) return show(ctx);
        handler.post(new Runnable() {
            @Override public void run() {
                synchronized (LaserCursor.class) {
                    scheduleFrameLocked(ctx);
                }
            }
        });
        return true;
    }

    private static void scheduleFrameLocked(final Context ctx) {
        if (view == null || frameScheduled) return;
        frameScheduled = true;
        final int generation = frameGeneration;
        Choreographer.getInstance().postFrameCallback(
                new Choreographer.FrameCallback() {
                    @Override public void doFrame(long frameTimeNanos) {
                        boolean again;
                        synchronized (LaserCursor.class) {
                            if (generation != frameGeneration) return;
                            frameScheduled = false;
                            if (view == null || params == null) return;
                            again = motion.step(frameTimeNanos);
                            placeLocked(view);
                            try {
                                WindowManager wm = (WindowManager) ctx
                                        .getSystemService(Context.WINDOW_SERVICE);
                                wm.updateViewLayout(view, params);
                            } catch (Exception ignored) {
                            }
                            if (again) scheduleFrameLocked(ctx);
                        }
                    }
                });
    }

    /**
     * WindowManager positions are integers. Keep the fractional part
     * as view translation so slow movement is subpixel-smooth instead
     * of waiting for a whole-pixel jump.
     */
    private static void placeLocked(View cursor) {
        double px = motion.displayX() * (screenW - 1) - TIP_X;
        double py = motion.displayY() * (screenH - 1) - TIP_Y;
        params.x = (int) Math.floor(px);
        params.y = (int) Math.floor(py);
        cursor.setTranslationX((float) (px - params.x));
        cursor.setTranslationY((float) (py - params.y));
    }

    /** Brief ring flash so the user sees where the click landed.
     *  A click is pointer activity: reappear if auto-hidden and
     *  restart the idle countdown. */
    static void flash(final Context ctx) {
        touch(ctx);
        if (!isShowing()) show(ctx);
        handler.post(new Runnable() {
            @Override public void run() {
                synchronized (LaserCursor.class) {
                    if (view instanceof CursorView) {
                        ((CursorView) view).flash();
                    }
                }
            }
        });
    }

    private static double clamp(double v) {
        if (Double.isNaN(v)) return 0.5;
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static final class CursorView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private long flashUntil;

        CursorView(Context ctx) {
            super(ctx);
        }

        void flash() {
            flashUntil = System.currentTimeMillis() + 350L;
            invalidate();
            postDelayed(new Runnable() {
                @Override public void run() { invalidate(); }
            }, 380L);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            boolean flashing = System.currentTimeMillis() < flashUntil;
            // Classic mouse arrow. Its tip is TIP_X/TIP_Y, which the
            // window placement subtracts from the click coordinate.
            Path arrow = new Path();
            arrow.moveTo(TIP_X, TIP_Y);
            arrow.lineTo(TIP_X, TIP_Y + 46f);
            arrow.lineTo(TIP_X + 12f, TIP_Y + 35f);
            arrow.lineTo(TIP_X + 19f, TIP_Y + 52f);
            arrow.lineTo(TIP_X + 27f, TIP_Y + 48f);
            arrow.lineTo(TIP_X + 20f, TIP_Y + 32f);
            arrow.lineTo(TIP_X + 34f, TIP_Y + 32f);
            arrow.close();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(110, 0, 0, 0));
            canvas.save();
            canvas.translate(3f, 3f);
            canvas.drawPath(arrow, paint);
            canvas.restore();
            paint.setColor(flashing ? Color.YELLOW : Color.WHITE);
            canvas.drawPath(arrow, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(flashing ? 4f : 3f);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(Color.BLACK);
            canvas.drawPath(arrow, paint);
        }
    }
}
