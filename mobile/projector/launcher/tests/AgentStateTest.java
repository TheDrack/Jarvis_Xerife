package com.thedrackjesus.jarvislauncher;

/** JVM puro: contrato de estados do agente (Launcher <-> Remote). */
public final class AgentStateTest {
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

    public static void main(String[] args) {
        // Wire names exatos que o Remote espelha.
        eq("idle", AgentState.IDLE.wire, "wire idle");
        eq("listening", AgentState.LISTENING.wire, "wire listening");
        eq("thinking", AgentState.THINKING.wire, "wire thinking");
        eq("executing", AgentState.EXECUTING.wire, "wire executing");
        eq("speaking", AgentState.SPEAKING.wire, "wire speaking");
        eq(AgentState.LISTENING, AgentState.fromWire("listening"),
                "fromWire listening");
        eq(AgentState.SPEAKING, AgentState.fromWire(" SPEAKING "),
                "fromWire caixa/espaco");
        eq(null, AgentState.fromWire("dormindo"), "fromWire desconhecido");
        eq(null, AgentState.fromWire(null), "fromWire null");

        // Fluxo de voz completo.
        ok(AgentState.canTransition(AgentState.IDLE,
                AgentState.LISTENING), "idle->listening");
        ok(AgentState.canTransition(AgentState.LISTENING,
                AgentState.THINKING), "listening->thinking");
        ok(AgentState.canTransition(AgentState.THINKING,
                AgentState.EXECUTING), "thinking->executing");
        ok(AgentState.canTransition(AgentState.EXECUTING,
                AgentState.SPEAKING), "executing->speaking");
        ok(AgentState.canTransition(AgentState.SPEAKING,
                AgentState.LISTENING), "speaking->listening follow-up");
        // Atalhos diretos (voice_speak / voice_command sem escuta).
        ok(AgentState.canTransition(AgentState.IDLE,
                AgentState.SPEAKING), "idle->speaking direto");
        ok(AgentState.canTransition(AgentState.IDLE,
                AgentState.EXECUTING), "idle->executing direto");
        // Barge-in nao pula a parada da fala.
        ok(!AgentState.canTransition(AgentState.SPEAKING,
                AgentState.EXECUTING), "speaking->executing proibido");
        ok(!AgentState.canTransition(AgentState.LISTENING,
                AgentState.EXECUTING), "listening->executing proibido");
        ok(!AgentState.canTransition(AgentState.EXECUTING,
                AgentState.LISTENING), "executing->listening proibido");
        // Reset e idempotencia sempre valem.
        for (AgentState s : AgentState.values()) {
            ok(AgentState.canTransition(s, AgentState.IDLE),
                    s.wire + "->idle reset");
            ok(AgentState.canTransition(s, s), s.wire + "->si mesmo");
        }

        // Maquina: transicao invalida nao muda nada.
        AgentStateMachine m = new AgentStateMachine(1000L);
        eq(AgentState.IDLE, m.current(1000L), "nasce idle");
        ok(m.transition(AgentState.LISTENING, "mic", 1100L, 30000L),
                "maquina listening");
        ok(!m.transition(AgentState.EXECUTING, "pulo", 1200L, 0L),
                "maquina recusa pulo");
        eq(AgentState.LISTENING, m.current(1200L),
                "estado intacto apos recusa");
        eq(1100L, m.sinceMs(), "since intacto apos recusa");

        // TTL: listening esquecido expira para idle sozinho.
        eq(AgentState.LISTENING, m.current(1100L + 29999L),
                "antes do TTL");
        eq(AgentState.IDLE, m.current(1100L + 30000L), "TTL expirou");
        eq("state_ttl_expired", m.reason(), "motivo do TTL");

        // speaking nao expira por TTL (quem manda e o callback TTS).
        ok(m.transition(AgentState.SPEAKING, "tts", 50000L, 1000L),
                "maquina speaking");
        eq(AgentState.SPEAKING, m.current(999999L),
                "speaking sem TTL");
        m.forceIdle("tts_done", 1000000L);
        eq(AgentState.IDLE, m.current(1000000L), "forceIdle");

        // Ouvinte recebe a mudanca; ouvinte quebrado nao trava.
        final String[] seen = new String[1];
        m.setListener(new AgentStateMachine.Listener() {
            @Override
            public void onStateChanged(AgentState from, AgentState to,
                                       String reason) {
                seen[0] = from.wire + "->" + to.wire + ":" + reason;
            }
        });
        ok(m.transition(AgentState.THINKING, "pensando", 1000100L, 0L),
                "maquina thinking");
        eq("idle->thinking:pensando", seen[0], "ouvinte avisado");
        m.setListener(new AgentStateMachine.Listener() {
            @Override
            public void onStateChanged(AgentState from, AgentState to,
                                       String reason) {
                throw new RuntimeException("quebrado");
            }
        });
        ok(m.transition(AgentState.IDLE, "fim", 1000200L, 0L),
                "ouvinte quebrado nao trava");

        System.out.println("AgentStateTest OK (" + checks + " checks)");
    }
}
