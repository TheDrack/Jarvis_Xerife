package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Atualiza sozinho o pack de comandos quando o projetor liga e
 * periodicamente: le o pack ativo publico da API (Supabase como
 * fonte) e aplica so versao maior com esquema/hash validos
 * (CommandPackStore.update). Falha mantem o pack atual e registra
 * o motivo; nunca apaga nem faz downgrade.
 */
final class CommandPackUpdater {
    static final String PACK_URL =
            "https://jarvis-api-c47i.onrender.com/v1/command-packs/default";
    private static final int MAX_BYTES = 256 * 1024;
    private static final int TIMEOUT_MS = 10_000;
    private static volatile boolean busy = false;

    private CommandPackUpdater() {}

    static void checkAsync(final Context ctx) {
        final Context app = ctx.getApplicationContext();
        if (busy) return;
        busy = true;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject root = new JSONObject(httpGetText(PACK_URL));
                    int version = root.optInt("version", 0);
                    JSONObject payload = root.optJSONObject("payload");
                    String sha = root.optString("payload_sha256", "");
                    String err = CommandPackStore.update(
                            app, version, payload, sha);
                    if (err == null) {
                        State.log(app, "command_pack_auto applied version="
                                + version);
                    } else if ("pack_not_newer".equals(err)) {
                        State.log(app, "command_pack_auto up_to_date active="
                                + CommandPackStore.active(app)
                                        .optInt("version", 0));
                    } else {
                        State.log(app, "command_pack_auto rejected reason="
                                + err);
                    }
                } catch (Exception e) {
                    State.log(app, "command_pack_auto failed "
                            + e.getClass().getSimpleName()
                            + (e.getMessage() == null
                                    ? "" : ": " + e.getMessage()));
                } finally {
                    busy = false;
                }
            }
        }, "command-pack-update").start();
    }

    private static String httpGetText(String url) throws Exception {
        HttpURLConnection conn =
                (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setRequestProperty("Accept", "application/json");
        try {
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IllegalStateException("HTTP " + code);
            }
            InputStream in = conn.getInputStream();
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (out.size() + n > MAX_BYTES) {
                        throw new IllegalStateException(
                                "resposta maior que o esperado");
                    }
                    out.write(buf, 0, n);
                }
                return out.toString("UTF-8");
            } finally {
                in.close();
            }
        } finally {
            conn.disconnect();
        }
    }
}
