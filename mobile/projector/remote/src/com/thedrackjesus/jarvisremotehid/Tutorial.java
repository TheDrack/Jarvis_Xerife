package com.thedrackjesus.jarvisremotehid;

/**
 * Pure step/state logic for the interactive beginner tutorial
 * (v5.0). No Android imports so the JVM tests cover navigation,
 * practice detection and progress restore. MainActivity only
 * renders the coach-mark overlay (pulsing ring over the real
 * button + card) and persists {@link State} in SharedPreferences.
 *
 * Design rules: every step can be skipped (practice steps never
 * trap the user), going back is always allowed, and a correct
 * practice action advances exactly one step.
 */
final class Tutorial {
    /** Which real on-screen button the coach mark highlights. */
    enum Target {
        NONE, PRIMARY, SHORTCUTS, OK, VOLUME, LASER, HOME, SETTINGS
    }

    /** Practice action the user performs on the real control. */
    enum Action {
        NONE, HOME, VOLUME, SHORTCUTS, LASER
    }

    static final class Step {
        final String title;
        final String body;
        final Target target;
        final Action action;

        Step(String title, String body, Target target, Action action) {
            this.title = title;
            this.body = body;
            this.target = target;
            this.action = action;
        }

        boolean isPractice() { return action != Action.NONE; }
    }

    private static final Step[] STEPS = {
        new Step("Bem-vindo ao Jarvis! 👋",
                "Este guia rápido mostra, tocando de verdade, como "
                + "usar o projetor pelo celular. São poucos minutos, "
                + "você pode voltar, pular qualquer passo ou sair e "
                + "continuar depois em Configurações › Ajuda.",
                Target.NONE, Action.NONE),
        new Step("1. Ligar o projetor",
                "Ligue o projetor no botão dele (a luz fica azul) e "
                + "deixe o celular no mesmo Wi-Fi de casa. Para "
                + "conectar um celular novo, no projetor aperte "
                + "Home → 📷 Conectar celular e aponte a câmera "
                + "uma vez: baixe/instale se pedir, abra este app "
                + "e ele se conecta sozinho. Se um dia não "
                + "conectar, o app mostra as instruções e o botão "
                + "📷 Ler QR Code para ler o código aqui dentro. "
                + "Se o endereço do projetor mudar, o app encontra "
                + "ele sozinho; o botão destacado reconecta.",
                Target.PRIMARY, Action.NONE),
        new Step("2. Assistir ao YouTube",
                "Toque em Atalhos e depois em YouTube (ou na "
                + "playlist de músicas, se ela estiver lá). O vídeo "
                + "abre direto no projetor, sem digitar nada.",
                Target.SHORTCUTS, Action.NONE),
        new Step("3. Controlar pelo celular",
                "As setas movem a seleção na tela e o OK confirma, "
                + "igual ao controle remoto. Abaixo, arrastar o dedo "
                + "no touchpad move o ponteiro, como um mouse.",
                Target.OK, Action.NONE),
        new Step("4. Volume — tente você! 🔊",
                "Toque no botão de volume destacado (+ ou −) para "
                + "ajustar o som do projetor. Pode tocar de verdade: "
                + "eu espero você conseguir.",
                Target.VOLUME, Action.VOLUME),
        new Step("5. Atalhos — tente você! ⚡",
                "Toque em Atalhos, o botão destacado. É lá que ficam "
                + "YouTube, músicas e os apps favoritos, a um toque.",
                Target.SHORTCUTS, Action.SHORTCUTS),
        new Step("6. Laser — tente você! 🔴",
                "Toque no botão vermelho destacado para ligar a "
                + "mira, mova o celular apontando para a tela e "
                + "toque de novo para congelar. Segurar o vermelho "
                + "é o modo fino, bem devagarinho.",
                Target.LASER, Action.LASER),
        new Step("7. Home e Voltar — tente você! ⌂",
                "Home sempre volta para a tela inicial do Jarvis, "
                + "de qualquer lugar. Voltar (ao lado do vermelho) "
                + "retorna uma tela. Aperte o Home destacado agora.",
                Target.HOME, Action.HOME),
        new Step("8. Conectar a IA (Jarvis)",
                "O Jarvis já mora no projetor; este celular é o "
                + "controle dele. Outro celular conecta com uma "
                + "leitura só do QR Code na tela do projetor "
                + "(Home → 📷 Conectar celular): instalar e abrir "
                + "o app basta. Não conectou? O app mostra as "
                + "instruções e o botão 📷 Ler QR Code. Se algo "
                + "desconectar, abra as "
                + "Configurações (⋮ destacado): lá tem Testar Wi-Fi "
                + "e Re-parear, que resolvem quase tudo sozinhos.",
                Target.SETTINGS, Action.NONE),
        new Step("9. Problemas comuns",
                "Sem imagem? Confira se o projetor está ligado "
                + "(luz azul). Sem som? Suba o volume aqui no app. "
                + "Controle não responde? Toque em Reconectar; se "
                + "persistir, Configurações › Re-parear. E confira "
                + "se celular e projetor estão no mesmo Wi-Fi.",
                Target.SETTINGS, Action.NONE),
        new Step("10. Segurança 🔒",
                "Nunca compartilhe senhas, códigos ou o token do "
                + "Jarvis com ninguém — nem por mensagem. Use só o "
                + "Wi-Fi da sua casa. A mira vermelha é digital, não "
                + "é um laser de verdade, mas evite apontar o "
                + "projetor para os olhos. Atualizações chegam "
                + "dentro deste app, com um toque.",
                Target.NONE, Action.NONE),
        new Step("Pronto! 🎉",
                "Você já sabe ligar, assistir, controlar, usar "
                + "atalhos e o laser. Para rever este guia quando "
                + "quiser: Configurações (⋮) › Ajuda › Tutorial. "
                + "Bom filme!",
                Target.NONE, Action.NONE),
    };

