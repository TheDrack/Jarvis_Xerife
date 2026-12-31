package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;

/** Persistent local state: LAN token, HUD message, pending approval request. */
final class State {
    private static final String PREFS = "jarvis_launcher";
    private static final String KEY_TOKEN = "lan_token";
    private static final String KEY_HELPER_SECRET = "input_helper_secret";
    private static final String KEY_MESSAGE = "hud_message";
    private static final String KEY_MESSAGE_TS = "hud_message_ts";
    private static final String KEY_PENDING = "pending_request";
    private static final String KEY_PENDING_TS = "pending_request_ts";
    private static final String KEY_APPROVAL_KIND = "approval_kind";
    private static final String KEY_APPROVAL_PACKAGE = "approval_package";
    private static final String KEY_APPROVAL_LABEL = "approval_label";
    private static final String KEY_APPROVAL_STATUS = "approval_status";
    private static final String KEY_APPROVAL_TS = "approval_ts";
    private static final String KEY_LAST_OPEN = "last_open_app";
    private static final String KEY_LAST_OPEN_TS = "last_open_app_ts";
    private static final String KEY_REMOTE_TEST = "remote_test_last";
    private static final String KEY_REMOTE_TEST_TS = "remote_test_last_ts";
    private static final String KEY_OVERLAY = "overlay_hud_enabled";
    private static final String KEY_POWER_STATE = "power_state";
    private static final String KEY_POWER_TS = "power_ts";
    private static final String KEY_POWER_ACTION = "power_last_action";
    private static final String KEY_POWER_RESULT = "power_last_result";
    private static final String KEY_POWER_KEYGUARD_BY_JARVIS =
            "power_keyguard_disabled_by_jarvis";
    private static final String KEY_KEYGUARD_NO_UNLOCK_DESIRED =
            "keyguard_no_unlock_desired";
    private static final String KEY_KEYGUARD_POLICY_RESULT =
            "keyguard_disabled_policy_result";
    private static final String KEY_KEYGUARD_POLICY_TS =
            "keyguard_disabled_policy_ts";
    private static final String KEY_WAKE_DISMISS_RESULT =
            "wake_dismiss_result";
    private static final String KEY_WAKE_DISMISS_TS = "wake_dismiss_ts";
    private static final String KEY_WAKE_EFFECTIVE_BRIGHTNESS =
            "wake_effective_brightness";
    private static final String KEY_WAKE_VERIFIED = "wake_verified";
    private static final String KEY_WAKE_VERIFIED_TS = "wake_verified_ts";
    private static final String KEY_STANDBY_MODE = "standby_mode";
    private static final String KEY_STANDBY_SAVED_BRIGHTNESS =
            "standby_saved_brightness";
    private static final String KEY_STANDBY_SAVED_BRIGHTNESS_MODE =
            "standby_saved_brightness_mode";
    private static final String KEY_STANDBY_SAVED_TIMEOUT =
            "standby_saved_screen_off_timeout";
    private static final String KEY_LOG = "agent_log";
    private static final String KEY_ADB_CLOSE_KILLS_HELPER =
            "adb_close_kills_helper";
    private static final String KEY_PROJ_PRESET = "projector_preset";
    private static final String KEY_PROJ_ZOOM = "projector_zoom";
    private static final String KEY_PROJ_OX = "projector_offset_x";
    private static final String KEY_PROJ_OY = "projector_offset_y";
    private static final String KEY_PROJ_BRIGHT = "projector_brightness";
    private static final String KEY_PRODUCT_MODE = "product_mode";
    private static final String KEY_RECOVERY_REQUEST_TS =
            "pair_recovery_request_ts";
    // Unambiguous alphabet (no 0/O, 1/I/L) so the token can be read off the projector screen.
    private static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final int TOKEN_LENGTH = 12; // ~59 bits, plus per-IP rate limiting

