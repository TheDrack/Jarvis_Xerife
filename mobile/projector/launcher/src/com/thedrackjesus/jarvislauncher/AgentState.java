package com.thedrackjesus.jarvislauncher;

/**
 * Contrato de estados do agente Jarvis, compartilhado entre o
 * Launcher (projetor HY320) e o Remote (celular). Logica pura, sem
 * Android, testavel em JVM. O Remote espelha EXATAMENTE estes nomes
 * de fio (wire names) e estas transicoes validas:
 *
 *   idle       parado, aguardando
 *   listening  ouvindo o usuario (microfone no Remote)
 *   thinking   interpretando/decidindo
 *   executing  executando um comando local
 *   speaking   falando (TTS do projetor ou do Remote)
 *
 * Transicoes validas (alem de qualquer estado -> idle, que e o
 * reset/erro/cancelamento, e estado -> ele mesmo, idempotente):
 *
 *   idle      -> listening, thinking, executing, speaking
 *   listening -> thinking, speaking
 *   thinking  -> executing, speaking, listening
 *   executing -> speaking, thinking
 *   speaking  -> listening, thinking
 *
 * speaking -> executing NAO e valida de proposito: barge-in para a
 * fala primeiro (speaking -> idle) e so entao executa. Quem expoe o
 * estado na API LAN usa o wire name, nunca o nome do enum.
 */
enum AgentState {
    IDLE("idle"),
    LISTENING("listening"),
    THINKING("thinking"),
    EXECUTING("executing"),
    SPEAKING("speaking");

    final String wire;

    AgentState(String wire) {
        this.wire = wire;
    }

    /** Wire name -> estado, ou null se desconhecido. */
    static AgentState fromWire(String wire) {
        if (wire == null) return null;
        String w = wire.trim().toLowerCase(java.util.Locale.ROOT);
        for (AgentState s : values()) {
            if (s.wire.equals(w)) return s;
        }
        return null;
    }

    static boolean canTransition(AgentState from, AgentState to) {
        if (from == null || to == null) return false;
        if (to == IDLE || from == to) return true;
        switch (from) {
            case IDLE:
                return to == LISTENING || to == THINKING
                        || to == EXECUTING || to == SPEAKING;
            case LISTENING:
                return to == THINKING || to == SPEAKING;
            case THINKING:
                return to == EXECUTING || to == SPEAKING
                        || to == LISTENING;
            case EXECUTING:
                return to == SPEAKING || to == THINKING;
            case SPEAKING:
                return to == LISTENING || to == THINKING;
            default:
                return false;
        }
    }
}

/**
 * Maquina de estados do agente (pura, sincronizada). Estados
 * transitorios (listening/thinking/executing) aceitam um TTL: se
 * quem os ligou sumir (Remote fechou no meio), o estado expira
 * sozinho para idle em vez de ficar travado no status. speaking nao
 * usa TTL aqui: quem manda e o callback do TTS (com watchdog no
 * VoiceSpeaker).
 */
final class AgentStateMachine {
    interface Listener {
        void onStateChanged(AgentState from, AgentState to, String reason);
    }

    private AgentState current = AgentState.IDLE;
    private long sinceMs;
    private long expiresAtMs; // 0 = sem expiracao
    private String reason = "boot";
    private Listener listener;

    AgentStateMachine(long nowMs) {
        this.sinceMs = nowMs;
    }

    synchronized void setListener(Listener l) {
        listener = l;
    }

    /** Estado atual, aplicando a expiracao do TTL se venceu. */
    synchronized AgentState current(long nowMs) {
        expireIfNeeded(nowMs);
        return current;
    }

    synchronized long sinceMs() {
        return sinceMs;
    }

    synchronized String reason() {
        return reason;
    }

    /**
     * Tenta transitar. ttlMs > 0 arma a expiracao automatica para
     * idle (so faz sentido em listening/thinking/executing).
     * Retorna false, sem mudar nada, se a transicao e invalida.
     */
    synchronized boolean transition(AgentState to, String why,
                                    long nowMs, long ttlMs) {
        expireIfNeeded(nowMs);
        if (!AgentState.canTransition(current, to)) return false;
        apply(to, why, nowMs, ttlMs);
        return true;
    }

    boolean transition(AgentState to, String why) {
        return transition(to, why, System.currentTimeMillis(), 0L);
    }

    /** Reset incondicional (erro, barge-in, watchdog). */
    synchronized void forceIdle(String why, long nowMs) {
        if (current != AgentState.IDLE) {
            apply(AgentState.IDLE, why, nowMs, 0L);
        } else {
            expiresAtMs = 0L;
        }
    }

    private void expireIfNeeded(long nowMs) {
        if (expiresAtMs > 0 && nowMs >= expiresAtMs
                && current != AgentState.IDLE
                && current != AgentState.SPEAKING) {
            apply(AgentState.IDLE, "state_ttl_expired", nowMs, 0L);
        }
    }

    private void apply(AgentState to, String why, long nowMs, long ttlMs) {
        AgentState from = current;
        current = to;
        sinceMs = nowMs;
        reason = why == null ? "" : why;
        expiresAtMs = (ttlMs > 0 && to != AgentState.IDLE
                && to != AgentState.SPEAKING) ? nowMs + ttlMs : 0L;
        Listener l = listener;
        if (l != null && from != to) {
            try {
                l.onStateChanged(from, to, reason);
            } catch (Exception ignored) {
                // Ouvinte quebrado nunca trava a maquina.
            }
        }
    }
}