    static int stepCount() { return STEPS.length; }

    static Step stepAt(int index) {
        return STEPS[clamp(index)];
    }

    static int clamp(int index) {
        if (index < 0) return 0;
        if (index > STEPS.length - 1) return STEPS.length - 1;
        return index;
    }

    /** Mutable navigation state; persisted by the Activity. */
    static final class State {
        int index;
        boolean seen;
        boolean done;

        State() { this(0, false, false); }

        State(int index, boolean seen, boolean done) {
            this.index = clamp(index);
            this.seen = seen;
            this.done = done;
        }

        Step step() { return STEPS[index]; }
        boolean isFirst() { return index == 0; }
        boolean isLast() { return index == STEPS.length - 1; }

        /** 0..100, for the progress bar. */
        int progressPercent() {
            return (index + 1) * 100 / STEPS.length;
        }

        /** Advance one step; on the last step, completes. */
        void next() {
            if (isLast()) {
                done = true;
            } else {
                index++;
            }
        }

        void prev() {
            if (index > 0) index--;
            done = false;
        }

        /** Skip the whole tutorial without trapping the user.
         *  Progress is kept so Ajuda can resume where it stopped. */
        void skipTutorial() { seen = true; }

        /** Restart from the beginning (Repetir). */
        void restart() {
            index = 0;
            seen = true;
            done = false;
        }

        /**
         * A real control action happened. Returns true only when
         * it is the practice action of the current step, in which
         * case the state advances exactly one step.
         */
        boolean onAction(Action action) {
            if (action == null || action == Action.NONE) return false;
            if (step().action != action) return false;
            next();
            return true;
        }

        /** Auto-show only on the very first opening. */
        boolean shouldAutoShow() { return !seen && !done; }

        /** True when Ajuda should offer "continuar" vs "começar". */
        boolean inProgress() { return seen && !done && index > 0; }
    }

    private Tutorial() {}
}
