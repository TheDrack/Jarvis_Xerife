package com.thedrackjesus.jarvislauncher;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

/**
 * Keeps the LAN agent alive while another app (e.g. YouTube) is in front.
 *
 * v4.17 hardening, after repeated losses of access with another app in
 * front and after silent self-updates:
 * - exact-alarm watchdog every 2 minutes (the old inexact 15-minute
 *   setAndAllowWhileIdle alarm could be deferred indefinitely by the
 *   firmware and never resurrected anything);
 * - persisted JobScheduler jobs as an independent resurrection path
 *   (jobs survive process death and package replacement);
 * - relaunch scheduled from onDestroy/onTaskRemoved, not only boot;
 * - Wi-Fi lock so the LAN stays reachable while another app plays;
 * - every start/wake/death logged synchronously (State.log commits),
 *   so the next failure is diagnosable instead of guesswork.
 * Nothing here brings the Jarvis UI to the front: recovering the agent
 * must never interrupt what the user is watching.
 */
public class LauncherService extends Service {
    private static final String CHANNEL_ID = "jarvis_launcher_agent";
    static final long WATCHDOG_MS = 2 * 60 * 1000L;
    private LanServer server;
    private Notification notification;
    // Static so a service-instance death during standby does not
    // release the Wi-Fi lock while the process is still alive.
    private static WifiManager.WifiLock wifiLock;

    static void start(Context ctx) {
        start(ctx, "unspecified");
    }

