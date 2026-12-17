package com.collect.platform.cdp.driver;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 拟人鼠标：合成移动轨迹（三次贝塞尔弧线 + minimum jerk 进度 + AR(1) 抖动 +
 * 对数正态时长 + 偶发微停顿）和落点抖动。
 *
 * <p>轨迹来源做成 {@link TrajectorySource} 接口：默认用内置合成实现；以后接入真人轨迹
 * 学习模型时，换一个实现注入即可，调用方不用动。</p>
 */
public final class HumanMouse {

    /** 一步轨迹点：视口坐标 + 与上一步的间隔毫秒。 */
    public record Step(double x, double y, long dtMs) {
    }

    /** 轨迹来源：默认合成；将来接学习模型时换实现。 */
    public interface TrajectorySource {
        List<Step> planMove(double sx, double sy, double ex, double ey, double jitter, Random rng);
    }

    /** 抖动强度 0-100 映射为倍率：55 ≈ 1.0，0 ≈ 0.25，100 ≈ 1.6。 */
    public static double jitterFactor(int percent) {
        int p = Math.max(0, Math.min(100, percent));
        return 0.25 + p / 100.0 * 1.35;
    }

    private final TrajectorySource source;
    private final Random rng;

    public HumanMouse() {
        this(new SyntheticTrajectory(), new Random());
    }

    public HumanMouse(TrajectorySource source, Random rng) {
        this.source = source;
        this.rng = rng;
    }

    public List<Step> planMove(double sx, double sy, double ex, double ey, double jitter) {
        return source.planMove(sx, sy, ex, ey, jitter, rng);
    }

    /** 落点抖动：在目标附近 ±2px 内按高斯随机偏移，避免每次点同一个像素。 */
    public double[] clickPoint(double x, double y, double jitter) {
        double radius = Math.min(2.2, 1.1 * jitter);
        double dx = clamp(rng.nextGaussian() * 0.7 * radius, -radius * 1.4, radius * 1.4);
        double dy = clamp(rng.nextGaussian() * 0.7 * radius, -radius * 1.4, radius * 1.4);
        return new double[]{x + dx, y + dy};
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** 内置合成轨迹：没有学习数据时用。 */
    public static final class SyntheticTrajectory implements TrajectorySource {
        @Override
        public List<Step> planMove(double sx, double sy, double ex, double ey, double jitter, Random rng) {
            double jf = Math.max(0.15, Math.min(2.2, jitter));
            double dx = ex - sx;
            double dy = ey - sy;
            double dist = Math.hypot(dx, dy);
            List<Step> out = new ArrayList<>();
            if (dist < 2.0) {
                double dt = (0.025 + rng.nextDouble() * 0.035) * Math.max(0.6, jf);
                out.add(new Step(ex, ey, Math.max(4, Math.round(dt * 1000))));
                return out;
            }
            int n = 24 + rng.nextInt(13);
            double ux = dx / dist, uy = dy / dist;
            double vx = -uy, vy = ux;
            double arc = (rng.nextDouble() * 2 - 1) * Math.min(0.14 * dist, 130.0) * (0.35 + 0.65 * jf);
            double swing = (rng.nextDouble() * 2 - 1) * 0.025 * dist * jf;
            double sigma = 0.55 + 0.65 * Math.min(jf, 1.6);
            double[] noiseX = ar1(rng, n, sigma, 0.5);
            double[] noiseY = ar1(rng, n, sigma, 0.5);
            double[] xs = new double[n];
            double[] ys = new double[n];
            for (int i = 0; i < n; i++) {
                double u = i / (double) (n - 1);
                double progress = 10 * Math.pow(u, 3) - 15 * Math.pow(u, 4) + 6 * Math.pow(u, 5);
                double lateral = arc * Math.sin(Math.PI * u) + swing * Math.sin(2 * Math.PI * u);
                double baseX = sx + dx * progress + vx * lateral;
                double baseY = sy + dy * progress + vy * lateral;
                double window = Math.sin(Math.PI * u);
                xs[i] = baseX + noiseX[i] * window;
                ys[i] = baseY + noiseY[i] * window;
            }
            xs[0] = sx;
            ys[0] = sy;
            xs[n - 1] = ex;
            ys[n - 1] = ey;
            double baseDur = 0.26 + 0.18 * Math.log1p(dist / 80.0);
            double duration = baseDur * Math.exp(rng.nextGaussian() * 0.20 * (0.5 + 0.5 * jf));
            duration = Math.max(0.18, Math.min(3.2, duration));
            double[] gaps = new double[n - 1];
            for (int i = 0; i < n - 1; i++) {
                gaps[i] = duration / (n - 1) * (0.82 + rng.nextDouble() * 0.36);
            }
            // 长距离偶尔中途微停顿
            if (dist > 160.0 && rng.nextDouble() < 0.22 * Math.min(jf, 1.6)) {
                int p = 5 + rng.nextInt(n - 10);
                gaps[p] += 0.05 + rng.nextDouble() * 0.13;
            }
            double[] cum = new double[n];
            for (int i = 0; i < n - 1; i++) {
                cum[i + 1] = cum[i] + gaps[i];
            }
            double total = Math.max(1e-6, cum[n - 1]);
            // 按累计时间比例在形状数组上插值：起步/收尾慢、中段快
            for (int i = 1; i < n; i++) {
                double tt = cum[i] / total;
                double pos = tt * (n - 1);
                int k = (int) Math.floor(pos);
                double f = pos - k;
                double wx;
                double wy;
                if (k >= n - 1) {
                    wx = ex;
                    wy = ey;
                } else {
                    wx = xs[k] + (xs[k + 1] - xs[k]) * f;
                    wy = ys[k] + (ys[k + 1] - ys[k]) * f;
                }
                if (i == n - 1) {
                    wx = ex;
                    wy = ey;
                }
                out.add(new Step(wx, wy, Math.max(4, Math.round(gaps[i - 1] * 1000))));
            }
            return out;
        }

        private static double[] ar1(Random rng, int n, double sigma, double rho) {
            double[] out = new double[n];
            double epsSigma = sigma * Math.sqrt(Math.max(1e-6, 1 - rho * rho));
            out[0] = rng.nextGaussian() * sigma;
            for (int i = 1; i < n; i++) {
                out[i] = rho * out[i - 1] + rng.nextGaussian() * epsSigma;
            }
            return out;
        }
    }
}
