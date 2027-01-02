package com.thedrack.jarvismobile.remote;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.bluetooth.BluetoothHidDeviceAppQosSettings;
import android.bluetooth.BluetoothHidDeviceAppSdpSettings;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The phone registers as a real Bluetooth mouse (BluetoothHidDevice,
 * Android 9+). Crash-proof by contract: every entry point and every
 * stack callback catches Throwable and reports a readable status
 * instead of taking the companion down. Registration is explicit
 * (button / after permission grant), never a side effect that can
 * kill onCreate, and reset() clears all bridge state so a bad
 * registration can be retried without reinstalling.
 */
final class HidMouseBridge {
    interface Listener { void onStatus(String status); }

    // Combo descriptor (v1.9): ID 1 keyboard, ID 2 mouse, ID 3
    // consumer. Mouse-only (SUBCLASS1_MOUSE) made the HY320 host fall
    // into a legacy PIN pairing variant ("PIN ou senha incorretos");
    // a combo keyboard+mouse presents keyboard IO capability, so SSP
    // can use passkey confirmation / Just Works instead of PIN entry.
    private static final byte[] DESCRIPTOR = {
            // Keyboard
            0x05, 0x01, 0x09, 0x06, (byte) 0xA1, 0x01, (byte) 0x85, 0x01,
            0x05, 0x07, 0x19, (byte) 0xE0, 0x29, (byte) 0xE7, 0x15, 0x00,
            0x25, 0x01, 0x75, 0x01, (byte) 0x95, 0x08, (byte) 0x81, 0x02,
            (byte) 0x95, 0x01, 0x75, 0x08, (byte) 0x81, 0x03,
            0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x15, 0x00, 0x25, 0x65,
            0x75, 0x08, (byte) 0x95, 0x06, (byte) 0x81, 0x00,
            (byte) 0xC0,
            // Mouse
            0x05, 0x01, 0x09, 0x02, (byte) 0xA1, 0x01, (byte) 0x85, 0x02,
            0x09, 0x01, (byte) 0xA1, 0x00,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01,
            (byte) 0x95, 0x03, 0x75, 0x01, (byte) 0x81, 0x02,
            (byte) 0x95, 0x01, 0x75, 0x05, (byte) 0x81, 0x03,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38,
            0x15, (byte) 0x81, 0x25, 0x7F, 0x75, 0x08, (byte) 0x95, 0x03,
            (byte) 0x81, 0x06,
            (byte) 0xC0, (byte) 0xC0,
            // Consumer control
            0x05, 0x0C, 0x09, 0x01, (byte) 0xA1, 0x01, (byte) 0x85, 0x03,
            0x15, 0x00, 0x26, (byte) 0xFF, 0x03, 0x19, 0x00, 0x2A,
            (byte) 0xFF, 0x03, 0x75, 0x10, (byte) 0x95, 0x01,
            (byte) 0x81, 0x00, (byte) 0xC0,
    };

