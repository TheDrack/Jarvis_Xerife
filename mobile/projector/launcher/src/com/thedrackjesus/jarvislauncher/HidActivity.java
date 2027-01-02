package com.thedrackjesus.jarvislauncher;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Phone-side companion: this phone becomes the projector's Bluetooth
 * mouse/keyboard/remote. Manual trackpad + D-pad here, and a token LAN
 * endpoint (port 18766) so the Jarvis agent can click/type inside any
 * projector app: Muse -> LAN -> phone -> Bluetooth HID -> projector.
 * Pairing is done by the user on both screens, once.
 */
public class HidActivity extends Activity {
    static final int HID_PORT = 18766;
    private TextView statusView;
    private LinearLayout bondedBox;
    private volatile boolean serverRunning;
    private ServerSocket serverSocket;
    private float lastX;
    private float lastY;
    private long downTs;
    private float moved;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 31
                && checkSelfPermission("android.permission.BLUETOOTH_CONNECT")
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    "android.permission.BLUETOOTH_CONNECT",
                    "android.permission.BLUETOOTH_ADVERTISE"}, 77);
        }
        setContentView(buildUi());
        HidBridge.start(this, new HidBridge.Listener() {
            @Override
            public void onStatus(final String status) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (statusView != null) {
                            statusView.setText(status + "\nLAN do controle: http://"
                                    + LanServer.localIp() + ":" + HID_PORT
                                    + (State.isOwnerMode(HidActivity.this)
                                            ? "  token: "
                                                    + State.token(
                                                            HidActivity.this)
                                            : "  modo cliente"));
                        }
                        refreshBonded();
                    }
                });
            }
        });
        startLanEndpoint();
    }

    @Override
    protected void onDestroy() {
        serverRunning = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(7, 13, 26));
        root.setPadding(24, 18, 24, 18);

        TextView title = new TextView(this);
        title.setText("Jarvis Remote (HID Bluetooth)");
        title.setTextSize(24);
        title.setTextColor(Color.rgb(0, 200, 255));
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setTextSize(14);
        statusView.setTextColor(Color.rgb(140, 220, 180));
        statusView.setPadding(0, 8, 0, 8);
        root.addView(statusView);

        TextView steps = new TextView(this);
        steps.setText("1) Toque em \"Ficar visível\" e aceite.  "
                + "2) No projetor: Configurações Jarvis > Rede > Bluetooth > "
                + "parear com este celular.  "
                + "3) Se já estiver pareado, toque no nome abaixo para conectar.");
        steps.setTextSize(13);
        steps.setTextColor(Color.rgb(160, 185, 215));
        root.addView(steps);

        root.addView(button("Ficar visível para parear", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    Intent discoverable = new Intent(
                            BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
                    discoverable.putExtra(
                            BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300);
                    startActivity(discoverable);
                } catch (Exception e) {
                    toast("Visibilidade indisponível: " + e.getClass().getSimpleName());
                }
            }
        }));

        bondedBox = new LinearLayout(this);
        bondedBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(bondedBox);

        TextView padLabel = new TextView(this);
        padLabel.setText("Trackpad: arraste para mover o mouse no projetor, toque para clicar");
        padLabel.setTextSize(13);
        padLabel.setTextColor(Color.rgb(160, 185, 215));
        padLabel.setPadding(0, 14, 0, 6);
        root.addView(padLabel);

        View pad = new View(this);
        pad.setBackgroundColor(Color.rgb(13, 24, 44));
        pad.setMinimumHeight(420);
        pad.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        lastX = event.getX();
                        lastY = event.getY();
                        downTs = System.currentTimeMillis();
                        moved = 0;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getX() - lastX;
                        float dy = event.getY() - lastY;
                        moved += Math.abs(dx) + Math.abs(dy);
                        HidBridge.mouseMove(Math.round(dx * 1.6f),
                                Math.round(dy * 1.6f));
                        lastX = event.getX();
                        lastY = event.getY();
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (moved < 24
                                && System.currentTimeMillis() - downTs < 350) {
                            HidBridge.mouseClick(1);
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });
        root.addView(pad, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 420));

        String[][] keys = {
                {"←", "left"}, {"↑", "up"}, {"↓", "down"}, {"→", "right"},
                {"OK", "ok"}, {"Voltar", "back"}, {"Home", "home"},
                {"Menu", "menu"}, {"Play/Pause", "play_pause"},
                {"Vol−", "vol_down"}, {"Vol+", "vol_up"}, {"Clique dir.", "rclick"},
        };
        LinearLayout row = null;
        for (int i = 0; i < keys.length; i++) {
            if (i % 4 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                root.addView(row);
            }
            final String key = keys[i][1];
            Button b = button(keys[i][0], new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean ok = "rclick".equals(key)
                            ? HidBridge.mouseClick(2) : HidBridge.namedKey(key);
                    if (!ok) toast("HID não conectado ao projetor ainda");
                }
            });
            row.addView(b, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        return scroll;
    }

    private Button button(String label, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(15);
        b.setTextColor(Color.WHITE);
        b.setFocusable(true);
        b.setBackgroundColor(Color.rgb(18, 34, 60));
        b.setGravity(Gravity.CENTER);
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(4, 4, 4, 4);
        b.setLayoutParams(lp);
        return b;
    }

    private void refreshBonded() {
        if (bondedBox == null) return;
        bondedBox.removeAllViews();
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return;
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null || bonded.isEmpty()) {
                TextView tv = new TextView(this);
                tv.setText("Nenhum aparelho pareado ainda.");
                tv.setTextColor(Color.rgb(160, 185, 215));
                bondedBox.addView(tv);
                return;
            }
            for (final BluetoothDevice device : bonded) {
                String name;
                try {
                    name = device.getName();
                } catch (SecurityException e) {
                    name = null;
                }
                bondedBox.addView(button("Conectar: "
                        + (name == null ? device.getAddress() : name),
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                if (!HidBridge.connect(device)) {
                                    toast("Não conectou; confira o pareamento no projetor");
                                }
                            }
                        }));
            }
        } catch (SecurityException e) {
            TextView tv = new TextView(this);
            tv.setText("Permissão Bluetooth pendente no celular.");
            tv.setTextColor(Color.rgb(255, 160, 140));
            bondedBox.addView(tv);
        }
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------ LAN endpoint (agent)

    private void startLanEndpoint() {
        if (serverRunning) return;
        serverRunning = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (serverRunning) {
                    try {
                        serverSocket = new ServerSocket(HID_PORT);
                        while (serverRunning) {
                            Socket socket = serverSocket.accept();
                            handle(socket);
                        }
                    } catch (Exception ignored) {
                        if (!serverRunning) break;
                        try {
                            Thread.sleep(2000L);
                        } catch (InterruptedException e) {
                            break;
                        }
                    }
                }
            }
        }, "jarvis-hid-lan");
        t.setDaemon(true);
        t.start();
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
            int matched = 0;
            int b;
            while ((b = in.read()) >= 0) {
                headBuf.write(b);
                if ((matched == 0 || matched == 2) && b == '\r') matched++;
                else if ((matched == 1 || matched == 3) && b == '\n') matched++;
                else matched = (b == '\r') ? 1 : 0;
                if (matched == 4 || headBuf.size() > 16384) break;
            }
            String head = new String(headBuf.toByteArray(), StandardCharsets.UTF_8);
            String[] lines = head.split("\r\n");
            String token = null;
            int len = 0;
            for (String line : lines) {
                String lower = line.toLowerCase();
                if (lower.startsWith("x-jarvis-token:")) {
                    token = line.substring(line.indexOf(':') + 1).trim();
                } else if (lower.startsWith("content-length:")) {
                    len = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
                }
            }
            JSONObject out = new JSONObject();
            java.util.Set<String> hidScopes = token == null ? null
                    : AgentAccess.scopesFor(this, token);
            boolean hidOwner = State.isOwnerMode(this)
                    && State.tokenMatches(this, token);
            if (!hidOwner && (hidScopes == null
                    || !hidScopes.contains("remote"))) {
                out.put("ok", false);
                out.put("error", "unauthorized");
                respond(socket, 401, out);
                return;
            }
            byte[] buf = new byte[Math.max(0, Math.min(len, 8192))];
            int read = 0;
            while (read < buf.length) {
                int n = in.read(buf, read, buf.length - read);
                if (n < 0) break;
                read += n;
            }
            JSONObject req = new JSONObject(
                    read == 0 ? "{}" : new String(buf, 0, read, StandardCharsets.UTF_8));
            String action = req.optString("action", "status");
            boolean ok;
            if ("key".equals(action)) {
                ok = HidBridge.namedKey(req.optString("key", ""));
            } else if ("mouse_move".equals(action)) {
                ok = HidBridge.mouseMove(req.optInt("dx", 0), req.optInt("dy", 0));
            } else if ("click".equals(action)) {
                ok = HidBridge.mouseClick(req.optInt("button", 1));
            } else if ("wheel".equals(action)) {
                ok = HidBridge.mouseWheel(req.optInt("amount", 0));
            } else if ("text".equals(action)) {
                ok = HidBridge.typeText(req.optString("text", ""));
            } else if ("status".equals(action)) {
                ok = true;
            } else {
                ok = false;
                out.put("error", "action_not_allowlisted");
            }
            out.put("ok", ok);
            out.put("hid_connected", HidBridge.isConnected());
            out.put("hid_status", HidBridge.status());
            respond(socket, 200, out);
        } catch (Exception e) {
            try {
                JSONObject out = new JSONObject();
                out.put("ok", false);
                out.put("error", "internal");
                respond(socket, 500, out);
            } catch (Exception ignored) {
            }
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void respond(Socket socket, int status, JSONObject json) throws Exception {
        byte[] payload = json.toString().getBytes(StandardCharsets.UTF_8);
        OutputStream os = socket.getOutputStream();
        os.write(("HTTP/1.1 " + status + " OK\r\nContent-Type: application/json\r\n"
                + "Content-Length: " + payload.length + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        os.write(payload);
        os.flush();
    }
}
