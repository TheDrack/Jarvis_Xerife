package com.thedrackjesus.jarvislauncher;

import android.app.admin.DeviceAdminReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

/**
 * Device Admin / Device Owner anchor for the Jarvis system role.
 * No destructive policy is enforced here: this receiver exists so the
 * user (or, with no accounts, an ADB shell `dpm set-device-owner`) can
 * promote Jarvis to device owner, which is what lets PackageInstaller
 * update Jarvis silently and lets Jarvis hide/disable bloatware with
 * approval. Rollback stays available: remove admin / clear device
 * owner from Settings, factory launcher remains installed.
 */
public class JarvisDeviceAdmin extends DeviceAdminReceiver {
    static ComponentName component(Context ctx) {
        return new ComponentName(ctx, JarvisDeviceAdmin.class);
    }

    @Override
    public void onEnabled(Context context, Intent intent) {
        State.log(context, "device admin enabled");
    }

    @Override
    public void onDisabled(Context context, Intent intent) {
        State.log(context, "device admin disabled");
    }

    @Override
    public CharSequence onDisableRequested(Context context, Intent intent) {
        return "Sem o admin do Jarvis, atualizações voltam a pedir toque "
                + "e o Jarvis deixa de ser o sistema principal.";
    }
}
