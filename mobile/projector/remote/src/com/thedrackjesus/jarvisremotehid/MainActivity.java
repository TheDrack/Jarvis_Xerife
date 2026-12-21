package com.thedrackjesus.jarvisremotehid;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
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
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.json.JSONObject;

/**
 * Phone companion: native gyro laser -> Bluetooth HID mouse.
 *
 * Same decoupled quaternion math as the v4.25 web laser, but the
 * sensor is read natively at high rate and reports go straight over
 * Bluetooth HID: real system pointer and real click on the
 * projector, no browser, no Wi-Fi, no TLS, no overlay spring.
 * Hold the phone upright (portrait) and point it like a laser.
 */
public class MainActivity extends Activity implements SensorEventListener {
    private static final double SCREEN_W = 1024;
    private static final double SCREEN_H = 600;
    private static final long REPORT_MIN_INTERVAL_MS = 16; // v3.7 UDP latest-wins ~60/s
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
    private boolean pointingHeld;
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
    private boolean settingsOpen;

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
        // v4.0/v4.1: D-pad/OK/clicks are Bluetooth HID first, with
        // Wi-Fi UDP fallback when HID stays down, so opening the
        // remote auto-connects to the already-paired HY320mini. The
        // UI is built first and Bluetooth starts delayed + guarded:
        // a Bluetooth fault can never lock the user out of the screen.
        handler.postDelayed(new Runnable() {
            @Override public void run() { autoConnectHid(); }
        }, 350);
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
                rotationSensor = sensorManager.getDefaultSensor(
                        Sensor.TYPE_GAME_ROTATION_VECTOR);
                if (rotationSensor == null) {
                    rotationSensor = sensorManager.getDefaultSensor(
                            Sensor.TYPE_ROTATION_VECTOR);
                }
                if (rotationSensor != null) sensorName = rotationSensor.getName();
            }
            if (sensorManager != null && rotationSensor != null) {
                sensorManager.registerListener(this, rotationSensor, 10000);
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
        if (bluetoothStartedByUser) registerBondReceiver();
        if (sensorStartedByUser) startSensorByUser();
        // Returning to the remote re-asserts the HID connection; the
        // bridge/FGS make this idempotent when already connected.
        handler.postDelayed(new Runnable() {
            @Override public void run() { autoConnectHid(); }
        }, 250);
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
        // v2.0: minimizing must not drop the pointer. Receiver and
        // sensor stay armed while the foreground service keeps the
        // process resident; only an explicit reset tears HID down.
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(statsTick);
        handler.removeCallbacks(pointerIdle);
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

    private String wifiIpAddr() {
        if (wifiIpView != null) return wifiIpView.getText().toString().trim();
        return getSharedPreferences("wifi", MODE_PRIVATE).getString("ip", "192.168.0.6");
    }
    private String wifiTokenValue() {
        if (wifiTokenView != null) return wifiTokenView.getText().toString().trim();
        return getSharedPreferences("wifi", MODE_PRIVATE).getString("token", "");
    }
    private void wifiCmd(final JSONObject payload) {
        final String ip = wifiIpAddr(), token = wifiTokenValue();
        String act = payload == null ? "" : payload.optString("action", "");
        if (act.startsWith("remote_") || act.startsWith("laser_")) {
            boolean move = act.endsWith("_move");
            UdpChannel.send(ip, token, payload, !move);
            wifiRouteOk = true;
            HidMouseBridge.noteFallback(act, true, 0, 0);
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
            if (pointingHeld || padDown) {
                // Holding the laser / finger on the pad is use, even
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

    @Override public void onBackPressed() {
        if (settingsOpen) { showSettings(false); return; }
        super.onBackPressed();
    }

    private void showSettings(boolean open) {
        settingsOpen = open;
        if (remotePage != null) remotePage.setVisibility(
                open ? View.GONE : View.VISIBLE);
        if (settingsPage != null) settingsPage.setVisibility(
                open ? View.VISIBLE : View.GONE);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable rounded(int fill, int stroke, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(dp(1), stroke);
        return g;
    }

    private StateListDrawable buttonBg(int fill, int pressed) {
        StateListDrawable st = new StateListDrawable();
        st.addState(new int[]{android.R.attr.state_pressed},
                rounded(pressed, Color.rgb(0, 200, 255), 16));
        st.addState(new int[]{},
                rounded(fill, Color.rgb(38, 68, 110), 16));
        return st;
    }

    // ------------------------------------------------------------- UI

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.rgb(10, 20, 42), Color.rgb(5, 9, 20)});
        root.setBackground(bg);
        root.setPadding(dp(14), dp(12), dp(14), dp(14));
        remotePage = new LinearLayout(this);
        remotePage.setOrientation(LinearLayout.VERTICAL);
        root.addView(remotePage);
        settingsPage = new LinearLayout(this);
        settingsPage.setOrientation(LinearLayout.VERTICAL);
        settingsPage.setVisibility(View.GONE);
        root.addView(settingsPage);

        // v3.1 header: conectar canto superior esquerdo, status no
        // meio, 3 pontos (configuracoes) canto superior direito.
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        primaryButton = button("\uD83D\uDD35 Bluetooth", new View.OnClickListener() {
            @Override public void onClick(View v) { primaryAction(); }
        });
        primaryButton.setTextSize(18);
        header.addView(primaryButton, weight());
        statusView = label("\u25CF desconectado", 15, Color.rgb(140, 220, 180));
        statusView.setGravity(Gravity.CENTER);
        statusView.setTypeface(Typeface.DEFAULT_BOLD);
        statusView.setPadding(dp(10), dp(10), dp(10), dp(10));
        statusView.setBackground(rounded(Color.rgb(10, 28, 48),
                Color.rgb(38, 68, 110), 20));
        header.addView(statusView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.6f));
        Button settingsBtn = button("\u22EE", new View.OnClickListener() {
            @Override public void onClick(View v) {
                showSettings(true);
            }
        });
        settingsBtn.setTextSize(26);
        header.addView(settingsBtn, weight());
        remotePage.addView(header);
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
                Color.rgb(0, 200, 255));
        setTitle.setTypeface(Typeface.DEFAULT_BOLD);
        setTitle.setGravity(Gravity.CENTER);
        setHeader.addView(setTitle, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f));
        setHeader.addView(spacer(), weight());
        settingsPage.addView(setHeader);
        statsView = label("", 13, Color.rgb(160, 185, 215));
        settingsPage.addView(statsView);
        diagView = label("", 12, Color.rgb(255, 170, 140));
        settingsPage.addView(diagView);
        settingsPanel = new LinearLayout(this);
        settingsPanel.setOrientation(LinearLayout.VERTICAL);
        settingsPage.addView(settingsPanel);

        // Laser/calibracao em configuracoes, sem poluir o controle.
        settingsPanel.addView(label("Laser: segure o ponto vermelho ao lado de Home/Voltar; soltar nao clica. Ponteiro some sozinho apos 4s sem touchpad/laser/clique e volta ao mover, sem desconectar.", 16,
                Color.rgb(0, 200, 255)));
        cornerButton = button("Calibrar cantos da proje\\u00E7\\u00E3o",
                new View.OnClickListener() {
            @Override public void onClick(View v) { cornerAction(); }
        });
        settingsPanel.addView(cornerButton);
        settingsPanel.addView(bigButton("Re-parear com o projetor", new View.OnClickListener() {
            @Override public void onClick(View v) { repairViaWifi(); }
        }));
        settingsPanel.addView(button("Registrar HID", new View.OnClickListener() {
            @Override public void onClick(View v) { ensurePermissionsThenStart(); }
        }));

        // v1.6 dual channel: Wi-Fi panel. Bluetooth carries the
        // pointer; Wi-Fi coordinates pairing/diagnostics with the
        // projector Jarvis so setup problems fix themselves.
        settingsPanel.addView(label("Canal Wi-Fi com o projetor (coordenação)",
                16, Color.rgb(0, 200, 255)));
        SharedPreferences wifiPrefs = getSharedPreferences("wifi", MODE_PRIVATE);
        wifiIpView = new EditText(this);
        wifiIpView.setText(wifiPrefs.getString("ip", "192.168.0.6"));
        wifiIpView.setHint("IP do projetor");
        wifiIpView.setTextColor(Color.WHITE);
        wifiIpView.setHintTextColor(Color.rgb(120, 145, 175));
        wifiIpView.setSingleLine(true);
        settingsPanel.addView(wifiIpView);
        wifiTokenView = new EditText(this);
        wifiTokenView.setText(wifiPrefs.getString("token", ""));
        wifiTokenView.setHint("Token do Jarvis (digite uma vez)");
        wifiTokenView.setTextColor(Color.WHITE);
        wifiTokenView.setHintTextColor(Color.rgb(120, 145, 175));
        wifiTokenView.setSingleLine(true);
        wifiTokenView.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        settingsPanel.addView(wifiTokenView);
        wifiView = label("Wi-Fi: não testado nesta sessão", 13,
                Color.rgb(160, 185, 215));
        settingsPanel.addView(wifiView);
        bondView = label("Pareamento dos dois lados: toque em TESTAR WI-FI",
                13, Color.rgb(255, 210, 140));
        settingsPanel.addView(bondView);
        settingsPanel.addView(label("Se o celular não mostrar o HY320mini pareado: "
                + "Configurações do celular > Bluetooth > HY320mini > "
                + "Esquecer/Desparear (se ele aparecer). Se não aparecer "
                + "lá, é assimetria de bond: use PEDIR RE-PAREAMENTO AO "
                + "PROJETOR, que esquece os dois lados e re-pareia "
                + "coordenado pelo Wi-Fi.",
                12, Color.rgb(120, 145, 175)));
        settingsPanel.addView(bigButton("TESTAR WI-FI", new View.OnClickListener() {
            @Override public void onClick(View v) { testWifi(); }
        }));
        settingsPanel.addView(bigButton("PEDIR RE-PAREAMENTO AO PROJETOR",
                new View.OnClickListener() {
            @Override public void onClick(View v) { repairViaWifi(); }
        }));
        settingsPanel.addView(button("Enviar diagnóstico", new View.OnClickListener() {
            @Override public void onClick(View v) { sendDiagnostic(); }
        }));
        settingsPanel.addView(button("Ficar visível para parear", new View.OnClickListener() {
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
        settingsPanel.addView(button("Limpar estado HID", new View.OnClickListener() {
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
        settingsPanel.addView(row);

        sensLabel = label("", 14, Color.WHITE);
        settingsPanel.addView(sensLabel);
        sensBar = new SeekBar(this);
        sensBar.setMax(50); // 10..60 degrees across the screen
        sensBar.setProgress(14); // 24 graus: alcança bordas sem girar demais
        sensBar.setOnSeekBarChangeListener(simpleListener());
        settingsPanel.addView(sensBar);

        smoothLabel = label("", 14, Color.WHITE);
        settingsPanel.addView(smoothLabel);
        smoothBar = new SeekBar(this);
        smoothBar.setMax(90);
        smoothBar.setProgress(35); // menos delay, filtro adaptativo segura jitter
        smoothBar.setOnSeekBarChangeListener(simpleListener());
        settingsPanel.addView(smoothBar);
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
        settingsPanel.addView(invRow);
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
        settingsPanel.addView(postureBtn);

        settingsPanel.addView(label("Sensor: " + sensorName
                + ". Sem calibração o ponteiro não se move. "
                + "Centrar ponteiro joga o cursor no canto e volta "
                + "metade da tela (a aceleração do Android pode "
                + "desviar; calibre com o ponteiro no centro).",
                12, Color.rgb(120, 145, 175)));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        return scroll;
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
        d1.addView(spacer(), weight());
        d1.addView(remoteBtn("\u25B2", "up", HidMouseBridge.KEY_UP, false), weight());
        d1.addView(spacer(), weight());
        dpad.addView(d1);
        LinearLayout d2 = new LinearLayout(this);
        d2.addView(remoteBtn("\u25C0", "left", HidMouseBridge.KEY_LEFT, false), weight());
        Button ok = remoteBtn("OK", "ok", HidMouseBridge.KEY_ENTER, false);
        ok.setTextSize(24);
        d2.addView(ok, weight());
        d2.addView(remoteBtn("\u25B6", "right", HidMouseBridge.KEY_RIGHT, false), weight());
        dpad.addView(d2);
        LinearLayout d3 = new LinearLayout(this);
        d3.addView(spacer(), weight());
        d3.addView(remoteBtn("\u25BC", "down", HidMouseBridge.KEY_DOWN, false), weight());
        d3.addView(spacer(), weight());
        dpad.addView(d3);
        top.addView(dpad, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 3f));
        LinearLayout vol = new LinearLayout(this);
        vol.setOrientation(LinearLayout.VERTICAL);
        vol.addView(remoteBtn("\uD83D\uDD0A +", "vol_up", HidMouseBridge.CONSUMER_VOL_UP, true));
        vol.addView(remoteBtn("\uD83D\uDD09 \u2212", "vol_down", HidMouseBridge.CONSUMER_VOL_DOWN, true));
        vol.addView(remoteBtn("\u23EF", "play_pause", HidMouseBridge.CONSUMER_PLAY_PAUSE, true));
        top.addView(vol, weight());
        panel.addView(top);

        // Home e Voltar.
        LinearLayout hv = new LinearLayout(this);
        hv.setOrientation(LinearLayout.HORIZONTAL);
        hv.addView(remoteBtn("\u2302 Home", "home", HidMouseBridge.CONSUMER_AC_HOME, true), weight());
        // Ponto vermelho estilo laser: segurar direciona o mouse
        // conforme move o celular; soltar NAO clica, so para.
        pointButton = button("\u25CF", null);
        pointButton.setTextColor(Color.rgb(255, 40, 40));
        pointButton.setTextSize(34);
        pointButton.setMinHeight(dp(56));
        pointButton.setBackground(rounded(Color.rgb(48, 10, 16),
                Color.rgb(255, 40, 40), 28));
        pointButton.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    if (calibration == null) { startCornerCalibration(); return true; }
                    startSensorByUser();
                    pointingHeld = true;
                    HidMouseBridge.noteUsageEvent("laser_start", "");
                    restorePointerIfParked();
                    notePointerActivity();
                    oneEuro.reset();
                    if (statusView != null) statusView.setText(
                            "laser ativo \u2014 aponte onde quer");
                } else if (e.getAction() == MotionEvent.ACTION_UP
                        || e.getAction() == MotionEvent.ACTION_CANCEL) {
                    pointingHeld = false;
                    HidMouseBridge.noteUsageEvent("laser_end", "");
                    flushQueued();
                    pointerEstimateX = (int) Math.round(frozenX * 1023);
                    pointerEstimateY = (int) Math.round(frozenY * 599);
                    notePointerActivity();
                    if (statusView != null) statusView.setText(
                            "laser parado \u2014 OK/clique clica onde esta");
                }
                return true;
            }
        });
        hv.addView(pointButton, weight());
        hv.addView(remoteBtn("\u21A9 Voltar", "back", HidMouseBridge.CONSUMER_AC_BACK, true), weight());
        panel.addView(hv);

        // Barra retangular abrir/fechar teclado.
        final LinearLayout keyboardPanel = new LinearLayout(this);
        keyboardPanel.setOrientation(LinearLayout.VERTICAL);
        keyboardPanel.setVisibility(View.GONE);
        final EditText typeView = new EditText(this);
        typeView.setHint("Digite para o projetor");
        typeView.setTextColor(Color.WHITE);
        typeView.setHintTextColor(Color.rgb(120, 145, 175));
        typeView.setTextSize(18);
        typeView.setPadding(dp(14), dp(12), dp(14), dp(12));
        typeView.setBackground(rounded(Color.rgb(10, 24, 44),
                Color.rgb(38, 68, 110), 14));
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
        panel.addView(button("\u2328 Teclado", new View.OnClickListener() {
            @Override public void onClick(View v) {
                keyboardPanel.setVisibility(
                        keyboardPanel.getVisibility() == View.VISIBLE
                                ? View.GONE : View.VISIBLE);
            }
        }));
        panel.addView(keyboardPanel);

        // Touchpad quadrado completo + barra de scroll vertical
        // no lado direito dele.
        LinearLayout padRow = new LinearLayout(this);
        padRow.setOrientation(LinearLayout.HORIZONTAL);
        final TextView pad = new TextView(this);
        pad.setText("TOUCHPAD\narraste no centro\nsegure as setas");
        pad.setTextSize(16);
        pad.setTextColor(Color.rgb(140, 220, 180));
        pad.setGravity(Gravity.CENTER);
        pad.setBackground(rounded(Color.rgb(10, 24, 44), Color.rgb(0, 140, 190), 22));
        int side = getResources().getDisplayMetrics().widthPixels - dp(14)*2 - dp(52) - dp(10);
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
            ab.setTextColor(Color.rgb(180, 240, 255));
            ab.setBackground(rounded(Color.argb(170, 16, 44, 80),
                    Color.rgb(0, 160, 210), 14));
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
        final TextView scrollBar = new TextView(this);
        scrollBar.setText("\u21C5");
        scrollBar.setTextSize(22);
        scrollBar.setTextColor(Color.rgb(140, 220, 180));
        scrollBar.setGravity(Gravity.CENTER);
        scrollBar.setBackground(rounded(Color.rgb(16, 34, 60), Color.rgb(38, 68, 110), 18));
        final float[] lastScroll = new float[1];
        scrollBar.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    HidMouseBridge.noteUsageEvent("scroll_start", "");
                    restorePointerIfParked();
                    notePointerActivity();
                    lastScroll[0] = e.getY();
                } else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                    float dy = e.getY() - lastScroll[0];
                    if (Math.abs(dy) >= 28f) {
                        remoteScroll(dy > 0 ? -1 : 1);
                        lastScroll[0] = e.getY();
                    }
                }
                return true;
            }
        });
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(dp(52), side);
        scrollLp.setMargins(0, 6, 0, 6);
        padRow.addView(scrollBar, scrollLp);
        panel.addView(padRow);

        // Cliques esquerdo e direito abaixo do touchpad.
        LinearLayout clicks = new LinearLayout(this);
        clicks.setOrientation(LinearLayout.HORIZONTAL);
        Button left = button("\uD83D\uDDB1 Esquerdo", new View.OnClickListener() {
            @Override public void onClick(View v) { remoteClick(1); }
        });
        left.setMinHeight(dp(64));
        clicks.addView(left, weight());
        Button right = button("\uD83D\uDDB1 Direito", new View.OnClickListener() {
            @Override public void onClick(View v) { remoteClick(2); }
        });
        right.setMinHeight(dp(64));
        clicks.addView(right, weight());
        panel.addView(clicks);
        return panel;
    }

    private View spacer() {
        TextView t = new TextView(this);
        t.setMinHeight(dp(58));
        return t;
    }

    private Button remoteBtn(String text, final String name,
                             final int usage, final boolean consumer) {
        Button b = button(text, new View.OnClickListener() {
            @Override public void onClick(View v) {
                remoteKey(name, usage, consumer);
            }
        });
        b.setTextSize(20);
        b.setMinHeight(dp(58));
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
        tv.setPadding(dp(4), dp(8), dp(4), dp(4));
        return tv;
    }

    private Button button(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(16);
        b.setTextColor(Color.WHITE);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        b.setBackground(buttonBg(Color.rgb(18, 38, 68),
                Color.rgb(0, 110, 160)));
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
        b.setTextSize(22);
        b.setMinHeight(dp(60));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(68));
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

    private void testWifi() {
        saveWifiPrefs();
        final String ip = wifiIp(), token = wifiToken();
        wifiShow("Wi-Fi: testando " + ip + "…");
        new Thread(new Runnable() {
            @Override public void run() {
                WifiChannel.Result health = WifiChannel.request(
                        ip, null, "GET", "/health", null);
                if (!health.ok()) {
                    wifiShow("Wi-Fi ERRO health HTTP " + health.code
                            + " " + health.error);
                    return;
                }
                JSONObject h = health.json();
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
                    payload.put("history", hist.length() > 8000
                            ? hist.substring(hist.length() - 8000) : hist);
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

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    // --------------------------------------------------------- sensor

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
        if (!pointingHeld) return; // soltou, congela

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

        double[] f = oneEuro.filter(dxDeg, dyDeg, now, smoothBar.getProgress());
        double normX, normY;
        if (corners != null && corners.valid()) {
            // Absolute pointing: where you aim is where it lands.
            double[] dz = LaserMath.dead2d(f[0], f[1]);
            double[] mapped = corners.map(dz[0], dz[1]);
            normX = LaserMath.snap(mapped[0]);
            normY = LaserMath.snap(mapped[1]);
            if (invX < 0) normX = 1 - normX;
            if (invY < 0) normY = 1 - normY;
        } else {
            double sens = sensBar.getProgress() + 10;
            double[] dz = LaserMath.dead2d(f[0], f[1]);
            normX = LaserMath.clamp01(
                    0.5 + invX * LaserMath.curve(dz[0], sens));
            normY = LaserMath.clamp01(
                    0.5 + invY * LaserMath.curve(dz[1], sens * 0.75));
        }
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
            o.put("x", frozenX); o.put("y", frozenY); o.put("smooth", 20);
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
