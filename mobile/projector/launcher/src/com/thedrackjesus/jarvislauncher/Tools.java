package com.thedrackjesus.jarvislauncher;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.app.AppOpsManager;
import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.content.pm.PackageInstaller;
import android.app.usage.StorageStats;
import android.app.usage.StorageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.os.storage.StorageManager;
import android.provider.Settings;

import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.UUID;

/**
 * Official Android flows only: install, uninstall, app info and special
 * permissions always go through the system screens where the user confirms.
 * Nothing here bypasses Android confirmation, and nothing needs root or
 * accessibility.
 */
final class Tools {
    private Tools() {}

    static boolean canInstall(Context ctx) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || ctx.getPackageManager().canRequestPackageInstalls();
    }

    static boolean canOverlay(Context ctx) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || Settings.canDrawOverlays(ctx);
    }

    static boolean hasUsageAccess(Context ctx) {
        try {
            AppOpsManager ops = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
            int mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(), ctx.getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            return false;
        }
    }

    static Intent installPermissionIntent(Context ctx) {
        return new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + ctx.getPackageName()))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    static Intent overlayPermissionIntent(Context ctx) {
        return new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + ctx.getPackageName()))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    static Intent usageAccessIntent() {
        return new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    /**
     * Official uninstaller; Android shows the confirmation dialog. No
     * NEW_TASK on purpose: this is started from the visible Jarvis
     * Activity, so finishing/cancelling returns to Jarvis instead of
     * dropping the user into the previous task (the factory launcher on
     * this firmware).
     */
    static Intent uninstallIntent(String pkg) {
        return new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg));
    }

    static Intent appInfoIntent(String pkg) {
        return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + pkg));
    }

    /**
     * Install an APK through the official package installer. The file is
     * served by our own read-only provider with a per-intent URI grant, so
     * no file:// exposure and no broad storage permission. Android still
     * requires the install-unknown-apps permission for Jarvis plus the
     * user's tap on Install.
     */
    static Intent installIntent(Context ctx, File apk) {
        Uri uri = ApkProvider.uriFor(ctx, apk);
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        // Same-task launch from the visible Jarvis Activity (see
        // uninstallIntent): return lands back in Jarvis, not the factory UI.
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return intent;
    }

    static boolean isApk(File f) {
        return f != null && f.isFile()
                && f.getName().toLowerCase(Locale.ROOT).endsWith(".apk");
    }

    /** MIME by extension for the internal file manager open action. */
    static String mimeFor(File f) {
        String name = f == null ? "" : f.getName().toLowerCase(Locale.ROOT);
        if (name.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (name.endsWith(".mp4") || name.endsWith(".m4v")) return "video/mp4";
        if (name.endsWith(".mkv")) return "video/x-matroska";
        if (name.endsWith(".avi")) return "video/x-msvideo";
        if (name.endsWith(".mov")) return "video/quicktime";
        if (name.endsWith(".webm")) return "video/webm";
        if (name.endsWith(".mp3")) return "audio/mpeg";
        if (name.endsWith(".wav")) return "audio/wav";
        if (name.endsWith(".ogg")) return "audio/ogg";
        if (name.endsWith(".flac")) return "audio/flac";
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) return "image/jpeg";
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".gif")) return "image/gif";
        if (name.endsWith(".webp")) return "image/webp";
        if (name.endsWith(".pdf")) return "application/pdf";
        if (name.endsWith(".txt") || name.endsWith(".log")
                || name.endsWith(".md")) return "text/plain";
        if (name.endsWith(".json")) return "application/json";
        if (name.endsWith(".zip")) return "application/zip";
        return "*/*";
    }

    static boolean isViewable(File f) {
        return f != null && f.isFile() && !"*/*".equals(mimeFor(f));
    }

    /** Human size: real total with usage access, otherwise APK size only. */
    static String appSizeLabel(Context ctx, String pkg) {
        long apk = apkBytes(ctx, pkg);
        long total = totalBytes(ctx, pkg);
        if (total > 0) return human(total) + " no total";
        if (apk > 0) return "APK " + human(apk) + " (total exige Acesso de uso)";
        return "tamanho indisponível";
    }

    static long apkBytes(Context ctx, String pkg) {
        try {
            ApplicationInfo info = ctx.getPackageManager().getApplicationInfo(pkg, 0);
            long sum = 0;
            if (info.sourceDir != null) sum += new File(info.sourceDir).length();
            if (info.splitSourceDirs != null) {
                for (String split : info.splitSourceDirs) sum += new File(split).length();
            }
            return sum;
        } catch (Exception e) {
            return 0;
        }
    }

    static long totalBytes(Context ctx, String pkg) {
        if (!hasUsageAccess(ctx)) return 0;
        try {
            PackageManager pm = ctx.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            StorageStatsManager stats = (StorageStatsManager)
                    ctx.getSystemService(Context.STORAGE_STATS_SERVICE);
            StorageStats s = stats.queryStatsForUid(
                    StorageManager.UUID_DEFAULT, info.uid);
            return s.getAppBytes() + s.getDataBytes() + s.getCacheBytes();
        } catch (Exception e) {
            return 0;
        }
    }

    static String human(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return (bytes / 1024) + " KB";
        if (bytes < 1024L * 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
        }
        return String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0);
    }

    static DevicePolicyManager dpm(Context ctx) {
        return (DevicePolicyManager) ctx.getSystemService(
                Context.DEVICE_POLICY_SERVICE);
    }

    static boolean isDeviceOwner(Context ctx) {
        try {
            DevicePolicyManager d = dpm(ctx);
            return d != null && d.isDeviceOwnerApp(ctx.getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    static boolean isDeviceAdmin(Context ctx) {
        try {
            DevicePolicyManager d = dpm(ctx);
            return d != null && d.isAdminActive(
                    JarvisDeviceAdmin.component(ctx));
        } catch (Exception e) {
            return false;
        }
    }

    /** True while the display is on/interactive; false when asleep. */
    static boolean isInteractive(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(
                    Context.POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Standby (v4.21 blank): PowerControl blanks the picture with a
     * black overlay + brightness 0, Android/network awake, no
     * lockNow (which desynchronised the ChipTrip lamp MCU).
     */
    static String standby(Context ctx) {
        return PowerControl.standby(ctx, "local");
    }

    /** Wake/rollback for standby; no-op success when already awake. */
    static String wake(Context ctx) {
        return PowerControl.wake(ctx, "local");
    }

    /**
     * Visible account types only; account names never leave the device.
     * An empty result is NOT evidence that the device has no accounts:
     * without the runtime GET_ACCOUNTS grant, and without authenticator
     * visibility for each account type, Android simply hides them from
     * this app. On the HY320 the v4.3 status reported account_count=0
     * while two accounts existed, so the total is always unknown here.
     */
    static java.util.List<String> accountTypes(Context ctx) {
        java.util.List<String> types = new java.util.ArrayList<>();
        for (Account a : visibleAccounts(ctx)) {
            if (a != null && a.type != null
                    && !types.contains(a.type)) types.add(a.type);
        }
        return types;
    }

    private static Account[] visibleAccounts(Context ctx) {
        try {
            AccountManager am = AccountManager.get(ctx);
            Account[] accounts = am == null ? null : am.getAccounts();
            return accounts == null ? new Account[0] : accounts;
        } catch (Exception ignored) {
            return new Account[0];
        }
    }

    /** Accounts this app can see; a lower bound, never the device total. */
    static int visibleAccountCount(Context ctx) {
        return visibleAccounts(ctx).length;
    }

    /**
     * Why the device account total is unknown to Jarvis:
     * unknown_no_permission (runtime grant missing) or
     * unknown_no_visibility (grant present but authenticators may still
     * hide accounts), or visible_types_only when some types are visible.
     */
    static String accountVisibility(Context ctx) {
        boolean granted = ctx.checkSelfPermission(
                android.Manifest.permission.GET_ACCOUNTS)
                == PackageManager.PERMISSION_GRANTED;
        if (!granted) return "unknown_no_permission";
        return visibleAccountCount(ctx) > 0
                ? "visible_types_only" : "unknown_no_visibility";
    }

    /** Total accounts on the device: unknown (-1) from an ordinary app. */
    static int accountCount(Context ctx) {
        return -1;
    }

    /**
     * PackageInstaller session install, used for every Jarvis self-update.
     * Decision B (17/12/2026): accounts stay on the projector, no Device
     * Owner retry, so as a common app Android returns
     * STATUS_PENDING_USER_ACTION and InstallResultReceiver opens the
     * official confirmation from the visible Jarvis Activity when
     * possible — one user tap, same task, return to Jarvis. If a future
     * decision ever makes Jarvis device owner, the same session commits
     * silently. Returns session id, or -1 so callers can fall back to
     * the ACTION_VIEW installer intent.
     */
    static int sessionInstall(Context ctx, File apk) {
        java.util.List<File> one = new java.util.ArrayList<File>();
        one.add(apk);
        return sessionInstallFiles(ctx, one, ctx.getPackageName());
    }

    /**
     * Rollback do Launcher (31/12/2026): sessao com flag de
     * downgrade (INSTALL_ALLOW_DOWNGRADE, sem API publica — campo
     * oculto via reflexao, melhor esforco). Como Device Owner o
     * Android aceita voltar de versionCode; sem isso ele recusa e
     * o resultado declara o erro exato (a volta entao e pela rota
     * de dono, pm install -d). Nunca finge que voltou.
     */
    static int sessionInstallDowngrade(Context ctx, File apk) {
        java.util.List<File> one = new java.util.ArrayList<File>();
        one.add(apk);
        return sessionInstallFiles(ctx, one, ctx.getPackageName(), true);
    }

    /**
     * Multi-APK (base + splits) PackageInstaller session, used to restore
     * backed-up apps over the LAN. As Device Owner the commit is silent;
     * as a common app Android asks the official confirmation. The caller
     * verifies hashes before committing.
     */
    static int sessionInstallFiles(Context ctx, java.util.List<File> apks,
            String packageName) {
        return sessionInstallFiles(ctx, apks, packageName, false);
    }

    static int sessionInstallFiles(Context ctx, java.util.List<File> apks,
            String packageName, boolean allowDowngrade) {
        PackageInstaller installer =
                ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.Session session = null;
        try {
            long total = 0;
            for (File apk : apks) total += apk.length();
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(
                            PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            if (packageName != null && !packageName.isEmpty()) {
                params.setAppPackageName(packageName);
            }
            params.setSize(total);
            if (allowDowngrade) {
                // INSTALL_ALLOW_DOWNGRADE = 0x00000080 (oculto).
                try {
                    java.lang.reflect.Field flags = params.getClass()
                            .getDeclaredField("mInstallFlags");
                    flags.setAccessible(true);
                    flags.setInt(params, flags.getInt(params) | 0x80);
                } catch (Exception e) {
                    State.log(ctx, "downgrade flag indisponivel "
                            + e.getClass().getSimpleName());
                }
            }
            int sessionId = installer.createSession(params);
            session = installer.openSession(sessionId);
            int index = 0;
            for (File apk : apks) {
                OutputStream out = session.openWrite(
                        "part" + (index++) + ".apk", 0, apk.length());
                FileInputStream in = new FileInputStream(apk);
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                in.close();
                session.fsync(out);
                out.close();
            }
            if (ctx.getPackageName().equals(packageName)) {
                // Self-update: arm relaunch alarms BEFORE committing, so
                // attempts exist even if MY_PACKAGE_REPLACED never lands
                // (v4.12 stayed down ~11 min after a silent update).
                LauncherService.scheduleRelaunch(ctx, 30 * 1000L, 10,
                        "self-update");
                LauncherService.scheduleRelaunch(ctx, 90 * 1000L, 11,
                        "self-update");
                LauncherService.scheduleRelaunch(ctx, 240 * 1000L, 15,
                        "self-update");
                // Persisted jobs survive package replacement even if
                // the firmware drops pre-commit alarms.
                LauncherService.scheduleJobs(ctx);
            }
            Intent result = new Intent(InstallResultReceiver.ACTION);
            result.setPackage(ctx.getPackageName());
            PendingIntent pending = PendingIntent.getBroadcast(ctx,
                    sessionId, result, PendingIntent.FLAG_UPDATE_CURRENT);
            session.commit(pending.getIntentSender());
            State.log(ctx, "install session committed id=" + sessionId
                    + " device_owner=" + isDeviceOwner(ctx));
            return sessionId;
        } catch (Exception e) {
            State.log(ctx, "install session failed "
                    + e.getClass().getSimpleName());
            if (session != null) {
                try { session.abandon(); } catch (Exception ignored) {}
            }
            return -1;
        } finally {
            if (session != null) {
                try { session.close(); } catch (Exception ignored) {}
            }
        }
    }

    static boolean isPrivateLanHost(String host) {
        if (host == null) return false;
        String[] p = host.split("\\.");
        if (p.length != 4) return false;
        try {
            int a = Integer.parseInt(p[0]);
            int b = Integer.parseInt(p[1]);
            return a == 10 || (a == 172 && b >= 16 && b <= 31)
                    || (a == 192 && b == 168) || a == 127;
        } catch (Exception e) {
            return false;
        }
    }

    static String sha256(File file) throws Exception {
        java.security.MessageDigest digest =
                java.security.MessageDigest.getInstance("SHA-256");
        java.io.FileInputStream in = new java.io.FileInputStream(file);
        try {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) digest.update(buf, 0, n);
        } finally {
            in.close();
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : digest.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    static UUID unused() {
        return null;
    }
}
