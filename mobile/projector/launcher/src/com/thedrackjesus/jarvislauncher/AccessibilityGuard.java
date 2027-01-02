package com.thedrackjesus.jarvislauncher;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Politica pura do canal de acessibilidade do projetor (paridade
 * MuseDive, 30/12/2026), espelhada do Jarvis Mobile.
 *
 * Acessibilidade nao e proibicao: se a build do HY320 permitir, o
 * servico do Jarvis entra como canal adicional com os mesmos gates --
 * app proibido/sensivel nunca lido nem tocado, kill-switch desliga o
 * servico, rotulo sensivel exige aprovacao por digest do comando exato
 * para IA pareada, trace sem conteudo de tela e Stop real. Se a build
 * nao permitir habilitar, os comandos internos seguem o canal
 * principal e o limite fica provado no status, sem inventar sucesso.
 */
final class AccessibilityGuard {
    static final int ALLOW = 0;
    static final int BLOCKED_BY_OWNER = 1;
    static final int BLOCKED_SENSITIVE = 2;
    static final int KILL_SWITCH = 3;
    static final int PAUSED = 4;

    private AccessibilityGuard() {}

    static String normalizePackage(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.US);
    }

    static Set<String> parsePackageList(String raw) {
        Set<String> out = new HashSet<String>();
        if (raw == null) return out;
        for (String part : raw.split("[,;\\s]+")) {
            String pkg = normalizePackage(part);
            if (!pkg.isEmpty() && pkg.contains(".")) out.add(pkg);
        }
        return out;
    }

    /** Heuristica fail-safe: falso positivo so recusa automacao. */
    static boolean looksSensitivePackage(String raw) {
        String pkg = normalizePackage(raw);
        if (pkg.isEmpty()) return false;
        String[] segments = pkg.split("\\.");
        Set<String> markers = new HashSet<String>();
        String[] markerList = {"bank", "banco", "wallet", "password", "vault",
                "authenticator", "otp", "pix", "pagamento", "payments",
                "payment", "finance", "financas", "credito", "cartao",
                "gov", "senha"};
        for (String marker : markerList) markers.add(marker);
        StringBuilder joined = new StringBuilder();
        for (String segment : segments) {
            if (markers.contains(segment)) return true;
            joined.append(segment);
        }
        String[] names = {"nubank", "picpay", "mercadopago", "pagseguro",
                "itau", "bradesco", "santander", "c6bank", "interbank",
                "lastpass", "bitwarden", "keepass", "authy"};
        for (String name : names) {
            if (joined.toString().contains(name)) return true;
        }
        return false;
    }

    static int decide(String foregroundPackage, String ownPackage,
                      Set<String> blocked, Set<String> killSwitch,
                      boolean paused, boolean escapeAction) {
        String pkg = normalizePackage(foregroundPackage);
        if (!pkg.isEmpty() && killSwitch != null
                && killSwitch.contains(pkg)) {
            return KILL_SWITCH;
        }
        if (paused && !escapeAction) return PAUSED;
        // Sair (home/back/recents) sempre pode: rota de fuga do dono.
        if (escapeAction) return ALLOW;
        if (pkg.isEmpty()) return BLOCKED_SENSITIVE;
        if (pkg.equals(normalizePackage(ownPackage))) return BLOCKED_BY_OWNER;
        if (blocked != null && blocked.contains(pkg)) return BLOCKED_BY_OWNER;
        if (looksSensitivePackage(pkg)) return BLOCKED_SENSITIVE;
        return ALLOW;
    }

    private static String fold(String raw) {
        String text = raw == null ? "" : raw.toLowerCase(Locale.US);
        return Normalizer.normalize(text, Normalizer.Form.NFD)
                .replaceAll("\\p{Mn}+", "").trim();
    }

    /** Rotulo que envia, paga, apaga ou confirma compromisso. */
    static boolean isSensitiveLabel(String raw) {
        String label = fold(raw);
        if (label.isEmpty()) return false;
        String[] exact = {"enviar", "send", "pagar", "pay", "apagar",
                "excluir", "delete", "transferir", "transfer", "confirmar",
                "confirm", "comprar", "buy", "assinar", "subscribe",
                "autorizar", "authorize", "permitir", "allow", "instalar",
                "install", "desinstalar", "uninstall", "sacar",
                "depositar", "pix"};
        for (String word : exact) if (label.equals(word)) return true;
        String[] phrases = {"enviar mensagem", "send message",
                "confirmar compra", "confirm purchase",
                "confirmar pagamento", "confirm payment", "pagar agora",
                "pay now", "apagar conta", "delete account",
                "excluir conta", "transferir dinheiro", "fazer pix",
                "enviar pix", "confirmar transferencia",
                "aceitar e continuar", "concordo", "i agree"};
        for (String phrase : phrases) if (label.contains(phrase)) return true;
        return false;
    }

    static String errorFor(int decision) {
        switch (decision) {
            case KILL_SWITCH: return "kill_switch_app_foreground";
            case BLOCKED_BY_OWNER: return "blocked_by_owner";
            case BLOCKED_SENSITIVE: return "blocked_sensitive_app";
            case PAUSED: return "paused_by_owner";
            default: return "";
        }
    }

    /** Linha de trace sem conteudo: comando, resultado, duracao. */
    static String traceLine(long atMs, String command, String result,
                            long durationMs) {
        return atMs + "|" + sanitizeTraceField(command) + "|"
                + sanitizeTraceField(result) + "|"
                + Math.max(0L, durationMs);
    }

    private static String sanitizeTraceField(String raw) {
        if (raw == null) return "unknown";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < raw.length() && out.length() < 48; i++) {
            char ch = raw.charAt(i);
            if (Character.isLetterOrDigit(ch) || ch == '_' || ch == '.') {
                out.append(ch);
            }
        }
        return out.length() == 0 ? "unknown" : out.toString();
    }

    static String sha256Hex(String material) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (byte b : digest) out.append(String.format("%02x", b & 255));
            return out.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
