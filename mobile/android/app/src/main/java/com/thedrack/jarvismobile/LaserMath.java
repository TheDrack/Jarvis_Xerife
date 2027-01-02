// Portado do Jarvis Remote (mesma matematica pura de mira do laser,
// sem Android): pose base + yaw/pitch -> alvo normalizado na tela.
// O Mobile usa a mesma conta; nada de mira nova inventada aqui.
package com.thedrack.jarvismobile;

import java.util.List;

/**
 * Pure pointer math shared by the Bluetooth HID companion and its JVM
 * tests. No Android imports on purpose.
 *
 * Orientation quaternions use Android's rotation-vector convention:
 * [x, y, z, w], rotating device coordinates into world coordinates
 * (world z is up). This mirrors the v4.25 web laser: keep the full
 * calibration orientation, read the world-frame relative rotation
 * vector, take z as pure yaw and the component along the calibration
 * right axis as pure pitch. Roll about the pointing axis moves
 * neither, so yawing left cannot sink the cursor.
 */
final class LaserMath {
    private LaserMath() {}

    static final class Quat {
        final double x, y, z, w;
        Quat(double x, double y, double z, double w) {
            double n = Math.sqrt(x*x + y*y + z*z + w*w);
            if (n < 1e-12) { this.x = 0; this.y = 0; this.z = 0; this.w = 1; }
            else { this.x = x/n; this.y = y/n; this.z = z/n; this.w = w/n; }
        }
        Quat mul(Quat q) {
            return new Quat(
                    w*q.x + x*q.w + y*q.z - z*q.y,
                    w*q.y - x*q.z + y*q.w + z*q.x,
                    w*q.z + x*q.y - y*q.x + z*q.w,
                    w*q.w - x*q.x - y*q.y - z*q.z);
        }
        Quat conj() { return new Quat(-x, -y, -z, w); }
        double dot(Quat q) { return x*q.x + y*q.y + z*q.z + w*q.w; }
        /** Rotate a device-frame vector into the world frame. */
        double[] rotate(double vx, double vy, double vz) {
            Quat p = new Quat(vx, vy, vz, 0);
            Quat r = mul(p).mul(conj());
            return new double[]{r.x, r.y, r.z};
        }
        static Quat axisAngle(double ax, double ay, double az, double deg) {
            double n = Math.sqrt(ax*ax + ay*ay + az*az);
            double half = Math.toRadians(deg) / 2.0;
            double s = Math.sin(half) / n;
            return new Quat(ax*s, ay*s, az*s, Math.cos(half));
        }
    }

    /** Calibration state: full orientation + its world-frame right axis. */
    static final class Calibration {
        final Quat q0;
        final double rightX, rightY, rightZ;
        Calibration(Quat q0) {
            this.q0 = q0;
            // Mirror v4.25 exactly: the calibration right axis is
            // projected onto the horizontal plane and normalized.
            // Using the full 3D axis would let pure yaw (rotation
            // vector along world z) leak into pitch through rightZ.
            double[] right = q0.rotate(1, 0, 0);
            double n = Math.hypot(right[0], right[1]);
            if (n < 1e-9) { rightX = 1; rightY = 0; rightZ = 0; }
            else {
                rightX = right[0]/n; rightY = right[1]/n; rightZ = 0;
            }
        }
        /** Medoid of calibration samples, resistant to one bad sample. */
        static Calibration fromSamples(List<Quat> samples) {
            Quat best = samples.get(0);
            double bestCost = Double.POSITIVE_INFINITY;
            for (Quat cand : samples) {
                double cost = 0;
                for (Quat other : samples) {
                    cost += 1.0 - Math.min(1.0, Math.abs(cand.dot(other)));
                }
                if (cost < bestCost) { bestCost = cost; best = cand; }
            }
            return new Calibration(best);
        }
    }

    /**
     * Yaw/pitch in degrees relative to calibration.
     * Returns {yawDeg, pitchDeg} where positive yaw means "pointed
     * right" and positive pitch means "pointed down", matching screen
     * x/y growth. Yaw left is negative and does not leak into pitch.
     */
    static double[] yawPitch(Calibration cal, Quat q) {
        Quat r = q.mul(cal.q0.conj());
        double x = r.x, y = r.y, z = r.z, w = r.w;
        if (w < 0) { x = -x; y = -y; z = -z; w = -w; }
        double s = Math.sqrt(x*x + y*y + z*z);
        if (s < 1e-12) return new double[]{0, 0};
        double ang = Math.toDegrees(2.0 * Math.atan2(s, w));
        double wx = x/s*ang, wy = y/s*ang, wz = z/s*ang;
        double yaw = -wz;
        double pitch = -(wx*cal.rightX + wy*cal.rightY + wz*cal.rightZ);
        return new double[]{yaw, pitch};
    }

