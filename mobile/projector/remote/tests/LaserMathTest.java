package com.thedrackjesus.jarvisremotehid;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * JVM tests for the companion pointer math. Run via companion/build.sh
 * (javac + java, no Android). Exits nonzero on the first failure.
 */
public class LaserMathTest {
    private static int checks;

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError("FAILED: " + what);
    }

    private static void near(double got, double want, double tol, String what) {
        check(Math.abs(got - want) <= tol,
                what + " got=" + got + " want=" + want + " tol=" + tol);
    }

    /** Calibration pose from world-frame Euler-ish rotations. */
    private static LaserMath.Quat pose(double heading, double pitch, double roll) {
        LaserMath.Quat q = LaserMath.Quat.axisAngle(0, 0, 1, heading);
        q = LaserMath.Quat.axisAngle(1, 0, 0, pitch).mul(q);
        q = LaserMath.Quat.axisAngle(0, 1, 0, roll).mul(q);
        return q;
    }

    public static void main(String[] args) {
        double[][] poses = {
                {0, 0, 0}, {40, -30, 10}, {-120, 45, -25},
                {170, -60, 35}, {90, 80, 0}, {-45, -85, 15}, {10, 20, -40},
        };
        double maxYawCoupling = 0, maxPitchCoupling = 0;
        for (double[] p : poses) {
            LaserMath.Quat q0 = pose(p[0], p[1], p[2]);
            LaserMath.Calibration cal = new LaserMath.Calibration(q0);
            for (double yaw : new double[]{-20, 20}) {
                // Pure world yaw: rotate about world z. Yaw right on
                // screen is counterclockwise seen from above negated:
                // yawPitch reports -wz, so apply -yaw about z.
                LaserMath.Quat q = LaserMath.Quat.axisAngle(0, 0, 1, -yaw).mul(q0);
                double[] yp = LaserMath.yawPitch(cal, q);
                near(yp[0], yaw, 0.01, "yaw pure " + yaw);
                maxYawCoupling = Math.max(maxYawCoupling, Math.abs(yp[1]));
                check(Math.abs(yp[1]) < 0.01,
                        "yaw leaks into pitch: " + yp[1]);
            }
            for (double pitch : new double[]{-15, 15}) {
                // Pure pitch about the calibration right axis.
                LaserMath.Quat q = LaserMath.Quat.axisAngle(
                        cal.rightX, cal.rightY, cal.rightZ, -pitch).mul(q0);
                double[] yp = LaserMath.yawPitch(cal, q);
                near(yp[1], pitch, 0.01, "pitch pure " + pitch);
                maxPitchCoupling = Math.max(maxPitchCoupling, Math.abs(yp[0]));
                check(Math.abs(yp[0]) < 0.01,
                        "pitch leaks into yaw: " + yp[0]);
            }
        }
        System.out.printf("coupling: yaw->pitch max %.4f deg, pitch->yaw max %.4f deg%n",
                maxYawCoupling, maxPitchCoupling);

        // Calibration medoid shrugs off one wild sample.
        List<LaserMath.Quat> samples = new ArrayList<>();
        LaserMath.Quat base = pose(30, -20, 5);
        for (int i = 0; i < 17; i++) samples.add(base);
        samples.add(pose(-150, 70, 60));
        LaserMath.Calibration cal = LaserMath.Calibration.fromSamples(samples);
        double[] yp = LaserMath.yawPitch(cal, base);
        near(yp[0], 0, 0.01, "medoid yaw");
        near(yp[1], 0, 0.01, "medoid pitch");

        // Absolute target -> relative deltas: full sweep sums exactly.
        LaserMath.DeltaAccumulator acc = new LaserMath.DeltaAccumulator(1024, 600);
        long sumX = 0, sumY = 0;
        int reports = 0;
        for (int i = 0; i <= 100; i++) {
            int[] d = acc.deltaTo(0.5 + 0.5 * i / 100.0, 0.5);
            sumX += d[0]; sumY += d[1];
            if (d[0] != 0 || d[1] != 0) reports++;
        }
        near(sumX, 511, 1, "sweep right sums to half width");
        near(sumY, 0, 0, "sweep right keeps y");
        System.out.println("sweep reports (100 steps): " + reports);

        // Subpixel: 0.2 px/step for 50 steps still moves ~10 px.
        LaserMath.DeltaAccumulator slow = new LaserMath.DeltaAccumulator(1024, 600);
        long slowSum = 0;
        for (int i = 1; i <= 50; i++) {
            slowSum += slow.deltaTo(0.5 + i * 0.2 / 1023.0, 0.5)[0];
        }
        near(slowSum, 10, 1, "subpixel slow movement preserved");

        // Jitter: noisy still hand, filtered target stays put.
        Random rnd = new Random(42);
        LaserMath.OneEuro euro = new LaserMath.OneEuro();
        double sumSq = 0;
        int n = 0;
        for (int i = 0; i < 600; i++) {
            double nx = rnd.nextGaussian() * 0.05;
            double ny = rnd.nextGaussian() * 0.05;
            double[] f = euro.filter(nx, ny, i * 8L, 55);
            double tx = 0.5 + LaserMath.curve(LaserMath.dead(f[0]), 28);
            double ty = 0.5 + LaserMath.curve(LaserMath.dead(f[1]), 28);
            if (i > 100) {
                sumSq += Math.pow((tx - 0.5) * 1023, 2)
                        + Math.pow((ty - 0.5) * 599, 2);
                n++;
            }
        }
        double jitterRmsPx = Math.sqrt(sumSq / n);
        System.out.printf("still jitter RMS: %.4f px%n", jitterRmsPx);
        check(jitterRmsPx < 0.5, "jitter too high: " + jitterRmsPx);

        // Report rate: 8 ms cap over a 1 s fast sweep = <=125 reports.
        LaserMath.DeltaAccumulator fast = new LaserMath.DeltaAccumulator(1024, 600);
        int queued = 0, sent = 0;
        long lastSend = -8;
        for (int ms = 0; ms <= 1000; ms += 5) { // 200 Hz sensor
            int[] d = fast.deltaTo(ms / 1000.0, 0.5);
            queued += d[0];
            if (ms - lastSend >= 8 && queued != 0) {
                sent++;
                queued = 0;
                lastSend = ms;
            }
        }
        System.out.println("reports in 1s sweep at 8ms cap: " + sent);
        check(sent <= 125, "report cap exceeded: " + sent);
        check(sent >= 100, "report rate too low: " + sent);

        // Radial dead-zone: still offsets shrink, diagonal direction kept.
        double[] dzStill = LaserMath.dead2d(0.1, 0.1);
        check(Math.hypot(dzStill[0], dzStill[1]) < 0.05, "dead2d still");
        double[] dzDiag = LaserMath.dead2d(10, 10);
        near(dzDiag[0], dzDiag[1], 0.001, "dead2d diagonal direction");
        check(dzDiag[0] > 9.5, "dead2d large move preserved");
        // Calibration spread: steady vs moving hand.
        List<LaserMath.Quat> steady = new ArrayList<>();
        for (int i = 0; i < 30; i++) steady.add(base);
        check(LaserMath.calibrationSpreadDeg(steady) < 0.1, "spread steady");
        List<LaserMath.Quat> moving = new ArrayList<>();
        for (int i = 0; i < 30; i++) moving.add(pose(30 + i, -20, 5));
        check(LaserMath.calibrationSpreadDeg(moving) > 2.5, "spread moving");
        // Less delay: OneEuro step response reaches 90% faster at smooth=35.
        LaserMath.OneEuro step = new LaserMath.OneEuro();
        step.filter(0, 0, 0, 35);
        double reached = 0; long t90 = -1;
        for (int i = 1; i <= 60; i++) {
            double[] f = step.filter(10, 0, i * 8L, 35);
            reached = f[0];
            if (t90 < 0 && reached >= 9) t90 = i * 8L;
        }
        System.out.println("one-euro step t90 smooth35: " + t90 + " ms");
        check(t90 > 0 && t90 <= 160, "step response too slow: " + t90);

        double[][] quad = {{-14,-9},{13,-10},{12,8},{-13,9}};
        LaserMath.CornerCalibration cc = new LaserMath.CornerCalibration(quad);
        check(cc.valid(), "corner quad valid");
        double[][] want = {{0,0},{1,0},{1,1},{0,1}};
        for (int i = 0; i < 4; i++) {
            double[] m = cc.map(quad[i][0], quad[i][1]);
            near(m[0], want[i][0], 0.01, "corner " + i + " x");
            near(m[1], want[i][1], 0.01, "corner " + i + " y");
        }
        double[] center = cc.map(-0.5, -0.5);
        near(center[0], 0.5, 0.03, "corner center x");
        near(center[1], 0.5, 0.03, "corner center y");
        double[] outside = cc.map(60, -60);
        near(outside[0], 1, 0.001, "outside clamps x");
        near(outside[1], 0, 0.001, "outside clamps y");
        check(!new LaserMath.CornerCalibration(
                new double[][]{{0,0},{1,0},{1,1},{0,1}}).valid(),
                "tiny quad rejected");
        near(LaserMath.snap(0.503), 0.5, 0.001, "snap center");
        near(LaserMath.snap(0.53), 0.53, 0.001, "snap leaves deliberate");
        System.out.println("ALL " + checks + " CHECKS PASSED");
    }
}