    static void start(Context ctx, String reason) {
        Intent intent = new Intent(ctx, LauncherService.class)
                .putExtra("reason", reason);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent);
            } else {
                ctx.startService(intent);
            }
        } catch (Exception e) {
            State.log(ctx, "service start refused reason=" + reason + " "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            // A refused start is exactly when the independent paths
            // matter: arm them even though this attempt failed.
            scheduleRelaunch(ctx, 30 * 1000L, 13, "start-refused");
            scheduleJobs(ctx);
        }
    }

    /**
     * One-shot exact wake-up that relights this service through
     * WatchdogReceiver. Exact alarms are not batched/deferred like the
     * old inexact ones; on this plugged-in projector the cost is nil.
     * Distinct request codes keep retries independent (PendingIntent
     * identity ignores extras, so the code is the identity).
     */
    static void scheduleRelaunch(Context ctx, long delayMs, int code,
            String reason) {
        try {
            AlarmManager alarms = (AlarmManager)
                    ctx.getSystemService(Context.ALARM_SERVICE);
            if (alarms == null) return;
            Intent intent = new Intent(ctx, WatchdogReceiver.class)
                    .setAction(WatchdogReceiver.ACTION)
                    .putExtra("reason", reason);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pending = PendingIntent.getBroadcast(
                    ctx, code, intent, flags);
            long at = SystemClock.elapsedRealtime() + delayMs;
            String method;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarms.setExactAndAllowWhileIdle(
                            AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending);
                    method = "exact";
                } else {
                    alarms.setExact(
                            AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending);
                    method = "exact";
                }
            } catch (Exception exactRefused) {
                alarms.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pending);
                method = "inexact-fallback";
            }
            State.log(ctx, "relaunch scheduled +" + (delayMs / 1000)
                    + "s reason=" + reason + " method=" + method);
        } catch (Exception e) {
            State.log(ctx, "relaunch schedule failed "
                    + e.getClass().getSimpleName());
        }
    }

    /**
     * Independent resurrection via JobScheduler: persisted jobs survive
     * process death, reboot and package replacement, unlike alarms
     * armed before a self-update commit (which this firmware appears
     * to drop). Only schedule when absent, so frequent service starts
     * do not keep pushing the job into the future.
     */
    static void scheduleJobs(Context ctx) {
        try {
            JobScheduler jobs = (JobScheduler)
                    ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (jobs == null) return;
            ComponentName component = new ComponentName(
                    ctx, KeepAliveJobService.class);
            if (jobs.getPendingJob(KeepAliveJobService.JOB_PERIODIC) == null) {
                JobInfo periodic = new JobInfo.Builder(
                        KeepAliveJobService.JOB_PERIODIC, component)
                        .setPeriodic(15 * 60 * 1000L, 5 * 60 * 1000L)
                        .setPersisted(true)
                        .build();
                jobs.schedule(periodic);
                State.log(ctx, "keepalive job periodic scheduled");
            }
            if (jobs.getPendingJob(KeepAliveJobService.JOB_ONESHOT) == null) {
                JobInfo oneshot = new JobInfo.Builder(
                        KeepAliveJobService.JOB_ONESHOT, component)
                        .setMinimumLatency(60 * 1000L)
                        .setOverrideDeadline(4 * 60 * 1000L)
                        .setPersisted(true)
                        .build();
                jobs.schedule(oneshot);
                State.log(ctx, "keepalive job oneshot scheduled");
            }
        } catch (Exception e) {
            State.log(ctx, "keepalive job schedule failed "
                    + e.getClass().getSimpleName());
        }
    }

    /** Arm every resurrection path; called on start, wake and death. */
    static void armKeepAlive(Context ctx, String reason) {
        scheduleRelaunch(ctx, WATCHDOG_MS, 7, "watchdog-" + reason);
        scheduleJobs(ctx);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        State.log(this, "service onCreate battery_whitelisted="
                + batteryWhitelisted());
        NotificationManager nm = (NotificationManager)
                getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Jarvis Launcher",
                    NotificationManager.IMPORTANCE_DEFAULT);
            channel.setShowBadge(false);
            nm.createNotificationChannel(channel);
        }
        notification = buildNotification();
        goForeground();
        acquireWifiLock();
        if (server == null) server = new LanServer(this);
        server.start();
        // Helper watchdog must not depend on the LAN server alone:
        // post-reboot/update, buttons come back even if bind fails.
        InputHelperBootstrap.ensureWatching(this);
        AdSkipper.start(this);
        OverlayHud.showHandle(this);
        armKeepAlive(this, "create");
        PowerControl.restoreOnServiceStart(this, "create");
    }

    private boolean batteryWhitelisted() {
        try {
            PowerManager pm = (PowerManager)
                    getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(
                    getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    private void goForeground() {
        if (notification == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(1, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                                | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(1, notification);
            }
        } catch (Exception e) {
            State.log(this, "startForeground failed "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
            try {
                startForeground(1, notification);
            } catch (Exception ignored) {
            }
        }
    }

    private void acquireWifiLock() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                PowerControl.setWifiLockHeld(true);
                return;
            }
            WifiManager wifi = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) return;
            int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL;
            wifiLock = wifi.createWifiLock(mode, "jarvis-lan-agent");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
            PowerControl.setWifiLockHeld(wifiLock.isHeld());
        } catch (Exception e) {
            PowerControl.setWifiLockHeld(false);
            State.log(this, "wifi lock failed "
                    + e.getClass().getSimpleName());
        }
    }

    static final String ACTION_AGENT_PAUSE =
            "com.thedrackjesus.jarvislauncher.AGENT_PAUSE";
    static final String ACTION_AGENT_RESUME =
            "com.thedrackjesus.jarvislauncher.AGENT_RESUME";

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pending = PendingIntent.getActivity(
                this, 0, open, flags);
        boolean paused = State.agentPaused(this);
        Intent toggle = new Intent(this, LauncherService.class)
                .setAction(paused ? ACTION_AGENT_RESUME : ACTION_AGENT_PAUSE);
        PendingIntent togglePending = PendingIntent.getService(
                this, 5, toggle, flags);
        Notification.Builder builder =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? new Notification.Builder(this, CHANNEL_ID)
                        : new Notification.Builder(this);
        return builder
                .setContentTitle("Jarvis Launcher")
                .setContentText(paused
                        ? "Agente pausado pelo dono — nada age"
                        : "Agente LAN ativo na porta " + LanServer.PORT)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(pending)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        null, paused ? "Retomar" : "Parar agente",
                        togglePending).build())
                .build();
    }

    private void refreshNotification() {
        notification = buildNotification();
        NotificationManager nm = (NotificationManager)
                getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(1, notification);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_AGENT_PAUSE.equals(intent.getAction())) {
            State.setAgentPaused(this, true);
            CaptureManager.stop();
            VoiceSpeaker.stop(this);
            JarvisAccessibilityService.stopAutomation(this);
            State.log(this, "agent_pause by_notification");
            refreshNotification();
            return START_STICKY;
        }
        if (intent != null && ACTION_AGENT_RESUME.equals(intent.getAction())) {
            State.setAgentPaused(this, false);
            State.setA11yPaused(this, false);
            State.log(this, "agent_resume by_notification");
            refreshNotification();
            return START_STICKY;
        }
        String reason = intent == null ? "sticky-restart"
                : intent.getStringExtra("reason");
        State.log(this, "service onStartCommand reason=" + reason
                + " flags=" + flags + " startId=" + startId);
        goForeground();
        acquireWifiLock();
        if (server == null) server = new LanServer(this);
        server.start();
        InputHelperBootstrap.ensureWatching(this);
        OverlayHud.showHandle(this);
        armKeepAlive(this, "start");
        PowerControl.restoreOnServiceStart(this, "start");
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        State.log(this, "service onTaskRemoved");
        scheduleRelaunch(this, 5 * 1000L, 12, "task-removed");
        armKeepAlive(this, "task-removed");
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onTrimMemory(int level) {
        State.log(this, "service onTrimMemory level=" + level);
        super.onTrimMemory(level);
    }

    @Override
    public void onDestroy() {
        State.log(this, "service onDestroy");
        // Death must arm its own resurrection; the old code only
        // stopped the server and waited for Home.
        scheduleRelaunch(this, 5 * 1000L, 12, "destroyed");
        scheduleJobs(this);
        if (server != null) server.stop();
        if (PowerControl.isStandbyState(State.powerState(this))) {
            // Standby rollback path depends on LAN reachability:
            // keep the Wi-Fi lock held across this service instance
            // death; the watchdog/job restart reacquires the rest.
            State.log(this, "service onDestroy keeping wifi lock "
                    + "for standby");
        } else if (wifiLock != null && wifiLock.isHeld()) {
            try { wifiLock.release(); } catch (Exception ignored) {}
            PowerControl.setWifiLockHeld(false);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
