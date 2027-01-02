import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.File;
import java.nio.file.Files;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Fast shell input helper (v2, replaces JarvisPairHelper).
 *
 * Runs as shell via app_process, loopback UDP 127.0.0.1:18769 only.
 * Injects directly through InputManager (reflection, hidden API the
 * shell uid is allowed to use -- same route as the `input` command
 * and scrcpy), so a button costs milliseconds instead of spawning
 * /system/bin/input per key (measured 1.3-8 s per process on this
 * RK3326, serialised in one queue: that was the ~1 s Remote delay).
 *
 * Queues are separate: buttons (KEY/TAP/SCROLL/TEXT) run serially in
 * order; mouse hover moves are latest-wins in their own lane and can
 * never queue up behind, or block, a button.
 *
 * Protocol (one datagram per command, ACK "OK <inject_ms>" after the
 * injection for buttons, "OK" for ping/move):
 *   PING -> PONG2
 *   KEY <keycode>
 *   TAP <x> <y> <button 1=left 2=right>
 *   SCROLL <x> <y> <ticks>
 *   TEXT <base64>
 *   HOVER <x> <y>          (mouse lane, latest-wins)
 *   PAIR_CONFIRM           (legacy: DPAD_CENTER only on pairing dialog)
 *   A11Y_STATUS            -> OK enabled=<0|1> listed=<0|1>
 *   A11Y_ENABLE            -> OK enabled=1 listed=1 (preserva servicos)
 *   A11Y_DISABLE           -> OK enabled=<0|1> listed=0 (so o Jarvis sai)
 *   STATS -> STATS injected=<n> last_ms=<n> max_ms=<n>
 *   EXIT
 */
public final class JarvisInputHelper {
    private static Object inputManager;
    private static Method injectMethod;
    private static final AtomicLong injected = new AtomicLong();
    private static final AtomicLong lastMs = new AtomicLong(-1);
    private static final AtomicLong maxMs = new AtomicLong();
    private static final AtomicReference<int[]> pendingHover =
            new AtomicReference<int[]>();

    private JarvisInputHelper() {}

    private static boolean inject(android.view.InputEvent event) {
        try {
            // INJECT_INPUT_EVENT_MODE_ASYNC = 0: hand to InputDispatcher
            // and return; waiting for finish only adds latency here.
            Object r = injectMethod.invoke(inputManager, event, 0);
            return r instanceof Boolean && (Boolean) r;
        } catch (Exception e) {
            System.out.println("inject_failed " + e);
            System.out.flush();
            return false;
        }
    }

    private static boolean key(int code) {
        long now = SystemClock.uptimeMillis();
        int source = (code >= 19 && code <= 23)
                ? InputDevice.SOURCE_DPAD : InputDevice.SOURCE_KEYBOARD;
        boolean down = inject(new KeyEvent(now, now, KeyEvent.ACTION_DOWN,
                code, 0, 0, 0, 0, 0, source));
        boolean up = inject(new KeyEvent(now, SystemClock.uptimeMillis(),
                KeyEvent.ACTION_UP, code, 0, 0, 0, 0, 0, source));
        return down && up;
    }

    private static MotionEvent mouseEvent(int action, float x, float y,
                                          int buttonState, float vscroll) {
        long now = SystemClock.uptimeMillis();
        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0;
        pp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = x;
        pc.y = y;
        pc.pressure = buttonState != 0 ? 1f : 0f;
        pc.size = 1f;
        if (vscroll != 0f) {
            pc.setAxisValue(MotionEvent.AXIS_VSCROLL, vscroll);
        }
        MotionEvent e = MotionEvent.obtain(now, now, action, 1,
                new MotionEvent.PointerProperties[]{pp},
                new MotionEvent.PointerCoords[]{pc},
                0, buttonState, 1f, 1f, 0, 0,
                InputDevice.SOURCE_MOUSE, 0);
        return e;
    }

