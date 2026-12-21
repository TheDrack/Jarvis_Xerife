package com.thedrackjesus.jarvislauncher;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.hardware.display.DisplayManager;
import android.provider.Settings;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Honest projector-control map for the HY320.
 *
 * Android has no public API for optical zoom, focus motor, keystone,
 * projection mode or panel colour on this firmware. Those live, when they
 * exist, in manufacturer apps (HDMI/Keystone/chiptrip/cptp/DeviceTest).
 * Jarvis therefore: detects and opens those real apps, guides calibration
 * with its own pattern, stores presets, applies digital zoom/alignment to
 * the Jarvis interface itself, and controls Android brightness when the
 * user grants WRITE_SETTINGS. It never claims a hardware control the
 * firmware does not expose.
 */
final class ProjectorTools {
    private ProjectorTools() {}

    static final class ManufacturerApp {
        final String role;
        final String label;
        final String packageName;
        final boolean launchable;
        ManufacturerApp(String role, String label, String pkg, boolean launchable) {
            this.role = role; this.label = label; this.packageName = pkg;
            this.launchable = launchable;
        }
    }

    private static String roleFor(String hay) {
        if (hay.contains("keystone") || hay.contains("trapez")) return "keystone";
        if (hay.contains("hdmi")) return "hdmi";
        if (hay.contains("chiptrip.settings")) return "manufacturer_settings";
        if (hay.contains("cptp") || hay.contains("factory")) return "factory";
        if (hay.contains("devicetest")) return "device_test";
        if (hay.contains("projector") || hay.contains("projetor")
                || hay.contains("focus") || hay.contains("foco")) return "projector";
        if (hay.contains("chiptrip")) return "manufacturer";
        return null;
    }

    static List<ManufacturerApp> manufacturerApps(Context ctx) {
        List<ManufacturerApp> out = new ArrayList<>();
        try {
            for (PackageInfo pi : ctx.getPackageManager().getInstalledPackages(0)) {
                ApplicationInfo ai = pi.applicationInfo;
                String label = ai == null ? pi.packageName : String.valueOf(
                        ctx.getPackageManager().getApplicationLabel(ai));
                String hay = (label + " " + pi.packageName).toLowerCase(Locale.ROOT);
                String role = roleFor(hay);
                if (role == null) continue;
                boolean launchable = AppCatalog.findByPackage(ctx, pi.packageName) != null;
                out.add(new ManufacturerApp(role, label, pi.packageName, launchable));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static boolean hasRole(Context ctx, String role) {
        for (ManufacturerApp app : manufacturerApps(ctx)) {
            if (role.equals(app.role)) return true;
        }
        return false;
    }

    static String sensorSummary(Context ctx) {
        try {
            SensorManager sm = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
            if (sm == null) return "sensores indisponíveis";
            StringBuilder sb = new StringBuilder();
            int[] types = {Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GRAVITY,
                    Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_LIGHT,
                    Sensor.TYPE_PROXIMITY, Sensor.TYPE_GYROSCOPE};
            String[] names = {"acelerômetro/gsensor", "gravidade", "rotação",
                    "luz", "proximidade", "giroscópio"};
            for (int i = 0; i < types.length; i++) {
                Sensor s = sm.getDefaultSensor(types[i]);
                if (sb.length() > 0) sb.append(" • ");
                sb.append(names[i]).append(": ").append(s == null ? "não" : "sim");
            }
            return sb.toString();
        } catch (Exception e) {
            return "sensores não legíveis: " + e.getClass().getSimpleName();
        }
    }

    static String displaySummary(Context ctx) {
        try {
            DisplayManager dm = (DisplayManager)
                    ctx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) return "display indisponível";
            StringBuilder sb = new StringBuilder();
            for (Display d : dm.getDisplays()) {
                if (sb.length() > 0) sb.append(" • ");
                sb.append(d.getName()).append(" ").append(d.getMode().getPhysicalWidth())
                        .append("x").append(d.getMode().getPhysicalHeight())
                        .append("@").append(Math.round(d.getMode().getRefreshRate()))
                        .append("Hz");
            }
            Object hdmi = ctx.getSystemService("hdmi_control");
            sb.append(" • serviço HDMI-CEC: ").append(hdmi == null ? "não exposto" : "presente");
            return sb.toString();
        } catch (Exception e) {
            return "display não legível: " + e.getClass().getSimpleName();
        }
    }

    static int systemBrightness(Context ctx) {
        try {
            return Settings.System.getInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, -1);
        } catch (Exception e) {
            return -1;
        }
    }

    static boolean canWriteSettings(Context ctx) {
        try {
            return Settings.System.canWrite(ctx);
        } catch (Exception e) {
            return false;
        }
    }

    static int systemBrightnessMode(Context ctx) {
        try {
            return Settings.System.getInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE, 0);
        } catch (Exception e) {
            return 0;
        }
    }

    static int screenOffTimeout(Context ctx) {
        try {
            return Settings.System.getInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_OFF_TIMEOUT, 600000);
        } catch (Exception e) {
            return 600000;
        }
    }

    /**
     * Raw brightness write allowing 0 (blank standby, v4.21).
     * setSystemBrightness clamps to 1..255 for presets; standby
     * needs the floor. Returns true only when Android accepted.
     */
    static boolean setRawBrightness(Context ctx, int value) {
        if (!canWriteSettings(ctx)) return false;
        try {
            Settings.System.putInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            return Settings.System.putInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS,
                    Math.max(0, Math.min(255, value)));
        } catch (Exception e) {
            return false;
        }
    }

    static boolean setBrightnessMode(Context ctx, int mode) {
        if (!canWriteSettings(ctx)) return false;
        try {
            return Settings.System.putInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE, mode);
        } catch (Exception e) {
            return false;
        }
    }

    static boolean setScreenOffTimeout(Context ctx, int millis) {
        if (!canWriteSettings(ctx)) return false;
        try {
            return Settings.System.putInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_OFF_TIMEOUT, millis);
        } catch (Exception e) {
            return false;
        }
    }

    /** Returns true only when Android accepted the brightness write. */
    static boolean setSystemBrightness(Context ctx, int value) {
        if (!canWriteSettings(ctx)) return false;
        try {
            Settings.System.putInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            return Settings.System.putInt(ctx.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS,
                    Math.max(1, Math.min(255, value)));
        } catch (Exception e) {
            return false;
        }
    }

    static JSONObject statusJson(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        o.put("preset", State.projectorPreset(ctx));
        o.put("digital_zoom", State.projectorZoom(ctx));
        o.put("offset_x", State.projectorOffsetX(ctx));
        o.put("offset_y", State.projectorOffsetY(ctx));
        o.put("brightness_preset", State.projectorBrightness(ctx));
        o.put("system_brightness", systemBrightness(ctx));
        o.put("can_write_settings", canWriteSettings(ctx));
        o.put("sensors", sensorSummary(ctx));
        o.put("displays", displaySummary(ctx));
        JSONArray apps = new JSONArray();
        for (ManufacturerApp app : manufacturerApps(ctx)) {
            JSONObject a = new JSONObject();
            a.put("role", app.role);
            a.put("label", app.label);
            a.put("package", app.packageName);
            a.put("launchable", app.launchable);
            apps.put(a);
        }
        o.put("manufacturer_apps", apps);
        o.put("hardware_controls_api", "none_public_android");
        o.put("keystone_route", hasRole(ctx, "keystone")
                ? "manufacturer_app" : "not_exposed_detected");
        o.put("hdmi_route", hasRole(ctx, "hdmi")
                ? "manufacturer_app" : "not_exposed_detected");
        return o;
    }
}
