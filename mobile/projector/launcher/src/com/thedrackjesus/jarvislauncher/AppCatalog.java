package com.thedrackjesus.jarvislauncher;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Launchable apps (phone-style LAUNCHER and TV-style LEANBACK_LAUNCHER), deduped. */
final class AppCatalog {

    static final class AppEntry {
        final String label;
        final String packageName;
        final String activityName;
        final Drawable icon;
        final boolean leanback;

        AppEntry(String label, String packageName, String activityName, Drawable icon) {
            this(label, packageName, activityName, icon, false);
        }

        AppEntry(String label, String packageName, String activityName, Drawable icon,
                 boolean leanback) {
            this.label = label;
            this.packageName = packageName;
            this.activityName = activityName;
            this.icon = icon;
            this.leanback = leanback;
        }
    }

    private AppCatalog() {}

    static List<AppEntry> list(Context ctx) {
        return list(ctx, true);
    }

    static List<AppEntry> list(Context ctx, boolean loadIcons) {
        PackageManager pm = ctx.getPackageManager();
        Map<String, AppEntry> byPackage = new LinkedHashMap<>();
        // Leanback first: TV entries win when a package declares both a
        // phone and a TV activity (SimpleSSHD appeared twice in the grid).
        String[] categories = {Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER};
        for (String category : categories) {
            Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(category);
            List<ResolveInfo> resolved;
            try {
                resolved = pm.queryIntentActivities(intent, 0);
            } catch (Exception e) {
                resolved = Collections.emptyList();
            }
            for (ResolveInfo ri : resolved) {
                if (ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                if (pkg == null || pkg.equals(ctx.getPackageName())) continue;
                if (byPackage.containsKey(pkg)) continue;
                CharSequence label = ri.loadLabel(pm);
                Drawable icon = null;
                if (loadIcons) {
                    try {
                        icon = ri.loadIcon(pm);
                    } catch (Exception ignored) {
                    }
                }
                byPackage.put(pkg, new AppEntry(
                        label == null ? pkg : label.toString(), pkg, ri.activityInfo.name, icon,
                        Intent.CATEGORY_LEANBACK_LAUNCHER.equals(category)));
            }
        }
        // Fallback: enabled installed packages whose launch intent exists
        // even when the category query missed them on this firmware.
        try {
            for (PackageInfo pi : pm.getInstalledPackages(0)) {
                if (pi.packageName == null || pi.applicationInfo == null
                        || pi.packageName.equals(ctx.getPackageName())
                        || byPackage.containsKey(pi.packageName)
                        || !pi.applicationInfo.enabled) continue;
                Intent launch = pm.getLeanbackLaunchIntentForPackage(pi.packageName);
                boolean leanback = launch != null;
                if (launch == null) launch = pm.getLaunchIntentForPackage(pi.packageName);
                if (launch == null || launch.getComponent() == null) continue;
                ApplicationInfo ai = pi.applicationInfo;
                CharSequence label = pm.getApplicationLabel(ai);
                Drawable icon = null;
                if (loadIcons) {
                    try { icon = pm.getApplicationIcon(ai); } catch (Exception ignored) {}
                }
                byPackage.put(pi.packageName, new AppEntry(
                        label == null ? pi.packageName : label.toString(),
                        pi.packageName, launch.getComponent().getClassName(),
                        icon, leanback));
            }
        } catch (Exception ignored) {
        }
        List<AppEntry> apps = new ArrayList<>(byPackage.values());
        final Collator collator = Collator.getInstance(new Locale("pt", "BR"));
        Collections.sort(apps, new Comparator<AppEntry>() {
            @Override
            public int compare(AppEntry a, AppEntry b) {
                return collator.compare(a.label, b.label);
            }
        });
        return apps;
    }

    /** Cheap identity of the launchable set, to detect installs/restores. */
    static String signature(Context ctx) {
        StringBuilder sb = new StringBuilder();
        for (AppEntry app : list(ctx, false)) {
            sb.append(app.packageName).append('/').append(app.activityName)
                    .append('|').append(app.label).append('\n');
        }
        return sb.toString();
    }

    /** True only if the package is in the launchable list (the LAN allowlist). */
    static AppEntry findByPackage(Context ctx, String packageName) {
        if (packageName == null) return null;
        for (AppEntry app : list(ctx, false)) {
            if (app.packageName.equals(packageName)) return app;
        }
        return null;
    }

    /**
     * Build the launch intent the way Android itself would. The v1.1 bug was
     * forcing CATEGORY_LAUNCHER on an explicit component: TV apps such as
     * Media Center only declare LEANBACK_LAUNCHER, and startActivity from a
     * service context can also be background-blocked. Prefer the package
     * manager's own launch intent (leanback first for TV entries), then fall
     * back to an explicit component with the matching category.
     */
    static Intent launchIntent(Context ctx, AppEntry app) {
        PackageManager pm = ctx.getPackageManager();
        Intent intent = null;
        try {
            intent = app.leanback
                    ? pm.getLeanbackLaunchIntentForPackage(app.packageName)
                    : pm.getLaunchIntentForPackage(app.packageName);
        } catch (Exception ignored) {
        }
        if (intent == null) {
            try {
                intent = pm.getLaunchIntentForPackage(app.packageName);
            } catch (Exception ignored) {
            }
        }
        if (intent == null) {
            try {
                intent = pm.getLeanbackLaunchIntentForPackage(app.packageName);
            } catch (Exception ignored) {
            }
        }
        if (intent == null) {
            intent = new Intent(Intent.ACTION_MAIN)
                    .addCategory(app.leanback
                            ? Intent.CATEGORY_LEANBACK_LAUNCHER
                            : Intent.CATEGORY_LAUNCHER)
                    .setComponent(new ComponentName(app.packageName, app.activityName));
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return intent;
    }

    static boolean launch(Context ctx, AppEntry app) {
        try {
            ctx.startActivity(launchIntent(ctx, app));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static AppEntry findByLabelContains(Context ctx, String... needles) {
        for (AppEntry app : list(ctx, false)) {
            String hay = (app.label + " " + app.packageName).toLowerCase(Locale.ROOT);
            for (String needle : needles) {
                if (hay.contains(needle.toLowerCase(Locale.ROOT))) return app;
            }
        }
        return null;
    }
}
