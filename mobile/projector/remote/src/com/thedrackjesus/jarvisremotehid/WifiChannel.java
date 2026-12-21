package com.thedrackjesus.jarvisremotehid;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Wi-Fi coordination channel (v1.6, dual channel): the phone talks
 * HTTP to the projector Jarvis LAN server (port 18765) to test the
 * link, ask the projector to re-pair this phone at the right moment
 * (HID already registered + discoverable) and send diagnostics.
 * Bluetooth HID still carries the pointer; Wi-Fi only fixes setup.
 *
 * The token is typed once by the user in the app and kept only in
 * the app's private preferences on the phone. It is sent as the
 * X-Jarvis-Token header on the LAN, never logged here.
 */
final class WifiChannel {
    static final int PORT = 18765;

    static final class Result {
        int code;
        String body = "";
        String error = "";
        JSONObject json() {
            try { return new JSONObject(body); }
            catch (Exception e) { return new JSONObject(); }
        }
        boolean ok() { return code >= 200 && code < 300 && error.isEmpty(); }
    }

    private WifiChannel() {}

    static String base(String ip) {
        String host = ip == null ? "" : ip.trim();
        if (host.isEmpty()) host = "192.168.0.6";
        return "http://" + host + ":" + PORT;
    }

    /** Blocking; call from a background thread. */
    static Result request(String ip, String token, String method,
                          String path, JSONObject payload) {
        Result r = new Result();
        HttpURLConnection conn = null;
        try {
            URL url = new URL(base(ip) + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod(method);
            if (token != null && !token.trim().isEmpty()) {
                conn.setRequestProperty("X-Jarvis-Token", token.trim());
            }
            if (payload != null) {
                byte[] bytes = payload.toString()
                        .getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = conn.getOutputStream();
                os.write(bytes);
                os.flush();
                os.close();
            }
            r.code = conn.getResponseCode();
            InputStream in = r.code >= 400
                    ? conn.getErrorStream() : conn.getInputStream();
            if (in != null) {
                BufferedReader br = new BufferedReader(
                        new InputStreamReader(in, StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
                r.body = sb.toString();
            }
        } catch (Throwable t) {
            r.error = t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
        return r;
    }

    static Result cmd(String ip, String token, JSONObject payload) {
        return request(ip, token, "POST", "/cmd", payload);
    }

    static JSONObject action(String action) {
        JSONObject o = new JSONObject();
        try { o.put("action", action); } catch (Exception ignored) {}
        return o;
    }

    /** Short human summary of a /status or bluetooth JSON object. */
    static String summarizeBluetooth(JSONObject root) {
        try {
            JSONObject bt = root.optJSONObject("bluetooth");
            if (bt == null) bt = root;
            StringBuilder sb = new StringBuilder();
            sb.append("Bluetooth projetor: ")
                    .append(bt.optString("state", "?"))
                    .append(" (").append(bt.optString("name", "")).append(")");
            JSONArray bonded = bt.optJSONArray("bonded");
            sb.append(" · pareados ").append(bt.optInt("bonded_count", 0));
            if (bonded != null) {
                for (int i = 0; i < bonded.length(); i++) {
                    JSONObject d = bonded.optJSONObject(i);
                    if (d == null) continue;
                    sb.append("\n• ").append(d.optString("name", "?"))
                            .append(" ").append(d.optString("bond_state", ""))
                            .append(d.optBoolean("hid_connected", false)
                                    ? " HID conectado" : " HID desconectado");
                }
            }
            String ev = bt.optString("last_event", "");
            if (!ev.isEmpty()) sb.append("\núltimo evento: ").append(ev);
            String repair = root.optString("repair_state", "");
            if (!repair.isEmpty()) {
                sb.append("\nre-pareamento: ").append(repair);
                String detail = root.optString("repair_detail", "");
                if (!detail.isEmpty()) sb.append(" — ").append(detail);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "resposta sem Bluetooth legível";
        }
    }

    static boolean bondedNamed(JSONObject root, String name) {
        try {
            JSONObject bt = root.optJSONObject("bluetooth");
            if (bt == null) bt = root;
            JSONArray bonded = bt.optJSONArray("bonded");
            if (bonded == null) return false;
            for (int i = 0; i < bonded.length(); i++) {
                JSONObject d = bonded.optJSONObject(i);
                if (d != null && name.equalsIgnoreCase(
                        d.optString("name", "").trim())
                        && d.optBoolean("bonded", false)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    static boolean discoveredNamed(JSONObject root, String name) {
        try {
            JSONObject bt = root.optJSONObject("bluetooth");
            if (bt == null) bt = root;
            JSONArray found = bt.optJSONArray("discovered");
            if (found == null) return false;
            for (int i = 0; i < found.length(); i++) {
                JSONObject d = found.optJSONObject(i);
                if (d != null && name.equalsIgnoreCase(
                        d.optString("name", "").trim())) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }
}