    private State() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * Modo dono x cliente (31/12/2026). Resolvido uma vez e
     * gravado: aparelho que ja tinha token permanente antes
     * desta versao (o do Comandante) fica dono, sem mudar nada;
     * aparelho novo nasce cliente, o padrao de entrega. A
     * resolucao acontece antes de gerar token novo, para uma
     * instalacao fresca nunca nascer dona por acidente.
     */
    static synchronized String productMode(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String stored = p.getString(KEY_PRODUCT_MODE, null);
        if (ProductMode.isValid(stored)) return stored;
        String existing = p.getString(KEY_TOKEN, null);
        String mode = ProductMode.resolve(stored,
                existing != null && existing.length() >= 8);
        p.edit().putString(KEY_PRODUCT_MODE, mode).commit();
        return mode;
    }

    static boolean isOwnerMode(Context ctx) {
        return ProductMode.isOwner(productMode(ctx));
    }

    /**
     * Grava transicao de modo. So a tela fisica do projetor
     * chama isto, apos o desafio de presenca de ProductMode;
     * nao existe rota LAN para transicao.
     */
    static synchronized void setProductMode(Context ctx, String mode) {
        if (!ProductMode.isValid(mode)) return;
        prefs(ctx).edit().putString(KEY_PRODUCT_MODE, mode).commit();
        log(ctx, "product_mode_changed mode=" + mode
                + " via=physical_screen");
    }

    static long recoveryRequestTs(Context ctx) {
        return prefs(ctx).getLong(KEY_RECOVERY_REQUEST_TS, 0L);
    }

    static void setRecoveryRequestTs(Context ctx, long ts) {
        prefs(ctx).edit().putLong(KEY_RECOVERY_REQUEST_TS, ts).commit();
    }

    /** Token generated on first use, stored only on the device. */
    static synchronized String token(Context ctx) {
        String t = prefs(ctx).getString(KEY_TOKEN, null);
        if (t == null || t.length() < 8) {
            // Resolve o modo ANTES de gerar: instalacao fresca
            // nasce cliente; token novo nao vira prova de dono.
            productMode(ctx);
            t = generate();
            prefs(ctx).edit().putString(KEY_TOKEN, t).apply();
        }
        return t;
    }

    static synchronized String rotateToken(Context ctx) {
        String t = generate();
        prefs(ctx).edit().putString(KEY_TOKEN, t).apply();
        return t;
    }

