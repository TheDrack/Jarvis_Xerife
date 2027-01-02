package com.thedrack.jarvismobile.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.app.PendingIntent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.Settings;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.ProgressBar;
import android.widget.Toast;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Pagina de controle do Jarvis Mobile: codigo do Remote colado
 * em 31/12/2026 por ordem do Comandante, sem reescrever o que ja
 * funciona. Adaptado so pacote, manifesto, permissoes, entrada e
 * a atualizacao (atualiza o Mobile, nao o Remote separado).
 *
 * Phone companion: native gyro laser -> Bluetooth HID mouse.
 *
 * Same decoupled quaternion math as the v4.25 web laser, but the
 * sensor is read natively at high rate and reports go straight over
 * Bluetooth HID: real system pointer and real click on the
 * projector, no browser, no Wi-Fi, no TLS, no overlay spring.
 * Hold the phone upright (portrait) and point it like a laser.
 */
public class RemotePageActivity extends Activity implements SensorEventListener {
    // Paleta HUD do Jarvis Mobile (JarvisTheme.kt): void/bg, ciano, texto
    // mono e raio de 2px — mesma pele das outras telas do app.
    private static final int HUD_VOID = 0xFF01060C;
    private static final int HUD_BG = 0xFF020B16;
    private static final int HUD_SURFACE = 0xFF02121D;
    private static final int HUD_PANEL = 0xFF071B2D;
    private static final int HUD_PANEL_HIGH = 0xFF0A2439;
    private static final int HUD_PRESSED = 0xFF0A2E45;
    private static final int HUD_INK = 0xFFE6F7FF;
    private static final int HUD_MUTED = 0xFF6D97AE;
    private static final int HUD_DIM = 0xFF5D7F93;
    private static final int HUD_MINT = 0xFF54D7FF;
    private static final int HUD_AQUA = 0xFFA5ECFF;
    private static final int HUD_AMBER = 0xFFFFB45C;
    private static final int HUD_RED = 0xFFFF6F85;
    private static final int HUD_LINE = 0x3356C4FF;
    private static final int HUD_DARK_TEXT = 0xFF02121D;
    private static final double SCREEN_W = 1024;
    private static final double SCREEN_H = 600;
    private static final long REPORT_MIN_INTERVAL_MS = 8; // v4.8 UDP latest-wins ~120/s, sem delay perceptivel
    // v3.4: pointer leaves the screen when unused. After 4s without
    // touchpad/laser/click/scroll the real HID pointer is parked in
    // the bottom-right corner (hotspot on the edge, arrow clipped
    // off-screen) WITHOUT disconnecting HID, or the Wi-Fi laser
    // overlay is hidden via laser_hide. Next move/click/scroll
    // restores the previous position first, then applies.
    private static final long POINTER_IDLE_MS = 4000;

    private TextView statusView;
    private TextView diagView;
    private boolean receiverOn;
    private boolean bluetoothStartedByUser;
    private boolean sensorStartedByUser;
    private boolean bridgeTouched;
    private TextView statsView;
    private TextView sensLabel;
    private TextView smoothLabel;
    private boolean pendingConnect;
    private boolean autoConnectStarted;
    private boolean hidPointerSynced;
    private final HidCommandQueue hidQueue = new HidCommandQueue();
    // v4.1 Wi-Fi fallback: when the current continuous HID
    // disconnection was first observed (0 = connected/unknown) and
    // whether buttons are currently routing over Wi-Fi UDP.
    private long hidDisconnectedSinceMs;
    private boolean wifiFallbackActive;
    private long lastFallbackAutoConnectMs;
    private final Object fallbackToken = new Object();
    private SeekBar sensBar;
    private EditText wifiIpView;
    private EditText wifiTokenView;
    private TextView wifiView;
    private TextView bondView;
    private SeekBar smoothBar;
    private Button primaryButton;
    private Button pointButton;
    private Button cornerButton;
    private boolean laserOn;
    // Modo fino: segurar o vermelho = mira lenta detalhada em
    // volta do alvo onde o segurar comecou; clique = liga/desliga.
    private boolean fineHeld;
    private boolean fineWasOn;
    private long redDownMs;
    private LaserMath.Calibration fineAnchorCal;
    private double fineAnchorX = 0.5, fineAnchorY = 0.5;
    private double laserOffsetX, laserOffsetY;
    private boolean padDown;
    private boolean pointerParked;
    private int pointerEstimateX = (int) (SCREEN_W / 2);
    private int pointerEstimateY = (int) (SCREEN_H / 2);
    private long lastPointerActivityMs;
    private int cornerStep = -1;
    private final double[][] cornerData = new double[4][2];
    private LaserMath.CornerCalibration corners;
    private boolean postureLying;
    private double frozenX = 0.5, frozenY = 0.5;
    private LinearLayout settingsPanel;
    private LinearLayout remotePage;
    private LinearLayout settingsPage;
    private ScrollView settingsScroll;
    private boolean settingsOpen;
    // v4.3 app shortcuts beside the keyboard bar.
    private LinearLayout shortcutsPanel;
    private LinearLayout shortcutsPage;
    private boolean shortcutsOpen;
    private LinearLayout shortcutContent;
    private TextView shortcutStatus;
    private Button shortcutEditButton;
    private boolean editingShortcuts;
    private boolean shortcutsFetchInFlight;
    private final List<AppShortcuts.Entry> shortcutEntries =
            new ArrayList<>();
    private final List<AppShortcuts.Entry> knownApps = new ArrayList<>();
    private final List<AppShortcuts.LinkEntry> linkEntries =
            new ArrayList<>();
    // v4.7 self-update: launcher serves the newest Remote APK on
    // the authenticated LAN channel; one tap downloads + opens the
    // Android installer, no folders.
    // v5.0 tutorial interativo: coach mark sobre a UI real.
    private Button settingsButton;
    private Button okButton;
    private Button homeButton;
    private LinearLayout volPanel;
    private Button shortcutsButton;
    private FrameLayout tutorialOverlay;
    private View tutorialRing;
    private TextView tutorialChip;
    private LinearLayout tutorialCard;
    private TextView tutorialTitle;
    private TextView tutorialBody;
    private TextView tutorialProgressLabel;
    private ProgressBar tutorialProgress;
    private Button tutorialPrevButton;
    private Button tutorialNextButton;
    private Tutorial.State tutorialState;
    private boolean tutorialSuccessPending;
    private ObjectAnimator tutorialPulseX;
    private ObjectAnimator tutorialPulseY;
    private ObjectAnimator tutorialChipPulse;
    private Button tutorialSettingsButton;
    private Button updateBanner;
    private Button updateButton;
    private TextView updateView;
    private com.thedrack.jarvismobile.MobileUpdateOffer updateOffer;
    private volatile boolean claimInFlight;
    private volatile long lastPendingClaimAttemptMs;
    // v5.1 connection help: instructions + in-app QR scanner.
    private ConnectFlow.State connectFlowState = ConnectFlow.State.IDLE;
    private FrameLayout connectHelpOverlay;
    private LinearLayout connectHelpCard;
    private FrameLayout scannerBox;
    private android.view.TextureView scannerPreview;
    private TextView connectHelpStatus;
    private QrScanner qrScanner;
    private volatile long connectHelpDismissedAtMs;
    private volatile long lastReachabilityCheckMs;
    private volatile boolean discoveryInFlight;
    private volatile boolean updateRetriedAfterDiscovery;
    private boolean updateBusy;
    // v5.3 voice slice (Remote half): mic button beside the
    // keyboard bar, system STT on tap only, deterministic pt-BR
    // parser, voice_command on the projector with existing-LAN
    // fallback. v5.4: speech output is VoiceService's exclusive
    // phone|projector route (HY320 has no TTS; the phone
    // synthesizes, speaks only on itself when available --
    // screen open, Remote foreground -- and only on the
    // projector otherwise). voiceInput stays null until the
    // first mic tap: opening the app touches no microphone,
    // Bluetooth or sensor for voice, and the voice service only
    // starts on voice use or after an update.
    private Button voiceButton;
    private TextView voiceChip;
    private VoiceState.State voiceState = VoiceState.State.IDLE;
    private VoiceInput voiceInput;
    private String voiceLastHeard = "";
    private String voiceLastReply = "";
    private String voiceChipText = "";
    private String voiceRouteLabel = "";
    private int voiceGeneration;
    // v5.5: agent fallback (free speech -> brain), session
    // context in process memory only, pending confirmed action,
    // and the local conversation history (text only, on phone).
    private final VoiceAgent.Context voiceAgentContext =
            new VoiceAgent.Context();
    private volatile boolean voiceAgentThinking;
    private volatile HttpURLConnection voiceAgentConnection;
    private VoiceCommandParser.Result voicePendingAction;
    private long voicePendingActionUntilMs;
    private VoiceHistory.Record voiceRecord;
    private boolean voiceRecordSaved = true;
    private long voiceListenStartMs;
    private long voiceSpeechStartMs;
    private String voiceRecordRouteWire = "";
    private TextView voiceAgentStatusView;
    private TextView voiceHistoryStatusView;

    private SensorManager sensorManager;
    private Sensor rotationSensor;
    private String sensorName = "nenhum";

    private LaserMath.Calibration calibration;
    private final LaserMath.OneEuro oneEuro = new LaserMath.OneEuro();
    private final LaserMath.DeltaAccumulator accumulator =
            new LaserMath.DeltaAccumulator(SCREEN_W, SCREEN_H);
    private int invX = 1, invY = 1;

    private List<LaserMath.Quat> calSamples;
    private long calStartMs;
    private LaserMath.Quat lastQuat;
    // v4.8 base pose: ultimas amostras antes de segurar o laser;
    // a posicao base do celular vira o centro da tela.
    private final java.util.ArrayDeque<LaserMath.Quat> recentQuats =
            new java.util.ArrayDeque<>();
    private double acceptedX, acceptedY;
    private long acceptedT;
    private boolean hasAccepted;
    private double pendingX, pendingY;
    private long pendingT;
    private int pendingCount;

