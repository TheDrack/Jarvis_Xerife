package com.thedrackjesus.jarvislauncher;

public class ProductModeTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        // Aparelho existente do Comandante: dono, nada muda.
        check(ProductMode.OWNER.equals(
                ProductMode.resolve(null, true)),
                "existente com estado de dono nasce dono");
        // Aparelho novo de entrega: cliente.
        check(ProductMode.CLIENT.equals(
                ProductMode.resolve(null, false)),
                "instalacao nova nasce cliente");
        // Gravado vence nos dois sentidos.
        check(ProductMode.CLIENT.equals(
                ProductMode.resolve("client", true)),
                "gravado cliente vence estado antigo");
        check(ProductMode.OWNER.equals(
                ProductMode.resolve("owner", false)),
                "gravado dono vence");
        check(ProductMode.CLIENT.equals(
                ProductMode.resolve("lixo", false)),
                "gravado invalido cai no padrao seguro");

        // QR/token so no dono.
        check(ProductMode.qrCarriesOwnerToken("owner"),
                "dono: QR com chave-mestra");
        check(!ProductMode.qrCarriesOwnerToken("client"),
                "cliente: QR sem chave-mestra");
        check(!ProductMode.ownerTokenVisibleOnScreen("client"),
                "cliente: token nao aparece na tela");
        check(ProductMode.pendingClaimGrantsOwnerToken("owner"),
                "dono: claim pendente entrega permanente");
        check(!ProductMode.pendingClaimGrantsOwnerToken("client"),
                "cliente: claim pendente entrega escopado");

        // Escopos do cliente: controle sim, terminal nao.
        check(ProductMode.clientRemoteScopes().contains("remote"),
                "cliente tem remote");
        check(ProductMode.clientRemoteScopes().contains("power"),
                "cliente tem Power/Sleep autorizado");
        check(!ProductMode.clientRemoteScopes().contains("capture"),
                "cliente sem captura");
        check(!ProductMode.clientRemoteScopes().contains("admin"),
                "cliente sem admin/terminal");
        check(ProductMode.clientScopeDenied("admin"),
                "admin negado ao cliente");
        check(ProductMode.clientScopeDenied("capture"),
                "capture negado ao cliente");
        check(!ProductMode.clientScopeDenied("navigate"),
                "navigate permitido ao cliente");

        // Primeiro uso sem controle: sem cliente vivo, tela
        // automatica; com cliente, nunca automatica.
        check(ProductMode.autoShowConnectScreen(0),
                "zero pareados: QR automatico");
        check(!ProductMode.autoShowConnectScreen(1),
                "um pareado: QR so sob demanda");
        check(!ProductMode.autoShowConnectScreen(3),
                "varios pareados: QR so sob demanda");

        // Recuperacao pela LAN com rate limit.
        check(ProductMode.recoveryRequestAllowed(0L, 1000L),
                "primeiro pedido de recuperacao passa");
        check(!ProductMode.recoveryRequestAllowed(1000L, 2000L),
                "pedido repetido na janela e barrado");
        check(ProductMode.recoveryRequestAllowed(1000L,
                1000L + ProductMode.RECOVERY_MIN_INTERVAL_MS),
                "apos a janela, recuperacao volta a passar");

        // Transicao so com prova fisica na tela.
        long t0 = 100000L;
        check(ProductMode.transitionAllowed("client", "owner",
                "123456", "123456", t0, t0 + 1000L, 0),
                "codigo da tela digitado nela promove");
        check(ProductMode.transitionAllowed("owner", "client",
                "123456", "123456", t0, t0 + 1000L, 0),
                "codigo da tela digitado nela rebaixa");
        check(!ProductMode.transitionAllowed("client", "owner",
                "123456", "000000", t0, t0 + 1000L, 0),
                "codigo errado nao promove");
        check(!ProductMode.transitionAllowed("client", "owner",
                "123456", "123456", t0,
                t0 + ProductMode.TRANSITION_TTL_MS + 1L, 0),
                "codigo vencido nao promove");
        check(!ProductMode.transitionAllowed("client", "owner",
                "123456", "123456", t0, t0 + 1000L,
                ProductMode.TRANSITION_MAX_ATTEMPTS),
                "tentativas esgotadas nao promove");
        check(!ProductMode.transitionAllowed("client", "client",
                "123456", "123456", t0, t0 + 1000L, 0),
                "mesmo modo nao e transicao");
        check(!ProductMode.transitionAllowed("client", "owner",
                null, "123456", t0, t0 + 1000L, 0),
                "sem codigo mostrado nao promove");
        System.out.println("ProductModeTest OK");
    }
}
