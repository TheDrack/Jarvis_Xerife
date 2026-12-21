package com.thedrackjesus.jarvislauncher;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.bluetooth.BluetoothHidDeviceAppQosSettings;
import android.bluetooth.BluetoothHidDeviceAppSdpSettings;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Bluetooth HID companion: the PHONE registers as a real Bluetooth
 * keyboard + mouse + media remote (BluetoothHidDevice, Android 9+), and
 * the projector receives physical input inside any app. This is the
 * legitimate no-root, no-accessibility route to remote clicking: the
 * projector cannot tell it apart from its own USB remote/mouse.
 *
 * Requirements, honestly: phone ROM must expose the HID Device profile
 * (most do, some block it), projector Bluetooth must accept HID hosts,
 * and the user pairs once on both screens. Input then travels phone ->
 * Bluetooth -> projector; the Jarvis agent reaches the phone over LAN.
 */
final class HidBridge {
    interface Listener {
        void onStatus(String status);
    }

    // HID report descriptor: ID 1 keyboard, ID 2 mouse, ID 3 consumer.
    private static final byte[] DESCRIPTOR = {
            // Keyboard
            0x05, 0x01, 0x09, 0x06, (byte) 0xA1, 0x01, (byte) 0x85, 0x01,
            0x05, 0x07, 0x19, (byte) 0xE0, 0x29, (byte) 0xE7, 0x15, 0x00,
            0x25, 0x01, 0x75, 0x01, (byte) 0x95, 0x08, (byte) 0x81, 0x02,
            (byte) 0x95, 0x01, 0x75, 0x08, (byte) 0x81, 0x03,
            (byte) 0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65,
            0x05, 0x07, 0x19, 0x00, 0x29, 0x65, (byte) 0x81, 0x00,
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
            // Consumer control (media / home / back)
            0x05, 0x0C, 0x09, 0x01, (byte) 0xA1, 0x01, (byte) 0x85, 0x03,
            0x15, 0x00, 0x26, (byte) 0xFF, 0x03, 0x19, 0x00, 0x2A,
            (byte) 0xFF, 0x03, 0x75, 0x10, (byte) 0x95, 0x01,
            (byte) 0x81, 0x00, (byte) 0xC0,
    };

    private static BluetoothHidDevice hid;
    private static BluetoothDevice host;
    private static volatile String status = "desligado";
    private static Listener listener;
    private static volatile long lastKeyTs;
    private static volatile int lastKeyUsage = -1;

    private HidBridge() {}

    static String status() {
        return status;
    }

    static boolean isConnected() {
        return hid != null && host != null;
    }

    private static void setStatus(String s) {
        status = s;
        Listener l = listener;
        if (l != null) l.onStatus(s);
    }

