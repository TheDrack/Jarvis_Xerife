package com.thedrackjesus.jarvislauncher;

/**
 * JVM puro: roteamento EXCLUSIVO de voz (phone|projector, nunca
 * both), parse WAV PCM16, filas de sintese/reproducao com dedup,
 * delay, expiracao e limites (v4.75).
 */
public final class VoiceRouteTest {
    private static int checks;
    private static void ok(boolean cond, String name) {
        checks++;
        if (!cond) throw new AssertionError(name);
    }
    private static void eq(Object want, Object got, String name) {
        checks++;
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(
                    name + " want=" + want + " got=" + got);
        }
    }

    private static VoiceRoute.Presence presence(boolean screenOn,
            boolean ttsReady, long atMs) {
        return new VoiceRoute.Presence(screenOn, true, ttsReady,
                "5.4", atMs);
    }

    // WAV PCM16 mono sintetico p/ os testes de parse.
    private static byte[] wav(int sampleRate, int channels, int bits,
                              int format, int dataBytes) {
        return wav(sampleRate, channels, bits, format, dataBytes,
                dataBytes, false);
    }

    private static byte[] wav(int sampleRate, int channels, int bits,
                              int format, int dataBytes,
                              int declaredData, boolean extraChunk) {
        int extra = extraChunk ? 8 + 5 + 1 : 0; // LIST impar + padding
        byte[] b = new byte[44 + extra + dataBytes];
        putTag(b, 0, "RIFF");
        put32(b, 4, b.length - 8);
        putTag(b, 8, "WAVE");
        putTag(b, 12, "fmt ");
        put32(b, 16, 16);
        put16(b, 20, format);
        put16(b, 22, channels);
        put32(b, 24, sampleRate);
        put32(b, 28, sampleRate * channels * bits / 8);
        put16(b, 32, channels * bits / 8);
        put16(b, 34, bits);
        int pos = 36;
        if (extraChunk) {
            putTag(b, pos, "LIST");
            put32(b, pos + 4, 5);
            pos += 8 + 5 + 1;
        }
        putTag(b, pos, "data");
        put32(b, pos + 4, declaredData);
        return b;
    }

    private static void putTag(byte[] b, int off, String tag) {
        for (int i = 0; i < 4; i++) b[off + i] = (byte) tag.charAt(i);
    }
    private static void put16(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
    }
    private static void put32(byte[] b, int off, long v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16);
        b[off + 3] = (byte) (v >> 24);
    }

    public static void main(String[] args) {
        long now = 1000000L;

        // ---- roteamento exclusivo ----
        eq("phone", VoiceRoute.planRoute(presence(true, true, now), now),
                "tela ligada = so celular");
        eq("projector",
                VoiceRoute.planRoute(presence(false, true, now), now),
                "tela fechada = so projetor");
        // Nunca both: as unicas rotas de fala sao phone/projector.
        ok(!"both".equals(VoiceRoute.planRoute(
                presence(true, true, now), now)), "nunca both (tela on)");
        ok(!"both".equals(VoiceRoute.planRoute(
                presence(false, true, now), now)), "nunca both (tela off)");
        ok(!VoiceRoute.isAudioRoute("both"), "audio recusa both");
        ok(!VoiceRoute.isAudioRoute("phone"), "audio so no projetor");
        ok(VoiceRoute.isAudioRoute("projector"), "audio no projetor");
        ok(VoiceRoute.isDoneRoute("phone"), "done phone");
        ok(VoiceRoute.isDoneRoute("projector"), "done projector");
        ok(!VoiceRoute.isDoneRoute("both"), "done nunca both");

        // Sem presenca / presenca velha / sem TTS: erro honesto.
        eq(null, VoiceRoute.planRoute(null, now), "sem presenca sem rota");
        eq("no_remote", VoiceRoute.routeError(null, now),
                "sem presenca = no_remote");
        VoiceRoute.Presence stale = presence(true, true,
                now - VoiceRoute.PRESENCE_FRESH_MS);
        eq(null, VoiceRoute.planRoute(stale, now),
                "presenca de 45s nao e fresca");
        eq("no_remote", VoiceRoute.routeError(stale, now),
                "presenca velha = no_remote");
        VoiceRoute.Presence almostStale = presence(true, true,
                now - VoiceRoute.PRESENCE_FRESH_MS + 1);
        eq("phone", VoiceRoute.planRoute(almostStale, now),
                "44,999s ainda fresca");
        VoiceRoute.Presence noTts = presence(true, false, now);
        eq(null, VoiceRoute.planRoute(noTts, now),
                "sem TTS pronto sem rota");
        eq("tts_unavailable", VoiceRoute.routeError(noTts, now),
                "sem TTS = tts_unavailable");
        eq(null, VoiceRoute.routeError(presence(true, true, now), now),
                "com rota sem erro");

        // ---- saneamento do protocolo ----
        eq("jarvis-voice-abc-1",
                VoiceRoute.sanitizeUtteranceId("jarvis-voice-abc-1"),
                "id ok");
        eq(null, VoiceRoute.sanitizeUtteranceId(""), "id vazio");
        eq(null, VoiceRoute.sanitizeUtteranceId(null), "id null");
        eq(null, VoiceRoute.sanitizeUtteranceId("a b;rm"), "id sujo");
        eq(null, VoiceRoute.sanitizeUtteranceId(
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                        + "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
                "id longo demais");
        eq("5.4", VoiceRoute.sanitizeVersion("5.4"), "versao ok");
        eq("", VoiceRoute.sanitizeVersion("5.4; rm"), "versao suja");
        eq(0, VoiceRoute.parsePlayDelayMs(null), "delay ausente = 0");
        eq(0, VoiceRoute.parsePlayDelayMs("0"), "delay 0");
        eq(250, VoiceRoute.parsePlayDelayMs("250"), "delay 250");
        eq(3000, VoiceRoute.parsePlayDelayMs("99999"),
                "delay preso ao teto");
        eq(0, VoiceRoute.parsePlayDelayMs("-50"), "delay preso ao piso");
        eq(-1, VoiceRoute.parsePlayDelayMs("abc"), "delay invalido");

        // ---- parse WAV ----
        VoiceRoute.WavResult r = VoiceRoute.parseWav(
                wav(16000, 1, 16, 1, 32000));
        ok(r.wav != null, "wav 16k ok: " + r.error);
        eq(16000, r.wav.sampleRate, "sample rate");
        eq(16000, r.wav.frames, "frames");
        eq(1000L, r.wav.durationMs, "duracao 1s");
        eq(44, r.wav.dataOffset, "offset padrao");
        r = VoiceRoute.parseWav(wav(48000, 1, 16, 1, 9600));
        ok(r.wav != null, "wav 48k ok");
        eq(100L, r.wav.durationMs, "duracao 100ms a 48k");
        r = VoiceRoute.parseWav(wav(22050, 1, 16, 1, 4410,
                4410, true));
        ok(r.wav != null, "wav com LIST impar antes do data: " + r.error);
        eq(44 + 14, r.wav.dataOffset, "offset apos LIST+padding");

        eq("wav_empty", VoiceRoute.parseWav(new byte[0]).error, "vazio");
        eq("wav_empty", VoiceRoute.parseWav(null).error, "null");
        eq("audio_too_large", VoiceRoute.parseWav(
                new byte[VoiceRoute.MAX_AUDIO_BYTES + 1]).error,
                "acima de 4MiB rejeita sem truncar");
        byte[] notRiff = wav(16000, 1, 16, 1, 100);
        notRiff[0] = 'X';
        eq("wav_not_riff", VoiceRoute.parseWav(notRiff).error, "nao RIFF");
        eq("wav_not_mono", VoiceRoute.parseWav(
                wav(16000, 2, 16, 1, 100)).error, "stereo rejeita");
        eq("wav_not_pcm16", VoiceRoute.parseWav(
                wav(16000, 1, 8, 1, 100)).error, "8 bits rejeita");
        eq("wav_not_pcm", VoiceRoute.parseWav(
                wav(16000, 1, 16, 3, 100)).error, "float rejeita");
        eq("wav_sample_rate_out_of_range", VoiceRoute.parseWav(
                wav(8000, 1, 16, 1, 100)).error, "8k rejeita");
        eq("wav_sample_rate_out_of_range", VoiceRoute.parseWav(
                wav(96000, 1, 16, 1, 100)).error, "96k rejeita");
        eq("wav_truncated", VoiceRoute.parseWav(
                wav(16000, 1, 16, 1, 100, 100000, false)).error,
                "data declarado maior que o corpo = truncado");
        eq("wav_empty_data", VoiceRoute.parseWav(
                wav(16000, 1, 16, 1, 0)).error, "data vazio rejeita");
        // data impar: ultimo byte solto nao vira frame.
        r = VoiceRoute.parseWav(wav(16000, 1, 16, 1, 101));
        ok(r.wav != null && r.wav.dataLength == 100,
                "data impar arredonda p/ frame inteiro");

        // ---- fila de sintese ----
        VoiceRoute.SynthQueue synth = new VoiceRoute.SynthQueue();
        ok(synth.enqueue(new VoiceRoute.SynthQueue.Entry(
                "id-1", "oi", "phone", "remote", now), 4), "enqueue 1");
        ok(synth.enqueue(new VoiceRoute.SynthQueue.Entry(
                "id-2", "tchau", "projector", "remote", now), 4),
                "enqueue 2");
        ok(!synth.enqueue(new VoiceRoute.SynthQueue.Entry(
                "id-1", "dup", "phone", "remote", now), 4),
                "dedup por id na sintese");
        eq(2, synth.depth(), "depth sintese");
        VoiceRoute.SynthQueue.Entry first = synth.poll(now);
        eq("id-1", first.id, "poll entrega a mais antiga");
        eq("phone", first.routeHint, "route_hint phone");
        eq(1, first.deliveries, "entregas=1");
        eq(1, synth.pendingCount(), "uma pendente");
        eq(1, synth.deliveredCount(), "uma entregue");
        // Proximo poll entrega a outra pendente; entregue nao repete.
        VoiceRoute.SynthQueue.Entry second = synth.poll(now + 1000);
        eq("id-2", second.id, "poll entrega id-2 pendente");
        eq("projector", second.routeHint, "route_hint projector");
        eq(null, synth.poll(now + 2000),
                "tudo entregue, nada repete antes do timeout");
        ok(synth.done("id-2", "projector", true, null),
                "done conhecido");
        eq("projector", synth.lastRoute(), "last_route do done");
        ok(!synth.done("id-zzz", "phone", true, null),
                "done desconhecido = false");
        VoiceRoute.SynthQueue.Entry again = synth.poll(
                now + VoiceRoute.DONE_TIMEOUT_MS);
        ok(again != null && "id-1".equals(again.id),
                "sem done em 30s volta pra fila");
        eq(2, again.deliveries, "segunda entrega");
        // Segunda vez sem done: expira com erro registrado.
        eq(1, synth.sweep(now + 2 * VoiceRoute.DONE_TIMEOUT_MS),
                "segundo timeout expira");
        eq(0, synth.depth(), "fila vazia apos expirar");
        eq("voice_done_timeout", synth.lastError(),
                "erro de expiracao registrado");
        eq(1L, synth.expiredCount(), "contador de expiradas");

        // Pendente que ninguem busca expira pelo TTL.
        VoiceRoute.SynthQueue synth2 = new VoiceRoute.SynthQueue();
        synth2.enqueue(new VoiceRoute.SynthQueue.Entry(
                "id-9", "velha", "phone", "remote", now), 4);
        eq(0, synth2.sweep(now + VoiceRoute.PENDING_TTL_MS - 1),
                "pendente dentro do TTL fica");
        eq(1, synth2.sweep(now + VoiceRoute.PENDING_TTL_MS),
                "pendente velha expira");
        eq("voice_queue_expired", synth2.lastError(), "erro TTL");

        // Fila cheia e clear (voice_stop).
        VoiceRoute.SynthQueue synth3 = new VoiceRoute.SynthQueue();
        for (int i = 0; i < 4; i++) {
            ok(synth3.enqueue(new VoiceRoute.SynthQueue.Entry(
                    "id-" + i, "x", "phone", "remote", now), 4),
                    "enqueue ate o teto " + i);
        }
        ok(!synth3.enqueue(new VoiceRoute.SynthQueue.Entry(
                "id-5", "x", "phone", "remote", now), 4),
                "acima do teto rejeita");
        eq(4, synth3.clear(), "clear devolve quantas sairam");
        eq(0, synth3.depth(), "clear esvazia");

        // done com erro registra rotulo saneado.
        VoiceRoute.SynthQueue synth4 = new VoiceRoute.SynthQueue();
        synth4.enqueue(new VoiceRoute.SynthQueue.Entry(
                "id-e", "x", "projector", "remote", now), 4);
        synth4.poll(now);
        ok(synth4.done("id-e", "none", false, "tts_engine_gone"),
                "done com erro conhecido");
        eq("tts_engine_gone", synth4.lastError(), "erro do Remote");
        eq("none", synth4.lastRoute(), "rota none no erro");

        // ---- fila de reproducao (dedup/delay/teto) ----
        VoiceRoute.Wav wavMeta = VoiceRoute.parseWav(
                wav(16000, 1, 16, 1, 3200)).wav;
        VoiceRoute.AudioQueue audio = new VoiceRoute.AudioQueue();
        VoiceRoute.AudioQueue.Item item1 = new VoiceRoute.AudioQueue.Item(
                "a-1", new byte[3244], wavMeta, 0, "projector", now);
        eq(VoiceRoute.AudioQueue.Enqueue.QUEUED,
                audio.enqueue(item1, 4), "audio enfileira");
        eq(VoiceRoute.AudioQueue.Enqueue.DUPLICATE,
                audio.enqueue(new VoiceRoute.AudioQueue.Item(
                        "a-1", new byte[3244], wavMeta, 0,
                        "projector", now), 4),
                "repost enfileirado = duplicado");
        VoiceRoute.AudioQueue.Item playing = audio.takeForPlay();
        eq("a-1", playing.id, "takeForPlay tira a cabeca");
        ok(audio.isPlaying(), "tocando");
        eq(VoiceRoute.AudioQueue.Enqueue.DUPLICATE,
                audio.enqueue(new VoiceRoute.AudioQueue.Item(
                        "a-1", new byte[3244], wavMeta, 0,
                        "projector", now), 4),
                "repost tocando = duplicado");
        audio.finishPlaying("a-1");
        ok(!audio.isPlaying(), "terminou");
        eq(VoiceRoute.AudioQueue.Enqueue.DUPLICATE,
                audio.enqueue(new VoiceRoute.AudioQueue.Item(
                        "a-1", new byte[3244], wavMeta, 0,
                        "projector", now), 4),
                "repost recem-tocado = duplicado");

        // Delay conta da chegada, nao da vez na fila.
        VoiceRoute.AudioQueue.Item delayed =
                new VoiceRoute.AudioQueue.Item("a-2", new byte[3244],
                        wavMeta, 500, "projector", now);
        eq(now + 500, delayed.notBeforeMs, "notBefore = chegada+delay");
        eq(VoiceRoute.AudioQueue.Enqueue.QUEUED,
                audio.enqueue(delayed, 4), "delayed enfileira");

        // voice_stop: limpa e repost nao ressuscita a fala parada.
        eq(1, audio.clearAll(), "clearAll conta a enfileirada");
        eq(0, audio.depth(), "clearAll esvazia");
        eq(VoiceRoute.AudioQueue.Enqueue.DUPLICATE,
                audio.enqueue(new VoiceRoute.AudioQueue.Item(
                        "a-2", new byte[3244], wavMeta, 0,
                        "projector", now), 4),
                "repost apos stop nao ressuscita");

        // Teto da fila de audio (enfileiradas + tocando).
        VoiceRoute.AudioQueue audio2 = new VoiceRoute.AudioQueue();
        for (int i = 0; i < 4; i++) {
            eq(VoiceRoute.AudioQueue.Enqueue.QUEUED,
                    audio2.enqueue(new VoiceRoute.AudioQueue.Item(
                            "b-" + i, new byte[3244], wavMeta, 0,
                            "projector", now), 4),
                    "audio ate o teto " + i);
        }
        eq(VoiceRoute.AudioQueue.Enqueue.FULL,
                audio2.enqueue(new VoiceRoute.AudioQueue.Item(
                        "b-5", new byte[3244], wavMeta, 0,
                        "projector", now), 4),
                "audio acima do teto = FULL");

        System.out.println("VoiceRouteTest OK (" + checks + " checks)");
    }
}
