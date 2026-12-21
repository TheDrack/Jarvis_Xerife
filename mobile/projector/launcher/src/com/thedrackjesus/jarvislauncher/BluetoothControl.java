package com.thedrackjesus.jarvislauncher;

import android.Manifest;
import android.app.admin.DevicePolicyManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.app.ActivityManager;
import android.app.Instrumentation;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Bluetooth interno do Jarvis (v4.26): status, ligar/desligar,
 * descoberta, pareamento, conectar/desconectar HID e esquecer sem
 * depender da tela de Configurações do Android.
 *
 * Limites honestos da plataforma: a confirmação de pareamento continua
 * sendo do sistema (diálogo/código no celular e/ou projetor) porque
 * setPairingConfirmation exige BLUETOOTH_PRIVILEGED; o perfil HID host
 * é API oculta e é acessado por reflexão com resultado reportado.
 */
final class BluetoothControl {
    private static final Map<String, Found> FOUND =
            new LinkedHashMap<String, Found>();
    private static boolean receiverRegistered;
    private static String lastEvent = "";
    private static long lastEventTs;
    private static String pendingPairAddress = "";
    private static BluetoothProfile hidHost;
    // v4.27 dual channel: companion (phone) coordinates re-pairing
    // over Wi-Fi while its HID service is registered + discoverable.
    private static String repairState = "idle";
    private static String repairDetail = "";
    private static long repairTs;
    private static boolean repairRunning;
    private static String lastDiagnostic = "";
    private static long lastDiagnosticTs;
    // BluetoothProfile.HID_HOST é oculto no SDK; valor estável da plataforma.
    private static final int PROFILE_HID_HOST = 4;
    // v4.33: auto-confirm pairing on the projector side. The SSP
    // numeric-comparison dialog (TvSettings BluetoothPairingDialog)
    // stayed behind YouTube and the bond expired; the user accepted
    // on the phone only. On pairing_request for the companion we
    // bring only that dialog forward, verify it is really on top,
    // inject OK, then return to the previous app (YouTube).
    private static String autoPairState = "idle";
    private static String autoPairDetail = "";
    private static long autoPairTs;
    private static String grantResults = "";
    // v4.34: projector discoverable + SPP service so the phone can
    // bond from its own Settings and keep HY320mini saved. Before,
    // scan_mode was connectable-only (21) and the only profile was
    // HID host (hidden), so the phone said "not possible" and did
    // not keep the bond on its side.
    private static long discoverableUntil;
    private static String discoverableResult = "";
    private static BluetoothServerSocket sppServer;
    private static boolean sppRunning;
    private static String sppState = "stopped";
    private static final UUID SPP_UUID = UUID.fromString(
            "00001101-0000-1000-8000-00805f9b34fb");

    private static final class Found {
        BluetoothDevice device;
        String name = "";
        int rssi;
        long ts;
    }

    private BluetoothControl() {}