    static void start(Context ctx, Listener l) {
        listener = l;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            setStatus("Android do celular antigo demais para HID (precisa 9+)");
            return;
        }
        BluetoothManager manager = (BluetoothManager)
                ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) {
            setStatus("Bluetooth indisponível neste aparelho");
            return;
        }
        if (!adapter.isEnabled()) {
            setStatus("Ligue o Bluetooth do celular e tente de novo");
            return;
        }
        setStatus("registrando HID…");
        adapter.getProfileProxy(ctx, new BluetoothProfile.ServiceListener() {
            @Override
            public void onServiceConnected(int profile, BluetoothProfile proxy) {
                if (profile != BluetoothProfile.HID_DEVICE) return;
                hid = (BluetoothHidDevice) proxy;
                BluetoothHidDeviceAppSdpSettings sdp =
                        new BluetoothHidDeviceAppSdpSettings(
                                "Jarvis Remote", "Jarvis HID keyboard mouse",
                                "TheDrack", BluetoothHidDevice.SUBCLASS1_COMBO,
                                DESCRIPTOR);
                BluetoothHidDeviceAppQosSettings qos =
                        new BluetoothHidDeviceAppQosSettings(
                                BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
                                800, 9, 0, 11250, -1);
                Executor executor = Executors.newSingleThreadExecutor();
                boolean ok = hid.registerApp(sdp, null, qos, executor,
                        new BluetoothHidDevice.Callback() {
                            @Override
                            public void onAppStatusChanged(BluetoothDevice plugged,
                                                           boolean registered) {
                                setStatus(registered
                                        ? "HID registrado — pareie o projetor com este celular"
                                        : "ROM do celular bloqueou o HID Device");
                            }

                            @Override
                            public void onConnectionStateChanged(BluetoothDevice device,
                                                                 int state) {
                                if (state == BluetoothProfile.STATE_CONNECTED) {
                                    host = device;
                                    setStatus("conectado ao projetor: "
                                            + safeName(device));
                                } else if (state
                                        == BluetoothProfile.STATE_DISCONNECTED) {
                                    if (device.equals(host)) host = null;
                                    setStatus("desconectado — HID registrado, aguardando");
                                }
                            }
                        });
                if (!ok) setStatus("registerApp recusado pela ROM do celular");
            }

            @Override
            public void onServiceDisconnected(int profile) {
                if (profile == BluetoothProfile.HID_DEVICE) {
                    hid = null;
                    host = null;
                    setStatus("serviço HID caiu");
                }
            }
        }, BluetoothProfile.HID_DEVICE);
    }

    private static String safeName(BluetoothDevice device) {
        try {
            String name = device.getName();
            return name == null ? device.getAddress() : name;
        } catch (SecurityException e) {
            return device.getAddress();
        }
    }

    static boolean connect(BluetoothDevice device) {
        if (hid == null || device == null) return false;
        try {
            return hid.connect(device);
        } catch (SecurityException e) {
            setStatus("sem permissão Bluetooth no celular");
            return false;
        }
    }

    private static boolean report(int id, byte[] data) {
        if (hid == null || host == null) return false;
        try {
            return hid.sendReport(host, id, data);
        } catch (SecurityException e) {
            return false;
        }
    }

    static boolean key(int hidUsage) {
        if (hidUsage <= 0) return false;
        long now = System.currentTimeMillis();
        if (hidUsage == lastKeyUsage && now - lastKeyTs < 70L) return true;
        lastKeyUsage = hidUsage;
        lastKeyTs = now;
        boolean down = report(1, new byte[]{0, 0, (byte) hidUsage, 0, 0, 0, 0, 0});
        boolean up = report(1, new byte[8]);
        return down || up;
    }

    static boolean consumer(int usage) {
        boolean down = report(3, new byte[]{(byte) (usage & 0xFF),
                (byte) ((usage >> 8) & 0xFF)});
        boolean up = report(3, new byte[2]);
        return down || up;
    }

    static boolean mouseMove(int dx, int dy) {
        int remainingX = dx;
        int remainingY = dy;
        boolean any = false;
        while (remainingX != 0 || remainingY != 0) {
            int stepX = clamp(remainingX);
            int stepY = clamp(remainingY);
            any |= report(2, new byte[]{0, (byte) stepX, (byte) stepY, 0});
            remainingX -= stepX;
            remainingY -= stepY;
        }
        return any;
    }

    static boolean mouseClick(int button) {
        int mask = button == 2 ? 0x02 : button == 3 ? 0x04 : 0x01;
        boolean down = report(2, new byte[]{(byte) mask, 0, 0, 0});
        boolean up = report(2, new byte[4]);
        return down || up;
    }

    static boolean mouseWheel(int amount) {
        return report(2, new byte[]{0, 0, 0, (byte) clamp(amount)});
    }

    private static int clamp(int v) {
        return Math.max(-127, Math.min(127, v));
    }

    /** Named remote keys shared by the phone UI and the LAN endpoint. */
    static boolean namedKey(String name) {
        if (name == null) return false;
        switch (name.toLowerCase()) {
            case "up": return key(0x52);
            case "down": return key(0x51);
            case "left": return key(0x50);
            case "right": return key(0x4F);
            case "ok": case "center": case "enter": return key(0x28);
            case "esc": case "escape": return key(0x29);
            case "back": return consumer(0x0224); // AC Back
            case "home": return consumer(0x0223); // AC Home
            case "menu": return key(0x65); // Application
            case "tab": return key(0x2B);
            case "space": return key(0x2C);
            case "del": case "backspace": return key(0x2A);
            case "play_pause": return consumer(0x00CD);
            case "next": return consumer(0x00B5);
            case "prev": return consumer(0x00B6);
            case "vol_up": return consumer(0x00E9);
            case "vol_down": return consumer(0x00EA);
            case "mute": return consumer(0x00E2);
            default: return false;
        }
    }

    static boolean typeText(String text) {
        if (text == null) return false;
        boolean any = false;
        for (int i = 0; i < text.length(); i++) {
            int usage = usageForChar(text.charAt(i));
            if (usage > 0) any |= key(usage);
        }
        return any;
    }

    private static int usageForChar(char c) {
        if (c >= 'a' && c <= 'z') return 0x04 + (c - 'a');
        if (c >= 'A' && c <= 'Z') return 0x04 + (c - 'A');
        if (c >= '1' && c <= '9') return 0x1E + (c - '1');
        switch (c) {
            case '0': return 0x27;
            case ' ': return 0x2C;
            case '\n': return 0x28;
            case '\t': return 0x2B;
            case '-': return 0x2D;
            case '=': return 0x2E;
            case '.': return 0x37;
            case ',': return 0x36;
            case '/': return 0x38;
            default: return -1;
        }
    }
}