    private static BluetoothHidDevice hid;
    private static BluetoothDevice host;
    private static boolean registering;
    private static boolean registered;
    private static volatile String status = "desligado";
    private static volatile String lastError = "";
    private static Listener listener;
    private static final StringBuilder HISTORY = new StringBuilder();
    private static final AtomicLong reportsSent = new AtomicLong();
    private static final AtomicLong reportsFailed = new AtomicLong();
    // v3.5 usage/failure record: source-tagged counters + persistent
    // history, auto-sent over Wi-Fi on disconnect by RemotePageActivity.
    private static final UsageLog USAGE = new UsageLog();
    private static final Object REPORT_LOCK = new Object();
    private static long lastReportSentMs;
    private static long lastPersistMs;
    // v2.1/v3.6 stability (Linkpad/BlueSlate/AeroPad/PocketPad
    // lessons): foreground service owns proxy+registration; host
    // GET_REPORT/SET_REPORT are answered from current report state;
    // a slow idle keep-alive (current mouse buttons, zero delta,
    // only after 10s without any report) keeps picky hosts from
    // idling the virtual cable out; reconnect is anti-flap (a
    // connection only resets backoff after 30s stable). Desired
    // host persisted so a restarted service re-registers/reconnects.
    // Descriptor unchanged since v1.9 combo: no re-pairing needed.
    private static final byte[] lastKeyboardReport = new byte[8];
    private static final byte[] lastMouseReport = new byte[4];
    private static final byte[] lastConsumerReport = new byte[2];
    private static byte keyboardLeds;
    private static byte protocolMode = BluetoothHidDevice.PROTOCOL_REPORT_MODE;
    private static long connectedSinceMs;
    private static long lastDisconnectMs;
    private static int rapidDisconnects;
    private static final long KEEPALIVE_IDLE_MS = 10000;
    private static final Runnable KEEPALIVE = new Runnable() {
        @Override public void run() {
            try {
                if (hid == null || host == null || !registered) return;
                long idle = System.currentTimeMillis() - lastReportSentMs;
                if (lastReportSentMs != 0 && idle >= KEEPALIVE_IDLE_MS) {
                    byte buttons = lastMouseReport[0];
                    boolean ok = report(2, new byte[]{buttons, 0, 0, 0},
                            "idle_keepalive");
                    noteHistory("idle_keepalive ok=" + ok + " idle_ms=" + idle);
                }
                HANDLER.postDelayed(KEEPALIVE, KEEPALIVE_IDLE_MS);
            } catch (Throwable ignored) {}
        }
    };
    private static final Runnable STABLE = new Runnable() {
        @Override public void run() {
            if (host != null) {
                reconnectAttempt = 0;
                rapidDisconnects = 0;
                noteHistory("conexao HID estavel 30s; backoff zerado");
            }
        }
    };
    private static BluetoothDevice desiredHost;
    private static Context appContext;
    private static boolean wantRegistered;
    private static int reconnectAttempt;
    private static int reregisterAttempt;
    private static volatile int connectionState = BluetoothProfile.STATE_DISCONNECTED;
    private static final Executor CALLBACK_EXECUTOR =
            Executors.newSingleThreadExecutor();
    private static final Handler HANDLER = new Handler(Looper.getMainLooper());
    private static final long[] BACKOFF_MS = {500, 1000, 2000, 4000, 8000, 10000};
    private static final Runnable RECONNECT = new Runnable() {
        @Override public void run() {
            BluetoothDevice d = desiredHost;
            if (d == null || host != null) return;
            if (hid == null || !registered) {
                noteHistory("auto-reconnect aguardando registro HID");
                ensureRegistered();
                scheduleReconnect();
                return;
            }
            if (connectionState == BluetoothProfile.STATE_CONNECTING) {
                noteHistory("auto-reconnect já conectando; aguardando callback");
                scheduleReconnect();
                return;
            }
            try {
                boolean ok = hid.connect(d);
                noteHistory("auto-reconnect tentativa " + reconnectAttempt + " retornou " + ok);
                if (ok) {
                    connectionState = BluetoothProfile.STATE_CONNECTING;
                    // Watchdog: connect()==true without a callback must
                    // not strand the UI in "reconectando" forever.
                    HANDLER.postDelayed(RECONNECT, 5000);
                } else scheduleReconnect();
            } catch (Throwable t) {
                noteHistory("auto-reconnect falhou: " + t.getClass().getSimpleName());
                scheduleReconnect();
            }
        }
    };
    private static void scheduleReconnect() {
        if (desiredHost == null) return;
        HANDLER.removeCallbacks(RECONNECT);
        long delay = BACKOFF_MS[Math.min(reconnectAttempt, BACKOFF_MS.length - 1)];
        // Anti-flap: repeated short connections back off hard instead
        // of hammering connect() every 500ms (AeroPad lesson).
        if (rapidDisconnects >= 3) delay = Math.max(delay, 15000);
        if (rapidDisconnects >= 6) delay = Math.max(delay, 30000);
        reconnectAttempt++;
        noteHistory("reconectando em " + (delay / 1000) + "s…");
        setStatus("desconectado — reconectando automaticamente…");
        HANDLER.postDelayed(RECONNECT, delay);
    }
    private HidMouseBridge() {}

    static String status() { return status; }
    static String lastError() { return lastError; }
    static boolean isConnected() { return hid != null && host != null; }
    static boolean isRegistered() { return registered; }
    static int connectionState() { return connectionState; }
    static String hostName() { return host == null ? "" : safeName(host); }
    static long reportsSent() { return reportsSent.get(); }
    static long reportsFailed() { return reportsFailed.get(); }
    static synchronized String history() { return HISTORY.toString(); }
    static String usageSnapshot() {
        return USAGE.snapshot(System.currentTimeMillis(), reportsSent.get(),
                reportsFailed.get(), registered, isConnected());
    }
    static void noteUsage(String source) {
        USAGE.note(source, System.currentTimeMillis());
    }
    static void noteUsageEvent(String source, String detail) {
        noteUsage(source);
        noteHistory(source + (detail == null || detail.length() == 0
                ? "" : " " + detail) + " | " + usageSnapshot());
    }
    static void noteFallback(String action, boolean ok, int code, long latencyMs) {
        USAGE.fallback(ok);
        noteUsageEvent("wifi_fallback", action + " ok=" + ok
                + " http=" + code + " ms=" + latencyMs);
    }
    private static synchronized void noteHistory(String s) {
        HISTORY.append(new java.text.SimpleDateFormat("HH:mm:ss.SSS").format(new java.util.Date()))
                .append(' ').append(s).append('\n');
        if (HISTORY.length() > 16000) HISTORY.delete(0, HISTORY.length() - 16000);
        long now = System.currentTimeMillis();
        if (appContext != null && now - lastPersistMs > 1000) {
            lastPersistMs = now;
            try {
                appContext.getSharedPreferences("usage", Context.MODE_PRIVATE)
                        .edit().putString("history", HISTORY.toString()).apply();
            } catch (Throwable ignored) {}
        }
    }
    private static synchronized void restoreHistory() {
        try {
            if (appContext == null || HISTORY.length() > 0) return;
            String old = appContext.getSharedPreferences("usage",
                    Context.MODE_PRIVATE).getString("history", "");
            if (old != null && old.length() > 0) {
                HISTORY.append(old);
                if (HISTORY.length() > 16000) {
                    HISTORY.delete(0, HISTORY.length() - 16000);
                }
                HISTORY.append("--- sessao nova ---\n");
            }
        } catch (Throwable ignored) {}
    }

