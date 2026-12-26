package com.thedrackjesus.jarvislauncher;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Roteamento de voz v4.75 (puro JVM, testavel): o HY320 nao tem
 * motor TTS, entao quem sintetiza e o Remote (celular). Decisao do
 * Comandante (26/12/2026, corrigida no mesmo dia): roteamento
 * EXCLUSIVO, um aparelho por vez, nunca os dois ao mesmo tempo.
 * Prioridade do celular quando disponivel p/ falar (tela aberta);
 * tela fechada, o projetor reproduz o audio sintetizado.
 *
 * Contrato com o Remote (frente B implementa contra isto):
 *   POST /voice/presence {screen_on, foreground, tts_ready,
 *                         remote_version}  (auth, escopo message)
 *   GET  /voice/queue    -> {utterance_id, text, route_hint} | 204
 *   POST /voice/audio    so na rota projector: WAV PCM16 mono
 *                        16-48 kHz, headers X-Jarvis-Utterance-Id,
 *                        X-Jarvis-Route (projector) e
 *                        X-Jarvis-Play-Delay-Ms (0-3000, compat;
 *                        sem sincronia, uso normal e 0)
 *   POST /voice/done     {utterance_id, route, ok, error?}
 *
 * Aqui mora so a logica deterministica (presenca/rota, parse WAV,
 * filas com dedup/expiracao); Android (AudioTrack, HTTP) fica no
 * VoiceSpeaker/LanServer. Relogio sempre entra por parametro.
 */
final class VoiceRoute {
    private VoiceRoute() {}

    /** Presenca do Remote vale por menos de 45 s. */
    static final long PRESENCE_FRESH_MS = 45000L;
    /** Entregue ao Remote sem /voice/done em 30 s: volta 1x, depois expira. */
    static final long DONE_TIMEOUT_MS = 30000L;
    /** Pendente que o Remote nunca busca expira (nao fala velho). */
    static final long PENDING_TTL_MS = 120000L;
    /** Teto do WAV postado: 4 MiB (~500 chars a 16 kHz mono). */
    static final int MAX_AUDIO_BYTES = 4 * 1024 * 1024;
    static final int MAX_PLAY_DELAY_MS = 3000;
    static final int MIN_SAMPLE_RATE = 16000;
    static final int MAX_SAMPLE_RATE = 48000;
    /** Ids ja tocados/parados lembrados p/ dedup de repost. */
    static final int RECENT_ID_CAP = 32;

    static final String ROUTE_PROJECTOR = "projector";
    static final String ROUTE_PHONE = "phone";
    static final String ROUTE_NONE = "none";

    // ---- presenca e rota planejada ----

    static final class Presence {
        final boolean screenOn;
        final boolean foreground;
        final boolean ttsReady;
        final String remoteVersion;
        final long atMs;

        Presence(boolean screenOn, boolean foreground, boolean ttsReady,
                 String remoteVersion, long atMs) {
            this.screenOn = screenOn;
            this.foreground = foreground;
            this.ttsReady = ttsReady;
            this.remoteVersion = remoteVersion == null ? "" : remoteVersion;
            this.atMs = atMs;
        }

        boolean fresh(long nowMs) {
            return atMs > 0 && nowMs - atMs < PRESENCE_FRESH_MS
                    && nowMs >= atMs;
        }

        long ageMs(long nowMs) {
            return atMs <= 0 ? -1L : Math.max(0L, nowMs - atMs);
        }
    }

    /**
     * Rota planejada de um voice_speak (EXCLUSIVA, nunca both):
     * presenca fresca + tela ligada = phone (so o celular fala);
     * fresca + tela fechada = projector (so o projetor reproduz o
     * audio sintetizado); sem presenca fresca ou sem TTS pronto no
     * Remote = null (erro honesto, nunca fingir que falou).
     */
    static String planRoute(Presence presence, long nowMs) {
        if (presence == null || !presence.fresh(nowMs)) return null;
        if (!presence.ttsReady) return null;
        return presence.screenOn ? ROUTE_PHONE : ROUTE_PROJECTOR;
    }

    /** Erro honesto quando planRoute devolve null. */
    static String routeError(Presence presence, long nowMs) {
        if (presence == null || !presence.fresh(nowMs)) return "no_remote";
        if (!presence.ttsReady) return "tts_unavailable";
        return null;
    }

    /** /voice/audio so existe na rota projector. */
    static boolean isAudioRoute(String route) {
        return ROUTE_PROJECTOR.equals(route);
    }

