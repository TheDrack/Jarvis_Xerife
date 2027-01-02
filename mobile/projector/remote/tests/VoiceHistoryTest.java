package com.thedrackjesus.jarvisremotehid;

import java.util.ArrayList;
import java.util.List;

public final class VoiceHistoryTest {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        System.out.println("ok - " + name);
    }

    private static VoiceHistory.Record record(long ts, String said,
                                              String understood,
                                              String reply) {
        VoiceHistory.Record r = new VoiceHistory.Record();
        r.ts = ts;
        r.alternatives.add(said);
        r.alternatives.add(said + " (alt)");
        r.chosen = said;
        r.normalized = VoiceCommandParser.normalize(said);
        r.understood = understood;
        r.action = understood;
        r.reply = reply;
        r.route = "celular";
        r.sttMs = 800;
        r.parserMs = 2;
        r.brainMs = -1;
        r.speechMs = 1200;
        return r;
    }

    public static void main(String[] args) {
        long now = 1800000000000L;
        // Records both paths completely.
        List<VoiceHistory.Record> records = new ArrayList<>();
        check(VoiceHistory.append(records,
                record(now, "volume 40",
                        "comando: colocar o volume em 40%",
                        "Volume em 40%."),
                true, now), "grava comando deterministico");
        VoiceHistory.Record agent = record(now + 1000,
                "qual é a previsão do tempo",
                "fala livre → cérebro (fallback de agente)",
                "Hoje faz sol.");
        agent.brainMs = 900;
        check(VoiceHistory.append(records, agent, true, now),
                "grava fallback de agente");
        check(records.size() == 2, "dois registros");

        // Disabled records nothing.
        check(!VoiceHistory.append(records,
                record(now, "voltar", "comando: voltar", ""),
                false, now), "desligado nao grava");
        check(records.size() == 2, "desligado nao cresceu");

        // Encode/decode round-trip incl. tabs/newlines.
        VoiceHistory.Record tricky = record(now, "a\tb\nc",
                "entendeu", "respondeu \\ ok");
        VoiceHistory.Record back = VoiceHistory.decode(
                VoiceHistory.encode(tricky));
        check(back != null && back.chosen.equals("a\tb\nc")
                && back.reply.equals("respondeu \\ ok")
                && back.alternatives.size() == 2,
                "encode/decode fiel");
        List<VoiceHistory.Record> all = VoiceHistory.decodeAll(
                VoiceHistory.encodeAll(records));
        check(all.size() == 2
                && all.get(1).brainMs == 900,
                "encodeAll/decodeAll com latencias");

        // Expiry by age (7 days) and by cap (500).
        List<VoiceHistory.Record> aged = new ArrayList<>();
        aged.add(record(now - VoiceHistory.MAX_AGE_MS - 1,
                "velho", "x", "y"));
        aged.add(record(now, "novo", "x", "y"));
        VoiceHistory.prune(aged, now);
        check(aged.size() == 1
                && aged.get(0).chosen.equals("novo"),
                "expira por prazo 7 dias");
        List<VoiceHistory.Record> many = new ArrayList<>();
        for (int i = 0; i < 505; i++) {
            VoiceHistory.append(many,
                    record(now + i, "fala " + i, "x", "y"),
                    true, now + i);
        }
        check(many.size() == VoiceHistory.MAX_RECORDS,
                "teto 500 registros");
        check(many.get(0).chosen.equals("fala 5"),
                "teto descarta mais antigos");

        // Conversation rendering: three sides, newest first.
        String view = VoiceHistory.render(records, false);
        check(view.contains("Você falou: “volume 40”"),
                "mostra o que ele falou");
        check(view.contains("Jarvis entendeu: comando:"),
                "mostra entendimento");
        check(view.contains("Jarvis respondeu: “Volume em 40%.”"),
                "mostra resposta");
        check(view.contains("falou no celular"), "mostra rota");
        check(view.indexOf("previsão")
                < view.indexOf("volume 40"),
                "mais recente primeiro");
        check(view.contains("7 dias"), "prazo declarado na tela");
        String export = VoiceHistory.render(records, true);
        check(export.contains("latências")
                && export.contains("cérebro=900"),
                "exportacao com detalhes tecnicos");
        check(VoiceHistory.render(new ArrayList<
                VoiceHistory.Record>(), false)
                .contains("Nenhuma conversa"),
                "vazio legivel");

        // Clear = empty list encodes to nothing.
        records.clear();
        check(VoiceHistory.encodeAll(records).isEmpty(),
                "apagar limpa");

        System.out.println("VoiceHistoryTest: all checks passed");
    }
}