    /** Mean angular spread (deg) of calibration samples around the
     *  medoid; high spread means the hand moved during calibration. */
    static double calibrationSpreadDeg(List<Quat> samples) {
        if (samples == null || samples.size() < 2) return 0;
        Calibration cal = Calibration.fromSamples(samples);
        double sum = 0;
        for (Quat q : samples) {
            double[] yp = yawPitch(cal, q);
            sum += Math.hypot(yp[0], yp[1]);
        }
        return sum / samples.size();
    }

    static double dead(double v) {
        double dz = 0.35;
        return v - dz * Math.tanh(v / dz);
    }

    /** Radial soft dead-zone: still hand stays put, diagonal moves
     *  are not flattened axis-by-axis. Returns {x, y} degrees. */
    static double[] dead2d(double x, double y) {
        return dead2d(x, y, 0.35, 0.35);
    }

    /** Elliptical soft dead-zone. The laser uses a smaller yaw
     *  dead-zone than pitch: turning the wrist sideways produces a
     *  smaller useful excursion than nodding it, so the old equal
     *  0.35-degree zone ate proportionally more horizontal motion. */
    static double[] dead2d(double x, double y, double dzX, double dzY) {
        double r = Math.hypot(x / dzX, y / dzY);
        if (r < 1e-9) return new double[]{0, 0};
        double scale = 1.0 - Math.tanh(r) / r;
        return new double[]{x * scale, y * scale};
    }

    /** Degrees -> normalized offset from center, same curve as web. */
    static double curve(double deg, double sensDeg) {
        double n = Math.max(-1, Math.min(1, deg / sensDeg));
        return Math.signum(n) * Math.pow(Math.abs(n), 1.20) * 0.5;
    }

    static double clamp01(double v) { return Math.max(0, Math.min(1, v)); }

    /**
     * Base-pose yaw/pitch degrees -> normalized laser target.
     *
     * Horizontal gain is deliberately much higher than vertical:
     * at the default sensitivity (24), yaw reaches a screen edge at
     * 13.2 degrees while pitch keeps the proven 18-degree course.
     * The previous 24-degree yaw course made sideways aiming feel
     * like it needed a whole-arm turn even though the quaternion
     * yaw itself was exact and leak-free. Pitch mapping is
     * unchanged from v4.8.
     */
    static double[] laserTarget(double yawDeg, double pitchDeg,
                                double sens, int invX, int invY) {
        double[] dz = dead2d(yawDeg, pitchDeg, 0.18, 0.35);
        double normX = snap(clamp01(
                0.5 + invX * curve(dz[0], sens * 0.55)));
        double normY = snap(clamp01(
                0.5 + invY * curve(dz[1], sens * 0.75)));
        return new double[]{normX, normY};
    }

    /** Light magnetic snapping (AirTV): pull to center/grid only
     *  when already very close, so it steadies icons without
     *  fighting deliberate movement. */
    static double snap(double v) {
        double[] targets = {0.0, 0.25, 0.5, 0.75, 1.0};
        for (double t : targets) if (Math.abs(v - t) < 0.008) return t;
        return v;
    }

    /**
     * Fine mode (hold the red button): slow, detailed aiming
     * around the anchor target where the hold started. A 5-degree
     * wrist turn moves only ~3.6% of the screen (~37 px on the
     * HY320) instead of the normal mode's ~15%, so small targets
     * can be hit without overshoot. Release returns to normal
     * aiming with an offset, never a jump.
     */
    static double[] fineTarget(double anchorX, double anchorY,
                               double deltaYawDeg, double deltaPitchDeg,
                               int invX, int invY) {
        double[] dz = dead2d(deltaYawDeg, deltaPitchDeg, 0.08, 0.08);
        double normX = clamp01(anchorX + invX * curve(dz[0], 45));
        double normY = clamp01(anchorY + invY * curve(dz[1], 45));
        return new double[]{normX, normY};
    }