    private static String generate() {
        SecureRandom rnd = new SecureRandom();
        StringBuilder sb = new StringBuilder(TOKEN_LENGTH);
        for (int i = 0; i < TOKEN_LENGTH; i++) {
            sb.append(ALPHABET.charAt(rnd.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    /**
     * Local-only secret authenticating the launcher to the shell
     * input helper on loopback UDP. Generated on device, stored in
     * private prefs, never shown, never sent over the LAN and never
     * logged. The bootstrap copies it to a shell-owned 0600 file in
     * /data/local/tmp for the helper process to read.
     */
    static synchronized String helperSecret(Context ctx) {
        String s = prefs(ctx).getString(KEY_HELPER_SECRET, null);
        if (s == null || s.length() < 32) {
            byte[] raw = new byte[24];
            new SecureRandom().nextBytes(raw);
            StringBuilder sb = new StringBuilder();
            for (byte b : raw) sb.append(String.format("%02x", b & 0xff));
            s = sb.toString();
            prefs(ctx).edit().putString(KEY_HELPER_SECRET, s).commit();
        }
        return s;
    }

    /** Proven on this firmware 21/12/2026: closing ADB kills the
     *  shell helper. Remember it so bootstrap never repeats the
     *  close test and buttons never die for that experiment again. */
    static boolean adbCloseKillsHelper(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ADB_CLOSE_KILLS_HELPER, true);
    }

    static void setAdbCloseKillsHelper(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean(KEY_ADB_CLOSE_KILLS_HELPER, v).commit();
    }

    /** Last helper bootstrap outcome, persisted so status after a
     *  reboot/update/process death still says what happened instead
     *  of not_checked. */
    static void setHelperBootstrap(Context ctx, String result, long ts,
            int attempts) {
        prefs(ctx).edit()
                .putString("helper_bootstrap_result", result)
                .putLong("helper_bootstrap_ts", ts)
                .putInt("helper_bootstrap_attempts", attempts)
                .commit();
    }

    static String helperBootstrapResult(Context ctx) {
        return prefs(ctx).getString("helper_bootstrap_result",
                "not_checked");
    }

    static long helperBootstrapTs(Context ctx) {
        return prefs(ctx).getLong("helper_bootstrap_ts", 0L);
    }

    static int helperBootstrapAttempts(Context ctx) {
        return prefs(ctx).getInt("helper_bootstrap_attempts", 0);
    }

    static boolean tokenMatches(Context ctx, String presented) {
        if (presented == null) return false;
        String expected = token(ctx);
        if (presented.length() != expected.length()) return false;
        int diff = 0;
        for (int i = 0; i < expected.length(); i++) {
            diff |= expected.charAt(i) ^ presented.charAt(i);
        }
        return diff == 0;
    }

    static void setMessage(Context ctx, String text) {
        prefs(ctx).edit()
                .putString(KEY_MESSAGE, text == null ? "" : text)
                .putLong(KEY_MESSAGE_TS, System.currentTimeMillis())
                .apply();
    }

    static String message(Context ctx) {
        return prefs(ctx).getString(KEY_MESSAGE, "");
    }

    static long messageTs(Context ctx) {
        return prefs(ctx).getLong(KEY_MESSAGE_TS, 0L);
    }

    /** Irreversible actions are only registered here; nothing executes them. */
    static void setPendingRequest(Context ctx, String text) {
        prefs(ctx).edit()
                .putString(KEY_PENDING, text == null ? "" : text)
                .putLong(KEY_PENDING_TS, System.currentTimeMillis())
                .apply();
    }

    static String pendingRequest(Context ctx) {
        return prefs(ctx).getString(KEY_PENDING, "");
    }

    static long pendingTs(Context ctx) {
        return prefs(ctx).getLong(KEY_PENDING_TS, 0L);
    }

    /**
     * Structured approval shown as a card in Jarvis itself. The LAN request
     * only registers this state and brings Jarvis to the front; the official
     * Android flow is opened later, from the visible Activity, after the
     * user taps Aprovar on the projector screen.
     */
    static void setApproval(Context ctx, String kind, String pkg, String label,
                            String status) {
        prefs(ctx).edit()
                .putString(KEY_APPROVAL_KIND, kind == null ? "" : kind)
                .putString(KEY_APPROVAL_PACKAGE, pkg == null ? "" : pkg)
                .putString(KEY_APPROVAL_LABEL, label == null ? "" : label)
                .putString(KEY_APPROVAL_STATUS,
                        status == null ? "awaiting_approval" : status)
                .putLong(KEY_APPROVAL_TS, System.currentTimeMillis())
                .apply();
    }

    static void setApprovalStatus(Context ctx, String status) {
        prefs(ctx).edit()
                .putString(KEY_APPROVAL_STATUS, status == null ? "" : status)
                .putLong(KEY_APPROVAL_TS, System.currentTimeMillis())
                .apply();
    }

    static void clearApproval(Context ctx) {
        prefs(ctx).edit()
                .remove(KEY_APPROVAL_KIND)
                .remove(KEY_APPROVAL_PACKAGE)
                .remove(KEY_APPROVAL_LABEL)
                .remove(KEY_APPROVAL_STATUS)
                .remove(KEY_APPROVAL_TS)
                .apply();
    }

    static String approvalKind(Context ctx) {
        return prefs(ctx).getString(KEY_APPROVAL_KIND, "");
    }

    static String approvalPackage(Context ctx) {
        return prefs(ctx).getString(KEY_APPROVAL_PACKAGE, "");
    }

    static String approvalLabel(Context ctx) {
        return prefs(ctx).getString(KEY_APPROVAL_LABEL, "");
    }

    static String approvalStatus(Context ctx) {
        return prefs(ctx).getString(KEY_APPROVAL_STATUS, "");
    }

    static long approvalTs(Context ctx) {
        return prefs(ctx).getLong(KEY_APPROVAL_TS, 0L);
    }

    /**
     * Last open_app outcome, persisted so a process death during launch is
     * still visible afterwards instead of a false "ok". Format is a compact
     * pipe-separated record: status|package|label|detail. No secrets.
     */
    static void setLastOpen(Context ctx, String status, String pkg, String label,
                            String detail) {
        String clean = (status + "|" + safe(pkg) + "|" + safe(label) + "|" + safe(detail))
                .replaceAll("[\\p{Cntrl}]", " ");
        prefs(ctx).edit()
                .putString(KEY_LAST_OPEN, clean)
                .putLong(KEY_LAST_OPEN_TS, System.currentTimeMillis())
                .apply();
    }

    static String lastOpen(Context ctx) {
        return prefs(ctx).getString(KEY_LAST_OPEN, "");
    }

    static long lastOpenTs(Context ctx) {
        return prefs(ctx).getLong(KEY_LAST_OPEN_TS, 0L);
    }

    /**
     * Last physical-remote event captured on the "Teste do controle"
     * screen (keyCode/scanCode/device/source). Persisted so the agent can
     * read it back through the authenticated /status after a single OK
     * press, instead of the user reading codes off the projector screen.
     * Input-device identity only; no secrets.
     */
    static void setRemoteTest(Context ctx, String record) {
        String clean = (record == null ? "" : record)
                .replaceAll("[\\p{Cntrl}]", " ");
        prefs(ctx).edit()
                .putString(KEY_REMOTE_TEST, clean)
                .putLong(KEY_REMOTE_TEST_TS, System.currentTimeMillis())
                .apply();
    }

    static String remoteTest(Context ctx) {
        return prefs(ctx).getString(KEY_REMOTE_TEST, "");
    }

    static long remoteTestTs(Context ctx) {
        return prefs(ctx).getLong(KEY_REMOTE_TEST_TS, 0L);
    }

    static void setOverlayEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_OVERLAY, enabled).apply();
    }

    static boolean overlayEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_OVERLAY, false);
    }

    /**
     * Standby/wake state (v4.18), committed synchronously: if the
     * process dies while the display is off, the next service start
     * must know it is in standby so it can restore the network
     * keepalive without turning the screen on by surprise.
     * States: awake, standby_requested, standby, wake_requested,
     * wake_unconfirmed.
     */
    static void setPowerState(Context ctx, String state, String action,
            String result) {
        prefs(ctx).edit()
                .putString(KEY_POWER_STATE,
                        state == null || state.isEmpty() ? "awake" : state)
                .putLong(KEY_POWER_TS, System.currentTimeMillis())
                .putString(KEY_POWER_ACTION, action == null ? "" : action)
                .putString(KEY_POWER_RESULT, result == null ? "" : result)
                .commit();
    }

    static String powerState(Context ctx) {
        return prefs(ctx).getString(KEY_POWER_STATE, "awake");
    }

    static long powerTs(Context ctx) {
        return prefs(ctx).getLong(KEY_POWER_TS, 0L);
    }

    static String powerLastAction(Context ctx) {
        return prefs(ctx).getString(KEY_POWER_ACTION, "");
    }

    static String powerLastResult(Context ctx) {
        return prefs(ctx).getString(KEY_POWER_RESULT, "");
    }

    static void setPowerKeyguardDisabledByJarvis(Context ctx,
            boolean disabled) {
        prefs(ctx).edit()
                .putBoolean(KEY_POWER_KEYGUARD_BY_JARVIS, disabled)
                .commit();
    }

    static boolean powerKeyguardDisabledByJarvis(Context ctx) {
        return prefs(ctx).getBoolean(KEY_POWER_KEYGUARD_BY_JARVIS, false);
    }

    /**
     * No-unlock policy (v4.45): the projector must never present a
     * swipe/unlock screen. Desired defaults to true; the LAN
     * keyguard_enable action is the explicit reversible rollback.
     * The last DevicePolicyManager.setKeyguardDisabled return value
     * is persisted because Android exposes no getter for it.
     */
    static void setKeyguardNoUnlockDesired(Context ctx, boolean desired) {
        prefs(ctx).edit()
                .putBoolean(KEY_KEYGUARD_NO_UNLOCK_DESIRED, desired)
                .commit();
    }

    static boolean keyguardNoUnlockDesired(Context ctx) {
        return prefs(ctx).getBoolean(KEY_KEYGUARD_NO_UNLOCK_DESIRED, true);
    }

    static void setKeyguardPolicyResult(Context ctx, String result) {
        prefs(ctx).edit()
                .putString(KEY_KEYGUARD_POLICY_RESULT,
                        result == null ? "" : result)
                .putLong(KEY_KEYGUARD_POLICY_TS,
                        System.currentTimeMillis())
                .commit();
    }

    static String keyguardPolicyResult(Context ctx) {
        return prefs(ctx).getString(KEY_KEYGUARD_POLICY_RESULT, "");
    }

    static long keyguardPolicyTs(Context ctx) {
        return prefs(ctx).getLong(KEY_KEYGUARD_POLICY_TS, 0L);
    }

    /**
     * Verifiable wake evidence (v4.20). Interactive alone proved
     * insufficient on the HY320: the keyguard could keep effective
     * brightness at the floor while Android/DRM already reported ON.
     * Persist dismiss outcome, effective brightness and the final
     * verification synchronously so status/log survive process death.
     */
    static void setWakeDismissResult(Context ctx, String result) {
        prefs(ctx).edit()
                .putString(KEY_WAKE_DISMISS_RESULT,
                        result == null ? "" : result)
                .putLong(KEY_WAKE_DISMISS_TS,
                        System.currentTimeMillis())
                .commit();
    }

    static String wakeDismissResult(Context ctx) {
        return prefs(ctx).getString(KEY_WAKE_DISMISS_RESULT, "");
    }

    static long wakeDismissTs(Context ctx) {
        return prefs(ctx).getLong(KEY_WAKE_DISMISS_TS, 0L);
    }

    static void setWakeVerification(Context ctx, boolean verified,
            float effectiveBrightness) {
        prefs(ctx).edit()
                .putBoolean(KEY_WAKE_VERIFIED, verified)
                .putFloat(KEY_WAKE_EFFECTIVE_BRIGHTNESS,
                        effectiveBrightness)
                .putLong(KEY_WAKE_VERIFIED_TS,
                        System.currentTimeMillis())
                .commit();
    }

    static boolean wakeVerified(Context ctx) {
        return prefs(ctx).getBoolean(KEY_WAKE_VERIFIED, false);
    }

    static float wakeEffectiveBrightness(Context ctx) {
        return prefs(ctx).getFloat(KEY_WAKE_EFFECTIVE_BRIGHTNESS, -1f);
    }

    static long wakeVerifiedTs(Context ctx) {
        return prefs(ctx).getLong(KEY_WAKE_VERIFIED_TS, 0L);
    }

    /**
     * Blank standby (v4.21): display settings saved before blanking,
     * committed synchronously so a process death mid-standby can
     * re-blank on service start and wake can restore exactly what
     * was there. standby_mode is "blank" for the overlay route;
     * empty means no blank standby in progress.
     */
    static void setStandbySaved(Context ctx, String mode, int brightness,
            int brightnessMode, int screenOffTimeout) {
        prefs(ctx).edit()
                .putString(KEY_STANDBY_MODE, mode == null ? "" : mode)
                .putInt(KEY_STANDBY_SAVED_BRIGHTNESS, brightness)
                .putInt(KEY_STANDBY_SAVED_BRIGHTNESS_MODE, brightnessMode)
                .putInt(KEY_STANDBY_SAVED_TIMEOUT, screenOffTimeout)
                .commit();
    }

    static void clearStandbySaved(Context ctx) {
        prefs(ctx).edit()
                .putString(KEY_STANDBY_MODE, "")
                .commit();
    }

    static String standbyMode(Context ctx) {
        return prefs(ctx).getString(KEY_STANDBY_MODE, "");
    }

    static int standbySavedBrightness(Context ctx) {
        return prefs(ctx).getInt(KEY_STANDBY_SAVED_BRIGHTNESS, 230);
    }

    static int standbySavedBrightnessMode(Context ctx) {
        return prefs(ctx).getInt(KEY_STANDBY_SAVED_BRIGHTNESS_MODE, 0);
    }

    static int standbySavedTimeout(Context ctx) {
        return prefs(ctx).getInt(KEY_STANDBY_SAVED_TIMEOUT, 600000);
    }

    /** Audit log of named remote commands. Never contains the token. */
    static synchronized void log(Context ctx, String event) {
        String clean = (System.currentTimeMillis() + " " +
                (event == null ? "" : event)).replaceAll("[\\p{Cntrl}]", " ");
        String old = prefs(ctx).getString(KEY_LOG, "");
        String next = old.isEmpty() ? clean : old + "\n" + clean;
        String[] lines = next.split("\n");
        if (lines.length > 200) {
            StringBuilder sb = new StringBuilder();
            for (int i = lines.length - 200; i < lines.length; i++) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(lines[i]);
            }
            next = sb.toString();
        }
        // commit, not apply: the log must survive the process
        // being killed right after the event it records.
        prefs(ctx).edit().putString(KEY_LOG, next).commit();
    }

    static String logTail(Context ctx, int maxLines) {
        String all = prefs(ctx).getString(KEY_LOG, "");
        if (all.isEmpty()) return "";
        String[] lines = all.split("\n");
        int from = Math.max(0, lines.length - Math.max(1, Math.min(maxLines, 200)));
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < lines.length; i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    /** Projector preset: digital zoom/alignment for the Jarvis interface
     *  plus a brightness target. Hardware keystone/focus/optical zoom are
     *  manufacturer controls and are not stored or faked here. */
    static void setProjectorPreset(Context ctx, String name, float zoom,
                                   int offsetX, int offsetY, int brightness) {
        prefs(ctx).edit()
                .putString(KEY_PROJ_PRESET, name == null || name.isEmpty() ? "parede" : name)
                .putFloat(KEY_PROJ_ZOOM, Math.max(0.70f, Math.min(1.20f, zoom)))
                .putInt(KEY_PROJ_OX, Math.max(-120, Math.min(120, offsetX)))
                .putInt(KEY_PROJ_OY, Math.max(-80, Math.min(80, offsetY)))
                .putInt(KEY_PROJ_BRIGHT, Math.max(-1, Math.min(255, brightness)))
                .apply();
    }

    static String projectorPreset(Context ctx) {
        return prefs(ctx).getString(KEY_PROJ_PRESET, "parede");
    }

    static float projectorZoom(Context ctx) {
        return prefs(ctx).getFloat(KEY_PROJ_ZOOM, 1.0f);
    }

    static int projectorOffsetX(Context ctx) {
        return prefs(ctx).getInt(KEY_PROJ_OX, 0);
    }

    static int projectorOffsetY(Context ctx) {
        return prefs(ctx).getInt(KEY_PROJ_OY, 0);
    }

    static int projectorBrightness(Context ctx) {
        return prefs(ctx).getInt(KEY_PROJ_BRIGHT, -1);
    }

    /**
     * Tutorial/Ajuda para leigos (v4.69): passo atual, se a primeira
     * abertura já ofereceu o tutorial (para nunca prender a Home de
     * novo), conclusão e tarefas práticas já confirmadas (ids
     * separados por vírgula). Progresso local, sem segredos; apagar o
     * progresso não rearma a oferta automática da primeira abertura.
     */
    static int tutorialStep(Context ctx) {
        return Math.max(0, prefs(ctx).getInt("tutorial_step", 0));
    }

    static void setTutorialStep(Context ctx, int step) {
        prefs(ctx).edit()
                .putInt("tutorial_step", Math.max(0, step))
                .putLong("tutorial_updated_ts", System.currentTimeMillis())
                .apply();
    }

    static boolean tutorialOffered(Context ctx) {
        return prefs(ctx).getBoolean("tutorial_offered", false);
    }

    static void setTutorialOffered(Context ctx) {
        prefs(ctx).edit().putBoolean("tutorial_offered", true).commit();
    }

    static boolean tutorialCompleted(Context ctx) {
        return prefs(ctx).getBoolean("tutorial_completed", false);
    }

    static void setTutorialCompleted(Context ctx, boolean done) {
        prefs(ctx).edit().putBoolean("tutorial_completed", done).apply();
    }

    static boolean tutorialTaskDone(Context ctx, String stepId) {
        if (stepId == null || stepId.isEmpty()) return false;
        String all = prefs(ctx).getString("tutorial_tasks_done", "");
        for (String id : all.split(",")) {
            if (stepId.equals(id)) return true;
        }
        return false;
    }

    static void setTutorialTaskDone(Context ctx, String stepId,
                                    boolean done) {
        if (stepId == null || stepId.isEmpty()) return;
        String all = prefs(ctx).getString("tutorial_tasks_done", "");
        StringBuilder sb = new StringBuilder();
        for (String id : all.split(",")) {
            if (id.isEmpty() || stepId.equals(id)) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(id);
        }
        if (done) {
            if (sb.length() > 0) sb.append(',');
            sb.append(stepId);
        }
        prefs(ctx).edit()
                .putString("tutorial_tasks_done", sb.toString())
                .putLong("tutorial_updated_ts", System.currentTimeMillis())
                .apply();
    }

    /** Repetir/apagar progresso: volta ao passo 0 sem reoferecer
     *  sozinho na próxima abertura da Home. */
    static void resetTutorial(Context ctx) {
        prefs(ctx).edit()
                .putInt("tutorial_step", 0)
                .putBoolean("tutorial_completed", false)
                .putString("tutorial_tasks_done", "")
                .putBoolean("tutorial_offered", true)
                .putLong("tutorial_updated_ts", System.currentTimeMillis())
                .commit();
    }

    // --- Acessibilidade (paridade MuseDive, 30/12/2026) ---
    // Politica do dono + trace sem conteudo de tela. Nenhum texto de
    // tela, texto digitado, pacote ou coordenada entra no trace.

    static java.util.Set<String> a11yBlockedPackages(Context ctx) {
        return AccessibilityGuard.parsePackageList(
                prefs(ctx).getString("a11y_blocked_packages", ""));
    }

    static java.util.Set<String> a11yKillSwitchPackages(Context ctx) {
        return AccessibilityGuard.parsePackageList(
                prefs(ctx).getString("a11y_kill_switch_packages", ""));
    }

    static void setA11yBlockedPackages(Context ctx, String raw) {
        prefs(ctx).edit().putString("a11y_blocked_packages",
                joinPackages(AccessibilityGuard.parsePackageList(raw))).commit();
    }

    static void setA11yKillSwitchPackages(Context ctx, String raw) {
        prefs(ctx).edit().putString("a11y_kill_switch_packages",
                joinPackages(AccessibilityGuard.parsePackageList(raw))).commit();
    }

    private static String joinPackages(java.util.Set<String> packages) {
        java.util.List<String> sorted = new java.util.ArrayList<String>(packages);
        java.util.Collections.sort(sorted);
        StringBuilder sb = new StringBuilder();
        for (String pkg : sorted) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(pkg);
        }
        return sb.toString();
    }

    static boolean a11yPaused(Context ctx) {
        return prefs(ctx).getBoolean("a11y_paused", false);
    }

    static void setA11yPaused(Context ctx, boolean paused) {
        prefs(ctx).edit().putBoolean("a11y_paused", paused).commit();
    }

    static synchronized void a11yTrace(Context ctx, String command,
                                       String result, long durationMs) {
        String line = AccessibilityGuard.traceLine(
                System.currentTimeMillis(), command, result, durationMs);
        String old = prefs(ctx).getString("a11y_trace", "");
        String next = old.isEmpty() ? line : old + "\n" + line;
        String[] lines = next.split("\n");
        if (lines.length > 100) {
            StringBuilder sb = new StringBuilder();
            for (int i = lines.length - 100; i < lines.length; i++) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(lines[i]);
            }
            next = sb.toString();
        }
        prefs(ctx).edit().putString("a11y_trace", next).commit();
    }

    // Historico de tentativas de botao (31/12/2026): o D-pad nao
    // funcionava e nao havia rastro. Cada aperto registra comando,
    // canal, resultado, erro exato e latencia. Sem token, sem texto
    // digitado, sem coordenada.
    static synchronized void buttonTrace(Context ctx, String command,
                                         String channel, String result,
                                         String error, long durationMs) {
        String line = System.currentTimeMillis()
                + " button=" + safeTrace(command)
                + " channel=" + safeTrace(channel)
                + " result=" + safeTrace(result)
                + " error=" + safeTrace(error)
                + " ms=" + durationMs;
        String old = prefs(ctx).getString("button_trace", "");
        String next = old.isEmpty() ? line : old + "\n" + line;
        String[] lines = next.split("\n");
        if (lines.length > 200) {
            StringBuilder sb = new StringBuilder();
            for (int i = lines.length - 200; i < lines.length; i++) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(lines[i]);
            }
            next = sb.toString();
        }
        prefs(ctx).edit().putString("button_trace", next).commit();
    }

    private static String safeTrace(String s) {
        if (s == null || s.isEmpty()) return "-";
        return s.replaceAll("[\\s\\p{Cntrl}]", "_");
    }

    static String buttonTraceTail(Context ctx, int maxLines) {
        String all = prefs(ctx).getString("button_trace", "");
        if (all.isEmpty()) return "";
        String[] lines = all.split("\n");
        int from = Math.max(0, lines.length - Math.max(1, Math.min(maxLines, 200)));
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < lines.length; i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    static String a11yTraceTail(Context ctx, int maxLines) {
        String all = prefs(ctx).getString("a11y_trace", "");
        if (all.isEmpty()) return "";
        String[] lines = all.split("\n");
        int from = Math.max(0, lines.length - Math.max(1, Math.min(maxLines, 100)));
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < lines.length; i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    // Freio global do agente (auditoria MuseDive): estado persistido
    // consultado antes de input/captura/fala. O servico continua vivo
    // (watchdog obedece ao estado), mas nenhum comando age ate o dono
    // religar explicitamente.
    static boolean agentPaused(Context ctx) {
        return prefs(ctx).getBoolean("agent_paused", false);
    }

    static void setAgentPaused(Context ctx, boolean paused) {
        prefs(ctx).edit().putBoolean("agent_paused", paused).commit();
    }

    private static String safe(String s) {
        return s == null ? "" : s.replace('|', '/');
    }
}