    static synchronized void ensure(Context ctx) {
        grantRuntimePermissions(ctx);
        if (receiverRegistered) return;
        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothDevice.ACTION_FOUND);
        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED);
        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        f.addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED);
        f.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        f.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        f.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        f.addAction(BluetoothDevice.ACTION_PAIRING_REQUEST);
        try {
            ctx.getApplicationContext().registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    onEvent(c, i);
                }
            }, f);
            receiverRegistered = true;
        } catch (Exception e) {
            note("receiver_failed:" + e.getClass().getSimpleName());
        }
        requestHidProxy(ctx);
    }

    private static void grantRuntimePermissions(Context ctx) {
        // Como Device Owner o Jarvis pode conceder as próprias permissões
        // runtime (localização é exigida para descoberta no Android 11).
        try {
            if (!Tools.isDeviceOwner(ctx)) return;
            DevicePolicyManager dpm = (DevicePolicyManager)
                    ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
            ComponentName admin = new ComponentName(ctx, JarvisDeviceAdmin.class);
            String[] perms = {
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    "android.permission.ACCESS_BACKGROUND_LOCATION",
                    "android.permission.PACKAGE_USAGE_STATS",
                    "android.permission.BLUETOOTH_PRIVILEGED",
                    "android.permission.INJECT_EVENTS"};
            StringBuilder gr = new StringBuilder();
            for (String p : perms) {
                boolean ok = false;
                try {
                    ok = dpm.setPermissionGrantState(admin,
                            ctx.getPackageName(), p,
                            DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED);
                } catch (Exception ignored) {}
                gr.append(p.substring(p.lastIndexOf('.') + 1))
                        .append('=').append(ok).append(' ');
            }
            grantResults = gr.toString().trim();
        } catch (Exception ignored) {}
    }

    private static synchronized void onEvent(Context ctx, Intent i) {
        String action = i.getAction() == null ? "" : i.getAction();
        try {
            if (BluetoothDevice.ACTION_FOUND.equals(action)) {
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d != null) {
                    Found found = new Found();
                    found.device = d;
                    found.name = safeName(d);
                    found.rssi = i.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE);
                    found.ts = System.currentTimeMillis();
                    FOUND.put(d.getAddress(), found);
                    note("found:" + found.name);
                }
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int state = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE,
                        BluetoothDevice.BOND_NONE);
                note("bond:" + safeName(d) + ":" + bondName(state));
                if (state == BluetoothDevice.BOND_BONDED && d != null
                        && d.getAddress().equalsIgnoreCase(pendingPairAddress)) {
                    pendingPairAddress = "";
                    connectHid(ctx, d);
                }
            } else if (BluetoothDevice.ACTION_PAIRING_REQUEST.equals(action)) {
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int variant = i.getIntExtra(
                        BluetoothDevice.EXTRA_PAIRING_VARIANT, -1);
                int key = i.getIntExtra(
                        BluetoothDevice.EXTRA_PAIRING_KEY, 0);
                // v4.29: mouse-only SDP fell into legacy PIN entry and
                // bonding died with "PIN ou senha incorretos". Log the
                // exact variant and answer programmatically where the
                // firmware allows (PIN 0000 / passkey confirmation);
                // the system dialog remains the fallback.
                boolean answered = false;
                try {
                    if (d != null && variant
                            == BluetoothDevice.PAIRING_VARIANT_PIN) {
                        answered = d.setPin(new byte[]{'0', '0', '0', '0'});
                    } else if (d != null && (variant
                            == BluetoothDevice.PAIRING_VARIANT_PASSKEY_CONFIRMATION
                            || variant == 3 /* CONSENT */)) {
                        answered = d.setPairingConfirmation(true);
                    }
                } catch (Exception e) {
                    note("pairing_answer_failed:" + e.getClass().getSimpleName());
                }
                note("pairing_request:" + safeName(d)
                        + ":variant=" + variant + ":key=" + key
                        + ":answered=" + answered);
                if (!answered && d != null
                        && safeName(d).toLowerCase().contains("redmi")
                        && (variant
                            == BluetoothDevice.PAIRING_VARIANT_PASSKEY_CONFIRMATION
                            || variant == 3)) {
                    autoConfirmPairing(ctx, d, variant, key);
                }
            } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                note("acl_connected:" + safeName(d));
            } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                note("acl_disconnected:" + safeName(d));
            } else {
                note(action);
            }
        } catch (Exception e) {
            note("event_error:" + e.getClass().getSimpleName());
        }
        State.log(ctx, "bluetooth " + lastEvent);
    }

    private static void note(String event) {
        lastEvent = event == null ? "" : event;
        lastEventTs = System.currentTimeMillis();
    }

    static BluetoothAdapter adapter(Context ctx) {
        try {
            BluetoothManager bm = (BluetoothManager)
                    ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            if (bm != null && bm.getAdapter() != null) return bm.getAdapter();
        } catch (Exception ignored) {}
        try { return BluetoothAdapter.getDefaultAdapter(); }
        catch (Exception e) { return null; }
    }

    static String safeName(BluetoothDevice d) {
        if (d == null) return "";
        try {
            String n = d.getName();
            return n == null ? "" : n;
        } catch (Exception e) { return ""; }
    }

    private static String bondName(int state) {
        if (state == BluetoothDevice.BOND_BONDED) return "bonded";
        if (state == BluetoothDevice.BOND_BONDING) return "bonding";
        return "none";
    }

    private static String stateName(int state) {
        switch (state) {
            case BluetoothAdapter.STATE_OFF: return "off";
            case BluetoothAdapter.STATE_TURNING_ON: return "turning_on";
            case BluetoothAdapter.STATE_ON: return "on";
            case BluetoothAdapter.STATE_TURNING_OFF: return "turning_off";
            default: return "unknown";
        }
    }

    private static void requestHidProxy(Context ctx) {
        BluetoothAdapter a = adapter(ctx);
        if (a == null || hidHost != null) return;
        try {
            a.getProfileProxy(ctx.getApplicationContext(),
                    new BluetoothProfile.ServiceListener() {
                        @Override public void onServiceConnected(int profile,
                                                                 BluetoothProfile proxy) {
                            if (profile == PROFILE_HID_HOST) hidHost = proxy;
                        }
                        @Override public void onServiceDisconnected(int profile) {
                            if (profile == PROFILE_HID_HOST) hidHost = null;
                        }
                    }, PROFILE_HID_HOST);
        } catch (Exception e) {
            note("hid_proxy_failed:" + e.getClass().getSimpleName());
        }
    }

    private static boolean hidConnected(BluetoothDevice d) {
        if (hidHost == null || d == null) return false;
        try {
            Method m = hidHost.getClass().getMethod("getConnectionState",
                    BluetoothDevice.class);
            Object v = m.invoke(hidHost, d);
            return v instanceof Integer
                    && ((Integer) v).intValue() == BluetoothProfile.STATE_CONNECTED;
        } catch (Exception e) { return false; }
    }

    private static JSONObject deviceJson(BluetoothDevice d, Integer rssi, Long ts)
            throws Exception {
        JSONObject o = new JSONObject();
        o.put("name", safeName(d));
        o.put("address", d.getAddress());
        int bond = BluetoothDevice.BOND_NONE;
        try { bond = d.getBondState(); } catch (Exception ignored) {}
        o.put("bond_state", bondName(bond));
        o.put("bonded", bond == BluetoothDevice.BOND_BONDED);
        o.put("hid_connected", hidConnected(d));
        try { o.put("type", d.getType()); } catch (Exception ignored) {}
        try {
            BluetoothClass bc = d.getBluetoothClass();
            if (bc != null) {
                o.put("device_class", bc.getDeviceClass());
                o.put("major_device_class", bc.getMajorDeviceClass());
            }
        } catch (Exception ignored) {}
        if (rssi != null && rssi.intValue() != Short.MIN_VALUE) o.put("rssi", rssi.intValue());
        if (ts != null) o.put("last_seen_ts", ts.longValue());
        return o;
    }

    static synchronized JSONObject status(Context ctx) throws Exception {
        ensure(ctx);
        JSONObject o = new JSONObject();
        BluetoothAdapter a = adapter(ctx);
        o.put("supported", a != null);
        o.put("ok", a != null);
        if (a == null) {
            o.put("error", "bluetooth_unavailable");
            return o;
        }
        o.put("enabled", a.isEnabled());
        o.put("state", stateName(a.getState()));
        o.put("discovering", a.isDiscovering());
        try { o.put("name", a.getName() == null ? "" : a.getName()); }
        catch (Exception ignored) { o.put("name", ""); }
        o.put("scan_mode", a.getScanMode());
        o.put("scan_mode_name", scanModeName(a.getScanMode()));
        o.put("discoverable", a.getScanMode()
                == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE);
        o.put("discoverable_until", discoverableUntil);
        o.put("discoverable_result", discoverableResult);
        o.put("spp_state", sppState);
        o.put("profiles", "hid_host,spp");
        o.put("hid_host_proxy", hidHost != null);
        o.put("pending_pair_address", pendingPairAddress);
        o.put("auto_pair_state", autoPairState);
        o.put("auto_pair_detail", autoPairDetail);
        o.put("auto_pair_ts", autoPairTs);
        o.put("grant_results", grantResults);
        o.put("top_package", topPackage(ctx));
        o.put("last_event", lastEvent);
        o.put("last_event_ts", lastEventTs);
        o.put("location_permission", ctx.checkSelfPermission(
                Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED);
        try {
            android.location.LocationManager lm =
                    (android.location.LocationManager) ctx.getSystemService(
                            Context.LOCATION_SERVICE);
            o.put("location_enabled", lm != null && lm.isLocationEnabled());
        } catch (Exception e) {
            o.put("location_enabled_error", e.getClass().getSimpleName());
        }
        try {
            o.put("location_mode", android.provider.Settings.Secure.getInt(
                    ctx.getContentResolver(), "location_mode", -1));
        } catch (Exception ignored) {}

        JSONArray bonded = new JSONArray();
        try {
            Set<BluetoothDevice> set = a.getBondedDevices();
            if (set != null) {
                List<BluetoothDevice> list = new ArrayList<BluetoothDevice>(set);
                Collections.sort(list, new Comparator<BluetoothDevice>() {
                    @Override public int compare(BluetoothDevice x, BluetoothDevice y) {
                        return safeName(x).compareToIgnoreCase(safeName(y));
                    }
                });
                for (BluetoothDevice d : list) bonded.put(deviceJson(d, null, null));
            }
        } catch (Exception e) {
            o.put("bonded_error", e.getClass().getSimpleName());
        }
        o.put("bonded", bonded);
        o.put("bonded_count", bonded.length());

        JSONArray discovered = new JSONArray();
        List<Found> found = new ArrayList<Found>(FOUND.values());
        Collections.sort(found, new Comparator<Found>() {
            @Override public int compare(Found x, Found y) {
                return Long.compare(y.ts, x.ts);
            }
        });
        for (Found f : found) {
            discovered.put(deviceJson(f.device, Integer.valueOf(f.rssi),
                    Long.valueOf(f.ts)));
        }
        o.put("discovered", discovered);
        o.put("discovered_count", discovered.length());
        return o;
    }

    private static String scanModeName(int mode) {
        switch (mode) {
            case BluetoothAdapter.SCAN_MODE_NONE: return "none";
            case BluetoothAdapter.SCAN_MODE_CONNECTABLE: return "connectable";
            case BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE:
                return "connectable_discoverable";
            default: return "unknown_" + mode;
        }
    }

    static JSONObject discoverable(Context ctx, int seconds) throws Exception {
        ensure(ctx);
        BluetoothAdapter a = adapter(ctx);
        int secs = seconds <= 0 ? 300 : Math.min(seconds, 3600);
        boolean called = false;
        String error = "";
        if (a != null) {
            try {
                if (!a.isEnabled()) a.enable();
                for (int i = 0; i < 20 && !a.isEnabled(); i++) sleepMs(500);
                // Hidden API: setScanMode(mode, durationSeconds).
                Method m = a.getClass().getMethod("setScanMode",
                        int.class, int.class);
                Object v = m.invoke(a,
                        BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE,
                        secs);
                called = Boolean.TRUE.equals(v);
            } catch (Exception e) {
                error = e.getClass().getSimpleName()
                        + (e.getCause() != null
                           ? ":" + e.getCause().getClass().getSimpleName()
                           : "");
            }
        }
        discoverableUntil = called
                ? System.currentTimeMillis() + secs * 1000L : 0;
        discoverableResult = called ? "setScanMode_ok" : "failed:" + error;
        startSppServer(ctx);
        sleepMs(800);
        JSONObject o = status(ctx);
        o.put("ok", called && o.optBoolean("discoverable", false));
        o.put("action_result", called);
        o.put("requested_seconds", secs);
        if (!error.isEmpty()) o.put("error", error);
        note("discoverable:" + secs + ":" + called
                + ":scan=" + (a == null ? -1 : a.getScanMode()));
        State.log(ctx, "bluetooth discoverable " + secs + "s called="
                + called + " scan_mode="
                + (a == null ? -1 : a.getScanMode()));
        return o;
    }

    private static synchronized void startSppServer(final Context ctx) {
        if (sppRunning) return;
        final BluetoothAdapter a = adapter(ctx);
        if (a == null) { sppState = "no_adapter"; return; }
        sppRunning = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    sppServer = a.listenUsingRfcommWithServiceRecord(
                            "Jarvis HY320", SPP_UUID);
                    sppState = "listening";
                    note("spp_listening");
                    while (sppRunning) {
                        BluetoothSocket sock = sppServer.accept();
                        sppState = "connected:"
                                + safeName(sock.getRemoteDevice());
                        note("spp_connected:"
                                + safeName(sock.getRemoteDevice()));
                        try {
                            java.io.OutputStream out =
                                    sock.getOutputStream();
                            out.write("JARVIS HY320\n".getBytes("UTF-8"));
                            out.flush();
                            sleepMs(1500);
                        } catch (Exception ignored) {}
                        try { sock.close(); } catch (Exception ignored) {}
                        sppState = "listening";
                    }
                } catch (Exception e) {
                    sppState = "failed:" + e.getClass().getSimpleName();
                    note("spp_failed:" + e.getClass().getSimpleName());
                } finally {
                    sppRunning = false;
                }
            }
        }, "jarvis-bt-spp").start();
    }

    static JSONObject setEnabled(Context ctx, boolean enable) throws Exception {
        ensure(ctx);
        JSONObject o = status(ctx);
        BluetoothAdapter a = adapter(ctx);
        boolean called = false;
        String error = "";
        if (a != null) {
            try { called = enable ? a.enable() : a.disable(); }
            catch (Exception e) { error = e.getClass().getSimpleName(); }
        }
        o.put("action_result", called);
        o.put("requested_enabled", enable);
        if (!error.isEmpty()) o.put("error", error);
        note((enable ? "enable:" : "disable:") + called);
        return o;
    }

    // v4.30: descoberta em segundo plano sem abrir tela (YouTube em
    // frente). No Android 11 startDiscovery() retorna false com
    // localização desligada/sem permissão; como Device Owner o Jarvis
    // concede a permissão e liga o modo de localização via DPM.
    private static void ensureLocationForDiscovery(Context ctx) {
        grantRuntimePermissions(ctx);
        try {
            if (!Tools.isDeviceOwner(ctx)) return;
            DevicePolicyManager dpm = (DevicePolicyManager)
                    ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
            ComponentName admin = new ComponentName(ctx, JarvisDeviceAdmin.class);
            // Settings.Secure.LOCATION_MODE: 0=off, 3=high accuracy.
            dpm.setSecureSetting(admin, "location_mode", "3");
            try { dpm.setLocationEnabled(admin, true); }
            catch (Exception ignored) {}
            note("location_mode_set:3");
        } catch (Exception e) {
            note("location_mode_failed:" + e.getClass().getSimpleName());
        }
    }

    static JSONObject discover(Context ctx, boolean start) throws Exception {
        ensure(ctx);
        BluetoothAdapter a = adapter(ctx);
        boolean called = false;
        String error = "";
        if (a != null) {
            try {
                if (start) {
                    ensureLocationForDiscovery(ctx);
                    if (a.isDiscovering()) a.cancelDiscovery();
                    for (int attempt = 0; attempt < 4 && !called; attempt++) {
                        if (attempt > 0) Thread.sleep(600L * attempt);
                        called = a.startDiscovery();
                        note("discovery_attempt:" + attempt + ":" + called);
                    }
                } else {
                    called = a.cancelDiscovery();
                }
            } catch (Exception e) { error = e.getClass().getSimpleName(); }
        }
        JSONObject o = status(ctx);
        o.put("action_result", called);
        o.put("discovery_requested", start);
        if (!error.isEmpty()) o.put("error", error);
        note((start ? "discovery_start:" : "discovery_cancel:") + called);
        return o;
    }

    private static BluetoothDevice resolve(Context ctx, String address, String name) {
        BluetoothAdapter a = adapter(ctx);
        if (a == null) return null;
        if (address != null && !address.trim().isEmpty()) {
            try { return a.getRemoteDevice(address.trim().toUpperCase()); }
            catch (Exception e) { return null; }
        }
        if (name == null || name.trim().isEmpty()) return null;
        String wanted = name.trim().toLowerCase();
        synchronized (BluetoothControl.class) {
            for (Found f : FOUND.values()) {
                if (f.name.toLowerCase().contains(wanted)) return f.device;
            }
        }
        try {
            Set<BluetoothDevice> set = a.getBondedDevices();
            if (set != null) for (BluetoothDevice d : set) {
                if (safeName(d).toLowerCase().contains(wanted)) return d;
            }
        } catch (Exception ignored) {}
        return null;
    }

    static JSONObject pair(Context ctx, String address, String name) throws Exception {
        ensure(ctx);
        BluetoothDevice d = resolve(ctx, address, name);
        JSONObject o = status(ctx);
        if (d == null) {
            o.put("ok", false);
            o.put("error", "device_not_found_run_discovery_first");
            return o;
        }
        pendingPairAddress = d.getAddress();
        boolean called = false;
        String error = "";
        try {
            int bond = d.getBondState();
            if (bond == BluetoothDevice.BOND_BONDED) {
                called = connectHid(ctx, d);
                o.put("already_bonded", true);
            } else if (bond == BluetoothDevice.BOND_BONDING) {
                called = true;
                o.put("already_bonding", true);
            } else {
                BluetoothAdapter a = adapter(ctx);
                if (a != null && a.isDiscovering()) a.cancelDiscovery();
                called = d.createBond();
            }
        } catch (Exception e) { error = e.getClass().getSimpleName(); }
        o.put("ok", called);
        o.put("action_result", called);
        o.put("device", deviceJson(d, null, null));
        o.put("confirmation", "system_dialog_may_require_phone_or_projector_confirmation");
        if (!error.isEmpty()) o.put("error", error);
        note("pair:" + safeName(d) + ":" + called);
        State.log(ctx, "bluetooth pair " + safeName(d) + " called=" + called);
        return o;
    }

    private static boolean connectHid(Context ctx, BluetoothDevice d) {
        requestHidProxy(ctx);
        if (hidHost == null || d == null) return false;
        try {
            Method m = hidHost.getClass().getMethod("connect", BluetoothDevice.class);
            Object v = m.invoke(hidHost, d);
            return Boolean.TRUE.equals(v);
        } catch (Exception e) {
            note("hid_connect_failed:" + e.getClass().getSimpleName());
            return false;
        }
    }

    private static boolean disconnectHid(Context ctx, BluetoothDevice d) {
        requestHidProxy(ctx);
        if (hidHost == null || d == null) return false;
        try {
            Method m = hidHost.getClass().getMethod("disconnect", BluetoothDevice.class);
            Object v = m.invoke(hidHost, d);
            return Boolean.TRUE.equals(v);
        } catch (Exception e) {
            note("hid_disconnect_failed:" + e.getClass().getSimpleName());
            return false;
        }
    }

    static JSONObject connect(Context ctx, String address, String name,
                              boolean connect) throws Exception {
        ensure(ctx);
        BluetoothDevice d = resolve(ctx, address, name);
        JSONObject o = status(ctx);
        if (d == null) {
            o.put("ok", false);
            o.put("error", "device_not_found");
            return o;
        }
        boolean called = connect ? connectHid(ctx, d) : disconnectHid(ctx, d);
        o.put("ok", called);
        o.put("action_result", called);
        o.put("hid_host_proxy", hidHost != null);
        o.put("device", deviceJson(d, null, null));
        if (!called) o.put("error", hidHost == null
                ? "hid_host_proxy_unavailable" : "hid_call_refused");
        note((connect ? "hid_connect:" : "hid_disconnect:")
                + safeName(d) + ":" + called);
        return o;
    }

    static JSONObject forget(Context ctx, String address, String name) throws Exception {
        ensure(ctx);
        BluetoothDevice d = resolve(ctx, address, name);
        JSONObject o = status(ctx);
        if (d == null) {
            o.put("ok", false);
            o.put("error", "device_not_found");
            return o;
        }
        disconnectHid(ctx, d);
        boolean called = false;
        String error = "";
        try {
            Method m = d.getClass().getMethod("removeBond");
            Object v = m.invoke(d);
            called = Boolean.TRUE.equals(v);
        } catch (Exception e) { error = e.getClass().getSimpleName(); }
        synchronized (BluetoothControl.class) { FOUND.remove(d.getAddress()); }
        o.put("ok", called);
        o.put("action_result", called);
        o.put("device", deviceJson(d, null, null));
        if (!error.isEmpty()) o.put("error", error);
        note("forget:" + safeName(d) + ":" + called);
        return o;
    }


    private static void setAutoPair(String state, String detail) {
        synchronized (BluetoothControl.class) {
            autoPairState = state;
            autoPairDetail = detail == null ? "" : detail;
            autoPairTs = System.currentTimeMillis();
        }
        note("auto_pair:" + state);
    }

    /** Best-effort foreground package; "" when unknown. */
    static String topPackage(Context ctx) {
        try {
            UsageStatsManager usm = (UsageStatsManager)
                    ctx.getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm != null) {
                long now = System.currentTimeMillis();
                UsageEvents ev = usm.queryEvents(now - 120000, now);
                UsageEvents.Event e = new UsageEvents.Event();
                String last = "";
                while (ev != null && ev.hasNextEvent()) {
                    ev.getNextEvent(e);
                    if (e.getEventType()
                            == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                        last = e.getPackageName();
                    }
                }
                if (last != null && !last.isEmpty()) return last;
            }
        } catch (Exception ignored) {}
        try {
            ActivityManager am = (ActivityManager)
                    ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                java.util.List<ActivityManager.RunningTaskInfo> tasks =
                        am.getRunningTasks(1);
                if (tasks != null && !tasks.isEmpty()
                        && tasks.get(0).topActivity != null) {
                    return tasks.get(0).topActivity.getPackageName();
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    private static boolean bringPairingDialog(Context ctx,
            BluetoothDevice d, int variant, int key) {
        try {
            Intent i = new Intent(
                    BluetoothDevice.ACTION_PAIRING_REQUEST);
            i.setComponent(new ComponentName("com.android.tv.settings",
                    "com.android.tv.settings.accessories"
                            + ".BluetoothPairingDialog"));
            i.putExtra(BluetoothDevice.EXTRA_DEVICE, d);
            i.putExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, variant);
            i.putExtra(BluetoothDevice.EXTRA_PAIRING_KEY, key);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            ctx.getApplicationContext().startActivity(i);
            return true;
        } catch (Exception e) {
            setAutoPair("dialog_launch_failed",
                    e.getClass().getSimpleName());
            return false;
        }
    }

    private static String injectOk(Context ctx) {
        // 1) Instrumentation (works only with INJECT_EVENTS granted).
        try {
            new Instrumentation().sendKeyDownUpSync(
                    KeyEvent.KEYCODE_DPAD_CENTER);
            return "instrumentation_ok";
        } catch (Exception e) {
            // fall through
        }
        // 2) Shell helper on loopback (started once via ADB, checks
        //    the top activity itself before injecting).
        try {
            java.net.DatagramSocket sock = new java.net.DatagramSocket();
            byte[] buf = (InputHelperBootstrap.authPrefix(ctx)
                    + "PAIR_CONFIRM").getBytes("UTF-8");
            sock.send(new java.net.DatagramPacket(buf, buf.length,
                    java.net.InetAddress.getByName("127.0.0.1"), 18769));
            sock.close();
            return "helper_udp_sent";
        } catch (Exception e) {
            return "inject_failed:" + e.getClass().getSimpleName();
        }
    }

    private static void autoConfirmPairing(final Context ctx,
            final BluetoothDevice d, final int variant, final int key) {
        final Context app = ctx.getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                String previousTop = topPackage(app);
                setAutoPair("starting", "previous_top=" + previousTop);
                boolean brought = bringPairingDialog(app, d, variant, key);
                boolean injected = false;
                for (int i = 0; i < 25 && !injected; i++) {
                    sleepMs(1000);
                    if (d.getBondState() == BluetoothDevice.BOND_BONDED) {
                        setAutoPair("bonded_without_inject", safeName(d));
                        break;
                    }
                    String top = topPackage(app);
                    boolean dialogTop = top.contains("tv.settings")
                            || top.contains("bluetooth");
                    if (dialogTop) {
                        String how = injectOk(app);
                        injected = true;
                        setAutoPair("injected_ok",
                                "top=" + top + " how=" + how);
                    } else if (i == 4 && brought) {
                        // Dialog may be behind YouTube; retry once.
                        brought = bringPairingDialog(app, d, variant, key);
                        setAutoPair("retry_dialog", "top=" + top);
                    }
                }
                if (!injected
                        && d.getBondState() != BluetoothDevice.BOND_BONDED) {
                    setAutoPair("blocked_top_not_dialog",
                            "top=" + topPackage(app)
                            + " previous=" + previousTop);
                }
                // Return to YouTube if we displaced it.
                for (int i = 0; i < 15; i++) {
                    sleepMs(1000);
                    if (d.getBondState() == BluetoothDevice.BOND_BONDED
                            || d.getBondState()
                                    == BluetoothDevice.BOND_NONE) break;
                }
                String topNow = topPackage(app);
                if (previousTop.contains("youtube")
                        && !topNow.contains("youtube")) {
                    try {
                        Intent launch = app.getPackageManager()
                                .getLeanbackLaunchIntentForPackage(
                                        previousTop);
                        if (launch == null) {
                            launch = app.getPackageManager()
                                    .getLaunchIntentForPackage(previousTop);
                        }
                        if (launch != null) {
                            launch.addFlags(
                                    Intent.FLAG_ACTIVITY_NEW_TASK);
                            app.startActivity(launch);
                            setAutoPair(autoPairState,
                                    autoPairDetail + " returned_youtube");
                        }
                    } catch (Exception ignored) {}
                }
            }
        }, "jarvis-auto-pair").start();
    }

    // -------------------------------------- companion coordination

    private static void setRepair(String state, String detail) {
        synchronized (BluetoothControl.class) {
            repairState = state;
            repairDetail = detail == null ? "" : detail;
            repairTs = System.currentTimeMillis();
        }
        note("repair:" + state);
    }

    static JSONObject companionStatus(Context ctx) throws Exception {
        JSONObject o = status(ctx);
        synchronized (BluetoothControl.class) {
            o.put("repair_state", repairState);
            o.put("repair_detail", repairDetail);
            o.put("repair_ts", repairTs);
            o.put("repair_running", repairRunning);
            o.put("last_diagnostic", lastDiagnostic);
            o.put("last_diagnostic_ts", lastDiagnosticTs);
        }
        o.put("ok", true);
        return o;
    }

    static JSONObject companionDiagnostic(Context ctx, JSONObject req)
            throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("app=").append(req.optString("app_version", "?"));
        sb.append(" registered=").append(req.optBoolean("hid_registered", false));
        sb.append(" connected=").append(req.optBoolean("hid_connected", false));
        sb.append(" status=").append(req.optString("status", ""));
        sb.append(" stats=").append(req.optString("stats", ""));
        sb.append(" phone_bond=").append(req.optString("phone_bond", ""));
        String history = req.optString("history", "");
        if (history.length() > 600) {
            history = history.substring(history.length() - 600);
        }
        sb.append(" history=").append(history);
        synchronized (BluetoothControl.class) {
            lastDiagnostic = sb.toString();
            lastDiagnosticTs = System.currentTimeMillis();
        }
        State.log(ctx, "companion_diagnostic " + sb);
        JSONObject o = companionStatus(ctx);
        o.put("diagnostic_received", true);
        return o;
    }

    /**
     * Async two-handed re-pair: forget the phone, discover it while
     * its HID service is registered, pair again so the host learns
     * the HID service in SDP, then try HID connect (the phone also
     * auto-connects after bond). Progress via companion_status.
     */
    static JSONObject companionRepair(final Context ctx, final String name)
            throws Exception {
        ensure(ctx);
        final String wanted = (name == null || name.trim().isEmpty())
                ? "Redmi 12" : name.trim();
        synchronized (BluetoothControl.class) {
            if (repairRunning) {
                JSONObject o = companionStatus(ctx);
                o.put("ok", true);
                o.put("already_running", true);
                return o;
            }
            repairRunning = true;
        }
        setRepair("starting", "re-pareando " + wanted);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    repairSequence(ctx, wanted);
                } catch (Exception e) {
                    setRepair("error", e.getClass().getSimpleName());
                } finally {
                    synchronized (BluetoothControl.class) {
                        repairRunning = false;
                    }
                }
            }
        }, "jarvis-companion-repair").start();
        JSONObject o = companionStatus(ctx);
        o.put("ok", true);
        o.put("repair_started", true);
        o.put("device_name", wanted);
        return o;
    }

    private static void sleepMs(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private static void repairSequence(Context ctx, String wanted)
            throws Exception {
        BluetoothDevice existing = resolve(ctx, "", wanted);
        if (existing != null
                && existing.getBondState() == BluetoothDevice.BOND_BONDED) {
            setRepair("forgetting", "esquecendo bond antigo de " + wanted);
            forget(ctx, existing.getAddress(), "");
            for (int i = 0; i < 10; i++) {
                sleepMs(1000);
                if (existing.getBondState() == BluetoothDevice.BOND_NONE) break;
            }
        }
        synchronized (BluetoothControl.class) {
            FOUND.clear();
        }
        boolean found = false;
        for (int round = 0; round < 2 && !found; round++) {
            setRepair("discovering", "procurando " + wanted
                    + " (rodada " + (round + 1) + ")");
            discover(ctx, true);
            for (int i = 0; i < 14 && !found; i++) {
                sleepMs(1000);
                BluetoothDevice d = resolve(ctx, "", wanted);
                if (d != null) {
                    synchronized (BluetoothControl.class) {
                        found = FOUND.containsKey(d.getAddress());
                    }
                }
            }
        }
        if (!found) {
            setRepair("error_not_found",
                    wanted + " não apareceu; confirme visibilidade no celular");
            return;
        }
        setRepair("pairing", "pareando " + wanted + " com HID registrado");
        JSONObject paired = pair(ctx, "", wanted);
        if (!paired.optBoolean("ok", false)) {
            setRepair("error_pair_refused",
                    paired.optString("error", "createBond recusado"));
            return;
        }
        for (int i = 0; i < 35; i++) {
            sleepMs(1000);
            BluetoothDevice d = resolve(ctx, "", wanted);
            if (d != null
                    && d.getBondState() == BluetoothDevice.BOND_BONDED) {
                boolean hid = connectHid(ctx, d);
                setRepair("bonded", wanted + " pareado; HID host connect="
                        + hid + " (celular também conecta)");
                State.log(ctx, "companion_repair bonded " + wanted);
                return;
            }
        }
        setRepair("error_bond_timeout",
                "confirmação de pareamento não concluiu no prazo");
    }
}
