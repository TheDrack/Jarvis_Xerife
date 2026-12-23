package com.thedrackjesus.jarvislauncher;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Identidade de uma observacao (frame): id + hash do conteudo.
 *
 * Espelho Java de app/domain/orchestration/action_controls.py
 * (ObservationRef anti-TOCTOU): uma acao planejada sobre um frame so
 * vale se a observacao atual for a mesma (id + hash). Se mudou, quem
 * chama reobserva em vez de agir sobre a tela antiga. Sem captura,
 * quem chama degrada com registro — nunca trava botao esperando frame.
 *
 * Logica pura (sem Android), testavel em JVM.
 */
final class ObservationRef {
    final String observationId;
    final String contentHash;

    ObservationRef(String observationId, String contentHash) {
        this.observationId = observationId;
        this.contentHash = contentHash;
    }

    /** Ref de um frame: hash canonico de {frame_fingerprint, kind},
     *  mesmas chaves/ordenacao do espelho Python. */
    static ObservationRef of(String observationId, String frameFingerprint,
                             String kind) {
        String canonical = "{\"frame_fingerprint\":\""
                + escape(frameFingerprint) + "\",\"kind\":\""
                + escape(kind) + "\"}";
        return new ObservationRef(observationId, sha256Hex(canonical));
    }

    /** Anti-TOCTOU: so vale sobre a observacao exata que planejou. */
    static boolean stillValid(ObservationRef planned, ObservationRef current) {
        return planned != null && current != null
                && planned.observationId.equals(current.observationId)
                && planned.contentHash.equals(current.contentHash);
    }

    /** Prefixo curto do hash para log (nunca o frame, nunca token). */
    String shortHash() {
        return contentHash.length() > 12
                ? contentHash.substring(0, 12) : contentHash;
    }

    static String sha256Hex(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder out = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                out.append(Character.forDigit((b >> 4) & 0xf, 16));
                out.append(Character.forDigit(b & 0xf, 16));
            }
            return out.toString();
        } catch (Exception e) {
            // SHA-256 existe em toda JVM/Android; fallback deterministico.
            return Integer.toHexString(java.util.Arrays.hashCode(data));
        }
    }

    private static String sha256Hex(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\")
                .replace("\"", "\\\"");
    }
}
