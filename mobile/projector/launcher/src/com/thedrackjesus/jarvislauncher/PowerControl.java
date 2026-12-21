package com.thedrackjesus.jarvislauncher;

import android.app.KeyguardManager;
import android.app.admin.DevicePolicyManager;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.PowerManager;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * Projector standby/wake without the physical power button.
 *
 * v4.18 used DevicePolicyManager.lockNow(): it turned the lamp off
 * but desynchronised the ChipTrip MCU — Android woke (interactive,
 * keyguard dismissed, effective brightness normal) and the lamp
 * stayed off, twice; only a full Android reboot resynchronised it.
 * Injected POWER is worse (deep suspend/MCU, no network return) and
 * stays forbidden.
 *
 * v4.21 blank standby therefore never locks or sleeps Android:
 * opaque black overlay (FLAG_KEEP_SCREEN_ON, window brightness 0)
 * + system brightness 0 + screen-off timeout pushed to max, with
 * the previous brightness/mode/timeout persisted for exact restore.
 * Android, Wi-Fi and the LAN server stay fully awake; media is
 * paused so audio does not keep playing behind the blank. Wake is
 * the plain rollback: hide overlay, restore settings, verify the
 * firmware effective brightness left the floor. The legacy
 * lockNow wake path (screen wake lock + WakeActivity dismiss
 * verification) remains only as fallback when the device is found
 * genuinely non-interactive/locked (physical button, old state).
 *
 * Honest limit: brightness 0 + black overlay blanks the picture;
 * whether the LED lamp fully extinguishes or only dims to the
 * floor is physical behaviour only the user observation proves.
 * State is persisted synchronously before each transition so a
 * process death mid-standby re-blanks on service restart instead
 * of leaving a lit screen at brightness 0.
 */
final class PowerControl {
    private static PowerManager.WakeLock partialLock;
    private static PowerManager.WakeLock screenLock;
    private static volatile boolean wifiLockHeld;

    private PowerControl() {}

    static void setWifiLockHeld(boolean held) {
        wifiLockHeld = held;
    }

    static boolean wifiLockHeld() {
        return wifiLockHeld;
    }

    static synchronized boolean partialLockHeld() {
        try {
            return partialLock != null && partialLock.isHeld();
        } catch (Exception e) {
            return false;
        }
    }

    static synchronized boolean screenLockHeld() {
        try {
            return screenLock != null && screenLock.isHeld();
        } catch (Exception e) {
            return false;
        }
    }

    static boolean wakeSupported(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(
                    Context.POWER_SERVICE);
            return pm != null;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean keyguardLocked(Context ctx) {
        try {
            KeyguardManager km = (KeyguardManager) ctx.getSystemService(
                    Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Exception e) {
            return false;
        }
    }

    static boolean dismissVerified(Context ctx) {
        String result = State.wakeDismissResult(ctx);
        return result != null && result.startsWith("verified_")
                && !keyguardLocked(ctx);
    }

    /**
     * Effective brightness reported by the firmware tracing property.
     * On the HY320 this exposed the real failure (0.05) while Settings
     * brightness, DRM and SurfaceFlinger all claimed ON/normal.
     * Returns -1 when the property is unavailable/unparseable.
     */
    static float effectiveBrightness(Context ctx) {
        Process process = null;
        try {
            process = new ProcessBuilder(
                    "/system/bin/getprop",
                    "debug.tracing.screen_brightness")
                    .redirectErrorStream(true).start();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()));
            String line = reader.readLine();
            process.waitFor();
            if (line == null) return -1f;
            return Float.parseFloat(line.trim());
        } catch (Exception e) {
            return -1f;
        } finally {
            if (process != null) {
                try { process.destroy(); } catch (Exception ignored) {}
            }
        }
    }

    static boolean brightnessVerified(Context ctx) {
        float effective = effectiveBrightness(ctx);
        if (effective >= 0f) return effective >= 0.5f;
        // Fallback only when the firmware property is unavailable:
        // configured brightness plus a genuinely ON display.
        return ProjectorTools.systemBrightness(ctx) >= 200
                && displayState(ctx) == 2;
    }

    static boolean keyguardSecure(Context ctx) {
        try {
            KeyguardManager km = (KeyguardManager) ctx.getSystemService(
                    Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardSecure();
        } catch (Exception e) {
            return false;
        }
    }

    private static synchronized boolean acquirePartial(Context ctx) {
        try {
            if (partialLock == null) {
                PowerManager pm = (PowerManager) ctx.getApplicationContext()
                        .getSystemService(Context.POWER_SERVICE);
                if (pm == null) return false;
                partialLock = pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "jarvis:standby-network");
                partialLock.setReferenceCounted(false);
            }
            if (!partialLock.isHeld()) partialLock.acquire();
            return partialLock.isHeld();
        } catch (Exception e) {
            State.log(ctx, "power partial wake lock failed "
                    + e.getClass().getSimpleName());
            return false;
        }
    }

