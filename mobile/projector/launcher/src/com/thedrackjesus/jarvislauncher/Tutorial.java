package com.thedrackjesus.jarvislauncher;

/**
 * Conteúdo do tutorial/Ajuda para leigos (v4.69).
 *
 * Só dados: cada passo tem um tópico (menu da Ajuda), título, texto
 * curto em linguagem simples e, quando seguro, uma tarefa prática
 * guiada que a tela confirma visualmente. Nada aqui executa ação:
 * quem age é a MainActivity, e só com o OK da pessoa no botão da
 * tarefa (abrir YouTube, mostrar a box, gerar código de pareamento).
 * Laser é só explicado, com mira de exemplo desenhada na tela --
 * nunca liga o laser de verdade a partir do tutorial.
 */
final class Tutorial {
    // Tipos de tarefa prática. TASK_NONE = só ler e avançar.
    static final int TASK_NONE = 0;
    static final int TASK_FOCUS = 1;    // mover o foco com as setas
    static final int TASK_HOME = 2;     // apertar Home e voltar pela Ajuda
    static final int TASK_YOUTUBE = 3;  // abrir o YouTube (opcional)
    static final int TASK_VOLUME = 4;   // Vol+/Vol- físico ou na tela
    static final int TASK_BOX = 5;      // mostrar a box do canto
    static final int TASK_LASER_DEMO = 6; // mira de exemplo na tela
    static final int TASK_PAIR = 7;     // gerar código p/ conectar IA

    static final class Step {
        final String id;
        final String topic;
        final String title;
        final String body;
        final int task;
        final String taskText;

        Step(String id, String topic, String title, String body,
             int task, String taskText) {
            this.id = id;
            this.topic = topic;
            this.title = title;
            this.body = body;
            this.task = task;
            this.taskText = taskText;
        }
    }

