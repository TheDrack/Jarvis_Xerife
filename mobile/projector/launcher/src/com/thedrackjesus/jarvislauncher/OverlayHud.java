package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Floating Jarvis HUD over other apps (SYSTEM_ALERT_WINDOW, granted by the
 * user in the system screen). Clock, LAN status, last message and three
 * actions: Home, Configurações Jarvis, Ocultar and Transmitir tela. D-pad focus is a
 * yellow fill with a thick white border and black bold label, and the
 * selected action is named on the popup itself. Everything has a
 * FIXED size: no scale, no marker text, no relayout on focus change,
 * so buttons never move or lose their label when selection moves.
 */
final class OverlayHud {
    private static View view;
    private static View handleView;
    private static final long AUTO_COLLAPSE_MS = 20000L;
    private static final Runnable autoCollapse = new Runnable() {
        @Override public void run() {
            View v = view;
            if (v != null) collapse(v.getContext());
        }
    };
    private static TextView line;
    private static TextView selectedLine;
    private static Button transmitButton;
    private static Button agentButton;
    private static final int ID_HOME = 0x4A4801;
    private static final int ID_CONFIG = 0x4A4802;
    private static final int ID_HIDE = 0x4A4803;
    private static final int ID_TRANSMIT = 0x4A4804;
    private static final int ID_AGENT = 0x4A4805;
    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refresh();
            handler.postDelayed(this, 5000L);
        }
    };

    private OverlayHud() {}

    static synchronized boolean isShowing() {
        return view != null;
    }

    static boolean handleEnabled(Context ctx) {
        return ctx.getSharedPreferences("jarvis_launcher",
                Context.MODE_PRIVATE)
                .getBoolean("overlay_handle_enabled", true);
    }

    static void setHandleEnabled(Context ctx, boolean enabled) {
        ctx.getSharedPreferences("jarvis_launcher", Context.MODE_PRIVATE)
                .edit().putBoolean("overlay_handle_enabled", enabled)
                .apply();
    }

    static synchronized boolean isHandleShowing() {
        return handleView != null;
    }

    /**
     * Collapsed entry point for the shortcut box: a small "≡ J" pill
     * pinned to the top-right corner over any app. It is NOT focusable,
     * so it never steals D-pad focus from YouTube; clicking it with the
     * mouse/pointer (physical remote touchpad or Jarvis Remote) expands
     * the full box. On the Jarvis Home the MENU key toggles the box too.
     * Ocultar and 20s without interaction collapse back to this pill
     * instead of leaving the user with no visible way back in.
     */
    static boolean showHandle(final Context ctx) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post(new Runnable() {
                @Override public void run() { showHandle(ctx); }
            });
            return true;
        }
        return showHandleOnMain(ctx);
    }

    private static synchronized boolean showHandleOnMain(final Context ctx) {
        if (!handleEnabled(ctx)) return false;
        if (view != null || handleView != null) return true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && !Settings.canDrawOverlays(ctx)) {
            return false;
        }
        try {
            WindowManager wm = (WindowManager)
                    ctx.getSystemService(Context.WINDOW_SERVICE);
            TextView pill = new TextView(ctx);
            pill.setText("\u2261 J");
            pill.setTextColor(Color.rgb(0, 200, 255));
            pill.setTextSize(15);
            pill.setTypeface(pill.getTypeface(),
                    android.graphics.Typeface.BOLD);
            pill.setGravity(Gravity.CENTER);
            pill.setContentDescription("Atalhos Jarvis");
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.argb(170, 7, 18, 36));
            bg.setCornerRadius(FocusStyle.dp(ctx, 18));
            bg.setStroke(FocusStyle.dp(ctx, 1), Color.rgb(0, 200, 255));
            pill.setBackground(bg);
            pill.setFocusable(false);
            pill.setClickable(true);
            pill.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { show(ctx); }
            });
            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    FocusStyle.dp(ctx, 58), FocusStyle.dp(ctx, 36),
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.x = FocusStyle.dp(ctx, 10);
            lp.y = FocusStyle.dp(ctx, 10);
            wm.addView(pill, lp);
            handleView = pill;
            State.log(ctx, "overlay_handle_shown");
            return true;
        } catch (Exception e) {
            State.log(ctx, "overlay_handle_failed "
                    + e.getClass().getSimpleName());
            handleView = null;
            return false;
        }
    }

    private static synchronized void removeHandleOnMain(Context ctx) {
        if (handleView == null) return;
        try {
            WindowManager wm = (WindowManager)
                    ctx.getSystemService(Context.WINDOW_SERVICE);
            wm.removeView(handleView);
        } catch (Exception ignored) {
        }
        handleView = null;
    }

    /** Collapse the full box back to the corner pill. */
    static void collapse(final Context ctx) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post(new Runnable() {
                @Override public void run() { collapse(ctx); }
            });
            return;
        }
        hideOnMain(ctx);
        showHandleOnMain(ctx);
    }

    /** Toggle full box <-> pill (MENU key on Home, LAN, Tools). */
    static boolean toggle(final Context ctx) {
        if (isShowing()) {
            collapse(ctx);
            return false;
        }
        return show(ctx);
    }

    private static void armAutoCollapse() {
        handler.removeCallbacks(autoCollapse);
        handler.postDelayed(autoCollapse, AUTO_COLLAPSE_MS);
    }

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

    private static synchronized boolean showOnMain(final Context ctx) {
        if (view != null) { armAutoCollapse(); return true; }
        setHandleEnabled(ctx, true);
        removeHandleOnMain(ctx);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && !Settings.canDrawOverlays(ctx)) {
            return false;
        }
        try {
            WindowManager wm = (WindowManager)
                    ctx.getSystemService(Context.WINDOW_SERVICE);
            LinearLayout root = new LinearLayout(ctx);
            root.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.argb(225, 7, 18, 36));
            bg.setCornerRadius(18f);
            bg.setStroke(2, Color.rgb(0, 200, 255));
            root.setBackground(bg);
            root.setPadding(18, 12, 18, 12);
            root.setFocusable(false);
            root.setDescendantFocusability(
                    android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS);

            TextView title = new TextView(ctx);
            title.setText("JARVIS");
            title.setTextColor(Color.rgb(0, 200, 255));
            title.setTextSize(16);
            title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
            root.addView(title);

            line = new TextView(ctx);
            line.setTextColor(Color.WHITE);
            line.setTextSize(13);
            line.setMaxLines(3);
            root.addView(line);

            selectedLine = new TextView(ctx);
            selectedLine.setTextColor(Color.rgb(255, 214, 0));
            selectedLine.setTextSize(14);
            selectedLine.setTypeface(selectedLine.getTypeface(),
                    android.graphics.Typeface.BOLD);
            selectedLine.setPadding(0, 8, 0, 0);
            selectedLine.setSingleLine(true);
            selectedLine.setHeight(FocusStyle.dp(ctx, 30));
            selectedLine.setText("Selecionado: Home");
            root.addView(selectedLine);

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, 4, 0, 4);
            final Button homeButton = button(ctx, "Home", ID_HOME,
                    new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    ctx.startActivity(new Intent(ctx, MainActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                }
            });
            row.addView(homeButton);
            final Button configButton = button(ctx, "Config", ID_CONFIG,
                    new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Intent i = new Intent(ctx, MainActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    i.putExtra("screen", "settings");
                    ctx.startActivity(i);
                }
            });
            row.addView(configButton);
            final Button hideButton = button(ctx, "Ocultar", ID_HIDE,
                    new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    collapse(ctx);
                }
            });
            row.addView(hideButton);
            // Predictable D-pad order, wrapping at both ends.
            homeButton.setNextFocusRightId(ID_CONFIG);
            homeButton.setNextFocusLeftId(ID_HIDE);
            configButton.setNextFocusRightId(ID_HIDE);
            configButton.setNextFocusLeftId(ID_HOME);
            hideButton.setNextFocusRightId(ID_HOME);
            hideButton.setNextFocusLeftId(ID_CONFIG);
            root.addView(row);

            // Full-width transmit shortcut under the three actions:
            // one OK opens the official consent dialog (or stops the
            // transmission when active) and returns to the app behind.
            transmitButton = button(ctx, transmitLabel(), ID_TRANSMIT,
                    new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (CaptureManager.isActive()) {
                        CaptureManager.stop();
                        State.log(ctx, "transmit_box_stop");
                        refresh();
                        return;
                    }
                    hideAll(ctx);
                    Intent i = new Intent(ctx, MainActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                    i.putExtra("screen", "transmit");
                    ctx.startActivity(i);
                }
            });
            LinearLayout.LayoutParams transmitLp =
                    new LinearLayout.LayoutParams(
                            FocusStyle.dp(ctx, 328), FocusStyle.dp(ctx, 48));
            transmitLp.topMargin = FocusStyle.dp(ctx, 4);
            transmitButton.setLayoutParams(transmitLp);
            homeButton.setNextFocusDownId(ID_TRANSMIT);
            configButton.setNextFocusDownId(ID_TRANSMIT);
            hideButton.setNextFocusDownId(ID_TRANSMIT);
            transmitButton.setNextFocusUpId(ID_HOME);
            transmitButton.setNextFocusDownId(ID_HOME);
            root.addView(transmitButton);

            // Freio global dentro da propria box (escopo literal do
            // canto superior direito): parar/retomar o agente sem
            // depender de rede nem de abrir configuracoes.
            agentButton = button(ctx, agentLabel(ctx), ID_AGENT,
                    new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean paused = !State.agentPaused(ctx);
                    State.setAgentPaused(ctx, paused);
                    if (paused) {
                        CaptureManager.stop();
                        VoiceSpeaker.stop(ctx);
                        JarvisAccessibilityService.stopAutomation(ctx);
                    } else {
                        State.setA11yPaused(ctx, false);
                    }
                    State.log(ctx, paused
                            ? "agent_pause by_overlay"
                            : "agent_resume by_overlay");
                    refresh();
                }
            });
            LinearLayout.LayoutParams agentLp =
                    new LinearLayout.LayoutParams(
                            FocusStyle.dp(ctx, 328), FocusStyle.dp(ctx, 48));
            agentLp.topMargin = FocusStyle.dp(ctx, 4);
            agentButton.setLayoutParams(agentLp);
            transmitButton.setNextFocusDownId(ID_AGENT);
            agentButton.setNextFocusUpId(ID_TRANSMIT);
            agentButton.setNextFocusDownId(ID_HOME);
            root.addView(agentButton);

            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    FocusStyle.dp(ctx, 368),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.x = 16;
            lp.y = 16;
            wm.addView(root, lp);
            view = root;
            // requestFocus before the window attaches silently fails on
            // this firmware, leaving no visible selection. Post it and
            // verify, logging the result for /status diagnostics.
            // Over another app (YouTube) the first request can fail
            // while the overlay window is still attaching; retry a
            // few times so selection is never invisible in the box.
            for (final long delay : new long[]{0L, 300L, 900L, 2000L}) {
                handler.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (view == null || homeButton.hasFocus()) return;
                        boolean ok = homeButton.requestFocus(View.FOCUS_DOWN);
                        State.log(ctx, "overlay_focus_home ok=" + ok
                                + " hasFocus=" + homeButton.hasFocus()
                                + " delay=" + delay);
                    }
                }, delay);
            }
            refresh();
            handler.removeCallbacks(ticker);
            handler.postDelayed(ticker, 5000L);
            armAutoCollapse();
            return true;
        } catch (Exception e) {
            State.log(ctx, "overlay_show_failed " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
            view = null;
            line = null;
            selectedLine = null;
            transmitButton = null;
            agentButton = null;
            return false;
        }
    }

    static void hide(final Context ctx) {
        collapse(ctx);
    }

    /** Remove box AND pill (user turned the shortcut entry off). */
    static void hideAll(final Context ctx) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post(new Runnable() {
                @Override public void run() { hideAll(ctx); }
            });
            return;
        }
        hideOnMain(ctx);
        synchronized (OverlayHud.class) { removeHandleOnMain(ctx); }
    }

    private static synchronized void hideOnMain(Context ctx) {
        handler.removeCallbacks(ticker);
        handler.removeCallbacks(autoCollapse);
        if (view != null) {
            try {
                WindowManager wm = (WindowManager)
                        ctx.getSystemService(Context.WINDOW_SERVICE);
                wm.removeView(view);
            } catch (Exception ignored) {
            }
            view = null;
            line = null;
            selectedLine = null;
            transmitButton = null;
        }
    }

    private static Button button(Context ctx, final String label, int id,
                                 View.OnClickListener listener) {
        Button b = new Button(ctx);
        b.setId(id);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setSingleLine(true);
        b.setIncludeFontPadding(false);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinHeight(0);
        b.setFocusable(true);
        b.setFocusableInTouchMode(false);
        b.setStateListAnimator(null);
        b.setScaleX(1f);
        b.setScaleY(1f);
        b.setElevation(0f);
        // Colour-only focus: yellow fill + white border + black bold
        // label when focused, dark blue + white label otherwise. The
        // label text NEVER changes (no marker), size never changes,
        // no scale/elevation/bringToFront: zero layout shift.
        b.setBackground(FocusStyle.selector(ctx));
        b.setTextColor(FocusStyle.textColors());
        b.setTypeface(b.getTypeface(), android.graphics.Typeface.BOLD);
        b.setOnClickListener(listener);
        b.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus) {
                    if (selectedLine != null) {
                        selectedLine.setText("Selecionado: " + label);
                    }
                    State.log(v.getContext(), "overlay_focus " + label);
                    armAutoCollapse();
                }
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                FocusStyle.dp(ctx, 104), FocusStyle.dp(ctx, 48));
        lp.rightMargin = id == ID_HIDE ? 0 : FocusStyle.dp(ctx, 8);
        lp.topMargin = FocusStyle.dp(ctx, 8);
        b.setLayoutParams(lp);
        return b;
    }

    static String agentLabel(Context ctx) {
        return State.agentPaused(ctx)
                ? "\u25B6 Retomar agente"
                : "\u25A0 Parar agente";
    }

    static String transmitLabel() {
        return CaptureManager.isActive()
                ? "\u25CF Transmitir: ATIVA"
                : "\u25CB Transmitir tela";
    }

    private static void refresh() {
        TextView target = line;
        if (target == null) return;
        Context ctx = target.getContext();
        String clock = new SimpleDateFormat("HH:mm", Locale.getDefault())
                .format(new Date());
        String message = State.message(ctx);
        StringBuilder sb = new StringBuilder();
        sb.append(clock).append("  •  ").append(LanServer.localIp())
                .append(':').append(LanServer.PORT);
        sb.append("\nTransmissão: ").append(CaptureManager.isActive()
                ? "ATIVA" : "desligada");
        sb.append("\nAgente: ").append(State.agentPaused(ctx)
                ? "PAUSADO" : VoiceSpeaker.STATES
                .current(System.currentTimeMillis()).wire);
        if (agentButton != null) {
            agentButton.setText(agentLabel(ctx));
        }
        if (transmitButton != null) {
            transmitButton.setText(transmitLabel());
        }
        if (message != null && !message.isEmpty()) {
            sb.append('\n').append(message);
        }
        target.setText(sb.toString());
    }
}