    private static synchronized void releasePartial(Context ctx,
            String reason) {
        try {
            if (partialLock != null && partialLock.isHeld()) {
                partialLock.release();
                State.log(ctx, "power partial wake lock released "
                        + reason);
            }
        } catch (Exception ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private static synchronized boolean acquireScreenWake(Context ctx) {
        try {
            if (screenLock == null) {
                PowerManager pm = (PowerManager) ctx.getApplicationContext()
                        .getSystemService(Context.POWER_SERVICE);
                if (pm == null) return false;
                screenLock = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                                | PowerManager.ACQUIRE_CAUSES_WAKEUP
                                | PowerManager.ON_AFTER_RELEASE,
                        "jarvis:wake-projector");
                screenLock.setReferenceCounted(false);
            }
            // Timed acquire: the screen gets a normal user-activity
            // window after release (ON_AFTER_RELEASE) instead of being
            // held bright forever by Jarvis.
            screenLock.acquire(15000L);
            return screenLock.isHeld();
        } catch (Exception e) {
            State.log(ctx, "power screen wake lock failed "
                    + e.getClass().getSimpleName());
            return false;
        }
    }

    private static synchronized void releaseScreenWake() {
        try {
            if (screenLock != null && screenLock.isHeld()) {
                screenLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * No-unlock policy (v4.45). The HY320 is a living-room projector,
     * not a phone: no swipe/unlock screen at boot, wake or standby
     * return. As Device Owner, setKeyguardDisabled(true) is the
     * policy layer; locksettings/lockscreen.disabled and the
     * screensaver settings are the settings layer (applied via ADB
     * and recorded in the README). This is re-asserted on service
     * start, boot/package-replaced and every wake, and is never
     * restored by wake (the old restoreKeyguard path is gone).
     * Rollback is explicit and reversible: LAN keyguard_enable sets
     * the desired flag false and setKeyguardDisabled(false).
     * A secure keyguard may refuse; the return value is persisted
     * and reported honestly in status/log.
     */
    static boolean setNoUnlock(Context ctx, boolean enabled,
            String reason) {
        Context app = ctx.getApplicationContext();
        State.setKeyguardNoUnlockDesired(app, enabled);
        // Legacy standby flag must never resurrect the unlock screen.
        State.setPowerKeyguardDisabledByJarvis(app, false);
        if (!Tools.isDeviceOwner(app)) {
            State.setKeyguardPolicyResult(app,
                    "not_device_owner desired=" + enabled
                            + " reason=" + reason);
            State.log(app, "keyguard no-unlock not_device_owner desired="
                    + enabled + " reason=" + reason);
            return false;
        }
        try {
            DevicePolicyManager d = Tools.dpm(app);
            if (d == null) {
                State.setKeyguardPolicyResult(app,
                        "dpm_null desired=" + enabled
                                + " reason=" + reason);
                return false;
            }
            boolean applied = d.setKeyguardDisabled(
                    JarvisDeviceAdmin.component(app), enabled);
            String result = "setKeyguardDisabled(" + enabled + ")="
                    + applied + " reason=" + reason
                    + " locked=" + keyguardLocked(app)
                    + " secure=" + keyguardSecure(app);
            boolean changed = !result.equals(
                    State.keyguardPolicyResult(app));
            State.setKeyguardPolicyResult(app, result);
            if (changed || !applied) {
                State.log(app, "keyguard no-unlock " + result);
            }
            return applied;
        } catch (Exception e) {
            String result = "failed desired=" + enabled
                    + " reason=" + reason + " "
                    + e.getClass().getSimpleName();
            State.setKeyguardPolicyResult(app, result);
            State.log(app, "keyguard no-unlock " + result);
            return false;
        }
    }

    static boolean ensureNoUnlock(Context ctx, String reason) {
        if (!State.keyguardNoUnlockDesired(ctx)) return false;
        return setNoUnlock(ctx, true, reason);
    }

    /** Blank standby needs overlay + WRITE_SETTINGS, not admin. */
    static boolean standbySupported(Context ctx) {
        return Tools.canOverlay(ctx)
                && ProjectorTools.canWriteSettings(ctx);
    }

    private static void pauseMedia(Context ctx) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(
                    Context.AUDIO_SERVICE);
            if (am == null) return;
            long now = android.os.SystemClock.uptimeMillis();
            am.dispatchMediaKeyEvent(new KeyEvent(now, now,
                    KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            am.dispatchMediaKeyEvent(new KeyEvent(now, now,
                    KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
        } catch (Exception ignored) {
        }
    }

    /**
     * Enter blank standby (v4.21): black overlay + brightness 0 +
     * timeout max, Android/network fully awake, no lockNow (which
     * desynchronises the ChipTrip lamp MCU). Returns "ok" only when
     * the overlay is showing and the firmware effective brightness
     * reached the floor; any failure rolls back completely.
     */
    static String standby(Context ctx, String source) {
        Context app = ctx.getApplicationContext();
        if (!standbySupported(app)) {
            State.setPowerState(app, "awake", "standby",
                    "blank_standby_unsupported overlay="
                            + Tools.canOverlay(app) + " write_settings="
                            + ProjectorTools.canWriteSettings(app));
            return "blank_standby_unsupported";
        }
        LauncherService.start(app, "standby-prepare");
        LauncherService.armKeepAlive(app, "standby");
        if (!acquirePartial(app)) {
            State.setPowerState(app, "awake", "standby",
                    "partial_wake_lock_failed");
            return "partial_wake_lock_failed";
        }
        int savedBrightness = ProjectorTools.systemBrightness(app);
        if (savedBrightness < 1) savedBrightness = 230;
        int savedMode = ProjectorTools.systemBrightnessMode(app);
        int savedTimeout = ProjectorTools.screenOffTimeout(app);
        State.setStandbySaved(app, "blank", savedBrightness,
                savedMode, savedTimeout);
        State.setPowerState(app, "standby_requested", "standby",
                "blank_pending source=" + source);
        boolean overlayOk = BlankOverlay.show(app);
        boolean timeoutOk = ProjectorTools.setScreenOffTimeout(
                app, Integer.MAX_VALUE);
        boolean brightnessOk = ProjectorTools.setRawBrightness(app, 0);
        float effective = -1f;
        if (overlayOk && brightnessOk) {
            long deadline = System.currentTimeMillis() + 3000L;
            while (System.currentTimeMillis() <= deadline) {
                effective = effectiveBrightness(app);
                if (effective >= 0f && effective <= 0.15f) break;
                try { Thread.sleep(250L); } catch (Exception ignored) {}
            }
            effective = effectiveBrightness(app);
        }
        boolean blankVerified = overlayOk && brightnessOk
                && (effective < 0f || effective <= 0.15f);
        if (!blankVerified) {
            String error = !overlayOk ? "blank_overlay_failed"
                    : !brightnessOk ? "blank_brightness_write_failed"
                    : "blank_brightness_still_high effective=" + effective;
            BlankOverlay.hide(app);
            ProjectorTools.setRawBrightness(app, savedBrightness);
            ProjectorTools.setBrightnessMode(app, savedMode);
            ProjectorTools.setScreenOffTimeout(app, savedTimeout);
            State.clearStandbySaved(app);
            releasePartial(app, "standby-failed");
            State.setPowerState(app, "awake", "standby", error);
            State.log(app, "standby blank " + error);
            return error;
        }
        pauseMedia(app);
        State.setPowerState(app, "standby", "standby",
                "blank_overlay_brightness0 source=" + source
                        + " effective=" + effective
                        + " timeout_max=" + timeoutOk);
        State.log(app, "standby blank ok effective=" + effective
                + " partial=" + partialLockHeld()
                + " wifi=" + wifiLockHeld());
        return "ok";
    }

    /**
     * Wake/rollback. Already-interactive is a no-op success so a wake
     * command can never interrupt a video that is already playing.
     * Otherwise: screen wake lock + transient WakeActivity, then a
     * bounded confirmation poll. Failure keeps the partial lock held
     * so the LAN stays reachable for a retry or the physical button.
     */
    static String wake(Context ctx, String source) {
        Context app = ctx.getApplicationContext();
        // Blank standby rollback (v4.21): Android never slept, so
        // wake is hide overlay + restore saved display settings +
        // verify effective brightness. No lockNow/WakeActivity.
        if ("blank".equals(State.standbyMode(app))
                || BlankOverlay.isShowing()) {
            LauncherService.start(app, "wake-prepare");
            LauncherService.armKeepAlive(app, "wake");
            acquirePartial(app);
            State.setPowerState(app, "wake_requested", "wake",
                    "blank_restore_pending source=" + source);
            int savedBrightness = State.standbySavedBrightness(app);
            int savedMode = State.standbySavedBrightnessMode(app);
            int savedTimeout = State.standbySavedTimeout(app);
            boolean overlayHidden = BlankOverlay.hide(app);
            boolean brightnessOk = ProjectorTools.setRawBrightness(
                    app, Math.max(savedBrightness, 200));
            ProjectorTools.setBrightnessMode(app, savedMode);
            ProjectorTools.setScreenOffTimeout(app, savedTimeout);
            boolean brightnessVerified = waitForBrightness(app, 4000L);
            float effective = effectiveBrightness(app);
            boolean confirmed = overlayHidden && brightnessOk
                    && brightnessVerified && Tools.isInteractive(app)
                    && !keyguardLocked(app);
            State.setWakeVerification(app, confirmed, effective);
            State.log(app, "wake blank restore confirmed=" + confirmed
                    + " overlay_hidden=" + overlayHidden
                    + " brightness_ok=" + brightnessOk
                    + " effective=" + effective
                    + " source=" + source);
            if (confirmed) {
                State.clearStandbySaved(app);
                State.setPowerState(app, "awake", "wake",
                        "blank_restored source=" + source
                                + " effective=" + effective);
                releasePartial(app, "wake-blank-confirmed");
                return "ok";
            }
            String error = !overlayHidden ? "wake_blank_overlay_stuck"
                    : !brightnessOk ? "wake_brightness_write_failed"
                    : "wake_brightness_still_low";
            State.setPowerState(app, "wake_unconfirmed", "wake",
                    error + " effective=" + effective);
            return error;
        }
        boolean interactive = Tools.isInteractive(app);
        boolean locked = keyguardLocked(app);
        boolean lampResync = isStandbyState(State.powerState(app))
                || "standby".equals(State.powerLastAction(app));
        if (interactive && !locked && !lampResync) {
            boolean wasStandby = isStandbyState(State.powerState(app));
            State.setPowerState(app, "awake", "wake",
                    wasStandby ? "already_interactive"
                            : "already_awake_noop");
            if (wasStandby) {
                ensureNoUnlock(app, "wake-already-interactive");
                releasePartial(app, "already-interactive");
            }
            State.log(app, "wake noop interactive=true source="
                    + source);
            return "ok";
        }
        LauncherService.start(app, "wake-prepare");
        LauncherService.armKeepAlive(app, "wake");
        acquirePartial(app);
        State.setWakeDismissResult(app, "pending");
        State.setWakeVerification(app, false, effectiveBrightness(app));
        State.setPowerState(app, "wake_requested", "wake",
                "wake_pending source=" + source);
        boolean screenLockOk = acquireScreenWake(app);
        boolean activityStarted = startWakeActivity(app, source);
        State.log(app, "wake attempted screen_lock=" + screenLockOk
                + " activity=" + activityStarted
                + " interactive_before=" + interactive
                + " keyguard_locked=" + locked
                + " effective_brightness="
                + effectiveBrightness(app));

        // Phase 1: dismiss must be verified, not merely requested.
        boolean dismissOk = waitForDismiss(app, 6000L);
        // Phase 2: only then cycle brightness and require the
        // firmware effective brightness to leave the floor.
        boolean brightnessCycled = cycleBrightness(app);
        boolean brightnessOk = waitForBrightness(app, 4000L);
        if (!brightnessOk) {
            // One bounded resync retry: fresh wake surface (which
            // re-verifies dismiss) plus another brightness cycle.
            State.log(app, "wake brightness low, retrying resync"
                    + " effective=" + effectiveBrightness(app)
                    + " dismiss=" + State.wakeDismissResult(app));
            startWakeActivity(app, source + "-brightness-retry");
            dismissOk = waitForDismiss(app, 4000L);
            brightnessCycled = cycleBrightness(app) || brightnessCycled;
            brightnessOk = waitForBrightness(app, 4000L);
        }
        float effective = effectiveBrightness(app);
        boolean confirmed = Tools.isInteractive(app)
                && !keyguardLocked(app) && dismissOk && brightnessOk;
        State.setWakeVerification(app, confirmed, effective);
        State.log(app, "wake verification confirmed=" + confirmed
                + " dismiss_ok=" + dismissOk
                + " dismiss_result=" + State.wakeDismissResult(app)
                + " brightness_ok=" + brightnessOk
                + " brightness_cycled=" + brightnessCycled
                + " effective_brightness=" + effective
                + " system_brightness="
                + ProjectorTools.systemBrightness(app)
                + " display_state=" + displayState(app)
                + " keyguard_locked=" + keyguardLocked(app));
        if (confirmed) {
            State.setPowerState(app, "awake", "wake",
                    "dismiss_brightness_verified source=" + source
                            + " effective=" + effective);
            ensureNoUnlock(app, "wake-confirmed");
            releasePartial(app, "wake-confirmed");
            return "ok";
        }
        String error;
        if (!Tools.isInteractive(app)) {
            error = "wake_interactive_still_false";
        } else if (keyguardLocked(app) || !dismissOk) {
            error = "wake_dismiss_unverified";
        } else {
            error = "wake_brightness_still_low";
        }
        State.setPowerState(app, "wake_unconfirmed", "wake",
                error + " effective=" + effective);
        State.log(app, "wake unconfirmed " + error
                + " partial=" + partialLockHeld());
        return error;
    }

    private static boolean waitForDismiss(Context app, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() <= deadline) {
            if (Tools.isInteractive(app) && dismissVerified(app)) {
                return true;
            }
            try { Thread.sleep(200L); } catch (Exception ignored) {}
        }
        return Tools.isInteractive(app) && dismissVerified(app);
    }

    private static boolean waitForBrightness(Context app,
            long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() <= deadline) {
            if (brightnessVerified(app)) return true;
            try { Thread.sleep(250L); } catch (Exception ignored) {}
        }
        return brightnessVerified(app);
    }

    private static boolean cycleBrightness(Context app) {
        try {
            int current = ProjectorTools.systemBrightness(app);
            if (current < 0 || !ProjectorTools.canWriteSettings(app)) {
                return false;
            }
            boolean down = ProjectorTools.setSystemBrightness(app, 100);
            try { Thread.sleep(400L); } catch (Exception ignored) {}
            boolean up = ProjectorTools.setSystemBrightness(app,
                    Math.max(current, 230));
            return down && up;
        } catch (Exception e) {
            return false;
        }
    }

    private static int displayState(Context app) {
        try {
            android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager)
                    app.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null || dm.getDisplays().length == 0) return -1;
            return dm.getDisplays()[0].getState();
        } catch (Exception e) {
            return -1;
        }
    }

    private static boolean startWakeActivity(Context app, String source) {
        try {
            Intent intent = new Intent(app, WakeActivity.class)
                    .putExtra("source", source)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP
                            | Intent.FLAG_ACTIVITY_NO_ANIMATION
                            | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
            app.startActivity(intent);
            return true;
        } catch (Exception e) {
            State.log(app, "wake activity failed "
                    + e.getClass().getSimpleName());
            return false;
        }
    }

    static boolean isStandbyState(String state) {
        return "standby".equals(state)
                || "standby_requested".equals(state)
                || "wake_unconfirmed".equals(state);
    }

    /**
     * Service (re)start reconciliation. If the process died during
     * standby, reacquire the network keepalive without turning the
     * screen on. If the screen is interactive again long after a
     * standby request, someone/something woke it physically:
     * reconcile to awake and release the standby locks.
     */
    static void restoreOnServiceStart(Context ctx, String reason) {
        Context app = ctx.getApplicationContext();
        ensureNoUnlock(app, "service-start-" + reason);
        String state = State.powerState(app);
        if (!isStandbyState(state)
                && !"wake_requested".equals(state)) {
            return;
        }
        boolean interactive = Tools.isInteractive(app);
        long ageMs = System.currentTimeMillis() - State.powerTs(app);
        // Blank standby: Android stays interactive by design. A
        // process death drops the overlay but brightness stays 0;
        // re-blank instead of reconciling to awake.
        if ("blank".equals(State.standbyMode(app))
                && isStandbyState(state)) {
            boolean held = acquirePartial(app);
            boolean overlayOk = BlankOverlay.show(app);
            ProjectorTools.setScreenOffTimeout(app, Integer.MAX_VALUE);
            ProjectorTools.setRawBrightness(app, 0);
            State.log(app, "power restore blank standby reason="
                    + reason + " overlay=" + overlayOk
                    + " partial=" + held);
            return;
        }
        if (!interactive) {
            boolean held = acquirePartial(app);
            State.log(app, "power restore standby keepalive reason="
                    + reason + " state=" + state + " partial=" + held
                    + " wifi=" + wifiLockHeld());
            return;
        }
        if (ageMs > 10000L && !keyguardLocked(app)
                && brightnessVerified(app)) {
            State.setPowerState(app, "awake", "restore",
                    "interactive_observed_after_standby");
            ensureNoUnlock(app, "restore-interactive");
            releasePartial(app, "restore-interactive");
            releaseScreenWake();
            State.log(app, "power restore reconciled awake reason="
                    + reason);
        }
    }
}
