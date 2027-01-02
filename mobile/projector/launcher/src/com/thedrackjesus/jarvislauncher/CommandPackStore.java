package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * Comandos como dados sem Render (31/12/2026): o projetor guarda o
 * pack ativo e serve na LAN para cliente pareado (GET /command-pack,
 * escopo status). Escrita so do dono: acao command_pack_update exige
 * maintenance/admin, valida esquema fechado + hash e so aceita
 * versao maior. Fonte/autoria continua no Supabase (escrita
 * service_role do dono); o pack chega aqui empurrado pela rota
 * maintenance, sem servidor no meio e sem chave no app.
 */
final class CommandPackStore {
    private CommandPackStore() {}

    static final String PACK_ID = "default";
    static final int EMBEDDED_VERSION = 1;
    static final String EMBEDDED_PAYLOAD =
        "{\"commands\":["
        + "{\"id\":\"pause\",\"frases\":[\"pausa\",\"pause\",\"pausar\"],"
        + "\"acao\":\"remote_key\",\"tecla\":\"play_pause\"},"
        + "{\"id\":\"play\",\"frases\":[\"continua\",\"play\",\"retoma\"],"
        + "\"acao\":\"remote_key\",\"tecla\":\"play_pause\"}]}";

    private static final Set<String> KEYS = new HashSet<>();
    private static final Set<String> ACTIONS = new HashSet<>();
    static {
        Collections.addAll(KEYS, "up", "down", "left", "right", "ok",
            "back", "home", "vol_up", "vol_down", "play_pause",
            "next", "prev", "menu");
        Collections.addAll(ACTIONS,
            "remote_key", "volume_set", "speak", "automation");
    }

    private static File file(Context c) {
        return new File(c.getFilesDir(), "command-pack.json");
    }