    private static boolean tap(int x, int y, int button) {
        int bs = button == 2 ? MotionEvent.BUTTON_SECONDARY
                : MotionEvent.BUTTON_PRIMARY;
        boolean ok = inject(mouseEvent(MotionEvent.ACTION_HOVER_MOVE, x, y, 0, 0));
        ok &= inject(mouseEvent(MotionEvent.ACTION_DOWN, x, y, bs, 0));
        // Right click on Android TV apps is usually long-press; keep a
        // short hold for button 2 without blocking the button lane long.
        if (button == 2) {
            try { Thread.sleep(120); } catch (InterruptedException ignored) {}
        }
        ok &= inject(mouseEvent(MotionEvent.ACTION_UP, x, y, 0, 0));
        return ok;
    }

    private static boolean scroll(int x, int y, int ticks) {
        return inject(mouseEvent(MotionEvent.ACTION_SCROLL, x, y, 0,
                (float) ticks));
    }

    private static boolean text(String s) {
        KeyCharacterMap kcm = KeyCharacterMap.load(
                KeyCharacterMap.VIRTUAL_KEYBOARD);
        KeyEvent[] events = kcm.getEvents(s.toCharArray());
        if (events == null) return false;
        boolean ok = true;
        for (KeyEvent e : events) ok &= inject(e);
        return ok;
    }

