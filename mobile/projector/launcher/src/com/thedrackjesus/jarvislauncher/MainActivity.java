package com.thedrackjesus.jarvislauncher;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.role.RoleManager;
import android.app.admin.DevicePolicyManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.provider.Settings;
import android.view.inputmethod.InputMethodManager;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.Button;
import android.widget.EditText;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Arrays;
import java.util.Locale;
import java.io.File;
import java.net.InetSocketAddress;
import java.net.Socket;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Jarvis home screen for the HY320 projector: 1024x600 HUD, clock/status,
 * D-pad friendly grid of installed launchable apps. Pure framework views,
 * no dependencies. Long-press / MENU on an app opens its system app-info page
 * (where the user can uninstall bloatware with the remote).
 */
public class MainActivity extends Activity {
    private static final int REQUEST_UNINSTALL = 7001;
    private static final int REQUEST_READ_FILES = 7002;
    private static volatile boolean foreground;
    private static volatile MainActivity instance;
    private static volatile String pendingOpenPackage = "";
    private static volatile String pendingOpenLabel = "";
    private static volatile long pendingOpenTs = 0L;

    static boolean isForeground() {
        return foreground;
    }

    /**
     * Dispatch open_app from the visible Activity when possible. Starting an
     * activity from the foreground-service context is background-blocked on
     * Android 11 even while the launcher is on screen, which is why the
     * Media Center command returned ok in v1.1 but nothing appeared.
     * Confirmation is honest and asynchronous: onPause shortly after the
     * dispatch means another activity took the foreground; no transition
     * within 3s is recorded as unconfirmed, and process death leaves the
     * persisted dispatched record to be marked interrupted on next start.
     */
    static String dispatchOpenApp(Context appContext, final AppCatalog.AppEntry app) {
        final MainActivity activity = instance;
        State.setLastOpen(appContext, "dispatched_unconfirmed",
                app.packageName, app.label, activity != null && foreground
                        ? "activity_dispatch" : "background_dispatch");
        pendingOpenPackage = app.packageName;
        pendingOpenLabel = app.label;
        pendingOpenTs = System.currentTimeMillis();
        if (activity != null && foreground) {
            activity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        activity.startActivity(AppCatalog.launchIntent(activity, app));
                    } catch (Exception e) {
                        State.setLastOpen(activity, "launch_failed",
                                app.packageName, app.label,
                                e.getClass().getSimpleName());
                        activity.toast("Não abriu: " + app.label);
                    }
                }
            });
            activity.handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (app.packageName.equals(pendingOpenPackage) && foreground) {
                        State.setLastOpen(activity, "unconfirmed_no_transition",
                                app.packageName, app.label,
                                "launcher_stayed_foreground_3s");
                        State.setMessage(activity,
                                "Não confirmei a abertura de " + app.label
                                        + ". O firmware pode ter bloqueado.");
                        pendingOpenPackage = "";
                        activity.refreshHeader();
                    }
                }
            }, 3000L);
            return "activity";
        }
        boolean launched = AppCatalog.launch(appContext, app);
        if (!launched) {
            State.setLastOpen(appContext, "launch_failed",
                    app.packageName, app.label, "background_start_failed");
            pendingOpenPackage = "";
            return null;
        }
        return "background";
    }

    /** Open a validated YouTube playlist URL in YouTube TV. */
    static String dispatchOpenYoutubePlaylist(Context appContext,
            final String url) {
        final Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .setPackage("com.google.android.youtube.tv")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        final MainActivity activity = instance;
        State.setLastOpen(appContext, "dispatched_unconfirmed",
                "com.google.android.youtube.tv", "Músicas boas",
                activity != null && foreground
                        ? "activity_dispatch" : "background_dispatch");
        pendingOpenPackage = "com.google.android.youtube.tv";
        pendingOpenLabel = "Músicas boas";
        pendingOpenTs = System.currentTimeMillis();
        try {
            if (activity != null && foreground) {
                activity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        try { activity.startActivity(intent); }
                        catch (Exception e) {
                            State.setLastOpen(activity, "launch_failed",
                                    "com.google.android.youtube.tv",
                                    "Músicas boas",
                                    e.getClass().getSimpleName());
                        }
                    }
                });
                return "activity";
            }
            appContext.startActivity(intent);
            return "background";
        } catch (Exception e) {
            State.setLastOpen(appContext, "launch_failed",
                    "com.google.android.youtube.tv", "Músicas boas",
                    e.getClass().getSimpleName());
            pendingOpenPackage = "";
            return null;
        }
    }

    /** Open a user-created http(s) link shortcut (Remote Atalhos).
     *  YouTube links prefer YouTube TV; anything else goes to the
     *  app that claims the link. Validation lives in LanServer. */
    static String dispatchOpenLink(Context appContext, final String url,
                                   final String label) {
        return dispatchOpenLink(appContext, url, label, "");
    }

    /** Apps that claim this link via VIEW+BROWSABLE (the "Abrir com"
     *  candidates), as "package|label" lines. Empty when none. */
    static java.util.List<String> linkHandlers(Context appContext,
                                               String url) {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            Intent probe = new Intent(Intent.ACTION_VIEW,
                    Uri.parse(url))
                    .addCategory(Intent.CATEGORY_BROWSABLE);
            for (android.content.pm.ResolveInfo ri : appContext
                    .getPackageManager()
                    .queryIntentActivities(probe, 0)) {
                if (ri.activityInfo == null) continue;
                CharSequence label = ri.loadLabel(
                        appContext.getPackageManager());
                out.add(ri.activityInfo.packageName + "|"
                        + (label == null ? ri.activityInfo.packageName
                                : label.toString()));
            }
        } catch (Exception ignored) {}
        return out;
    }

    static String dispatchOpenLink(Context appContext, final String url,
                                   final String label,
                                   final String targetPackage) {
        return dispatchOpenLink(appContext, url, label, targetPackage,
                false);
    }

    static String dispatchOpenLink(Context appContext, final String url,
                                   final String label,
                                   final String targetPackage,
                                   final boolean chooser) {
        Uri uri = Uri.parse(url);
        String host = uri.getHost() == null ? "" : uri.getHost();
        boolean youtube = host.equals("youtube.com")
                || host.endsWith(".youtube.com") || host.equals("youtu.be");
        Intent view = new Intent(Intent.ACTION_VIEW, uri)
                .addCategory(Intent.CATEGORY_BROWSABLE);
        if (chooser) {
            // "Abrir com...": Android lists only apps claiming the
            // link; no package pin, YouTube included.
            if (linkHandlers(appContext, url).isEmpty()) return null;
            final Intent pick = Intent.createChooser(view,
                    "Abrir com\u2026")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            State.setLastOpen(appContext, "dispatched_unconfirmed",
                    "chooser", label, "chooser_dispatch");
            try {
                final MainActivity act = instance;
                if (act != null && foreground) {
                    act.runOnUiThread(new Runnable() {
                        @Override public void run() {
                            try { act.startActivity(pick); }
                            catch (Exception e) {
                                State.setLastOpen(act, "launch_failed",
                                        "chooser", label,
                                        e.getClass().getSimpleName());
                            }
                        }
                    });
                    return "chooser_activity";
                }
                appContext.startActivity(pick);
                return "chooser_background";
            } catch (Exception e) {
                State.setLastOpen(appContext, "launch_failed",
                        "chooser", label,
                        e.getClass().getSimpleName());
                return null;
            }
        }
        final Intent intent = view
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | (youtube ? Intent.FLAG_ACTIVITY_CLEAR_TASK : 0));
        if (targetPackage != null && !targetPackage.isEmpty()) {
            intent.setPackage(targetPackage);
        } else if (youtube) {
            intent.setPackage("com.google.android.youtube.tv");
        }
        android.content.pm.ResolveInfo resolved = appContext
                .getPackageManager().resolveActivity(intent, 0);
        if (resolved == null
                || (targetPackage != null && !targetPackage.isEmpty()
                        && resolved.activityInfo != null
                        && "android".equals(
                                resolved.activityInfo.packageName))) {
            // No deep link in the target app (YouCine/Cinegato expose
            // none): caller falls back to open app + search.
            if (targetPackage != null && !targetPackage.isEmpty()) {
                return null;
            }
            intent.setPackage(null);
            if (appContext.getPackageManager().resolveActivity(intent, 0)
                    == null) return null;
        }
        final MainActivity activity = instance;
        State.setLastOpen(appContext, "dispatched_unconfirmed",
                youtube ? "com.google.android.youtube.tv" : host,
                label, activity != null && foreground
                        ? "activity_dispatch" : "background_dispatch");
        try {
            if (activity != null && foreground) {
                activity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        try { activity.startActivity(intent); }
                        catch (Exception e) {
                            State.setLastOpen(activity, "launch_failed",
                                    host, label,
                                    e.getClass().getSimpleName());
                            activity.toast("N\u00e3o abriu: " + label);
                        }
                    }
                });
                return "activity";
            }
            appContext.startActivity(intent);
            return "background";
        } catch (Exception e) {
            State.setLastOpen(appContext, "launch_failed", host, label,
                    e.getClass().getSimpleName());
            return null;
        }
    }

    /** Open an official Android flow (installer/uninstaller) from the
     *  visible launcher; the user confirms there. Returns false when the
     *  launcher is not in front, so LAN callers never claim a false ok. */
    static boolean openOfficialFlow(Context appContext, final Intent intent) {
        final MainActivity activity = instance;
        if (activity == null || !foreground) return false;
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    activity.startActivity(intent);
                } catch (Exception e) {
                    activity.toast("Fluxo oficial indisponível neste firmware");
                }
            }
        });
        return true;
    }

    /**
     * Bring Jarvis itself to the front on a named screen. Approval requests
     * use this instead of firing an official flow from the LAN thread: the
     * user first sees the Jarvis approval card, and only the Aprovar tap on
     * the visible Activity opens the Android uninstaller/installer.
     */
    static boolean bringToFront(Context appContext, final String screen) {
        final MainActivity activity = instance;
        if (activity != null && foreground) {
            activity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    activity.showScreen(screen);
                }
            });
            return true;
        }
        try {
            Intent intent = new Intent(appContext, MainActivity.class)
                    .putExtra("screen", screen)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP
                            | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            appContext.startActivity(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean showApproval(Context appContext) {
        return bringToFront(appContext, "approval");
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<AppCatalog.AppEntry> apps = new ArrayList<>();
    private AppAdapter adapter;
    private TextView clockView;
    private TextView dateView;
    private TextView statusView;
    private TextView messageView;
    private TextView pendingView;
    private GridView grid;
    private Button transmitButton;
    private Button updateButton;
    private String connectPhoneReturn = "settings";
    // QR so com codigo escopado (primeiro uso automatico e
    // recuperacao), mesmo em modo dono: chave-mestra no QR so
    // quando a tela e aberta manualmente na frente do aparelho.
    private boolean connectQrScopedOnly = false;
    // Desafio fisico de transicao de modo (dono x cliente).
    private String modeChallengeCode = "";
    private long modeChallengeTs = 0L;
    private int modeChallengeAttempts = 0;
    private String modeChallengeEntered = "";
    private boolean captureReturnToPrevious;
    private View homeView;
    private String currentScreen = "home";
    // Tutorial/Ajuda (v4.69): passo visível, para onde Sair volta
    // ("home" na primeira abertura, "help" vindo do menu da Ajuda)
    // e as views vivas do passo para confirmação visual/pulso.
    private int tutorialStep;
    private String tutorialReturnTo = "home";
    private TextView tutorialBadgeView;
    private TextView tutorialConfirmView;
    private Button tutorialNextButton;
    private View tutorialPulseView;
    private TextView sectionStatusView;
    private TextView sectionDetailView;
    private TextView remoteTestView;
    private final StringBuilder remoteTestHistory = new StringBuilder();
    // Input hygiene for this projector: low RAM + USB 2.4G remote make the
    // firmware deliver repeated/stale key events while the main thread is
    // busy, which looked like the button clicking itself many times.
    private long lastKeyTs;
    private int lastKeyCode = -1;
    private long lastClickTs;
    private long lastAppsLoadTs;
    private String appsSignature = "";
    private int tickerTicks;
    private long lastFullStatusTs;
    private String cachedFullStatus = "";
    private final SimpleDateFormat clockFmt =
            new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final SimpleDateFormat dateFmt =
            new SimpleDateFormat("EEEE, d 'de' MMMM", new Locale("pt", "BR"));
    private BroadcastReceiver packageReceiver;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            refreshHeader();
            handler.postDelayed(this, 5000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instance = this;
        String last = State.lastOpen(this);
        if (last != null && last.startsWith("dispatched_unconfirmed|")) {
            String[] parts = last.split("\\|", -1);
            State.setLastOpen(this, "interrupted_process_restarted",
                    parts.length > 1 ? parts[1] : "",
                    parts.length > 2 ? parts[2] : "",
                    "process_died_or_recreated_before_confirmation");
        }
        registerPackageReceiver();
        homeView = buildUi();
        setContentView(homeView);
        String requested = getIntent() == null ? null
                : getIntent().getStringExtra("screen");
        if ("transmit".equals(requested)) {
            // Shortcut from the corner box over another app: open the
            // official consent dialog directly, then go back there.
            handler.postDelayed(new Runnable() {
                @Override public void run() { toggleTransmit(true); }
            }, 350L);
        } else if (requested != null && !"home".equals(requested)) {
            showScreen(requested);
        } else if (ProductMode.autoShowConnectScreen(
                AgentAccess.livePairedClients(this))) {
            // Primeiro uso sem controle (31/12/2026): sem nenhum
            // cliente pareado, ninguem tem como apertar botao
            // para abrir o QR. O projetor mostra a tela de
            // conexao sozinho; pareou, sai sozinho. Com cliente
            // pareado, QR segue so sob demanda, nunca fixo.
            connectPhoneReturn = "home";
            connectQrScopedOnly = true;
            showScreen("connect_phone");
        } else if (!State.tutorialOffered(this)
                && State.approvalKind(this).isEmpty()) {
            // Primeira abertura: oferece o tutorial uma única vez.
            // Marca como oferecido ANTES de mostrar, para um processo
            // recriado nunca prender a Home de novo; Home/Voltar/Sair
            // saem na hora e o progresso fica em Configurações →
            // Ajuda / Tutorial. Pedido explícito de tela (aprovação,
            // transmitir, box) e YouTube em frente nunca caem aqui:
            // isto é só onCreate sem tela pedida.
            State.setTutorialOffered(this);
            tutorialReturnTo = "home";
            showScreen("tutorial");
        }
        LauncherService.start(this);
        reloadApps(true);
    }

    @Override
    protected void onDestroy() {
        if (packageReceiver != null) {
            try { unregisterReceiver(packageReceiver); } catch (Exception ignored) {}
            packageReceiver = null;
        }
        super.onDestroy();
    }

    /**
     * Restored/installed apps must appear without leaving the Home: the
     * v4.6 grid only reloaded on resume behind a 60s cache, so packages
     * installed silently by the Device Owner restore never showed while
     * the user stayed on screen. Package broadcasts force a refresh.
     */
    private void registerPackageReceiver() {
        packageReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() { refreshAppsUi(true); }
                }, 600L);
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        filter.addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED);
        filter.addDataScheme("package");
        try { registerReceiver(packageReceiver, filter); } catch (Exception ignored) {}
    }

    private void refreshAppsUi(boolean force) {
        if (!reloadApps(force)) return;
        if ("apps".equals(currentScreen)) showScreen("apps");
        else if ("home".equals(currentScreen)) refreshHeader();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        instance = this;
        String requested = intent == null ? null : intent.getStringExtra("screen");
        if ("transmit".equals(requested)) {
            toggleTransmit(true);
        } else if (requested == null && intent != null
                && intent.hasCategory(Intent.CATEGORY_HOME)
                && ("tutorial".equals(currentScreen)
                        || "help".equals(currentScreen))) {
            // Home físico dentro do tutorial/Ajuda sai para a grade,
            // sempre: o tutorial nunca prende a Home. Se o passo era
            // a prática de Home, confirma e já salva o próximo passo
            // para o Continuar da Ajuda.
            if ("tutorial".equals(currentScreen)
                    && Tutorial.step(tutorialStep).task == Tutorial.TASK_HOME) {
                State.setTutorialTaskDone(this,
                        Tutorial.step(tutorialStep).id, true);
                State.setTutorialStep(this, tutorialStep + 1);
                toast("✓ Isso! Você voltou para a Home. Continue em "
                        + "Configurações → Ajuda / Tutorial.");
            }
            showScreen("home");
        } else if (requested != null && !requested.isEmpty()) {
            showScreen(requested);
        } else if (!State.approvalKind(this).isEmpty()) {
            showScreen("approval");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        instance = this;
        foreground = true;
        LauncherService.start(this);
        // Health pós-atualização: Home de pé + serviço LAN iniciado
        // provam a versão nova; sem isso dentro da janela, a volta
        // ao APK anterior é oferecida (nunca silenciosa).
        LauncherUpdater.markHealthOk(this);
        reloadApps();
        if ("approved_official_open".equals(State.approvalStatus(this))
                && "uninstall".equals(State.approvalKind(this))) {
            // Jarvis is in front again. If the package is gone the official
            // flow finished; if it is still here it was cancelled, hidden by
            // the firmware, or the process died mid-flow. Either way the
            // user lands back on the Jarvis card, not the factory launcher.
            if (!isPackageInstalled(State.approvalPackage(this))) {
                String label = State.approvalLabel(this);
                State.clearApproval(this);
                State.setPendingRequest(this, "");
                State.setMessage(this, label + " desinstalado. Jarvis de volta.");
            } else if (!"approval".equals(currentScreen)) {
                State.setApprovalStatus(this, "awaiting_approval");
            }
        }
        // A pending approval must greet the user in Jarvis, never leave them
        // on the factory launcher wondering where the confirmation went.
        if (!State.approvalKind(this).isEmpty()
                && !"approval".equals(currentScreen)
                && !"approved_official_open".equals(State.approvalStatus(this))) {
            showScreen("approval");
            return;
        }
        if ("tutorial".equals(currentScreen)) {
            // Volta de uma prática que saiu do Jarvis (YouTube):
            // reconstrói o passo para o ✓/progresso refletirem o
            // que ficou salvo, em vez do selo antigo pulsando.
            showTutorialStep(tutorialStep);
            handler.removeCallbacks(ticker);
            handler.postDelayed(ticker, 5000L);
            return;
        }
        refreshHeader();
        handler.removeCallbacks(ticker);
        handler.postDelayed(ticker, 5000L);
        if ("home".equals(currentScreen) && grid != null && !apps.isEmpty()) {
            grid.requestFocus();
            if (grid.getSelectedItemPosition() < 0) grid.setSelection(0);
        }
    }

    @Override
    protected void onPause() {
        foreground = false;
        handler.removeCallbacks(ticker);
        stopTutorialPulse();
        if (!pendingOpenPackage.isEmpty()
                && System.currentTimeMillis() - pendingOpenTs < 6000L) {
            State.setLastOpen(this, "confirmed_foreground_transition",
                    pendingOpenPackage, pendingOpenLabel,
                    "launcher_paused_after_dispatch");
            pendingOpenPackage = "";
        }
        super.onPause();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_UNINSTALL) {
            String pkg = State.approvalPackage(this);
            String label = State.approvalLabel(this);
            if (!pkg.isEmpty() && !isPackageInstalled(pkg)) {
                State.clearApproval(this);
                State.setPendingRequest(this, "");
                State.setMessage(this, label + " desinstalado. Jarvis de volta.");
                lastAppsLoadTs = 0L;
                reloadApps();
                showScreen("apps");
            } else {
                // Cancelled or firmware hid the confirmation: back to the
                // Jarvis approval card with a clear retry/refuse choice.
                State.setApprovalStatus(this, "awaiting_approval");
                State.setMessage(this,
                        "Desinstalação de " + label + " não concluída. "
                                + "Aprove de novo ou recuse no cartão Jarvis.");
                showScreen("approval");
            }
            return;
        }
        if (requestCode == CaptureManager.REQUEST_CODE) {
            boolean ok = false;
            if (resultCode == RESULT_OK && data != null) {
                ok = CaptureManager.start(this, resultCode, data);
            }
            State.setPendingRequest(this, "");
            State.log(this, "transmit_shortcut_result active=" + ok
                    + " return_previous=" + captureReturnToPrevious);
            toast(ok ? "Transmissão ativa"
                    : "Transmissão desligada (não autorizada)");
            refreshHeader();
            OverlayHud.showHandle(this);
            if (captureReturnToPrevious) {
                captureReturnToPrevious = false;
                // Back to the app that was in front (YouTube etc.);
                // Jarvis stays Home behind it, capture keeps running.
                moveTaskToBack(true);
            } else if (!"home".equals(currentScreen)) {
                showScreen(currentScreen);
            }
        }
    }

    /**
     * Drop repeated and stale input before it reaches the UI: hardware
     * auto-repeat (repeatCount > 0) for navigation/OK, and identical keys
     * arriving faster than a human remote press (<90ms) are discarded.
     * Every accepted event is timestamped; nothing queues up behind a
     * busy main thread to fire later in a burst.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if ("remote_test".equals(currentScreen)) {
            // Capture the raw physical event before any debounce: this is
            // the evidence for the YouCine OK fix. BACK is the way out and
            // is not captured; every other key is shown, persisted for
            // /status, and consumed so it cannot click anything behind.
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK
                    && event.getAction() == KeyEvent.ACTION_DOWN) {
                showScreen("home");
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                recordRemoteKey(event);
            }
            return true;
        }
        if ("tutorial".equals(currentScreen)
                && Tutorial.step(tutorialStep).task == Tutorial.TASK_VOLUME
                && (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP
                        || event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            // Prática de volume: a tecla física ajusta de verdade
            // (com a barrinha do sistema) e confirma na tela. Fora
            // deste passo, volume segue o caminho normal.
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                adjustVolume(event.getKeyCode()
                        == KeyEvent.KEYCODE_VOLUME_UP ? 1 : -1);
                markTutorialTaskDone(true);
            }
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN
                && event.getKeyCode() == KeyEvent.KEYCODE_MENU
                && event.getRepeatCount() == 0) {
            // Physical way into the corner shortcut box from Jarvis
            // screens. Over other apps the "≡ J" pill is the entry.
            OverlayHud.toggle(this);
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            boolean nav = code == KeyEvent.KEYCODE_DPAD_UP
                    || code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_DPAD_LEFT
                    || code == KeyEvent.KEYCODE_DPAD_RIGHT
                    || code == KeyEvent.KEYCODE_DPAD_CENTER
                    || code == KeyEvent.KEYCODE_ENTER
                    || code == KeyEvent.KEYCODE_BACK
                    || code == KeyEvent.KEYCODE_MENU;
            if (nav) {
                long now = System.currentTimeMillis();
                if (event.getRepeatCount() > 0) return true;
                if (code == lastKeyCode && now - lastKeyTs < 90L) return true;
                lastKeyCode = code;
                lastKeyTs = now;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /** Click debounce shared by footer/section buttons. */
    private boolean clickAccepted() {
        long now = System.currentTimeMillis();
        if (now - lastClickTs < 250L) return false;
        lastClickTs = now;
        return true;
    }

    // ------------------------------------------------- Teste do controle
    // YouCine only toggles pause on DPAD_CENTER (injected key proved it),
    // while the physical remote OK does not pause it and Cinegato accepts
    // both. This screen captures exactly what the physical OK delivers --
    // key, mouse click, or something else -- before any keylayout change.

    private View buildRemoteTestScreen() {
        int pad = dp(20);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(7, 13, 26));
        root.setPadding(pad, dp(14), pad, dp(12));
        root.setFocusable(true);
        root.setFocusableInTouchMode(true);

        TextView title = new TextView(this);
        title.setText("Teste do controle");
        title.setTextSize(30);
        title.setTextColor(Color.rgb(0, 200, 255));
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        root.addView(title);

        TextView instruction = new TextView(this);
        instruction.setText("Aperte o OK do controle uma vez.\n"
                + "Eu capturo o código exato e leio daqui, você não precisa anotar nada.\n"
                + "Depois aperte VOLTAR para sair. Nenhuma tecla clica em nada nesta tela.");
        instruction.setTextSize(19);
        instruction.setTextColor(Color.WHITE);
        instruction.setPadding(0, dp(10), 0, dp(10));
        root.addView(instruction);

        remoteTestView = new TextView(this);
        remoteTestView.setTextSize(17);
        remoteTestView.setTextColor(Color.rgb(140, 255, 190));
        String last = State.remoteTest(this);
        remoteTestView.setText(last.isEmpty()
                ? "Aguardando o OK..."
                : "Última captura guardada:\n" + last
                        + "\n\nAperte OK de novo para capturar outra vez.");
        ScrollView scroll = new ScrollView(this);
        scroll.addView(remoteTestView);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private void showRemoteCapture(String record, String verdict) {
        State.setRemoteTest(this, record);
        String line = record + "\n→ " + verdict;
        if (remoteTestHistory.length() > 0) remoteTestHistory.insert(0, "\n\n");
        remoteTestHistory.insert(0, line);
        // Keep only the newest few captures on screen (low-RAM projector).
        String shown = remoteTestHistory.toString();
        int cuts = 0;
        for (int i = 0; i < shown.length() && cuts < 4; i++) {
            if (shown.startsWith("\n\n", i)) cuts++;
            if (cuts == 4) { shown = shown.substring(0, i); break; }
        }
        remoteTestHistory.setLength(0);
        remoteTestHistory.append(shown);
        if (remoteTestView != null) {
            remoteTestView.setText(shown
                    + "\n\nCapturado e guardado. VOLTAR sai da tela.");
        }
        toast("Controle capturado");
    }

    private static String deviceInfo(InputDevice device, int deviceId) {
        if (device == null) return "deviceId=" + deviceId + " device=desconhecido";
        return "deviceId=" + deviceId
                + " nome=" + device.getName()
                + " vendor=0x" + Integer.toHexString(device.getVendorId())
                + " product=0x" + Integer.toHexString(device.getProductId())
                + " descriptor=" + device.getDescriptor();
    }

    private void recordRemoteKey(KeyEvent event) {
        int code = event.getKeyCode();
        String name = KeyEvent.keyCodeToString(code);
        String record = "keyCode=" + code + " (" + name + ")"
                + " scanCode=" + event.getScanCode()
                + " action=DOWN repeat=" + event.getRepeatCount()
                + " source=0x" + Integer.toHexString(event.getSource())
                + " " + deviceInfo(event.getDevice(), event.getDeviceId());
        String verdict;
        if (code == KeyEvent.KEYCODE_DPAD_CENTER) {
            verdict = "OK já chega como DPAD_CENTER; o problema do YouCine seria foco/player, não remapeamento.";
        } else if (code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER
                || code == KeyEvent.KEYCODE_BUTTON_A) {
            verdict = "OK não chega como DPAD_CENTER: dá para remapear esta tecla para DPAD_CENTER de forma reversível.";
        } else {
            verdict = "Tecla capturada; com este código eu decido o remapeamento seguro.";
        }
        showRemoteCapture(record, verdict);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if ("remote_test".equals(currentScreen)
                && (event.getActionMasked() == MotionEvent.ACTION_BUTTON_PRESS
                    || event.getActionMasked() == MotionEvent.ACTION_DOWN)) {
            recordRemoteMotion(event);
            return true;
        }
        return super.dispatchGenericMotionEvent(event);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if ("remote_test".equals(currentScreen)
                && event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            recordRemoteMotion(event);
            return true;
        }
        return super.dispatchTouchEvent(event);
    }

    private void recordRemoteMotion(MotionEvent event) {
        String record = "clique/toque action=" + event.getActionMasked()
                + " buttonState=0x" + Integer.toHexString(event.getButtonState())
                + " toolType=" + event.getToolType(0)
                + " source=0x" + Integer.toHexString(event.getSource())
                + " " + deviceInfo(event.getDevice(), event.getDeviceId());
        showRemoteCapture(record,
                "OK chega como clique, não como tecla: não remapeio o clique global; uso um botão sobressalente para DPAD_CENTER.");
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            // Shed what we can before the firmware kills us: own cache and
            // the app icon list. State/token are tiny and stay.
            clearOwnCache();
            // Keep the visible grid: clearing it left an empty Home until
            // the next resume. Icons are small; the list stays.
            lastAppsLoadTs = 0L;
        }
    }

    @Override
    public void onBackPressed() {
        if ("tutorial".equals(currentScreen)) {
            // Voltar físico = passo anterior; no primeiro passo sai
            // para onde o tutorial foi aberto (Home ou Ajuda).
            if (tutorialStep > 0) {
                showTutorialStep(tutorialStep - 1);
            } else {
                showScreen(tutorialReturnTo);
            }
            return;
        }
        if ("connect_phone".equals(currentScreen)) {
            showScreen(connectPhoneReturn);
            return;
        }
        if ("help".equals(currentScreen)) {
            showScreen("settings");
            return;
        }
        if ("approval".equals(currentScreen)) {
            rejectApproval();
            return;
        }
        if (currentScreen.startsWith("dir:")) {
            File current = new File(currentScreen.substring(4));
            File parent = current.getParentFile();
            String root = Environment.getExternalStorageDirectory()
                    .getAbsolutePath();
            if (parent != null && parent.getAbsolutePath().startsWith(root)
                    && !current.getAbsolutePath().equals(root)) {
                showScreen("dir:" + parent.getAbsolutePath());
            } else {
                showScreen("files");
            }
            return;
        }
        if ("pattern".equals(currentScreen)) {
            showScreen("projector");
            return;
        }
        if (!"home".equals(currentScreen)) {
            showScreen("home");
            return;
        }
        // Home screen: Back does nothing instead of leaving to the factory launcher.
    }

    // ------------------------------------------------------------------ UI

    private View buildUi() {
        int pad = dp(20);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(7, 13, 26));
        root.setPadding(pad, dp(14), pad, dp(12));

        // Linha 1: marca + relógio. Linha 2: ações com o mesmo
        // tamanho, alvo fácil para o D-pad. Antes os dois brigavam
        // pelo mesmo espaço em 1024x600.
        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout brand = new LinearLayout(this);
        brand.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("JARVIS");
        title.setTextSize(32);
        title.setTextColor(Color.rgb(0, 200, 255));
        title.setTypeface(title.getTypeface(), Typeface.BOLD);
        brand.addView(title);
        TextView subtitle = new TextView(this);
        subtitle.setText("HOME DO PROJETOR  ·  HUD");
        subtitle.setTextSize(11);
        subtitle.setLetterSpacing(0.08f);
        subtitle.setTextColor(Color.rgb(120, 165, 205));
        brand.addView(subtitle);
        topRow.addView(brand, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout clockBox = new LinearLayout(this);
        clockBox.setOrientation(LinearLayout.VERTICAL);
        clockBox.setGravity(Gravity.END);
        clockView = new TextView(this);
        clockView.setTextSize(32);
        clockView.setTextColor(Color.WHITE);
        clockView.setGravity(Gravity.END);
        dateView = new TextView(this);
        dateView.setTextSize(13);
        dateView.setTextColor(Color.rgb(160, 185, 215));
        dateView.setGravity(Gravity.END);
        clockBox.addView(clockView);
        clockBox.addView(dateView);
        topRow.addView(clockBox, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(topRow);

        LinearLayout actionBar = new LinearLayout(this);
        actionBar.setOrientation(LinearLayout.HORIZONTAL);
        actionBar.setGravity(Gravity.CENTER_VERTICAL);
        actionBar.addView(actionButton("\u2261 Atalhos", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                OverlayHud.toggle(MainActivity.this);
            }
        }, false));

        transmitButton = actionButton(transmitLabel(),
                new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleTransmit(false); // footerButton already debounces
            }
        }, false);
        actionBar.addView(transmitButton);

        actionBar.addView(actionButton("\uD83D\uDCF7 Conectar celular",
                new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                connectPhoneReturn = "home";
                connectQrScopedOnly = false;
                showScreen("connect_phone");
            }
        }, false));

        // Atualização automática (31/12/2026): botão visível na
        // Home, alcançável com o controle físico (D-pad + OK).
        // Um OK verifica; havendo versão nova, baixa, confere
        // assinatura/SHA-256 e instala. Sem digitar URL, sem
        // baixar APK na mão.
        updateButton = actionButton(
                LauncherUpdate.buttonLabel(LauncherUpdater.offer(this),
                        LauncherUpdater.currentVersionCode(this),
                        LauncherUpdater.isBusy()),
                new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onUpdateButtonClicked();
            }
        }, true);
        actionBar.addView(updateButton);
        LinearLayout.LayoutParams actionLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        actionLp.topMargin = dp(8);
        root.addView(actionBar, actionLp);

        statusView = new TextView(this);
        statusView.setTextSize(13);
        statusView.setTextColor(Color.rgb(140, 220, 180));
        statusView.setBackground(rounded(Color.rgb(13, 24, 44),
                Color.rgb(30, 55, 90), 1));
        statusView.setPadding(dp(12), dp(6), dp(12), dp(6));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = dp(8);
        root.addView(statusView, statusLp);

        messageView = banner(Color.rgb(46, 36, 4), Color.rgb(255, 214, 90));
        root.addView(messageView);
        pendingView = banner(Color.rgb(52, 14, 14), Color.rgb(255, 160, 140));
        pendingView.setClickable(true);
        pendingView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (clickAccepted() && !State.approvalKind(MainActivity.this).isEmpty()) {
                    showScreen("approval");
                }
            }
        });
        root.addView(pendingView);

        grid = new GridView(this);
        grid.setNumColumns(6);
        grid.setHorizontalSpacing(dp(8));
        grid.setVerticalSpacing(dp(8));
        grid.setPadding(0, dp(8), 0, dp(6));
        grid.setSelector(cellSelector());
        grid.setDrawSelectorOnTop(true);
        grid.setFocusable(true);
        adapter = new AppAdapter();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                AppCatalog.AppEntry app = apps.get(position);
                if (dispatchOpenApp(MainActivity.this, app) == null) {
                    toast("Não abriu: " + app.label);
                }
            }
        });
        grid.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                openAppInfo(apps.get(position));
                return true;
            }
        });
        grid.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                if (event.getAction() == KeyEvent.ACTION_DOWN
                        && (keyCode == KeyEvent.KEYCODE_MENU
                        || keyCode == KeyEvent.KEYCODE_INFO)) {
                    int pos = grid.getSelectedItemPosition();
                    if (pos >= 0 && pos < apps.size()) {
                        openAppInfo(apps.get(pos));
                        return true;
                    }
                }
                return false;
            }
        });
        root.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout footerBox = new LinearLayout(this);
        footerBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        // Five destinations only. Everything else lives grouped inside
        // Configurações/Ferramentas instead of a scrolling button wall.
        String[][] sections = {
                {"Arquivos", "files"}, {"Configurações", "settings"},
                {"Projetor", "projector"}, {"Aplicativos", "apps"},
                {"Ferramentas", "tools"},
        };
        for (final String[] section : sections) {
            Button b = footerButton(section[0], new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showScreen(section[1]);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, dp(46), 1f);
            lp.setMargins(dp(4), 0, dp(4), 0);
            b.setLayoutParams(lp);
            footer.addView(b);
        }
        footerBox.addView(footer);
        TextView hint = new TextView(this);
        hint.setText("MENU = atalhos (box do canto)  •  OK abre  •  segurar OK = info do app");
        hint.setTextSize(12);
        hint.setTextColor(Color.rgb(120, 145, 175));
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(4), 0, 0);
        footerBox.addView(hint);
        root.addView(footerBox);

        return root;
    }

    private TextView banner(int bg, int fg) {
        TextView tv = new TextView(this);
        tv.setTextSize(15);
        tv.setTextColor(fg);
        tv.setBackground(rounded(bg, fg, 1));
        tv.setPadding(dp(14), dp(9), dp(14), dp(9));
        tv.setVisibility(View.GONE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        tv.setLayoutParams(lp);
        return tv;
    }

    /** Botão de ação da Home: mesma largura, foco amarelo do HUD. */
    private Button actionButton(String label, View.OnClickListener listener,
                                boolean last) {
        Button b = footerButton(label, listener);
        // Até duas linhas: o rótulo de atualização com versão não cabe
        // em uma linha na largura igual dos quatro botões.
        b.setTextSize(15);
        b.setSingleLine(false);
        b.setMaxLines(2);
        b.setEllipsize(android.text.TextUtils.TruncateAt.END);
        b.setPadding(dp(8), dp(4), dp(8), dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, dp(46), 1f);
        if (!last) lp.rightMargin = dp(8);
        b.setLayoutParams(lp);
        return b;
    }

    private Button footerButton(String label, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setSingleLine(true);
        b.setPadding(dp(10), dp(8), dp(10), dp(8));
        b.setFocusable(true);
        b.setFocusableInTouchMode(false);
        b.setStateListAnimator(null);
        b.setBackground(FocusStyle.selector(this));
        b.setTextColor(FocusStyle.textColors());
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (clickAccepted()) listener.onClick(v);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(52));
        lp.rightMargin = dp(8);
        b.setLayoutParams(lp);
        return b;
    }

    /**
     * Selector for the home app grid only. The grid draws its selector
     * ON TOP of the selected cell (setDrawSelectorOnTop(true)), so the
     * fill must stay translucent: an opaque fill here paints over the
     * app icon and label and the selected tile looks empty (photo
     * 20/12/2026). Selection reads from the cyan ring plus a light
     * wash; icon/label size and text never change, so no layout shift.
     */
    private StateListDrawable cellSelector() {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused,
                        android.R.attr.state_pressed},
                rounded(Color.argb(80, 0, 200, 255), Color.WHITE, 3));
        states.addState(new int[]{android.R.attr.state_focused},
                rounded(Color.argb(38, 0, 200, 255),
                        Color.rgb(0, 200, 255), 3));
        states.addState(new int[]{android.R.attr.state_pressed},
                rounded(Color.argb(80, 0, 200, 255), Color.WHITE, 3));
        states.addState(new int[]{},
                rounded(Color.TRANSPARENT, Color.TRANSPARENT, 1));
        return states;
    }

    private StateListDrawable buttonSelector() {
        // One focus language everywhere: yellow fill, white border,
        // black bold label. Colour only -- no marker, scale or
        // relayout, so selection never moves or erases neighbours.
        return FocusStyle.selector(this);
    }

    private GradientDrawable rounded(int fill, int stroke, int strokeDp) {
        return FocusStyle.rounded(this, fill, stroke, strokeDp);
    }

    // -------------------------------------------------------------- behavior

    private void reloadApps() {
        reloadApps(false);
    }

    /** Reload only when the launchable set actually changed (or forced). */
    private boolean reloadApps(boolean force) {
        // Signature scans every package; on a 1.9GB projector that is
        // main-thread work. Package broadcasts force a refresh, so a
        // plain resume within 60s reuses the grid as-is.
        if (!force && !apps.isEmpty()
                && System.currentTimeMillis() - lastAppsLoadTs < 60000L) {
            return false;
        }
        String signature = AppCatalog.signature(this);
        if (!force && !apps.isEmpty() && signature.equals(appsSignature)) {
            return false;
        }
        appsSignature = signature;
        lastAppsLoadTs = System.currentTimeMillis();
        apps.clear();
        apps.addAll(AppCatalog.list(this));
        if (adapter != null) adapter.notifyDataSetChanged();
        return true;
    }

    private void refreshHeader() {
        Date now = new Date();
        clockView.setText(clockFmt.format(now));
        dateView.setText(dateFmt.format(now));
        long nowMs = System.currentTimeMillis();
        if (cachedFullStatus.isEmpty() || nowMs - lastFullStatusTs > 30000L) {
            lastFullStatusTs = nowMs;
            StringBuilder sb = new StringBuilder();
            sb.append("LAN http://").append(LanServer.localIp()).append(':')
                    .append(LanServer.PORT)
                    .append(State.isOwnerMode(this)
                            ? "   token: " + State.token(this)
                            : "   modo cliente")
                    .append("   Home padrão: ")
                    .append(isDefaultHome() ? "sim" : "não")
                    .append("   apps: ").append(apps.size());
            try {
                StatFs fs = new StatFs(
                        Environment.getDataDirectory().getPath());
                sb.append("   livre: ")
                        .append(fs.getAvailableBytes() / (1024 * 1024))
                        .append(" MB");
            } catch (Exception ignored) {
            }
            try {
                ActivityManager am = (ActivityManager)
                        getSystemService(Context.ACTIVITY_SERVICE);
                ActivityManager.MemoryInfo mi =
                        new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                sb.append("   RAM livre: ")
                        .append(mi.availMem / (1024 * 1024)).append(" MB");
            } catch (Exception ignored) {
            }
            cachedFullStatus = sb.toString();
        }
        statusView.setText(cachedFullStatus + "   Transmissão: "
                + (CaptureManager.isActive() ? "ATIVA" : "desligada"));
        if (transmitButton != null) transmitButton.setText(transmitLabel());
        if (updateButton != null) {
            updateButton.setText(LauncherUpdate.buttonLabel(
                    LauncherUpdater.offer(this),
                    LauncherUpdater.currentVersionCode(this),
                    LauncherUpdater.isBusy()));
        }

        String message = State.message(this);
        if (message == null || message.isEmpty()) {
            messageView.setVisibility(View.GONE);
        } else {
            messageView.setText(message);
            messageView.setVisibility(View.VISIBLE);
        }
        String pending = State.pendingRequest(this);
        if (pending == null || pending.isEmpty()) {
            pendingView.setVisibility(View.GONE);
        } else {
            pendingView.setText("Pedido aguardando aprovação nesta tela do Jarvis "
                    + "(nada executado): " + pending
                    + "  •  OK aqui abre o cartão Aprovar/Recusar");
            pendingView.setVisibility(View.VISIBLE);
        }
    }

    /**
     * Um OK no botão Atualização automática: se já há versão nova
     * conhecida, baixa/confere/instala; senão verifica a release e
     * declara o estado no banner da Home. Cliente confirma com
     * este OK; dono/manutenção + Device Owner instala sozinho na
     * verificação ao ligar (LauncherUpdater).
     */
    private void onUpdateButtonClicked() {
        LauncherUpdate.Offer offer = LauncherUpdater.offer(this);
        int current = LauncherUpdater.currentVersionCode(this);
        LauncherUpdater.Listener listener =
                new LauncherUpdater.Listener() {
            @Override public void onUpdateState(final String status) {
                handler.post(new Runnable() {
                    @Override public void run() {
                        State.setMessage(MainActivity.this, status);
                        refreshHeader();
                    }
                });
            }
        };
        if (LauncherUpdate.isNewer(offer, current)) {
            LauncherUpdater.installAsync(this, listener);
        } else {
            LauncherUpdater.checkAsync(this, true, listener);
        }
        refreshHeader();
    }

    private void onRollbackClicked() {
        LauncherUpdater.rollbackAsync(this,
                new LauncherUpdater.Listener() {
            @Override public void onUpdateState(final String status) {
                handler.post(new Runnable() {
                    @Override public void run() {
                        State.setMessage(MainActivity.this, status);
                        detail(status);
                        refreshHeader();
                    }
                });
            }
        });
    }

    /**
     * Ask Android, through the official role-request dialog, to make this
     * launcher the default HOME. The user confirms on screen; nothing is
     * forced and the factory launcher stays installed as the way back.
     * Fallbacks open the system default-apps screens when the role API or
     * its dialog is missing in this firmware.
     */
    private void requestHomeRole() {
        try {
            RoleManager roles = (RoleManager) getSystemService(Context.ROLE_SERVICE);
            if (roles != null && roles.isRoleHeld(RoleManager.ROLE_HOME)) {
                toast("Jarvis já é a Home padrão");
                return;
            }
            if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_HOME)) {
                startActivityForResult(
                        roles.createRequestRoleIntent(RoleManager.ROLE_HOME), 42);
                return;
            }
        } catch (Exception ignored) {
            // Fall through to the settings screens below.
        }
        String[] actions = {
                Settings.ACTION_HOME_SETTINGS,
                Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
                Settings.ACTION_SETTINGS,
        };
        for (String action : actions) {
            try {
                startActivity(new Intent(action)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return;
            } catch (Exception ignored) {
            }
        }
        toast("Tela de Home padrão indisponível neste firmware");
    }

    private boolean isDefaultHome() {
        try {
            RoleManager roles = (RoleManager) getSystemService(Context.ROLE_SERVICE);
            if (roles != null) return roles.isRoleHeld(RoleManager.ROLE_HOME);
        } catch (Exception ignored) {
        }
        return false;
    }

    private void openAppInfo(AppCatalog.AppEntry app) {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + app.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            toast("Info indisponível: " + app.label);
        }
    }

    static String transmitLabel() {
        return CaptureManager.isActive()
                ? "\u25CF Transmitir: ATIVA"
                : "\u25CB Transmitir tela";
    }

    /**
     * One-OK shortcut to screen transmission (MediaProjection).
     * Inactive: opens the official Android consent dialog directly --
     * the user still presses OK/Iniciar there; nothing is accepted
     * for them. Active: stops transmission. When invoked from the
     * corner box over another app, returns to that app afterwards.
     */
    void toggleTransmit(boolean returnToPrevious) {
        if (CaptureManager.isActive()) {
            CaptureManager.stop();
            State.log(this, "transmit_shortcut_stop");
            toast("Transmissão desligada");
            refreshHeader();
            if (returnToPrevious) moveTaskToBack(true);
            return;
        }
        captureReturnToPrevious = returnToPrevious;
        State.setPendingRequest(this,
                "transmissão de tela Jarvis (consentimento na tela)");
        State.log(this, "transmit_shortcut_open_dialog return_previous="
                + returnToPrevious);
        try {
            startActivityForResult(CaptureManager.consentIntent(this),
                    CaptureManager.REQUEST_CODE);
        } catch (Exception e) {
            captureReturnToPrevious = false;
            State.setPendingRequest(this, "");
            toast("Transmissão indisponível neste firmware");
        }
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }


    // ------------------------------------------------------- Jarvis screens

    private interface ItemAction {
        void run();
    }

    private void showScreen(String screen) {
        stopTutorialPulse();
        currentScreen = screen;
        applyProjectorBrightness();
        if ("tutorial".equals(screen)
                || screen.startsWith("tutorial:")) {
            int step = State.tutorialStep(this);
            if (screen.startsWith("tutorial:")) {
                try {
                    step = Integer.parseInt(screen.substring(9));
                } catch (Exception ignored) {
                }
            }
            View tutorial = buildTutorialScreen(step);
            setContentView(tutorial);
            applyProjectorTransform(tutorial);
            return;
        }
        if ("home".equals(screen)) {
            setContentView(homeView);
            applyProjectorTransform(homeView);
            reloadApps();
            refreshHeader();
            if (grid != null) grid.requestFocus();
            return;
        }
        if ("connect_phone".equals(screen)) {
            View connect = buildConnectPhoneScreen();
            setContentView(connect);
            applyProjectorTransform(connect);
            return;
        }
        if ("mode_transition".equals(screen)) {
            View mode = buildModeTransitionScreen();
            setContentView(mode);
            applyProjectorTransform(mode);
            return;
        }
        if ("approval".equals(screen)) {
            View approval = buildApprovalScreen();
            setContentView(approval);
            applyProjectorTransform(approval);
            return;
        }
        if ("remote_test".equals(screen)) {
            View test = buildRemoteTestScreen();
            setContentView(test);
            applyProjectorTransform(test);
            test.requestFocus();
            return;
        }
        if ("pattern".equals(screen)) {
            CalibrationView pattern = new CalibrationView(this);
            setContentView(pattern);
            pattern.requestFocus();
            return;
        }
        View section = buildSection(screen);
        setContentView(section);
        applyProjectorTransform(section);
    }

    /** Digital zoom/alignment preset applied to the Jarvis interface
     *  itself. It does not move other apps or the optical image; hardware
     *  keystone/zoom/focus stay in the manufacturer controls. */
    private void applyProjectorTransform(View view) {
        if (view == null) return;
        float zoom = State.projectorZoom(this);
        view.setScaleX(zoom);
        view.setScaleY(zoom);
        view.setTranslationX(State.projectorOffsetX(this));
        view.setTranslationY(State.projectorOffsetY(this));
    }

    private void applyProjectorBrightness() {
        int target = State.projectorBrightness(this);
        try {
            android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = target < 0 ? -1f
                    : Math.max(0.01f, Math.min(1f, target / 255f));
            getWindow().setAttributes(lp);
        } catch (Exception ignored) {
        }
    }

    /**
     * Approval card inside Jarvis. This is the screen a remote request must
     * land on: clear Aprovar/Recusar on the projector itself. Approving here
     * only opens the official Android confirmation from this visible
     * Activity; Android still asks again there.
     */
    private View buildApprovalScreen() {
        int pad = dp(28);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.rgb(7, 13, 26));
        root.setPadding(pad, dp(18), pad, dp(18));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(Color.rgb(13, 24, 44), Color.rgb(0, 200, 255), 2));
        card.setPadding(dp(28), dp(22), dp(28), dp(22));

        TextView title = new TextView(this);
        title.setText("Aprovação necessária");
        title.setTextSize(32);
        title.setTextColor(Color.rgb(0, 200, 255));
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        card.addView(title);

        final String kind = State.approvalKind(this);
        final String pkg = State.approvalPackage(this);
        final String label = State.approvalLabel(this);
        TextView body = new TextView(this);
        body.setTextSize(20);
        body.setTextColor(Color.WHITE);
        body.setPadding(0, dp(14), 0, dp(8));
        if (kind.isEmpty()) {
            body.setText("Nenhum pedido aguardando aprovação.\n\n"
                    + "Quando o agente pedir uma ação irreversível, o cartão "
                    + "aparece aqui no Jarvis, sem cair no launcher de fábrica.");
        } else if ("uninstall".equals(kind)) {
            body.setText("Desinstalar " + label + "?\n\n"
                    + "Pacote: " + pkg + "\n"
                    + "Tamanho: " + Tools.appSizeLabel(this, pkg) + "\n\n"
                    + "Nada foi desinstalado ainda. Ao aprovar, o Jarvis abre "
                    + "o desinstalador oficial do Android a partir desta tela "
                    + "e o Android pede a confirmação final lá. Ao recusar, "
                    + "o pedido é cancelado e nada muda.");
        } else {
            body.setText(State.pendingRequest(this) + "\n\n"
                    + "Nada foi executado ainda.");
        }
        card.addView(body);

        String message = State.message(this);
        if (message != null && !message.isEmpty()) {
            TextView note = new TextView(this);
            note.setText(message);
            note.setTextSize(16);
            note.setTextColor(Color.rgb(255, 214, 90));
            note.setPadding(0, dp(6), 0, dp(10));
            card.addView(note);
        }

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER);
        buttons.setPadding(0, dp(14), 0, 0);

        Button approve = footerButton(kind.isEmpty()
                ? "Voltar ao Jarvis" : "Aprovar e abrir desinstalador",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (kind.isEmpty()) {
                            showScreen("home");
                        } else {
                            approveApproval();
                        }
                    }
                });
        approve.setTextSize(20);
        approve.setPadding(dp(22), dp(14), dp(22), dp(14));
        buttons.addView(approve);

        if (!kind.isEmpty()) {
            Button reject = footerButton("Recusar", new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    rejectApproval();
                }
            });
            reject.setTextSize(20);
            reject.setPadding(dp(22), dp(14), dp(22), dp(14));
            buttons.addView(reject);

            if ("failed_official_unavailable".equals(State.approvalStatus(this))) {
                Button info = footerButton("Informações do sistema",
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                openPackageInfo(pkg, label);
                            }
                        });
                info.setTextSize(18);
                info.setPadding(dp(18), dp(14), dp(18), dp(14));
                buttons.addView(info);
            }
        }
        card.addView(buttons);
        root.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        approve.requestFocus();
        return root;
    }

    private void approveApproval() {
        String kind = State.approvalKind(this);
        String pkg = State.approvalPackage(this);
        String label = State.approvalLabel(this);
        if (!"uninstall".equals(kind) || pkg.isEmpty()) {
            State.setMessage(this, "Pedido sem ação oficial definida; nada executado.");
            showScreen("approval");
            return;
        }
        if (!isPackageInstalled(pkg)) {
            State.clearApproval(this);
            State.setPendingRequest(this, "");
            State.setMessage(this, label + " já não está instalado.");
            showScreen("apps");
            return;
        }
        State.setApprovalStatus(this, "approved_official_open");
        State.setPendingRequest(this,
                "aprovado no Jarvis: desinstalar " + label
                        + " — aguardando confirmação oficial do Android");
        State.log(this, "approval approved uninstall " + pkg);
        try {
            // From the visible Activity, same task: Android confirmation on
            // top of Jarvis, and the result returns here.
            startActivityForResult(Tools.uninstallIntent(pkg), REQUEST_UNINSTALL);
        } catch (Exception e) {
            State.setApprovalStatus(this, "failed_official_unavailable");
            State.setMessage(this,
                    "O firmware não abriu o desinstalador oficial ("
                            + e.getClass().getSimpleName()
                            + "). Você continua no Jarvis: tente Informações "
                            + "do sistema ou Recusar.");
            State.log(this, "approval uninstall failed " + pkg + " "
                    + e.getClass().getSimpleName());
            showScreen("approval");
        }
    }

    private void rejectApproval() {
        String label = State.approvalLabel(this);
        State.clearApproval(this);
        State.setPendingRequest(this, "");
        State.setMessage(this, label.isEmpty()
                ? "Pedido recusado no Jarvis. Nada executado."
                : "Pedido recusado no Jarvis: " + label + " continua instalado.");
        State.log(this, "approval rejected");
        showScreen("home");
    }

    private boolean isPackageInstalled(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Recuperacao sem controle fisico: pedido vindo da LAN pelo
     * app que descobriu o projetor. Jarvis em frente: tela de
     * conexao cheia. Outro app em frente (video): codigo na box
     * do canto, sem tirar o video da tela. O codigo so existe
     * nesta tela; a LAN nunca o recebe.
     */
    static boolean showConnectForRecovery(final Context ctx,
            final String pairCode) {
        final MainActivity activity = instance;
        if (activity != null && foreground) {
            activity.runOnUiThread(new Runnable() {
                @Override public void run() {
                    activity.connectPhoneReturn = "home";
                    activity.connectQrScopedOnly = true;
                    activity.showScreen("connect_phone");
                }
            });
            return true;
        }
        State.setMessage(ctx, "Pareamento pedido pelo celular. "
                + "Codigo: " + DevicePairing.groupedCode(pairCode)
                + " (vale 5 minutos). Digite no app ou leia o QR "
                + "em Conectar celular.");
        return OverlayHud.show(ctx);
    }

    /**
     * Transicao dono x cliente so com presenca fisica: codigo
     * mostrado nesta tela, digitado nela com o controle fisico
     * (teclado numerico navegavel por D-pad), uso unico, 5 min,
     * 3 tentativas. Nao existe rota LAN para isto e cliente
     * escopado nunca se promove. Ao trocar, o token permanente
     * gira: a chave-mestra antiga morre na transicao.
     */
    private View buildModeTransitionScreen() {
        final String from = State.productMode(this);
        final String to = ProductMode.isOwner(from)
                ? ProductMode.CLIENT : ProductMode.OWNER;
        modeChallengeCode = String.format("%06d",
                new java.security.SecureRandom().nextInt(1000000));
        modeChallengeTs = System.currentTimeMillis();
        modeChallengeAttempts = 0;
        modeChallengeEntered = "";

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.rgb(7, 13, 26));
        root.setPadding(dp(28), dp(18), dp(28), dp(18));

        TextView title = new TextView(this);
        title.setText("Trocar para modo " + ProductMode.label(to) + "?");
        title.setTextSize(32);
        title.setTextColor(Color.rgb(0, 200, 255));
        title.setTypeface(title.getTypeface(),
                android.graphics.Typeface.BOLD);
        root.addView(title);

        TextView body = new TextView(this);
        body.setText(ProductMode.isOwner(to)
                ? "Modo dono liga a chave-mestra: terminal, "
                        + "arquivos, instalacao e captura pela rede."
                : "Modo cliente desliga a chave-mestra: so "
                        + "controle escopado entra pela rede, sem "
                        + "terminal, arquivos, instalacao ou captura.");
        body.setTextSize(19);
        body.setTextColor(Color.WHITE);
        body.setPadding(0, dp(12), 0, dp(8));
        root.addView(body);

        TextView codeView = new TextView(this);
        codeView.setText(DevicePairing.groupedCode(modeChallengeCode));
        codeView.setTextSize(56);
        codeView.setTextColor(Color.rgb(255, 214, 90));
        codeView.setTypeface(codeView.getTypeface(),
                android.graphics.Typeface.BOLD);
        root.addView(codeView);

        final TextView enteredView = new TextView(this);
        enteredView.setText("Digite o codigo acima com o controle: ______");
        enteredView.setTextSize(22);
        enteredView.setTextColor(Color.WHITE);
        enteredView.setPadding(0, dp(8), 0, dp(12));
        root.addView(enteredView);

        final TextView status = new TextView(this);
        status.setTextSize(18);
        status.setTextColor(Color.rgb(255, 214, 90));
        root.addView(status);

        String[] rows = {"123", "456", "789", "C0<"};
        for (String row : rows) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER);
            for (int i = 0; i < row.length(); i++) {
                final String key = row.substring(i, i + 1);
                Button b = footerButton(
                        "C".equals(key) ? "Cancelar"
                                : "<".equals(key) ? "Apagar" : key,
                        new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if ("C".equals(key)) {
                            modeChallengeCode = "";
                            showScreen("hud");
                            return;
                        }
                        if ("<".equals(key)) {
                            if (!modeChallengeEntered.isEmpty()) {
                                modeChallengeEntered =
                                        modeChallengeEntered.substring(0,
                                                modeChallengeEntered
                                                        .length() - 1);
                            }
                        } else if (modeChallengeEntered.length() < 6) {
                            modeChallengeEntered += key;
                        }
                        StringBuilder mask = new StringBuilder();
                        for (int j = 0; j < 6; j++) {
                            mask.append(j < modeChallengeEntered.length()
                                    ? modeChallengeEntered.charAt(j)
                                    : '_');
                        }
                        enteredView.setText("Codigo digitado: " + mask);
                        if (modeChallengeEntered.length() == 6) {
                            boolean ok = ProductMode.transitionAllowed(
                                    from, to, modeChallengeCode,
                                    modeChallengeEntered,
                                    modeChallengeTs,
                                    System.currentTimeMillis(),
                                    modeChallengeAttempts);
                            if (ok) {
                                modeChallengeCode = "";
                                State.rotateToken(MainActivity.this);
                                State.setProductMode(
                                        MainActivity.this, to);
                                toast("Modo "
                                        + ProductMode.label(to)
                                        + " ativo");
                                showScreen("hud");
                            } else {
                                modeChallengeAttempts++;
                                modeChallengeEntered = "";
                                enteredView.setText(
                                        "Digite o codigo acima com o "
                                                + "controle: ______");
                                status.setText(modeChallengeAttempts
                                        >= ProductMode
                                                .TRANSITION_MAX_ATTEMPTS
                                        ? "Tentativas esgotadas. "
                                                + "Volte e abra de novo."
                                        : "Codigo nao confere. "
                                                + "Tente de novo.");
                                if (modeChallengeAttempts
                                        >= ProductMode
                                                .TRANSITION_MAX_ATTEMPTS) {
                                    modeChallengeCode = "";
                                }
                            }
                        }
                    }
                });
                b.setTextSize(24);
                b.setPadding(dp(26), dp(14), dp(26), dp(14));
                line.addView(b);
            }
            root.addView(line);
        }
        return root;
    }

    /**
     * v4.70 "Conectar celular (QR Code)", single scan: big
     * dynamic QR generated when this screen opens, carrying the
     * current IP and current permanent token (owner decision
     * 22/12/2026; only shown on demand, never fixed/printed).
     * With the Remote installed it opens and configures itself;
     * without it, the setup page downloads the APK and the
     * pending session lets the app connect alone on first open.
     * Nobody types an IP or token, and nobody scans twice.
     */
    private View buildConnectPhoneScreen() {
        final long openedAt = System.currentTimeMillis();
        final String qrIp = LanServer.localIp();
        // Um toque da Home (decisao 29/12/2026, "muito complexo"):
        // esta tela ja gera e mostra o codigo do DOT/Mobile bem
        // grande, sem as cinco telas ate Configuracoes. O QR do
        // Remote continua ao lado; pareamento sem codigo segue
        // valendo quando as versoes estao alinhadas.
        String pairCode = "";
        long pairExpiresAt = 0L;
        try {
            org.json.JSONObject pr = AgentAccess.startPhonePairing(this);
            pairCode = pr.optString("pairing_code");
            pairExpiresAt = pr.optLong("expires_at", 0L);
        } catch (Exception ignored) {
        }
        final long pairExp = pairExpiresAt;
        final boolean clientMode = !State.isOwnerMode(this)
                || connectQrScopedOnly;
        // Dono: QR com a chave-mestra atual, como sempre.
        // Cliente: QR so com o codigo de uso unico; quem le
        // recebe cliente escopado, nunca a chave-mestra.
        String url = clientMode
                ? ConnectQrPayload.buildClient(qrIp, LanServer.PORT,
                        pairCode)
                : ConnectQrPayload.build(qrIp, LanServer.PORT,
                        State.token(this));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(Color.rgb(7, 13, 26));
        root.setPadding(dp(28), dp(18), dp(28), dp(18));
        root.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setGravity(Gravity.CENTER);
        ImageView qrView = new ImageView(this);
        qrView.setBackgroundColor(Color.WHITE);
        qrView.setPadding(dp(14), dp(14), dp(14), dp(14));
        if (!url.isEmpty()) {
            try {
                qrView.setImageBitmap(qrBitmap(QrCode.encode(url), dp(360)));
            } catch (Exception ignored) {
            }
        }
        left.addView(qrView, new LinearLayout.LayoutParams(
                dp(388), dp(388)));
        root.addView(left);

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setPadding(dp(34), 0, 0, 0);
        TextView title = new TextView(this);
        title.setText("Conectar celular");
        title.setTextSize(36);
        title.setTextColor(Color.rgb(0, 200, 255));
        title.setTypeface(title.getTypeface(),
                android.graphics.Typeface.BOLD);
        right.addView(title);
        TextView body = new TextView(this);
        body.setText("Aponte a câmera do celular para o código.\n\n"
                + "• Se o Jarvis Remote já estiver no celular, ele abre "
                + "e se configura sozinho.\n"
                + "• Se não estiver, a página baixa o controle: "
                + "instale, abra o aplicativo e ele se conecta "
                + "sozinho, sem ler o código de novo.\n\n"
                + "Celular e projetor no mesmo Wi-Fi. "
                + "Não precisa digitar nada.");
        body.setTextSize(20);
        body.setTextColor(Color.WHITE);
        body.setPadding(0, dp(14), 0, dp(10));
        right.addView(body);
        TextView pairTitle = new TextView(this);
        pairTitle.setText("Jarvis Mobile / DOT — digite este código "
                + "no painel Projetor do Mobile:");
        pairTitle.setTextSize(19);
        pairTitle.setTextColor(Color.rgb(160, 185, 215));
        pairTitle.setPadding(0, dp(8), 0, 0);
        right.addView(pairTitle);
        final TextView pairCodeView = new TextView(this);
        pairCodeView.setText(pairCode.isEmpty()
                ? "código indisponível — toque em Atualizar"
                : DevicePairing.groupedCode(pairCode));
        pairCodeView.setTextSize(64);
        pairCodeView.setTextColor(Color.rgb(255, 214, 90));
        pairCodeView.setTypeface(pairCodeView.getTypeface(),
                android.graphics.Typeface.BOLD);
        right.addView(pairCodeView);
        final TextView status = new TextView(this);
        status.setTextSize(18);
        status.setTextColor(Color.rgb(255, 214, 90));
        status.setText("Esperando o celular… "
                + "O código é gerado na hora, com o endereço atual "
                + "do projetor.");
        right.addView(status);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setPadding(0, dp(18), 0, 0);
        Button again = footerButton("Atualizar QR e código",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showScreen("connect_phone");
                    }
                });
        again.setTextSize(19);
        again.setPadding(dp(20), dp(14), dp(20), dp(14));
        buttons.addView(again);
        Button back = footerButton("Voltar", new View.OnClickListener() {
            @Override public void onClick(View v) {
                showScreen(connectPhoneReturn);
            }
        });
        back.setTextSize(19);
        back.setPadding(dp(20), dp(14), dp(20), dp(14));
        buttons.addView(back);
        right.addView(buttons);
        root.addView(right, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        back.requestFocus();

        // Watch for the connection so the person sees success
        // here too; if the projector IP changes while this
        // screen is open, regenerate the QR with the new IP.
        final Runnable watcher = new Runnable() {
            @Override public void run() {
                if (!"connect_phone".equals(currentScreen)) return;
                if (AgentAccess.functionPairedSince(MainActivity.this,
                        DevicePairing.FUNCTION_DOT, openedAt)) {
                    status.setTextColor(Color.rgb(120, 255, 170));
                    status.setText("✓ DOT pareado! Fale \"Hey Jarvis\" "
                            + "perto do celular.");
                    pairCodeView.setText("✓");
                    handler.postDelayed(new Runnable() {
                        @Override public void run() {
                            if ("connect_phone".equals(currentScreen)) {
                                showScreen(connectPhoneReturn);
                            }
                        }
                    }, 2500L);
                    return;
                }
                if (pairExp > 0L && System.currentTimeMillis() > pairExp) {
                    // Renovacao automatica: sem controle fisico,
                    // ninguem apertaria Atualizar. Codigo novo e
                    // QR novo na tela, sem toque.
                    showScreen("connect_phone");
                    return;
                }
                if (pairExp > 0L) {
                    status.setText("Esperando o celular… código vale "
                            + DevicePairing.remainingLabel(pairExp,
                                    System.currentTimeMillis())
                            + ". Mesmo Wi-Fi, sem digitar endereço.");
                }
                if (AgentAccess.remoteLastConnectedAtMs() >= openedAt) {
                    status.setTextColor(Color.rgb(120, 255, 170));
                    status.setText("✓ Celular conectado! "
                            + "O controle já funciona no celular.");
                    handler.postDelayed(new Runnable() {
                        @Override public void run() {
                            if ("connect_phone".equals(currentScreen)) {
                                showScreen(connectPhoneReturn);
                            }
                        }
                    }, 2500L);
                    return;
                }
                if (!qrIp.equals(LanServer.localIp())) {
                    showScreen("connect_phone");
                    return;
                }
                if (AgentAccess.pendingRemoteActive()) {
                    status.setText("Celular leu o código ✓ "
                            + "Instale e abra o Jarvis Remote: ele se "
                            + "conecta sozinho.");
                }
                handler.postDelayed(this, 1000L);
            }
        };
        handler.postDelayed(watcher, 1000L);
        return root;
    }

    /** Renders the QR matrix (with quiet zone) as a crisp bitmap. */
    private android.graphics.Bitmap qrBitmap(QrCode qr, int px) {
        int quiet = 4;
        int cells = qr.size + quiet * 2;
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                px, px, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas = new android.graphics.Canvas(bmp);
        canvas.drawColor(Color.WHITE);
        android.graphics.Paint paint = new android.graphics.Paint();
        paint.setColor(Color.BLACK);
        float cell = px / (float) cells;
        for (int y = 0; y < qr.size; y++) {
            for (int x = 0; x < qr.size; x++) {
                if (!qr.module(x, y)) continue;
                float left = (x + quiet) * cell;
                float top = (y + quiet) * cell;
                canvas.drawRect(left, top, left + cell + 0.5f,
                        top + cell + 0.5f, paint);
            }
        }
        return bmp;
    }

    private View buildSection(String screen) {
        int pad = dp(20);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(7, 13, 26));
        root.setPadding(pad, dp(14), pad, dp(12));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        Button back = footerButton("← Jarvis", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showScreen("home");
            }
        });
        back.setTextSize(15);
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        backLp.rightMargin = dp(14);
        header.addView(back, backLp);
        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText(sectionTitle(screen));
        title.setTextSize(26);
        title.setTextColor(Color.rgb(0, 200, 255));
        title.setTypeface(title.getTypeface(), Typeface.BOLD);
        titleBox.addView(title);
        TextView subtitle = new TextView(this);
        subtitle.setText(sectionSubtitle(screen));
        subtitle.setTextSize(13);
        subtitle.setTextColor(Color.rgb(150, 180, 215));
        titleBox.addView(subtitle);
        header.addView(titleBox, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(header);

        sectionStatusView = new TextView(this);
        sectionStatusView.setTextSize(13);
        sectionStatusView.setTextColor(Color.rgb(140, 220, 180));
        sectionStatusView.setBackground(rounded(Color.rgb(13, 24, 44),
                Color.rgb(30, 55, 90), 1));
        sectionStatusView.setPadding(dp(12), dp(6), dp(12), dp(6));
        sectionStatusView.setText(commonStatus());
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = dp(10);
        root.addView(sectionStatusView, statusLp);
        probePortsAsync();

        ScrollView scroll = new ScrollView(this);
        scroll.setScrollbarFadingEnabled(false);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(2), dp(6), dp(2), dp(12));
        fillSection(screen, list);
        scroll.addView(list);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scrollLp.topMargin = dp(4);
        root.addView(scroll, scrollLp);

        sectionDetailView = new TextView(this);
        sectionDetailView.setTextSize(13);
        sectionDetailView.setTextColor(Color.rgb(255, 214, 90));
        sectionDetailView.setBackground(rounded(Color.rgb(18, 34, 60),
                Color.rgb(50, 85, 125), 1));
        sectionDetailView.setPadding(dp(12), dp(7), dp(12), dp(7));
        sectionDetailView.setText("OK executa  •  VOLTAR volta  •  MENU abre os atalhos");
        LinearLayout.LayoutParams detailLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        detailLp.topMargin = dp(6);
        root.addView(sectionDetailView, detailLp);
        // Land on the first real item, not on Back: one less press
        // every time a section opens.
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            if (child instanceof Button) { child.requestFocus(); break; }
        }
        return root;
    }

    private String sectionTitle(String screen) {
        if ("help".equals(screen)) return "Ajuda / Tutorial";
        if ("connect_phone".equals(screen)) return "Conectar celular";
        if ("settings".equals(screen)) return "Configurações Jarvis";
        if ("apps".equals(screen)) return "Aplicativos";
        if ("files".equals(screen) || screen.startsWith("dir:")) return "Arquivos Jarvis";
        if ("network".equals(screen)) return "Rede";
        if ("bluetooth".equals(screen)) return "Bluetooth Jarvis";
        if ("display".equals(screen)) return "Tela / HDMI / Keystone";
        if ("projector".equals(screen)) return "Projetor inteligente";
        if ("pattern".equals(screen)) return "Padrão de calibração";
        if ("sound".equals(screen)) return "Som";
        if ("storage".equals(screen)) return "Armazenamento / Limpeza";
        if ("developer".equals(screen)) return "Desenvolvedor";
        if ("about".equals(screen)) return "Sobre o projetor";
        if ("remote".equals(screen)) return "Acesso remoto";
        if ("hud".equals(screen)) return "HUD de comandos";
        if ("tools".equals(screen)) return "Ferramentas Jarvis";
        if ("remote_test".equals(screen)) return "Teste do controle";
        if ("system".equals(screen)) return "Jarvis sistema principal";
        if (screen.startsWith("app:")) return "Aplicativo";
        return "Jarvis";
    }

    private Button addItem(LinearLayout list, String title, String detail,
                         final ItemAction action) {
        Button b = new Button(this);
        String heading = title == null ? "" : title;
        String body = detail == null ? "" : detail;
        SpannableStringBuilder text = new SpannableStringBuilder(heading);
        text.setSpan(new StyleSpan(Typeface.BOLD), 0, heading.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new RelativeSizeSpan(1.06f), 0, heading.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!body.isEmpty()) {
            text.append("\n");
            int start = heading.length() + 1;
            text.append(body);
            text.setSpan(new RelativeSizeSpan(0.85f), start, text.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        b.setText(text);
        b.setTextSize(17);
        b.setLineSpacing(dp(1), 1f);
        b.setMinHeight(dp(58));
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        b.setAllCaps(false);
        b.setFocusable(true);
        b.setFocusableInTouchMode(false);
        b.setStateListAnimator(null);
        b.setBackground(FocusStyle.selector(this));
        b.setTextColor(FocusStyle.textColors());
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (clickAccepted()) action.run();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        list.addView(b, lp);
        return b;
    }

    /** Non-focusable group label inside a section list. */
    private void addGroup(LinearLayout list, String title) {
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(12);
        tv.setLetterSpacing(0.08f);
        tv.setTextColor(Color.rgb(0, 200, 255));
        tv.setTypeface(tv.getTypeface(), Typeface.BOLD);
        tv.setBackground(rounded(Color.rgb(13, 24, 44),
                Color.rgb(30, 70, 110), 1));
        tv.setPadding(dp(12), dp(7), dp(12), dp(7));
        tv.setFocusable(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        lp.bottomMargin = dp(6);
        list.addView(tv, lp);
    }

    /** Linha curta que explica o que a página interna faz. */
    private String sectionSubtitle(String screen) {
        if ("help".equals(screen)) return "Passo a passo guiado para usar o projetor sem pressa";
        if ("connect_phone".equals(screen)) return "Pareie o celular com o projetor pela câmera ou QR Code";
        if ("settings".equals(screen)) return "Ajustes do Jarvis, do projetor e do Android em um só lugar";
        if ("apps".equals(screen)) return "Busque, abra, veja informações e desinstale com o controle";
        if ("files".equals(screen) || screen.startsWith("dir:")) return "Arquivos e instaladores no armazenamento do projetor";
        if ("network".equals(screen)) return "Wi-Fi, IP e caminhos de rede do Android";
        if ("bluetooth".equals(screen)) return "Controle, áudio e HID sem sair do Jarvis";
        if ("display".equals(screen)) return "Tela, HDMI, keystone e foco do projetor";
        if ("projector".equals(screen)) return "Alinhamento, zoom, brilho e presets do projetor";
        if ("sound".equals(screen)) return "Volume e saída de áudio do projetor";
        if ("storage".equals(screen)) return "Espaço livre, cache e limpeza aprovada";
        if ("developer".equals(screen)) return "Opções escondidas e ferramentas de depuração";
        if ("about".equals(screen)) return "Modelo, versão do Android e estado do aparelho";
        if ("remote".equals(screen)) return "Jarvis LAN, SSH e acesso remoto";
        if ("hud".equals(screen)) return "Mensagem, aprovação, token e modo do aparelho";
        if ("tools".equals(screen)) return "Atualização, atalhos, transmissão e manutenção";
        if ("system".equals(screen)) return "Device Owner, Home padrão e atualização";
        if ("remote_test".equals(screen)) return "Confira o que o controle físico envia ao projetor";
        return "OK executa  •  VOLTAR volta  •  MENU abre os atalhos";
    }

    private void addNav(LinearLayout list, String title, String detail,
                        final String screen) {
        addItem(list, title, detail, new ItemAction() {
            @Override
            public void run() {
                showScreen(screen);
            }
        });
    }

    private void detail(String text) {
        if (sectionDetailView != null) sectionDetailView.setText(text);
        toast(text);
    }

    /** Try the real Android screen; honest fallback to general Settings.
     *  Same-task launch from the visible Activity so Back returns to Jarvis,
     *  not to the previous task/factory launcher. */
    private void openSettings(final String action, final String label) {
        try {
            startActivity(new Intent(action));
        } catch (Exception e) {
            detail("O firmware não expôs \"" + label + "\". Abrindo Configurações gerais.");
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Exception ignored) {
                detail("Configurações indisponível neste firmware: " + label);
            }
        }
    }

    private void openAppKeywords(final String label, final String... needles) {
        AppCatalog.AppEntry app = AppCatalog.findByLabelContains(this, needles);
        if (app == null) {
            detail("Não encontrei " + label + " instalado nesta build. "
                    + "Se ele existir com outro nome, ele aparece em Aplicativos.");
            return;
        }
        if (dispatchOpenApp(this, app) == null) {
            detail("Não abriu: " + app.label);
        }
    }

    private void openPackageInfo(String pkg, String label) {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + pkg)));
        } catch (Exception e) {
            detail("Info indisponível: " + label);
            openSettings(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS, "Aplicativos");
        }
    }

    private String commonStatus() {
        StringBuilder sb = new StringBuilder();
        sb.append("IP ").append(LanServer.localIp()).append(':').append(LanServer.PORT)
                .append("  •  Home padrão: ").append(isDefaultHome() ? "sim" : "não")
                .append("  •  Bateria Jarvis: ")
                .append(isBatteryUnrestricted() ? "sem restrições" : "otimizada");
        try {
            StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
            sb.append("  •  Livre: ").append(fs.getAvailableBytes() / (1024 * 1024)).append(" MB");
        } catch (Exception ignored) {
        }
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            sb.append("  •  RAM livre: ").append(mi.availMem / (1024 * 1024)).append(" MB");
        } catch (Exception ignored) {
        }
        return sb.toString();
    }

    private boolean isBatteryUnrestricted() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    private static long lastProbeTs;
    private static String lastProbeText = "";

    private void probePortsAsync() {
        final TextView target = sectionStatusView;
        if (!lastProbeText.isEmpty()
                && System.currentTimeMillis() - lastProbeTs < 30000L) {
            target.setText(lastProbeText);
            return;
        }
        final String base = commonStatus();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String text = base
                        + "  •  SSH: " + (portOpen(2222) ? "ligado" : "desligado")
                        + "  •  RustDesk direto: " + (portOpen(21118) ? "ligado" : "desligado")
                        + "  •  Jarvis LAN: " + (portOpen(LanServer.PORT) ? "ligado" : "desligado");
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        lastProbeTs = System.currentTimeMillis();
                        lastProbeText = text;
                        if (target == sectionStatusView && target != null) {
                            target.setText(text);
                        }
                    }
                });
            }
        }, "jarvis-port-probe").start();
    }

    private boolean portOpen(int port) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }


    /**
     * Intelligent projector screen. Android exposes no public API for
     * optical zoom, focus motor, keystone, projection mode or panel
     * colour on this firmware, so Jarvis detects/opens the manufacturer
     * apps that own those controls, guides calibration against its own
     * pattern, stores presets, and applies digital zoom/alignment to
     * the Jarvis interface plus Android brightness when permitted.
     */
    private void fillProjector(LinearLayout list) {
        addItem(list, "Calibração guiada (padrão Jarvis)",
                "Grade, cantos, foco, cinzas e cores • ajuste físico/keystone olhando o padrão",
                new ItemAction() {
                    @Override public void run() { showScreen("pattern"); }
                });
        addItem(list, "Preset atual: " + State.projectorPreset(this),
                "Zoom digital Jarvis " + Math.round(State.projectorZoom(this) * 100)
                        + "% • deslocamento " + State.projectorOffsetX(this) + ","
                        + State.projectorOffsetY(this)
                        + " • brilho alvo " + State.projectorBrightness(this)
                        + " • brilho Android " + ProjectorTools.systemBrightness(this),
                new ItemAction() {
                    @Override public void run() { showScreen("pattern"); }
                });
        // Standby (v4.18): two OKs on this very item — first arms it,
        // second within 10s locks (display off, network kept alive
        // for LAN wake, no shutdown). Leaving the screen rebuilds
        // the item unarmed; an expired arm only re-arms, never
        // executes late by accident.
        final boolean standbyAdmin = PowerControl.standbySupported(this);
        final long[] standbyArmedUntil = {0L};
        final Button[] standbyButton = new Button[1];
        final String standbyIdleText = standbyAdmin
                ? "Standby (apagar tela)\nApaga a tela sem desligar; "
                        + "rede fica acordada para acordar pelo Jarvis; "
                        + "OK duas vezes para confirmar"
                : "Standby (apagar tela) — indisponível\n"
                        + "Falta permissão de sobreposição ou de brilho";
        standbyButton[0] = addItem(list,
                standbyAdmin ? "Standby (apagar tela)"
                        : "Standby (apagar tela) — indisponível",
                standbyAdmin
                        ? "Apaga a tela sem desligar; rede acordada p/ wake LAN; OK duas vezes"
                        : "Falta permissão de sobreposição ou de brilho",
                new ItemAction() {
                    @Override public void run() {
                        if (!standbyAdmin) {
                            detail("Standby indisponível: falta permissão "
                                    + "de sobreposição ou de brilho.");
                            return;
                        }
                        long now = System.currentTimeMillis();
                        if (now > standbyArmedUntil[0]) {
                            standbyArmedUntil[0] = now + 10000L;
                            standbyButton[0].setText("Standby (apagar tela)"
                                    + "\nAperte OK de novo para apagar a tela "
                                    + "(expira em 10s; Voltar cancela)");
                            detail("Standby armado: aperte OK de novo "
                                    + "para apagar a tela.");
                            return;
                        }
                        standbyArmedUntil[0] = 0L;
                        String result = Tools.standby(MainActivity.this);
                        if ("ok".equals(result)) {
                            detail("Standby executado. Rede mantida "
                                    + "acordada; acorde pelo Jarvis "
                                    + "(botão no celular ou ação wake).");
                        } else {
                            standbyButton[0].setText(standbyIdleText);
                            detail("Standby não executou: " + result);
                        }
                    }
                });
        addItem(list, "Acordar projetor (wake)",
                "Estado atual: " + State.powerState(this)
                        + " • volta do standby sem botão físico",
                new ItemAction() {
                    @Override public void run() {
                        String result = Tools.wake(MainActivity.this);
                        detail("ok".equals(result)
                                ? "Wake confirmado: tela interativa."
                                : "Wake não confirmou: " + result);
                    }
                });
        String[][] presets = {
                {"Preset parede (padrão)", "parede", "100", "0", "0", "-1"},
                {"Preset quarto (menor, suave)", "quarto", "92", "0", "0", "140"},
                {"Preset sala (cheio, forte)", "sala", "100", "0", "0", "230"},
                {"Preset teto/invertido guiado", "teto", "96", "0", "0", "180"},
        };
        for (final String[] preset : presets) {
            addItem(list, preset[0],
                    "Zoom digital " + preset[2] + "% • brilho alvo " + preset[5]
                            + " • modo de projeção real fica no fabricante",
                    new ItemAction() {
                        @Override public void run() {
                            applyProjectorPreset(preset[1],
                                    Integer.parseInt(preset[2]) / 100f,
                                    Integer.parseInt(preset[3]),
                                    Integer.parseInt(preset[4]),
                                    Integer.parseInt(preset[5]));
                        }
                    });
        }
        addItem(list, "Zoom digital Jarvis +", "Aumenta só a interface Jarvis em 2%",
                new ItemAction() {
                    @Override public void run() { nudgeProjector(0.02f, 0, 0, 0); }
                });
        addItem(list, "Zoom digital Jarvis −", "Diminui só a interface Jarvis em 2%",
                new ItemAction() {
                    @Override public void run() { nudgeProjector(-0.02f, 0, 0, 0); }
                });
        addItem(list, "Alinhar Jarvis ← → ↑ ↓",
                "Desloca a interface Jarvis; alinhamento óptico é físico/fabricante",
                new ItemAction() {
                    @Override public void run() {
                        detail("Use os itens abaixo para deslocar o Jarvis. "
                                + "Para a imagem inteira: posição do projetor + keystone do fabricante.");
                    }
                });
        addItem(list, "Deslocar Jarvis para esquerda", "−8 px", new ItemAction() {
            @Override public void run() { nudgeProjector(0f, -8, 0, 0); }
        });
        addItem(list, "Deslocar Jarvis para direita", "+8 px", new ItemAction() {
            @Override public void run() { nudgeProjector(0f, 8, 0, 0); }
        });
        addItem(list, "Deslocar Jarvis para cima", "−8 px", new ItemAction() {
            @Override public void run() { nudgeProjector(0f, 0, -8, 0); }
        });
        addItem(list, "Deslocar Jarvis para baixo", "+8 px", new ItemAction() {
            @Override public void run() { nudgeProjector(0f, 0, 8, 0); }
        });
        addItem(list, "Brilho Android +", "Sobe o brilho do sistema quando permitido",
                new ItemAction() {
                    @Override public void run() { nudgeProjector(0f, 0, 0, 20); }
                });
        addItem(list, "Brilho Android −", "Desce o brilho do sistema quando permitido",
                new ItemAction() {
                    @Override public void run() { nudgeProjector(0f, 0, 0, -20); }
                });
        addItem(list, "Permitir Jarvis alterar brilho",
                ProjectorTools.canWriteSettings(this)
                        ? "Permissão já concedida" : "Abre a permissão oficial do Android",
                new ItemAction() {
                    @Override public void run() {
                        try {
                            startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (Exception e) {
                            detail("Firmware não expôs a permissão de brilho.");
                        }
                    }
                });
        addItem(list, "Keystone / correção trapezoidal (fabricante)",
                ProjectorTools.hasRole(this, "keystone")
                        ? "Aplicativo do fabricante detectado" : "Não detectado nesta build; abrir ajustes do fabricante",
                new ItemAction() {
                    @Override public void run() {
                        openAppKeywords("Keystone", "keystone", "trapez", "correction",
                                "chiptrip.settings", "cptp");
                    }
                });
        addItem(list, "Entrada HDMI (fabricante)",
                ProjectorTools.hasRole(this, "hdmi")
                        ? "Aplicativo HDMI detectado" : "Não detectado nesta build",
                new ItemAction() {
                    @Override public void run() { openAppKeywords("HDMI", "hdmi"); }
                });
        addItem(list, "Foco / modo de projeção / cor (fabricante)",
                "Sem API Android pública: abre ajustes/factory do fabricante quando exposto",
                new ItemAction() {
                    @Override public void run() {
                        openAppKeywords("ajustes do projetor", "projector", "projetor",
                                "focus", "foco", "chiptrip.settings", "cptp", "factory");
                    }
                });
        addItem(list, "Tela do Android", "Brilho, tempo limite e display",
                new ItemAction() {
                    @Override public void run() {
                        openSettings(Settings.ACTION_DISPLAY_SETTINGS, "Tela");
                    }
                });
        addItem(list, "Sensores e display detectados",
                ProjectorTools.sensorSummary(this) + " • " + ProjectorTools.displaySummary(this),
                new ItemAction() {
                    @Override public void run() {
                        detail(ProjectorTools.sensorSummary(MainActivity.this)
                                + " • " + ProjectorTools.displaySummary(MainActivity.this));
                    }
                });
        for (final ProjectorTools.ManufacturerApp app
                : ProjectorTools.manufacturerApps(this)) {
            addItem(list, "Fabricante: " + app.label,
                    app.role + " • " + app.packageName
                            + (app.launchable ? " • OK abre" : " • sem tela lançável detectada"),
                    new ItemAction() {
                        @Override public void run() {
                            AppCatalog.AppEntry entry =
                                    AppCatalog.findByPackage(MainActivity.this, app.packageName);
                            if (entry == null) {
                                detail("Sem tela lançável: " + app.label
                                        + ". Não forço componente interno do fabricante.");
                            } else if (dispatchOpenApp(MainActivity.this, entry) == null) {
                                detail("Não abriu: " + app.label);
                            }
                        }
                    });
        }
        addItem(list, "Limite honesto",
                "Zoom óptico, foco, keystone, modo e cor não têm API Android pública aqui; Jarvis guia, detecta e abre o fabricante, sem fingir controle",
                new ItemAction() {
                    @Override public void run() {
                        detail("Se o fabricante esconder o controle, ele não é controlável por app comum. "
                                + "O padrão Jarvis serve para ajustar posição, foco físico e keystone com referência.");
                    }
                });
    }

    private void applyProjectorPreset(String name, float zoom, int ox, int oy,
                                      int brightness) {
        State.setProjectorPreset(this, name, zoom, ox, oy, brightness);
        boolean wrote = brightness < 0
                || ProjectorTools.setSystemBrightness(this, brightness);
        State.log(this, "projector preset " + name);
        detail("Preset " + name + " aplicado ao Jarvis"
                + (brightness < 0 ? "." : wrote
                        ? " e brilho Android ajustado."
                        : "; brilho Android precisa da permissão acima."));
        showScreen("projector");
    }

    private void nudgeProjector(float zoomDelta, int dx, int dy, int brightDelta) {
        int brightness = State.projectorBrightness(this);
        if (brightDelta != 0) {
            int current = brightness >= 0 ? brightness
                    : Math.max(1, ProjectorTools.systemBrightness(this));
            brightness = Math.max(1, Math.min(255, current + brightDelta));
        }
        applyProjectorPreset(State.projectorPreset(this),
                State.projectorZoom(this) + zoomDelta,
                State.projectorOffsetX(this) + dx,
                State.projectorOffsetY(this) + dy,
                brightness);
    }

    private static String normalizeSearch(String s) {
        String n = java.text.Normalizer.normalize(s == null ? "" : s,
                java.text.Normalizer.Form.NFD);
        return n.replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).trim();
    }

    private void fillAppResults(LinearLayout results,
                                List<AppCatalog.AppEntry> all, String query) {
        results.removeAllViews();
        String q = normalizeSearch(query);
        int shown = 0;
        for (final AppCatalog.AppEntry app : all) {
            if (!q.isEmpty()
                    && !normalizeSearch(app.label + " " + app.packageName).contains(q)) {
                continue;
            }
            if (shown >= 60) continue;
            shown++;
            Button b = new Button(this);
            b.setText(app.label + "\n" + app.packageName
                    + "  •  OK = ferramentas, segurar = info");
            if (app.icon != null) {
                android.graphics.drawable.Drawable icon = app.icon.mutate();
                icon.setBounds(0, 0, dp(44), dp(44));
                b.setCompoundDrawables(icon, null, null, null);
                b.setCompoundDrawablePadding(dp(14));
            }
            b.setTextSize(16);
            b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            b.setPadding(dp(16), dp(10), dp(16), dp(10));
            b.setTextColor(Color.WHITE);
        b.setFocusable(true);
        b.setBackground(buttonSelector());
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    showScreen("app:" + app.packageName);
                }
            });
            b.setOnLongClickListener(new View.OnLongClickListener() {
                public boolean onLongClick(View v) {
                    openPackageInfo(app.packageName, app.label);
                    return true;
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(8);
            results.addView(b, lp);
        }
        if (shown == 0) {
            TextView empty = new TextView(this);
            empty.setText("Nenhum aplicativo encontrado para a busca.");
            empty.setTextSize(16);
            empty.setTextColor(Color.rgb(255, 214, 90));
            results.addView(empty);
        }
    }

    private void fillSection(String screen, LinearLayout list) {
        if (screen.startsWith("dir:")) {
            fillDirectory(new File(screen.substring(4)), list);
        } else if (screen.startsWith("app:")) {
            fillAppDetail(screen.substring(4), list);
        } else if ("help".equals(screen)) {
            fillHelp(list);
        } else if ("tools".equals(screen)) {
            fillTools(list);
        } else if ("system".equals(screen)) {
            fillSystem(list);
        } else if ("settings".equals(screen)) {
            addGroup(list, "AJUDA");
            addNav(list, "Ajuda / Tutorial",
                    tutorialProgressLabel()
                            + " • passo a passo para leigos, com prática guiada",
                    "help");
            addGroup(list, "CONEXÕES");
            addItem(list, "\uD83D\uDCF7 Conectar celular (QR Code)",
                    "Aponte a câmera do celular: baixa o controle ou configura sozinho, sem digitar IP nem token",
                    new ItemAction() {
                        public void run() {
                            connectPhoneReturn = "settings";
                            connectQrScopedOnly = false;
                            showScreen("connect_phone");
                        }
                    });
            addNav(list, "Rede e Wi-Fi", "Wi-Fi e redes", "network");
            addNav(list, "Bluetooth Jarvis", "Parear, conectar HID e esquecer sem sair do Jarvis", "bluetooth");
            addNav(list, "Acesso remoto", "Jarvis LAN, SSH e RustDesk", "remote");
            addGroup(list, "PROJETOR");
            addNav(list, "Projetor inteligente", "Alinhamento, keystone, zoom, foco, brilho e presets", "projector");
            addNav(list, "Tela / HDMI / Keystone", "Display, entrada HDMI, foco e correção", "display");
            addNav(list, "Som", "Volume e saída de áudio", "sound");
            addGroup(list, "CONTEÚDO");
            addNav(list, "Aplicativos", "Abrir, informações e desinstalar pelo sistema", "apps");
            addNav(list, "Arquivos / Download", "Instaladores e arquivos baixados", "files");
            addNav(list, "Armazenamento / Limpeza", "Espaço livre e bloatware aprovado", "storage");
            addGroup(list, "JARVIS");
            addNav(list, "Atalhos / box do canto", "Alça \u2261 J sobre os apps, tecla MENU ou botão Atalhos na Home", "tools");
            addNav(list, "Aprovação", "Pedidos aguardando Aprovar/Recusar", "approval");
            addNav(list, "Teste do controle", "Captura keyCode/scanCode do OK físico", "remote_test");
            addNav(list, "Jarvis sistema principal", "Device Owner, Home e atualização", "system");
            addNav(list, "Sobre o projetor", "Modelo, Android, tela e estado", "about");
            addGroup(list, "SISTEMA ANDROID");
            addItem(list, "Data e hora", "Tela real do Android", new ItemAction() {
                public void run() { openSettings(Settings.ACTION_DATE_SETTINGS, "Data e hora"); }
            });
            addItem(list, "Idioma", "Tela real do Android", new ItemAction() {
                public void run() { openSettings(Settings.ACTION_LOCALE_SETTINGS, "Idioma"); }
            });
            addItem(list, "Segurança", "Tela real do Android; pode pedir PIN", new ItemAction() {
                public void run() { openSettings(Settings.ACTION_SECURITY_SETTINGS, "Segurança"); }
            });
            addItem(list, "Notificações do Jarvis", "Tela real por aplicativo", new ItemAction() {
                public void run() {
                    try {
                        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                        i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                        startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    } catch (Exception e) {
                        detail("O firmware não expôs notificações por app.");
                        openSettings(Settings.ACTION_SETTINGS, "Configurações");
                    }
                }
            });
            addItem(list, "Aplicativos padrão / Home", "Jarvis como tela inicial; fábrica fica como volta", new ItemAction() {
                public void run() { requestHomeRole(); }
            });
            addItem(list, "Bateria e segundo plano", "Evitar o firmware matar Jarvis, SSH e RustDesk", new ItemAction() {
                public void run() { requestBatteryUnrestricted(); }
            });
            addNav(list, "Desenvolvedor", "Depuração e opções escondidas pelo firmware", "developer");
            addItem(list, "Configurações do Android (geral)", "Caminho original do firmware", new ItemAction() {
                public void run() { openSettings(Settings.ACTION_SETTINGS, "Configurações"); }
            });
        } else if ("apps".equals(screen)) {
            reloadApps(false);
            final List<AppCatalog.AppEntry> all = new ArrayList<>(apps);
            addItem(list, "Atualizar lista", all.size() + " aplicativos lançáveis", new ItemAction() {
                public void run() { refreshAppsUi(true); }
            });
            addItem(list, "Gerenciar aplicativos do Android", "Tela real do sistema", new ItemAction() {
                public void run() {
                    openSettings(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS, "Aplicativos");
                }
            });
            final EditText search = new EditText(this);
            search.setHint("Buscar aplicativo pelo nome");
            search.setTextSize(18);
            search.setTextColor(Color.WHITE);
            search.setHintTextColor(Color.rgb(120, 145, 175));
            search.setSingleLine(true);
            search.setFocusable(true);
            search.setBackground(buttonSelector());
            search.setPadding(dp(16), dp(10), dp(16), dp(10));
            LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            searchLp.bottomMargin = dp(10);
            list.addView(search, searchLp);
            final LinearLayout results = new LinearLayout(this);
            results.setOrientation(LinearLayout.VERTICAL);
            list.addView(results);
            fillAppResults(results, all, "");
            search.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                public void onTextChanged(CharSequence s, int a, int b, int c) {
                    fillAppResults(results, all, s == null ? "" : s.toString());
                }
                public void afterTextChanged(Editable s) {}
            });
            if (false) for (final AppCatalog.AppEntry app : all) {
                Button b = new Button(this);
                b.setText(app.label + "\n" + app.packageName + "  •  "
                        + Tools.appSizeLabel(this, app.packageName)
                        + "  •  OK = ferramentas, segurar = info");
                b.setTextSize(16);
                b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                b.setPadding(dp(16), dp(10), dp(16), dp(10));
                b.setTextColor(Color.WHITE);
        b.setFocusable(true);
        b.setBackground(buttonSelector());
                b.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        showScreen("app:" + app.packageName);
                    }
                });
                b.setOnLongClickListener(new View.OnLongClickListener() {
                    public boolean onLongClick(View v) {
                        openPackageInfo(app.packageName, app.label);
                        return true;
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = dp(8);
                list.addView(b, lp);
            }
        } else if ("files".equals(screen)) {
            fillFileRoots(list);
        } else if ("bluetooth".equals(screen)) {
            fillBluetooth(list);
        } else if ("network".equals(screen)) {
            addItem(list, "Wi-Fi", "IP atual: " + LanServer.localIp(), new ItemAction() {
                public void run() { openSettings(Settings.ACTION_WIFI_SETTINGS, "Wi-Fi"); }
            });
            addItem(list, "Redes sem fio", "Tela real do Android", new ItemAction() {
                public void run() { openSettings(Settings.ACTION_WIRELESS_SETTINGS, "Redes sem fio"); }
            });
            addNav(list, "Bluetooth Jarvis", "Controle, áudio, pareamento e HID internos", "bluetooth");
            addItem(list, "IP do Wi-Fi", "Detalhes da rede atual", new ItemAction() {
                public void run() { openSettings(Settings.ACTION_WIFI_IP_SETTINGS, "IP do Wi-Fi"); }
            });
            addItem(list, "Uso de dados", "Tela real, se o firmware expuser", new ItemAction() {
                public void run() { openSettings(Settings.ACTION_DATA_USAGE_SETTINGS, "Uso de dados"); }
            });
            addItem(list, "VPN", "Tela real, se existir", new ItemAction() {
                public void run() { openSettings(Settings.ACTION_VPN_SETTINGS, "VPN"); }
            });
        } else if ("projector".equals(screen)) {
            fillProjector(list);
        } else if ("display".equals(screen)) {
            addItem(list, "Tela do Android", "Brilho, tempo limite e display", new ItemAction() {
                public void run() { openSettings(Settings.ACTION_DISPLAY_SETTINGS, "Tela"); }
            });
            addItem(list, "Entrada HDMI", "Aplicativo do fabricante, se instalado", new ItemAction() {
                public void run() { openAppKeywords("HDMI", "hdmi"); }
            });
            addItem(list, "Keystone / correção trapezoidal", "Aplicativo do fabricante, se instalado", new ItemAction() {
                public void run() { openAppKeywords("Keystone", "keystone", "trapez", "correction"); }
            });
            addItem(list, "Foco / ajustes do projetor", "Aplicativo do fabricante, se instalado", new ItemAction() {
                public void run() {
                    openAppKeywords("ajustes do projetor",
                            "projector", "projetor", "focus", "foco", "factory");
                }
            });
            addItem(list, "Transmitir / Cast", "Tela real, se o firmware expuser", new ItemAction() {
                public void run() { openSettings(Settings.ACTION_CAST_SETTINGS, "Transmitir"); }
            });
            addItem(list, "Proteção de tela", "Tela real, se existir", new ItemAction() {
                public void run() { openSettings(Settings.ACTION_DREAM_SETTINGS, "Proteção de tela"); }
            });
        } else if ("sound".equals(screen)) {
            addItem(list, "Som do Android", "Saída e volume do sistema", new ItemAction() {
                public void run() { openSettings(Settings.ACTION_SOUND_SETTINGS, "Som"); }
            });
            addItem(list, "Aumentar volume", "Volume de mídia agora", new ItemAction() {
                public void run() { adjustVolume(1); }
            });
            addItem(list, "Diminuir volume", "Volume de mídia agora", new ItemAction() {
                public void run() { adjustVolume(-1); }
            });
            addItem(list, "Silenciar / reativar", "Volume de mídia agora", new ItemAction() {
                public void run() { toggleMute(); }
            });
            addNav(list, "Bluetooth Jarvis", "Parear caixa, fone ou mouse HID sem sair do Jarvis", "bluetooth");
        } else if ("storage".equals(screen)) {
            addItem(list, "Armazenamento do Android", "Tela real do sistema", new ItemAction() {
                public void run() {
                    openSettings(Settings.ACTION_INTERNAL_STORAGE_SETTINGS, "Armazenamento");
                }
            });
            addItem(list, "Gerenciar aplicativos", "Desinstalar bloatware pelo sistema, com seu toque", new ItemAction() {
                public void run() {
                    openSettings(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS, "Aplicativos");
                }
            });
            addItem(list, "Limpar cache do Jarvis", "Só o cache do nosso launcher; nenhum dado pessoal", new ItemAction() {
                public void run() {
                    long freed = clearOwnCache();
                    detail("Cache do Jarvis limpo: " + (freed / 1024) + " KB.");
                    showScreen("storage");
                }
            });
            addItem(list, "Pedir limpeza aprovada no celular",
                    "Registra pedido no HUD; nada é apagado automaticamente", new ItemAction() {
                        public void run() {
                            State.setPendingRequest(MainActivity.this,
                                    "limpeza de bloatware/armazenamento");
                            detail("Pedido registrado. Nada executado sem aprovação.");
                        }
                    });
            String[] candidates = {"antivirus", "cleaner", "vpn booster", "netflix",
                    "youcine", "livetv", "youtube tv", "zapptv", "downloader",
                    "clearmemory", "cinegato"};
            for (final AppCatalog.AppEntry app : AppCatalog.list(this, false)) {
                String hay = (app.label + " " + app.packageName).toLowerCase(Locale.ROOT);
                boolean candidate = false;
                for (String c : candidates) if (hay.contains(c)) candidate = true;
                if (!candidate) continue;
                addItem(list, "Revisar: " + app.label,
                        app.packageName + "  •  OK abre info para desinstalar pelo sistema",
                        new ItemAction() {
                            public void run() {
                                openPackageInfo(app.packageName, app.label);
                            }
                        });
            }
        } else if ("developer".equals(screen)) {
            addItem(list, "Opções de desenvolvedor", "Tela real; pode estar oculta até ativar", new ItemAction() {
                public void run() {
                    openSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
                            "Opções de desenvolvedor");
                }
            });
            addItem(list, "Sobre para ativar desenvolvedor", "Toque repetido no número da versão, na tela real", new ItemAction() {
                public void run() { openSettings(Settings.ACTION_DEVICE_INFO_SETTINGS, "Sobre"); }
            });
            addItem(list, "Termux", "Terminal instalado, se existir", new ItemAction() {
                public void run() { openAppKeywords("Termux", "termux"); }
            });
            addItem(list, "SimpleSSHD", "SSH leve na porta 2222", new ItemAction() {
                public void run() { openAppKeywords("SimpleSSHD", "simplesshd", "sshd"); }
            });
            addItem(list, "Estado da depuração", "ADB de rede não abriu nesta build; SSH é a rota", new ItemAction() {
                public void run() {
                    detail("Nesta build o ADB por rede não subiu pelos toggles. "
                            + "Usamos SimpleSSHD por chave, só na LAN.");
                }
            });
        } else if ("about".equals(screen)) {
            addItem(list, Build.MANUFACTURER + " " + Build.MODEL,
                    "Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT
                            + ")  •  " + Build.DISPLAY, new ItemAction() {
                        public void run() {
                            openSettings(Settings.ACTION_DEVICE_INFO_SETTINGS, "Sobre");
                        }
                    });
            addItem(list, "Tela física alvo", "1024x600, densidade "
                    + getResources().getDisplayMetrics().densityDpi, new ItemAction() {
                        public void run() { detail("Interface Jarvis desenhada para 1024x600."); }
                    });
            addItem(list, "Jarvis Launcher 3.0", "Home, configurações e comandos internos", new ItemAction() {
                public void run() { openPackageInfo(getPackageName(), "Jarvis Launcher"); }
            });
            addItem(list, "Launcher de fábrica", "Mantido instalado como volta garantida", new ItemAction() {
                public void run() {
                    detail("Não desativamos o launcher de fábrica: ele é a volta "
                            + "e pode segurar foco/keystone neste firmware.");
                }
            });
        } else if ("remote".equals(screen)) {
            addItem(list, "Jarvis LAN " + LanServer.localIp() + ":" + LanServer.PORT,
                    "Token na Home/HUD; comandos allowlisted, sem shell", new ItemAction() {
                        public void run() { showScreen("hud"); }
                    });
            addItem(list, "SimpleSSHD (SSH 2222)", "Abrir para START em primeiro plano", new ItemAction() {
                public void run() { openAppKeywords("SimpleSSHD", "simplesshd", "sshd"); }
            });
            addItem(list, "RustDesk", "Tela remota; sem acessibilidade nesta build é visualização", new ItemAction() {
                public void run() { openAppKeywords("RustDesk", "rustdesk"); }
            });
            addItem(list, "Termux", "Terminal local; o firmware costuma matá-lo", new ItemAction() {
                public void run() { openAppKeywords("Termux", "termux"); }
            });
            addItem(list, "Bateria sem restrições do Jarvis", "Ajuda o servidor a sobreviver", new ItemAction() {
                public void run() { requestBatteryUnrestricted(); }
            });
            addItem(list, "Info do Jarvis no sistema", "Bateria, armazenamento e permissões reais", new ItemAction() {
                public void run() { openPackageInfo(getPackageName(), "Jarvis Launcher"); }
            });
        } else if ("hud".equals(screen)) {
            String message = State.message(this);
            String pending = State.pendingRequest(this);
            String last = State.lastOpen(this);
            addItem(list, "Mensagem no HUD", message == null || message.isEmpty()
                    ? "nenhuma" : message, new ItemAction() {
                        public void run() { showScreen("home"); }
                    });
            addItem(list, "Pedido aguardando aprovação", pending == null || pending.isEmpty()
                    ? "nenhum" : pending, new ItemAction() {
                        public void run() {
                            detail("Irreversível só executa após aprovação no celular.");
                        }
                    });
            addItem(list, "Último open_app", last == null || last.isEmpty()
                    ? "nenhum" : last, new ItemAction() {
                        public void run() {
                            detail("Confirmação real: transição de primeiro plano, "
                                    + "sem transição ou processo interrompido.");
                        }
                    });
            if (State.isOwnerMode(this)) {
                addItem(list, "Token LAN", State.token(this) + "  •  revogável abaixo", new ItemAction() {
                    public void run() { detail("Token só na LAN doméstica; não exponha a porta."); }
                });
            } else {
                addItem(list, "Token LAN", "desligado no modo cliente", new ItemAction() {
                    public void run() { detail("No modo cliente só cliente escopado entra pela rede. Voltar a dono exige presença física nesta tela."); }
                });
            }
            addItem(list, "Modo do aparelho: "
                    + ProductMode.label(State.productMode(this)),
                    State.isOwnerMode(this)
                            ? "Dono: chave-mestra, terminal e arquivos. Toque para entregar como cliente."
                            : "Cliente: só controle escopado. Toque para voltar a dono com presença física.",
                    new ItemAction() {
                        public void run() { showScreen("mode_transition"); }
                    });
            addItem(list, "Conectar outra IA", "Gera código de pareamento de 5 minutos", new ItemAction() {
                public void run() {
                    try {
                        org.json.JSONObject r = AgentAccess.startPairing(MainActivity.this, null);
                        detail("Código: " + r.optString("pairing_code") + "  •  aparelho " + r.optString("device_id"));
                    } catch (Exception e) { detail("Falha ao gerar código."); }
                }
            });
            addItem(list, "Novo token LAN", "O antigo para de valer na hora", new ItemAction() {
                public void run() {
                    if (!State.isOwnerMode(MainActivity.this)) {
                        detail("Modo cliente: token permanente desligado.");
                        return;
                    }
                    State.rotateToken(MainActivity.this);
                    detail("Token trocado.");
                    showScreen("hud");
                }
            });
            addItem(list, "Limpar mensagem/pedido", "Limpa só o HUD do Jarvis", new ItemAction() {
                public void run() {
                    State.setMessage(MainActivity.this, "");
                    State.setPendingRequest(MainActivity.this, "");
                    showScreen("hud");
                }
            });
            addItem(list, "Tornar Home padrão", "Pedido oficial do Android", new ItemAction() {
                public void run() { requestHomeRole(); }
            });
        }
    }



    // ------------------------------------------------ Tutorial / Ajuda
    // Passo a passo para leigos (v4.69). Navegação só com setas/OK/
    // Voltar, progresso salvo a cada passo, tarefa prática guiada
    // quando segura e confirmação visual verde. Sair/Home funcionam
    // em qualquer passo: o tutorial nunca prende a Home nem o
    // YouTube, e a box do canto não muda de comportamento aqui.

    private final Runnable tutorialPulse = new Runnable() {
        @Override
        public void run() {
            View v = tutorialPulseView;
            if (v == null || !"tutorial".equals(currentScreen)) return;
            v.setAlpha(v.getAlpha() > 0.7f ? 0.45f : 1f);
            handler.postDelayed(this, 550L);
        }
    };

    private void startTutorialPulse(View view) {
        stopTutorialPulse();
        tutorialPulseView = view;
        if (view != null) {
            view.setAlpha(1f);
            handler.postDelayed(tutorialPulse, 550L);
        }
    }

    private void stopTutorialPulse() {
        handler.removeCallbacks(tutorialPulse);
        if (tutorialPulseView != null) tutorialPulseView.setAlpha(1f);
        tutorialPulseView = null;
    }

    private String tutorialProgressLabel() {
        if (State.tutorialCompleted(this)) return "Tutorial concluído ✓";
        int step = Math.min(State.tutorialStep(this),
                Tutorial.count() - 1);
        if (step <= 0) return "Tutorial ainda não começado";
        int pct = step * 100 / Math.max(1, Tutorial.count() - 1);
        return "Passo " + (step + 1) + " de " + Tutorial.count()
                + " • " + pct + "%";
    }

    private void openTutorial(int step, String returnTo) {
        tutorialReturnTo = returnTo;
        showScreen("tutorial:" + step);
    }

    /** Menu da Ajuda: continuar, repetir, tópicos e progresso. */
    private void fillHelp(LinearLayout list) {
        final int step = Math.min(State.tutorialStep(this),
                Tutorial.count() - 1);
        if (State.tutorialCompleted(this)) {
            addItem(list, "Repetir o tutorial do início",
                    "Você já concluiu ✓ • repetir apaga o progresso e as tarefas feitas",
                    new ItemAction() {
                        public void run() {
                            State.resetTutorial(MainActivity.this);
                            openTutorial(0, "help");
                        }
                    });
        } else if (step > 0) {
            addItem(list, "Continuar o tutorial",
                    tutorialProgressLabel() + " • " + Tutorial.step(step).topic
                            + ": " + Tutorial.step(step).title,
                    new ItemAction() {
                        public void run() { openTutorial(step, "help"); }
                    });
            addItem(list, "Começar do início (repetir)",
                    "Apaga o progresso salvo e volta ao primeiro passo",
                    new ItemAction() {
                        public void run() {
                            State.resetTutorial(MainActivity.this);
                            openTutorial(0, "help");
                        }
                    });
        } else {
            addItem(list, "Começar o tutorial",
                    Tutorial.count() + " passos curtos, com prática guiada e saída livre",
                    new ItemAction() {
                        public void run() { openTutorial(0, "help"); }
                    });
        }
        addGroup(list, "TÓPICOS (ir direto ao assunto)");
        for (int i = 0; i < Tutorial.count(); i++) {
            final int index = i;
            Tutorial.Step s = Tutorial.step(i);
            boolean done = s.task != Tutorial.TASK_NONE
                    && State.tutorialTaskDone(this, s.id);
            addItem(list, (done ? "✓ " : "") + s.topic,
                    s.title + (s.task == Tutorial.TASK_NONE
                            ? "" : " • tem prática guiada"),
                    new ItemAction() {
                        public void run() { openTutorial(index, "help"); }
                    });
        }
        addGroup(list, "PROGRESSO");
        addItem(list, "Apagar progresso do tutorial",
                tutorialProgressLabel() + " • volta ao início, sem apagar mais nada",
                new ItemAction() {
                    public void run() {
                        State.resetTutorial(MainActivity.this);
                        detail("Progresso do tutorial apagado.");
                        showScreen("help");
                    }
                });
    }

    private Button tutorialNavButton(String label, ItemAction action) {
        final ItemAction a = action;
        Button b = footerButton(label, new View.OnClickListener() {
            @Override
            public void onClick(View v) { a.run(); }
        });
        b.setTextSize(17);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, dp(56), 1f);
        lp.rightMargin = dp(8);
        b.setLayoutParams(lp);
        return b;
    }

    private Button tutorialTaskButton(String label, ItemAction action) {
        final ItemAction a = action;
        Button b = footerButton(label, new View.OnClickListener() {
            @Override
            public void onClick(View v) { a.run(); }
        });
        b.setTextSize(18);
        b.setPadding(dp(18), dp(12), dp(18), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(56));
        lp.rightMargin = dp(10);
        lp.topMargin = dp(10);
        b.setLayoutParams(lp);
        return b;
    }

    /** Confirmação visual da tarefa prática do passo atual. */
    private void markTutorialTaskDone(boolean focusNext) {
        markTutorialTaskDone(focusNext,
                "✓ Muito bem! Tarefa feita. Aperte Avançar quando quiser.");
    }

    private void markTutorialTaskDone(boolean focusNext, String message) {
        Tutorial.Step s = Tutorial.step(tutorialStep);
        if (s.task == Tutorial.TASK_NONE) return;
        State.setTutorialTaskDone(this, s.id, true);
        stopTutorialPulse();
        if (tutorialBadgeView != null) {
            tutorialBadgeView.setText("✓ FEITO");
            tutorialBadgeView.setBackground(rounded(
                    Color.rgb(20, 90, 45), Color.rgb(80, 220, 140), 2));
            tutorialBadgeView.setTextColor(Color.WHITE);
        }
        if (tutorialConfirmView != null) {
            tutorialConfirmView.setText(message);
            tutorialConfirmView.setVisibility(View.VISIBLE);
        }
        if (focusNext && tutorialNextButton != null) {
            tutorialNextButton.requestFocus();
        }
    }

    private View buildTutorialScreen(int requestedStep) {
        final int step = Math.max(0,
                Math.min(Tutorial.count() - 1, requestedStep));
        tutorialStep = step;
        State.setTutorialStep(this, step);
        final Tutorial.Step s = Tutorial.step(step);
        final boolean last = step == Tutorial.count() - 1;
        final boolean taskDone = s.task != Tutorial.TASK_NONE
                && State.tutorialTaskDone(this, s.id);

        int pad = dp(24);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(7, 13, 26));
        root.setPadding(pad, dp(14), pad, dp(12));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView headerTitle = new TextView(this);
        headerTitle.setText("Ajuda • Tutorial");
        headerTitle.setTextSize(17);
        headerTitle.setTextColor(Color.rgb(0, 200, 255));
        headerTitle.setTypeface(headerTitle.getTypeface(),
                android.graphics.Typeface.BOLD);
        header.addView(headerTitle);
        TextView progressText = new TextView(this);
        progressText.setText("Passo " + (step + 1) + " de "
                + Tutorial.count() + "  •  " + s.topic);
        progressText.setTextSize(15);
        progressText.setTextColor(Color.rgb(160, 185, 215));
        progressText.setGravity(Gravity.END);
        header.addView(progressText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(header);

        // Barra de progresso em segmentos: amarelo = passo atual,
        // azul = já passou, escuro = falta. Cor só, sem mover nada.
        LinearLayout segments = new LinearLayout(this);
        segments.setOrientation(LinearLayout.HORIZONTAL);
        segments.setPadding(0, dp(8), 0, dp(4));
        for (int i = 0; i < Tutorial.count(); i++) {
            View seg = new View(this);
            seg.setBackgroundColor(i == step
                    ? Color.rgb(255, 214, 0)
                    : i < step ? Color.rgb(0, 200, 255)
                            : Color.rgb(30, 55, 90));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, dp(7), 1f);
            lp.rightMargin = i == Tutorial.count() - 1 ? 0 : dp(4);
            segments.addView(seg, lp);
        }
        root.addView(segments);

        TextView title = new TextView(this);
        title.setText(s.title);
        title.setTextSize(30);
        title.setTextColor(Color.WHITE);
        title.setTypeface(title.getTypeface(),
                android.graphics.Typeface.BOLD);
        title.setPadding(0, dp(6), 0, dp(4));
        root.addView(title);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        TextView body = new TextView(this);
        body.setText(s.body);
        body.setTextSize(20);
        body.setLineSpacing(0f, 1.25f);
        body.setTextColor(Color.rgb(230, 240, 255));
        content.addView(body);

        Button firstTaskButton = null;
        if (s.task != Tutorial.TASK_NONE) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(rounded(Color.rgb(13, 24, 44),
                    Color.rgb(255, 214, 0), 2));
            card.setPadding(dp(18), dp(12), dp(18), dp(14));
            LinearLayout.LayoutParams cardLp =
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            cardLp.topMargin = dp(14);
            card.setLayoutParams(cardLp);

            tutorialBadgeView = new TextView(this);
            tutorialBadgeView.setText(taskDone ? "✓ FEITO" : "● TENTE AGORA");
            tutorialBadgeView.setTextSize(15);
            tutorialBadgeView.setTypeface(tutorialBadgeView.getTypeface(),
                    android.graphics.Typeface.BOLD);
            tutorialBadgeView.setTextColor(taskDone
                    ? Color.WHITE : Color.BLACK);
            tutorialBadgeView.setBackground(rounded(
                    taskDone ? Color.rgb(20, 90, 45)
                            : Color.rgb(255, 214, 0),
                    taskDone ? Color.rgb(80, 220, 140) : Color.WHITE, 2));
            tutorialBadgeView.setPadding(dp(12), dp(5), dp(12), dp(5));
            tutorialBadgeView.setLayoutParams(
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT));
            card.addView(tutorialBadgeView);

            TextView taskText = new TextView(this);
            taskText.setText(s.taskText);
            taskText.setTextSize(18);
            taskText.setLineSpacing(0f, 1.25f);
            taskText.setTextColor(Color.WHITE);
            taskText.setPadding(0, dp(8), 0, 0);
            card.addView(taskText);

            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setGravity(Gravity.CENTER_VERTICAL);
            if (s.task == Tutorial.TASK_HOME) {
                firstTaskButton = tutorialTaskButton(
                        "⌂ Ir para a Home agora", new ItemAction() {
                            public void run() {
                                State.setTutorialTaskDone(
                                        MainActivity.this, s.id, true);
                                State.setTutorialStep(
                                        MainActivity.this, step + 1);
                                toast("✓ Isso! Você voltou para a Home. "
                                        + "Continue em Configurações → "
                                        + "Ajuda / Tutorial.");
                                showScreen("home");
                            }
                        });
                actions.addView(firstTaskButton);
            } else if (s.task == Tutorial.TASK_YOUTUBE) {
                firstTaskButton = tutorialTaskButton(
                        "▶ Abrir o YouTube agora", new ItemAction() {
                            public void run() {
                                AppCatalog.AppEntry app =
                                        AppCatalog.findByPackage(
                                                MainActivity.this,
                                                "com.google.android.youtube.tv");
                                if (app == null) {
                                    app = AppCatalog.findByLabelContains(
                                            MainActivity.this, "youtube");
                                }
                                if (app == null) {
                                    toast("YouTube não encontrado neste "
                                            + "aparelho. Pode só avançar.");
                                    return;
                                }
                                State.setTutorialTaskDone(
                                        MainActivity.this, s.id, true);
                                State.setTutorialStep(
                                        MainActivity.this, step + 1);
                                if (dispatchOpenApp(
                                        MainActivity.this, app) == null) {
                                    toast("Não abriu: " + app.label
                                            + ". Pode só avançar.");
                                }
                            }
                        });
                actions.addView(firstTaskButton);
            } else if (s.task == Tutorial.TASK_VOLUME) {
                Button down = tutorialTaskButton("Volume −",
                        new ItemAction() {
                            public void run() {
                                adjustVolume(-1);
                                markTutorialTaskDone(false);
                            }
                        });
                actions.addView(down);
                firstTaskButton = tutorialTaskButton("Volume +",
                        new ItemAction() {
                            public void run() {
                                adjustVolume(1);
                                markTutorialTaskDone(false);
                            }
                        });
                actions.addView(firstTaskButton);
            } else if (s.task == Tutorial.TASK_BOX) {
                firstTaskButton = tutorialTaskButton(
                        "≡ Mostrar a box do canto", new ItemAction() {
                            public void run() {
                                if (!Tools.canOverlay(MainActivity.this)) {
                                    toast("A box precisa da permissão de "
                                            + "sobreposição: Ferramentas → "
                                            + "Atalhos / box do canto.");
                                    return;
                                }
                                // Mesmo caminho do botão Atalhos da
                                // Home: a box não muda de comportamento.
                                if (OverlayHud.show(MainActivity.this)) {
                                    markTutorialTaskDone(false,
                                            "✓ Box aberta no canto superior "
                                            + "direito. Escolha Ocultar para "
                                            + "recolher e depois Avançar.");
                                } else {
                                    toast("A box não abriu neste "
                                            + "firmware. Pode só avançar.");
                                }
                            }
                        });
                actions.addView(firstTaskButton);
            } else if (s.task == Tutorial.TASK_LASER_DEMO) {
                final TextView dot = new TextView(this);
                dot.setText("●");
                dot.setTextSize(44);
                dot.setTextColor(Color.rgb(255, 45, 45));
                dot.setGravity(Gravity.CENTER);
                dot.setVisibility(View.INVISIBLE);
                dot.setLayoutParams(new LinearLayout.LayoutParams(
                        dp(72), dp(56)));
                firstTaskButton = tutorialTaskButton(
                        "● Mostrar mira de exemplo", new ItemAction() {
                            public void run() {
                                // Só desenho nesta tela: o laser de
                                // verdade nunca liga pelo tutorial.
                                dot.setVisibility(View.VISIBLE);
                                markTutorialTaskDone(false,
                                        "✓ Essa é a mira. No uso real ela "
                                        + "segue o celular e clica onde "
                                        + "está apontando.");
                                startTutorialPulse(dot);
                            }
                        });
                actions.addView(firstTaskButton);
                actions.addView(dot);
            } else if (s.task == Tutorial.TASK_PAIR) {
                firstTaskButton = tutorialTaskButton(
                        "Gerar código de pareamento", new ItemAction() {
                            public void run() {
                                try {
                                    org.json.JSONObject r =
                                            AgentAccess.startPairing(
                                                    MainActivity.this, null);
                                    markTutorialTaskDone(false,
                                            "✓ Código: "
                                            + r.optString("pairing_code")
                                            + "  •  vale 5 minutos, uma vez "
                                            + "só. Informe na IA para "
                                            + "conectar.");
                                } catch (Exception e) {
                                    toast("Não consegui gerar o código "
                                            + "agora. Pode só avançar.");
                                }
                            }
                        });
                actions.addView(firstTaskButton);
            }
            if (actions.getChildCount() > 0) card.addView(actions);
            content.addView(card);
            if (!taskDone) startTutorialPulse(tutorialBadgeView);
        } else {
            tutorialBadgeView = null;
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setFocusable(false);
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        tutorialConfirmView = new TextView(this);
        tutorialConfirmView.setTextSize(17);
        tutorialConfirmView.setTypeface(
                tutorialConfirmView.getTypeface(),
                android.graphics.Typeface.BOLD);
        tutorialConfirmView.setTextColor(Color.WHITE);
        tutorialConfirmView.setBackground(rounded(
                Color.rgb(20, 90, 45), Color.rgb(80, 220, 140), 2));
        tutorialConfirmView.setPadding(dp(14), dp(9), dp(14), dp(9));
        LinearLayout.LayoutParams confirmLp =
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        confirmLp.topMargin = dp(8);
        confirmLp.bottomMargin = dp(8);
        tutorialConfirmView.setLayoutParams(confirmLp);
        if (taskDone) {
            tutorialConfirmView.setText(
                    "✓ Você já fez esta tarefa. Pode avançar ou repetir.");
            tutorialConfirmView.setVisibility(View.VISIBLE);
        } else {
            tutorialConfirmView.setVisibility(View.GONE);
        }
        root.addView(tutorialConfirmView);

        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setGravity(Gravity.CENTER_VERTICAL);
        Button backButton = tutorialNavButton("← Voltar",
                new ItemAction() {
                    public void run() {
                        if (step > 0) showTutorialStep(step - 1);
                        else showScreen(tutorialReturnTo);
                    }
                });
        nav.addView(backButton);
        Button skipButton = tutorialNavButton("Pular",
                new ItemAction() {
                    public void run() {
                        if (last) {
                            State.setTutorialCompleted(
                                    MainActivity.this, true);
                            showScreen("home");
                        } else {
                            showTutorialStep(step + 1);
                        }
                    }
                });
        nav.addView(skipButton);
        Button repeatButton = tutorialNavButton("↺ Repetir",
                new ItemAction() {
                    public void run() {
                        if (last) {
                            State.resetTutorial(MainActivity.this);
                            showTutorialStep(0);
                        } else {
                            // Repetir o passo: limpa só a confirmação
                            // desta tarefa para praticar de novo.
                            State.setTutorialTaskDone(
                                    MainActivity.this, s.id, false);
                            showTutorialStep(step);
                        }
                    }
                });
        nav.addView(repeatButton);
        Button exitButton = tutorialNavButton("Sair",
                new ItemAction() {
                    public void run() {
                        State.setTutorialStep(MainActivity.this, step);
                        showScreen(tutorialReturnTo);
                    }
                });
        nav.addView(exitButton);
        tutorialNextButton = tutorialNavButton(
                step == 0 ? "Começar →"
                        : last ? "Concluir ✓" : "Avançar →",
                new ItemAction() {
                    public void run() {
                        if (last) {
                            State.setTutorialCompleted(
                                    MainActivity.this, true);
                            State.setTutorialStep(MainActivity.this, step);
                            toast("Tutorial concluído ✓ "
                                    + "Ajuda fica em Configurações.");
                            showScreen("home");
                        } else {
                            showTutorialStep(step + 1);
                        }
                    }
                });
        tutorialNextButton.setLayoutParams(new LinearLayout.LayoutParams(
                0, dp(56), 1.25f));
        nav.addView(tutorialNextButton);
        root.addView(nav);

        TextView hint = new TextView(this);
        hint.setText("Setas andam  •  OK confirma  •  Voltar = passo "
                + "anterior  •  Home sai para a tela inicial");
        hint.setTextSize(13);
        hint.setTextColor(Color.rgb(120, 145, 175));
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(6), 0, 0);
        root.addView(hint);

        if (s.task == Tutorial.TASK_FOCUS && !taskDone) {
            // Prática do primeiro passo: trocar o botão amarelo com
            // as setas confirma, sem tirar o foco da pessoa.
            View.OnFocusChangeListener practiced =
                    new View.OnFocusChangeListener() {
                        @Override
                        public void onFocusChange(View v, boolean hasFocus) {
                            if (hasFocus) markTutorialTaskDone(false);
                        }
                    };
            backButton.setOnFocusChangeListener(practiced);
            skipButton.setOnFocusChangeListener(practiced);
            repeatButton.setOnFocusChangeListener(practiced);
            exitButton.setOnFocusChangeListener(practiced);
        }

        // Foco inicial: no botão da tarefa quando há prática pendente
        // (é onde a ação acontece), senão em Avançar/Começar.
        if (firstTaskButton != null && !taskDone) {
            firstTaskButton.requestFocus();
        } else {
            tutorialNextButton.requestFocus();
        }
        return root;
    }

    private void showTutorialStep(int step) {
        showScreen("tutorial:" + step);
    }

    // ------------------------------------------------- internal file manager
    // Real Jarvis file manager: roots and folders listed and navigated
    // inside Jarvis with the D-pad. No factory launcher, no document
    // picker the firmware hides. APK installs through the official
    // installer; media/text opens through a per-intent URI grant.

    private boolean canReadFiles() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || checkSelfPermission(
                        android.Manifest.permission.READ_EXTERNAL_STORAGE)
                        == PackageManager.PERMISSION_GRANTED;
    }

    private void requestReadFiles() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            requestPermissions(new String[]{
                    android.Manifest.permission.READ_EXTERNAL_STORAGE},
                    REQUEST_READ_FILES);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_READ_FILES) {
            detail(canReadFiles()
                    ? "Leitura de arquivos permitida."
                    : "Sem permissão de leitura; a caixa do Jarvis continua acessível.");
            showScreen(currentScreen);
        }
    }

    private void addRoot(LinearLayout list, String label, final File dir) {
        if (dir == null) return;
        File[] children = dir.isDirectory() ? dir.listFiles() : null;
        String state = children == null
                ? "não legível agora (permissão/firmware)"
                : children.length + " itens";
        addItem(list, label, dir.getAbsolutePath() + "  •  " + state,
                new ItemAction() {
                    public void run() {
                        showScreen("dir:" + dir.getAbsolutePath());
                    }
                });
    }

    private void fillFileRoots(LinearLayout list) {
        if (!canReadFiles()) {
            addItem(list, "Permitir leitura de arquivos",
                    "Permissão do Android para listar Download e pastas",
                    new ItemAction() {
                        public void run() { requestReadFiles(); }
                    });
        }
        File inbox = new File(getExternalFilesDir(null), "Download");
        if (!inbox.exists()) inbox.mkdirs();
        addGroup(list, "MAIS USADOS");
        addRoot(list, "Download", Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS));
        addRoot(list, "Caixa do Jarvis (uploads do agente)", inbox);
        addGroup(list, "TUDO");
        addRoot(list, "Armazenamento interno",
                Environment.getExternalStorageDirectory());
        addItem(list, "Atualizar", "Relê as pastas agora", new ItemAction() {
            public void run() { showScreen("files"); }
        });
    }

    private void fillDirectory(final File dir, LinearLayout list) {
        addItem(list, dir.getName().isEmpty() ? dir.getAbsolutePath() : dir.getName(),
                dir.getAbsolutePath(), new ItemAction() {
                    public void run() { detail(dir.getAbsolutePath()); }
                });
        File parent = dir.getParentFile();
        String root = Environment.getExternalStorageDirectory().getAbsolutePath();
        if (parent != null && parent.getAbsolutePath().startsWith(root)
                && !dir.getAbsolutePath().equals(root)) {
            final File up = parent;
            addItem(list, "← Pasta anterior", up.getAbsolutePath(),
                    new ItemAction() {
                        public void run() {
                            showScreen("dir:" + up.getAbsolutePath());
                        }
                    });
        }
        addNav(list, "Raízes de arquivos", "Download, caixa do Jarvis e pastas",
                "files");
        if (!canReadFiles()) {
            addItem(list, "Permitir leitura de arquivos",
                    "Permissão do Android para listar esta pasta",
                    new ItemAction() {
                        public void run() { requestReadFiles(); }
                    });
        }
        File[] files = dir.listFiles();
        if (files == null) {
            addItem(list, "Pasta não legível pelo Jarvis",
                    "Permissão ou firmware bloqueou; nada foi alterado",
                    new ItemAction() {
                        public void run() {
                            detail("Não consegui ler " + dir.getAbsolutePath());
                        }
                    });
            return;
        }
        Arrays.sort(files, new java.util.Comparator<File>() {
            public int compare(File a, File b) {
                if (a.isDirectory() != b.isDirectory()) {
                    return a.isDirectory() ? -1 : 1;
                }
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        if (files.length == 0) {
            addItem(list, "Pasta vazia", "Nenhum arquivo aqui", new ItemAction() {
                public void run() { detail("Pasta vazia."); }
            });
            return;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("dd/MM/yyyy HH:mm",
                Locale.getDefault());
        int shown = 0;
        for (final File file : files) {
            if (shown++ >= 120) {
                addItem(list, "… e mais " + (files.length - 120) + " itens",
                        "Lista cortada em 120 para o projetor não travar",
                        new ItemAction() {
                            public void run() { detail("Muitos itens nesta pasta."); }
                        });
                break;
            }
            if (file.isDirectory()) {
                // No listFiles() per folder here: on this firmware each
                // one is a storage scan and the list stuttered.
                addItem(list, "Pasta · " + file.getName(),
                        "OK entra",
                        new ItemAction() {
                            public void run() {
                                showScreen("dir:" + file.getAbsolutePath());
                            }
                        });
            } else {
                String action = Tools.isApk(file)
                        ? "OK instala pelo instalador oficial"
                        : "OK abre";
                addItem(list, file.getName(),
                        Tools.human(file.length()) + "  •  "
                                + fmt.format(new Date(file.lastModified()))
                                + "  •  " + action,
                        new ItemAction() {
                            public void run() {
                                if (Tools.isApk(file)) {
                                    installApk(file);
                                } else {
                                    openFile(file);
                                }
                            }
                        });
            }
        }
    }

    private void openFile(File file) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(ApkProvider.uriFor(this, file),
                    Tools.mimeFor(file));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(intent);
            detail("Abrindo " + file.getName());
        } catch (Exception e) {
            detail("Nenhum aplicativo abriu " + file.getName()
                    + " (" + e.getClass().getSimpleName() + ").");
        }
    }

    private void installApk(File apk) {
        if (!Tools.canInstall(this)) {
            detail("Autorize o Jarvis a instalar aplicativos e volte aqui. "
                    + "A instalação em si continua pedindo seu toque.");
            try {
                startActivity(Tools.installPermissionIntent(this));
            } catch (Exception e) {
                openSettings(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        "Instalar aplicativos desconhecidos");
            }
            return;
        }
        try {
            startActivity(Tools.installIntent(this, apk));
            detail("Instalador oficial aberto para " + apk.getName()
                    + ". Confirme em Instalar.");
        } catch (Exception e) {
            detail("Instalador oficial indisponível: " + e.getClass().getSimpleName());
        }
    }

    private void fillAppDetail(final String pkg, LinearLayout list) {
        final AppCatalog.AppEntry app = AppCatalog.findByPackage(this, pkg);
        final String label = app == null ? pkg : app.label;
        addItem(list, label, pkg + "  •  " + Tools.appSizeLabel(this, pkg),
                new ItemAction() {
                    public void run() { detail(label); }
                });
        if (app != null) {
            addItem(list, "Abrir", "Abre o aplicativo agora", new ItemAction() {
                public void run() {
                    if (dispatchOpenApp(MainActivity.this, app) == null) {
                        detail("Não abriu: " + label);
                    }
                }
            });
        }
        addItem(list, "Informações do sistema",
                "Armazenamento, cache, dados, permissões e bateria reais",
                new ItemAction() {
                    public void run() { openPackageInfo(pkg, label); }
                });
        addItem(list, "Limpar cache / dados",
                "Na tela do sistema, com sua confirmação", new ItemAction() {
                    public void run() {
                        detail("Em Armazenamento da tela seguinte: Limpar cache "
                                + "ou Limpar dados. Nada é apagado pelo Jarvis.");
                        openPackageInfo(pkg, label);
                    }
                });
        addItem(list, "Desinstalar",
                "Cartão Jarvis Aprovar/Recusar, depois confirmação oficial",
                new ItemAction() {
                    public void run() {
                        State.setApproval(MainActivity.this, "uninstall", pkg,
                                label, "awaiting_approval");
                        State.setPendingRequest(MainActivity.this,
                                "desinstalar " + label + " (" + pkg + ")");
                        showScreen("approval");
                    }
                });
        addItem(list, "Voltar aos aplicativos", "", new ItemAction() {
            public void run() { showScreen("apps"); }
        });
    }

    /**
     * Jarvis as the device's main system: honest status of every role
     * that matters (Home, device admin/owner, accounts, battery,
     * overlay, install) and the guided official steps to promote it.
     * Device Owner itself cannot be self-granted by an app: with no
     * accounts it is set once from an ADB shell
     * (dpm set-device-owner) or during provisioning; this screen shows
     * whether that precondition holds and keeps rollback one tap away.
     */

    private void fillBluetooth(LinearLayout list) {
        try {
            final JSONObject st = BluetoothControl.status(this);
            boolean enabled = st.optBoolean("enabled", false);
            addItem(list, "Bluetooth: " + (enabled ? "ligado" : "desligado"),
                    "Estado " + st.optString("state", "?")
                            + " • nome " + st.optString("name", "")
                            + " • pareados " + st.optInt("bonded_count", 0)
                            + " • descobertos " + st.optInt("discovered_count", 0)
                            + (st.optBoolean("discovering", false) ? " • procurando…" : ""),
                    new ItemAction() {
                        public void run() { showScreen("bluetooth"); }
                    });
            addItem(list, enabled ? "Desligar Bluetooth" : "Ligar Bluetooth",
                    "Controle interno do Jarvis", new ItemAction() {
                        public void run() {
                            try {
                                JSONObject r = BluetoothControl.setEnabled(
                                        MainActivity.this, !enabled);
                                detail("Bluetooth: " + r.optString("state", "?"));
                            } catch (Exception e) {
                                detail("Bluetooth falhou: " + e.getClass().getSimpleName());
                            }
                            showScreen("bluetooth");
                        }
                    });
            addItem(list, "Procurar dispositivos",
                    "Deixe o celular visível para parear e volte aqui", new ItemAction() {
                        public void run() {
                            try {
                                JSONObject r = BluetoothControl.discover(
                                        MainActivity.this, true);
                                detail(r.optBoolean("action_result", false)
                                        ? "Procurando… toque em Atualizar em alguns segundos."
                                        : "Descoberta recusada pelo firmware.");
                            } catch (Exception e) {
                                detail("Descoberta falhou: " + e.getClass().getSimpleName());
                            }
                        }
                    });
            addItem(list, "Atualizar lista", st.optString("last_event", ""),
                    new ItemAction() {
                        public void run() { showScreen("bluetooth"); }
                    });

            JSONArray bonded = st.optJSONArray("bonded");
            if (bonded != null) for (int i = 0; i < bonded.length(); i++) {
                final JSONObject d = bonded.optJSONObject(i);
                if (d == null) continue;
                final String address = d.optString("address", "");
                final String name = d.optString("name", address);
                final boolean connected = d.optBoolean("hid_connected", false);
                Button b = addItem(list, (connected ? "● " : "○ ") + name,
                        "Pareado • OK " + (connected ? "desconecta HID" : "conecta HID")
                                + " • segurar OK esquece",
                        new ItemAction() {
                            public void run() {
                                try {
                                    JSONObject r = BluetoothControl.connect(
                                            MainActivity.this, address, "", !connected);
                                    detail(name + ": " + (r.optBoolean("ok", false)
                                            ? (connected ? "desconectando" : "conectando")
                                            : r.optString("error", "falhou")));
                                } catch (Exception e) {
                                    detail("Falhou: " + e.getClass().getSimpleName());
                                }
                                showScreen("bluetooth");
                            }
                        });
                b.setOnLongClickListener(new View.OnLongClickListener() {
                    public boolean onLongClick(View v) {
                        try {
                            JSONObject r = BluetoothControl.forget(
                                    MainActivity.this, address, "");
                            detail(name + ": " + (r.optBoolean("ok", false)
                                    ? "esquecido" : r.optString("error", "não esqueceu")));
                        } catch (Exception e) {
                            detail("Falhou: " + e.getClass().getSimpleName());
                        }
                        showScreen("bluetooth");
                        return true;
                    }
                });
            }

            JSONArray discovered = st.optJSONArray("discovered");
            if (discovered != null) for (int i = 0; i < discovered.length(); i++) {
                final JSONObject d = discovered.optJSONObject(i);
                if (d == null || d.optBoolean("bonded", false)) continue;
                final String address = d.optString("address", "");
                final String name = d.optString("name", "");
                addItem(list, "Parear: " + (name.isEmpty() ? address : name),
                        "OK inicia o pareamento pelo projetor"
                                + (d.has("rssi") ? " • sinal " + d.optInt("rssi") : ""),
                        new ItemAction() {
                            public void run() {
                                try {
                                    JSONObject r = BluetoothControl.pair(
                                            MainActivity.this, address, "");
                                    detail(r.optBoolean("ok", false)
                                            ? "Pareando… confirme no celular se pedir."
                                            : "Pareamento recusado: "
                                                    + r.optString("error", ""));
                                } catch (Exception e) {
                                    detail("Falhou: " + e.getClass().getSimpleName());
                                }
                                showScreen("bluetooth");
                            }
                        });
            }
        } catch (Exception e) {
            addItem(list, "Bluetooth indisponível", e.getClass().getSimpleName(),
                    new ItemAction() {
                        public void run() { showScreen("bluetooth"); }
                    });
        }
    }

    private void fillSystem(LinearLayout list) {
        final boolean owner = Tools.isDeviceOwner(this);
        final boolean admin = Tools.isDeviceAdmin(this);
        addItem(list, "Device Owner: " + (owner ? "SIM — Jarvis é o sistema principal"
                        : "não (decisão B: contas mantidas)"),
                owner ? "Atualizações do Jarvis instalam sem toque"
                        : "Atualização em um toque; sem remover contas, sem reset",
                new ItemAction() {
                    public void run() {
                        detail(owner
                                ? "Jarvis Device Owner ativo."
                                : "Decisão B: manter as contas e atualizar "
                                        + "com um toque. Não tentar Device "
                                        + "Owner sem nova decisão sua.");
                    }
                });
        addItem(list, "Admin do dispositivo: " + (admin ? "ativo" : "inativo"),
                "Passo oficial do Android, com sua confirmação",
                new ItemAction() {
                    public void run() { requestDeviceAdmin(); }
                });
        // Account total is unknown to an ordinary app: an empty list
        // means no permission/visibility, never "no accounts" (v4.3
        // showed 0 while two accounts existed). Decision B keeps the
        // accounts, so this is information only, not a gate.
        addItem(list, "Contas no aparelho: desconhecido",
                "Sem permissão/visibilidade para o Jarvis contar; "
                        + "contas mantidas por decisão sua",
                new ItemAction() {
                    public void run() {
                        detail("O Jarvis não enxerga o total de contas "
                                + "sem permissão. Nada é removido; "
                                + "atualização segue em um toque.");
                    }
                });
        addItem(list, "Home padrão: " + (isDefaultHome() ? "Jarvis" : "outra"),
                "Papel HOME oficial; launcher de fábrica fica como volta",
                new ItemAction() {
                    public void run() { requestHomeRole(); }
                });
        addItem(list, "Aplicativos padrão",
                "Navegador, telefone, SMS e Home na tela real do Android",
                new ItemAction() {
                    public void run() {
                        openSettings(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
                                "Aplicativos padrão");
                    }
                });
        addItem(list, "Bateria sem restrições",
                "Evita o firmware matar o Jarvis em segundo plano",
                new ItemAction() {
                    public void run() { requestBatteryUnrestricted(); }
                });
        addItem(list, "Atualizar o Jarvis agora",
                owner ? "Silencioso pelo PackageInstaller (Device Owner)"
                        : "Sessão oficial do Android: um toque para confirmar",
                new ItemAction() {
                    public void run() { updateJarvisNow(); }
                });
        addItem(list, "Decisão B: manter contas",
                "Sem remover contas, sem reset, sem nova tentativa de Device Owner",
                new ItemAction() {
                    public void run() {
                        detail("Você escolheu manter as contas do projetor. "
                                + "O Jarvis segue Home principal e atualiza "
                                + "com um toque oficial. Device Owner só "
                                + "volta com nova decisão sua.");
                    }
                });
        addItem(list, "Volta (rollback)",
                "Remover admin/Device Owner e trocar a Home de volta",
                new ItemAction() {
                    public void run() {
                        openSettings(Settings.ACTION_SECURITY_SETTINGS, "Segurança");
                    }
                });
    }

    private void requestDeviceAdmin() {
        try {
            Intent intent = new Intent(
                    DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
            intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                    JarvisDeviceAdmin.component(this));
            intent.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "Jarvis como sistema principal do projetor: atualização "
                            + "silenciosa e gestão aprovada de aplicativos.");
            startActivity(intent);
        } catch (Exception e) {
            detail("Tela de admin indisponível neste firmware: "
                    + e.getClass().getSimpleName());
            openSettings(Settings.ACTION_SECURITY_SETTINGS, "Segurança");
        }
    }

    private void updateJarvisNow() {
        File inbox = new File(getExternalFilesDir(null),
                "Download/jarvis-launcher.apk");
        File download = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), "jarvis-launcher.apk");
        final File apk = inbox.isFile() ? inbox
                : (download.isFile() ? download : null);
        if (apk == null) {
            detail("Nenhum jarvis-launcher.apk preparado no Download.");
            return;
        }
        if (!Tools.canInstall(this)) {
            installApk(apk); // opens the permission screen first
            return;
        }
        // One-tap flow (decision B): PackageInstaller session for every
        // self-update; Android shows the single official confirmation
        // and the receiver opens it from this Activity. ACTION_VIEW
        // installer only if the session itself fails.
        detail(Tools.isDeviceOwner(this)
                ? "Atualizando silenciosamente…"
                : "Preparando atualização: confirme uma vez na tela oficial.");
        final File target = apk;
        new Thread(new Runnable() {
            public void run() {
                final int session = Tools.sessionInstall(
                        MainActivity.this, target);
                if (session < 0) {
                    runOnUiThread(new Runnable() {
                        public void run() { installApk(target); }
                    });
                }
            }
        }).start();
    }

    private void fillTools(LinearLayout list) {
        addItem(list, LauncherUpdate.buttonLabel(
                        LauncherUpdater.offer(this),
                        LauncherUpdater.currentVersionCode(this),
                        LauncherUpdater.isBusy()),
                LauncherUpdater.status(this),
                new ItemAction() {
                    public void run() { onUpdateButtonClicked(); }
                });
        if (LauncherUpdater.previousVersionCode(this) > 0) {
            addItem(list, "Voltar ao Launcher anterior (build "
                            + LauncherUpdater.previousVersionCode(this)
                            + ")",
                    LauncherUpdater.rollbackOffered(this)
                            ? "A versão nova não provou health: um OK "
                                    + "volta ao APK anterior guardado"
                            : "APK anterior guardado no aparelho; um "
                                    + "OK tenta voltar (downgrade sem "
                                    + "Device Owner pode ser recusado "
                                    + "pelo Android, com o erro exato)",
                    new ItemAction() {
                        public void run() { onRollbackClicked(); }
                    });
        }
        addItem(list, "Atalhos / box do canto: "
                        + (OverlayHud.isShowing() ? "aberta"
                        : OverlayHud.isHandleShowing() ? "alça \u2261 J visível" : "desligada"),
                Tools.canOverlay(this)
                        ? "Sobre qualquer app: clique na alça \u2261 J no canto superior direito. "
                                + "Na Home: tecla MENU ou botão Atalhos. Ocultar recolhe pra alça."
                        : "Precisa da permissão de sobreposição do Android",
                new ItemAction() {
                    public void run() {
                        if (!Tools.canOverlay(MainActivity.this)) {
                            detail("Autorize exibir sobre outros apps para o Jarvis.");
                            try {
                                startActivity(Tools.overlayPermissionIntent(
                                        MainActivity.this));
                            } catch (Exception e) {
                                openSettings(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        "Sobreposição");
                            }
                            return;
                        }
                        if (OverlayHud.isShowing()
                                || OverlayHud.isHandleShowing()) {
                            OverlayHud.setHandleEnabled(
                                    MainActivity.this, false);
                            OverlayHud.hideAll(MainActivity.this);
                            State.setOverlayEnabled(MainActivity.this, false);
                        } else {
                            boolean shown = OverlayHud.show(MainActivity.this);
                            State.setOverlayEnabled(MainActivity.this, shown);
                            detail(shown ? "HUD ligado sobre os apps"
                                    : "HUD não abriu neste firmware");
                        }
                        showScreen("tools");
                    }
                });
        addItem(list, "Transmitir tela: "
                        + (CaptureManager.isActive() ? "ATIVA" : "desligada"),
                "Um OK abre o consentimento oficial; OK de novo desliga",
                new ItemAction() {
                    public void run() { toggleTransmit(false); }
                });
        addItem(list, "Instalar APK do Download",
                Tools.canInstall(this) ? "Instalador oficial, com sua confirmação"
                        : "Autorize o Jarvis a instalar aplicativos",
                new ItemAction() {
                    public void run() { showScreen("files"); }
                });
        addItem(list, "Permissão para instalar apps",
                Tools.canInstall(this) ? "autorizada" : "pendente", new ItemAction() {
                    public void run() {
                        try {
                            startActivity(Tools.installPermissionIntent(
                                    MainActivity.this));
                        } catch (Exception e) {
                            openSettings(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    "Instalar aplicativos desconhecidos");
                        }
                    }
                });
        addItem(list, "Teclado Jarvis (IME)",
                JarvisIme.isActive() ? "ativo" : "ative e selecione como teclado",
                new ItemAction() {
                    public void run() {
                        try {
                            startActivity(new Intent(
                                    Settings.ACTION_INPUT_METHOD_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                        } catch (Exception e) {
                            detail("Tela de teclado não exposta pelo firmware.");
                            openSettings(Settings.ACTION_SETTINGS, "Configurações");
                        }
                    }
                });
        addItem(list, "Escolher teclado agora", "Seletor oficial do Android",
                new ItemAction() {
                    public void run() {
                        try {
                            InputMethodManager imm = (InputMethodManager)
                                    getSystemService(Context.INPUT_METHOD_SERVICE);
                            imm.showInputMethodPicker();
                        } catch (Exception e) {
                            detail("Seletor de teclado indisponível.");
                        }
                    }
                });
        addItem(list, "Acesso de uso (tamanho total dos apps)",
                Tools.hasUsageAccess(this) ? "autorizado" : "opcional, para tamanho exato",
                new ItemAction() {
                    public void run() {
                        try {
                            startActivity(Tools.usageAccessIntent());
                        } catch (Exception e) {
                            detail("Tela de acesso de uso não exposta pelo firmware.");
                        }
                    }
                });
        addItem(list, "Controle remoto HID Bluetooth",
                "Celular vira mouse/teclado do projetor; clique em qualquer app",
                new ItemAction() {
                    public void run() {
                        detail("Instale este mesmo APK no celular, abra "
                                + "Jarvis Remote HID, fique visível e pareie "
                                + "no Bluetooth do projetor. O projetor recebe "
                                + "mouse/teclado físicos, sem acessibilidade.");
                        showScreen("network");
                    }
                });
        addItem(list, "Atualizar Jarvis pela LAN",
                "APK no Download + hash conferido + instalador oficial",
                new ItemAction() {
                    public void run() { showScreen("files"); }
                });
        addNav(list, "Aplicativos", "Abrir, tamanho, info, cache e desinstalar", "apps");
        addNav(list, "Arquivos / Download", "Instalar APK pelo fluxo oficial", "files");
        addNav(list, "Armazenamento / Limpeza", "Bloatware aprovado e espaço", "storage");
        addNav(list, "Acesso remoto", "Jarvis LAN, SSH e RustDesk", "remote");
    }

    private void requestBatteryUnrestricted() {
        if (isBatteryUnrestricted()) {
            detail("Jarvis já está sem restrições de bateria.");
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            detail("O firmware não expôs o pedido direto; abrindo a lista de otimização.");
            openSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
                    "Otimização de bateria");
        }
    }

    private void adjustVolume(int direction) {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    direction > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI);
        } catch (Exception e) {
            detail("Volume indisponível agora.");
        }
    }

    private void toggleMute() {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            boolean muted = am.isStreamMute(AudioManager.STREAM_MUSIC);
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    muted ? AudioManager.ADJUST_UNMUTE : AudioManager.ADJUST_MUTE,
                    AudioManager.FLAG_SHOW_UI);
        } catch (Exception e) {
            detail("Silenciar indisponível agora.");
        }
    }

    private long clearOwnCache() {
        long freed = deleteRecursively(getCacheDir());
        File external = getExternalCacheDir();
        if (external != null) freed += deleteRecursively(external);
        return freed;
    }

    private long deleteRecursively(File file) {
        if (file == null || !file.exists()) return 0L;
        long freed = 0L;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) freed += deleteRecursively(child);
        }
        long len = file.isFile() ? file.length() : 0L;
        if (file.delete()) freed += len;
        return freed;
    }

    private final class AppAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return apps.size();
        }

        @Override
        public Object getItem(int position) {
            return apps.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout cell;
            ImageView icon;
            TextView label;
            if (convertView instanceof LinearLayout) {
                cell = (LinearLayout) convertView;
                icon = (ImageView) cell.getChildAt(0);
                label = (TextView) cell.getChildAt(1);
            } else {
                cell = new LinearLayout(MainActivity.this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER);
                cell.setBackground(rounded(Color.rgb(13, 24, 44),
                        Color.rgb(30, 55, 90), 1));
                cell.setPadding(dp(6), dp(10), dp(6), dp(10));
                icon = new ImageView(MainActivity.this);
                cell.addView(icon, new LinearLayout.LayoutParams(dp(56), dp(56)));
                label = new TextView(MainActivity.this);
                label.setTextSize(13);
                label.setTextColor(Color.WHITE);
                label.setGravity(Gravity.CENTER);
                label.setMaxLines(2);
                label.setPadding(0, dp(6), 0, 0);
                cell.addView(label, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            AppCatalog.AppEntry app = apps.get(position);
            if (app.icon != null) {
                icon.setImageDrawable(app.icon);
            } else {
                icon.setImageResource(android.R.drawable.sym_def_app_icon);
            }
            label.setText(app.label);
            return cell;
        }
    }
}