    private int queuedDx, queuedDy;
    private long lastReportMs;
    private long sensorEvents;
    private long statsWindowStartMs;
    private long statsSensorStart;
    private long statsReportsStart;
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        installCrashRecorder();
        try {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Throwable ignored) {}
        // UI first: the screen must open even if Bluetooth/sensor fail.
        try {
            setContentView(buildUi());
        } catch (Throwable t) {
            TextView fallback = new TextView(this);
            fallback.setText("Jarvis Laser HID\n" + Diag.summarize("abrir tela", t));
            fallback.setTextSize(18);
            setContentView(fallback);
            recordError("abrir tela", t);
            return;
        }
        showRecordedError();
        if (statusView != null) {
            statusView.setText("\u25CF Bluetooth conectando\u2026");
            updatePrimary();
        }
        statsWindowStartMs = System.currentTimeMillis();
        handler.postDelayed(statsTick, 500);
        loadCorners();
        loadLaserBase();
        // v4.0/v4.1: D-pad/OK/clicks are Bluetooth HID first, with
        // Wi-Fi UDP fallback when HID stays down, so opening the
        // remote auto-connects to the already-paired HY320mini. The
        // UI is built first and Bluetooth starts delayed + guarded:
        // a Bluetooth fault can never lock the user out of the screen.
        handler.postDelayed(new Runnable() {
            @Override public void run() { autoConnectHid(); }
        }, 350);
        registerInstallReceiver();
        // v5.4: revive voice after an update only if it was
        // enabled before; a cold open never starts it.
        VoiceService.startAfterUpdateIfEnabled(this);
        // Voice history retention purge on open (7d/500 cap).
        new Thread(new Runnable() {
            @Override public void run() { loadVoiceHistory(); }
        }).start();
        VoiceService.setUiListener(voiceUiListener);
        handler.postDelayed(new Runnable() {
            @Override public void run() { checkRemoteUpdate(false); }
        }, 1200);
        // v5.0: primeira abertura abre o tutorial sozinho;
        // depois ele mora em Configuracoes > Ajuda.
        loadTutorialState();
        if (tutorialState != null && tutorialState.shouldAutoShow()) {
            // v5.1: connection first; tutorial waits until the
            // projector is connected (or help was dismissed).
            handler.postDelayed(new Runnable() {
                @Override public void run() { maybeAutoShowTutorial(0); }
            }, 700);
        }
        // v5.1 QR pairing: opened from the projector setup page.
        handleConnectIntent(getIntent());
        // v5.1: if the projector IP changed (DHCP), find it again
        // by device_id without the user typing anything.
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (!claimInFlight) ensureProjectorReachable(false);
            }
        }, 900);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleConnectIntent(intent);
    }

    private void installCrashRecorder() {
        try {
            final Thread.UncaughtExceptionHandler previous =
                    Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(
                    new Thread.UncaughtExceptionHandler() {
                        @Override
                        public void uncaughtException(Thread thread, Throwable t) {
                            recordError("crash", t);
                            if (previous != null) {
                                previous.uncaughtException(thread, t);
                            }
                        }
                    });
        } catch (Throwable ignored) {}
    }

    private void recordError(String stage, Throwable t) {
        try {
            SharedPreferences prefs =
                    getSharedPreferences("diag", MODE_PRIVATE);
            prefs.edit().putString("last_error",
                    Diag.summarize(stage, t)).commit();
        } catch (Throwable ignored) {}
    }

    private void showRecordedError() {
        try {
            String err = getSharedPreferences("diag", MODE_PRIVATE)
                    .getString("last_error", "");
            if (diagView != null && err != null && err.length() > 0) {
                diagView.setText("Último erro registrado: " + err);
            }
        } catch (Throwable ignored) {}
    }

    private boolean bluetoothPermissionsGranted() {
        if (Build.VERSION.SDK_INT < 31) return true;
        return checkSelfPermission("android.permission.BLUETOOTH_CONNECT")
                == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission("android.permission.BLUETOOTH_ADVERTISE")
                == PackageManager.PERMISSION_GRANTED;
    }

    private void ensurePermissionsThenStart() {
        bluetoothStartedByUser = true;
        try {
            if (Build.VERSION.SDK_INT >= 31
                    && !bluetoothPermissionsGranted()) {
                List<String> missing = new ArrayList<>();
                if (checkSelfPermission("android.permission.BLUETOOTH_CONNECT")
                        != PackageManager.PERMISSION_GRANTED) {
                    missing.add("android.permission.BLUETOOTH_CONNECT");
                }
                if (checkSelfPermission("android.permission.BLUETOOTH_ADVERTISE")
                        != PackageManager.PERMISSION_GRANTED) {
                    missing.add("android.permission.BLUETOOTH_ADVERTISE");
                }
                if (statusView != null) {
                    statusView.setText("aceite as permissões Bluetooth para registrar o mouse");
                }
                requestPermissions(missing.toArray(new String[0]), 77);
                return;
            }
            startHid();
        } catch (Throwable t) {
            recordError("permissões Bluetooth", t);
            if (statusView != null) {
                statusView.setText(Diag.summarize("permissões Bluetooth", t));
            }
        }
    }

    private void startKeepAliveService() {
        try {
            Intent svc = new Intent(this, HidService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
        } catch (Throwable ignored) {}
    }

    private void startHid() {
        startKeepAliveService();
        try {
            bridgeTouched = true;
            HidMouseBridge.setListener(new HidMouseBridge.Listener() {
                @Override
                public void onStatus(final String status) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            try {
                                updateHidStatus();
                                if (HidMouseBridge.isConnected()) {
                                    drainHidQueue();
                                } else {
                                    hidPointerSynced = false;
                                }
                                String err = HidMouseBridge.lastError();
                                if (diagView != null) {
                                    diagView.setText(HidMouseBridge.history());
                                }
                                updatePrimary();
                                if (pendingConnect && HidMouseBridge.isRegistered()) connectProjector();
                            } catch (Throwable t) {
                                recordError("status HID", t);
                            }
                        }
                    });
                }
            });
            registerBondReceiver();
            // HidService owns the HID proxy/registration; starting it
            // again is idempotent and its onStartCommand registers.
            startKeepAliveService();
        } catch (Throwable t) {
            recordError("registrar HID", t);
            if (statusView != null) {
                statusView.setText(Diag.summarize("registrar HID", t));
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 79) {
            // v5.3 microphone, requested only on mic tap.
            if (grantResults.length > 0
                    && grantResults[0]
                            == android.content.pm.PackageManager
                                    .PERMISSION_GRANTED) {
                startVoiceListening();
            } else {
                voiceTransition(VoiceState.Event.LISTEN_FAILED);
                showVoiceChip("Sem o microfone eu n\u00e3o consigo "
                        + "ouvir. Toque em \uD83C\uDFA4 Voz e "
                        + "permita o microfone, ou libere em "
                        + "Configura\u00e7\u00f5es do celular > "
                        + "Apps > Jarvis Remote > Permiss\u00f5es.",
                        8000);
            }
            return;
        }
        if (requestCode == 78) {
            if (grantResults.length > 0
                    && grantResults[0]
                            == android.content.pm.PackageManager
                                    .PERMISSION_GRANTED) {
                startQrScan();
            } else {
                connectFlowState = ConnectFlow.next(connectFlowState,
                        ConnectFlow.Event.CAMERA_DENIED);
                showConnectHelp(true);
                setConnectHelpStatus("Sem a câmera eu não consigo "
                        + "ler o QR Code. Toque em 📷 Ler QR Code e "
                        + "permita a câmera, ou aponte a câmera do "
                        + "celular para o QR na tela do projetor.");
            }
            return;
        }
        if (requestCode == 77 && bluetoothStartedByUser) {
            if (bluetoothPermissionsGranted()) {
                pendingConnect = true;
                startHid();
            } else if (statusView != null) {
                pendingConnect = false;
                statusView.setText("\u25CF Bluetooth sem permissão");
            }
        }
    }

    private final BroadcastReceiver bondReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            // Pairing finished outside the app (projector side): the
            // Conectar button must appear without reopening the app.
            try {
                if (BluetoothDevice.ACTION_PAIRING_REQUEST
                        .equals(intent.getAction())) {
                    BluetoothDevice dev = intent.getParcelableExtra(
                            BluetoothDevice.EXTRA_DEVICE);
                    int variant = intent.getIntExtra(
                            BluetoothDevice.EXTRA_PAIRING_VARIANT, -1);
                    int key = intent.getIntExtra(
                            BluetoothDevice.EXTRA_PAIRING_KEY, 0);
                    boolean handled = HidMouseBridge.onPairingRequest(
                            dev, variant, key);
                    if (statusView != null) {
                        statusView.setText(handled
                                ? "pareamento confirmado (variant=" + variant + ")…"
                                : "confirme o pareamento na tela (variant=" + variant + ")");
                    }
                    if (handled) {
                        try { abortBroadcast(); } catch (Throwable ignored) {}
                    }
                } else if (statusView != null
                        && BluetoothDevice.ACTION_BOND_STATE_CHANGED
                                .equals(intent.getAction())) {
                    int state = intent.getIntExtra(
                            BluetoothDevice.EXTRA_BOND_STATE,
                            BluetoothDevice.BOND_NONE);
                    if (state == BluetoothDevice.BOND_BONDED) {
                        statusView.setText("pareado com HID registrado — conectando…");
                        handler.postDelayed(new Runnable() {
                            @Override public void run() { connectProjector(); }
                        }, 1500);
                    }
                }
            } catch (Throwable ignored) {}
        }
    };

    private void registerBondReceiver() {
        if (receiverOn) return;
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(BluetoothDevice.ACTION_PAIRING_REQUEST);
            filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            filter.setPriority(IntentFilter.SYSTEM_HIGH_PRIORITY);
            filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
            registerReceiver(bondReceiver, filter);
            receiverOn = true;
        } catch (Throwable t) {
            recordError("receiver Bluetooth", t);
        }
    }

    private void startSensorByUser() {
        sensorStartedByUser = true;
        try {
            if (sensorManager == null) {
                sensorManager = (SensorManager) getSystemService(SENSOR_SERVICE);
            }
            if (sensorManager != null && rotationSensor == null) {
                // v4.8: fusao completa giroscopio+acelerometro+
                // bussola (magnetometro) corrige a deriva do yaw;
                // game rotation (sem bussola) so como reserva.
                rotationSensor = sensorManager.getDefaultSensor(
                        Sensor.TYPE_ROTATION_VECTOR);
                if (rotationSensor == null) {
                    rotationSensor = sensorManager.getDefaultSensor(
                            Sensor.TYPE_GAME_ROTATION_VECTOR);
                }
                if (rotationSensor != null) sensorName = rotationSensor.getName();
            }
            if (sensorManager != null && rotationSensor != null) {
                sensorManager.registerListener(this, rotationSensor, 8000);
            } else if (statusView != null) {
                statusView.setText("sensor de rotação indisponível neste celular");
            }
        } catch (Throwable t) {
            recordError("sensor", t);
            if (statusView != null) {
                statusView.setText(Diag.summarize("sensor", t));
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        VoiceService.noteForeground(true);
        if (bluetoothStartedByUser) registerBondReceiver();
        startSensorByUser(); // v4.8: base do laser pronta ao segurar
        // Returning to the remote re-asserts the HID connection; the
        // bridge/FGS make this idempotent when already connected.
        handler.postDelayed(new Runnable() {
            @Override public void run() { autoConnectHid(); }
        }, 250);
        // v5.1: reopening unconfigured after the single QR scan
        // (install step) claims the pending pairing by itself;
        // configured but dropped reconnects/rediscoveries, and
        // only then shows the plain-language help.
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (claimInFlight || discoveryInFlight) return;
                if (Discovery.shouldAutoClaimPending(wifiTokenValue())) {
                    if (System.currentTimeMillis()
                            - lastPendingClaimAttemptMs > 20000L) {
                        autoClaimPending(false);
                    }
                } else if (System.currentTimeMillis()
                        - lastReachabilityCheckMs > 30000L) {
                    ensureProjectorReachable(false);
                }
            }
        }, 900);
    }

    private void autoConnectHid() {
        try {
            if (HidMouseBridge.isConnected()) {
                updateHidStatus();
                drainHidQueue();
                return;
            }
            autoConnectStarted = true;
            pendingConnect = true;
            updateHidStatus();
            ensurePermissionsThenStart();
            if (HidMouseBridge.isRegistered()) connectProjector();
        } catch (Throwable t) {
            recordError("auto-conectar HID", t);
            if (statusView != null) {
                statusView.setText("\u25CF Bluetooth: "
                        + Diag.summarize("conectar", t));
            }
        }
    }

    /** Track continuous HID disconnection for the fallback window. */
    private void noteHidConnectionState() {
        if (HidMouseBridge.isConnected()) {
            hidDisconnectedSinceMs = 0;
            wifiFallbackActive = false;
        } else if (hidDisconnectedSinceMs == 0) {
            hidDisconnectedSinceMs = System.currentTimeMillis();
        }
    }

    private boolean wifiFallbackRoute() {
        noteHidConnectionState();
        return wifiFallbackActive
                || FallbackRouter.route(false, hidDisconnectedSinceMs,
                        System.currentTimeMillis())
                        == FallbackRouter.Route.WIFI
                        && !HidMouseBridge.isConnected();
    }

    private void updateHidStatus() {
        noteHidConnectionState();
        if (statusView == null) return;
        int queued = hidQueue.size(System.currentTimeMillis());
        String suffix = queued > 0 ? " · " + queued + " na fila" : "";
        if (HidMouseBridge.isConnected()) {
            String host = HidMouseBridge.hostName();
            statusView.setText("\u25CF Bluetooth conectado"
                    + (host.length() > 0 ? " " + host : "") + suffix);
        } else if (wifiFallbackRoute()) {
            statusView.setText("\u25CF Wi-Fi fallback"
                    + " · Bluetooth reconectando\u2026" + suffix);
        } else if (HidMouseBridge.connectionState() == 1) {
            statusView.setText("\u25CF Bluetooth conectando\u2026" + suffix);
        } else if (autoConnectStarted || pendingConnect) {
            statusView.setText("\u25CF Bluetooth reconectando\u2026" + suffix);
        } else {
            statusView.setText("\u25CF Bluetooth desconectado" + suffix);
        }
        updatePrimary();
    }

    private boolean queueHid(HidCommandQueue.Command command) {
        boolean accepted = hidQueue.offer(command,
                System.currentTimeMillis());
        HidMouseBridge.noteUsageEvent("hid_queue",
                "kind=" + command.kind + " accepted=" + accepted
                        + " size=" + hidQueue.size(
                                System.currentTimeMillis()));
        updateHidStatus();
        autoConnectHid();
        return accepted;
    }

    private void drainHidQueue() {
        if (!HidMouseBridge.isConnected()) return;
        java.util.List<HidCommandQueue.Command> commands =
                hidQueue.drain(System.currentTimeMillis());
        for (HidCommandQueue.Command c : commands) {
            executeHid(c);
        }
        if (!commands.isEmpty()) updateHidStatus();
    }

    private void executeHid(HidCommandQueue.Command c) {
        switch (c.kind) {
            case HidCommandQueue.KEY:
                HidMouseBridge.keyTap(c.value);
                break;
            case HidCommandQueue.CONSUMER:
                HidMouseBridge.consumerTap(c.value);
                break;
            case HidCommandQueue.CLICK:
                if (hidPointerSynced) {
                    HidMouseBridge.mouseClick(c.value);
                } else if (HidMouseBridge.syncPointerAndClick(
                        c.x, c.y, c.value)) {
                    hidPointerSynced = true;
                }
                break;
            case HidCommandQueue.SCROLL:
                HidMouseBridge.mouseScroll(c.value);
                break;
            case HidCommandQueue.TEXT:
                final String text = c.text == null ? "" : c.text;
                new Thread(new Runnable() {
                    @Override public void run() {
                        HidMouseBridge.typeText(text);
                    }
                }).start();
                break;
            default:
                break;
        }
    }

    @Override
    protected void onPause() {
        stopQrScan();
        VoiceService.noteForeground(false);
        // v5.4: leaving the remote stops listening only. Speech
        // belongs to VoiceService and keeps its exclusive route
        // (next utterance re-decides: background/screen closed
        // speaks on the projector), so SPEAKING is not reset.
        if (voiceInput != null) {
            voiceInput.cancelListening();
        }
        handler.removeCallbacks(voiceWatchdog);
        if (voiceState == VoiceState.State.LISTENING) {
            voiceGeneration++;
            voiceTransition(VoiceState.Event.RESET);
        }
        // v2.0: minimizing must not drop the pointer. Receiver and
        // sensor stay armed while the foreground service keeps the
        // process resident; only an explicit reset tears HID down.
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(statsTick);
        handler.removeCallbacks(pointerIdle);
        handler.removeCallbacks(voiceWatchdog);
        handler.removeCallbacks(voiceChipHide);
        handler.removeCallbacks(voiceSpeechEstimateDone);
        if (voiceInput != null) {
            voiceInput.shutdown();
            voiceInput = null;
        }
        VoiceService.setUiListener(null);
        VoiceService.noteForeground(false);
        handler.removeCallbacksAndMessages(fallbackToken);
        if (bridgeTouched) {
            try { HidMouseBridge.setListener(null); } catch (Throwable ignored) {}
        }
        super.onDestroy();
    }


    // Wi-Fi channel: touchpad/laser moves always go over Wi-Fi UDP;
    // discrete commands use it as v4.1 fallback (dispatchCommand)
    // while Bluetooth keeps reconnecting in background
    // (HidService/bridge backoff). Status shows the route.
    private volatile boolean wifiRouteOk;
    private boolean wasHidConnected;
    private long lastAutoDiagMs;
    private long lastWifiMoveMs;
    private int wifiMoveDx, wifiMoveDy;


    // -------------------------------------------------- self-update

    private int ownVersionCode() {
        try {
            return getPackageManager().getPackageInfo(
                    getPackageName(), 0).versionCode;
        } catch (Throwable t) { return 0; }
    }

    private String ownVersionName() {
        try {
            String n = getPackageManager().getPackageInfo(
                    getPackageName(), 0).versionName;
            return n == null ? "?" : n;
        } catch (Throwable t) { return "?"; }
    }

    private void setUpdateUi(final String text, final boolean showBanner) {
        handler.post(new Runnable() { @Override public void run() {
            if (updateView != null) updateView.setText(text);
            if (updateBanner != null) {
                updateBanner.setVisibility(showBanner
                        ? View.VISIBLE : View.GONE);
                if (showBanner) updateBanner.setText(text);
            }
            if (updateButton != null && updateOffer != null
                    && com.thedrack.jarvismobile.MobileUpdateLogic.INSTANCE
                        .isNewer(updateOffer, ownVersionCode())) {
                updateButton.setText(com.thedrack.jarvismobile
                        .MobileUpdateLogic.INSTANCE.buttonLabel(
                                updateOffer, ownVersionCode()));
            }
        }});
    }

    // Adaptacao da pagina colada (31/12/2026): atualizar aqui
    // atualiza o Jarvis Mobile inteiro (release mobile-build-*),
    // nao o Remote separado. Mesmo botao/banner do Remote.
    private void checkRemoteUpdate(final boolean manual) {
        if (updateBusy) return;
        updateBusy = true;
        new Thread(new Runnable() { @Override public void run() {
            try {
                com.thedrack.jarvismobile.MobileUpdateOffer o =
                        com.thedrack.jarvismobile.MobileUpdater.INSTANCE
                                .fetchLatestOffer();
                updateOffer = o;
                updateRetriedAfterDiscovery = false;
                if (com.thedrack.jarvismobile.MobileUpdateLogic.INSTANCE
                        .isNewer(o, ownVersionCode())) {
                    setUpdateUi("Build novo do Jarvis Mobile: "
                            + o.getBuild() + " (voce esta no build "
                            + ownVersionCode() + "). Toque em "
                            + "Atualizar: baixa e abre o instalador.",
                            true);
                } else if (manual) {
                    setUpdateUi("Jarvis Mobile build " + ownVersionCode()
                            + " ja e o mais novo.", false);
                }
            } catch (Throwable t) {
                if (manual) setUpdateUi("Nao consegui verificar a "
                        + "atualizacao: " + t.getMessage()
                        + ". Toque em Atualizar de novo.", false);
            } finally {
                updateBusy = false;
            }
        }}).start();
    }

    private void startRemoteUpdate() {
        if (updateOffer == null
                || !com.thedrack.jarvismobile.MobileUpdateLogic.INSTANCE
                        .isNewer(updateOffer, ownVersionCode())) {
            checkRemoteUpdate(true);
            return;
        }
        if (Build.VERSION.SDK_INT >= 26
                && !getPackageManager().canRequestPackageInstalls()) {
            toast("Autorize instalar pelo Jarvis Mobile e toque "
                    + "em Atualizar de novo");
            try {
                Intent i = new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Throwable t) {
                toast("Abra Configuracoes > Apps > Jarvis Mobile "
                        + "> Instalar apps desconhecidos");
            }
            return;
        }
        if (updateBusy) return;
        updateBusy = true;
        final com.thedrack.jarvismobile.MobileUpdateOffer offer =
                updateOffer;
        setUpdateUi("Baixando build " + offer.getBuild() + "...", true);
        new Thread(new Runnable() { @Override public void run() {
            try {
                File apk = com.thedrack.jarvismobile.MobileUpdater
                        .INSTANCE.downloadApk(RemotePageActivity.this,
                                offer,
                                new kotlin.jvm.functions.Function1<Integer,
                                        kotlin.Unit>() {
                            @Override public kotlin.Unit invoke(
                                    Integer percent) {
                                setUpdateUi("Baixando build "
                                        + offer.getBuild() + "... "
                                        + percent + "%", true);
                                return kotlin.Unit.INSTANCE;
                            }
                        });
                String sha = offer.getSha256() != null
                        ? sha256Hex(apk) : null;
                String mismatch = com.thedrack.jarvismobile
                        .MobileUpdateLogic.INSTANCE.verifyDownload(
                                offer, apk.length(), sha);
                if (mismatch == null) {
                    mismatch = com.thedrack.jarvismobile.MobileUpdater
                            .INSTANCE.verifyApkIdentity(
                                    RemotePageActivity.this, apk, offer);
                }
                if (mismatch != null) {
                    apk.delete();
                    setUpdateUi("Download nao conferiu: " + mismatch
                            + ". Nada instalado; toque em Atualizar "
                            + "de novo.", true);
                    return;
                }
                setUpdateUi("Baixado e conferido. Abrindo o "
                        + "instalador do Android...", true);
                installApk(apk);
            } catch (Throwable t) {
                setUpdateUi("Falha ao baixar: "
                        + t.getClass().getSimpleName()
                        + ". Toque em Atualizar de novo.", true);
            } finally {
                updateBusy = false;
            }
        }}).start();
    }

    private String sha256Hex(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        InputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        } finally { in.close(); }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private void installApk(File apk) throws Exception {
        PackageInstaller installer =
                getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(getPackageName());
        int sessionId = installer.createSession(params);
        PackageInstaller.Session session =
                installer.openSession(sessionId);
        try {
            OutputStream out = session.openWrite("remote", 0, apk.length());
            InputStream in = new FileInputStream(apk);
            try {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                session.fsync(out);
            } finally {
                in.close();
                out.close();
            }
            Intent status = new Intent(
                    getPackageName() + ".INSTALL_STATUS");
            status.setPackage(getPackageName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) {
                flags |= 0x02000000; // FLAG_MUTABLE (API 31)
            }
            PendingIntent pending = PendingIntent.getBroadcast(
                    this, sessionId, status, flags);
            session.commit(pending.getIntentSender());
        } finally {
            session.close();
        }
    }

    private final BroadcastReceiver installReceiver =
            new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            int status = intent.getIntExtra(
                    PackageInstaller.EXTRA_STATUS,
                    PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = (Intent) intent.getParcelableExtra(
                        Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(confirm);
                }
            } else if (status == PackageInstaller.STATUS_SUCCESS) {
                toast("Jarvis Mobile atualizado");
                if (VoiceService.isEnabled(RemotePageActivity.this)) {
                    VoiceService.startByUser(RemotePageActivity.this);
                }
                if (updateBanner != null) {
                    updateBanner.setVisibility(View.GONE);
                }
            } else {
                String msg = intent.getStringExtra(
                        PackageInstaller.EXTRA_STATUS_MESSAGE);
                setUpdateUi("Instalador recusou"
                        + (msg == null ? "" : ": " + msg)
                        + ". Toque em Atualizar de novo.", true);
            }
        }
    };

    private void registerInstallReceiver() {
        try {
            IntentFilter filter = new IntentFilter(
                    getPackageName() + ".INSTALL_STATUS");
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(installReceiver, filter,
                        4); // RECEIVER_NOT_EXPORTED (API 33)
            } else {
                registerReceiver(installReceiver, filter);
            }
        } catch (Throwable ignored) {}
    }

    private String wifiIpAddr() {
        if (wifiIpView != null) return wifiIpView.getText().toString().trim();
        return getSharedPreferences("wifi", MODE_PRIVATE).getString("ip", "192.168.0.6");
    }
    private String wifiTokenValue() {
        if (wifiTokenView != null) return wifiTokenView.getText().toString().trim();
        return getSharedPreferences("wifi", MODE_PRIVATE).getString("token", "");
    }
    private volatile boolean udpResultListenerArmed;

    private void wifiCmd(final JSONObject payload) {
        if (!udpResultListenerArmed) {
            udpResultListenerArmed = true;
            UdpChannel.setResultListener(
                    new UdpChannel.ResultListener() {
                @Override public void onResult(long seq, boolean ok,
                        String error, long ms) {
                    wifiRouteOk = ok;
                    HidMouseBridge.noteUsageEvent("button_attempt",
                            "seq=" + seq + " ok=" + ok
                            + " error=" + (error == null
                                    || error.isEmpty() ? "-" : error)
                            + " ms=" + ms);
                    if (!ok) {
                        handler.post(new Runnable() {
                            @Override public void run() {
                                updateHidStatus();
                            }
                        });
                    }
                }
            });
        }
        final String ip = wifiIpAddr(), token = wifiTokenValue();
        String act = payload == null ? "" : payload.optString("action", "");
        if (act.startsWith("remote_") || act.startsWith("laser_")) {
            boolean move = act.endsWith("_move");
            UdpChannel.send(ip, token, payload, !move);
            // Sem sucesso falso: o resultado vem do ACK pos-execucao
            // do projetor (listener abaixo) ou do timeout. Botao que
            // falha deixa rastro com o erro exato do projetor.
            if (move) wifiRouteOk = true;
            return;
        }
        final String action = payload == null ? "?"
                : payload.optString("action", "?");
        new Thread(new Runnable() { @Override public void run() {
            long t0 = System.currentTimeMillis();
            WifiChannel.Result r = WifiChannel.cmd(ip, token, payload);
            wifiRouteOk = r.ok();
            // Usage/failure record: action + outcome + latency only,
            // never token or typed text.
            HidMouseBridge.noteFallback(action, r.ok(), r.code,
                    System.currentTimeMillis() - t0);
            if (!r.ok() && System.currentTimeMillis()
                    - lastReachabilityCheckMs > 30000L) {
                handler.post(new Runnable() {
                    @Override public void run() {
                        ensureProjectorReachable(false);
                    }
                });
            }
            handler.post(new Runnable() { @Override public void run() {
                updateHidStatus();
            }});
        }}).start();
    }
    private JSONObject wifiAction(String action, String k, Object v) {
        JSONObject o = WifiChannel.action(action);
        try { if (k != null) o.put(k, v); } catch (Exception ignored) {}
        return o;
    }
    private void updateRouteStatus() {
        // Status line is the real Bluetooth HID state now; UDP ack
        // age only lives in diagnostics.
        updateHidStatus();
    }
    private final Runnable pointerIdle = new Runnable() {
        @Override public void run() {
            if (pointerParked || lastPointerActivityMs == 0) return;
            if (laserOn || fineHeld || padDown) {
                // Laser on / finger on the pad is use, even
                // standing still: keep the overlay alive on Wi-Fi
                // route and check again shortly.
                wifiCmd(WifiChannel.action("laser_show"));
                handler.postDelayed(this, 2000);
                return;
            }
            long idle = System.currentTimeMillis() - lastPointerActivityMs;
            if (idle < POINTER_IDLE_MS) {
                handler.postDelayed(this, POINTER_IDLE_MS - idle);
                return;
            }
            hidePointer();
        }
    };

    private void notePointerActivity() {
        lastPointerActivityMs = System.currentTimeMillis();
        handler.removeCallbacks(pointerIdle);
        handler.postDelayed(pointerIdle, POINTER_IDLE_MS);
    }

    private void hidePointer() {
        if (pointerParked) return;
        pointerParked = true;
        wifiCmd(WifiChannel.action("laser_hide"));
    }

    /** Bring the pointer back to where it was before auto-hide. */
    private void restorePointerIfParked() {
        if (!pointerParked) return;
        pointerParked = false;
        wifiCmd(WifiChannel.action("laser_show"));
    }

    /**
     * v4.1 single dispatch for every discrete command. HID
     * connected: HID only. HID down for ~600 ms or more (bond lost,
     * reconnect loop): Wi-Fi UDP only, immediately. HID just
     * dropped / still connecting inside the window: queue for HID
     * and arm a fallback timer for the rest of the window; the
     * timer claims the command out of the queue before sending, so
     * a reconnect inside the window executes it via HID and the
     * timer then finds nothing -- never both routes.
     */
    private void dispatchCommand(final HidCommandQueue.Command command) {
        if (HidMouseBridge.isConnected()) {
            noteHidConnectionState();
            executeHid(command);
            return;
        }
        noteHidConnectionState();
        long now = System.currentTimeMillis();
        if (FallbackRouter.route(false, hidDisconnectedSinceMs, now)
                == FallbackRouter.Route.WIFI) {
            sendWifiFallback(command);
            // Keep HID reconnecting behind the fallback, but do not
            // re-assert it on every D-pad press while navigating.
            if (now - lastFallbackAutoConnectMs > 3000) {
                lastFallbackAutoConnectMs = now;
                autoConnectHid();
            }
            return;
        }
        if (!queueHid(command)) {
            // Queue full: do not drop the press, fall back now.
            sendWifiFallback(command);
            return;
        }
        long wait = FallbackRouter.waitMs(hidDisconnectedSinceMs,
                System.currentTimeMillis());
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (HidMouseBridge.isConnected()) {
                    drainHidQueue();
                    return;
                }
                if (hidQueue.remove(command)) {
                    sendWifiFallback(command);
                }
            }
        }, fallbackToken, wait);
    }

    /**
     * Send one discrete command over Wi-Fi UDP to the launcher
     * (remote_key/tap/scroll/text). wifiCmd duplicates the
     * datagram with the same seq and the launcher dedupes
     * sid+seq, so execution is exactly-once. Click carries no
     * x/y: the launcher clicks where the pointer is displayed.
     */
    private void sendWifiFallback(HidCommandQueue.Command command) {
        String action = FallbackRouter.actionFor(command.kind);
        if (action == null) return;
        JSONObject o = WifiChannel.action(action);
        try {
            switch (command.kind) {
                case HidCommandQueue.KEY:
                case HidCommandQueue.CONSUMER: {
                    String key = FallbackRouter.keyName(
                            command.kind, command.value);
                    if (key == null) {
                        HidMouseBridge.noteUsageEvent(
                                "wifi_fallback_unmapped",
                                "kind=" + command.kind
                                        + " value=" + command.value);
                        return;
                    }
                    o.put("key", key);
                    break;
                }
                case HidCommandQueue.CLICK:
                    o.put("button", command.value);
                    break;
                case HidCommandQueue.SCROLL:
                    o.put("ticks", command.value);
                    break;
                case HidCommandQueue.TEXT:
                    o.put("text", command.text == null
                            ? "" : command.text);
                    break;
                default:
                    return;
            }
        } catch (Exception ignored) {}
        flushWifiMove();
        wifiFallbackActive = true;
        wifiCmd(o);
        updateHidStatus();
    }

    /** D-pad/OK/Home/Back/volume/play: Bluetooth HID keyboard or
     * consumer report, Wi-Fi remote_key fallback when HID is down. */
    private void remoteKey(String name, int usage, boolean consumer) {
        HidMouseBridge.noteUsage("key_" + name);
        if ("home".equals(name)) {
            tutorialOnAction(Tutorial.Action.HOME);
        } else if ("vol_up".equals(name) || "vol_down".equals(name)) {
            tutorialOnAction(Tutorial.Action.VOLUME);
        }
        flushQueued();
        dispatchCommand(new HidCommandQueue.Command(
                consumer ? HidCommandQueue.CONSUMER
                        : HidCommandQueue.KEY,
                usage, 0, 0, null, System.currentTimeMillis()));
    }
    private void remoteClick(int button) {
        HidMouseBridge.noteUsageEvent("click",
                "button=" + button + " route="
                        + (HidMouseBridge.isConnected()
                                ? "hid" : "wifi_fallback"));
        flushQueued();
        flushWifiMove();
        restorePointerIfParked();
        notePointerActivity();
        // HID click synchronized to the touchpad/laser overlay
        // estimate, or remote_tap at the displayed pointer.
        dispatchCommand(new HidCommandQueue.Command(
                HidCommandQueue.CLICK, button,
                pointerEstimateX, pointerEstimateY, null,
                System.currentTimeMillis()));
    }
    private void remoteScroll(int ticks) {
        HidMouseBridge.noteUsage("scroll");
        restorePointerIfParked();
        notePointerActivity();
        dispatchCommand(new HidCommandQueue.Command(
                HidCommandQueue.SCROLL, ticks, 0, 0, null,
                System.currentTimeMillis()));
    }
    private void remoteMove(int dx, int dy) { remoteMove(dx, dy, "move"); }
    private void remoteMove(int dx, int dy, String source) {
        if (dx == 0 && dy == 0) return;
        HidMouseBridge.noteUsage(source);
        // Cap per-event travel so one flick cannot queue a burst.
        dx = Math.max(-64, Math.min(64, dx));
        dy = Math.max(-64, Math.min(64, dy));
        restorePointerIfParked();
        notePointerActivity();
        pointerEstimateX = Math.max(0, Math.min(1023, pointerEstimateX + dx));
        pointerEstimateY = Math.max(0, Math.min(599, pointerEstimateY + dy));
        frozenX = pointerEstimateX / 1023.0;
        frozenY = pointerEstimateY / 599.0;
        if (hidPointerSynced && HidMouseBridge.isConnected()) {
            HidMouseBridge.mouseMove(dx, dy);
        }
        wifiMoveDx += dx; wifiMoveDy += dy;
        long now = System.currentTimeMillis();
        if (now - lastWifiMoveMs < 16) return;
        flushWifiMove();
    }
    /** Send any paced move still pending, before a discrete command. */
    private void flushWifiMove() {
        if (wifiMoveDx == 0 && wifiMoveDy == 0) return;
        lastWifiMoveMs = System.currentTimeMillis();
        JSONObject o = WifiChannel.action("remote_move");
        try { o.put("dx", wifiMoveDx); o.put("dy", wifiMoveDy); } catch (Exception ignored) {}
        wifiMoveDx = 0; wifiMoveDy = 0;
        wifiCmd(o);
    }
    private void remoteText(String text) {
        HidMouseBridge.noteUsageEvent("type_text", "len="
                + (text == null ? 0 : text.length()));
        dispatchCommand(new HidCommandQueue.Command(
                HidCommandQueue.TEXT, 0, 0, 0, text,
                System.currentTimeMillis()));
    }


    // ------------------------------------------ v5.3 voice slice

    private final Runnable voiceWatchdog = new Runnable() {
        @Override public void run() {
            if (voiceState != VoiceState.State.LISTENING) return;
            if (voiceInput != null) voiceInput.cancelListening();
            voiceTransition(VoiceState.Event.LISTEN_FAILED);
            markProjectorVoiceState("idle", 1000);
            showVoiceChip("N\u00e3o ouvi nenhum comando. Toca no "
                    + "microfone e fala logo em seguida.", 6000);
        }
    };

    private final Runnable voiceChipHide = new Runnable() {
        @Override public void run() {
            if (voiceChip != null
                    && !VoiceState.isBusy(voiceState)) {
                voiceChip.setVisibility(View.GONE);
            }
        }
    };

    private final Runnable voiceSpeechEstimateDone = new Runnable() {
        @Override public void run() {
            // Projector spoke the reply; it gives no completion
            // callback, so SPEAKING ends on the duration estimate.
            if (voiceState == VoiceState.State.SPEAKING) {
                voiceTransition(VoiceState.Event.SPEECH_DONE);
                handler.postDelayed(voiceChipHide, 2500);
            }
        }
    };

    private void voiceTransition(VoiceState.Event event) {
        voiceState = VoiceState.next(voiceState, event);
        renderVoice();
    }

    private void renderVoice() {
        if (voiceButton == null) return;
        String text;
        switch (voiceState) {
            case LISTENING: text = "\uD83D\uDD34 Ouvindo\u2026"; break;
            case THINKING: text = "\uD83D\uDCAD Pensando\u2026"; break;
            case EXECUTING:
                text = "\u2699 Executando\u2026"; break;
            case SPEAKING: text = "\uD83D\uDD0A Falando\u2026"; break;
            default: text = "\uD83C\uDFA4 Voz"; break;
        }
        voiceButton.setText(text);
        voiceButton.setTextColor(voiceState.colorArgb);
        voiceButton.setContentDescription(
                "Comando de voz: " + voiceState.label
                        + (voiceState == VoiceState.State.SPEAKING
                                && !voiceRouteLabel.isEmpty()
                                ? " (" + voiceRouteLabel + ")" : ""));
    }

    private void showVoiceChip(String text, long autoHideMs) {
        if (voiceChip == null) return;
        voiceChipText = text;
        voiceChip.setText(text);
        voiceChip.setTextColor(voiceState.colorArgb);
        voiceChip.setVisibility(View.VISIBLE);
        handler.removeCallbacks(voiceChipHide);
        if (autoHideMs > 0) {
            handler.postDelayed(voiceChipHide, autoHideMs);
        }
    }

    /** Route/speech events from VoiceService (main thread).
     *  Queued utterances (projector-initiated) drive the chip
     *  and SPEAKING state; local replies finish through their
     *  own speakVoiceReply callback. */
    private final VoiceService.UiListener voiceUiListener =
            new VoiceService.UiListener() {
        @Override public void onSpeechStarted(
                VoiceSpeech.Route route, String text,
                boolean fromQueue) {
            voiceRouteLabel = route.label;
            renderVoice();
            if (fromQueue && !voiceRecordSaved
                    && voiceRecord != null
                    && text.equals(voiceRecord.reply)) {
                voiceRecordRouteWire = route.wire;
                voiceSpeechStartMs = System.currentTimeMillis();
            }
            if (fromQueue) {
                if (voiceState == VoiceState.State.IDLE) {
                    voiceState = VoiceState.State.SPEAKING;
                    renderVoice();
                }
                showVoiceChip("\uD83D\uDD0A " + text + " \u00b7 "
                        + route.label, 0);
            } else if (!voiceChipText.contains(route.label)) {
                showVoiceChip(voiceChipText + " \u00b7 "
                        + route.label, 0);
            }
        }
        @Override public void onSpeechFinished(
                VoiceSpeech.Route route, boolean ok, String error,
                boolean fromQueue) {
            if (!fromQueue) return;
            if (!voiceRecordSaved && voiceRecord != null
                    && !voiceRecord.reply.isEmpty()) {
                finishVoiceRecord(voiceRecord.reply,
                        voiceRecordRouteWire);
                voiceRecordRouteWire = "";
            }
            handler.removeCallbacks(voiceSpeechEstimateDone);
            if (voiceState != VoiceState.State.SPEAKING) return;
            voiceTransition(ok ? VoiceState.Event.SPEECH_DONE
                    : VoiceState.Event.SPEECH_FAILED);
            showVoiceChip(ok
                    ? "\u2713 Falou \u00b7 " + route.label
                    : "\u26A0 Não consegui falar \u00b7 "
                            + route.label + " (" + error + ")",
                    4500);
        }
    };

    /** Created on first mic tap only; never on app open. */
    private VoiceInput voiceInput() {
        if (voiceInput == null) {
            voiceInput = new VoiceInput(this, new VoiceInput.Listener() {
                @Override public void onPartial(final String text) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            if (voiceState
                                    != VoiceState.State.LISTENING) {
                                return;
                            }
                            voiceTransition(
                                    VoiceState.Event.PARTIAL_TEXT);
                            showVoiceChip("\uD83C\uDFA4 " + text, 0);
                            handler.removeCallbacks(voiceWatchdog);
                            handler.postDelayed(voiceWatchdog, 8000);
                        }
                    });
                }
                @Override public void onFinal(
                        final List<String> alternatives) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            handleVoiceFinal(alternatives);
                        }
                    });
                }
                @Override public void onListenError(
                        final String message) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            handler.removeCallbacks(voiceWatchdog);
                            if (voiceState
                                    == VoiceState.State.LISTENING) {
                                voiceTransition(
                                        VoiceState.Event.LISTEN_FAILED);
                                markProjectorVoiceState("idle", 1000);
                                showVoiceChip(message, 7000);
                            }
                        }
                    });
                }
            });
        }
        return voiceInput;
    }

    private void onVoiceTap() {
        // Using voice starts the voice service (presence, queue,
        // TTS); it is never started on a cold open.
        VoiceService.startByUser(this);
        if (voiceButton != null) {
            voiceButton.performHapticFeedback(
                    HapticFeedbackConstants.KEYBOARD_TAP);
        }
        switch (voiceState) {
            case LISTENING:
                if (voiceInput != null) voiceInput.cancelListening();
                handler.removeCallbacks(voiceWatchdog);
                voiceTransition(VoiceState.Event.TAP_CANCEL);
                markProjectorVoiceState("idle", 1000);
                showVoiceChip("Escuta cancelada.", 2500);
                return;
            case THINKING:
                if (voiceAgentThinking) {
                    // Declared ceiling is ~12s; the button cancels
                    // the brain wait at once, buttons never wedge.
                    cancelVoiceAgent();
                    voiceTransition(VoiceState.Event.RESET);
                    markProjectorVoiceState("idle", 1000);
                    showVoiceChip("Pensamento cancelado.", 2500);
                    return;
                }
                showVoiceChip("Um instante: "
                        + voiceState.label.toLowerCase(
                                java.util.Locale.ROOT), 2500);
                return;
            case EXECUTING:
                showVoiceChip("Um instante: "
                        + voiceState.label.toLowerCase(
                                java.util.Locale.ROOT), 2500);
                return;
            case SPEAKING:
                // Barge-in: stop speech on whichever device is
                // speaking (voice_stop to the projector too),
                // then listen again.
                stopProjectorSpeech();
                handler.removeCallbacks(voiceSpeechEstimateDone);
                voiceGeneration++;
                startVoiceListening();
                return;
            default:
                startVoiceListening();
        }
    }

    private void startVoiceListening() {
        if (checkSelfPermission("android.permission.RECORD_AUDIO")
                != PackageManager.PERMISSION_GRANTED) {
            showVoiceChip("Vou pedir o microfone: \u00e9 s\u00f3 "
                    + "para ouvir o comando quando voc\u00ea toca "
                    + "em \uD83C\uDFA4 Voz.", 8000);
            requestPermissions(new String[]{
                    "android.permission.RECORD_AUDIO"}, 79);
            return;
        }
        if (!VoiceInput.recognitionAvailable(this)) {
            voiceTransition(VoiceState.Event.RESET);
            showVoiceChip("Este celular n\u00e3o tem servi\u00e7o "
                    + "de reconhecimento de voz, ent\u00e3o n\u00e3o "
                    + "consigo ouvir comandos. Os bot\u00f5es "
                    + "continuam funcionando normalmente.", 9000);
            return;
        }
        voiceGeneration++;
        voiceTransition(VoiceState.Event.TAP_MIC);
        if (voiceState != VoiceState.State.LISTENING) {
            // From SPEAKING barge-in the transition also lands in
            // LISTENING; anything else means a stale state.
            voiceState = VoiceState.State.LISTENING;
            renderVoice();
        }
        voiceListenStartMs = System.currentTimeMillis();
        showVoiceChip("\uD83C\uDFA4 Ouvindo\u2026 fala o comando",
                0);
        handler.removeCallbacks(voiceWatchdog);
        handler.postDelayed(voiceWatchdog, 12000);
        markProjectorVoiceState("listening", 20000);
        voiceInput().startListening();
    }

    private void handleVoiceFinal(List<String> alternatives) {
        handler.removeCallbacks(voiceWatchdog);
        if (voiceState != VoiceState.State.LISTENING) return;
        long parserStart = System.currentTimeMillis();
        VoiceActions.TranscriptChoice choice =
                VoiceActions.chooseTranscript(alternatives);
        VoiceCommandParser.Result parsed = choice.parsed;
        long parserMs = System.currentTimeMillis() - parserStart;
        voiceLastHeard = parsed.heard;
        voiceTransition(VoiceState.Event.FINAL_TEXT);
        markProjectorVoiceState("thinking", 20000);
        // Usage record: command kind only, never the transcript.
        // The transcript lives only in the local voice history.
        HidMouseBridge.noteUsageEvent("voice",
                "kind=" + parsed.kind
                        + " recognized=" + parsed.recognized
                        + " ambiguous=" + parsed.ambiguous);
        beginVoiceRecord(alternatives, parsed, parserMs);

        // A pending confirmed action hears sim/nao first.
        if (voicePendingAction != null
                && System.currentTimeMillis()
                        <= voicePendingActionUntilMs) {
            VoiceCommandParser.Result pending = voicePendingAction;
            if (VoiceAgent.isYes(parsed.heard)) {
                voicePendingAction = null;
                voiceRecord.understood = "confirmação: sim";
                voiceRecord.action = "executou após confirmação: "
                        + pending.describe();
                voiceTransition(
                        VoiceState.Event.PARSED_RECOGNIZED);
                showVoiceChip("\u2699 " + pending.describe()
                        + "\u2026", 0);
                executeVoiceCommand(pending, voiceGeneration);
                return;
            }
            if (VoiceAgent.isNo(parsed.heard)) {
                voicePendingAction = null;
                String reply = "Tá, não faço.";
                voiceRecord.understood = "confirmação: não";
                voiceRecord.action = "ação cancelada: "
                        + pending.describe();
                voiceLastReply = reply;
                voiceTransition(
                        VoiceState.Event.PARSED_UNRECOGNIZED);
                speakVoiceReply(reply, voiceGeneration);
                return;
            }
            // Neither: the pending action dies, this utterance
            // is processed on its own merits below.
            voicePendingAction = null;
        }

        if (!parsed.recognized) {
            if (VoiceAgent.shouldAskAgent(parsed)) {
                voiceRecord.understood = "fala livre → cérebro "
                        + "(fallback de agente)";
                showVoiceChip("\uD83D\uDCAD Pensando\u2026", 0);
                askVoiceAgent(parsed.heard, voiceGeneration);
                return;
            }
            String reply = parsed.ambiguous
                    ? parsed.clarification
                    : VoiceActions.notUnderstoodReply(parsed.heard);
            voiceRecord.understood = parsed.ambiguous
                    ? "não executou: " + reply
                    : "não entendeu";
            voiceLastReply = reply;
            voiceTransition(VoiceState.Event.PARSED_UNRECOGNIZED);
            showVoiceChip("\uD83C\uDFA4 \u201c" + parsed.heard
                    + "\u201d", 0);
            speakVoiceReply(reply, voiceGeneration);
            return;
        }
        voiceRecord.understood = "comando: " + parsed.describe();
        voiceRecord.action = parsed.describe();
        voiceTransition(VoiceState.Event.PARSED_RECOGNIZED);
        showVoiceChip("\u2699 " + parsed.describe() + "\u2026", 0);
        executeVoiceCommand(parsed, voiceGeneration);
    }

    // ------------------------------------- v5.5 agent fallback

    /**
     * Mobile session for the brain (server contract PR #970):
     * login once here, refresh token in private prefs on this
     * phone only, short access token renewed as needed. The
     * password is never stored; tokens never logged.
     */
    private SharedPreferences voiceAgentPrefs() {
        return getSharedPreferences("voice_agent", MODE_PRIVATE);
    }

    private boolean voiceAgentPaired() {
        String refresh = voiceAgentPrefs()
                .getString("refresh_token", "");
        return refresh != null && !refresh.trim().isEmpty();
    }

    private String voiceAgentDeviceId() {
        SharedPreferences prefs = voiceAgentPrefs();
        String id = prefs.getString("device_id", "");
        if (id == null || id.trim().isEmpty()) {
            id = "jarvis-remote-"
                    + java.util.UUID.randomUUID().toString();
            prefs.edit().putString("device_id", id).apply();
        }
        return id;
    }

    private static final class HttpResult {
        int code;
        String body = "";
        String error = "";
    }

    /** Blocking JSON POST; call off the main thread. */
    private HttpResult voiceHttpPost(String url, String bearer,
                                     String payloadJson,
                                     int readTimeoutMs) {
        HttpResult result = new HttpResult();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url)
                    .openConnection();
            voiceAgentConnection = conn;
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(readTimeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type",
                    "application/json; charset=utf-8");
            if (bearer != null && !bearer.isEmpty()) {
                conn.setRequestProperty("Authorization",
                        "Bearer " + bearer);
            }
            OutputStream out = conn.getOutputStream();
            out.write(payloadJson.getBytes("UTF-8"));
            out.close();
            result.code = conn.getResponseCode();
            InputStream in = result.code >= 200
                    && result.code < 300
                    ? conn.getInputStream()
                    : conn.getErrorStream();
            if (in != null) {
                java.io.ByteArrayOutputStream buf =
                        new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                    if (buf.size() > 65536) break;
                }
                in.close();
                result.body = buf.toString("UTF-8");
            }
        } catch (java.net.SocketTimeoutException e) {
            result.error = "timeout";
        } catch (Throwable t) {
            result.error = t.getClass().getSimpleName();
        } finally {
            if (voiceAgentConnection == conn) {
                voiceAgentConnection = null;
            }
            if (conn != null) conn.disconnect();
        }
        return result;
    }

    /** Store a login/refresh response; true when usable. */
    private boolean storeVoiceSession(String body) {
        String access = VoiceActions.stringField(body,
                "access_token");
        String refresh = VoiceActions.stringField(body,
                "refresh_token");
        if (access.isEmpty() || refresh.isEmpty()) return false;
        long expiresInSec = 900L;
        try {
            expiresInSec = new org.json.JSONObject(body)
                    .optLong("expires_in", 900L);
        } catch (Throwable ignored) {}
        voiceAgentPrefs().edit()
                .putString("access_token", access)
                .putString("refresh_token", refresh)
                .putLong("access_expires_at",
                        System.currentTimeMillis()
                                + expiresInSec * 1000L)
                .apply();
        return true;
    }

    /** Fresh access token, refreshing when near expiry. */
    private String voiceAccessToken(boolean forceRefresh) {
        SharedPreferences prefs = voiceAgentPrefs();
        String access = prefs.getString("access_token", "");
        long expiresAt = prefs.getLong("access_expires_at", 0L);
        if (!forceRefresh && access != null
                && !access.trim().isEmpty()
                && System.currentTimeMillis()
                        < expiresAt - 60000L) {
            return access.trim();
        }
        String refresh = prefs.getString("refresh_token", "");
        if (refresh == null || refresh.trim().isEmpty()) return "";
        String payload = "{\"refresh_token\":"
                + VoiceActions.jsonString(refresh.trim())
                + ",\"device_id\":"
                + VoiceActions.jsonString(voiceAgentDeviceId())
                + "}";
        HttpResult r = voiceHttpPost(VoiceAgent.REFRESH_ENDPOINT,
                null, payload, 8000);
        if (r.code >= 200 && r.code < 300
                && storeVoiceSession(r.body)) {
            String renewed = voiceAgentPrefs()
                    .getString("access_token", "");
            return renewed == null ? "" : renewed.trim();
        }
        return "";
    }

    private void cancelVoiceAgent() {
        voiceGeneration++;
        voiceAgentThinking = false;
        HttpURLConnection conn = voiceAgentConnection;
        voiceAgentConnection = null;
        if (conn != null) {
            try { conn.disconnect(); } catch (Throwable ignored) {}
        }
        finishVoiceRecord("cancelado pelo botão", "");
    }

    /**
     * Free speech to the brain. Thinking state is already on;
     * the reply is spoken on the exclusive route, and a proposed
     * action only runs through validateAction + the existing
     * deterministic execution path (confirmation first when the
     * brain asks for it).
     */
    private void askVoiceAgent(final String text,
                               final int generation) {
        if (!voiceAgentPaired()) {
            String reply = VoiceAgent.failureReply(0, "not_paired");
            voiceLastReply = reply;
            voiceTransition(VoiceState.Event.PARSED_UNRECOGNIZED);
            speakVoiceReply(reply, generation);
            return;
        }
        voiceAgentThinking = true;
        new Thread(new Runnable() {
            @Override public void run() {
                long start = System.currentTimeMillis();
                String payload = VoiceAgent.payload(text,
                        voiceAgentContext);
                String access = voiceAccessToken(false);
                HttpResult http = access.isEmpty()
                        ? null
                        : voiceHttpPost(VoiceAgent.ENDPOINT, access,
                                payload, VoiceAgent.TIMEOUT_MS);
                if (http != null && http.code == 401) {
                    // One refresh + retry, never a loop.
                    access = voiceAccessToken(true);
                    if (!access.isEmpty()) {
                        http = voiceHttpPost(VoiceAgent.ENDPOINT,
                                access, payload,
                                VoiceAgent.TIMEOUT_MS);
                    }
                }
                int code = http == null ? 401 : http.code;
                String body = http == null ? "" : http.body;
                String error = http == null ? "" : http.error;
                final long brainMs =
                        System.currentTimeMillis() - start;
                final int httpCode = code;
                final String responseBody = body;
                final String transportError = error;
                handler.post(new Runnable() {
                    @Override public void run() {
                        voiceAgentThinking = false;
                        if (generation != voiceGeneration) return;
                        if (voiceRecord != null) {
                            voiceRecord.brainMs = brainMs;
                        }
                        HidMouseBridge.noteUsageEvent("voice_agent",
                                "http=" + httpCode
                                        + " ms=" + brainMs);
                        VoiceAgent.Response response = httpCode >= 200
                                && httpCode < 300
                                ? VoiceAgent.parseResponse(
                                        responseBody)
                                : null;
                        if (response == null
                                || (response.reply.isEmpty()
                                        && response
                                                .actionUtterance
                                                .isEmpty())) {
                            String serverReply = VoiceAgent
                                    .serverFailureReply(
                                            responseBody);
                            String reply = !serverReply.isEmpty()
                                    ? serverReply
                                    : VoiceAgent.failureReply(
                                            httpCode,
                                            transportError);
                            voiceLastReply = reply;
                            voiceTransition(VoiceState.Event
                                    .PARSED_UNRECOGNIZED);
                            speakVoiceReply(reply, generation);
                            return;
                        }
                        voiceAgentContext.add(text, response.reply);
                        final VoiceCommandParser.Result action =
                                VoiceAgent.validateAction(
                                        response.actionUtterance);
                        String reply = response.reply;
                        if (action != null
                                && response
                                        .requiresConfirmation) {
                            voicePendingAction = action;
                            voicePendingActionUntilMs =
                                    System.currentTimeMillis()
                                            + 120000L;
                            String prompt = VoiceAgent
                                    .confirmationPrompt(action);
                            reply = reply.isEmpty() ? prompt
                                    : reply + " " + prompt;
                            if (voiceRecord != null) {
                                voiceRecord.action =
                                        "aguardando confirmação: "
                                                + action.describe();
                            }
                            voiceLastReply = reply;
                            voiceTransition(VoiceState.Event
                                    .PARSED_UNRECOGNIZED);
                            showVoiceChip("\uD83D\uDD0A " + reply,
                                    0);
                            speakVoiceReply(reply, generation);
                            return;
                        }
                        if (voiceRecord != null) {
                            voiceRecord.action = action == null
                                    ? "só conversa"
                                    : "ação do cérebro: "
                                            + action.describe();
                        }
                        voiceLastReply = reply;
                        if (reply.isEmpty() && action != null) {
                            voiceTransition(VoiceState.Event
                                    .PARSED_RECOGNIZED);
                            executeVoiceCommand(action, generation);
                            return;
                        }
                        voiceTransition(VoiceState.Event
                                .PARSED_UNRECOGNIZED);
                        showVoiceChip("\uD83D\uDD0A " + reply, 0);
                        if (action == null) {
                            speakVoiceReply(reply, generation);
                        } else {
                            // Speak first, then execute through
                            // the deterministic path.
                            speakVoiceReply(reply, generation, false,
                                    new Runnable() {
                                @Override public void run() {
                                    if (generation
                                            != voiceGeneration) {
                                        return;
                                    }
                                    voiceState = VoiceState.State
                                            .EXECUTING;
                                    renderVoice();
                                    beginVoiceRecord(null, action,
                                            -1);
                                    voiceRecord.understood =
                                            "ação proposta pelo "
                                            + "cérebro, validada";
                                    voiceRecord.action =
                                            action.describe();
                                    executeVoiceCommand(action,
                                            generation);
                                }
                            });
                        }
                    }
                });
            }
        }).start();
    }

    // ------------------------------------- v5.5 voice history

    private boolean voiceHistoryEnabled() {
        return getSharedPreferences("voice_history", MODE_PRIVATE)
                .getBoolean("enabled", true);
    }

    private File voiceHistoryFile() {
        return new File(getFilesDir(), "voice-history.tsv");
    }

    private List<VoiceHistory.Record> loadVoiceHistory() {
        try {
            File file = voiceHistoryFile();
            if (!file.exists()) return new ArrayList<>();
            FileInputStream in = new FileInputStream(file);
            java.io.ByteArrayOutputStream buf =
                    new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            in.close();
            List<VoiceHistory.Record> records =
                    VoiceHistory.decodeAll(buf.toString("UTF-8"));
            int before = records.size();
            VoiceHistory.prune(records,
                    System.currentTimeMillis());
            if (records.size() != before) saveVoiceHistory(records);
            return records;
        } catch (Throwable t) {
            return new ArrayList<>();
        }
    }

    private void saveVoiceHistory(
            List<VoiceHistory.Record> records) {
        try {
            FileOutputStream out = new FileOutputStream(
                    voiceHistoryFile());
            out.write(VoiceHistory.encodeAll(records)
                    .getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) {}
    }

    private void beginVoiceRecord(List<String> alternatives,
                                  VoiceCommandParser.Result parsed,
                                  long parserMs) {
        if (!voiceRecordSaved) {
            finishVoiceRecord("", "");
        }
        VoiceHistory.Record record = new VoiceHistory.Record();
        record.ts = System.currentTimeMillis();
        if (alternatives != null) {
            record.alternatives.addAll(alternatives);
        }
        record.chosen = parsed.heard;
        record.normalized = parsed.normalized;
        record.parserMs = parserMs;
        record.sttMs = alternatives != null
                && voiceListenStartMs > 0
                ? record.ts - voiceListenStartMs : -1;
        voiceRecord = record;
        voiceRecordSaved = false;
    }

    /** Save the pending record once, with reply + route. */
    private void finishVoiceRecord(String reply, String routeWire) {
        if (voiceRecordSaved || voiceRecord == null) return;
        voiceRecordSaved = true;
        if (reply != null && !reply.isEmpty()) {
            voiceRecord.reply = reply;
        }
        if (routeWire != null && !routeWire.isEmpty()) {
            voiceRecord.route = "phone".equals(routeWire)
                    ? "celular" : "projetor";
        }
        if (voiceSpeechStartMs > 0) {
            voiceRecord.speechMs = System.currentTimeMillis()
                    - voiceSpeechStartMs;
            voiceSpeechStartMs = 0;
        }
        final VoiceHistory.Record done = voiceRecord;
        final boolean enabled = voiceHistoryEnabled();
        new Thread(new Runnable() {
            @Override public void run() {
                List<VoiceHistory.Record> records =
                        loadVoiceHistory();
                if (VoiceHistory.append(records, done, enabled,
                        System.currentTimeMillis())) {
                    saveVoiceHistory(records);
                }
            }
        }).start();
    }

    private void refreshVoiceSettingsLabels() {
        if (voiceAgentStatusView != null) {
            voiceAgentStatusView.setText(!voiceAgentPaired()
                    ? "Cérebro: não conectado neste celular."
                    : "Cérebro: conectado neste celular \u2713");
        }
        if (voiceHistoryStatusView != null) {
            voiceHistoryStatusView.setText(
                    (voiceHistoryEnabled()
                            ? "Histórico ligado. "
                            : "Histórico desligado: nada é gravado. ")
                    + VoiceHistory.RETENTION_LABEL);
        }
    }

    /**
     * Login once with the Jarvis account (mobile session). The
     * password goes only to the Jarvis-api over HTTPS and is
     * never stored; the refresh token stays in private prefs on
     * this phone, never on the projector, never in a log.
     */
    private void showVoiceAgentPairDialog() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        final EditText user = new EditText(this);
        user.setHint("Usuário ou e-mail do Jarvis");
        user.setSingleLine(true);
        final EditText pass = new EditText(this);
        pass.setHint("Senha");
        pass.setSingleLine(true);
        pass.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        form.addView(user);
        form.addView(pass);
        new AlertDialog.Builder(this)
                .setTitle("\uD83E\uDDE0 Conectar voz do Jarvis")
                .setMessage("Entre uma vez com sua conta do Jarvis. "
                        + "A senha não fica guardada; a sessão "
                        + "fica só neste celular, nunca no "
                        + "projetor.")
                .setView(form)
                .setPositiveButton("Entrar",
                        new DialogInterface.OnClickListener() {
                    @Override public void onClick(
                            DialogInterface d, int w) {
                        final String username = user.getText()
                                .toString().trim();
                        final String password = pass.getText()
                                .toString();
                        if (username.isEmpty()
                                || password.isEmpty()) {
                            toast("Preenche usuário e senha.");
                            return;
                        }
                        toast("Conectando\u2026");
                        new Thread(new Runnable() {
                            @Override public void run() {
                                String payload =
                                        "{\"username\":"
                                        + VoiceActions.jsonString(
                                                username)
                                        + ",\"password\":"
                                        + VoiceActions.jsonString(
                                                password)
                                        + ",\"device_id\":"
                                        + VoiceActions.jsonString(
                                                voiceAgentDeviceId())
                                        + "}";
                                final HttpResult r = voiceHttpPost(
                                        VoiceAgent.LOGIN_ENDPOINT,
                                        null, payload, 10000);
                                final boolean ok = r.code >= 200
                                        && r.code < 300
                                        && storeVoiceSession(
                                                r.body);
                                handler.post(new Runnable() {
                                    @Override public void run() {
                                        refreshVoiceSettingsLabels();
                                        toast(ok
                                                ? "Voz conectada "
                                                        + "neste "
                                                        + "celular \u2713"
                                                : "Não consegui "
                                                        + "entrar ("
                                                        + (r.code > 0
                                                                ? "HTTP "
                                                                        + r.code
                                                                : r.error)
                                                        + "). Confere "
                                                        + "usuário e "
                                                        + "senha.");
                                    }
                                });
                            }
                        }).start();
                    }
                })
                .setNegativeButton("Cancelar", null)
                .setNeutralButton("Desconectar",
                        new DialogInterface.OnClickListener() {
                    @Override public void onClick(
                            DialogInterface d, int w) {
                        voiceAgentPrefs().edit()
                                .remove("access_token")
                                .remove("refresh_token")
                                .remove("access_expires_at")
                                .apply();
                        refreshVoiceSettingsLabels();
                        toast("Voz desconectada neste celular.");
                    }
                })
                .show();
    }

    /** Conversation view: falou / entendeu / respondeu. */
    private void showVoiceHistoryDialog() {
        final List<VoiceHistory.Record> records =
                loadVoiceHistory();
        TextView body = new TextView(this);
        body.setText(VoiceHistory.render(records, false));
        body.setTextColor(HUD_INK);
        body.setTextSize(14);
        body.setPadding(dp(16), dp(8), dp(16), dp(8));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body);
        new AlertDialog.Builder(this)
                .setTitle("\uD83D\uDCAC Histórico de voz")
                .setView(scroll)
                .setPositiveButton("Fechar", null)
                .setNeutralButton("Exportar",
                        new DialogInterface.OnClickListener() {
                    @Override public void onClick(
                            DialogInterface d, int w) {
                        exportVoiceHistory();
                    }
                })
                .show();
    }

    private void exportVoiceHistory() {
        String text = VoiceHistory.render(loadVoiceHistory(),
                true);
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_SUBJECT,
                "Histórico de voz do Jarvis");
        share.putExtra(Intent.EXTRA_TEXT, text);
        try {
            startActivity(Intent.createChooser(share,
                    "Exportar histórico de voz"));
        } catch (Throwable t) {
            toast("Não consegui abrir o compartilhamento.");
        }
    }

    private void confirmClearVoiceHistory() {
        new AlertDialog.Builder(this)
                .setTitle("Apagar histórico de voz?")
                .setMessage("Apaga todas as conversas guardadas "
                        + "neste celular. Não tem volta.")
                .setPositiveButton("Apagar tudo",
                        new DialogInterface.OnClickListener() {
                    @Override public void onClick(
                            DialogInterface d, int w) {
                        saveVoiceHistory(
                                new ArrayList<VoiceHistory.Record>());
                        toast("Histórico apagado.");
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void toggleVoiceHistory() {
        boolean enabled = !voiceHistoryEnabled();
        getSharedPreferences("voice_history", MODE_PRIVATE)
                .edit().putBoolean("enabled", enabled).apply();
        refreshVoiceSettingsLabels();
        if (!enabled) {
            new AlertDialog.Builder(this)
                    .setTitle("Histórico desligado")
                    .setMessage("Nada novo será gravado. Quer "
                            + "apagar também o que já está "
                            + "guardado?")
                    .setPositiveButton("Apagar existente",
                            new DialogInterface.OnClickListener() {
                        @Override public void onClick(
                                DialogInterface d, int w) {
                            saveVoiceHistory(new ArrayList<
                                    VoiceHistory.Record>());
                            toast("Histórico apagado.");
                        }
                    })
                    .setNegativeButton("Manter", null)
                    .show();
        } else {
            toast("Histórico ligado.");
        }
    }

    private void executeVoiceCommand(
            final VoiceCommandParser.Result parsed,
            final int generation) {
        // Dictated speech / repeat: speaking it is the execution.
        if (parsed.kind == VoiceCommandParser.Kind.SPEAK
                || parsed.kind
                        == VoiceCommandParser.Kind.REPEAT_LAST) {
            String text = parsed.kind
                    == VoiceCommandParser.Kind.SPEAK
                    ? parsed.argumentDisplay
                    : (!voiceLastReply.isEmpty() ? voiceLastReply
                            : voiceLastHeard);
            if (text == null || text.trim().isEmpty()) {
                text = "Ainda n\u00e3o tenho nada para repetir.";
            }
            voiceLastReply = text;
            voiceTransition(
                    VoiceState.Event.EXECUTION_DONE_SPEAKING);
            showVoiceChip("\uD83D\uDD0A " + text, 0);
            speakVoiceReply(text, generation);
            return;
        }

        // Resolve a spoken app name against the Remote's own
        // catalog first: two matches is a clarification, never
        // a guess, and a unique match enables the LAN fallback.
        String appPackage = null;
        if (parsed.kind == VoiceCommandParser.Kind.OPEN_APP) {
            List<String> labels = new ArrayList<>();
            List<String> packages = new ArrayList<>();
            for (AppShortcuts.Entry e : knownApps) {
                if (e.valid() && !packages.contains(e.packageName)) {
                    labels.add(e.label);
                    packages.add(e.packageName);
                }
            }
            for (AppShortcuts.Entry e : shortcutEntries) {
                if (e.valid() && !packages.contains(e.packageName)) {
                    labels.add(e.label);
                    packages.add(e.packageName);
                }
            }
            VoiceActions.AppMatch match =
                    VoiceActions.matchApp(parsed.argument, labels);
            if (match.ambiguous) {
                String reply = "Tem mais de um aplicativo "
                        + "parecido com \u201c"
                        + parsed.argumentDisplay + "\u201d. Fala "
                        + "o nome completo dele, por favor.";
                voiceLastReply = reply;
                voiceTransition(
                        VoiceState.Event.EXECUTION_FAILED_SPEAKING);
                showVoiceChip("\uD83C\uDFA4 \u201c" + parsed.heard
                        + "\u201d", 0);
                speakVoiceReply(reply, generation);
                return;
            }
            if (match.index >= 0) {
                appPackage = packages.get(match.index);
            }
        }
        final String fallbackPayload =
                VoiceActions.existingActionPayload(parsed, appPackage,
                        playlistUrl());
        final String ip = wifiIpAddr(), token = wifiTokenValue();
        new Thread(new Runnable() {
            @Override public void run() {
                WifiChannel.Result r = voiceCmdHttp(ip, token,
                        VoiceActions.voiceCommandPayload(
                                parsed.heard,
                                parsed.kind
                                        == VoiceCommandParser.Kind
                                                .MUSIC_GOOD
                                        ? playlistUrl() : null),
                        2000, 6000);
                VoiceActions.Outcome outcome = VoiceActions.decide(
                        r.code, r.body, r.error);
                final VoiceActions.Reply reply =
                        VoiceActions.parseReply(r.body);
                if (outcome == VoiceActions.Outcome.EXECUTED) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            if (generation != voiceGeneration) return;
                            String understood =
                                    !reply.understood.isEmpty()
                                            ? reply.understood
                                            : parsed.describe();
                            if (!reply.replyText.isEmpty()) {
                                voiceLastReply = reply.replyText;
                                if (voiceRecord != null) {
                                    voiceRecord.reply =
                                            reply.replyText;
                                }
                                voiceTransition(VoiceState.Event
                                        .EXECUTION_DONE_SPEAKING);
                                showVoiceChip("\u2713 " + understood
                                        + " \u00b7 \uD83D\uDD0A "
                                        + reply.replyText, 0);
                                if (reply.spokenReply) {
                                    // Projector queued the reply
                                    // for Remote synthesis (it has
                                    // no TTS): the queue poll picks
                                    // it up and the service listener
                                    // ends SPEAKING. The estimate
                                    // is only a fallback if the
                                    // queue item never arrives.
                                    handler.removeCallbacks(
                                            voiceSpeechEstimateDone);
                                    handler.postDelayed(
                                            voiceSpeechEstimateDone,
                                            VoiceActions
                                                    .speechEstimateMs(
                                                            reply.replyText)
                                                    + 8000L);
                                } else {
                                    speakVoiceReply(reply.replyText,
                                            generation);
                                }
                            } else {
                                finishVoiceRecord("", "");
                                voiceTransition(VoiceState.Event
                                        .EXECUTION_DONE);
                                showVoiceChip("\u2713 Entendi: "
                                        + understood, 4500);
                            }
                        }
                    });
                    return;
                }
                if (outcome == VoiceActions.Outcome.AMBIGUOUS) {
                    // May have executed: never re-execute, and
                    // explain on the phone only (the projector may
                    // still queue its own reply; do not overlap).
                    final String text = VoiceActions
                            .ambiguousTransportReply(parsed);
                    handler.post(new Runnable() {
                        @Override public void run() {
                            if (generation != voiceGeneration) return;
                            voiceLastReply = text;
                            voiceTransition(VoiceState.Event
                                    .EXECUTION_FAILED_SPEAKING);
                            showVoiceChip("\u26A0 " + text, 0);
                            speakVoiceReply(text, generation, true);
                        }
                    });
                    return;
                }
                if (outcome == VoiceActions.Outcome.REJECTED) {
                    // Ambiguous app / scope / rate limit on the
                    // projector: speak its reply, never bypass it
                    // through the fallback action.
                    final String text = !reply.replyText.isEmpty()
                            ? reply.replyText
                            : VoiceActions.executionFailedReply(
                                    parsed);
                    handler.post(new Runnable() {
                        @Override public void run() {
                            if (generation != voiceGeneration) return;
                            voiceLastReply = text;
                            voiceTransition(VoiceState.Event
                                    .EXECUTION_FAILED_SPEAKING);
                            showVoiceChip("\u26A0 " + text, 0);
                            speakVoiceReply(text, generation);
                        }
                    });
                    return;
                }
                // FALLBACK_SAFE: projector definitively did not
                // execute (older build, not recognized there, or
                // unreachable). Run the pre-existing LAN action.
                boolean fallbackOk = false;
                if (fallbackPayload != null) {
                    int repeats = parsed.kind
                            == VoiceCommandParser.Kind.VOLUME_UP
                            || parsed.kind
                                    == VoiceCommandParser.Kind
                                            .VOLUME_DOWN
                            ? parsed.count : 1;
                    fallbackOk = true;
                    for (int i = 0; i < repeats; i++) {
                        WifiChannel.Result fr = voiceCmdHttp(ip,
                                token, fallbackPayload, 2000, 6000);
                        VoiceActions.Reply freply =
                                VoiceActions.parseReply(fr.body);
                        if (!fr.ok()
                                || (freply.hasOk && !freply.ok)) {
                            fallbackOk = false;
                            break;
                        }
                    }
                }
                final boolean ok = fallbackOk;
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (generation != voiceGeneration) return;
                        if (ok) {
                            if (parsed.kind
                                    == VoiceCommandParser.Kind
                                            .VOLUME_SET) {
                                // Declare the percent reading
                                // out loud on the fallback too.
                                String text = "Volume em "
                                        + parsed.percent + "%.";
                                voiceLastReply = text;
                                voiceTransition(VoiceState.Event
                                        .EXECUTION_DONE_SPEAKING);
                                showVoiceChip("\u2713 " + text, 0);
                                speakVoiceReply(text, generation);
                                return;
                            }
                            finishVoiceRecord("", "");
                            voiceTransition(
                                    VoiceState.Event.EXECUTION_DONE);
                            showVoiceChip("\u2713 Entendi: "
                                    + parsed.describe(), 4500);
                            return;
                        }
                        String text;
                        if ("app_not_found".equals(reply.error)
                                && !reply.replyText.isEmpty()) {
                            text = reply.replyText;
                        } else if (parsed.kind
                                == VoiceCommandParser.Kind.MUSIC_GOOD
                                && playlistUrl().isEmpty()) {
                            text = "Entendi M\u00fasicas boas, mas "
                                    + "a playlist ainda n\u00e3o "
                                    + "est\u00e1 configurada no "
                                    + "Remote. Configura uma vez em "
                                    + "Atalhos e depois \u00e9 "
                                    + "s\u00f3 pedir por voz.";
                        } else {
                            text = VoiceActions
                                    .executionFailedReply(parsed);
                        }
                        voiceLastReply = text;
                        voiceTransition(VoiceState.Event
                                .EXECUTION_FAILED_SPEAKING);
                        showVoiceChip("\u26A0 " + text, 0);
                        speakVoiceReply(text, generation);
                    }
                });
            }
        }).start();
    }

    /**
     * Speak a reply through VoiceService's exclusive route:
     * only the phone when it is available (screen open, Remote
     * foreground -- the normal STT case), only the projector
     * otherwise. forcePhone is for the ambiguous-transport
     * explanation, which must not overlap a possible queued
     * projector reply. Caller already moved to SPEAKING.
     */
    private void speakVoiceReply(final String text,
                                 final int generation) {
        speakVoiceReply(text, generation, false);
    }

    private void speakVoiceReply(final String text,
                                 final int generation,
                                 boolean forcePhone) {
        speakVoiceReply(text, generation, forcePhone, null);
    }

    private void speakVoiceReply(final String text,
                                 final int generation,
                                 boolean forcePhone,
                                 final Runnable afterSpeech) {
        // Transcrição na notificação única da voz.
        UnifiedVoice.noteTranscript(voiceLastHeard,
                voiceRecord != null ? voiceRecord.understood : "", text);
        voiceSpeechStartMs = System.currentTimeMillis();
        VoiceService.speak(this, text, forcePhone,
                new VoiceService.SpeakCallback() {
            @Override public void onDone(VoiceSpeech.Route route,
                                         boolean ok,
                                         String error) {
                finishVoiceRecord(text, route.wire);
                if (generation != voiceGeneration) return;
                if (voiceState != VoiceState.State.SPEAKING) return;
                handler.removeCallbacks(voiceSpeechEstimateDone);
                voiceRouteLabel = route.label;
                if (ok) {
                    voiceTransition(VoiceState.Event.SPEECH_DONE);
                    showVoiceChip("\u2713 Falou \u00b7 "
                            + route.label, 2500);
                } else {
                    voiceTransition(VoiceState.Event.SPEECH_FAILED);
                    showVoiceChip(voiceErrorMessage(route, error),
                            8000);
                }
                if (afterSpeech != null) afterSpeech.run();
            }
        });
    }

    private String voiceErrorMessage(VoiceSpeech.Route route,
                                     String error) {
        if ("tts_unavailable".equals(error)
                || "tts_synthesis_failed".equals(error)
                || "tts_format_unsupported".equals(error)) {
            return "A voz do celular não está "
                    + "disponível, então não "
                    + "consigo falar agora (" + error + ").";
        }
        if (route == VoiceSpeech.Route.PROJECTOR) {
            return "Não consegui falar no projetor agora ("
                    + error + "). Confere se ele está ligado "
                    + "e na mesma rede.";
        }
        return "Não consegui falar agora (" + error + ").";
    }

    /**
     * Mark listening/thinking/idle on the projector so its agent
     * state tells the whole story (voice_state contract; speaking
     * is TTS-owned there). Fire-and-forget: a marking failure
     * never blocks or breaks the command itself.
     */
    private void markProjectorVoiceState(final String state,
                                         final long ttlMs) {
        final String ip = wifiIpAddr(), token = wifiTokenValue();
        new Thread(new Runnable() {
            @Override public void run() {
                voiceCmdHttp(ip, token,
                        VoiceActions.voiceStatePayload(state, ttlMs),
                        1200, 2000);
            }
        }).start();
    }

    private void stopProjectorSpeech() {
        // voice_stop stops whichever device is speaking: local
        // playback/synthesis here, playback on the projector.
        VoiceService.stopSpeech(this);
    }

    private WifiChannel.Result voiceCmdHttp(String ip, String token,
                                            String payloadJson,
                                            int connectMs,
                                            int readMs) {
        try {
            return WifiChannel.request(ip, WifiChannel.PORT, token,
                    "POST", "/cmd", new JSONObject(payloadJson),
                    connectMs, readMs);
        } catch (Exception e) {
            WifiChannel.Result r = new WifiChannel.Result();
            r.error = e.getClass().getSimpleName();
            return r;
        }
    }


    // ------------------------------------------ v4.3 app shortcuts

    private void loadShortcuts() {
        SharedPreferences prefs =
                getSharedPreferences("shortcuts", MODE_PRIVATE);
        shortcutEntries.clear();
        knownApps.clear();
        linkEntries.clear();
        linkEntries.addAll(AppShortcuts.decodeLinks(
                prefs.getString("links", "")));
        knownApps.addAll(AppShortcuts.decode(
                prefs.getString("known", "")));
        if (prefs.getBoolean("initialized", false)) {
            shortcutEntries.addAll(AppShortcuts.decode(
                    prefs.getString("items", "")));
        } else {
            shortcutEntries.addAll(AppShortcuts.defaultsFrom(knownApps));
        }
    }

    private void saveShortcuts() {
        getSharedPreferences("shortcuts", MODE_PRIVATE).edit()
                .putBoolean("initialized", true)
                .putString("items", AppShortcuts.encode(shortcutEntries))
                .putString("known", AppShortcuts.encode(knownApps))
                .putString("links", AppShortcuts.encodeLinks(linkEntries))
                .apply();
    }

    private void openShortcut(final AppShortcuts.Entry entry) {
        HidMouseBridge.noteUsageEvent("shortcut_open", entry.packageName);
        if (shortcutStatus != null) {
            shortcutStatus.setText("Abrindo " + entry.label + "\u2026");
        }
        final String ip = wifiIpAddr(), token = wifiTokenValue();
        new Thread(new Runnable() {
            @Override public void run() {
                JSONObject payload = WifiChannel.action("open_app");
                try { payload.put("package", entry.packageName); }
                catch (Exception ignored) {}
                WifiChannel.Result r = WifiChannel.cmd(ip, token, payload);
                JSONObject json = r.json();
                final boolean ok = r.ok() && json.optBoolean("ok", false);
                final String err = json.optString("error",
                        r.error.isEmpty() ? ("HTTP " + r.code) : r.error);
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (shortcutStatus != null) {
                            shortcutStatus.setText(ok
                                    ? entry.label + " aberto no projetor"
                                    : "N\u00e3o abriu " + entry.label
                                            + " (" + err + ")");
                        }
                        if (!ok) toast("N\u00e3o abriu " + entry.label);
                    }
                });
            }
        }).start();
    }

    private String playlistUrl() {
        return AppShortcuts.normalizeYoutubePlaylistUrl(
                getSharedPreferences("shortcuts", MODE_PRIVATE)
                        .getString("playlist_url", ""));
    }

    private void editPlaylistUrl() {
        final EditText input = new EditText(this);
        input.setHint("Cole o link de compartilhar da playlist");
        input.setSingleLine(true);
        input.setText(playlistUrl());
        new AlertDialog.Builder(this)
                .setTitle("\uD83C\uDFB5 M\u00fasicas boas")
                .setMessage("No YouTube do celular: playlist "
                        + "\u201cm\u00fasicas boas\u201d \u2192 Compartilhar "
                        + "\u2192 Copiar link, e cole aqui uma vez. "
                        + "Depois o atalho abre direto no projetor.")
                .setView(input)
                .setPositiveButton("Salvar e abrir",
                        new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        String url = AppShortcuts
                                .normalizeYoutubePlaylistUrl(
                                        input.getText().toString());
                        if (url.isEmpty()) {
                            toast("Link inv\u00e1lido: precisa ser o link "
                                    + "da playlist (com list=)");
                            return;
                        }
                        getSharedPreferences("shortcuts", MODE_PRIVATE)
                                .edit().putString("playlist_url", url)
                                .apply();
                        renderShortcuts();
                        openPlaylist(url);
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void openPlaylist(final String url) {
        HidMouseBridge.noteUsageEvent("shortcut_playlist", "musicas_boas");
        if (shortcutStatus != null) {
            shortcutStatus.setText("Abrindo M\u00fasicas boas\u2026");
        }
        final String ip = wifiIpAddr(), token = wifiTokenValue();
        new Thread(new Runnable() {
            @Override public void run() {
                JSONObject payload =
                        WifiChannel.action("open_youtube_playlist");
                try { payload.put("url", url); } catch (Exception ignored) {}
                WifiChannel.Result r = WifiChannel.cmd(ip, token, payload);
                JSONObject json = r.json();
                final boolean ok = r.ok() && json.optBoolean("ok", false);
                final String err = json.optString("error",
                        r.error.isEmpty() ? ("HTTP " + r.code) : r.error);
                if (!ok) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            if (shortcutStatus != null) {
                                shortcutStatus.setText(
                                        "N\u00e3o abriu a playlist (" + err
                                        + "); atualize o Jarvis do projetor");
                            }
                            toast("N\u00e3o abriu a playlist");
                        }
                    });
                    return;
                }
                // Automacao no projetor: mostra o progresso honesto
                // (abrindo / trocando de perfil / tocando) ate concluir.
                for (int i = 0; i < 45; i++) {
                    try { Thread.sleep(2000L); }
                    catch (InterruptedException e) { return; }
                    WifiChannel.Result st = WifiChannel.request(
                            ip, token, "GET", "/status?lite=1", null);
                    if (!st.ok()) continue;
                    JSONObject sj = st.json();
                    final String msg = sj.optString(
                            "youtube_auto_message", "");
                    final String state = sj.optString(
                            "youtube_auto_state", "");
                    if (!msg.isEmpty()) {
                        handler.post(new Runnable() {
                            @Override public void run() {
                                if (shortcutStatus != null) {
                                    shortcutStatus.setText(msg);
                                }
                            }
                        });
                    }
                    if ("tocando".equals(state)
                            || "erro".equals(state)) return;
                }
            }
        }).start();
    }

    private void openLink(final AppShortcuts.LinkEntry entry) {
        HidMouseBridge.noteUsageEvent("shortcut_link", entry.name);
        if (shortcutStatus != null) {
            shortcutStatus.setText("Abrindo " + entry.name + "\u2026");
        }
        final String ip = wifiIpAddr(), token = wifiTokenValue();
        new Thread(new Runnable() {
            @Override public void run() {
                JSONObject payload = WifiChannel.action("open_link");
                try {
                    payload.put("url", entry.url);
                    payload.put("label", entry.name);
                    payload.put("package", entry.chooser()
                            ? "" : entry.appPackage);
                    payload.put("query", entry.query);
                    payload.put("chooser", entry.chooser());
                } catch (Exception ignored) {}
                WifiChannel.Result r = WifiChannel.cmd(ip, token, payload);
                JSONObject json = r.json();
                final boolean ok = r.ok() && json.optBoolean("ok", false);
                final String err = json.optString("error",
                        r.error.isEmpty() ? ("HTTP " + r.code) : r.error);
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (shortcutStatus != null) {
                            shortcutStatus.setText(ok
                                    ? (entry.chooser()
                                            ? "Escolha o app no projetor"
                                            : entry.name
                                                    + " aberto no projetor")
                                    : "N\u00e3o abriu " + entry.name
                                            + " (" + err + ")");
                        }
                        if (!ok) toast("N\u00e3o abriu " + entry.name);
                    }
                });
            }
        }).start();
    }

    /** Create/edit a custom link shortcut: any name, emoji and link.
     *  Examples: videos da filha, musiquinhas, series, historico. */
    private void editLinkShortcut(final int index) {
        final AppShortcuts.LinkEntry existing =
                index >= 0 && index < linkEntries.size()
                        ? linkEntries.get(index) : null;
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(16), dp(8), dp(16), dp(8));
        final EditText emoji = new EditText(this);
        emoji.setHint("Emoji (ex.: \uD83C\uDFB6 \uD83D\uDC67 \uD83C\uDFAC)");
        emoji.setSingleLine(true);
        if (existing != null) emoji.setText(existing.emoji);
        final EditText name = new EditText(this);
        name.setHint("Nome (ex.: Musiquinhas da filha)");
        name.setSingleLine(true);
        if (existing != null) name.setText(existing.name);
        final EditText url = new EditText(this);
        url.setHint("Link ou deep link (https://\u2026, opcional se tiver app+busca)");
        url.setSingleLine(true);
        if (existing != null) url.setText(existing.url);
        final EditText app = new EditText(this);
        app.setHint("App alvo (ex.: YouCine, Cinegato, YouTube) ou marque Abrir com");
        app.setSingleLine(true);
        if (existing != null && !existing.chooser()) {
            app.setText(existing.appPackage);
        }
        final CheckBox chooser = new CheckBox(this);
        chooser.setText("Perguntar no projetor (Abrir com\u2026)");
        chooser.setChecked(existing != null && existing.chooser());
        final EditText query = new EditText(this);
        query.setHint("Busca no app (ex.: nome da s\u00e9rie)");
        query.setSingleLine(true);
        if (existing != null) query.setText(existing.query);
        form.addView(emoji);
        form.addView(name);
        form.addView(url);
        form.addView(app);
        form.addView(chooser);
        form.addView(query);
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(existing == null
                        ? "Novo atalho de link" : "Editar atalho")
                .setMessage("Qualquer link ou app: v\u00eddeos, playlist, "
                        + "s\u00e9rie, hist\u00f3rico\u2026 "
                        + "Segurar um atalho edita ou remove.")
                .setView(form)
                .setPositiveButton("Salvar",
                        new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        String appText = app.getText().toString().trim();
                        String pkg = chooser.isChecked()
                                ? AppShortcuts.CHOOSER_PACKAGE : appText;
                        for (AppShortcuts.Entry known : knownApps) {
                            if (AppShortcuts.matches(known, appText)
                                    && !appText.isEmpty()) {
                                pkg = known.packageName;
                                break;
                            }
                        }
                        AppShortcuts.LinkEntry entry =
                                new AppShortcuts.LinkEntry(
                                        name.getText().toString(),
                                        emoji.getText().toString(),
                                        url.getText().toString(),
                                        pkg,
                                        query.getText().toString());
                        if (!entry.valid()) {
                            toast("Preencha nome e link v\u00e1lido, ou app+busca");
                            return;
                        }
                        if (existing == null) linkEntries.add(entry);
                        else linkEntries.set(index, entry);
                        saveShortcuts();
                        renderShortcuts();
                        toast(entry.display() + " salvo");
                    }
                })
                .setNegativeButton("Cancelar", null);
        if (existing != null) {
            builder.setNeutralButton("Remover",
                    new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) {
                    linkEntries.remove(index);
                    saveShortcuts();
                    renderShortcuts();
                    toast(existing.name + " removido");
                }
            });
        }
        builder.show();
    }

    private void fetchKnownApps() {
        if (shortcutsFetchInFlight) return;
        shortcutsFetchInFlight = true;
        if (shortcutStatus != null) {
            shortcutStatus.setText("Buscando apps do projetor\u2026");
        }
        final String ip = wifiIpAddr(), token = wifiTokenValue();
        new Thread(new Runnable() {
            @Override public void run() {
                // Dedicated lite catalog first. The old route read the
                // full /status (projector + bluetooth + catalog), which
                // on the HY320 can exceed the phone read timeout and
                // leave Editar with an empty list.
                WifiChannel.Result r = WifiChannel.request(
                        ip, token, "GET", "/apps?lite=1", null, 20000);
                List<AppShortcuts.Entry> found = parseCatalog(r.json());
                if (found.isEmpty()) {
                    WifiChannel.Result fallback = WifiChannel.request(
                            ip, token, "GET", "/status", null, 30000);
                    List<AppShortcuts.Entry> alt =
                            parseCatalog(fallback.json());
                    if (!alt.isEmpty()) { r = fallback; found = alt; }
                    else if (!fallback.ok()) r = fallback;
                }
                final WifiChannel.Result result = r;
                final List<AppShortcuts.Entry> catalog = found;
                final boolean ok = result.ok() && !catalog.isEmpty();
                handler.post(new Runnable() {
                    @Override public void run() {
                        shortcutsFetchInFlight = false;
                        if (ok) {
                            boolean firstCatalog = knownApps.isEmpty()
                                    && !getSharedPreferences("shortcuts",
                                            MODE_PRIVATE)
                                            .getBoolean("initialized", false);
                            knownApps.clear();
                            knownApps.addAll(catalog);
                            if (firstCatalog) {
                                shortcutEntries.clear();
                                shortcutEntries.addAll(
                                        AppShortcuts.defaultsFrom(knownApps));
                            }
                            saveShortcuts();
                            if (shortcutStatus != null) {
                                shortcutStatus.setText(knownApps.size()
                                        + " apps no projetor \u00b7 toque abre"
                                        + " \u00b7 Editar escolhe");
                            }
                        } else if (shortcutStatus != null) {
                            String detail = !result.error.isEmpty()
                                    ? result.error
                                    : result.ok()
                                            ? "cat\u00e1logo vazio"
                                            : "HTTP " + result.code;
                            shortcutStatus.setText(
                                    "N\u00e3o busquei os apps (" + detail
                                    + "); toque em Atualizar");
                        }
                        renderShortcuts();
                    }
                });
            }
        }).start();
    }

    private static List<AppShortcuts.Entry> parseCatalog(JSONObject json) {
        List<AppShortcuts.Entry> found = new ArrayList<>();
        if (json == null) return found;
        JSONArray apps = json.optJSONArray("apps");
        if (apps != null) {
            for (int i = 0; i < apps.length(); i++) {
                JSONObject app = apps.optJSONObject(i);
                if (app == null) continue;
                AppShortcuts.Entry e = new AppShortcuts.Entry(
                        app.optString("label", ""),
                        app.optString("package", ""));
                if (e.valid()
                        && !AppShortcuts.contains(found, e.packageName)) {
                    found.add(e);
                }
            }
        }
        if (!found.isEmpty()) return found;
        JSONArray labels = json.optJSONArray("app_labels");
        JSONArray packages = json.optJSONArray("app_packages");
        if (labels != null && packages != null) {
            int n = Math.min(labels.length(), packages.length());
            for (int i = 0; i < n; i++) {
                AppShortcuts.Entry e = new AppShortcuts.Entry(
                        labels.optString(i, ""),
                        packages.optString(i, ""));
                if (e.valid()
                        && !AppShortcuts.contains(found, e.packageName)) {
                    found.add(e);
                }
            }
        }
        return found;
    }

    private void renderShortcuts() {
        if (shortcutContent == null) return;
        shortcutContent.removeAllViews();
        if (shortcutEditButton != null) {
            shortcutEditButton.setText(editingShortcuts
                    ? "\u2713 Pronto" : "\u270e Editar");
        }
        if (!editingShortcuts) {
            final String playlist = playlistUrl();
            Button music = button(playlist.isEmpty()
                    ? "\uD83C\uDFB5 M\u00fasicas boas (colar link)"
                    : "\uD83C\uDFB5 M\u00fasicas boas",
                    new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (playlist.isEmpty()) editPlaylistUrl();
                    else openPlaylist(playlist);
                }
            });
            music.setSingleLine(true);
            music.setMinHeight(dp(56));
            music.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    editPlaylistUrl();
                    return true;
                }
            });
            shortcutContent.addView(music);
            LinearLayout linkRow = null;
            for (int i = 0; i < linkEntries.size(); i++) {
                if (i % 2 == 0) {
                    linkRow = new LinearLayout(this);
                    linkRow.setOrientation(LinearLayout.HORIZONTAL);
                    shortcutContent.addView(linkRow);
                }
                final int index = i;
                final AppShortcuts.LinkEntry entry = linkEntries.get(i);
                Button b = button(entry.display(),
                        new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        openLink(entry);
                    }
                });
                b.setSingleLine(true);
                b.setMinHeight(dp(52));
                b.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override public boolean onLongClick(View v) {
                        editLinkShortcut(index);
                        return true;
                    }
                });
                linkRow.addView(b, weight());
            }
            if (linkEntries.size() % 2 == 1 && linkRow != null) {
                linkRow.addView(spacer(), weight());
            }
            Button addLink = button(
                    "\u2795 Novo atalho de link",
                    new View.OnClickListener() {
                @Override public void onClick(View v) {
                    editLinkShortcut(-1);
                }
            });
            addLink.setSingleLine(true);
            addLink.setMinHeight(dp(52));
            shortcutContent.addView(addLink);
            if (shortcutEntries.isEmpty()) {
                shortcutContent.addView(label(
                        "Nenhum atalho. Toque em Editar e marque os apps.",
                        15, HUD_MUTED));
                return;
            }
            LinearLayout row = null;
            for (int i = 0; i < shortcutEntries.size(); i++) {
                if (i % 2 == 0) {
                    row = new LinearLayout(this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    shortcutContent.addView(row);
                }
                final AppShortcuts.Entry entry = shortcutEntries.get(i);
                Button b = button(entry.label, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        openShortcut(entry);
                    }
                });
                b.setSingleLine(true);
                b.setMinHeight(dp(52));
                b.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override public boolean onLongClick(View v) {
                        AppShortcuts.toggle(shortcutEntries, entry);
                        saveShortcuts();
                        renderShortcuts();
                        toast(entry.label + " removido dos atalhos");
                        return true;
                    }
                });
                row.addView(b, weight());
            }
            if (shortcutEntries.size() % 2 == 1 && row != null) {
                row.addView(spacer(), weight());
            }
            return;
        }
        final EditText search = new EditText(this);
        search.setHint("Buscar app do projetor");
        search.setTextColor(HUD_INK);
        search.setHintTextColor(HUD_DIM);
        search.setSingleLine(true);
        search.setBackground(rounded(HUD_PANEL,
                HUD_LINE, 14));
        search.setPadding(dp(14), dp(10), dp(14), dp(10));
        shortcutContent.addView(search);
        final LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        shortcutContent.addView(list);
        renderShortcutEditList(list, "");
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s,
                    int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s,
                    int start, int before, int count) {
                renderShortcutEditList(list, s.toString());
            }
            @Override public void afterTextChanged(Editable s) {}
        });
    }

    private void renderShortcutEditList(LinearLayout list, String filter) {
        list.removeAllViews();
        final String needle = filter == null ? "" : filter;
        int shown = 0;
        for (final AppShortcuts.Entry entry : knownApps) {
            if (!AppShortcuts.matches(entry, needle)) continue;
            boolean chosen = AppShortcuts.contains(
                    shortcutEntries, entry.packageName);
            Button b = button((chosen ? "\u2605 " : "\u2606 ")
                    + entry.label, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    boolean added = AppShortcuts.toggle(
                            shortcutEntries, entry);
                    saveShortcuts();
                    renderShortcutEditList(list, needle);
                    if (shortcutStatus != null) {
                        shortcutStatus.setText(entry.label + (added
                                ? " virou atalho" : " saiu dos atalhos"));
                    }
                }
            });
            b.setSingleLine(true);
            b.setMinHeight(dp(48));
            b.setGravity(Gravity.CENTER_VERTICAL | Gravity.LEFT);
            list.addView(b);
            shown++;
        }
        if (shown == 0) {
            list.addView(label(knownApps.isEmpty()
                    ? "Lista vazia: toque em Atualizar com o projetor ligado."
                    : "Nenhum app com esse nome.",
                    15, HUD_MUTED));
        }
    }

    @Override public void onBackPressed() {
        if (tutorialVisible()) { closeTutorial(true); return; }
        if (settingsOpen) { showSettings(false); return; }
        if (shortcutsOpen) { showShortcuts(false); return; }
        super.onBackPressed();
    }

    private void showShortcuts(boolean open) {
        shortcutsOpen = open;
        if (remotePage != null) remotePage.setVisibility(
                open ? View.GONE : View.VISIBLE);
        if (shortcutsPage != null) shortcutsPage.setVisibility(
                open ? View.VISIBLE : View.GONE);
        if (open) {
            if (settingsScroll != null) {
                settingsScroll.setVisibility(View.GONE);
            }
            settingsOpen = false;
            // Atalhos abre tambem a box do projetor.
            wifiCmd(WifiChannel.action("hud_show"));
            tutorialOnAction(Tutorial.Action.SHORTCUTS);
            renderShortcuts();
            if (knownApps.isEmpty()) fetchKnownApps();
        } else {
            wifiCmd(WifiChannel.action("hud_hide"));
        }
    }

    private void showSettings(boolean open) {
        settingsOpen = open;
        if (remotePage != null) remotePage.setVisibility(
                open ? View.GONE : View.VISIBLE);
        if (settingsScroll != null) settingsScroll.setVisibility(
                open ? View.VISIBLE : View.GONE);
        else if (settingsPage != null) settingsPage.setVisibility(
                open ? View.VISIBLE : View.GONE);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable rounded(int fill, int stroke, int radiusDp) {
        // HUD: raio de 2px em tudo (botão, campo, chip e painel).
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(2));
        if (stroke != 0) g.setStroke(dp(1), stroke);
        return g;
    }

    private StateListDrawable buttonBg(int fill, int pressed) {
        StateListDrawable st = new StateListDrawable();
        st.addState(new int[]{android.R.attr.state_pressed},
                rounded(pressed, HUD_MINT, 2));
        st.addState(new int[]{},
                rounded(fill, HUD_LINE, 2));
        return st;
    }

    // ------------------------------------------------------------- UI

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{HUD_BG, HUD_VOID});
        root.setBackground(bg);
        root.setPadding(dp(14), dp(12), dp(14), dp(14));
        remotePage = new LinearLayout(this);
        remotePage.setOrientation(LinearLayout.VERTICAL);
        root.addView(remotePage);
        settingsPage = new LinearLayout(this);
        settingsPage.setOrientation(LinearLayout.VERTICAL);
        settingsScroll = new ScrollView(this);
        settingsScroll.addView(settingsPage);
        settingsScroll.setVisibility(View.GONE);
        root.addView(settingsScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // v3.1 header: conectar canto superior esquerdo, status no
        // meio, 3 pontos (configuracoes) canto superior direito.
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        // Fechar a pagina de controle e voltar a Home do Mobile
        // (pedido do Comandante, 31/12/2026): a esquerda do
        // Reconectar, mesma altura das outras celulas.
        Button closeButton = button("\u2715", new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        closeButton.setTextSize(20);
        closeButton.setSingleLine(true);
        closeButton.setPadding(0, 0, 0, 0);
        closeButton.setContentDescription(
                "Fechar controle e voltar ao Jarvis Mobile");
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                0, dp(56), 0.55f);
        closeLp.setMargins(dp(4), dp(4), dp(4), dp(4));
        header.addView(closeButton, closeLp);
        primaryButton = button("\uD83D\uDD35 Bluetooth", new View.OnClickListener() {
            @Override public void onClick(View v) { primaryAction(); }
        });
        // v4.3 header: three cells, same height, one line each.
        primaryButton.setTextSize(15);
        primaryButton.setSingleLine(true);
        primaryButton.setPadding(dp(4), 0, dp(4), 0);
        LinearLayout.LayoutParams primaryLp = new LinearLayout.LayoutParams(
                0, dp(56), 1.15f);
        primaryLp.setMargins(dp(4), dp(4), dp(4), dp(4));
        header.addView(primaryButton, primaryLp);
        statusView = label("\u25CF desconectado", 13, HUD_MINT);
        statusView.setGravity(Gravity.CENTER);
        statusView.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        statusView.setSingleLine(true);
        statusView.setPadding(dp(6), 0, dp(6), 0);
        statusView.setBackground(rounded(HUD_PANEL_HIGH,
                HUD_LINE, 20));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                0, dp(56), 1.55f);
        statusLp.setMargins(dp(4), dp(4), dp(4), dp(4));
        header.addView(statusView, statusLp);
        Button settingsBtn = button("\u22EE", new View.OnClickListener() {
            @Override public void onClick(View v) {
                showSettings(true);
            }
        });
        settingsBtn.setTextSize(24);
        settingsBtn.setSingleLine(true);
        settingsBtn.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams settingsLp = new LinearLayout.LayoutParams(
                0, dp(56), 0.55f);
        settingsLp.setMargins(dp(4), dp(4), dp(4), dp(4));
        settingsButton = settingsBtn;
        settingsBtn.setContentDescription("Configurações e ajuda");
        header.addView(settingsBtn, settingsLp);
        remotePage.addView(header);
        updateBanner = bigButton("", new View.OnClickListener() {
            @Override public void onClick(View v) { startRemoteUpdate(); }
        });
        updateBanner.setVisibility(View.GONE);
        remotePage.addView(updateBanner);
        remotePage.addView(buildRemotePanel());
        // Pagina separada de configuracoes: controle nao aparece.
        LinearLayout setHeader = new LinearLayout(this);
        setHeader.setOrientation(LinearLayout.HORIZONTAL);
        setHeader.setGravity(Gravity.CENTER_VERTICAL);
        Button backBtn = button("\u2190 Controle", new View.OnClickListener() {
            @Override public void onClick(View v) { showSettings(false); }
        });
        setHeader.addView(backBtn, weight());
        TextView setTitle = label("Configura\u00E7\u00F5es", 22,
                HUD_MINT);
        setTitle.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        setTitle.setGravity(Gravity.CENTER);
        setHeader.addView(setTitle, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f));
        setHeader.addView(spacer(), weight());
        settingsPage.addView(setHeader);
        statsView = label("", 13, HUD_MUTED);
        diagView = label("", 12, HUD_RED);
        settingsPanel = new LinearLayout(this);
        settingsPanel.setOrientation(LinearLayout.VERTICAL);
        settingsPage.addView(settingsPanel);
        // Grupos: Atualizacao / Laser / Conexao visiveis;
        // Avancado escondido atras de um toque.
        final LinearLayout laserPanel = new LinearLayout(this);
        laserPanel.setOrientation(LinearLayout.VERTICAL);
        final LinearLayout connPanel = new LinearLayout(this);
        connPanel.setOrientation(LinearLayout.VERTICAL);
        final LinearLayout advPanel = new LinearLayout(this);
        advPanel.setOrientation(LinearLayout.VERTICAL);
        advPanel.setVisibility(View.GONE);

        // v5.0 Ajuda: tutorial interativo acessivel sempre.
        settingsPanel.addView(label("Ajuda", 16,
                HUD_MINT));
        tutorialSettingsButton = bigButton("\u25B6 Tutorial interativo",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                showSettings(false);
                startTutorial(false);
            }
        });
        settingsPanel.addView(tutorialSettingsButton);
        settingsPanel.addView(button(
                "\u21BA Repetir tutorial do início",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                showSettings(false);
                startTutorial(true);
            }
        }));
        settingsPanel.addView(label(
                "Guia passo a passo para quem está começando: "
                + "ligar, YouTube, volume, atalhos, laser, Home, "
                + "problemas comuns e segurança. Pode pular "
                + "qualquer passo.",
                13, HUD_MUTED));
        settingsPanel.addView(label(
                "\uD83C\uDFA4 Voz: no controle, toque em Voz e fala "
                + "um comando: voltar, home, volume mais/menos, "
                + "mudo, pausar, retomar, abre o YouTube, "
                + "m\u00fasicas boas, transmitir tela, ou "
                + "\u201cdiga \u2026\u201d para o Jarvis falar. "
                + "O microfone s\u00f3 liga nesse toque.",
                13, HUD_MUTED));
        updateTutorialSettingsLabel();
        // v5.5 Voz do Jarvis: brain pairing (token only on this
        // phone) + local conversation history.
        settingsPanel.addView(label("Voz do Jarvis", 16,
                HUD_MINT));
        voiceAgentStatusView = label("", 13,
                HUD_MUTED);
        settingsPanel.addView(voiceAgentStatusView);
        settingsPanel.addView(bigButton(
                "\uD83E\uDDE0 Conectar voz (entrar uma vez)",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                showVoiceAgentPairDialog();
            }
        }));
        settingsPanel.addView(label(
                "Comando conhecido executa na hora, sem rede. "
                + "Fala livre (pergunta, conversa) vai ao cérebro "
                + "do Jarvis e a resposta é falada. A sessão fica "
                + "só neste celular, nunca no projetor.",
                13, HUD_MUTED));
        voiceHistoryStatusView = label("", 13,
                HUD_MUTED);
        settingsPanel.addView(voiceHistoryStatusView);
        settingsPanel.addView(bigButton(
                "\uD83D\uDCAC Histórico de voz",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                showVoiceHistoryDialog();
            }
        }));
        settingsPanel.addView(button(
                "Exportar histórico (compartilhar)",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                exportVoiceHistory();
            }
        }));
        settingsPanel.addView(button(
                "Apagar histórico de voz",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                confirmClearVoiceHistory();
            }
        }));
        settingsPanel.addView(button(
                "Ligar/desligar histórico de voz",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                toggleVoiceHistory();
            }
        }));
        refreshVoiceSettingsLabels();
        settingsPanel.addView(label("Atualização",
                16, HUD_MINT));
        updateView = label("Jarvis Mobile build " + ownVersionCode()
                + " · um toque instala a versão nova.",
                13, HUD_MUTED);
        settingsPanel.addView(updateView);
        updateButton = bigButton("Verificar atualização",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (updateOffer != null
                        && com.thedrack.jarvismobile.MobileUpdateLogic
                                .INSTANCE.isNewer(updateOffer,
                                        ownVersionCode())) {
                    startRemoteUpdate();
                } else {
                    checkRemoteUpdate(true);
                }
            }
        });
        settingsPanel.addView(updateButton);

        settingsPanel.addView(laserPanel);
        laserPanel.addView(label("Laser", 16,
                HUD_MINT));
        laserPanel.addView(label(
                "Toque em Laser: liga/desliga · Segurar: modo fino",
                13, HUD_MUTED));
        cornerButton = button("Definir posicao base do laser (uma vez)",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                startSensorByUser();
                if (defineLaserBase()) {
                    toast("Posicao base definida: esta pose e o centro");
                } else {
                    toast("Sensor ligando; mexa o celular e toque de novo");
                }
            }
        });
        laserPanel.addView(cornerButton);
        settingsPanel.addView(connPanel);
        connPanel.addView(label("Conexão", 16,
                HUD_MINT));
        connPanel.addView(bigButton("Re-parear com o projetor", new View.OnClickListener() {
            @Override public void onClick(View v) { repairViaWifi(); }
        }));
        advPanel.addView(button("Registrar HID", new View.OnClickListener() {
            @Override public void onClick(View v) { ensurePermissionsThenStart(); }
        }));

        // v1.6 dual channel: Wi-Fi panel. Bluetooth carries the
        // pointer; Wi-Fi coordinates pairing/diagnostics with the
        // projector Jarvis so setup problems fix themselves.
        advPanel.addView(label("Wi-Fi do projetor", 14,
                HUD_MINT));
        SharedPreferences wifiPrefs = getSharedPreferences("wifi", MODE_PRIVATE);
        wifiIpView = new EditText(this);
        wifiIpView.setText(wifiPrefs.getString("ip", "192.168.0.6"));
        wifiIpView.setHint("IP do projetor");
        wifiIpView.setTextColor(HUD_INK);
        wifiIpView.setHintTextColor(HUD_DIM);
        wifiIpView.setSingleLine(true);
        advPanel.addView(wifiIpView);
        wifiTokenView = new EditText(this);
        wifiTokenView.setText(wifiPrefs.getString("token", ""));
        wifiTokenView.setHint("Token (só manual/avançado; o normal é o QR Code)");
        wifiTokenView.setTextColor(HUD_INK);
        wifiTokenView.setHintTextColor(HUD_DIM);
        wifiTokenView.setSingleLine(true);
        wifiTokenView.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        advPanel.addView(wifiTokenView);
        wifiView = label("Wi-Fi: não testado nesta sessão", 13,
                HUD_MUTED);
        advPanel.addView(wifiView);
        bondView = label("Pareamento dos dois lados: toque em TESTAR WI-FI",
                13, HUD_AMBER);
        advPanel.addView(bondView);
        advPanel.addView(label(
                "HY320mini sumiu? Re-parear resolve os dois lados.",
                12, HUD_DIM));
        connPanel.addView(bigButton("Testar Wi-Fi", new View.OnClickListener() {
            @Override public void onClick(View v) { testWifi(); }
        }));
        connPanel.addView(bigButton("📷 Ler QR Code do projetor",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                showConnectHelp(true);
                startQrScan();
            }
        }));
        connPanel.addView(label(
                "Trocar de projetor ou reconectar: no projetor, "
                + "Home → 📷 Conectar celular; deixe o QR grande "
                + "na tela e toque em Ler QR Code aqui.",
                13, HUD_MUTED));
        connPanel.addView(bigButton("Procurar projetor na rede",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                ensureProjectorReachable(true);
            }
        }));
        advPanel.addView(button("Enviar diagnóstico", new View.OnClickListener() {
            @Override public void onClick(View v) { sendDiagnostic(); }
        }));
        advPanel.addView(button("Ficar visível para parear", new View.OnClickListener() {
            @Override public void onClick(View v) {
                bluetoothStartedByUser = true;
                try {
                    Intent discoverable = new Intent(
                            BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
                    discoverable.putExtra(
                            BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300);
                    startActivity(discoverable);
                } catch (Throwable e) {
                    toast("Visibilidade indisponível: "
                            + e.getClass().getSimpleName());
                }
            }
        }));
        advPanel.addView(button("Limpar estado HID", new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    bridgeTouched = true;
                    pendingConnect = false;
                    HidMouseBridge.reset();
                    getSharedPreferences("diag", MODE_PRIVATE)
                            .edit().clear().apply();
                    if (diagView != null) diagView.setText("");
                } catch (Throwable t) {
                    toast(Diag.summarize("limpar estado", t));
                }
            }
        }));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(button("\uD83D\uDDB1 Direito", new View.OnClickListener() {
            @Override public void onClick(View v) { remoteClick(2); }
        }), weight());
        row.addView(button("Centrar ponteiro", new View.OnClickListener() {
            @Override public void onClick(View v) { centerPointer(); }
        }), weight());
        laserPanel.addView(row);

        sensLabel = label("", 14, HUD_INK);
        laserPanel.addView(sensLabel);
        sensBar = new SeekBar(this);
        sensBar.setMax(50); // 10..60 degrees across the screen
        sensBar.setProgress(14); // 24 graus: alcança bordas sem girar demais
        sensBar.setOnSeekBarChangeListener(simpleListener());
        laserPanel.addView(sensBar);

        smoothLabel = label("", 14, HUD_INK);
        laserPanel.addView(smoothLabel);
        smoothBar = new SeekBar(this);
        smoothBar.setMax(90);
        smoothBar.setProgress(35); // menos delay, filtro adaptativo segura jitter
        smoothBar.setOnSeekBarChangeListener(simpleListener());
        laserPanel.addView(smoothBar);
        updateSliderLabels();

        LinearLayout invRow = new LinearLayout(this);
        invRow.setOrientation(LinearLayout.HORIZONTAL);
        final Button invXBtn = button("Inverter X", null);
        invXBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                invX *= -1;
                invXBtn.setText("Inverter X (" + (invX < 0 ? "ligado" : "desligado") + ")");
            }
        });
        final Button invYBtn = button("Inverter Y", null);
        invYBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                invY *= -1;
                invYBtn.setText("Inverter Y (" + (invY < 0 ? "ligado" : "desligado") + ")");
            }
        });
        invRow.addView(invXBtn, weight());
        invRow.addView(invYBtn, weight());
        advPanel.addView(invRow);
        final Button postureBtn = button(postureLying
                ? "Postura: deitado" : "Postura: sentado", null);
        postureBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                postureLying = !postureLying;
                postureBtn.setText(postureLying
                        ? "Postura: deitado" : "Postura: sentado");
                saveCorners();
                toast("Postura " + (postureLying ? "deitado" : "sentado")
                        + "; recalibre os cantos nessa postura");
            }
        });
        advPanel.addView(postureBtn);

        advPanel.addView(label("Sensor: " + sensorName,
                12, HUD_DIM));
        advPanel.addView(statsView);
        advPanel.addView(diagView);
        final Button advToggle = button("Avançado \u25B8", null);
        advToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = advPanel.getVisibility() != View.VISIBLE;
                advPanel.setVisibility(show ? View.VISIBLE : View.GONE);
                advToggle.setText(show ? "Avançado \u25BE" : "Avançado \u25B8");
            }
        });
        settingsPanel.addView(advToggle);
        settingsPanel.addView(advPanel);

        loadShortcuts();
        // Pagina separada de Atalhos, igual Configuracoes: o
        // controle nao aparece atras.
        shortcutsPage = new LinearLayout(this);
        shortcutsPage.setOrientation(LinearLayout.VERTICAL);
        shortcutsPage.setVisibility(View.GONE);
        LinearLayout scHeader = new LinearLayout(this);
        scHeader.setOrientation(LinearLayout.HORIZONTAL);
        scHeader.setGravity(Gravity.CENTER_VERTICAL);
        Button scBack = button("\u2190 Controle",
                new View.OnClickListener() {
            @Override public void onClick(View v) { showShortcuts(false); }
        });
        scBack.setSingleLine(true);
        scHeader.addView(scBack, weight());
        TextView scTitle = label("Atalhos", 22, HUD_MINT);
        scTitle.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        scTitle.setGravity(Gravity.CENTER);
        scTitle.setSingleLine(true);
        scHeader.addView(scTitle, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f));
        scHeader.addView(spacer(), weight());
        shortcutsPage.addView(scHeader);
        shortcutsPage.addView(shortcutsPanel,
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(shortcutsPage, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        // v5.0: overlay do tutorial por cima da UI real, sem
        // bloquear os botoes (so o cartao recebe toques).
        FrameLayout outer = new FrameLayout(this);
        outer.addView(root, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        outer.addView(buildConnectHelpOverlay(),
                new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT));
        outer.addView(buildTutorialOverlay(),
                new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT));
        return outer;
    }

    // v3.1 controle portrait, layout pedido pelo Comandante.
    // De cima para baixo: D-pad quadrado + volume a direita,
    // Home/Voltar, barra do teclado, touchpad quadrado com barra
    // de scroll vertical a direita, cliques esquerdo/direito.
    private View buildRemotePanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);

        // D-pad quadrado + volumes simples a direita dele.
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout dpad = new LinearLayout(this);
        dpad.setOrientation(LinearLayout.VERTICAL);
        LinearLayout d1 = new LinearLayout(this);
        // Cantos do D-pad (pedido do Comandante, 29/12/2026):
        // superior esquerdo Power (com confirmacao), superior
        // direito inativar/ativar tela (blank reversivel).
        d1.addView(cornerPowerBtn(), weight());
        d1.addView(remoteBtn("\u25B2", "up", HidMouseBridge.KEY_UP, false), weight());
        d1.addView(cornerScreenBtn(), weight());
        dpad.addView(d1);
        LinearLayout d2 = new LinearLayout(this);
        d2.addView(remoteBtn("\u25C0", "left", HidMouseBridge.KEY_LEFT, false), weight());
        Button ok = remoteBtn("OK", "ok", HidMouseBridge.KEY_ENTER, false);
        okButton = ok;
        ok.setTextSize(24);
        d2.addView(ok, weight());
        d2.addView(remoteBtn("\u25B6", "right", HidMouseBridge.KEY_RIGHT, false), weight());
        dpad.addView(d2);
        LinearLayout d3 = new LinearLayout(this);
        // Inferior esquerdo video anterior, inferior direito
        // video seguinte (forward): midia HID, fallback Wi-Fi.
        Button prevBtn = remoteBtn("\u23EE", "prev",
                HidMouseBridge.CONSUMER_MEDIA_PREV, true);
        prevBtn.setContentDescription("V\u00eddeo anterior");
        d3.addView(prevBtn, weight());
        d3.addView(remoteBtn("\u25BC", "down", HidMouseBridge.KEY_DOWN, false), weight());
        Button nextBtn = remoteBtn("\u23ED", "next",
                HidMouseBridge.CONSUMER_MEDIA_NEXT, true);
        nextBtn.setContentDescription("V\u00eddeo seguinte");
        d3.addView(nextBtn, weight());
        dpad.addView(d3);
        top.addView(dpad, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 3f));
        LinearLayout vol = new LinearLayout(this);
        volPanel = vol;
        vol.setOrientation(LinearLayout.VERTICAL);
        vol.addView(remoteBtn("\uD83D\uDD0A +", "vol_up", HidMouseBridge.CONSUMER_VOL_UP, true));
        vol.addView(remoteBtn("\uD83D\uDD09 \u2212", "vol_down", HidMouseBridge.CONSUMER_VOL_DOWN, true));
        vol.addView(remoteBtn("\u23EF", "play_pause", HidMouseBridge.CONSUMER_PLAY_PAUSE, true));
        top.addView(vol, weight());
        panel.addView(top);

        // Home e Voltar.
        LinearLayout hv = new LinearLayout(this);
        hv.setOrientation(LinearLayout.HORIZONTAL);
        homeButton = remoteBtn("\u2302 Home", "home",
                HidMouseBridge.CONSUMER_AC_HOME, true);
        hv.addView(homeButton, weight());
        // Ponto vermelho estilo laser: clique liga/desliga a
        // mira na base fixa; segurar = modo fino lento detalhado.
        // A posicao base e definida uma vez (Configuracoes, ou no
        // primeiro uso) e nunca recalibra ao ligar/desligar.
        pointButton = button("Laser", null);
        pointButton.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    redDownMs = System.currentTimeMillis();
                    handler.postDelayed(fineHoldRunnable, 320);
                } else if (e.getAction() == MotionEvent.ACTION_UP
                        || e.getAction() == MotionEvent.ACTION_CANCEL) {
                    handler.removeCallbacks(fineHoldRunnable);
                    if (fineHeld) {
                        exitFineMode();
                    } else if (e.getAction() == MotionEvent.ACTION_UP
                            && System.currentTimeMillis() - redDownMs < 320) {
                        toggleLaser(); // clique: liga/desliga a mira
                    }
                }
                return true;
            }
        });
        pointButton.setContentDescription(
                "Laser: toque liga/desliga a mira, segurar é modo fino");
        pointButton.setMinHeight(dp(50));
        updateLaserButton();
        hv.addView(pointButton, weight());
        hv.addView(remoteBtn("\u21A9 Voltar", "back", HidMouseBridge.CONSUMER_AC_BACK, true), weight());
        panel.addView(hv);

        // Barra retangular abrir/fechar teclado.
        final LinearLayout keyboardPanel = new LinearLayout(this);
        keyboardPanel.setOrientation(LinearLayout.VERTICAL);
        keyboardPanel.setVisibility(View.GONE);
        final EditText typeView = new EditText(this);
        typeView.setHint("Digite para o projetor");
        typeView.setTextColor(HUD_INK);
        typeView.setHintTextColor(HUD_DIM);
        typeView.setTextSize(18);
        typeView.setPadding(dp(14), dp(12), dp(14), dp(12));
        typeView.setBackground(rounded(HUD_PANEL,
                HUD_LINE, 14));
        keyboardPanel.addView(typeView);
        LinearLayout kbRow = new LinearLayout(this);
        kbRow.addView(button("\u27A4 Enviar", new View.OnClickListener() {
            @Override public void onClick(View v) {
                remoteText(typeView.getText().toString());
                typeView.setText("");
            }
        }), weight());
        kbRow.addView(button("\u232B Apagar", new View.OnClickListener() {
            @Override public void onClick(View v) {
                remoteKey("backspace", 0x2A, false);
                typeView.setText("");
            }
        }), weight());
        kbRow.addView(button("\u21B5 Enter", new View.OnClickListener() {
            @Override public void onClick(View v) {
                String typed = typeView.getText().toString();
                if (!typed.isEmpty()) remoteText(typed);
                remoteKey("ok", HidMouseBridge.KEY_ENTER, false);
                typeView.setText("");
            }
        }), weight());
        keyboardPanel.addView(kbRow);
        keyboardPanel.setBackground(rounded(HUD_SURFACE,
                HUD_LINE, 18));
        keyboardPanel.setPadding(dp(8), dp(8), dp(8), dp(8));

        // v4.3 shortcuts panel: tap opens the app on the projector,
        // Editar chooses from the projector catalog, long-press on a
        // shortcut removes it. Choices persist on the phone.
        shortcutsPanel = new LinearLayout(this);
        shortcutsPanel.setOrientation(LinearLayout.VERTICAL);
        shortcutsPanel.setBackground(rounded(HUD_SURFACE,
                HUD_MINT, 18));
        shortcutsPanel.setPadding(dp(8), dp(6), dp(8), dp(8));
        LinearLayout shortcutHeader = new LinearLayout(this);
        shortcutHeader.setOrientation(LinearLayout.HORIZONTAL);
        TextView shortcutTitle = label("\u26a1 Atalhos", 18,
                HUD_MINT);
        shortcutTitle.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        shortcutHeader.addView(shortcutTitle, weight());
        shortcutEditButton = button("\u270e Editar",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                editingShortcuts = !editingShortcuts;
                if (editingShortcuts) fetchKnownApps();
                renderShortcuts();
            }
        });
        shortcutEditButton.setSingleLine(true);
        shortcutEditButton.setMinHeight(dp(44));
        shortcutHeader.addView(shortcutEditButton, weight());
        Button shortcutRefresh = button("\u21bb Atualizar",
                new View.OnClickListener() {
            @Override public void onClick(View v) { fetchKnownApps(); }
        });
        shortcutRefresh.setSingleLine(true);
        shortcutRefresh.setMinHeight(dp(44));
        shortcutHeader.addView(shortcutRefresh, weight());
        shortcutsPanel.addView(shortcutHeader);
        shortcutStatus = label("Toque abre no projetor \u00b7 segurar remove",
                13, HUD_MINT);
        shortcutStatus.setSingleLine(true);
        shortcutsPanel.addView(shortcutStatus);
        // Mini D-pad para navegar a box do projetor sem fechar os
        // Atalhos; os botoes de apps ficam logo abaixo.
        LinearLayout boxPad = new LinearLayout(this);
        boxPad.setOrientation(LinearLayout.HORIZONTAL);
        boxPad.addView(remoteBtn("\u25C0", "left",
                HidMouseBridge.KEY_LEFT, false), weight());
        boxPad.addView(remoteBtn("\u25B2", "up",
                HidMouseBridge.KEY_UP, false), weight());
        Button boxOk = remoteBtn("OK", "ok",
                HidMouseBridge.KEY_ENTER, false);
        boxOk.setTextSize(17);
        boxPad.addView(boxOk, weight());
        boxPad.addView(remoteBtn("\u25BC", "down",
                HidMouseBridge.KEY_DOWN, false), weight());
        boxPad.addView(remoteBtn("\u25B6", "right",
                HidMouseBridge.KEY_RIGHT, false), weight());
        boxPad.addView(remoteBtn("\u21A9", "back",
                HidMouseBridge.CONSUMER_AC_BACK, true), weight());
        shortcutsPanel.addView(boxPad);
        shortcutsPanel.addView(label(
                "Apps \u2014 toque abre \u00b7 segurar remove \u00b7 Editar escolhe",
                13, HUD_MUTED));
        ScrollView shortcutScroll = new ScrollView(this);
        shortcutContent = new LinearLayout(this);
        shortcutContent.setOrientation(LinearLayout.VERTICAL);
        shortcutScroll.addView(shortcutContent);
        shortcutsPanel.addView(shortcutScroll,
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Keyboard and Atalhos side by side; panels overlay the
        // touchpad so the control never scrolls or shifts.
        LinearLayout kbShortRow = new LinearLayout(this);
        kbShortRow.setOrientation(LinearLayout.HORIZONTAL);
        Button keyboardBtn = button("\u2328 Teclado",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = keyboardPanel.getVisibility() != View.VISIBLE;
                keyboardPanel.setVisibility(show ? View.VISIBLE : View.GONE);
            }
        });
        keyboardBtn.setSingleLine(true);
        kbShortRow.addView(keyboardBtn, weight());
        // v5.3 mic: voice is an input method like the keyboard,
        // so it shares the keyboard/shortcuts bar instead of
        // adding a row -- D-pad, Home/Voltar, touchpad and clicks
        // keep their exact places and sizes.
        voiceButton = button("\uD83C\uDFA4 Voz",
                new View.OnClickListener() {
            @Override public void onClick(View v) { onVoiceTap(); }
        });
        voiceButton.setSingleLine(true);
        voiceButton.setOnLongClickListener(
                new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                // Stop the voice service (presence/queue/TTS)
                // until the next voice use starts it again.
                VoiceService.stopSpeech(RemotePageActivity.this);
                VoiceService.stopByUser(RemotePageActivity.this);
                voiceGeneration++;
                voiceTransition(VoiceState.Event.RESET);
                showVoiceChip("Voz parada. Toca em "
                        + "\uD83C\uDFA4 Voz para reativar.", 5000);
                return true;
            }
        });
        renderVoice();
        kbShortRow.addView(voiceButton, weight());
        Button shortcutsBtn = button("\u26a1 Atalhos",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                keyboardPanel.setVisibility(View.GONE);
                showShortcuts(true);
            }
        });
        shortcutsBtn.setSingleLine(true);
        shortcutsButton = shortcutsBtn;
        kbShortRow.addView(shortcutsBtn, weight());
        panel.addView(kbShortRow);

        // Touchpad quadrado completo + barra de scroll vertical
        // no lado direito dele.
        LinearLayout padRow = new LinearLayout(this);
        padRow.setOrientation(LinearLayout.HORIZONTAL);
        final TextView pad = new TextView(this);
        pad.setText("\uD83D\uDDB1\uFE0F TOUCHPAD\narraste no centro\nsegure as setas");
        pad.setTextSize(16);
        pad.setTextColor(HUD_MINT);
        pad.setGravity(Gravity.CENTER);
        pad.setBackground(rounded(HUD_PANEL, HUD_LINE, 22));
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int widthDp = Math.round(dm.widthPixels / dm.density);
        int heightDp = Math.round(dm.heightPixels / dm.density);
        int sideDp = Math.min(widthDp - 28 - 52 - 14, heightDp - 438);
        sideDp = Math.max(226, Math.min(340, sideDp));
        int side = dp(sideDp);
        final HybridPad hybrid = new HybridPad();
        final float density = getResources().getDisplayMetrics().density;
        pad.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                double x = e.getX() / density, y = e.getY() / density;
                long t = e.getEventTime();
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    padDown = true;
                    HidMouseBridge.noteUsageEvent("touchpad_start", "");
                    restorePointerIfParked(); notePointerActivity();
                    hybrid.down(0.5, 0.5, x, y, t);
                } else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                    notePointerActivity();
                    HybridPad.Event ev = hybrid.move(x, y, t);
                    if (ev.kind == HybridPad.Kind.MOUSE) {
                        int mx = (int) Math.round(ev.dx * density * 2.2);
                        int my = (int) Math.round(ev.dy * density * 2.2);
                        while (mx != 0 || my != 0) {
                            int cx = Math.max(-48, Math.min(48, mx));
                            int cy = Math.max(-48, Math.min(48, my));
                            remoteMove(cx, cy, "touchpad_move");
                            mx -= cx; my -= cy;
                        }
                    }
                } else if (e.getAction() == MotionEvent.ACTION_UP
                        || e.getAction() == MotionEvent.ACTION_CANCEL) {
                    padDown = false;
                    HidMouseBridge.noteUsageEvent("touchpad_end", "");
                    notePointerActivity(); hybrid.up(t);
                }
                return true;
            }
        });
        FrameLayout padFrame = new FrameLayout(this);
        padFrame.addView(pad, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        // Setinhas: 4 cantos diagonais + meios horizontal/vertical.
        // Apertar e segurar move o ponteiro acelerando; soltou para.
        String[] arrows = {"\u2196","\u2191","\u2197","\u2190",
                "\u2192","\u2199","\u2193","\u2198"};
        double[][] dirs = {{-0.707,-0.707},{0,-1},{0.707,-0.707},{-1,0},
                {1,0},{-0.707,0.707},{0,1},{0.707,0.707}};
        int[] gravs = {Gravity.TOP|Gravity.LEFT, Gravity.TOP|Gravity.CENTER_HORIZONTAL,
                Gravity.TOP|Gravity.RIGHT, Gravity.CENTER_VERTICAL|Gravity.LEFT,
                Gravity.CENTER_VERTICAL|Gravity.RIGHT, Gravity.BOTTOM|Gravity.LEFT,
                Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL, Gravity.BOTTOM|Gravity.RIGHT};
        for (int i = 0; i < arrows.length; i++) {
            final double dirX = dirs[i][0], dirY = dirs[i][1];
            Button ab = new Button(this);
            ab.setText(arrows[i]); ab.setTextSize(18);
            ab.setTextColor(HUD_AQUA);
            ab.setBackground(rounded(HUD_PANEL,
                    HUD_MINT, 14));
            ab.setMinWidth(0); ab.setMinHeight(0);
            ab.setPadding(0, 0, 0, 0);
            FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(dp(46), dp(46));
            alp.gravity = gravs[i]; alp.setMargins(dp(6), dp(6), dp(6), dp(6));
            final long[] holdStart = new long[1];
            final Runnable[] loop = new Runnable[1];
            ab.setOnTouchListener(new View.OnTouchListener() {
                @Override public boolean onTouch(final View v, MotionEvent e) {
                    if (e.getAction() == MotionEvent.ACTION_DOWN) {
                        padDown = true;
                        restorePointerIfParked(); notePointerActivity();
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        holdStart[0] = android.os.SystemClock.uptimeMillis();
                        loop[0] = new Runnable() {
                            @Override public void run() {
                                if (!padDown) return;
                                double held = (android.os.SystemClock.uptimeMillis()
                                        - holdStart[0]) / 1000.0;
                                double speed = Math.min(1400, 260 + 900 * held);
                                int mx = (int) Math.round(dirX * speed * 0.016);
                                int my = (int) Math.round(dirY * speed * 0.016);
                                if (mx != 0 || my != 0)
                                    remoteMove(mx, my, "arrow_hold");
                                notePointerActivity();
                                handler.postDelayed(this, 16);
                            }
                        };
                        handler.post(loop[0]);
                    } else if (e.getAction() == MotionEvent.ACTION_UP
                            || e.getAction() == MotionEvent.ACTION_CANCEL) {
                        padDown = false;
                        if (loop[0] != null) handler.removeCallbacks(loop[0]);
                        notePointerActivity();
                    }
                    return true;
                }
            });
            padFrame.addView(ab, alp);
        }
        LinearLayout.LayoutParams padLp = new LinearLayout.LayoutParams(side, side);
        padLp.setMargins(0, 6, 6, 6);
        padRow.addView(padFrame, padLp);
        // v4.3 scroll: two buttons, up and down. Tap = one step,
        // hold = repeats, accelerating.
        LinearLayout scrollCol = new LinearLayout(this);
        scrollCol.setOrientation(LinearLayout.VERTICAL);
        scrollCol.addView(scrollButton("\u25B2", 3),
                new LinearLayout.LayoutParams(dp(52), 0, 1f));
        scrollCol.addView(scrollButton("\u25BC", -3),
                new LinearLayout.LayoutParams(dp(52), 0, 1f));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(dp(52), side);
        scrollLp.setMargins(0, 6, 0, 6);
        padRow.addView(scrollCol, scrollLp);
        FrameLayout padArea = new FrameLayout(this);
        padArea.addView(padRow, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams kbLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        kbLp.gravity = Gravity.BOTTOM;
        kbLp.setMargins(dp(4), dp(4), dp(4), dp(4));
        padArea.addView(keyboardPanel, kbLp);
        // v5.3 voice status chip: overlay on the touchpad top,
        // visible only while listening/thinking/executing/
        // speaking or briefly with the result. Overlay, like the
        // keyboard panel, so nothing in the layout ever shifts.
        voiceChip = label("", 14, HUD_AQUA);
        voiceChip.setGravity(Gravity.CENTER);
        voiceChip.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        voiceChip.setMaxLines(2);
        voiceChip.setEllipsize(android.text.TextUtils
                .TruncateAt.END);
        voiceChip.setPadding(dp(12), dp(8), dp(12), dp(8));
        voiceChip.setBackground(rounded(HUD_PANEL_HIGH,
                HUD_MINT, 16));
        voiceChip.setClickable(false);
        voiceChip.setFocusable(false);
        voiceChip.setVisibility(View.GONE);
        FrameLayout.LayoutParams chipLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        chipLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        chipLp.setMargins(dp(8), dp(8), dp(8), dp(8));
        padArea.addView(voiceChip, chipLp);
        panel.addView(padArea);

        // Cliques esquerdo e direito abaixo do touchpad.
        LinearLayout clicks = new LinearLayout(this);
        clicks.setOrientation(LinearLayout.HORIZONTAL);
        Button left = button("\uD83D\uDDB1 Esquerdo", new View.OnClickListener() {
            @Override public void onClick(View v) { remoteClick(1); }
        });
        left.setMinHeight(dp(54));
        clicks.addView(left, weight());
        Button right = button("\uD83D\uDDB1 Direito", new View.OnClickListener() {
            @Override public void onClick(View v) { remoteClick(2); }
        });
        right.setMinHeight(dp(54));
        clicks.addView(right, weight());
        panel.addView(clicks);
        return panel;
    }


    private Button scrollButton(String text, final int ticks) {
        Button b = button(text, null);
        b.setTextSize(22);
        b.setSingleLine(true);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinHeight(0);
        final boolean[] held = new boolean[1];
        final long[] heldSince = new long[1];
        final Runnable[] loop = new Runnable[1];
        b.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    held[0] = true;
                    heldSince[0] = android.os.SystemClock.uptimeMillis();
                    v.setPressed(true);
                    v.performHapticFeedback(
                            HapticFeedbackConstants.KEYBOARD_TAP);
                    HidMouseBridge.noteUsageEvent("scroll_button",
                            ticks > 0 ? "up" : "down");
                    remoteScroll(ticks);
                    loop[0] = new Runnable() {
                        @Override public void run() {
                            if (!held[0]) return;
                            remoteScroll(ticks > 0 ? 1 : -1);
                            long heldMs = android.os.SystemClock
                                    .uptimeMillis() - heldSince[0];
                            long next = heldMs < 700 ? 170
                                    : heldMs < 1600 ? 100 : 60;
                            handler.postDelayed(this, next);
                        }
                    };
                    handler.postDelayed(loop[0], 380);
                } else if (e.getAction() == MotionEvent.ACTION_UP
                        || e.getAction() == MotionEvent.ACTION_CANCEL) {
                    held[0] = false;
                    v.setPressed(false);
                    if (loop[0] != null) {
                        handler.removeCallbacks(loop[0]);
                    }
                }
                return true;
            }
        });
        return b;
    }

    private View spacer() {
        TextView t = new TextView(this);
        t.setMinHeight(dp(50));
        return t;
    }

    private Button remoteBtn(String text, final String name,
                             final int usage, final boolean consumer) {
        Button b = button(text, new View.OnClickListener() {
            @Override public void onClick(View v) {
                remoteKey(name, usage, consumer);
            }
        });
        b.setTextSize(19);
        b.setSingleLine(true);
        b.setMinHeight(dp(50));
        return b;
    }

    /**
     * Botao de canto com simbolo universal desenhado em canvas
     * (Power ou lua de sleep), sem fonte nem emoji: o glifo
     * anterior nao renderizava no Redmi 12. Sem texto; o icone
     * e desenhado centrado sobre o fundo normal do botao.
     */
    private Button cornerIconButton(final int iconKind,
                                    View.OnClickListener listener) {
        final CornerIconDrawable icon =
                new CornerIconDrawable(iconKind, dp(30));
        Button b = new Button(this) {
            @Override protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                int size = dp(30);
                int left = (getWidth() - size) / 2;
                int top = (getHeight() - size) / 2;
                icon.setColor(isPressed()
                        ? HUD_AQUA : HUD_INK);
                icon.setBounds(left, top, left + size, top + size);
                icon.draw(canvas);
            }
        };
        b.setText("");
        b.setAllCaps(false);
        b.setBackground(buttonBg(HUD_PANEL,
                HUD_PRESSED));
        b.setGravity(Gravity.CENTER);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinHeight(dp(50));
        if (listener != null) b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        b.setLayoutParams(lp);
        return b;
    }

    /**
     * Canto superior esquerdo do D-pad: Power de verdade.
     * Toque acidental perto das setas nao pode derrubar o
     * aparelho em suspensao profunda: confirmacao explicita
     * com o aviso de que religar pode pedir o botao fisico.
     * Confirmado, vai a acao LAN power_off (escopo power,
     * confirm=true), a mesma da voz "desliga no power".
     */
    private Button cornerPowerBtn() {
        Button b = cornerIconButton(CornerIconDrawable.POWER,
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                new AlertDialog.Builder(RemotePageActivity.this)
                        .setTitle("Desligar no Power?")
                        .setMessage("O projetor desliga de verdade. "
                                + "Para religar, pode precisar do "
                                + "bot\u00e3o f\u00edsico dele.")
                        .setNegativeButton("Cancelar", null)
                        .setPositiveButton("Desligar",
                                new android.content.DialogInterface
                                        .OnClickListener() {
                            @Override public void onClick(
                                    android.content.DialogInterface d,
                                    int which) {
                                HidMouseBridge.noteUsage(
                                        "key_power_off");
                                JSONObject o = WifiChannel.action(
                                        "power_off");
                                try { o.put("confirm", true); }
                                catch (Exception ignored) {}
                                wifiCmd(o);
                                toast("Desligando no Power\u2026");
                            }
                        })
                        .show();
            }
        });
        b.setContentDescription("Power: desligar o projetor "
                + "(pede confirma\u00e7\u00e3o)");
        return b;
    }

    /**
     * Canto superior direito do D-pad: sleep (lua crescente),
     * inativar/ativar tela. E o blank reversivel (overlay preto
     * + brilho 0), nunca
     * Power: a acao screen_toggle alterna no Launcher pelo
     * estado real, entao nao dessincroniza com a voz.
     */
    private Button cornerScreenBtn() {
        Button b = cornerIconButton(CornerIconDrawable.SLEEP,
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                HidMouseBridge.noteUsage("key_screen_toggle");
                JSONObject o = WifiChannel.action("screen_toggle");
                try { o.put("confirm", true); }
                catch (Exception ignored) {}
                wifiCmd(o);
            }
        });
        b.setContentDescription("Sleep: inativar ou ativar "
                + "a tela do projetor");
        return b;
    }

    private static final String[] CORNER_NAMES = {
            "canto superior esquerdo", "canto superior direito",
            "canto inferior direito", "canto inferior esquerdo"};

    private void startCornerCalibration() {
        startCalibration();
        cornerStep = 0;
        if (cornerButton != null) cornerButton.setText(
                "Aponte o " + CORNER_NAMES[0] + " e toque aqui");
        toast("Centro primeiro; depois aponte cada canto");
    }

    private void cornerAction() {
        if (calibration == null || cornerStep < 0) { startCornerCalibration(); return; }
        if (lastQuat == null) { toast("Sensor ligando; mexa o celular"); return; }
        double[] yp = LaserMath.yawPitch(calibration, lastQuat);
        cornerData[cornerStep][0] = yp[0];
        cornerData[cornerStep][1] = yp[1];
        cornerStep++;
        if (cornerStep < 4) {
            cornerButton.setText("Aponte o " + CORNER_NAMES[cornerStep] + " e toque aqui");
            toast("Canto guardado. Pr\u00F3ximo: " + CORNER_NAMES[cornerStep]);
            return;
        }
        cornerStep = -1;
        LaserMath.CornerCalibration cc =
                new LaserMath.CornerCalibration(copyCorners());
        if (!cc.valid()) {
            toast("Cantos muito juntos; calibre de novo apontando os cantos reais");
            cornerButton.setText("Calibrar cantos da proje\u00E7\u00E3o");
            return;
        }
        corners = cc;
        saveCorners();
        cornerButton.setText("Calibrar cantos da proje\u00E7\u00E3o \u2713");
        toast("Calibrado pelos cantos. Segure APONTAR e mire onde quer.");
        if (statusView != null) statusView.setText("conectado \u2014 segure APONTAR");
        updatePrimary();
    }

    private double[][] copyCorners() {
        double[][] out = new double[4][2];
        for (int i = 0; i < 4; i++) { out[i][0] = cornerData[i][0]; out[i][1] = cornerData[i][1]; }
        return out;
    }

    private void saveCorners() {
        try {
            SharedPreferences.Editor e = getSharedPreferences("laser", MODE_PRIVATE).edit();
            for (int i = 0; i < 4; i++) {
                e.putFloat("cx" + i, (float) cornerData[i][0]);
                e.putFloat("cy" + i, (float) cornerData[i][1]);
            }
            e.putBoolean("corners_ok", true);
            e.putBoolean("lying", postureLying);
            e.apply();
        } catch (Throwable ignored) {}
    }

    private void loadCorners() {
        try {
            SharedPreferences prefs = getSharedPreferences("laser", MODE_PRIVATE);
            postureLying = prefs.getBoolean("lying", false);
            if (!prefs.getBoolean("corners_ok", false)) return;
            for (int i = 0; i < 4; i++) {
                cornerData[i][0] = prefs.getFloat("cx" + i, 0);
                cornerData[i][1] = prefs.getFloat("cy" + i, 0);
            }
            LaserMath.CornerCalibration cc =
                    new LaserMath.CornerCalibration(copyCorners());
            if (cc.valid()) corners = cc;
        } catch (Throwable ignored) {}
    }

    private LinearLayout.LayoutParams weight() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        return lp;
    }

    private TextView label(String text, int size, int color) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(size);
        tv.setTextColor(color);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setLetterSpacing(0.04f);
        tv.setPadding(dp(4), dp(8), dp(4), dp(4));
        return tv;
    }

    private Button button(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(14);
        b.setTextColor(HUD_INK);
        b.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        b.setLetterSpacing(0.04f);
        b.setAllCaps(false);
        b.setBackground(buttonBg(HUD_PANEL,
                HUD_PRESSED));
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(8), dp(10), dp(8), dp(10));
        b.setMinHeight(dp(52));
        if (listener != null) b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        b.setLayoutParams(lp);
        return b;
    }

    private Button bigButton(String text, View.OnClickListener listener) {
        Button b = button(text, listener);
        b.setTextSize(15);
        b.setMinHeight(dp(54));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56));
        lp.setMargins(dp(4), dp(6), dp(4), dp(6));
        b.setLayoutParams(lp);
        return b;
    }

    private SeekBar.OnSeekBarChangeListener simpleListener() {
        return new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                updateSliderLabels();
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        };
    }

    private void updateSliderLabels() {
        if (sensLabel != null) {
            sensLabel.setText("Sensibilidade: " + (sensBar.getProgress() + 10)
                    + " graus para atravessar a tela");
        }
        if (smoothLabel != null) {
            smoothLabel.setText("Suavização: " + smoothBar.getProgress() + "%");
        }
    }

    private void primaryAction() {
        // Manual re-assert only; opening the app already auto-connects.
        autoConnectHid();
        UdpChannel.send(wifiIpAddr(), wifiTokenValue(),
                WifiChannel.action("ping"), true);
    }

    private void updatePrimary() {
        if (primaryButton == null) return;
        primaryButton.setText(HidMouseBridge.isConnected()
                ? "\uD83D\uDD35 Bluetooth" : "\u21BB Reconectar");
    }

    private void repairFlow() {
        // Bond created before HID registration: the host never learned
        // the HID service (SDP cache), so connect() is accepted by the
        // phone stack and then dropped by the host. Re-register first,
        // stay discoverable, and let the projector pair again while the
        // HID app is registered; bond receiver auto-connects after.
        try {
            bluetoothStartedByUser = true;
            bridgeTouched = true;
            pendingConnect = false;
            HidMouseBridge.reset();
            if (statusView != null) statusView.setText(
                    "re-pareando: registrando HID e ficando visível — pareie pelo projetor");
            ensurePermissionsThenStart();
            Intent discoverable = new Intent(
                    BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
            discoverable.putExtra(
                    BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300);
            startActivity(discoverable);
        } catch (Throwable t) {
            recordError("re-parear", t);
            if (statusView != null) statusView.setText(
                    Diag.summarize("re-parear", t));
        }
    }


    // ------------------------------------------------- Wi-Fi channel

    private String wifiIp() {
        String ip = wifiIpView == null ? "" : wifiIpView.getText().toString().trim();
        return ip.isEmpty() ? "192.168.0.6" : ip;
    }

    private String wifiToken() {
        return wifiTokenView == null ? ""
                : wifiTokenView.getText().toString().trim();
    }

    private void saveWifiPrefs() {
        try {
            getSharedPreferences("wifi", MODE_PRIVATE).edit()
                    .putString("ip", wifiIp())
                    .putString("token", wifiToken())
                    .apply();
        } catch (Throwable ignored) {}
    }

    private void wifiShow(final String text) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (wifiView != null) wifiView.setText(text);
            }
        });
    }


    /** Phone-side bond state for HY320mini (explicit tap only). */
    private String phoneBondState() {
        try {
            if (!bluetoothPermissionsGranted()) {
                return "sem permissão Bluetooth";
            }
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return "Bluetooth indisponível";
            if (!adapter.isEnabled()) return "Bluetooth desligado";
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    if ("HY320mini".equalsIgnoreCase(
                            HidMouseBridge.safeName(d).trim())) {
                        int state = d.getBondState();
                        return state == BluetoothDevice.BOND_BONDED
                                ? "pareado (bonded)"
                                : state == BluetoothDevice.BOND_BONDING
                                        ? "pareando (bonding)" : "não pareado";
                    }
                }
            }
            return "HY320mini NÃO aparece pareado neste celular";
        } catch (Throwable t) {
            return "erro ao ler: " + Diag.summarize("bond celular", t);
        }
    }

    private void showBothSides(final String projectorSummary,
                               final boolean projectorBonded) {
        final String phone = phoneBondState();
        final boolean phoneBonded = phone.startsWith("pareado");
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (bondView != null) {
                    bondView.setText("Celular: " + phone
                            + "\nProjetor: " + (projectorBonded
                                    ? "Redmi 12 pareado (bonded)"
                                    : "Redmi 12 não pareado")
                            + "\n" + (phoneBonded && projectorBonded
                                    ? "Dois lados pareados."
                                    : "ASSIMETRIA de bond — use PEDIR "
                                            + "RE-PAREAMENTO AO PROJETOR."));
                }
                if (wifiView != null && projectorSummary != null) {
                    wifiView.setText(projectorSummary);
                }
            }
        });
    }

    /** Forget HY320mini on the phone side (removeBond reflection). */
    private String forgetPhoneBond() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                return "celular: Bluetooth desligado/indisponível";
            }
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    if ("HY320mini".equalsIgnoreCase(
                            HidMouseBridge.safeName(d).trim())) {
                        java.lang.reflect.Method m =
                                d.getClass().getMethod("removeBond");
                        Object v = m.invoke(d);
                        return "celular: esqueceu HY320mini=" + v;
                    }
                }
            }
            return "celular: HY320mini não estava pareado (nada a esquecer)";
        } catch (Throwable t) {
            return "celular: esquecer falhou ("
                    + t.getClass().getSimpleName()
                    + ") — manual: Configurações > Bluetooth > "
                    + "HY320mini > Esquecer";
        }
    }

    // ---------------- v5.1 connection help + in-app QR scanner

    private View buildConnectHelpOverlay() {
        connectHelpOverlay = new FrameLayout(this);
        connectHelpOverlay.setVisibility(View.GONE);
        connectHelpOverlay.setBackgroundColor(HUD_VOID);
        connectHelpOverlay.setClickable(true);

        ScrollView scroll = new ScrollView(this);
        connectHelpCard = new LinearLayout(this);
        connectHelpCard.setOrientation(LinearLayout.VERTICAL);
        connectHelpCard.setPadding(dp(22), dp(26), dp(22), dp(26));
        scroll.addView(connectHelpCard);
        connectHelpOverlay.addView(scroll, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        TextView title = label("Não consegui conectar ao projetor", 26,
                HUD_MINT);
        title.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        connectHelpCard.addView(title);
        TextView body = label(
                "Sem problema: leva menos de um minuto, mesmo sem "
                + "controle físico.\n\n"
                + "1. Confira se o projetor está ligado (luz azul) e "
                + "o celular no mesmo Wi-Fi de casa.\n\n"
                + "2. Projetor novo ou sem pareamento mostra o QR "
                + "Code grande sozinho na tela. Se não mostrar, "
                + "toque em \"Sem controle? Pedir pareamento\" "
                + "abaixo: o código aparece na tela do projetor.\n\n"
                + "3. Leia o QR Code com o botão abaixo, ou digite "
                + "o código de 6 dígitos da tela. Conecta sozinho.",
                18, HUD_INK);
        body.setLineSpacing(0, 1.2f);
        body.setPadding(0, dp(14), 0, dp(10));
        connectHelpCard.addView(body);

        connectHelpStatus = label("", 16, HUD_AMBER);
        connectHelpStatus.setPadding(0, dp(4), 0, dp(8));
        connectHelpCard.addView(connectHelpStatus);

        Button scanBtn = bigButton("📷 Ler QR Code",
                new View.OnClickListener() {
            @Override public void onClick(View v) { startQrScan(); }
        });
        scanBtn.setTextSize(22);
        scanBtn.setMinHeight(dp(72));
        connectHelpCard.addView(scanBtn);

        // Sem controle fisico e sem app pareado: o app acha o
        // projetor na rede e pede pareamento; o codigo aparece
        // so na tela do projetor (presenca), nunca na resposta.
        Button recoveryBtn = bigButton(
                "Sem controle? Pedir pareamento ao projetor",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                requestRecoveryPairing();
            }
        });
        connectHelpCard.addView(recoveryBtn);

        final EditText codeInput = new EditText(this);
        codeInput.setHint("Código de 6 dígitos da tela do projetor");
        codeInput.setInputType(
                android.text.InputType.TYPE_CLASS_NUMBER);
        codeInput.setTextSize(20);
        connectHelpCard.addView(codeInput);
        Button codeBtn = bigButton("Parear com o código da tela",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                String code = codeInput.getText().toString()
                        .replaceAll("[^0-9]", "");
                if (code.length() != 6) {
                    setConnectHelpStatus("Digite os 6 dígitos que "
                            + "estão na tela do projetor.");
                    return;
                }
                pairWithScreenCode(code);
            }
        });
        connectHelpCard.addView(codeBtn);

        scannerBox = new FrameLayout(this);
        scannerBox.setVisibility(View.GONE);
        scannerPreview = new android.view.TextureView(this);
        scannerBox.addView(scannerPreview, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(340)));
        TextView hint = label("Aponte para o QR Code na tela "
                + "do projetor", 16, HUD_INK);
        hint.setGravity(Gravity.CENTER);
        hint.setBackgroundColor(Color.argb(160, 0, 0, 0));
        hint.setPadding(dp(10), dp(8), dp(10), dp(8));
        FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        hintLp.gravity = Gravity.BOTTOM;
        scannerBox.addView(hint, hintLp);
        connectHelpCard.addView(scannerBox);

        Button retryBtn = bigButton("Tentar conectar de novo",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                setConnectHelpStatus("Procurando o projetor na rede…");
                ensureProjectorReachable(true);
            }
        });
        connectHelpCard.addView(retryBtn);
        Button closeBtn = bigButton("Agora não",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                hideConnectHelp(true);
            }
        });
        connectHelpCard.addView(closeBtn);
        return connectHelpOverlay;
    }

    private void setConnectHelpStatus(final String text) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (connectHelpStatus != null) {
                    connectHelpStatus.setText(text);
                }
            }
        });
    }

    /**
     * Plain-language instructions when silent rediscovery could
     * not reconnect. Auto-shown at most once per dismissal
     * window so closing it is respected; manual always shows.
     */
    private void showConnectHelp(final boolean manual) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (connectHelpOverlay == null) return;
                if (!manual && System.currentTimeMillis()
                        - connectHelpDismissedAtMs < 5L * 60L * 1000L) {
                    return;
                }
                if (connectFlowState != ConnectFlow.State.SCANNING
                        && connectFlowState
                                != ConnectFlow.State.VALIDATING) {
                    connectFlowState = ConnectFlow.State.INSTRUCTIONS;
                }
                connectHelpOverlay.setVisibility(View.VISIBLE);
                connectHelpOverlay.bringToFront();
            }
        });
    }

    private void hideConnectHelp(boolean dismissed) {
        stopQrScan();
        if (dismissed) {
            connectHelpDismissedAtMs = System.currentTimeMillis();
            connectFlowState = ConnectFlow.next(connectFlowState,
                    ConnectFlow.Event.DISMISSED);
        }
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (connectHelpOverlay != null) {
                    connectHelpOverlay.setVisibility(View.GONE);
                }
                if (scannerBox != null) {
                    scannerBox.setVisibility(View.GONE);
                }
            }
        });
    }

    private void startQrScan() {
        if (checkSelfPermission("android.permission.CAMERA")
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            setConnectHelpStatus("Vou pedir a câmera: é só para ler "
                    + "o QR Code do projetor, aqui dentro do app.");
            requestPermissions(
                    new String[]{"android.permission.CAMERA"}, 78);
            return;
        }
        showConnectHelp(true);
        connectFlowState = ConnectFlow.next(
                ConnectFlow.State.INSTRUCTIONS,
                ConnectFlow.Event.SCAN_TAPPED);
        setConnectHelpStatus("Aponte a câmera para o QR Code "
                + "na tela do projetor…");
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (scannerBox != null) {
                    scannerBox.setVisibility(View.VISIBLE);
                }
            }
        });
        stopQrScan();
        qrScanner = new QrScanner(this, scannerPreview,
                new QrScanner.Callback() {
            @Override public void onQrText(String text) {
                onScannedQr(text);
            }
            @Override public void onError(String message) {
                connectFlowState = ConnectFlow.next(connectFlowState,
                        ConnectFlow.Event.SCAN_CANCELLED);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (scannerBox != null) {
                            scannerBox.setVisibility(View.GONE);
                        }
                    }
                });
                setConnectHelpStatus(message
                        + " Toque em 📷 Ler QR Code para tentar de novo.");
            }
        });
        qrScanner.start();
    }

    private void stopQrScan() {
        if (qrScanner != null) {
            qrScanner.stop();
            qrScanner = null;
        }
    }

    private volatile String recoveryIp = "";
    private volatile int recoveryPort = 18765;

    /** Descobre o projetor e pede o codigo na tela dele. */
    private void requestRecoveryPairing() {
        setConnectHelpStatus("Procurando o projetor na rede…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String seed = localIpv4();
                    if (seed == null) seed = wifiIpAddr();
                    List<Discovery.Candidate> found =
                            discoverCandidates(seed);
                    for (Discovery.Candidate c : found) {
                        WifiChannel.Result r = WifiChannel.request(
                                c.ip, c.port, "", "POST",
                                "/pair/show-connect",
                                new org.json.JSONObject(), 4000, 8000);
                        if (r.ok()) {
                            recoveryIp = c.ip;
                            recoveryPort = c.port;
                            setConnectHelpStatus("Olhe a tela do "
                                    + "projetor: leia o QR Code ou "
                                    + "digite aqui o código de 6 "
                                    + "dígitos que apareceu lá.");
                            return;
                        }
                        if (r.code == 429) {
                            recoveryIp = c.ip;
                            recoveryPort = c.port;
                            setConnectHelpStatus("O projetor já "
                                    + "mostrou um código há pouco. "
                                    + "Use o código da tela ou "
                                    + "aguarde ele renovar.");
                            return;
                        }
                    }
                    setConnectHelpStatus("Não achei o projetor na "
                            + "rede. Confira luz azul e mesmo Wi-Fi.");
                } catch (Exception e) {
                    setConnectHelpStatus("Falha ao procurar o "
                            + "projetor. Tente de novo.");
                }
            }
        }).start();
    }

    /** Codigo lido na tela do projetor vira cliente escopado. */
    private void pairWithScreenCode(final String code) {
        setConnectHelpStatus("Pareando com o código da tela…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String ip = recoveryIp;
                    int port = recoveryPort;
                    if (ip == null || ip.isEmpty()) {
                        String seed = localIpv4();
                        if (seed == null) seed = wifiIpAddr();
                        List<Discovery.Candidate> found =
                                discoverCandidates(seed);
                        if (!found.isEmpty()) {
                            ip = found.get(0).ip;
                            port = found.get(0).port;
                        }
                    }
                    if (ip == null || ip.isEmpty()) {
                        setConnectHelpStatus("Não achei o projetor "
                                + "na rede. Mesmo Wi-Fi?");
                        return;
                    }
                    ConnectLink.Target target =
                            new ConnectLink.Target();
                    target.ip = ip;
                    target.port = port;
                    target.pairCode = code;
                    validateAndSaveTarget(target, false);
                } catch (Exception e) {
                    setConnectHelpStatus("Falha ao parear. "
                            + "Confira o código da tela.");
                }
            }
        }).start();
    }

    private void onScannedQr(String text) {
        ConnectLink.Target target = QrPayload.parse(text);
        if (target == null) {
            connectFlowState = ConnectFlow.next(connectFlowState,
                    ConnectFlow.Event.QR_INVALID);
            setConnectHelpStatus("Esse QR Code não é do projetor "
                    + "Jarvis. Aponte para o código grande na tela "
                    + "do projetor (Home → 📷 Conectar celular).");
            // Keep scanning: restart the camera for another try.
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    if (connectHelpOverlay != null
                            && connectHelpOverlay.getVisibility()
                                    == View.VISIBLE) {
                        startQrScan();
                    }
                }
            }, 600);
            return;
        }
        connectFlowState = ConnectFlow.next(connectFlowState,
                ConnectFlow.Event.QR_READ);
        setConnectHelpStatus("QR Code lido ✓ Conectando…");
        validateAndSaveTarget(target, true);
    }

    /**
     * Validates a scanned/deep-linked projector BEFORE saving:
     * if the new QR is old or from another device, the previous
     * good configuration stays untouched.
     */
    private void validateAndSaveTarget(final ConnectLink.Target target,
                                       final boolean fromScan) {
        if (claimInFlight) return;
        claimInFlight = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // Modo cliente: QR com codigo de uso unico.
                    // Troca o codigo por cliente escopado remote
                    // antes de validar; codigo vencido/usado nao
                    // sobrescreve a configuracao anterior.
                    if (target.pairCode != null
                            && !target.pairCode.isEmpty()) {
                        org.json.JSONObject claim =
                                new org.json.JSONObject();
                        try {
                            claim.put("code", target.pairCode);
                            claim.put("function", "remote");
                            claim.put("name", "Jarvis Remote");
                            claim.put("device_name",
                                    android.os.Build.MODEL);
                        } catch (Exception ignored) {
                        }
                        WifiChannel.Result cr = WifiChannel.request(
                                target.ip, target.port, "", "POST",
                                "/pair/claim", claim, 4000, 8000);
                        org.json.JSONObject cj = cr.json();
                        if (!cr.ok() || !cj.optBoolean("ok", false)
                                || cj.optString("token", "")
                                        .isEmpty()) {
                            connectFlowState = ConnectFlow.next(
                                    connectFlowState,
                                    ConnectFlow.Event.VALIDATE_FAIL);
                            setConnectHelpStatus("Li o QR Code, mas o "
                                    + "codigo venceu ou ja foi usado. "
                                    + "Ele se renova sozinho na tela "
                                    + "do projetor: leia o novo.");
                            return;
                        }
                        target.token = cj.optString("token", "");
                        target.pairCode = "";
                    }
                    WifiChannel.Result st = WifiChannel.request(
                            target.ip, target.port, target.token, "GET",
                            "/status?lite=1", null, 4000, 8000);
                    if (!st.ok()) {
                        connectFlowState = ConnectFlow.next(
                                connectFlowState,
                                ConnectFlow.Event.VALIDATE_FAIL);
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                if (scannerBox != null) {
                                    scannerBox.setVisibility(View.GONE);
                                }
                                showConnectHelp(true);
                                setConnectHelpStatus(
                                        "Li o QR Code, mas o projetor "
                                        + "não aceitou: ele pode estar "
                                        + "antigo. No projetor, abra "
                                        + "Home → 📷 Conectar celular "
                                        + "para gerar um novo e toque "
                                        + "em 📷 Ler QR Code.");
                                toast("QR Code antigo ou de outro "
                                        + "aparelho");
                            }
                        });
                        return;
                    }
                    WifiChannel.Result health = WifiChannel.request(
                            target.ip, target.port, null, "GET",
                            "/health", null, 4000, 8000);
                    applyProjectorConfig(target.ip, target.token,
                            health.json().optString("device_id", ""));
                    WifiChannel.connected(target.ip, target.port,
                            target.token);
                    connectFlowState = ConnectFlow.next(connectFlowState,
                            ConnectFlow.Event.VALIDATE_OK);
                    hideConnectHelp(false);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            toast("Conectado ao projetor ✓");
                            if (statusView != null) statusView.setText(
                                    "● Conectado ao projetor ✓");
                            wifiShow("Wi-Fi OK · conectado pelo QR Code");
                            showSettings(false);
                            updatePrimary();
                        }
                    });
                    checkRemoteUpdate(false);
                } finally {
                    claimInFlight = false;
                }
            }
        }).start();
    }

    // ------------------------------------------ v5.1 QR pairing

    private void rememberDeviceId(String deviceId) {
        if (deviceId == null || deviceId.trim().isEmpty()) return;
        getSharedPreferences("wifi", MODE_PRIVATE).edit()
                .putString("device_id", deviceId.trim()).apply();
    }

    private String knownDeviceId() {
        return getSharedPreferences("wifi", MODE_PRIVATE)
                .getString("device_id", "");
    }

    private void applyProjectorConfig(final String ip,
                                      final String token,
                                      final String deviceId) {
        SharedPreferences.Editor e = getSharedPreferences(
                "wifi", MODE_PRIVATE).edit().putString("ip", ip);
        if (token != null && !token.trim().isEmpty()) {
            e.putString("token", token.trim());
        }
        if (deviceId != null && !deviceId.trim().isEmpty()) {
            e.putString("device_id", deviceId.trim());
        }
        e.apply();
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (wifiIpView != null) wifiIpView.setText(ip);
                if (wifiTokenView != null && token != null
                        && !token.trim().isEmpty()) {
                    wifiTokenView.setText(token.trim());
                }
            }
        });
    }

    /**
     * Opened from the projector QR setup page (app already
     * installed): the dynamic QR carries current IP + token, so
     * save both at once and prove the connection. One scan,
     * nothing typed.
     */
    private void handleConnectIntent(Intent intent) {
        if (intent == null || intent.getData() == null) return;
        final ConnectLink.Target target =
                ConnectLink.parse(intent.getData().toString());
        if (target == null) return;
        toast("Conectando ao projetor…");
        if (statusView != null) {
            statusView.setText("● Conectando ao projetor pelo QR Code…");
        }
        connectFlowState = ConnectFlow.State.VALIDATING;
        validateAndSaveTarget(target, false);
    }

    /**
     * Single-scan, no-app path: the setup page left a pending
     * pairing bound to this phone's address. On first open
     * (no saved token) discover the projector on the LAN and
     * claim it automatically: IP+token saved, connected, no
     * second QR read. Only the honest fallback (pending expired
     * after ~10 min, or phone address changed) asks for a new
     * scan, in plain language.
     */
    private void autoClaimPending(final boolean manual) {
        if (claimInFlight || discoveryInFlight) return;
        if (!Discovery.shouldAutoClaimPending(wifiTokenValue())) return;
        claimInFlight = true;
        lastPendingClaimAttemptMs = System.currentTimeMillis();
        final boolean firstTry = !getSharedPreferences("wifi",
                MODE_PRIVATE).getBoolean("pending_claim_tried", false);
        getSharedPreferences("wifi", MODE_PRIVATE).edit()
                .putBoolean("pending_claim_tried", true).apply();
        if (statusView != null) {
            statusView.setText("● Procurando o projetor…");
        }
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String seed = localIpv4();
                    if (seed == null) seed = wifiIpAddr();
                    List<Discovery.Candidate> found =
                            discoverCandidates(seed);
                    for (Discovery.Candidate c : found) {
                        WifiChannel.Result r = WifiChannel.claimPending(
                                c.ip, c.port);
                        JSONObject j = r.json();
                        if (!r.ok() || !j.optBoolean("ok", false)) {
                            continue;
                        }
                        String token = j.optString("token", "");
                        if (token.isEmpty()) continue;
                        connectFlowState = ConnectFlow.State.CONNECTED;
                        hideConnectHelp(false);
                        applyProjectorConfig(c.ip, token,
                                j.optString("device_id", c.deviceId));
                        WifiChannel.Result st = WifiChannel.request(
                                c.ip, c.port, token, "GET",
                                "/status?lite=1", null, 4000, 8000);
                        final boolean proven = st.ok();
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                toast(proven
                                        ? "Conectado ao projetor ✓"
                                        : "Pareado ✓ (projetor "
                                                + "ocupado; toque em "
                                                + "Reconectar)");
                                if (statusView != null) {
                                    statusView.setText(
                                            "● Conectado ao projetor ✓");
                                }
                                wifiShow("Wi-Fi OK · conectado "
                                        + "pelo QR Code");
                                updatePrimary();
                            }
                        });
                        checkRemoteUpdate(false);
                        return;
                    }
                    // No pending session: plain instructions +
                    // in-app scanner, never a dead screen.
                    connectFlowState = ConnectFlow.next(
                            ConnectFlow.State.REDISCOVERING,
                            ConnectFlow.Event.REDISCOVERY_FAIL);
                    if (statusView != null) {
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                statusView.setText("● Ainda não "
                                        + "conectado — leia o QR Code "
                                        + "do projetor");
                            }
                        });
                    }
                    showConnectHelp(manual || firstTry);
                } finally {
                    claimInFlight = false;
                }
            }
        }).start();
    }

    /** This phone's Wi-Fi IPv4, to seed projector discovery. */
    private String localIpv4() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> ifs =
                    java.net.NetworkInterface.getNetworkInterfaces();
            String fallback = null;
            while (ifs != null && ifs.hasMoreElements()) {
                java.net.NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> addrs =
                        ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (!(a instanceof java.net.Inet4Address)) continue;
                    String ip = a.getHostAddress();
                    if (!Discovery.isPrivateIpv4(ip)) continue;
                    if (ni.getName() != null
                            && ni.getName().startsWith("wlan")) return ip;
                    if (fallback == null) fallback = ip;
                }
            }
            return fallback;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * If the saved IP stops answering (DHCP change), find the same
     * projector by device_id via UDP discovery and update the
     * saved IP silently. Legacy installs without a device_id may
     * adopt a single candidate only after the saved token proves
     * it is really our projector.
     */
    private void ensureProjectorReachable(final boolean manual) {
        if (discoveryInFlight || claimInFlight) return;
        final String savedIp = wifiIpAddr();
        final String token = wifiTokenValue();
        if (Discovery.shouldAutoClaimPending(token)) {
            autoClaimPending(manual);
            return;
        }
        discoveryInFlight = true;
        lastReachabilityCheckMs = System.currentTimeMillis();
        connectFlowState = ConnectFlow.next(connectFlowState,
                ConnectFlow.Event.OPEN);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    WifiChannel.Result health = WifiChannel.request(
                            savedIp, WifiChannel.PORT, null, "GET",
                            "/health", null, 1500, 2500);
                    if (health.ok()) {
                        rememberDeviceId(health.json()
                                .optString("device_id", ""));
                        // Token refused (rotated) also needs help,
                        // even though the projector answered.
                        WifiChannel.Result st0 = WifiChannel.request(
                                savedIp, WifiChannel.PORT, token, "GET",
                                "/status?lite=1", null, 2000, 4000);
                        if (st0.code == 401 || st0.code == 403) {
                            connectFlowState = ConnectFlow.next(
                                    ConnectFlow.State.REDISCOVERING,
                                    ConnectFlow.Event.REDISCOVERY_FAIL);
                            showConnectHelp(manual);
                            setConnectHelpStatus("O projetor está na "
                                    + "rede, mas a conexão salva ficou "
                                    + "antiga. Leia o QR Code novo "
                                    + "para reconectar.");
                            return;
                        }
                        connectFlowState = ConnectFlow.next(
                                connectFlowState,
                                ConnectFlow.Event.CHECK_OK);
                        hideConnectHelp(false);
                        if (manual) {
                            runOnUiThread(new Runnable() {
                                @Override public void run() {
                                    toast("Projetor encontrado ✓");
                                }
                            });
                        }
                        return;
                    }
                    // Silent rediscovery first (IP may have changed).
                    connectFlowState = ConnectFlow.next(connectFlowState,
                            ConnectFlow.Event.CHECK_FAIL);
                    if (manual) wifiShow("Procurando o projetor "
                            + "na rede…");
                    List<Discovery.Candidate> found =
                            discoverCandidates(savedIp);
                    Discovery.Candidate chosen = Discovery.choose(
                            found, knownDeviceId());
                    if (chosen == null && knownDeviceId().isEmpty()
                            && !found.isEmpty()) {
                        // Legacy: prove identity with the saved token.
                        for (Discovery.Candidate c : found) {
                            WifiChannel.Result st = WifiChannel.request(
                                    c.ip, c.port, token, "GET",
                                    "/status?lite=1", null, 2000, 4000);
                            if (st.ok()) { chosen = c; break; }
                        }
                    }
                    if (chosen == null) {
                        connectFlowState = ConnectFlow.next(
                                connectFlowState,
                                ConnectFlow.Event.REDISCOVERY_FAIL);
                        wifiShow("Projetor não encontrado na rede. "
                                + "Confira se está ligado e no "
                                + "mesmo Wi-Fi, ou conecte pelo "
                                + "QR Code na tela dele.");
                        showConnectHelp(manual);
                        return;
                    }
                    final Discovery.Candidate found2 = chosen;
                    connectFlowState = ConnectFlow.next(connectFlowState,
                            ConnectFlow.Event.REDISCOVERY_OK);
                    hideConnectHelp(false);
                    applyProjectorConfig(found2.ip, null,
                            found2.deviceId);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            toast("Projetor encontrado no novo "
                                    + "endereço ✓");
                            if (statusView != null) statusView.setText(
                                    "● Projetor reencontrado ✓");
                        }
                    });
                    wifiShow("Wi-Fi OK · projetor reencontrado em "
                            + found2.ip);
                    checkRemoteUpdate(false);
                } finally {
                    discoveryInFlight = false;
                }
            }
        }).start();
    }

    /** UDP broadcast + /24 unicast probes; collects Jarvis replies. */
    private List<Discovery.Candidate> discoverCandidates(String savedIp) {
        List<Discovery.Candidate> out = new ArrayList<>();
        java.net.DatagramSocket socket = null;
        try {
            socket = new java.net.DatagramSocket();
            socket.setBroadcast(true);
            byte[] payload = "{\"action\":\"discover\",\"v\":1}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            List<String> targets = new ArrayList<>();
            targets.add("255.255.255.255");
            String bcast = Discovery.subnetBroadcast(savedIp);
            if (bcast != null) targets.add(bcast);
            targets.addAll(Discovery.subnetHosts(savedIp));
            for (String host : targets) {
                try {
                    socket.send(new java.net.DatagramPacket(payload,
                            payload.length,
                            java.net.InetAddress.getByName(host),
                            UdpChannel.PORT));
                } catch (Throwable ignored) {}
            }
            long deadline = System.currentTimeMillis() + 1800L;
            byte[] buf = new byte[1024];
            while (System.currentTimeMillis() < deadline) {
                int wait = (int) Math.max(50L,
                        deadline - System.currentTimeMillis());
                socket.setSoTimeout(wait);
                java.net.DatagramPacket pkt =
                        new java.net.DatagramPacket(buf, buf.length);
                try {
                    socket.receive(pkt);
                } catch (Throwable timeout) {
                    break;
                }
                String from = pkt.getAddress() == null ? ""
                        : pkt.getAddress().getHostAddress();
                String json = new String(pkt.getData(), pkt.getOffset(),
                        pkt.getLength(),
                        java.nio.charset.StandardCharsets.UTF_8);
                Discovery.Candidate c = Discovery.parseReply(from, json);
                if (c != null) {
                    boolean dup = false;
                    for (Discovery.Candidate e : out) {
                        if (e.deviceId.equals(c.deviceId)
                                && e.ip.equals(c.ip)) dup = true;
                    }
                    if (!dup) out.add(c);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (socket != null) socket.close();
        }
        return out;
    }

    private void testWifi() {
        saveWifiPrefs();
        final String ip = wifiIp(), token = wifiToken();
        wifiShow("Wi-Fi: testando " + ip + "…");
        new Thread(new Runnable() {
            @Override public void run() {
                WifiChannel.Result health = WifiChannel.request(
                        ip, null, "GET", "/health", null);
                if (!health.ok()) {
                    wifiShow("Wi-Fi: projetor não respondeu em " + ip
                            + "; procurando na rede…");
                    ensureProjectorReachable(true);
                    return;
                }
                JSONObject h = health.json();
                rememberDeviceId(h.optString("device_id", ""));
                WifiChannel.Result st = WifiChannel.request(
                        ip, token, "GET", "/status?lite=1", null);
                if (!st.ok()) {
                    wifiShow("Wi-Fi: projetor vivo (Jarvis "
                            + h.optString("version_name", "?")
                            + ") mas status falhou HTTP " + st.code
                            + " " + st.error + " — confira o token");
                    return;
                }
                showBothSides("Wi-Fi OK · Jarvis "
                        + h.optString("version_name", "?") + "\n"
                        + WifiChannel.summarizeBluetooth(st.json()),
                        WifiChannel.bondedNamed(st.json(), "Redmi 12"));
            }
        }).start();
    }

    private void sendDiagnostic() { sendDiagnostic(false); }
    private void sendDiagnostic(final boolean auto) {
        saveWifiPrefs();
        final String ip = wifiIp(), token = wifiToken();
        wifiShow("Wi-Fi: enviando diagnóstico…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject payload = WifiChannel.action("companion_diagnostic");
                    payload.put("app_version", auto ? "3.5-auto-disconnect" : "3.5");
                    payload.put("status", statusView == null ? ""
                            : statusView.getText().toString());
                    payload.put("stats", statsView == null ? ""
                            : statsView.getText().toString());
                    payload.put("hid_registered", HidMouseBridge.isRegistered());
                    payload.put("hid_connected", HidMouseBridge.isConnected());
                    payload.put("usage", HidMouseBridge.usageSnapshot());
                    // Old launcher truncates history to 600 chars, so
                    // put the usage summary first where it survives.
                    String hist = HidMouseBridge.usageSnapshot() + "\n"
                            + HidMouseBridge.history();
                    // 5000: com status/stats/usage e o escape JSON,
                    // o corpo inteiro fica abaixo dos 8 KiB dos
                    // Launchers antigos (413 body_too_large em
                    // 30/12/2026 com o teto anterior de 8000).
                    payload.put("history", hist.length() > 5000
                            ? hist.substring(hist.length() - 5000) : hist);
                    payload.put("phone_bond", phoneBondState());
                    WifiChannel.Result r = WifiChannel.cmd(ip, token, payload);
                    if (r.ok()) {
                        wifiShow("Diagnóstico recebido pelo projetor.\n"
                                + WifiChannel.summarizeBluetooth(r.json()));
                    } else {
                        wifiShow("Diagnóstico ERRO HTTP " + r.code
                                + " " + r.error + " " + r.body);
                    }
                } catch (Throwable t) {
                    wifiShow("Diagnóstico ERRO: "
                            + Diag.summarize("enviar diagnóstico", t));
                }
            }
        }).start();
    }

    /**
     * Two-handed repair: register HID + stay discoverable on the
     * phone, then ask the projector over Wi-Fi to forget/discover/
     * pair this phone right now, while the HID service exists.
     * Falls back to orchestrating the v4.26 bluetooth_* actions
     * client-side if the projector predates companion_repair.
     */
    private void repairViaWifi() {
        saveWifiPrefs();
        try {
            bluetoothStartedByUser = true;
            bridgeTouched = true;
            pendingConnect = false;
            if (statusView != null) statusView.setText(
                    "re-pareando a duas mãos: HID + visível + pedido Wi-Fi");
            ensurePermissionsThenStart();
            // Forget BOTH sides: phone here, projector via Wi-Fi
            // companion_repair (forget/discover/pair in sequence).
            final String forgot = forgetPhoneBond();
            wifiShow(forgot + " — projetor esquece o lado dele pelo Wi-Fi");
            Intent discoverable = new Intent(
                    BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
            discoverable.putExtra(
                    BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300);
            startActivity(discoverable);
        } catch (Throwable t) {
            recordError("re-parear Wi-Fi", t);
        }
        final String ip = wifiIp(), token = wifiToken();
        wifiShow("Wi-Fi: aguardando visibilidade e pedindo re-pareamento…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(4000);
                    JSONObject payload = WifiChannel.action("companion_repair");
                    payload.put("name", "Redmi 12");
                    WifiChannel.Result r = WifiChannel.cmd(ip, token, payload);
                    if (r.ok() && r.json().optBoolean("ok", false)) {
                        wifiShow("Projetor aceitou re-parear. Acompanhando…\n"
                                + WifiChannel.summarizeBluetooth(r.json()));
                        pollRepair(ip, token);
                        return;
                    }
                    wifiShow("companion_repair indisponível (HTTP " + r.code
                            + "); orquestrando bluetooth_* pelo Wi-Fi…");
                    repairFallback(ip, token);
                } catch (Throwable t) {
                    wifiShow("Re-pareamento Wi-Fi ERRO: "
                            + Diag.summarize("re-parear Wi-Fi", t));
                }
            }
        }).start();
    }

    private void pollRepair(final String ip, final String token) {
        for (int i = 0; i < 25; i++) {
            try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
            WifiChannel.Result r = WifiChannel.cmd(ip, token,
                    WifiChannel.action("companion_status"));
            if (!r.ok()) {
                wifiShow("Acompanhando re-pareamento: HTTP " + r.code
                        + " " + r.error);
                continue;
            }
            JSONObject j = r.json();
            wifiShow(WifiChannel.summarizeBluetooth(j));
            if (WifiChannel.bondedNamed(j, "Redmi 12")) {
                runOnUiThread(new Runnable() {
                    @Override public void run() { connectProjector(); }
                });
                return;
            }
            String state = j.optString("repair_state", "");
            if (state.startsWith("error")) return;
        }
        wifiShow("Re-pareamento demorou; toque em TESTAR WI-FI para ver o estado");
    }

    private void repairFallback(String ip, String token) throws Exception {
        JSONObject forget = WifiChannel.action("bluetooth_forget");
        forget.put("name", "Redmi 12");
        WifiChannel.cmd(ip, token, forget);
        Thread.sleep(3000);
        WifiChannel.cmd(ip, token, WifiChannel.action("bluetooth_discover"));
        boolean found = false;
        for (int i = 0; i < 10 && !found; i++) {
            Thread.sleep(3000);
            WifiChannel.Result st = WifiChannel.cmd(ip, token,
                    WifiChannel.action("bluetooth_status"));
            if (st.ok()) {
                wifiShow(WifiChannel.summarizeBluetooth(st.json()));
                found = WifiChannel.discoveredNamed(st.json(), "Redmi 12")
                        || WifiChannel.bondedNamed(st.json(), "Redmi 12");
            }
        }
        if (!found) {
            wifiShow("Redmi 12 não apareceu na descoberta do projetor; "
                    + "confirme visibilidade e tente de novo");
            return;
        }
        JSONObject pair = WifiChannel.action("bluetooth_pair");
        pair.put("name", "Redmi 12");
        WifiChannel.Result pr = WifiChannel.cmd(ip, token, pair);
        wifiShow("Pareamento pedido pelo Wi-Fi (HTTP " + pr.code + ").\n"
                + WifiChannel.summarizeBluetooth(pr.json()));
        pollRepair(ip, token);
    }

    private void connectProjector() {
        bluetoothStartedByUser = true;
        try {
            if (!bluetoothPermissionsGranted()) {
                pendingConnect = true;
                ensurePermissionsThenStart();
                return;
            }
            if (!HidMouseBridge.isRegistered()) {
                pendingConnect = true;
                if (statusView != null) {
                    statusView.setText("\u25CF Bluetooth registrando\u2026");
                }
                startHid();
                return;
            }
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) {
                pendingConnect = false;
                if (statusView != null) statusView.setText("ERRO: Bluetooth indisponível neste aparelho");
                return;
            }
            if (!adapter.isEnabled()) {
                pendingConnect = false;
                if (statusView != null) statusView.setText("ERRO: ligue o Bluetooth do celular");
                return;
            }
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            BluetoothDevice projector = null;
            StringBuilder found = new StringBuilder();
            if (bonded != null) {
                for (BluetoothDevice device : bonded) {
                    String name = HidMouseBridge.safeName(device);
                    if (found.length() > 0) found.append(", ");
                    found.append(name);
                    if ("HY320mini".equalsIgnoreCase(name.trim())) {
                        projector = device;
                    }
                }
            }
            if (projector == null) {
                pendingConnect = false;
                if (statusView != null) {
                    statusView.setText("ERRO: HY320mini não está pareado neste celular"
                            + (found.length() == 0
                                    ? " (nenhum aparelho pareado)"
                                    : " (pareados: " + found + ")"));
                }
                return;
            }
            pendingConnect = false;
            if (statusView != null) statusView.setText("\u25CF Bluetooth conectando HY320mini\u2026");
            if (!HidMouseBridge.connect(projector) && statusView != null) {
                statusView.setText("\u25CF Bluetooth reconectando\u2026");
            }
        } catch (Throwable t) {
            pendingConnect = false;
            recordError("conectar HY320mini", t);
            if (statusView != null) {
                statusView.setText("ERRO: " + Diag.summarize("conectar HY320mini", t));
            }
        }
    }

    // ------------------------------------- v5.0 tutorial interativo
    // Coach mark sobre a UI real: anel pulsante no botao certo +
    // cartao com explicacao curta. O overlay nao bloqueia toques
    // (so o cartao recebe), entao as tarefas praticas sao feitas
    // nos botoes de verdade e nenhum botao existente muda.

    private void loadTutorialState() {
        if (tutorialState != null) return;
        try {
            SharedPreferences prefs =
                    getSharedPreferences("tutorial", MODE_PRIVATE);
            tutorialState = new Tutorial.State(
                    prefs.getInt("step", 0),
                    prefs.getBoolean("seen", false),
                    prefs.getBoolean("done", false));
        } catch (Throwable t) {
            tutorialState = new Tutorial.State();
        }
    }

    private void saveTutorialState() {
        if (tutorialState == null) return;
        try {
            getSharedPreferences("tutorial", MODE_PRIVATE).edit()
                    .putInt("step", tutorialState.index)
                    .putBoolean("seen", tutorialState.seen)
                    .putBoolean("done", tutorialState.done)
                    .apply();
        } catch (Throwable ignored) {}
        updateTutorialSettingsLabel();
    }

    private void updateTutorialSettingsLabel() {
        if (tutorialSettingsButton == null) return;
        loadTutorialState();
        if (tutorialState.inProgress()) {
            tutorialSettingsButton.setText(
                    "▶ Continuar tutorial (passo "
                    + (tutorialState.index + 1) + " de "
                    + Tutorial.stepCount() + ")");
        } else if (tutorialState.done) {
            tutorialSettingsButton.setText(
                    "▶ Tutorial interativo (rever)");
        } else {
            tutorialSettingsButton.setText("▶ Tutorial interativo");
        }
    }

    private boolean tutorialVisible() {
        return tutorialOverlay != null
                && tutorialOverlay.getVisibility() == View.VISIBLE;
    }

    private View buildTutorialOverlay() {
        tutorialOverlay = new FrameLayout(this);
        tutorialOverlay.setVisibility(View.GONE);
        tutorialOverlay.setClickable(false);
        tutorialOverlay.setFocusable(false);

        tutorialRing = new View(this);
        tutorialRing.setClickable(false);
        tutorialRing.setFocusable(false);
        GradientDrawable ringBg = new GradientDrawable();
        ringBg.setColor(Color.TRANSPARENT);
        ringBg.setCornerRadius(dp(18));
        ringBg.setStroke(dp(3), HUD_AMBER);
        tutorialRing.setBackground(ringBg);
        tutorialRing.setVisibility(View.GONE);
        tutorialOverlay.addView(tutorialRing,
                new FrameLayout.LayoutParams(dp(60), dp(60)));

        tutorialChip = new TextView(this);
        tutorialChip.setText("👇 toque aqui");
        tutorialChip.setTextSize(15);
        tutorialChip.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        tutorialChip.setTextColor(HUD_DARK_TEXT);
        tutorialChip.setBackground(rounded(
                HUD_AMBER, HUD_AMBER, 14));
        tutorialChip.setPadding(dp(10), dp(5), dp(10), dp(5));
        tutorialChip.setClickable(false);
        tutorialChip.setFocusable(false);
        tutorialChip.setVisibility(View.GONE);
        tutorialOverlay.addView(tutorialChip,
                new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT));

        tutorialCard = new LinearLayout(this);
        tutorialCard.setOrientation(LinearLayout.VERTICAL);
        tutorialCard.setBackground(rounded(HUD_PANEL,
                HUD_MINT, 20));
        tutorialCard.setPadding(dp(16), dp(12), dp(16), dp(12));
        tutorialCard.setClickable(true);
        tutorialCard.setContentDescription("Tutorial do Jarvis");

        tutorialProgressLabel = label("", 13,
                HUD_MINT);
        tutorialCard.addView(tutorialProgressLabel);
        tutorialProgress = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        tutorialProgress.setMax(100);
        tutorialCard.addView(tutorialProgress,
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(8)));
        tutorialTitle = label("", 21, HUD_MINT);
        tutorialTitle.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        tutorialTitle.setAccessibilityLiveRegion(
                View.ACCESSIBILITY_LIVE_REGION_POLITE);
        tutorialCard.addView(tutorialTitle);
        tutorialBody = label("", 17, HUD_INK);
        tutorialBody.setLineSpacing(0, 1.15f);
        tutorialCard.addView(tutorialBody);

        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        tutorialPrevButton = button("◀ Voltar",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (tutorialSuccessPending) return;
                tutorialState.prev();
                saveTutorialState();
                renderTutorialStep();
            }
        });
        tutorialPrevButton.setContentDescription(
                "Voltar ao passo anterior do tutorial");
        nav.addView(tutorialPrevButton, weight());
        Button repeatBtn = button("↺ Repetir",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (tutorialSuccessPending) return;
                tutorialState.restart();
                saveTutorialState();
                renderTutorialStep();
            }
        });
        repeatBtn.setContentDescription(
                "Repetir o tutorial do início");
        nav.addView(repeatBtn, weight());
        tutorialNextButton = button("Avançar ▶",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (tutorialSuccessPending) return;
                tutorialState.next();
                saveTutorialState();
                if (tutorialState.done) {
                    closeTutorial(false);
                    toast("Tutorial concluído. Bom filme! 🎉");
                } else {
                    renderTutorialStep();
                }
            }
        });
        tutorialNextButton.setContentDescription(
                "Avançar no tutorial");
        nav.addView(tutorialNextButton, weight());
        tutorialCard.addView(nav);

        Button skipBtn = button("Pular tutorial (continuo depois em Ajuda)",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (tutorialSuccessPending) return;
                closeTutorial(true);
            }
        });
        skipBtn.setTextSize(14);
        skipBtn.setContentDescription(
                "Pular o tutorial e usar o controle");
        tutorialCard.addView(skipBtn);

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.BOTTOM;
        cardLp.setMargins(dp(10), dp(10), dp(10), dp(10));
        tutorialOverlay.addView(tutorialCard, cardLp);
        return tutorialOverlay;
    }

    private void maybeAutoShowTutorial(final int attempt) {
        loadTutorialState();
        if (tutorialState == null || !tutorialState.shouldAutoShow()) {
            return;
        }
        boolean busy = claimInFlight || discoveryInFlight
                || (connectHelpOverlay != null
                        && connectHelpOverlay.getVisibility()
                                == View.VISIBLE);
        if (busy && attempt < 15) {
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    maybeAutoShowTutorial(attempt + 1);
                }
            }, 2000);
            return;
        }
        if (!busy) startTutorial(false);
    }

    private void startTutorial(boolean restart) {
        loadTutorialState();
        if (tutorialOverlay == null) return;
        if (restart || tutorialState.done) tutorialState.restart();
        tutorialState.seen = true;
        tutorialSuccessPending = false;
        saveTutorialState();
        tutorialOverlay.setVisibility(View.VISIBLE);
        renderTutorialStep();
    }

    private void closeTutorial(boolean skipped) {
        loadTutorialState();
        if (skipped) tutorialState.skipTutorial();
        tutorialSuccessPending = false;
        stopTutorialPulse();
        if (tutorialOverlay != null) {
            tutorialOverlay.setVisibility(View.GONE);
        }
        saveTutorialState();
    }

    private View tutorialTargetView(Tutorial.Target target) {
        switch (target) {
            case PRIMARY: return primaryButton;
            case SHORTCUTS: return shortcutsButton;
            case OK: return okButton;
            case VOLUME: return volPanel;
            case LASER: return pointButton;
            case HOME: return homeButton;
            case SETTINGS: return settingsButton;
            default: return null;
        }
    }

    private void renderTutorialStep() {
        if (!tutorialVisible() || tutorialState == null) return;
        // Coach marks apontam para a tela do controle.
        if (settingsOpen) showSettings(false);
        if (shortcutsOpen) showShortcuts(false);
        Tutorial.Step step = tutorialState.step();
        tutorialCard.setBackground(rounded(
                HUD_PANEL,
                HUD_MINT, 20));
        tutorialProgressLabel.setText("Tutorial · passo "
                + (tutorialState.index + 1) + " de "
                + Tutorial.stepCount());
        tutorialProgress.setProgress(tutorialState.progressPercent());
        tutorialTitle.setText(step.title);
        tutorialTitle.setTextColor(HUD_MINT);
        tutorialBody.setText(step.body);
        tutorialPrevButton.setEnabled(!tutorialState.isFirst());
        tutorialPrevButton.setAlpha(tutorialState.isFirst() ? 0.4f : 1f);
        tutorialNextButton.setText(tutorialState.isLast()
                ? "Concluir ✓"
                : step.isPractice() ? "Pular tarefa ▶" : "Avançar ▶");
        tutorialCard.setAlpha(0f);
        tutorialCard.setTranslationY(dp(24));
        tutorialCard.animate().alpha(1f).translationY(0)
                .setDuration(260).start();
        try {
            tutorialTitle.announceForAccessibility(
                    step.title + ". " + step.body);
        } catch (Throwable ignored) {}
        final View target = tutorialTargetView(step.target);
        tutorialOverlay.post(new Runnable() {
            @Override public void run() {
                positionTutorialRing(target);
            }
        });
    }

    private void positionTutorialRing(View target) {
        stopTutorialPulse();
        if (!tutorialVisible()) return;
        FrameLayout.LayoutParams cardLp =
                (FrameLayout.LayoutParams) tutorialCard.getLayoutParams();
        if (target == null || !target.isShown()
                || target.getWidth() == 0) {
            tutorialRing.setVisibility(View.GONE);
            tutorialChip.setVisibility(View.GONE);
            cardLp.gravity = Gravity.BOTTOM;
            tutorialCard.setLayoutParams(cardLp);
            return;
        }
        int[] overlayLoc = new int[2];
        int[] targetLoc = new int[2];
        tutorialOverlay.getLocationOnScreen(overlayLoc);
        target.getLocationOnScreen(targetLoc);
        int pad = dp(7);
        int x = targetLoc[0] - overlayLoc[0] - pad;
        int y = targetLoc[1] - overlayLoc[1] - pad;
        int w = target.getWidth() + pad * 2;
        int h = target.getHeight() + pad * 2;
        FrameLayout.LayoutParams ringLp =
                new FrameLayout.LayoutParams(w, h);
        ringLp.setMargins(x, y, 0, 0);
        tutorialRing.setLayoutParams(ringLp);
        tutorialRing.setVisibility(View.VISIBLE);

        tutorialChip.measure(
                View.MeasureSpec.makeMeasureSpec(0,
                        View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0,
                        View.MeasureSpec.UNSPECIFIED));
        int chipW = tutorialChip.getMeasuredWidth();
        int chipH = tutorialChip.getMeasuredHeight();
        int overlayW = tutorialOverlay.getWidth();
        int overlayH = tutorialOverlay.getHeight();
        int chipX = Math.max(dp(6), Math.min(
                x + w / 2 - chipW / 2, overlayW - chipW - dp(6)));
        int chipY = y + h + dp(6);
        if (chipY + chipH > overlayH - dp(6)) chipY = y - chipH - dp(6);
        FrameLayout.LayoutParams chipLp =
                new FrameLayout.LayoutParams(chipW, chipH);
        chipLp.setMargins(chipX, Math.max(dp(6), chipY), 0, 0);
        tutorialChip.setLayoutParams(chipLp);
        tutorialChip.setVisibility(View.VISIBLE);

        // Cartao longe do alvo: se o cartao embaixo cobriria o
        // botao destacado, ele sobe para o topo.
        int cardH = tutorialCard.getHeight();
        cardLp.gravity = (cardH > 0
                && y + h > overlayH - cardH - dp(20))
                ? Gravity.TOP : Gravity.BOTTOM;
        tutorialCard.setLayoutParams(cardLp);
        startTutorialPulse();
    }

    private void startTutorialPulse() {
        stopTutorialPulse();
        tutorialPulseX = ObjectAnimator.ofFloat(
                tutorialRing, "scaleX", 1f, 1.07f);
        tutorialPulseY = ObjectAnimator.ofFloat(
                tutorialRing, "scaleY", 1f, 1.07f);
        tutorialChipPulse = ObjectAnimator.ofFloat(
                tutorialChip, "alpha", 1f, 0.45f);
        ObjectAnimator[] all = {tutorialPulseX, tutorialPulseY,
                tutorialChipPulse};
        for (ObjectAnimator a : all) {
            a.setDuration(520);
            a.setRepeatCount(ValueAnimator.INFINITE);
            a.setRepeatMode(ValueAnimator.REVERSE);
            a.start();
        }
    }

    private void stopTutorialPulse() {
        ObjectAnimator[] all = {tutorialPulseX, tutorialPulseY,
                tutorialChipPulse};
        for (ObjectAnimator a : all) {
            if (a != null) a.cancel();
        }
        tutorialPulseX = null;
        tutorialPulseY = null;
        tutorialChipPulse = null;
        if (tutorialRing != null) {
            tutorialRing.setScaleX(1f);
            tutorialRing.setScaleY(1f);
        }
        if (tutorialChip != null) tutorialChip.setAlpha(1f);
    }

    /** Tarefa pratica feita no botao real: confirma e avanca. */
    private void tutorialOnAction(final Tutorial.Action action) {
        if (!tutorialVisible() || tutorialSuccessPending
                || tutorialState == null) {
            return;
        }
        if (tutorialState.step().action != action) return;
        tutorialSuccessPending = true;
        stopTutorialPulse();
        tutorialRing.setVisibility(View.GONE);
        tutorialChip.setVisibility(View.GONE);
        tutorialCard.setBackground(rounded(
                HUD_PANEL,
                HUD_MINT, 20));
        tutorialTitle.setText("✓ Isso! Você conseguiu!");
        tutorialTitle.setTextColor(HUD_MINT);
        tutorialBody.setText("Muito bem. Vamos ao próximo passo…");
        tutorialCard.performHapticFeedback(
                HapticFeedbackConstants.KEYBOARD_TAP);
        try {
            tutorialTitle.announceForAccessibility(
                    "Isso! Você conseguiu!");
        } catch (Throwable ignored) {}
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                tutorialSuccessPending = false;
                if (!tutorialVisible()) return;
                tutorialState.onAction(action);
                saveTutorialState();
                if (tutorialState.done) {
                    closeTutorial(false);
                } else {
                    renderTutorialStep();
                }
            }
        }, 1200);
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    // --------------------------------------------------------- sensor

    /** Posicao base do laser, definida UMA vez: a pose do
     *  celular apontando para o centro da tela. Fica salva e
     *  sobrevive a fechar o app; ligar/desligar a mira nunca
     *  recalibra. So redefine pelo botao em Configuracoes. */
    private boolean defineLaserBase() {
        LaserMath.Quat base;
        if (recentQuats.size() >= 3) {
            base = LaserMath.Calibration.fromSamples(
                    new ArrayList<>(recentQuats)).q0;
        } else if (lastQuat != null) {
            base = lastQuat;
        } else {
            return false;
        }
        calibration = new LaserMath.Calibration(base);
        try {
            getSharedPreferences("laser", MODE_PRIVATE).edit()
                    .putFloat("base_x", (float) base.x)
                    .putFloat("base_y", (float) base.y)
                    .putFloat("base_z", (float) base.z)
                    .putFloat("base_w", (float) base.w)
                    .putBoolean("base_ok", true)
                    .apply();
        } catch (Throwable ignored) {}
        hasAccepted = false;
        pendingCount = 0;
        oneEuro.reset();
        laserOffsetX = 0; laserOffsetY = 0;
        if (laserOn) syncLaserToCurrentPose();
        return true;
    }

    private void loadLaserBase() {
        try {
            SharedPreferences prefs =
                    getSharedPreferences("laser", MODE_PRIVATE);
            if (!prefs.getBoolean("base_ok", false)) return;
            calibration = new LaserMath.Calibration(new LaserMath.Quat(
                    prefs.getFloat("base_x", 0),
                    prefs.getFloat("base_y", 0),
                    prefs.getFloat("base_z", 0),
                    prefs.getFloat("base_w", 1)));
        } catch (Throwable ignored) {}
    }

    /** Aponta ja para onde o celular esta em relacao a base,
     *  sem salto no acumulador HID. */
    private void syncLaserToCurrentPose() {
        if (calibration == null || lastQuat == null
                || sensBar == null) return;
        double[] yp = LaserMath.yawPitch(calibration, lastQuat);
        double sens = sensBar.getProgress() + 10;
        double[] target = normalLaserTarget(yp[0], yp[1], sens);
        frozenX = target[0]; frozenY = target[1];
        accumulator.syncTo(frozenX, frozenY);
        queuedDx = queuedDy = 0;
        pointerParked = false;
        pointerEstimateX = (int) Math.round(frozenX * 1023);
        pointerEstimateY = (int) Math.round(frozenY * 599);
        JSONObject o = WifiChannel.action("laser_move");
        try {
            o.put("x", frozenX); o.put("y", frozenY);
            o.put("smooth", 0);
        } catch (Exception ignored) {}
        wifiCmd(o);
    }

    /**
     * Botao Laser no padrao visual dos vizinhos (mesma posicao e
     * geometria da barra). Estado ativo nao depende de cor: o
     * rotulo muda ("Laser ligado"/"Laser fino") junto do fundo
     * destacado.
     */
    private void updateLaserButton() {
        if (pointButton == null) return;
        if (fineHeld) {
            pointButton.setText("Laser fino");
            pointButton.setTextColor(HUD_DARK_TEXT);
            pointButton.setBackground(rounded(
                    HUD_AMBER,
                    HUD_INK, 14));
        } else if (laserOn) {
            pointButton.setText("Laser ligado");
            pointButton.setTextColor(HUD_DARK_TEXT);
            pointButton.setBackground(rounded(
                    HUD_MINT,
                    HUD_INK, 14));
        } else {
            pointButton.setText("Laser");
            pointButton.setTextColor(HUD_INK);
            pointButton.setBackground(buttonBg(
                    HUD_PANEL, HUD_PRESSED));
        }
    }

    /** Toque no vermelho: liga a mira sem segurar; toque de
     *  novo desliga e congela onde esta. Nunca clica e nunca
     *  redefine a base (exceto a primeira vez, sem base). */
    private void toggleLaser() {
        startSensorByUser();
        if (laserOn) {
            laserOn = false;
            HidMouseBridge.noteUsageEvent("laser_end", "");
            flushQueued();
            pointerEstimateX = (int) Math.round(frozenX * 1023);
            pointerEstimateY = (int) Math.round(frozenY * 599);
            notePointerActivity();
            updateLaserButton();
            if (statusView != null) statusView.setText(
                    "laser desligado \u2014 ponteiro congelado onde esta");
            tutorialOnAction(Tutorial.Action.LASER);
            return;
        }
        if (calibration == null) {
            // Primeira vez: a pose atual vira a base (uma vez).
            if (!defineLaserBase()) {
                toast("Sensor ligando; mexa o celular e toque de novo");
                return;
            }
            toast("Posicao base definida: esta pose e o centro");
        }
        laserOn = true;
        HidMouseBridge.noteUsageEvent("laser_start", "");
        restorePointerIfParked();
        notePointerActivity();
        oneEuro.reset();
        hasAccepted = false;
        pendingCount = 0;
        syncLaserToCurrentPose();
        updateLaserButton();
        if (statusView != null) statusView.setText(
                "laser ligado \u2014 mova o celular, toque em Laser para congelar");
        tutorialOnAction(Tutorial.Action.LASER);
    }

    /** Alvo normal: pose relativa a base fixa + offset que o
     *  modo fino deixou (para soltar o fino sem pulo). */
    private double[] normalLaserTarget(double yawDeg, double pitchDeg,
                                       double sens) {
        double[] t = LaserMath.laserTarget(
                yawDeg, pitchDeg, sens, invX, invY);
        return new double[]{
                LaserMath.clamp01(t[0] + laserOffsetX),
                LaserMath.clamp01(t[1] + laserOffsetY)};
    }

    private final Runnable fineHoldRunnable = new Runnable() {
        @Override public void run() { enterFineMode(); }
    };

    /** Segurar o vermelho: modo fino lento em volta do alvo
     *  atual, para acertar detalhe dificil. Funciona com a mira
     *  ligada ou desligada; soltar congela/volta sem pulo. */
    private void enterFineMode() {
        startSensorByUser();
        if (calibration == null && !defineLaserBase()) {
            toast("Sensor ligando; mexa o celular e segure de novo");
            return;
        }
        if (lastQuat == null) {
            toast("Sensor ligando; mexa o celular e segure de novo");
            return;
        }
        fineWasOn = laserOn;
        fineHeld = true;
        fineAnchorCal = new LaserMath.Calibration(lastQuat);
        fineAnchorX = frozenX;
        fineAnchorY = frozenY;
        oneEuro.reset();
        hasAccepted = false;
        pendingCount = 0;
        restorePointerIfParked();
        notePointerActivity();
        updateLaserButton();
        HidMouseBridge.noteUsageEvent("laser_fine_start", "");
        if (statusView != null) statusView.setText(
                "modo fino \u2014 mova devagar, solte para congelar aqui");
    }

    private void exitFineMode() {
        fineHeld = false;
        flushQueued();
        oneEuro.reset();
        hasAccepted = false;
        pendingCount = 0;
        // Offset: a mira normal continua de onde o fino parou,
        // sem pular de volta para a pose absoluta.
        if (calibration != null && lastQuat != null
                && sensBar != null) {
            double[] yp = LaserMath.yawPitch(calibration, lastQuat);
            double sens = sensBar.getProgress() + 10;
            double[] normal = LaserMath.laserTarget(
                    yp[0], yp[1], sens, invX, invY);
            laserOffsetX = frozenX - normal[0];
            laserOffsetY = frozenY - normal[1];
        }
        pointerEstimateX = (int) Math.round(frozenX * 1023);
        pointerEstimateY = (int) Math.round(frozenY * 599);
        notePointerActivity();
        updateLaserButton();
        HidMouseBridge.noteUsageEvent("laser_fine_end", "");
        if (statusView != null) statusView.setText(fineWasOn
                ? "laser ligado \u2014 mova o celular, toque em Laser para congelar"
                : "laser desligado \u2014 ponteiro congelado onde esta");
    }

    private void startCalibration() {
        if (!sensorStartedByUser) startSensorByUser();
        // Physically center the real pointer first: the accumulator
        // assumes center, so calibrating with the pointer elsewhere
        // left a permanent offset.
        centerPointer();
        if (lastQuat == null) {
            toast("Sensor ligando; mexa o celular e toque em Calibrar de novo");
            return;
        }
        calSamples = new ArrayList<>();
        calStartMs = System.currentTimeMillis();
        toast("Ponteiro no centro. Segure apontando para o centro…");
    }

    private void finishCalibration() {
        calibration = LaserMath.Calibration.fromSamples(calSamples);
        calSamples = null;
        hasAccepted = false;
        pendingCount = 0;
        oneEuro.reset();
        accumulator.recenter();
        queuedDx = queuedDy = 0;
        toast("Centro calibrado. Mova como um laser."); updatePrimary(); if (statusView != null) statusView.setText("conectado — aponte como um laser");
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
      try {
        float[] v = event.values;
        if (v.length < 3) return;
        double x = v[0], y = v[1], z = v[2];
        double w;
        if (v.length >= 4) {
            w = v[3];
        } else {
            double rest = 1.0 - x*x - y*y - z*z;
            w = rest > 0 ? Math.sqrt(rest) : 0;
        }
        LaserMath.Quat q = new LaserMath.Quat(x, y, z, w);
        lastQuat = q;
        recentQuats.addLast(q);
        while (recentQuats.size() > 12) recentQuats.removeFirst();
        sensorEvents++;
        long now = System.currentTimeMillis();

        if (calSamples != null) {
            calSamples.add(q);
            if (calSamples.size() >= 60 || now - calStartMs >= 900) {
                if (calSamples.size() >= 10
                        && LaserMath.calibrationSpreadDeg(calSamples) > 2.5) {
                    calSamples = null;
                    toast("Mão mexeu na calibração; segure firme e calibre de novo");
                } else if (calSamples.size() >= 3) finishCalibration();
                else {
                    calSamples = null;
                    toast("Poucas amostras; calibre de novo");
                }
            }
            return;
        }
        if (calibration == null) return;
        if (!laserOn && !fineHeld) return; // desligado, congela

        double[] yp = LaserMath.yawPitch(calibration, q);
        double dxDeg = yp[0], dyDeg = yp[1];

        // Outlier gate, same shape as the web page: a jump needs
        // three consistent samples before it is believed.
        if (hasAccepted) {
            long dt = now - acceptedT;
            if (dt >= 0 && dt < 250) {
                double jump = Math.hypot(dxDeg - acceptedX, dyDeg - acceptedY);
                double allowed = 3 + 0.22 * dt;
                if (jump > allowed) {
                    if (now - pendingT < 250
                            && Math.hypot(dxDeg - pendingX, dyDeg - pendingY) < 3) {
                        pendingCount++;
                    } else {
                        pendingX = dxDeg; pendingY = dyDeg;
                        pendingT = now; pendingCount = 1;
                    }
                    if (pendingCount < 3) return;
                    oneEuro.reset();
                } else {
                    pendingCount = 0;
                }
            }
        }
        acceptedX = dxDeg; acceptedY = dyDeg; acceptedT = now;
        hasAccepted = true;

        double sens = sensBar.getProgress() + 10;
        double[] target;
        if (fineHeld && fineAnchorCal != null) {
            // Modo fino: delta lento a partir da pose onde o
            // segurar comecou, em volta do alvo ancorado.
            double[] dyp = LaserMath.yawPitch(fineAnchorCal, q);
            double[] f = oneEuro.filter(dyp[0], dyp[1], now,
                    smoothBar.getProgress());
            target = LaserMath.fineTarget(fineAnchorX, fineAnchorY,
                    f[0], f[1], invX, invY);
        } else {
            double[] f = oneEuro.filter(dxDeg, dyDeg, now,
                    smoothBar.getProgress());
            // Mira normal: pose atual relativa a base fixa.
            // v4.9: ganho horizontal maior (yaw borda em
            // sens*0.55, zona morta yaw menor).
            target = normalLaserTarget(f[0], f[1], sens);
        }
        double normX = target[0];
        double normY = target[1];
        frozenX = normX; frozenY = normY;
        int[] delta = accumulator.deltaTo(normX, normY);
        queuedDx += delta[0];
        queuedDy += delta[1];
        if (now - lastReportMs >= REPORT_MIN_INTERVAL_MS) flushQueued();
        else {
            handler.removeCallbacks(flushRunnable);
            handler.postDelayed(flushRunnable, REPORT_MIN_INTERVAL_MS);
        }
      } catch (Throwable ignored) {}
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private final Runnable flushRunnable = new Runnable() {
        @Override public void run() { flushQueued(); }
    };

    private void flushQueued() {
        if (queuedDx == 0 && queuedDy == 0) return;
        int dx = queuedDx, dy = queuedDy;
        queuedDx = queuedDy = 0;
        pointerEstimateX = Math.max(0, Math.min(1023,
                (int) Math.round(frozenX * 1023)));
        pointerEstimateY = Math.max(0, Math.min(599,
                (int) Math.round(frozenY * 599)));
        if (hidPointerSynced && HidMouseBridge.isConnected()) {
            HidMouseBridge.mouseMove(dx, dy);
        }
        lastReportMs = System.currentTimeMillis();
        restorePointerIfParked();
        notePointerActivity();
        JSONObject o = WifiChannel.action("laser_move");
        try {
            o.put("x", frozenX); o.put("y", frozenY); o.put("smooth", 0);
        } catch (Exception ignored) {}
        HidMouseBridge.noteUsage("laser_move");
        wifiCmd(o);
    }

    private void centerPointer() {
        frozenX = 0.5; frozenY = 0.5;
        pointerParked = false;
        pointerEstimateX = (int) (SCREEN_W / 2);
        pointerEstimateY = (int) (SCREEN_H / 2);
        notePointerActivity();
        accumulator.recenter();
        queuedDx = queuedDy = 0;
        hidPointerSynced = false;
        JSONObject o = WifiChannel.action("laser_move");
        try { o.put("x", 0.5); o.put("y", 0.5); o.put("smooth", 0); }
        catch (Exception ignored) {}
        wifiCmd(o);
        toast("Ponteiro centrado.");
    }

    private final Runnable statsTick = new Runnable() {
        @Override public void run() {
            try {
                long now = System.currentTimeMillis();
                double secs = Math.max(0.1, (now - statsWindowStartMs) / 1000.0);
                double sensorHz = (sensorEvents - statsSensorStart) / secs;
                long sent = bridgeTouched ? HidMouseBridge.reportsSent() : 0;
                long failed = bridgeTouched ? HidMouseBridge.reportsFailed() : 0;
                double reportHz = (sent - statsReportsStart) / secs;
                boolean hidNow = HidMouseBridge.isConnected();
                if (hidNow) drainHidQueue();
                else if (wasHidConnected) hidPointerSynced = false;
                updateHidStatus();
                if (wasHidConnected && !hidNow
                        && now - lastAutoDiagMs > 30000) {
                    lastAutoDiagMs = now;
                    HidMouseBridge.noteUsageEvent("auto_diagnostic", "disconnect");
                    sendDiagnostic(true);
                }
                wasHidConnected = hidNow;
                if (statsView != null) {
                    statsView.setText(String.format(
                            "sensor %.0f Hz · reports %.0f/s · enviados %d · falhas %d · %s",
                            sensorHz, reportHz, sent, failed,
                            calibration == null ? "sem calibração" : "calibrado"));
                }
                statsWindowStartMs = now;
                statsSensorStart = sensorEvents;
                statsReportsStart = sent;
            } catch (Throwable t) {
                recordError("estatísticas", t);
            }
            handler.postDelayed(this, 500);
        }
    };
}
