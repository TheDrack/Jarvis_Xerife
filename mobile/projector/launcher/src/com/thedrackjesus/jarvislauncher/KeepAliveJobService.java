package com.thedrackjesus.jarvislauncher;

import android.app.job.JobParameters;
import android.app.job.JobService;

/**
 * JobScheduler resurrection path for the LAN agent. Persisted jobs
 * survive process death, reboot and package replacement, which makes
 * them the backup when alarms armed before a self-update are dropped
 * by the firmware. The job only relights the foreground service and
 * re-arms the watchdog chain; it never opens any screen, so it cannot
 * interrupt an app in front (e.g. YouTube).
 */
public class KeepAliveJobService extends JobService {
    static final int JOB_PERIODIC = 1701;
    static final int JOB_ONESHOT = 1702;

    @Override
    public boolean onStartJob(JobParameters params) {
        State.log(this, "keepalive job run id=" + params.getJobId());
        LauncherService.start(this, "job-" + params.getJobId());
        InputHelperBootstrap.ensureWatching(this);
        LauncherService.armKeepAlive(this, "job");
        // A cada rodada (~15 min) confere atualização do Launcher e
        // do pack de comandos, sem esperar toque do dono.
        LauncherUpdater.checkAsync(this, true, null);
        CommandPackUpdater.checkAsync(this);
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        State.log(this, "keepalive job stopped id=" + params.getJobId());
        return true;
    }
}
