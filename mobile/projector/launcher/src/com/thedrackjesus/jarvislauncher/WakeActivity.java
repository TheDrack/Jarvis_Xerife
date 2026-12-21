package com.thedrackjesus.jarvislauncher;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;

/**
 * Transient wake surface (v4.18, verifiable dismiss in v4.20).
 *
 * Turns the screen on and dismisses the keyguard, but a callback alone
 * is not proof on this firmware: success is only recorded after
 * KeyguardManager reports the keyguard is no longer locked. Error or
 * cancellation retries a bounded number of times while the opaque,
 * full-brightness surface is held for lamp resynchronisation. The
 * activity never shows the Jarvis Home.
 */
public class WakeActivity extends Activity {
    private static final int MAX_DISMISS_ATTEMPTS = 6;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean finished;
    private boolean dismissVerified;
    private boolean dismissInFlight;
    private int dismissAttempts;
    private long createdAt;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        createdAt = System.currentTimeMillis();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                            | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                            | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        }
        View view = new View(this);
        view.setBackgroundColor(Color.BLACK);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = 1.0f;
        getWindow().setAttributes(lp);
        setContentView(view);
        State.setWakeDismissResult(this, "pending");
        State.log(this, "wake activity onCreate keyguard_locked="
                + PowerControl.keyguardLocked(this));
        handler.postDelayed(new Runnable() {
            @Override public void run() { finishSoon("timeout"); }
        }, 10000L);
    }

    @Override
    protected void onResume() {
        super.onResume();
        State.log(this, "wake activity onResume interactive="
                + Tools.isInteractive(this) + " keyguard_locked="
                + PowerControl.keyguardLocked(this));
        handler.postDelayed(new Runnable() {
            @Override public void run() { requestDismiss(); }
        }, 250L);
    }

    private void requestDismiss() {
        if (finished || dismissVerified || dismissInFlight) return;
        if (!PowerControl.keyguardLocked(this)) {
            verifyDismissed("not_needed");
            return;
        }
        if (dismissAttempts >= MAX_DISMISS_ATTEMPTS) {
            State.setWakeDismissResult(this, "failed_attempts_exhausted");
            State.log(this, "wake dismiss attempts exhausted");
            return;
        }
        dismissAttempts++;
        dismissInFlight = true;
        State.setWakeDismissResult(this,
                "requested_attempt_" + dismissAttempts);
        State.log(this, "wake dismiss request attempt="
                + dismissAttempts);
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(
                    Context.KEYGUARD_SERVICE);
            if (km == null || Build.VERSION.SDK_INT
                    < Build.VERSION_CODES.O) {
                dismissInFlight = false;
                State.setWakeDismissResult(this, "unavailable");
                scheduleRetry();
                return;
            }
            km.requestDismissKeyguard(this,
                    new KeyguardManager.KeyguardDismissCallback() {
                        @Override public void onDismissSucceeded() {
                            dismissInFlight = false;
                            State.log(WakeActivity.this,
                                    "wake dismiss callback succeeded attempt="
                                            + dismissAttempts);
                            handler.postDelayed(new Runnable() {
                                @Override public void run() {
                                    verifyDismissed("callback_succeeded");
                                }
                            }, 350L);
                        }
                        @Override public void onDismissError() {
                            dismissInFlight = false;
                            State.setWakeDismissResult(WakeActivity.this,
                                    "error_attempt_" + dismissAttempts);
                            State.log(WakeActivity.this,
                                    "wake dismiss_error attempt="
                                            + dismissAttempts);
                            scheduleRetry();
                        }
                        @Override public void onDismissCancelled() {
                            dismissInFlight = false;
                            State.setWakeDismissResult(WakeActivity.this,
                                    "cancelled_attempt_" + dismissAttempts);
                            State.log(WakeActivity.this,
                                    "wake dismiss_cancelled attempt="
                                            + dismissAttempts);
                            scheduleRetry();
                        }
                    });
        } catch (Exception e) {
            dismissInFlight = false;
            State.setWakeDismissResult(this,
                    "exception_" + e.getClass().getSimpleName());
            State.log(this, "wake dismiss keyguard failed "
                    + e.getClass().getSimpleName());
            scheduleRetry();
        }
    }

    private void verifyDismissed(String source) {
        if (finished || dismissVerified) return;
        if (PowerControl.keyguardLocked(this)) {
            State.setWakeDismissResult(this,
                    "unverified_still_locked_" + source);
            State.log(this, "wake dismiss unverified still locked source="
                    + source);
            scheduleRetry();
            return;
        }
        dismissVerified = true;
        String result = "verified_" + source;
        State.setWakeDismissResult(this, result);
        State.log(this, "wake dismiss verified source=" + source
                + " attempts=" + dismissAttempts);
        long heldMs = System.currentTimeMillis() - createdAt;
        long remainingHold = Math.max(600L, 2500L - heldMs);
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                finishSoon("dismiss_verified");
            }
        }, remainingHold);
    }

    private void scheduleRetry() {
        if (finished || dismissVerified) return;
        handler.postDelayed(new Runnable() {
            @Override public void run() { requestDismiss(); }
        }, 800L);
    }

    private void finishSoon(String reason) {
        if (finished) return;
        finished = true;
        if (!dismissVerified
                && !"timeout".equals(reason)) {
            State.setWakeDismissResult(this, "finished_unverified_" + reason);
        }
        State.log(this, "wake activity finish " + reason
                + " dismiss_verified=" + dismissVerified
                + " keyguard_locked="
                + PowerControl.keyguardLocked(this));
        try { finish(); } catch (Exception ignored) {}
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
