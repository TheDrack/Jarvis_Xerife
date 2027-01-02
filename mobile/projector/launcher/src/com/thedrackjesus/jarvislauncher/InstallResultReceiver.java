package com.thedrackjesus.jarvislauncher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.widget.Toast;

/** Result of a PackageInstaller session (silent when device owner). */
public class InstallResultReceiver extends BroadcastReceiver {
    static final String ACTION =
            "com.thedrackjesus.jarvislauncher.INSTALL_RESULT";

    @Override
    public void onReceive(Context context, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
        String message = intent.getStringExtra(
                PackageInstaller.EXTRA_STATUS_MESSAGE);
        State.log(context, "install session status=" + status
                + (message == null ? "" : " " + message));
        // Atualização automática declara o resultado exato e, em
        // falha, oferece a volta ao APK anterior guardado.
        LauncherUpdater.onInstallResult(context, status, message);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                // One-tap update (decision B): open the official
                // confirmation from the visible Jarvis Activity, same
                // task, so confirming/cancelling returns to Jarvis
                // instead of the factory launcher. NEW_TASK is only
                // the fallback when Jarvis is not in front.
                boolean opened = MainActivity.openOfficialFlow(context, confirm);
                if (!opened) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        context.startActivity(confirm);
                    } catch (Exception ignored) {
                    }
                }
            }
        } else if (status == PackageInstaller.STATUS_SUCCESS) {
            Toast.makeText(context, "Jarvis atualizado",
                    Toast.LENGTH_SHORT).show();
            // Relight the agent only; never steal the screen from an
            // app in front (e.g. YouTube) after a silent update.
            LauncherService.start(context, "install-success");
            LauncherService.scheduleRelaunch(context, 15 * 1000L, 8,
                    "install-success");
            LauncherService.scheduleJobs(context);
        }
    }
}
