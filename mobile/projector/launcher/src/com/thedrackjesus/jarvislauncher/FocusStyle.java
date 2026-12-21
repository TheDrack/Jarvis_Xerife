package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

/**
 * Unmistakable D-pad focus for the top-right Jarvis popup box only. The user reported having to guess which button was
 * selected, so focus is never a subtle tint again: bright yellow fill,
 * thick white border and black bold text, colour only.
 * Unfocused controls stay dark blue with white text.
 */
final class FocusStyle {
    static final int FOCUSED_FILL = Color.rgb(255, 214, 0);
    static final int FOCUSED_BORDER = Color.WHITE;
    static final int FOCUSED_TEXT = Color.BLACK;
    static final int PRESSED_FILL = Color.rgb(0, 200, 255);
    static final int IDLE_FILL = Color.rgb(18, 34, 60);
    static final int IDLE_BORDER = Color.rgb(90, 130, 180);
    static final float FOCUSED_SCALE = 1.04f;

    private FocusStyle() {}

    static int dp(Context ctx, int value) {
        return Math.round(value * ctx.getResources()
                .getDisplayMetrics().density);
    }

    static GradientDrawable rounded(Context ctx, int fill, int stroke,
                                    int strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(ctx, 10));
        d.setStroke(dp(ctx, strokeDp), stroke);
        return d;
    }

    /** Strong selector shared by buttons and list items. */
    static StateListDrawable selector(Context ctx) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused,
                        android.R.attr.state_pressed},
                rounded(ctx, PRESSED_FILL, FOCUSED_BORDER, 5));
        states.addState(new int[]{android.R.attr.state_focused},
                rounded(ctx, FOCUSED_FILL, FOCUSED_BORDER, 5));
        states.addState(new int[]{android.R.attr.state_pressed},
                rounded(ctx, PRESSED_FILL, FOCUSED_BORDER, 4));
        states.addState(new int[]{},
                rounded(ctx, IDLE_FILL, IDLE_BORDER, 2));
        return states;
    }

    /** Grid selector drawn on top: thick ring, icon stays visible. */
    static StateListDrawable gridSelector(Context ctx) {
        StateListDrawable states = new StateListDrawable();
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(Color.argb(70, 255, 214, 0));
        focused.setCornerRadius(dp(ctx, 12));
        focused.setStroke(dp(ctx, 5), FOCUSED_FILL);
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(Color.argb(90, 0, 200, 255));
        pressed.setCornerRadius(dp(ctx, 12));
        pressed.setStroke(dp(ctx, 5), Color.WHITE);
        states.addState(new int[]{android.R.attr.state_pressed}, pressed);
        states.addState(new int[]{}, rounded(ctx,
                Color.rgb(13, 24, 44), Color.rgb(30, 55, 90), 1));
        return states;
    }

    static ColorStateList textColors() {
        return new ColorStateList(
                new int[][]{
                        new int[]{android.R.attr.state_focused},
                        new int[]{android.R.attr.state_pressed},
                        new int[]{}
                },
                new int[]{FOCUSED_TEXT, Color.BLACK, Color.WHITE});
    }

    /**
     * Colour-only focus treatment: selector + text colours, bold.
     * No marker text, scale, elevation or bringToFront -- those moved
     * neighbours and erased labels on this projector (photo
     * 20/12/2026). Fixed size in, fixed size out.
     */
    static void apply(Button b) { apply(b, null); }

    static void apply(final Button b,
                      final View.OnFocusChangeListener extra) {
        if (b == null) return;
        b.setFocusable(true);
        b.setFocusableInTouchMode(false);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setScaleX(1f);
        b.setScaleY(1f);
        b.setElevation(0f);
        b.setBackground(selector(b.getContext()));
        b.setTextColor(textColors());
        b.setTypeface(b.getTypeface(), Typeface.BOLD);
        if (extra != null) b.setOnFocusChangeListener(extra);
    }

    /** Same colour-only treatment for focusable text banners/cards. */
    static void applyText(final TextView tv) {
        if (tv == null) return;
        tv.setFocusable(true);
        tv.setFocusableInTouchMode(false);
        tv.setStateListAnimator(null);
        tv.setScaleX(1f);
        tv.setScaleY(1f);
        tv.setElevation(0f);
        tv.setBackground(selector(tv.getContext()));
        tv.setTextColor(textColors());
        tv.setTypeface(tv.getTypeface(), Typeface.BOLD);
    }
}
