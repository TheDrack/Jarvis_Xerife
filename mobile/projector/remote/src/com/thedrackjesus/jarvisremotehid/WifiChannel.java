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
 * The token comes from the dynamic QR on the projector screen
 * (v5.1; manual typing remains only as an advanced fallback)
 * and is kept only in the app's private preferences. Sent as the
 * X-Jarvis-Token header on the LAN, never logged here.
 */
final class WifiChannel {
    static final int PORT = 18765;

    static final class Result {
        int code;
        String body = "";
        String error = "";
        /** X-Jarvis-Stop-Seq response header (voice queue 204),
         *  "" when the projector did not send one. */
        String stopSeqHeader = "";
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

    static String base(String ip, int port) {
        String host = ip == null ? "" : ip.trim();
        if (host.isEmpty()) host = "192.168.0.6";
        return "http://" + host + ":" + port;
    }

    /** Blocking; call from a background thread. */
    static Result request(String ip, String token, String method,
                          String path, JSONObject payload) {
        return request(ip, token, method, path, payload, 8000);
    }

    static Result request(String ip, String token, String method,
                          String path, JSONObject payload,
                          int readTimeoutMs) {
        return request(ip, PORT, token, method, path, payload,
                4000, readTimeoutMs);
    }

    static Result request(String ip, int port, String token,
                          String method, String path,
                          JSONObject payload, int connectTimeoutMs,
                          int readTimeoutMs) {
        Result r = new Result();
        HttpURLConnection conn = null;
        try {
            URL url = new URL(base(ip, port) + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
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

    /**
     * Raw-body request (v5.4 voice): JSON string bodies for
     * /voice/presence, /voice/done and /voice/queue, binary WAV
     * for /voice/audio. Same LAN auth header; extra headers carry
     * the utterance id / play delay / route. Blocking; call from
     * a background thread. A 204 reply comes back code=204 with
     * an empty body.
     */
    static Result requestRaw(String ip, String token, String method,
                             String path, byte[] body,
                             String contentType,
                             java.util.Map<String, String> headers,
                             int connectTimeoutMs, int readTimeoutMs) {
        Result r = new Result();
        HttpURLConnection conn = null;
        try {
            URL url = new URL(base(ip) + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestMethod(method);
            if (token != null && !token.trim().isEmpty()) {
                conn.setRequestProperty("X-Jarvis-Token", token.trim());
            }
            if (headers != null) {
                for (java.util.Map.Entry<String, String> e
                        : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            if (body != null) {
                conn.setDoOutput(true);
                if (contentType != null) {
                    conn.setRequestProperty("Content-Type", contentType);
                }
                conn.setFixedLengthStreamingMode(body.length);
                OutputStream os = conn.getOutputStream();
                os.write(body);
                os.flush();
                os.close();
            }
            r.code = conn.getResponseCode();
            String stopSeq = conn.getHeaderField("X-Jarvis-Stop-Seq");
            if (stopSeq != null) r.stopSeqHeader = stopSeq.trim();
            if (r.code != 204) {
                InputStream in = r.code >= 400
                        ? conn.getErrorStream() : conn.getInputStream();
                if (in != null) {
                    BufferedReader br = new BufferedReader(
                            new InputStreamReader(in,
                                    StandardCharsets.UTF_8));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line);
                    }
                    br.close();
                    r.body = sb.toString();
                }
            }
        } catch (Throwable t) {
            r.error = t.getClass().getSimpleName()
                    + (t.getMessage() == null ? ""
                            : ": " + t.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
        return r;
    }

    static Result requestJson(String ip, String token, String method,
                              String path, String json,
                              int connectTimeoutMs, int readTimeoutMs) {
        return requestRaw(ip, token, method, path,
                json == null ? null
                        : json.getBytes(StandardCharsets.UTF_8),
                "application/json", null,
                connectTimeoutMs, readTimeoutMs);
    }

    /**
     * v5.1 single-scan pairing, no-app path: after installing,
     * first open discovers the projector and claims the pending
     * session bound to this phone's address (the one that
     * scanned the QR). Returns the current IP credential; no
     * second QR read, nothing typed.
     */
    static Result claimPending(String ip, int port) {
        return request(ip, port, "", "POST", "/remote/claim-pending",
                new JSONObject(), 2500, 5000);
    }

    /** Tells the projector screen the phone connected (deep link). */
    static Result connected(String ip, int port, String token) {
        return request(ip, port, token, "POST", "/remote/connected",
                new JSONObject(), 2500, 5000);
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
