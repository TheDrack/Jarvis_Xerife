package com.thedrackjesus.jarvislauncher;

/**
 * Guarda da rota de dono (31/12/2026): o bootstrap fechou o ADB
 * e deixou o projetor sem canal de execucao -- enxergava-se a
 * saude, nada executava. Regra: nunca fechar a ultima rota de
 * dono sem substituta provada. A substituta e a credencial
 * maintenance viva (Termux/Muse, revogavel, com presenca na
 * primeira concessao); sem ela, o ADB fica aberto (persist
 * zerado, nao reabre sozinho no reboot) e o estado declara o
 * motivo, em vez de fechar calado.
 *
 * Logica pura, testavel em JVM.
 */
final class OwnerRouteGuard {
    private OwnerRouteGuard() {}

    /**
     * Pode fechar o ADB depois do bootstrap? So com rota de dono
     * substituta provada: cliente maintenance vivo (nao revogado,
     * dispositivo vivo). Sem substituta, fechar repete o defeito
     * de 31/12/2026.
     */
    static boolean mayCloseAdb(boolean liveMaintenanceClient) {
        return liveMaintenanceClient;
    }

    /** Rotulo do estado quando a guarda segura o ADB aberto. */
    static final String KEPT_OPEN_NO_OWNER_ROUTE =
            "bootstrapped_adb_open_no_owner_route";
}
