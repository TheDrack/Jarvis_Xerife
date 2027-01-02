package com.thedrackjesus.jarvislauncher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Relights the LAN agent after boot and after self-update.
 * Deliberately does NOT bring the Jarvis UI to the front: if the user
 * is watching another app, recovering the agent must not interrupt it
 * (the old bringToFront also fought Android background-launch rules).
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || Intent.ACTION_USER_PRESENT.equals(action)) {
            State.log(context, "boot receiver action=" + action);
            PowerControl.ensureNoUnlock(context, "receiver-" + action);
            LauncherService.start(context, "receiver-" + action);
            LauncherService.scheduleRelaunch(context, 5 * 1000L, 15,
                    "post-" + action);
            LauncherService.scheduleRelaunch(context, 15 * 1000L, 8,
                    "post-" + action);
            LauncherService.scheduleRelaunch(context, 60 * 1000L, 9,
                    "post-" + action);
            LauncherService.scheduleRelaunch(context, 180 * 1000L, 14,
                    "post-" + action);
            LauncherService.scheduleJobs(context);
            // Atualização automática: confere o Launcher e o pack
            // de comandos toda vez que o projetor liga. Avisa só no
            // banner da Home, sem trazer a Home pra frente nem tirar
            // vídeo da tela. Instala o Launcher sozinho apenas
            // dono/manutenção + Device Owner; o pack sempre aplica se
            // for válido e mais novo.
            LauncherUpdater.onBoot(context);
            CommandPackUpdater.checkAsync(context);
        }
    }
}
