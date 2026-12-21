package com.thedrackjesus.jarvislauncher;

/**
 * Pure critically damped cursor motion used by LaserCursor.
 *
 * Network packets only replace the newest target. The display position
 * is integrated on every display frame, with a filtered estimate of
 * target velocity as feed-forward. This removes the visible staircase
 * caused by applying 30 Hz absolute packets directly to an overlay,
 * without the overshoot of an under-damped spring.
 */
final class LaserMotion {
    private double displayX = 0.5;
    private double displayY = 0.5;
    private double targetX = 0.5;
    private double targetY = 0.5;
    private double velocityX;
    private double velocityY;
    private double targetVelocityX;
    private double targetVelocityY;
    private double omega = omegaForSmooth(55.0);
    private long lastTargetNs;
    private long lastFrameNs;
    private boolean settled = true;

    static double omegaForSmooth(double smooth) {
        double s = Math.max(0.0, Math.min(90.0, smooth));
        // Default 55 -> 53.3 rad/s (v4.23, was 39.3): stiffer spring
        // cuts display lag; feed-forward keeps ramp error bounded.
        return 78.0 - s * 0.45;
    }

    synchronized void snap(double x, double y, long nowNs) {
        displayX = targetX = clamp(x);
        displayY = targetY = clamp(y);
        velocityX = velocityY = 0.0;
        targetVelocityX = targetVelocityY = 0.0;
        lastTargetNs = nowNs;
        lastFrameNs = nowNs;
        settled = true;
    }

    synchronized void setTarget(double x, double y, double smooth, long nowNs) {
        double nx = clamp(x);
        double ny = clamp(y);
        omega = omegaForSmooth(smooth);
        if (lastTargetNs != 0L) {
            double dt = (nowNs - lastTargetNs) / 1_000_000_000.0;
            if (dt >= 0.004 && dt <= 0.250) {
                double rawVx = clampVelocity((nx - targetX) / dt);
                double rawVy = clampVelocity((ny - targetY) / dt);
                // About a 35 ms velocity-estimate time constant
                // (v4.23, was 80 ms): tracks a real sweep sooner.
                double alpha = dt / (dt + 0.035);
                targetVelocityX += (rawVx - targetVelocityX) * alpha;
                targetVelocityY += (rawVy - targetVelocityY) * alpha;
            } else if (dt > 0.250) {
                targetVelocityX = 0.0;
                targetVelocityY = 0.0;
            }
        }
        targetX = nx;
        targetY = ny;
        lastTargetNs = nowNs;
        settled = false;
    }

    /**
     * Advance to a display frame. Returns true while another frame is
     * needed. Substeps keep integration stable if a frame is late.
     */
    synchronized boolean step(long frameNs) {
        if (lastFrameNs == 0L) {
            lastFrameNs = frameNs;
            return !settled;
        }
        double dt = (frameNs - lastFrameNs) / 1_000_000_000.0;
        lastFrameNs = frameNs;
        if (dt <= 0.0) return !settled;
        dt = Math.min(dt, 0.050);

        // If packets stop, do not keep extrapolating their velocity.
        if (lastTargetNs != 0L
                && frameNs - lastTargetNs > 180_000_000L) {
            double decay = Math.exp(-dt / 0.060);
            targetVelocityX *= decay;
            targetVelocityY *= decay;
        }

        int substeps = Math.max(1, (int) Math.ceil(dt / 0.008));
        double h = dt / substeps;
        for (int i = 0; i < substeps; i++) {
            double ax = omega * omega * (targetX - displayX)
                    + 2.0 * omega * (targetVelocityX - velocityX);
            double ay = omega * omega * (targetY - displayY)
                    + 2.0 * omega * (targetVelocityY - velocityY);
            ax = clampAcceleration(ax);
            ay = clampAcceleration(ay);
            velocityX += ax * h;
            velocityY += ay * h;
            displayX = clamp(displayX + velocityX * h);
            displayY = clamp(displayY + velocityY * h);
            if (displayX == 0.0 || displayX == 1.0) velocityX = 0.0;
            if (displayY == 0.0 || displayY == 1.0) velocityY = 0.0;
        }

        double error = Math.hypot(targetX - displayX, targetY - displayY);
        double speed = Math.hypot(velocityX, velocityY);
        if (error < 0.00020 && speed < 0.0015) {
            displayX = targetX;
            displayY = targetY;
            velocityX = velocityY = 0.0;
            targetVelocityX = targetVelocityY = 0.0;
            settled = true;
            return false;
        }
        settled = false;
        return true;
    }

    synchronized double displayX() { return displayX; }
    synchronized double displayY() { return displayY; }
    synchronized double targetX() { return targetX; }
    synchronized double targetY() { return targetY; }
    synchronized boolean isSettled() { return settled; }

    private static double clamp(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0.5;
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static double clampVelocity(double v) {
        return Math.max(-3.0, Math.min(3.0, v));
    }

    private static double clampAcceleration(double v) {
        return Math.max(-160.0, Math.min(160.0, v));
    }
}
