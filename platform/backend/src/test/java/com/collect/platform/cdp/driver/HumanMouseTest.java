package com.collect.platform.cdp.driver;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 拟人鼠标轨迹生成：终点、时长、抖动范围、小距离退化。 */
class HumanMouseTest {

    @Test
    void planMoveEndsAtTargetAndTimingIsReasonable() {
        HumanMouse hm = new HumanMouse();
        long minTotal = Long.MAX_VALUE;
        long maxTotal = 0;
        double maxCurve = 0;
        for (int i = 0; i < 300; i++) {
            double sx = 120, sy = 80, ex = 820, ey = 560;
            List<HumanMouse.Step> steps = hm.planMove(sx, sy, ex, ey, 1.0);
            assertTrue(steps.size() >= 23 && steps.size() <= 36, "points " + steps.size());
            HumanMouse.Step last = steps.get(steps.size() - 1);
            assertEquals(ex, last.x(), 1e-6);
            assertEquals(ey, last.y(), 1e-6);
            long total = 0;
            for (HumanMouse.Step s : steps) {
                assertTrue(s.dtMs() >= 4, "dt too small: " + s.dtMs());
                total += s.dtMs();
            }
            assertTrue(total >= 150 && total <= 5000, "total " + total);
            minTotal = Math.min(minTotal, total);
            maxTotal = Math.max(maxTotal, total);
            double dx = ex - sx, dy = ey - sy;
            double len = Math.hypot(dx, dy);
            for (HumanMouse.Step s : steps) {
                double dev = Math.abs((s.x() - sx) * dy - (s.y() - sy) * dx) / len;
                maxCurve = Math.max(maxCurve, dev);
            }
        }
        assertTrue(maxCurve > 3.0, "trajectory should deviate from straight line, max " + maxCurve);
        assertTrue(maxTotal > minTotal, "duration should vary");
    }

    @Test
    void shortMoveFallsBackToSingleStep() {
        HumanMouse hm = new HumanMouse();
        List<HumanMouse.Step> steps = hm.planMove(10, 10, 11, 11, 1.0);
        assertEquals(1, steps.size());
        assertEquals(11, steps.get(0).x(), 1e-6);
        assertEquals(11, steps.get(0).y(), 1e-6);
        assertTrue(steps.get(0).dtMs() >= 4);
    }

    @Test
    void clickPointJitterStaysNearTarget() {
        HumanMouse hm = new HumanMouse();
        for (int i = 0; i < 500; i++) {
            double[] p = hm.clickPoint(500, 300, 1.0);
            assertTrue(Math.abs(p[0] - 500) <= 3.1, "dx " + (p[0] - 500));
            assertTrue(Math.abs(p[1] - 300) <= 3.1, "dy " + (p[1] - 300));
        }
    }

    @Test
    void jitterFactorMapping() {
        assertEquals(1.0, HumanMouse.jitterFactor(55), 0.01);
        assertEquals(0.25, HumanMouse.jitterFactor(0), 0.01);
        assertEquals(1.6, HumanMouse.jitterFactor(100), 0.01);
    }
}