    /**
     * Absolute corner calibration (Point-bang adapted, no ARCore):
     * the user points at the four projection corners; each corner is
     * stored as yaw/pitch degrees relative to the center pose.
     * Current yaw/pitch maps to absolute normalized screen position
     * by inverse bilinear interpolation over the corner quad, so
     * pointing at a corner lands on that corner regardless of
     * posture, distance or keystone inset.
     */
    static final class CornerCalibration {
        // TL, TR, BR, BL as {yawDeg, pitchDeg}
        final double[][] c;
        CornerCalibration(double[][] corners) { c = corners; }
        boolean valid() {
            if (c == null || c.length != 4) return false;
            double w = Math.abs(c[1][0] - c[0][0]);
            double h = Math.abs(c[3][1] - c[0][1]);
            return w > 4 && h > 3;
        }
        private double[] bilinear(double u, double v) {
            double x = (1-u)*(1-v)*c[0][0] + u*(1-v)*c[1][0]
                    + u*v*c[2][0] + (1-u)*v*c[3][0];
            double y = (1-u)*(1-v)*c[0][1] + u*(1-v)*c[1][1]
                    + u*v*c[2][1] + (1-u)*v*c[3][1];
            return new double[]{x, y};
        }
        /** yaw/pitch -> {normX, normY} clamped, Newton inverse. */
        double[] map(double yaw, double pitch) {
            double u = 0.5, v = 0.5;
            for (int i = 0; i < 24; i++) {
                double[] p = bilinear(u, v);
                double ex = yaw - p[0], ey = pitch - p[1];
                if (Math.hypot(ex, ey) < 1e-7) break;
                double e = 1e-4;
                double[] pu = bilinear(u + e, v);
                double[] pv = bilinear(u, v + e);
                double j00 = (pu[0]-p[0])/e, j10 = (pu[1]-p[1])/e;
                double j01 = (pv[0]-p[0])/e, j11 = (pv[1]-p[1])/e;
                double det = j00*j11 - j01*j10;
                if (Math.abs(det) < 1e-9) break;
                u += ( ex*j11 - ey*j01) / det;
                v += (-ex*j10 + ey*j00) / det;
                u = Math.max(-0.25, Math.min(1.25, u));
                v = Math.max(-0.25, Math.min(1.25, v));
            }
            return new double[]{clamp01(u), clamp01(v)};
        }
    }

    /** One Euro filter. v4.8: cutoff/beta maiores = suaviza o
     *  jitter parado sem o delay do filtro antigo ao mover. */
    static final class OneEuro {
        private boolean init;
        private double fx, fy, prx, pry, fdx, fdy;
        private long tMs;
        void reset() { init = false; fdx = fdy = 0; }
        private static double lowAlpha(double cutoff, double dt) {
            double tau = 1.0 / (2.0 * Math.PI * cutoff);
            return 1.0 / (1.0 + tau / Math.max(dt, 0.001));
        }
        /** smooth is the 0..90 slider; returns filtered {x, y} degrees. */
        double[] filter(double x, double y, long nowMs, double smooth) {
            if (!init) {
                fx = prx = x; fy = pry = y; fdx = fdy = 0;
                tMs = nowMs; init = true;
                return new double[]{fx, fy};
            }
            double dt = (nowMs - tMs) / 1000.0;
            tMs = nowMs;
            if (!(dt > 0) || dt > 0.25) {
                fx = prx = x; fy = pry = y; fdx = fdy = 0;
                return new double[]{fx, fy};
            }
            dt = Math.max(dt, 0.004);
            double da = lowAlpha(6.0, dt);
            fdx += da * ((x - prx) / dt - fdx);
            fdy += da * ((y - pry) / dt - fdy);
            prx = x; pry = y;
            double minCutoff = 14.0 - smooth * 0.08;
            double beta = 0.90;
            fx += lowAlpha(minCutoff + beta * Math.abs(fdx), dt) * (x - fx);
            fy += lowAlpha(minCutoff + beta * Math.abs(fdy), dt) * (y - fy);
            return new double[]{fx, fy};
        }
    }

    /**
     * Absolute normalized target -> relative HID deltas in pixels,
     * with subpixel remainder so slow movement is not lost to
     * integer rounding. The caller sends each returned delta as one
     * or more HID reports clamped to [-127, 127].
     */
    static final class DeltaAccumulator {
        private final double widthPx, heightPx;
        private double sentX, sentY; // absolute px already emitted
        DeltaAccumulator(double widthPx, double heightPx) {
            this.widthPx = widthPx;
            this.heightPx = heightPx;
            recenter();
        }
        void recenter() { sentX = widthPx / 2.0; sentY = heightPx / 2.0; }
        /** Adopt a normalized position as already emitted, so
         *  toggling the laser on at the current pose does not
         *  emit a jump from wherever the pointer froze. */
        void syncTo(double normX, double normY) {
            sentX = clamp01(normX) * (widthPx - 1);
            sentY = clamp01(normY) * (heightPx - 1);
        }
        /** Returns integer {dx, dy} to emit now (may be {0,0}). */
        int[] deltaTo(double normX, double normY) {
            double targetX = clamp01(normX) * (widthPx - 1);
            double targetY = clamp01(normY) * (heightPx - 1);
            int dx = (int) Math.round(targetX - sentX);
            int dy = (int) Math.round(targetY - sentY);
            sentX += dx;
            sentY += dy;
            return new int[]{dx, dy};
        }
        double sentX() { return sentX; }
        double sentY() { return sentY; }
    }
}
