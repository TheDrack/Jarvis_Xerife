package com.thedrackjesus.jarvislauncher;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Modo dono x modo cliente (decisao do Comandante, 31/12/2026):
 * a chave-mestra (token permanente no QR) e necessaria para ele,
 * nao para outros. O aparelho dele continua em modo dono, com
 * terminal/arquivos/instalacao/captura. Divulgacao/venda entrega
 * modo cliente: QR e pareamento geram apenas cliente escopado
 * remote (botao, volume, abrir app, Power/Sleep autorizado),
 * revogavel por cliente, sem terminal, arquivos, instalacao,
 * captura ou admin, com digest/confirmacao sensivel valendo.
 *
 * Padrao seguro: instalacao existente (ja tem estado de dono)
 * nasce dono e nada muda; instalacao nova nasce cliente, que e
 * o padrao de entrega. Transicao nos dois sentidos so com prova
 * fisica de presenca na tela do projetor (codigo mostrado na
 * tela digitado com o controle fisico); nunca so pela LAN e
 * cliente nunca se promove sozinho.
 *
 * Primeiro uso sem controle (31/12/2026): sem nenhum cliente
 * pareado vivo, o projetor mostra sozinho a tela de conexao com
 * QR grande e codigo, renovando ao vencer; pareou, sai sozinho.
 * Com cliente pareado, QR volta a ser so sob demanda, nunca
 * fixo na Home. Recuperacao sem controle fisico: o app descobre
 * o projetor na LAN e pede pareamento; o codigo aparece so na
 * tela do projetor e quem digita/escaneia prova presenca. O
 * pedido pela LAN nunca devolve codigo nem credencial.
 *
 * Logica pura, testavel em JVM.
 */
final class ProductMode {
    static final String OWNER = "owner";
    static final String CLIENT = "client";

    /** Janela do desafio fisico de transicao de modo. */
    static final long TRANSITION_TTL_MS = 5L * 60L * 1000L;
    static final int TRANSITION_MAX_ATTEMPTS = 3;

    /** Intervalo minimo entre pedidos de recuperacao pela LAN. */
    static final long RECOVERY_MIN_INTERVAL_MS = 5L * 60L * 1000L;

    private ProductMode() {}

    static boolean isValid(String mode) {
        return OWNER.equals(mode) || CLIENT.equals(mode);
    }

    /**
     * Modo efetivo: o gravado vence. Sem gravado, quem ja tinha
     * estado de dono (token permanente gerado antes desta versao,
     * o aparelho do Comandante) fica dono; aparelho novo nasce
     * cliente, o padrao de entrega.
     */
    static String resolve(String stored, boolean hasExistingOwnerState) {
        if (isValid(stored)) return stored;
        return hasExistingOwnerState ? OWNER : CLIENT;
    }

    static boolean isOwner(String mode) {
        return OWNER.equals(mode);
    }

    /** So o modo dono poe a chave-mestra no QR/deep link. */
    static boolean qrCarriesOwnerToken(String mode) {
        return isOwner(mode);
    }

    /** Token permanente visivel na tela (HUD/Configuracoes) so no dono. */
    static boolean ownerTokenVisibleOnScreen(String mode) {
        return isOwner(mode);
    }

    /**
     * Claim pendente do QR de uma leitura: dono recebe a
     * credencial permanente (comportamento atual intacto);
     * cliente recebe cliente escopado remote recem-cunhado.
     */
    static boolean pendingClaimGrantsOwnerToken(String mode) {
        return isOwner(mode);
    }

    /** Escopos que o cliente escopado remote pode ter. Nada alem. */
    static Set<String> clientRemoteScopes() {
        return DevicePairing.scopeCap(DevicePairing.FUNCTION_REMOTE);
    }

    /** Escopo que nenhum cliente de entrega pode receber. */
    static boolean clientScopeDenied(String scope) {
        return "admin".equals(scope) || "capture".equals(scope)
                || "maintenance".equals(scope)
                || scope == null || !clientRemoteScopes().contains(scope)
                && !DevicePairing.scopeCap(DevicePairing.FUNCTION_DOT)
                        .contains(scope);
    }

    /**
     * Primeiro uso: sem cliente pareado vivo nao ha quem aperte
     * botao para abrir o QR, entao o projetor mostra a tela de
     * conexao sozinho. Com cliente vivo, nunca automatico.
     */
    static boolean autoShowConnectScreen(int livePairedClients) {
        return livePairedClients <= 0;
    }

    /**
     * Pedido de recuperacao pela LAN (sem controle fisico):
     * permitido no maximo uma vez por janela, para nao virar
     * popup permanente nem porta aberta. O codigo gerado aparece
     * so na tela; a resposta da LAN nao carrega segredo.
     */
    static boolean recoveryRequestAllowed(long lastRequestMs, long nowMs) {
        if (lastRequestMs <= 0L) return true;
        return nowMs - lastRequestMs >= RECOVERY_MIN_INTERVAL_MS;
    }

    /**
     * Transicao de modo exige prova fisica: codigo de 6 digitos
     * mostrado na tela do projetor, digitado nela com o controle
     * fisico, dentro da janela e do limite de tentativas, uso
     * unico. Sem prova, nenhuma transicao — nem pela LAN, nem
     * por cliente escopado, nem pelo token permanente sozinho
     * chamando rota (nao existe rota de transicao).
     */
    static boolean transitionAllowed(String from, String to,
            String shownCode, String typedCode,
            long shownAtMs, long nowMs, int attemptsSoFar) {
        if (!isValid(from) || !isValid(to) || from.equals(to)) {
            return false;
        }
        if (shownCode == null || typedCode == null) return false;
        if (attemptsSoFar >= TRANSITION_MAX_ATTEMPTS) return false;
        if (nowMs - shownAtMs > TRANSITION_TTL_MS) return false;
        return shownCode.equals(typedCode.trim());
    }

    /** Rotulo curto para tela/status, sem segredo. */
    static String label(String mode) {
        return isOwner(mode) ? "Dono" : "Cliente";
    }

    static Set<String> deniedScopes() {
        return new HashSet<String>(Arrays.asList("admin", "capture", "maintenance"));
    }
}
