package com.thedrackjesus.jarvislauncher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Exact-alarm target that relights the LAN foreground service.
 * The chain re-arms itself before starting the service, so even a
 * refused start keeps the next wake-up alive.
 */
public class WatchdogReceiver extends BroadcastReceiver {
    static final String ACTION =
            "com.thedrackjesus.jarvislauncher.WATCHDOG";

    @Override
    public void onReceive(Context context, Intent intent) {
        String reason = intent.getStringExtra("reason");
        State.log(context, "watchdog wake reason=" + reason);
        LauncherService.armKeepAlive(context, "wake");
        LauncherService.start(context, "watchdog-" + reason);
    }
}