    static synchronized JSONObject active(Context c) throws Exception {
        File f = file(c);
        if (f.exists()) {
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[(int) Math.min(f.length(), 262144)];
                int n = in.read(buf);
                JSONObject o = new JSONObject(
                    new String(buf, 0, Math.max(n, 0), StandardCharsets.UTF_8));
                JSONObject pack = checked(o.optInt("version", 0),
                    o.optJSONObject("payload"),
                    o.optString("payload_sha256", ""));
                if (pack != null) return pack;
            } catch (Exception ignored) {
                // Cache ilegivel/invalido: volta ao embutido, sem fingir.
            }
        }
        JSONObject payload = new JSONObject(EMBEDDED_PAYLOAD);
        return packJson(EMBEDDED_VERSION, payload, sha256(payload));
    }

    /** Atualiza se valido e mais novo; devolve erro ou null. */
    static synchronized String update(Context c, int version,
            JSONObject payload, String sha) throws Exception {
        JSONObject pack = checked(version, payload, sha);
        if (pack == null) return "pack_invalid_schema_or_hash";
        int current = active(c).optInt("version", EMBEDDED_VERSION);
        if (version <= current) return "pack_not_newer";
        File tmp = new File(c.getFilesDir(), "command-pack.json.tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(pack.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(file(c))) return "pack_store_failed";
        return null;
    }

    private static JSONObject checked(int version, JSONObject payload,
            String sha) throws Exception {
        if (version <= 0 || payload == null) return null;
        if (!validate(payload).isEmpty()) return null;
        if (!sha256(payload).equals(sha)) return null;
        return packJson(version, payload, sha);
    }

    private static JSONObject packJson(int version, JSONObject payload,
            String sha) throws Exception {
        JSONObject o = new JSONObject();
        o.put("pack_id", PACK_ID);
        o.put("version", version);
        o.put("payload", payload);
        o.put("payload_sha256", sha);
        o.put("source", "projector_lan");
        return o;
    }

    static List<String> validate(JSONObject payload) {
        List<String> errors = new ArrayList<>();
        JSONArray cmds = payload.optJSONArray("commands");
        if (cmds == null || cmds.length() < 1 || cmds.length() > 200) {
            errors.add("commands: lista de 1..200 obrigatoria");
            return errors;
        }
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < cmds.length(); i++) {
            JSONObject cmd = cmds.optJSONObject(i);
            if (cmd == null) { errors.add("comando nao-objeto"); continue; }
            String id = cmd.optString("id", "");
            if (id.isEmpty() || !seen.add(id)) {
                errors.add("id invalido/duplicado: " + id);
            }
            JSONArray frases = cmd.optJSONArray("frases");
            boolean frasesOk = frases != null && frases.length() > 0;
            if (frasesOk) {
                for (int j = 0; j < frases.length(); j++) {
                    String f = frases.optString(j, "");
                    if (f.isEmpty() || f.length() > 80) frasesOk = false;
                }
            }
            if (!frasesOk) errors.add(id + ": frases invalidas");
            errors.addAll(actionErrors(id, cmd, true));
        }
        return errors;
    }

    /** Campos de cada acao, no comando e em cada passo de automacao. */
    private static List<String> actionErrors(String label, JSONObject c,
            boolean allowAutomation) {
        List<String> errors = new ArrayList<>();
        if (c == null) {
            errors.add(label + ": passo fora do enum");
            return errors;
        }
        Object rawAcao = c.opt("acao");
        String acao = rawAcao instanceof String ? (String) rawAcao : "";
        if (!(rawAcao instanceof String) || !ACTIONS.contains(acao)
                || (!allowAutomation && "automation".equals(acao))) {
            if (allowAutomation) {
                errors.add(label + ": acao fora do enum: " + acao);
            } else {
                errors.add(label + ": passo fora do enum");
            }
            return errors;
        }
        if ("remote_key".equals(acao)) {
            Object tecla = c.opt("tecla");
            if (!(tecla instanceof String) || !KEYS.contains(tecla)) {
                errors.add(label + ": tecla fora da allowlist");
            }
        } else if ("volume_set".equals(acao)) {
            Object pct = c.opt("percent");
            if (!(pct instanceof Integer) || ((Integer) pct) < 0
                    || ((Integer) pct) > 100) {
                errors.add(label + ": percent invalido");
            }
        } else if ("speak".equals(acao)) {
            Object texto = c.opt("texto");
            if (!(texto instanceof String)
                    || ((String) texto).length() < 1
                    || ((String) texto).length() > 200) {
                errors.add(label + ": texto invalido");
            }
        } else if ("automation".equals(acao)) {
            JSONArray passos = c.optJSONArray("passos");
            if (passos == null || passos.length() < 1
                    || passos.length() > 8) {
                errors.add(label + ": passos 1..8");
            } else {
                for (int j = 0; j < passos.length(); j++) {
                    errors.addAll(actionErrors(
                        label + ": passo " + (j + 1),
                        passos.optJSONObject(j), false));
                }
            }
        }
        return errors;
    }

    /** JSON canonico (chaves ordenadas): mesmo hash do servidor/Mobile. */
    static String canonical(Object value) throws Exception {
        if (value == null || value == JSONObject.NULL) return "null";
        if (value instanceof JSONObject) {
            JSONObject o = (JSONObject) value;
            List<String> keys = new ArrayList<>();
            Iterator<String> it = o.keys();
            while (it.hasNext()) keys.add(it.next());
            Collections.sort(keys);
            StringBuilder b = new StringBuilder("{");
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) b.append(',');
                b.append(JSONObject.quote(keys.get(i))).append(':')
                    .append(canonical(o.get(keys.get(i))));
            }
            return b.append('}').toString();
        }
        if (value instanceof JSONArray) {
            JSONArray a = (JSONArray) value;
            StringBuilder b = new StringBuilder("[");
            for (int i = 0; i < a.length(); i++) {
                if (i > 0) b.append(',');
                b.append(canonical(a.get(i)));
            }
            return b.append(']').toString();
        }
        if (value instanceof String) return JSONObject.quote((String) value);
        return value.toString();
    }

    static String sha256(JSONObject payload) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(
            canonical(payload).getBytes(StandardCharsets.UTF_8));
        StringBuilder b = new StringBuilder();
        for (byte x : digest) b.append(String.format("%02x", x));
        return b.toString();
    }
}