    private static void setStatus(String s) {
        status = s;
        noteHistory(s);
        Listener l = listener;
        if (l != null) {
            try { l.onStatus(s); } catch (Throwable ignored) {}
        }
    }

    private static void fail(String stage, Throwable t) {
        lastError = Diag.summarize(stage, t);
        setStatus(lastError);
    }

    static void setListener(Listener l) { listener = l; }

    /** Clear bridge state (unregister if possible) for a clean retry. */
    static synchronized void reset() {
        try {
            if (hid != null && registered) hid.unregisterApp();
        } catch (Throwable ignored) {}
        desiredHost = null;
        wantRegistered = false;
        reconnectAttempt = 0;
        reregisterAttempt = 0;
        connectionState = BluetoothProfile.STATE_DISCONNECTED;
        persistDesired(null);
        HANDLER.removeCallbacks(RECONNECT);
        HANDLER.removeCallbacks(KEEPALIVE);
        HANDLER.removeCallbacks(STABLE);
        connectedSinceMs = 0;
        rapidDisconnects = 0;
        hid = null;
        host = null;
        registering = false;
        registered = false;
        lastError = "";
        setStatus("desconectado");
    }

    private static void persistDesired(BluetoothDevice d) {
        try {
            if (appContext == null) return;
            String address = null;
            if (d != null) {
                try { address = d.getAddress(); } catch (Throwable ignored) {}
            }
            appContext.getSharedPreferences("hid", Context.MODE_PRIVATE)
                    .edit().putString("desired_host", address).apply();
        } catch (Throwable ignored) {}
    }

