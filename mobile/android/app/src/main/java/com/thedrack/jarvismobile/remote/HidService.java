package com.thedrack.jarvismobile.remote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/** Keeps the HID registration alive when the activity is minimized.
 * MIUI aggressively kills background apps; losing the process
 * unregisters the HID app and drops the pointer. A small foreground
 * service + partial wake lock keep bridge, sensor and reconnect loop
 * resident while the user is pointing at the projector. */
public class HidService extends Service {
    static final String ACTION_STOP =
            "com.thedrackjesus.jarvisremotehid.STOP_HID";
    private PowerManager.WakeLock wakeLock;
    private boolean receiverOn;
    private final BroadcastReceiver bluetoothState = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
            if (state == BluetoothAdapter.STATE_OFF
                    || state == BluetoothAdapter.STATE_TURNING_OFF) {
                shutdown();
            }
        }
    };

    private void shutdown() {
        try { HidMouseBridge.reset(); } catch (Throwable ignored) {}
        try { stopForeground(true); } catch (Throwable ignored) {}
        stopSelf();
    }

    @Override public void onCreate() {
        super.onCreate();
        try {
            NotificationManager nm = (NotificationManager)
                    getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                nm.createNotificationChannel(new NotificationChannel(
                        "hid", "Jarvis Laser HID",
                        NotificationManager.IMPORTANCE_LOW));
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, "hid")
                    : new Notification.Builder(this);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 23
                            ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent openApp = PendingIntent.getActivity(this, 1,
                    new Intent(this, RemotePageActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                    | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    piFlags);
            PendingIntent stop = PendingIntent.getService(this, 2,
                    new Intent(this, HidService.class)
                            .setAction(ACTION_STOP),
                    piFlags);
            Notification n = b.setContentTitle("Jarvis Remote")
                    .setContentText("Controle Bluetooth ativo \u2014 toque para abrir")
                    .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                    .setContentIntent(openApp)
                    .addAction(new Notification.Action.Builder(
                            android.R.drawable.ic_menu_close_clear_cancel,
                            "Desativar", stop).build())
                    .setOngoing(true)
                    .build();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(42, n, 0x10 /* connectedDevice */);
            } else {
                startForeground(42, n);
            }
        } catch (Throwable ignored) {}
        try {
            registerReceiver(bluetoothState, new IntentFilter(
                    BluetoothAdapter.ACTION_STATE_CHANGED));
            receiverOn = true;
        } catch (Throwable ignored) {}
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        "JarvisLaserHID:hid");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Throwable ignored) {}
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            shutdown();
            return START_NOT_STICKY;
        }
        // Bluetooth already off: do not stay resident.
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                shutdown();
                return START_NOT_STICKY;
            }
        } catch (Throwable ignored) {}
        // The service, not the Activity, owns the BluetoothHidDevice
        // proxy and registerApp call. Android can unregister a HID
        // app when its owner leaves the foreground; a foreground
        // service owner stays resident while the user points.
        try { HidMouseBridge.start(this, null); } catch (Throwable ignored) {}
        return START_NOT_STICKY; // nao ressuscita sem abrir/conectar
    }

    @Override public void onDestroy() {
        if (receiverOn) {
            try { unregisterReceiver(bluetoothState); } catch (Throwable ignored) {}
            receiverOn = false;
        }
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); }
        catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