    /** Rota reportada no /voice/done (phone|projector|none). */
    static boolean isDoneRoute(String route) {
        return isAudioRoute(route) || ROUTE_PHONE.equals(route)
                || ROUTE_NONE.equals(route);
    }

    // ---- saneamento de campos do protocolo ----

    /** Id de utterance seguro p/ log/dedup, ou null se invalido. */
    static String sanitizeUtteranceId(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 80) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_'
                    || c == '.';
            if (!ok) return null;
        }
        return s;
    }

    /** Versao do Remote como rotulo seguro ("5.4"), "" se suja. */
    static String sanitizeVersion(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 32) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_'
                    || c == '.';
            if (!ok) return "";
        }
        return s;
    }

    /** Rotulo de erro do Remote ([a-z0-9_]{1,64}), ou o padrao. */
    static String sanitizeErrorLabel(String raw, String fallback) {
        if (raw == null) return fallback;
        String s = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (s.isEmpty() || s.length() > 64) return fallback;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-';
            if (!ok) return fallback;
        }
        return s;
    }

    /**
     * Header X-Jarvis-Play-Delay-Ms: ausente = 0, nao numerico = -1
     * (rejeitar), numerico fora de 0-3000 e preso ao teto/piso e o
     * valor real volta na resposta (delay_ms), sem fingir o pedido.
     */
    static int parsePlayDelayMs(String raw) {
        if (raw == null || raw.trim().isEmpty()) return 0;
        long value;
        try {
            value = Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
        if (value < 0) return 0;
        if (value > MAX_PLAY_DELAY_MS) return MAX_PLAY_DELAY_MS;
        return (int) value;
    }

    // ---- parse WAV (PCM16 mono, sem dependencia) ----

    static final class Wav {
        final int sampleRate;
        final int dataOffset;   // inicio do PCM dentro do byte[]
        final int dataLength;   // bytes de PCM (par, > 0)
        final int frames;
        final long durationMs;

        Wav(int sampleRate, int dataOffset, int dataLength) {
            this.sampleRate = sampleRate;
            this.dataOffset = dataOffset;
            this.dataLength = dataLength;
            this.frames = dataLength / 2;
            this.durationMs = frames * 1000L / sampleRate;
        }
    }

    static final class WavResult {
        final Wav wav;      // null se erro
        final String error; // null se ok

        WavResult(Wav wav, String error) {
            this.wav = wav;
            this.error = error;
        }
    }

    /**
     * RIFF/WAVE estrito o bastante p/ nao tocar lixo: fmt PCM
     * (formato 1), 1 canal, 16 bits, 16-48 kHz, chunk data dentro
     * do corpo recebido. Chunks desconhecidos (LIST, fact, bext...)
     * sao pulados com o padding de tamanho impar do RIFF. Tamanho
     * declarado maior que o recebido = truncado, rejeita sem tocar
     * parcial. Nada e truncado em silencio: ou toca inteiro ou erro.
     */
    static WavResult parseWav(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return new WavResult(null, "wav_empty");
        }
        if (bytes.length > MAX_AUDIO_BYTES) {
            return new WavResult(null, "audio_too_large");
        }
        if (bytes.length < 44) return new WavResult(null, "wav_too_small");
        if (!tagEquals(bytes, 0, "RIFF") || !tagEquals(bytes, 8, "WAVE")) {
            return new WavResult(null, "wav_not_riff");
        }
        int audioFormat = -1;
        int channels = -1;
        int sampleRate = -1;
        int bitsPerSample = -1;
        int dataOffset = -1;
        int dataLength = -1;
        int pos = 12;
        while (pos + 8 <= bytes.length) {
            long chunkSize = u32le(bytes, pos + 4);
            int chunkStart = pos + 8;
            if (chunkSize > bytes.length) {
                return new WavResult(null, "wav_truncated");
            }
            if (tagEquals(bytes, pos, "fmt ")) {
                if (chunkSize < 16 || chunkStart + 16 > bytes.length) {
                    return new WavResult(null, "wav_bad_fmt");
                }
                audioFormat = u16le(bytes, chunkStart);
                channels = u16le(bytes, chunkStart + 2);
                sampleRate = (int) u32le(bytes, chunkStart + 4);
                bitsPerSample = u16le(bytes, chunkStart + 14);
            } else if (tagEquals(bytes, pos, "data")) {
                if (chunkStart + chunkSize > bytes.length) {
                    return new WavResult(null, "wav_truncated");
                }
                dataOffset = chunkStart;
                dataLength = (int) chunkSize;
                break; // PCM achado; o resto nao interessa
            }
            long next = (long) chunkStart + chunkSize
                    + (chunkSize % 2L);
            if (next <= pos || next > bytes.length) break;
            pos = (int) next;
        }
        if (audioFormat < 0) return new WavResult(null, "wav_no_fmt");
        if (audioFormat != 1) return new WavResult(null, "wav_not_pcm");
        if (channels != 1) return new WavResult(null, "wav_not_mono");
        if (bitsPerSample != 16) {
            return new WavResult(null, "wav_not_pcm16");
        }
        if (sampleRate < MIN_SAMPLE_RATE
                || sampleRate > MAX_SAMPLE_RATE) {
            return new WavResult(null, "wav_sample_rate_out_of_range");
        }
        if (dataOffset < 0) return new WavResult(null, "wav_no_data");
        if (dataLength <= 0) return new WavResult(null, "wav_empty_data");
        if ((dataLength % 2) != 0) dataLength--; // frame PCM16 inteiro
        if (dataLength <= 0) return new WavResult(null, "wav_empty_data");
        return new WavResult(
                new Wav(sampleRate, dataOffset, dataLength), null);
    }

    private static boolean tagEquals(byte[] b, int off, String tag) {
        if (off + 4 > b.length) return false;
        for (int i = 0; i < 4; i++) {
            if (b[off + i] != (byte) tag.charAt(i)) return false;
        }
        return true;
    }

    private static int u16le(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static long u32le(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16)
                | ((b[off + 3] & 0xFFL) << 24);
    }

    // ---- fila de sintese (voice_speak -> Remote busca) ----

    /**
     * Utterances esperando o Remote sintetizar. poll entrega a mais
     * antiga e marca entregue; sem /voice/done em DONE_TIMEOUT_MS
     * ela volta pra fila UMA vez (Remote pode ter morrido no meio)
     * e na segunda expira com erro registrado. Pendente velha
     * demais expira sem falar (fala atrasada e pior que silencio).
     */
    static final class SynthQueue {
        static final class Entry {
            final String id;
            final String text;
            final String routeHint;
            final String source;
            final long createdMs;
            int deliveries;
            long deliveredAtMs; // 0 = pendente

            Entry(String id, String text, String routeHint,
                  String source, long createdMs) {
                this.id = id;
                this.text = text;
                this.routeHint = routeHint;
                this.source = source;
                this.createdMs = createdMs;
            }
        }

        private final Deque<Entry> entries = new ArrayDeque<Entry>();
        private String lastError = "";
        private String lastRoute = ROUTE_NONE;
        private long expiredCount;
        private long doneCount;

        /** false se id ja esta na fila (dedup) ou fila cheia. */
        synchronized boolean enqueue(Entry entry, int cap) {
            for (Entry e : entries) {
                if (e.id.equals(entry.id)) return false;
            }
            if (entries.size() >= cap) return false;
            entries.addLast(entry);
            return true;
        }

        synchronized boolean contains(String id) {
            for (Entry e : entries) if (e.id.equals(id)) return true;
            return false;
        }

        /** Proxima pendente (varre expiracoes antes); null se nenhuma. */
        synchronized Entry poll(long nowMs) {
            sweepLocked(nowMs);
            for (Entry e : entries) {
                if (e.deliveredAtMs == 0L) {
                    e.deliveries++;
                    e.deliveredAtMs = nowMs;
                    return e;
                }
            }
            return null;
        }

        /**
         * Confirmacao do Remote. true se o id era conhecido.
         * ok=false registra o erro; a rota real vira last_route.
         */
        synchronized boolean done(String id, String route, boolean ok,
                                  String error) {
            Entry found = null;
            for (Entry e : entries) {
                if (e.id.equals(id)) { found = e; break; }
            }
            if (found == null) return false;
            entries.remove(found);
            doneCount++;
            if (isDoneRoute(route)) lastRoute = route;
            if (!ok) {
                lastError = sanitizeErrorLabel(error, "remote_synth_error");
            } else if (lastError.startsWith("voice_")) {
                lastError = "";
            }
            return true;
        }

        /** Expiracoes/reentregas vencidas; devolve quantas expiraram. */
        synchronized int sweep(long nowMs) {
            return sweepLocked(nowMs);
        }

        private int sweepLocked(long nowMs) {
            int expired = 0;
            List<Entry> drop = new ArrayList<Entry>();
            for (Entry e : entries) {
                if (e.deliveredAtMs > 0L
                        && nowMs - e.deliveredAtMs >= DONE_TIMEOUT_MS) {
                    if (e.deliveries >= 2) {
                        drop.add(e);
                        lastError = "voice_done_timeout";
                    } else {
                        e.deliveredAtMs = 0L; // volta pra fila 1x
                    }
                } else if (e.deliveredAtMs == 0L
                        && nowMs - e.createdMs >= PENDING_TTL_MS) {
                    drop.add(e);
                    lastError = "voice_queue_expired";
                }
            }
            for (Entry e : drop) {
                entries.remove(e);
                expired++;
                expiredCount++;
            }
            return expired;
        }

        /** Limpa tudo (voice_stop/interrupt); devolve quantas sairam. */
        synchronized int clear() {
            int n = entries.size();
            entries.clear();
            return n;
        }

        synchronized int depth() { return entries.size(); }

        synchronized int pendingCount() {
            int n = 0;
            for (Entry e : entries) if (e.deliveredAtMs == 0L) n++;
            return n;
        }

        synchronized int deliveredCount() {
            return entries.size() - pendingCount();
        }

        synchronized String lastError() { return lastError; }
        synchronized String lastRoute() { return lastRoute; }
        synchronized long expiredCount() { return expiredCount; }
        synchronized long doneCount() { return doneCount; }

        synchronized void noteRoute(String route) {
            if (isDoneRoute(route)) lastRoute = route;
        }

        synchronized void noteError(String error) {
            lastError = error == null ? "" : error;
        }
    }

    // ---- fila de reproducao (WAV recebido -> AudioTrack) ----

    /**
     * Fila unica de audio do projetor, dedup por utteranceId:
     * repost do mesmo id (enfileirado, tocando ou recem-tocado/
     * parado) nao toca duas vezes. O play delay (compat, uso
     * normal 0; roteamento exclusivo nao tem sincronia) conta da
     * CHEGADA do audio (notBeforeMs), nao de quando chega a vez.
     */
    static final class AudioQueue {
        static final class Item {
            final String id;
            final byte[] wavBytes;
            final Wav wav;
            final int delayMs;
            final String route;
            final long receivedMs;
            final long notBeforeMs;

            Item(String id, byte[] wavBytes, Wav wav, int delayMs,
                 String route, long receivedMs) {
                this.id = id;
                this.wavBytes = wavBytes;
                this.wav = wav;
                this.delayMs = delayMs;
                this.route = route;
                this.receivedMs = receivedMs;
                this.notBeforeMs = receivedMs + delayMs;
            }
        }

        enum Enqueue { QUEUED, DUPLICATE, FULL }

        private final Deque<Item> queue = new ArrayDeque<Item>();
        private final LinkedHashSet<String> recent =
                new LinkedHashSet<String>();
        private String playingId = "";

        synchronized Enqueue enqueue(Item item, int cap) {
            if (item.id.equals(playingId) || recent.contains(item.id)) {
                return Enqueue.DUPLICATE;
            }
            for (Item q : queue) {
                if (q.id.equals(item.id)) return Enqueue.DUPLICATE;
            }
            if (queue.size() + (playingId.isEmpty() ? 0 : 1) >= cap) {
                return Enqueue.FULL;
            }
            queue.addLast(item);
            return Enqueue.QUEUED;
        }

        /** Cabeca da fila sem tirar (o player espera o delay nela). */
        synchronized Item peek() { return queue.peekFirst(); }

        /** Tira a cabeca e marca tocando; null se fila vazia/ocupado. */
        synchronized Item takeForPlay() {
            if (!playingId.isEmpty()) return null;
            Item head = queue.pollFirst();
            if (head != null) playingId = head.id;
            return head;
        }

        synchronized void finishPlaying(String id) {
            if (id != null && id.equals(playingId)) {
                playingId = "";
                rememberLocked(id);
            }
        }

        /**
         * voice_stop/interrupt: limpa fila e o tocando, e lembra os
         * ids p/ um repost atrasado nao ressuscitar a fala parada.
         */
        synchronized int clearAll() {
            int n = queue.size() + (playingId.isEmpty() ? 0 : 1);
            for (Item q : queue) rememberLocked(q.id);
            if (!playingId.isEmpty()) rememberLocked(playingId);
            queue.clear();
            playingId = "";
            return n;
        }

        private void rememberLocked(String id) {
            recent.add(id);
            while (recent.size() > RECENT_ID_CAP) {
                java.util.Iterator<String> it = recent.iterator();
                it.next();
                it.remove();
            }
        }

        synchronized boolean isPlaying() { return !playingId.isEmpty(); }
        synchronized String playingId() { return playingId; }
        synchronized int queuedCount() { return queue.size(); }
        synchronized int depth() {
            return queue.size() + (playingId.isEmpty() ? 0 : 1);
        }
    }
}
