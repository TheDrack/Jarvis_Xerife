package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Blank standby surface (v4.21): opaque black full-screen overlay.
 *
 * lockNow() proved harmful on the HY320: it turns the lamp off but
 * desynchronises the ChipTrip MCU, and no Android wake path relights
 * it (only a full reboot resynchronises). This overlay plus system
 * brightness 0 blanks the picture while Android, the network and
 * the LAN server stay fully awake, so wake is a plain reversible
 * restore. FLAG_KEEP_SCREEN_ON prevents the screen-off timeout from
 * ever reaching the lockNow/sleep path that desynchronises the lamp.
 * The window is focusable and consumes keys so the physical remote
 * cannot interact blindly with the app underneath; Home still works
 * at system level and the LAN wake action is the rollback.
 */
final class BlankOverlay {
    private static View view;
    private static final Handler handler = new Handler(Looper.getMainLooper());

    private BlankOverlay() {}

    static synchronized boolean isShowing() {
        return view != null;
    }

    static boolean show(final Context ctx) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final boolean[] result = new boolean[1];
            final CountDownLatch done = new CountDownLatch(1);
            handler.post(new Runnable() {
                @Override public void run() {
                    result[0] = show(ctx);
                    done.countDown();
                }
            });
            try { done.await(5, TimeUnit.SECONDS); }
            catch (Exception ignored) {}
            return result[0];
        }
        synchronized (BlankOverlay.class) {
            if (view != null) return true;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    && !Settings.canDrawOverlays(ctx)) {
                return false;
            }
            try {
                WindowManager wm = (WindowManager)
                        ctx.getSystemService(Context.WINDOW_SERVICE);
                View blank = new View(ctx) {
                    @Override
                    public boolean onKeyDown(int keyCode, KeyEvent event) {
                        // Consume remote keys while blanked: no blind
                        // interaction with the app underneath.
                        return true;
                    }

                    @Override
                    public boolean onKeyUp(int keyCode, KeyEvent event) {
                        return true;
                    }
                };
                blank.setBackgroundColor(Color.BLACK);
                blank.setFocusable(true);
                blank.setFocusableInTouchMode(true);
                int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE;
                WindowManager.LayoutParams params =
                        new WindowManager.LayoutParams(
                                WindowManager.LayoutParams.MATCH_PARENT,
                                WindowManager.LayoutParams.MATCH_PARENT,
                                type,
                                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                                        | WindowManager.LayoutParams.FLAG_FULLSCREEN,
                                PixelFormat.OPAQUE);
                // Window-level brightness floor on top of the system
                // brightness 0 set by PowerControl.
                params.screenBrightness = 0.0f;
                wm.addView(blank, params);
                blank.requestFocus();
                view = blank;
                State.log(ctx, "blank_overlay_show");
                return true;
            } catch (Exception e) {
                State.log(ctx, "blank_overlay_show_failed "
                        + e.getClass().getSimpleName() + ": "
                        + e.getMessage());
                view = null;
                return false;
            }
        }
    }

    static boolean hide(final Context ctx) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final boolean[] result = new boolean[1];
            final CountDownLatch done = new CountDownLatch(1);
            handler.post(new Runnable() {
                @Override public void run() {
                    result[0] = hide(ctx);
                    done.countDown();
                }
            });
            try { done.await(5, TimeUnit.SECONDS); }
            catch (Exception ignored) {}
            return result[0];
        }
        synchronized (BlankOverlay.class) {
            if (view == null) return true;
            try {
                WindowManager wm = (WindowManager)
                        ctx.getSystemService(Context.WINDOW_SERVICE);
                wm.removeView(view);
                view = null;
                State.log(ctx, "blank_overlay_hide");
                return true;
            } catch (Exception e) {
                State.log(ctx, "blank_overlay_hide_failed "
                        + e.getClass().getSimpleName());
                return false;
            }
        }
    }
}
