package com.collect.platform.cdp.driver;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** 限流退避冷却：第 n 次翻倍、达到每日上限后暂停到次日。 */
class CdpScrollDriverBackoffTest {

    @Test
    void cooldownDoublesPerHit() {
        CdpDriverProperties props = new CdpDriverProperties();
        props.setBlockBackoffStartMs(15 * 60_000L);
        props.setBlockBackoffMaxMs(120 * 60_000L);
        props.setBlockMaxPerDay(0);
        long now = System.currentTimeMillis();
        long first = CdpScrollDriver.blockCooldownMs(1, props, now);
        long second = CdpScrollDriver.blockCooldownMs(2, props, now);
        long capped = CdpScrollDriver.blockCooldownMs(9, props, now);
        assertTrue(first >= 15 * 60_000L && first <= 16 * 60_000L, "first=" + first);
        assertTrue(second >= 30 * 60_000L && second <= 31 * 60_000L, "second=" + second);
        assertTrue(capped <= 121 * 60_000L, "capped=" + capped);
    }

    @Test
    void maxPerDayPausesUntilNextDay() {
        CdpDriverProperties props = new CdpDriverProperties();
        props.setBlockMaxPerDay(3);
        long now = System.currentTimeMillis();
        long cooldown = CdpScrollDriver.blockCooldownMs(3, props, now);
        java.time.ZoneId zone = java.time.ZoneId.of("Asia/Shanghai");
        java.time.LocalDate today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        long nextDay = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
        long untilNextDay = Math.max(60_000L, nextDay - now);
        // 至少到次日零点，最多再叠 30 分钟随机余量
        assertTrue(cooldown >= untilNextDay, "cooldown=" + cooldown + " untilNextDay=" + untilNextDay);
        assertTrue(cooldown <= untilNextDay + 30 * 60_000L, "cooldown=" + cooldown);
    }
}