    static final Step[] STEPS = {
        new Step("boas_vindas", "Começar",
            "Bem-vindo ao Jarvis",
            "Este tutorial é curtinho e você pode sair quando quiser: "
            + "aperte Home ou o botão Sair e nada fica travado. "
            + "Seu progresso fica salvo e você continua depois em "
            + "Configurações → Ajuda / Tutorial.\n\n"
            + "Regra de ouro: se se perder, aperte Home para voltar ao "
            + "começo. Para voltar uma tela, aperte Voltar. Nada quebra.",
            TASK_FOCUS,
            "Use as setas ← → do controle para trocar de botão. "
            + "O botão amarelo é o selecionado. Depois volte para "
            + "\"Começar\" e aperte OK."),
        new Step("ligar", "Ligar o projetor",
            "1. Ligar o projetor",
            "Aponte o projetor para uma parede clara e lisa. "
            + "Ambiente escuro deixa a imagem bem melhor.\n\n"
            + "Ligue no botão do aparelho ou do controle e espere: "
            + "a tela do Jarvis abre sozinha. Não precisa mexer em "
            + "configurações para começar a assistir.",
            TASK_NONE, ""),
        new Step("home_voltar", "Home e Voltar",
            "2. Home e Voltar: nunca se perca",
            "Home volta para a tela inicial do Jarvis, de qualquer "
            + "aplicativo. Voltar retorna só uma tela, como desfazer "
            + "o último passo.\n\n"
            + "As setas andam pela tela e o OK confirma. É só isso "
            + "para usar quase tudo.",
            TASK_HOME,
            "Aperte o botão Home do controle (ou o botão abaixo). "
            + "Você vai cair na tela inicial. Para continuar o "
            + "tutorial, entre em Configurações → Ajuda / Tutorial → "
            + "Continuar. Seu lugar fica salvo."),
        new Step("youtube", "YouTube",
            "3. Assistir ao YouTube",
            "Na tela inicial, use as setas até o YouTube e aperte OK. "
            + "Dentro dele: setas escolhem o vídeo, OK abre, e OK de "
            + "novo pausa ou continua.\n\n"
            + "Para procurar, use a lupa do YouTube e o teclado do "
            + "celular (próximo passo).",
            TASK_YOUTUBE,
            "Quer tentar agora? O botão abaixo abre o YouTube. "
            + "Quando voltar (Home), continue o tutorial em "
            + "Configurações → Ajuda / Tutorial. Se preferir, só "
            + "aperte Avançar."),
        new Step("controle_celular", "Controle pelo celular",
            "4. Controle pelo celular",
            "No projetor, aperte Home → 📷 Conectar celular "
            + "(ou Configurações → Conectar celular (QR Code)) e "
            + "aponte a câmera do celular para o código "
            + "na tela, uma vez só. Se o Jarvis Remote já estiver "
            + "no celular, ele abre e se configura sozinho; se não "
            + "estiver, a página baixa o controle: instale, abra o "
            + "aplicativo e ele se conecta sozinho, sem ler o "
            + "código de novo e sem digitar nada. Se o aplicativo "
            + "não conectar um dia, ele mostra as instruções e "
            + "lê o QR Code com a câmera dele mesmo.\n\n"
            + "Celular e projetor no mesmo Wi-Fi. O controle tem "
            + "setas, OK, Home, Voltar, volume, teclado e touchpad. "
            + "Se o endereço do projetor mudar um dia, o celular "
            + "encontra ele sozinho. O controle físico continua "
            + "funcionando junto.",
            TASK_NONE, ""),
        new Step("volume", "Volume",
            "5. Volume e pausa",
            "Volume + e Volume − ajustam o som aos poucos. "
            + "Segurar muda mais rápido. Para pausar o vídeo, aperte "
            + "OK nele ou o botão de pausa do controle do celular.\n\n"
            + "Sem som? Confira o volume do projetor e o do "
            + "aplicativo: são dois volumes separados.",
            TASK_VOLUME,
            "Aperte Volume + ou Volume − do controle físico, ou use "
            + "os botões abaixo. A barrinha de volume aparece na tela."),
        new Step("atalhos_box", "Atalhos e box do canto",
            "6. Atalhos: a box do canto",
            "A box é a caixinha no canto superior direito, com Home, "
            + "Config e Ocultar. Ela aparece sobre qualquer aplicativo, "
            + "sem sair do que você está assistindo.\n\n"
            + "Para abrir: tecla MENU do controle, botão Atalhos na "
            + "tela inicial, ou a alça \"≡ J\" no canto da tela. "
            + "Ocultar recolhe a box de volta para a alça.",
            TASK_BOX,
            "O botão abaixo mostra a box agora, aqui mesmo. "
            + "Use as setas para passear nela e escolha Ocultar "
            + "para recolher."),
        new Step("atalhos_favoritos", "Atalhos favoritos",
            "7. Atalhos favoritos no celular",
            "No Jarvis Remote, o botão Atalhos guarda seus favoritos: "
            + "YouTube, músicas, vídeos da família e links que você "
            + "usa sempre. Um toque abre direto, sem procurar.\n\n"
            + "Para criar um novo: Atalhos → Editar → Novo atalho de "
            + "link, com um nome simples, como \"Músicas boas\".",
            TASK_NONE, ""),
        new Step("laser", "Laser (mira)",
            "8. Laser: apontar com o celular",
            "O ponto vermelho no controle do celular liga o laser: "
            + "uma mira na tela que segue a posição do celular, como "
            + "um ponteiro. Clique no ponto vermelho de novo para "
            + "desligar.\n\n"
            + "Segurar o ponto vermelho entra no modo fino, lento e "
            + "preciso. Se a mira ficar torta, defina de novo a "
            + "posição base apontando para o centro da tela, em "
            + "Configurações → Laser do controle.",
            TASK_LASER_DEMO,
            "O botão abaixo mostra uma mira de exemplo aqui na tela, "
            + "só para você reconhecer. O laser de verdade liga no "
            + "ponto vermelho do controle do celular."),
        new Step("conectar_ia", "Conectar outra IA",
            "9. Conectar outra IA (só se quiser)",
            "Outra IA pode ajudar a navegar e abrir aplicativos, "
            + "mas só com a sua permissão. Você gera um código de "
            + "6 números que vale por 5 minutos e serve uma única vez.\n\n"
            + "Cada IA recebe uma chave própria e você pode revogar "
            + "quando quiser. IA conectada não recebe suas senhas, "
            + "arquivos nem configurações de administrador.",
            TASK_PAIR,
            "O botão abaixo gera um código agora e mostra aqui. "
            + "Só gere se for conectar uma IA neste momento; "
            + "senão, apenas avance."),
        new Step("problemas_controle", "Problemas comuns",
            "10. Problemas comuns (1 de 2)",
            "Controle não responde: celular e projetor estão no "
            + "mesmo Wi-Fi? Feche e abra o Jarvis Remote e toque em "
            + "Reconectar.\n\n"
            + "Sem som: suba o volume do projetor e o do aplicativo, "
            + "e veja se não está no mudo.\n\n"
            + "Tela travada: aperte Voltar; se não resolver, Home e "
            + "abra o aplicativo de novo.",
            TASK_NONE, ""),
        new Step("problemas_imagem", "Problemas comuns",
            "11. Problemas comuns (2 de 2)",
            "Imagem fraca: apague a luz, aproxime o projetor da "
            + "parede e use uma parede clara e lisa.\n\n"
            + "Aplicativo fechou sozinho: Home e abra de novo. Se "
            + "repetir muito, reinicie o projetor pelo menu.\n\n"
            + "Não desligue da tomada no meio de uma atualização.",
            TASK_NONE, ""),
        new Step("seguranca", "Segurança",
            "12. Segurança, sem complicação",
            "Digite suas senhas só dentro dos aplicativos oficiais, "
            + "como YouTube e Netflix. Nunca mande código de "
            + "verificação para desconhecidos.\n\n"
            + "Não compartilhe a chave principal do Jarvis nem "
            + "códigos de pareamento fora de hora. Revogue IAs e "
            + "aparelhos que você não usa mais.",
            TASK_NONE, ""),
        new Step("concluir", "Concluir",
            "Pronto! Você já sabe usar",
            "Ligar, Home e Voltar, YouTube, controle pelo celular, "
            + "volume, atalhos, box do canto e laser: é o essencial.\n\n"
            + "Quando esquecer algo, volte em Configurações → "
            + "Ajuda / Tutorial e escolha o tópico. Pode repetir "
            + "este tutorial quantas vezes quiser.",
            TASK_NONE, ""),
    };

    private Tutorial() {}

    static int count() {
        return STEPS.length;
    }

    static Step step(int index) {
        int i = Math.max(0, Math.min(STEPS.length - 1, index));
        return STEPS[i];
    }

    static int indexOfId(String id) {
        if (id == null) return -1;
        for (int i = 0; i < STEPS.length; i++) {
            if (STEPS[i].id.equals(id)) return i;
        }
        return -1;
    }
}