    private static void restoreDesired(BluetoothAdapter adapter) {
        try {
            if (desiredHost != null || appContext == null || adapter == null) return;
            String address = appContext.getSharedPreferences("hid",
                    Context.MODE_PRIVATE).getString("desired_host", null);
            if (address == null || address.length() == 0) return;
            for (BluetoothDevice d : adapter.getBondedDevices()) {
                try {
                    if (address.equals(d.getAddress())) {
                        desiredHost = d;
                        noteHistory("host desejado restaurado: " + safeName(d));
                        return;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            noteHistory("restaurar host falhou: " + t.getClass().getSimpleName());
        }
    }

    private static synchronized void ensureRegistered() {
        if (!wantRegistered || appContext == null) return;
        if (registered || registering) return;
        if (hid != null) {
            register();
        } else {
            start(appContext, null);
        }
    }

    private static boolean reregisterScheduled;
    private static void scheduleReregister(String why) {
        if (!wantRegistered || reregisterScheduled) return;
        reregisterScheduled = true;
        final long[] delays = {1000, 2000, 5000, 10000, 30000};
        long delay = delays[Math.min(reregisterAttempt, delays.length - 1)];
        reregisterAttempt++;
        noteHistory("re-registrar HID em " + (delay / 1000) + "s (" + why + ")");
        HANDLER.postDelayed(new Runnable() {
            @Override public void run() {
                reregisterScheduled = false;
                // Recovery: a registerApp whose callback never came
                // must not strand registering=true forever.
                if (registering && !registered) {
                    noteHistory("registro HID sem callback; liberando retry");
                    registering = false;
                }
                ensureRegistered();
            }
        }, delay);
    }

    private static String stateName(int state) {
        if (state == BluetoothProfile.STATE_CONNECTED) return "CONNECTED";
        if (state == BluetoothProfile.STATE_CONNECTING) return "CONNECTING";
        if (state == BluetoothProfile.STATE_DISCONNECTING) return "DISCONNECTING";
        if (state == BluetoothProfile.STATE_DISCONNECTED) return "DISCONNECTED";
        return "STATE_" + state;
    }

    static synchronized void start(Context ctx, Listener l) {
        if (l != null) listener = l;
        if (ctx != null) appContext = ctx.getApplicationContext();
        restoreHistory();
        wantRegistered = true;
        if (registered) {
            setStatus(status);
            if (desiredHost != null && host == null) scheduleReconnect();
            return;
        }
        if (registering) {
            setStatus(status);
            return;
        }
        if (hid != null) {
            register();
            return;
        }
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                setStatus("Android antigo demais para HID (precisa 9+)");
                return;
            }
            BluetoothManager manager = (BluetoothManager)
                    ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter =
                    manager == null ? null : manager.getAdapter();
            if (adapter == null) {
                setStatus("Bluetooth indisponível neste aparelho");
                return;
            }
            if (!adapter.isEnabled()) {
                setStatus("ligue o Bluetooth do celular");
                return;
            }
            restoreDesired(adapter);
            registering = true;
            setStatus("conectando…");
            // The foreground service owns this proxy (service context),
            // never the Activity: Android unregisters a HID app whose
            // owner leaves the foreground.
            boolean proxyOk = adapter.getProfileProxy(appContext,
                    new BluetoothProfile.ServiceListener() {
                        @Override
                        public void onServiceConnected(int profile,
                                                       BluetoothProfile proxy) {
                            try {
                                if (profile != BluetoothProfile.HID_DEVICE) {
                                    return;
                                }
                                hid = (BluetoothHidDevice) proxy;
                                register();
                            } catch (Throwable t) {
                                registering = false;
                                fail("perfil HID", t);
                            }
                        }

                        @Override
                        public void onServiceDisconnected(int profile) {
                            try {
                                if (profile == BluetoothProfile.HID_DEVICE) {
                                    noteHistory("onServiceDisconnected HID_DEVICE");
                                    clearPendingMouse();
                                    hid = null;
                                    host = null;
                                    registering = false;
                                    registered = false;
                                    connectionState = BluetoothProfile.STATE_DISCONNECTED;
                                    setStatus("desconectado — reconectando automaticamente…");
                                    scheduleReregister("proxy HID caiu");
                                    scheduleReconnect();
                                }
                            } catch (Throwable ignored) {}
                        }
                    }, BluetoothProfile.HID_DEVICE);
            if (!proxyOk) {
                registering = false;
                setStatus("perfil HID indisponível nesta ROM");
            }
        } catch (Throwable t) {
            registering = false;
            fail("iniciar HID", t);
        }
    }

    private static void register() {
        try {
            BluetoothHidDeviceAppSdpSettings sdp =
                    new BluetoothHidDeviceAppSdpSettings(
                            "Jarvis Laser", "Jarvis HID keyboard mouse",
                            "TheDrack", BluetoothHidDevice.SUBCLASS1_COMBO,
                            DESCRIPTOR);
            BluetoothHidDeviceAppQosSettings qos =
                    new BluetoothHidDeviceAppQosSettings(
                            BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
                            800, 9, 0, 11250, -1);
            // Descriptor/QoS unchanged from v1.9/v2.0 (combo report
            // IDs 1/2/3, standard best-effort QoS 800/9/0/11250/-1):
            // no descriptor change, so no re-pairing is required.
            boolean ok = hid.registerApp(sdp, null, qos, CALLBACK_EXECUTOR,
                    new BluetoothHidDevice.Callback() {
                        @Override
                        public void onAppStatusChanged(BluetoothDevice plugged,
                                                       boolean isRegistered) {
                            try {
                                registering = false;
                                registered = isRegistered;
                                USAGE.appStatus();
                                noteHistory("onAppStatusChanged plugged="
                                        + safeName(plugged)
                                        + " registered=" + isRegistered);
                                if (isRegistered) {
                                    reregisterAttempt = 0;
                                    setStatus(host != null
                                            ? "conectado ao projetor"
                                            : "pronto para conectar");
                                    if (desiredHost != null && host == null) {
                                        scheduleReconnect();
                                    }
                                } else {
                                    host = null;
                                    HANDLER.removeCallbacks(KEEPALIVE);
                                    HANDLER.removeCallbacks(STABLE);
                                    clearPendingMouse();
                                    connectionState = BluetoothProfile.STATE_DISCONNECTED;
                                    setStatus("desconectado — reconectando automaticamente…");
                                    scheduleReregister("onAppStatusChanged=false");
                                    scheduleReconnect();
                                }
                            } catch (Throwable t) {
                                fail("registro HID", t);
                            }
                        }

                        @Override
                        public void onConnectionStateChanged(
                                BluetoothDevice device, int state) {
                            try {
                                connectionState = state;
                                noteHistory("onConnectionStateChanged "
                                        + stateName(state) + "(" + state
                                        + ") aparelho=" + safeName(device));
                                if (state == BluetoothProfile.STATE_CONNECTED) {
                                    USAGE.connected(System.currentTimeMillis());
                                    noteUsageEvent("hid_connected", safeName(device));
                                    host = device;
                                    desiredHost = device;
                                    persistDesired(device);
                                    connectedSinceMs = System.currentTimeMillis();
                                    HANDLER.removeCallbacks(RECONNECT);
                                    HANDLER.removeCallbacks(STABLE);
                                    HANDLER.postDelayed(STABLE, 30000);
                                    HANDLER.removeCallbacks(KEEPALIVE);
                                    HANDLER.postDelayed(KEEPALIVE, KEEPALIVE_IDLE_MS);
                                    setStatus("conectado ao projetor");
                                } else if (state == BluetoothProfile.STATE_CONNECTING) {
                                    setStatus("conectando HID no projetor…");
                                } else if (state
                                        == BluetoothProfile.STATE_DISCONNECTED) {
                                    long connMs = USAGE.disconnected(
                                            System.currentTimeMillis());
                                    HANDLER.removeCallbacks(KEEPALIVE);
                                    HANDLER.removeCallbacks(STABLE);
                                    long nowMs = System.currentTimeMillis();
                                    if (connMs >= 0 && connMs < 30000) {
                                        rapidDisconnects++;
                                    } else if (nowMs - lastDisconnectMs > 120000) {
                                        rapidDisconnects = 0;
                                    }
                                    lastDisconnectMs = nowMs;
                                    connectedSinceMs = 0;
                                    noteHistory("anti_flap rapid_disconnects="
                                            + rapidDisconnects);
                                    clearPendingMouse();
                                    noteUsageEvent("hid_disconnected",
                                            "conn_ms=" + connMs
                                            + " last_source=" + USAGE.lastSource());
                                    if (device != null && device.equals(host)) {
                                        host = null;
                                    }
                                    setStatus("desconectado — reconectando automaticamente…");
                                                                        scheduleReconnect();
                                }
                            } catch (Throwable t) {
                                fail("conexão HID", t);
                            }
                        }
                        @Override
                        public void onGetReport(BluetoothDevice device,
                                                byte type, byte id,
                                                int bufferSize) {
                            try {
                                byte[] state = null;
                                if (id == 1) state = lastKeyboardReport.clone();
                                else if (id == 2) {
                                    state = lastMouseReport.clone();
                                    state[1] = state[2] = state[3] = 0;
                                } else if (id == 3) state = lastConsumerReport.clone();
                                else if (id == 0) state = new byte[0];
                                if (state == null) {
                                    boolean ok = hid != null && hid.reportError(device,
                                            BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID);
                                    noteUsageEvent("get_report_invalid",
                                            "type=" + type + " id=" + id + " ok=" + ok);
                                    return;
                                }
                                int size = Math.max(bufferSize, state.length);
                                byte[] reply = new byte[size];
                                System.arraycopy(state, 0, reply, 0, state.length);
                                boolean ok = hid != null
                                        && hid.replyReport(device, type, id, reply);
                                noteUsageEvent("get_report",
                                        "type=" + type + " id=" + id
                                        + " buf=" + bufferSize + " ok=" + ok);
                            } catch (Throwable t) {
                                noteHistory("onGetReport falhou: "
                                        + t.getClass().getSimpleName());
                            }
                        }

                        @Override
                        public void onSetReport(BluetoothDevice device,
                                                byte type, byte id,
                                                byte[] data) {
                            try {
                                boolean valid = data != null && (id == 1 || id == 2 || id == 3);
                                if (valid && id == 1 && data.length > 0) {
                                    keyboardLeds = data[0];
                                }
                                if (!valid && hid != null) {
                                    hid.reportError(device,
                                            BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID);
                                }
                                noteUsageEvent("set_report",
                                        "type=" + type + " id=" + id
                                        + " len=" + (data == null ? -1 : data.length)
                                        + " leds=" + keyboardLeds + " valid=" + valid);
                            } catch (Throwable t) {
                                noteHistory("onSetReport falhou: "
                                        + t.getClass().getSimpleName());
                            }
                        }

                        @Override
                        public void onSetProtocol(BluetoothDevice device,
                                                  byte protocol) {
                            protocolMode = protocol;
                            noteUsageEvent("set_protocol", "protocol=" + protocol);
                        }

                        @Override
                        public void onInterruptData(BluetoothDevice device,
                                                    byte reportId, byte[] data) {
                            if (reportId == 1 && data != null && data.length > 0) {
                                keyboardLeds = data[0];
                            }
                            noteUsageEvent("interrupt_data",
                                    "id=" + reportId + " len="
                                    + (data == null ? -1 : data.length));
                        }

                        @Override
                        public void onVirtualCableUnplug(BluetoothDevice device) {
                            noteUsageEvent("virtual_cable_unplug", safeName(device));
                            HANDLER.removeCallbacks(KEEPALIVE);
                            HANDLER.removeCallbacks(STABLE);
                            clearPendingMouse();
                            if (device != null && device.equals(host)) host = null;
                            connectionState = BluetoothProfile.STATE_DISCONNECTED;
                            setStatus("desconectado — reconectando automaticamente…");
                            scheduleReconnect();
                        }
                    });
            if (!ok) {
                registering = false;
                setStatus("registerApp recusado pela ROM do celular");
            }
        } catch (Throwable t) {
            registering = false;
            fail("registerApp", t);
        }
    }


    /**
     * Pairing-variant handling (v1.9). The HY320 host fell into legacy
     * PIN entry against the mouse-only SDP and bonding died with
     * "PIN ou senha incorretos". Log the exact variant, answer PIN
     * with the standard HID PIN and confirm passkey/consent variants
     * programmatically where the ROM allows; the system dialog stays
     * as fallback when a call is refused.
     * Returns true when a programmatic answer was accepted.
     */
    static boolean onPairingRequest(BluetoothDevice device, int variant,
                                    int key) {
        try {
            noteHistory("pairing_request variant=" + variant
                    + " key=" + key + " aparelho=" + safeName(device));
            if (device == null) return false;
            boolean ok = false;
            if (variant == BluetoothDevice.PAIRING_VARIANT_PIN) {
                try { ok = device.setPin(new byte[]{'0', '0', '0', '0'}); }
                catch (Throwable t) { noteHistory("setPin 0000 falhou: " + t.getClass().getSimpleName()); }
                noteHistory("setPin(0000)=" + ok);
            } else if (variant
                    == BluetoothDevice.PAIRING_VARIANT_PASSKEY_CONFIRMATION
                    || variant == 3 /* PAIRING_VARIANT_CONSENT */) {
                try { ok = device.setPairingConfirmation(true); }
                catch (Throwable t) { noteHistory("setPairingConfirmation falhou: " + t.getClass().getSimpleName()); }
                noteHistory("setPairingConfirmation(true)=" + ok);
            } else if (variant == 1 /* PAIRING_VARIANT_PASSKEY */) {
                try {
                    Object v = device.getClass()
                            .getMethod("setPasskey", int.class)
                            .invoke(device, key);
                    ok = Boolean.TRUE.equals(v);
                } catch (Throwable t) {
                    noteHistory("setPasskey falhou: " + t.getClass().getSimpleName());
                }
                noteHistory("setPasskey=" + ok);
            }
            if (ok) setStatus("pareamento confirmado automaticamente (variant="
                    + variant + ")…");
            return ok;
        } catch (Throwable t) {
            fail("pairing_request", t);
            return false;
        }
    }

    static String safeName(BluetoothDevice device) {
        if (device == null) return "aparelho pareado";
        String name = null;
        String address = null;
        try { name = device.getName(); } catch (Throwable ignored) {}
        if (name == null || name.trim().length() == 0) {
            // getAddress() also needs BLUETOOTH_CONNECT on Android 12+;
            // never let a label lookup crash the screen.
            try { address = device.getAddress(); } catch (Throwable ignored) {}
        }
        return Diag.deviceLabel(name, address);
    }

    static boolean connect(BluetoothDevice device) {
        if (device == null) return false;
        desiredHost = device;
        persistDesired(device);
        wantRegistered = true;
        if (hid == null || !registered) {
            noteHistory("connect aguardando registro HID");
            ensureRegistered();
            setStatus("desconectado — reconectando automaticamente…");
            scheduleReconnect();
            return false;
        }
        if (connectionState == BluetoothProfile.STATE_CONNECTING) {
            noteHistory("connect já em andamento");
            return true;
        }
        try {
            boolean ok = hid.connect(device);
            noteHistory("connect(HY320mini) retornou " + ok);
            if (ok) {
                connectionState = BluetoothProfile.STATE_CONNECTING;
                HANDLER.removeCallbacks(RECONNECT);
                HANDLER.postDelayed(RECONNECT, 5000);
            } else scheduleReconnect();
            return ok;
        } catch (Throwable t) {
            fail("conectar HID", t);
            return false;
        }
    }

    private static boolean report(byte[] data) { return report(2, data); }
    private static boolean report(int id, byte[] data) {
        return report(id, data, "report_id" + id);
    }
    private static boolean report(int id, byte[] data, String source) {
        if (hid == null || host == null) {
            noteUsageEvent("send_report_no_host", source + " id=" + id);
            return false;
        }
        synchronized (REPORT_LOCK) {
            long now = System.currentTimeMillis();
            long gap = lastReportSentMs == 0 ? -1 : now - lastReportSentMs;
            try {
                boolean ok = hid.sendReport(host, id, data);
                lastReportSentMs = now;
                if (ok) {
                    byte[] slot = id == 1 ? lastKeyboardReport
                            : id == 2 ? lastMouseReport
                            : id == 3 ? lastConsumerReport : null;
                    if (slot != null) {
                        java.util.Arrays.fill(slot, (byte) 0);
                        System.arraycopy(data, 0, slot, 0,
                                Math.min(data.length, slot.length));
                    }
                }
                if (ok) {
                    reportsSent.incrementAndGet();
                } else {
                    reportsFailed.incrementAndGet();
                    USAGE.sendFalse();
                    clearPendingMouse();
                    noteUsageEvent("send_report_false", source + " id=" + id
                            + " gap_ms=" + gap + " pending="
                            + pendingDx + "," + pendingDy + "," + pendingWheel);
                }
                return ok;
            } catch (Throwable t) {
                reportsFailed.incrementAndGet();
                USAGE.sendFalse();
                clearPendingMouse();
                lastError = Diag.summarize("enviar report", t);
                noteUsageEvent("send_report_exception", source + " id=" + id
                        + " gap_ms=" + gap + " " + lastError);
                return false;
            }
        }
    }
    private static synchronized void clearPendingMouse() {
        pendingDx = pendingDy = pendingWheel = pendingClickMask = 0;
    }

    // v3.3 mouse pacing: D-pad (keyboard/consumer, few reports) was
    // stable, but touchpad/laser disconnected the HY320 host. The
    // touchpad sent one report per MotionEvent unpaced and the laser
    // flushed every 8ms (125/s), with large deltas split into
    // back-to-back burst reports -- above the negotiated QoS latency
    // (11250us) and what this host tolerates. All ID2 traffic now
    // coalesces here: at most one mouse report per 16ms (~62/s),
    // remainder carried to the next tick, never a burst.
    private static final long MOUSE_MIN_INTERVAL_MS = 33; // v3.5: ~30/s, HY320 host dropped at 62/s bursts
    private static int pendingDx, pendingDy, pendingWheel;
    private static int pendingClickMask;
    private static long lastMouseReportMs;
    private static boolean mouseFlushScheduled;
    private static final Runnable MOUSE_FLUSH = new Runnable() {
        @Override public void run() {
            synchronized (HidMouseBridge.class) {
                mouseFlushScheduled = false;
                flushMouseLocked();
            }
        }
    };

    private static void scheduleMouseFlushLocked(long delayMs) {
        if (mouseFlushScheduled) return;
        mouseFlushScheduled = true;
        HANDLER.postDelayed(MOUSE_FLUSH, Math.max(0, delayMs));
    }

    private static void flushMouseLocked() {
        if (hid == null || host == null) {
            pendingDx = pendingDy = pendingWheel = pendingClickMask = 0;
            return;
        }
        long now = System.currentTimeMillis();
        long wait = lastMouseReportMs + MOUSE_MIN_INTERVAL_MS - now;
        if (wait > 0) { scheduleMouseFlushLocked(wait); return; }
        if (pendingDx != 0 || pendingDy != 0 || pendingWheel != 0) {
            int sx = clampStep(pendingDx), sy = clampStep(pendingDy);
            int sw = clamp(pendingWheel);
            pendingDx -= sx; pendingDy -= sy; pendingWheel -= sw;
            lastMouseReportMs = now;
            report(new byte[]{0, (byte) sx, (byte) sy, (byte) sw});
            if (pendingDx != 0 || pendingDy != 0 || pendingWheel != 0
                    || pendingClickMask != 0) {
                scheduleMouseFlushLocked(MOUSE_MIN_INTERVAL_MS);
            }
            return;
        }
        if (pendingClickMask != 0) {
            final int mask = pendingClickMask;
            pendingClickMask = 0;
            lastMouseReportMs = now;
            report(new byte[]{(byte) mask, 0, 0, 0});
            // Hold ~50ms, release through the same pacing lane.
            HANDLER.postDelayed(new Runnable() {
                @Override public void run() {
                    synchronized (HidMouseBridge.class) {
                        lastMouseReportMs = System.currentTimeMillis();
                        report(new byte[4]);
                    }
                }
            }, 50);
        }
    }

    // Pointer synchronization for clicks: touchpad/laser move the
    // launcher overlay over UDP, while the real system pointer only
    // moves over HID. Before the first click after a (re)connect,
    // drive the real pointer into the top-left corner (host clamps),
    // then walk it to the overlay estimate and click there. Steps use
    // the same 48px / 33ms pacing that keeps this host connected.
    private static final java.util.ArrayDeque<int[]> SYNC_STEPS =
            new java.util.ArrayDeque<>();
    private static boolean syncRunning;

    static synchronized boolean syncPointerAndClick(int x, int y,
                                                    int button) {
        if (hid == null || host == null) return false;
        clearPendingMouse();
        SYNC_STEPS.clear();
        enqueueSyncTravel(-1200, -700);
        enqueueSyncTravel(Math.max(0, Math.min(1023, x)),
                Math.max(0, Math.min(599, y)));
        SYNC_STEPS.addLast(new int[]{0, 0,
                button == 2 ? 0x02 : button == 3 ? 0x04 : 0x01});
        noteHistory("pointer_sync_click x=" + x + " y=" + y
                + " button=" + button + " steps=" + SYNC_STEPS.size());
        if (!syncRunning) {
            syncRunning = true;
            HANDLER.post(SYNC_FLUSH);
        }
        return true;
    }

    private static void enqueueSyncTravel(int dx, int dy) {
        while (dx != 0 || dy != 0) {
            int sx = clampStep(dx), sy = clampStep(dy);
            SYNC_STEPS.addLast(new int[]{sx, sy, 0});
            dx -= sx;
            dy -= sy;
        }
    }

    private static final Runnable SYNC_FLUSH = new Runnable() {
        @Override public void run() {
            synchronized (HidMouseBridge.class) {
                if (hid == null || host == null || SYNC_STEPS.isEmpty()) {
                    SYNC_STEPS.clear();
                    syncRunning = false;
                    return;
                }
                int[] step = SYNC_STEPS.removeFirst();
                lastMouseReportMs = System.currentTimeMillis();
                if (step[2] != 0) {
                    final int mask = step[2];
                    report(2, new byte[]{(byte) mask, 0, 0, 0},
                            "pointer_sync_click");
                    HANDLER.postDelayed(new Runnable() {
                        @Override public void run() {
                            synchronized (HidMouseBridge.class) {
                                report(2, new byte[4],
                                        "pointer_sync_release");
                            }
                        }
                    }, 50);
                } else {
                    report(2, new byte[]{0, (byte) step[0],
                            (byte) step[1], 0}, "pointer_sync_move");
                }
                if (SYNC_STEPS.isEmpty()) {
                    syncRunning = false;
                } else {
                    HANDLER.postDelayed(SYNC_FLUSH,
                            MOUSE_MIN_INTERVAL_MS);
                }
            }
        }
    };

    static synchronized boolean mouseMove(int dx, int dy) {
        if (hid == null || host == null) return false;
        // Cap queued travel: park/restore/center slams used to queue
        // 1500+ px of max-delta reports and knock the host off.
        pendingDx = clampPending(pendingDx + dx);
        pendingDy = clampPending(pendingDy + dy);
        long wait = lastMouseReportMs + MOUSE_MIN_INTERVAL_MS
                - System.currentTimeMillis();
        if (wait <= 0) flushMouseLocked();
        else scheduleMouseFlushLocked(wait);
        return true;
    }

    static synchronized boolean mouseClick(int button) {
        if (hid == null || host == null) return false;
        pendingClickMask = button == 2 ? 0x02 : button == 3 ? 0x04 : 0x01;
        long wait = lastMouseReportMs + MOUSE_MIN_INTERVAL_MS
                - System.currentTimeMillis();
        if (wait <= 0) flushMouseLocked();
        else scheduleMouseFlushLocked(wait);
        return true;
    }

    static synchronized boolean mouseScroll(int ticks) {
        if (hid == null || host == null) return false;
        pendingWheel += ticks;
        long wait = lastMouseReportMs + MOUSE_MIN_INTERVAL_MS
                - System.currentTimeMillis();
        if (wait <= 0) flushMouseLocked();
        else scheduleMouseFlushLocked(wait);
        return true;
    }

    // Remote-first keys over the same combo descriptor: keyboard
    // report ID 1 (D-pad arrows, Enter=OK, Escape=back) and
    // consumer report ID 3 (play/pause, volume, AC home/back).
    static final int KEY_RIGHT = 0x4F, KEY_LEFT = 0x50;
    static final int KEY_DOWN = 0x51, KEY_UP = 0x52;
    static final int KEY_ENTER = 0x28, KEY_ESCAPE = 0x29;
    static final int CONSUMER_PLAY_PAUSE = 0xCD;
    // Cantos inferiores do D-pad (29/12/2026): video anterior/
    // seguinte, mesmos usages do namedKey do Launcher.
    static final int CONSUMER_MEDIA_PREV = 0xB6;
    static final int CONSUMER_MEDIA_NEXT = 0xB5;
    static final int CONSUMER_VOL_UP = 0xE9, CONSUMER_VOL_DOWN = 0xEA;
    static final int CONSUMER_AC_HOME = 0x223, CONSUMER_AC_BACK = 0x224;

    static boolean keyTap(final int usage) {
        boolean down = report(1, new byte[]{0, 0, (byte) usage, 0, 0, 0, 0, 0}, "key_" + usage);
        HANDLER.postDelayed(new Runnable() {
            @Override public void run() { report(1, new byte[8]); }
        }, 60);
        return down;
    }

    static boolean consumerTap(final int usage) {
        boolean down = report(3, new byte[]{(byte) (usage & 0xFF),
                (byte) ((usage >> 8) & 0xFF)}, "consumer_" + usage);
        HANDLER.postDelayed(new Runnable() {
            @Override public void run() { report(3, new byte[2]); }
        }, 60);
        return down;
    }

    static boolean typeText(String text) {
        boolean any = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            int usage = -1; boolean shift = false;
            if (ch >= 'a' && ch <= 'z') usage = 0x04 + (ch - 'a');
            else if (ch >= 'A' && ch <= 'Z') { usage = 0x04 + (ch - 'A'); shift = true; }
            else if (ch >= '1' && ch <= '9') usage = 0x1E + (ch - '1');
            else if (ch == '0') usage = 0x27;
            else if (ch == ' ') usage = 0x2C;
            else if (ch == '\n') usage = KEY_ENTER;
            else if (ch == '.') usage = 0x37;
            else if (ch == ',') usage = 0x36;
            else if (ch == '-') usage = 0x2D;
            else if (ch == '/') usage = 0x38;
            else if (ch == '@') { usage = 0x1F; shift = true; }
            if (usage < 0) continue;
            any |= report(1, new byte[]{(byte) (shift ? 0x02 : 0), 0,
                    (byte) usage, 0, 0, 0, 0, 0}, "type_text");
            report(1, new byte[8]);
            try { Thread.sleep(20); } catch (InterruptedException ignored) {}
        }
        return any;
    }

    private static int clamp(int v) {
        return Math.max(-127, Math.min(127, v));
    }
    private static int clampStep(int v) {
        return Math.max(-48, Math.min(48, v));
    }
    private static int clampPending(int v) {
        return Math.max(-1100, Math.min(1100, v));
    }
}
