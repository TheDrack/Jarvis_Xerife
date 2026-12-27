package com.thedrackjesus.jarvislauncher;

/**
 * Estado puro do duck de volume do pula-anuncios (JVM, testavel).
 *
 * Regra: volume_set do usuario durante o duck vence na hora e
 * vira o alvo de restauracao -- o fim do anuncio restaura para o
 * valor que o usuario pediu, nunca para o anterior ao duck.
 * Mexida externa de volume (controle fisico) durante o duck
 * tambem vence: o duck encerra sem restaurar por cima.
 */
final class VolumeSet {
    private VolumeSet() {}

    static final class DuckState {
        private boolean ducked;
        private int savedVolume = -1;
        private int duckedTo = -1;

        synchronized boolean ducked() { return ducked; }
        synchronized int savedVolume() { return savedVolume; }
        synchronized int duckedTo() { return duckedTo; }

        /**
         * Comeca o duck a partir do volume atual. Retorna o nivel
         * para aplicar, ou -1 se nada deve mudar (ja duckado, ou
         * volume ja no piso). Se o usuario mexeu durante o duck,
         * encerra o duck (valor dele vence) e retorna -1.
         */
        synchronized int onDuckTick(int current, int duckLevel) {
            if (ducked) {
                if (current != duckedTo) {
                    savedVolume = current;
                    ducked = false;
                    duckedTo = -1;
                }
                return -1;
            }
            if (current <= duckLevel) return -1;
            savedVolume = current;
            duckedTo = duckLevel;
            ducked = true;
            return duckLevel;
        }

        /**
         * volume_set explicito do usuario: aplica ja (quem chama
         * seta o stream) e, se o duck estava ativo, o nivel pedido
         * vira tambem o alvo de restauracao. Retorna true se o
         * duck estava ativo (para declarar na resposta).
         */
        synchronized boolean onUserSet(int level) {
            if (!ducked) return false;
            savedVolume = level;
            duckedTo = level;
            return true;
        }

        /**
         * Fim do anuncio/timeout: nivel para restaurar, ou -1 se
         * nao ha o que restaurar (sem duck, ou usuario mexeu por
         * fora e o valor dele fica). Sempre encerra o duck.
         */
        synchronized int onRestore(int current) {
            if (!ducked || savedVolume < 0) return -1;
            int target = current == duckedTo ? savedVolume : -1;
            ducked = false;
            duckedTo = -1;
            savedVolume = -1;
            return target;
        }
    }
}