    private static String topActivity() {
        try {
            Process p = new ProcessBuilder("/system/bin/dumpsys",
                    "activity", "activities")
                    .redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream()));
            String line;
            String found = "";
            while ((line = r.readLine()) != null) {
                if (line.contains("mResumedActivity")) { found = line.trim(); break; }
            }
            p.destroy();
            return found;
        } catch (Exception e) {
            return "";
        }
    }

    private static String secret = "";

    // Acessibilidade do Jarvis (paridade MuseDive): componente fixo no
    // codigo, nunca vindo do chamador. O helper shell escreve
    // Settings.Secure preservando qualquer servico ja habilitado, le
    // de volta e so responde OK com a pos-condicao provada. Se a build
    // do HY320 recusar, responde ERR com o estado real -- sem fingir.
    private static final String A11Y_COMPONENT =
            "com.thedrackjesus.jarvislauncher/"
            + "com.thedrackjesus.jarvislauncher.JarvisAccessibilityService";

    private static String settingsGet(String key) {
        try {
            Process p = new ProcessBuilder("/system/bin/settings",
                    "get", "secure", key)
                    .redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream()));
            String line = r.readLine();
            p.waitFor();
            return line == null ? "" : line.trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean settingsPut(String key, String value) {
        try {
            Process p = new ProcessBuilder("/system/bin/settings",
                    "put", "secure", key, value)
                    .redirectErrorStream(true).start();
            // Drena a saida para o processo nao travar em pipe cheio.
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream()));
            while (r.readLine() != null) {
                // descarta
            }
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static java.util.List<String> a11yServices() {
        java.util.List<String> out = new java.util.ArrayList<String>();
        String raw = settingsGet("enabled_accessibility_services");
        if (raw.isEmpty() || "null".equals(raw)) return out;
        for (String part : raw.split(":")) {
            String item = part.trim();
            if (!item.isEmpty()) out.add(item);
        }
        return out;
    }

    private static boolean a11yListed() {
        for (String item : a11yServices()) {
            if (item.equalsIgnoreCase(A11Y_COMPONENT)) return true;
        }
        return false;
    }

    private static boolean a11yEnabledFlag() {
        return "1".equals(settingsGet("accessibility_enabled"));
    }

    private static String a11yStatusReply() {
        return "OK enabled=" + (a11yEnabledFlag() ? "1" : "0")
                + " listed=" + (a11yListed() ? "1" : "0");
    }

    private static String a11yEnable() {
        java.util.List<String> services = a11yServices();
        boolean listed = false;
        for (String item : services) {
            if (item.equalsIgnoreCase(A11Y_COMPONENT)) listed = true;
        }
        if (!listed) {
            services.add(A11Y_COMPONENT);
            StringBuilder joined = new StringBuilder();
            for (String item : services) {
                if (joined.length() > 0) joined.append(':');
                joined.append(item);
            }
            if (!settingsPut("enabled_accessibility_services",
                    joined.toString())) {
                return "ERR a11y_put_failed " + a11yStatusReply().substring(3);
            }
        }
        if (!a11yEnabledFlag()) {
            settingsPut("accessibility_enabled", "1");
        }
        // Pos-condicao lida de volta: OK so se listado e ligado.
        if (a11yListed() && a11yEnabledFlag()) return a11yStatusReply();
        return "ERR a11y_not_enabled " + a11yStatusReply().substring(3);
    }

    private static String a11yDisable() {
        java.util.List<String> services = a11yServices();
        java.util.List<String> kept = new java.util.ArrayList<String>();
        for (String item : services) {
            if (!item.equalsIgnoreCase(A11Y_COMPONENT)) kept.add(item);
        }
        if (kept.size() != services.size()) {
            StringBuilder joined = new StringBuilder();
            for (String item : kept) {
                if (joined.length() > 0) joined.append(':');
                joined.append(item);
            }
            // Lista vazia: grava vazio e desliga a flag; com outros
            // servicos, a flag fica como esta (nao derruba terceiros).
            if (!settingsPut("enabled_accessibility_services",
                    joined.toString())) {
                return "ERR a11y_put_failed " + a11yStatusReply().substring(3);
            }
            if (kept.isEmpty()) settingsPut("accessibility_enabled", "0");
        }
        if (!a11yListed()) return a11yStatusReply();
        return "ERR a11y_not_disabled " + a11yStatusReply().substring(3);
    }

    private static boolean authOk(String msg) {
        if (secret.isEmpty()) return false;
        String prefix = "AUTH " + secret + " ";
        if (msg.length() <= prefix.length()) return false;
        int diff = 0;
        for (int i = 0; i < prefix.length(); i++) {
            diff |= msg.charAt(i) ^ prefix.charAt(i);
        }
        return diff == 0;
    }

    public static void main(String[] args) throws Exception {
        // Secret file is shell-owned 0600 in /data/local/tmp, written
        // by the launcher bootstrap. No secret = refuse everything:
        // loopback alone is not authentication (any local app could
        // otherwise inject keys).
        if (args.length > 0) {
            try {
                secret = new String(Files.readAllBytes(
                        new File(args[0]).toPath()),
                        StandardCharsets.UTF_8).trim();
            } catch (Exception ignored) { secret = ""; }
        }
        Looper.prepareMainLooper();
        Class<?> imClass = Class.forName("android.hardware.input.InputManager");
        Method getInstance = imClass.getMethod("getInstance");
        inputManager = getInstance.invoke(null);
        injectMethod = imClass.getMethod("injectInputEvent",
                android.view.InputEvent.class, int.class);

        final DatagramSocket sock = new DatagramSocket(
                18769, InetAddress.getByName("127.0.0.1"));
        ExecutorService buttons = Executors.newSingleThreadExecutor();
        ExecutorService mouse = Executors.newSingleThreadExecutor();
        System.out.println("input_helper listening 127.0.0.1:18769 direct=1 auth=" + (!secret.isEmpty()));
        System.out.flush();
        byte[] buf = new byte[4096];
        while (true) {
            final DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            sock.receive(pkt);
            final String msg = new String(pkt.getData(), 0, pkt.getLength(),
                    StandardCharsets.UTF_8).trim();
            final InetAddress from = pkt.getAddress();
            final int fromPort = pkt.getPort();
            if (!authOk(msg)) {
                reply(sock, from, fromPort, "ERR auth");
                continue;
            }
            final String cmd = msg.substring(
                    ("AUTH " + secret + " ").length());
            if ("EXIT".equals(cmd)) break;
            if ("PING".equals(cmd)) {
                reply(sock, from, fromPort, "PONG2");
                continue;
            }
            if ("A11Y_STATUS".equals(cmd) || "A11Y_ENABLE".equals(cmd)
                    || "A11Y_DISABLE".equals(cmd)) {
                final String a11yCmd = cmd;
                buttons.execute(new Runnable() {
                    @Override public void run() {
                        String result;
                        try {
                            if ("A11Y_ENABLE".equals(a11yCmd)) {
                                result = a11yEnable();
                            } else if ("A11Y_DISABLE".equals(a11yCmd)) {
                                result = a11yDisable();
                            } else {
                                result = a11yStatusReply();
                            }
                        } catch (Exception e) {
                            result = "ERR a11y_failed";
                        }
                        reply(sock, from, fromPort, result);
                    }
                });
                continue;
            }
            if ("STATS".equals(cmd)) {
                reply(sock, from, fromPort, "STATS injected=" + injected.get()
                        + " last_ms=" + lastMs.get() + " max_ms=" + maxMs.get());
                continue;
            }
            if (cmd.startsWith("HOVER ")) {
                String[] a = cmd.split(" ");
                try {
                    pendingHover.set(new int[]{
                            Integer.parseInt(a[1]), Integer.parseInt(a[2])});
                } catch (Exception ignored) {}
                reply(sock, from, fromPort, "OK");
                mouse.execute(new Runnable() {
                    @Override public void run() {
                        int[] h = pendingHover.getAndSet(null);
                        if (h != null) {
                            inject(mouseEvent(MotionEvent.ACTION_HOVER_MOVE,
                                    h[0], h[1], 0, 0));
                        }
                    }
                });
                continue;
            }
            if ("PAIR_CONFIRM".equals(cmd)) {
                reply(sock, from, fromPort, "OK");
                new Thread(new Runnable() {
                    @Override public void run() {
                        for (int i = 0; i < 25; i++) {
                            if (topActivity().contains("BluetoothPairingDialog")) {
                                key(23);
                                System.out.println("pair_confirm injected");
                                System.out.flush();
                                return;
                            }
                            try { Thread.sleep(1000); }
                            catch (InterruptedException ignored) {}
                        }
                    }
                }).start();
                continue;
            }
            if (cmd.startsWith("KEY ") || cmd.startsWith("TAP ")
                    || cmd.startsWith("SCROLL ") || cmd.startsWith("TEXT ")) {
                buttons.execute(new Runnable() {
                    @Override public void run() {
                        long t0 = SystemClock.uptimeMillis();
                        boolean ok = false;
                        try {
                            String[] a = cmd.split(" ");
                            if ("KEY".equals(a[0])) {
                                ok = key(Integer.parseInt(a[1]));
                            } else if ("TAP".equals(a[0])) {
                                ok = tap(Integer.parseInt(a[1]),
                                        Integer.parseInt(a[2]),
                                        a.length > 3 ? Integer.parseInt(a[3]) : 1);
                            } else if ("SCROLL".equals(a[0])) {
                                ok = scroll(Integer.parseInt(a[1]),
                                        Integer.parseInt(a[2]),
                                        Integer.parseInt(a[3]));
                            } else {
                                ok = text(new String(Base64.getDecoder()
                                        .decode(a[1]), StandardCharsets.UTF_8));
                            }
                        } catch (Exception e) {
                            System.out.println("cmd_failed " + cmd.split(" ")[0] + " " + e);
                            System.out.flush();
                        }
                        long ms = SystemClock.uptimeMillis() - t0;
                        injected.incrementAndGet();
                        lastMs.set(ms);
                        long prev;
                        do {
                            prev = maxMs.get();
                        } while (ms > prev && !maxMs.compareAndSet(prev, ms));
                        reply(sock, from, fromPort,
                                (ok ? "OK " : "ERR ") + ms);
                    }
                });
            }
        }
        sock.close();
        buttons.shutdownNow();
        mouse.shutdownNow();
    }

    private static void reply(DatagramSocket sock, InetAddress to, int port,
                              String s) {
        try {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            sock.send(new DatagramPacket(b, b.length, to, port));
        } catch (Exception ignored) {}
    }
}
