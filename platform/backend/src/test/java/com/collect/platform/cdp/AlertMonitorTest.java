package com.collect.platform.cdp;

import com.collect.platform.notify.NotificationRepository;
import com.collect.platform.schedule.ScheduleService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.Field;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 告警文案带终端名：captcha / 通道离线 / 长时间无入库；以及终端离线按排班放行/跳过。 */
class AlertMonitorTest {

    private AlertMonitor monitor(CdpWebSocketHandler handler, NotificationRepository notifications) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), eq(Long.class))).thenReturn(List.of(1L));
        return new AlertMonitor(mock(CdpTerminalStore.class), handler, notifications, jdbc,
                mock(ScheduleService.class));
    }

    private Map<String, Object> snapshot(String terminal, String slot, String state) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("terminalId", terminal);
        m.put("slot", slot);
        m.put("state", state);
        m.put("message", "页面出现验证码或访问频率限制，已暂停下滑");
        m.put("startedAt", 0L);
        m.put("lastIngestAt", 0L);
        return m;
    }

    private String captureAlertBody(NotificationRepository notifications, String expectedTitle) {
        ArgumentCaptor<String> titleCap = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> bodyCap = ArgumentCaptor.forClass(String.class);
        verify(notifications).insert(anyLong(), anyString(), isNull(), eq("alert"),
                titleCap.capture(), bodyCap.capture(), anyInt());
        assertEquals(expectedTitle, titleCap.getValue());
        return bodyCap.getValue();
    }

    @Test
    void captchaAlertCarriesTerminalName() {
        CdpWebSocketHandler handler = mock(CdpWebSocketHandler.class);
        NotificationRepository notifications = mock(NotificationRepository.class);
        when(handler.driverSnapshots()).thenReturn(List.of(snapshot("PC-XJH", "search", "PAUSED_BLOCKED")));
        monitor(handler, notifications).checkDrivers();
        String body = captureAlertBody(notifications, "采集受限暂停");
        assertTrue(body.contains("终端 PC-XJH 槽位 search"), body);
    }

    @Test
    void noIngestAlertCarriesTerminalName() {
        CdpWebSocketHandler handler = mock(CdpWebSocketHandler.class);
        NotificationRepository notifications = mock(NotificationRepository.class);
        Map<String, Object> snap = snapshot("PC-XJH", "feed", "RUNNING");
        snap.put("startedAt", System.currentTimeMillis() - 31 * 60_000L);
        when(handler.driverSnapshots()).thenReturn(List.of(snap));
        monitor(handler, notifications).checkDrivers();
        String body = captureAlertBody(notifications, "长时间无入库");
        assertTrue(body.contains("终端 PC-XJH 槽位 feed"), body);
    }

    @Test
    void driverOfflineAlertCarriesTerminalName() throws Exception {
        CdpWebSocketHandler handler = mock(CdpWebSocketHandler.class);
        NotificationRepository notifications = mock(NotificationRepository.class);
        when(handler.driverSnapshots()).thenReturn(List.of(snapshot("PC-XJH", "search", "PAUSED_OFFLINE")));
        AlertMonitor m = monitor(handler, notifications);
        // 让「已离线时长」跨过 10 分钟阈值
        Field f = AlertMonitor.class.getDeclaredField("driverOfflineSince");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Long> since = (Map<String, Long>) f.get(m);
        since.put("PC-XJH:search", System.currentTimeMillis() - 11 * 60_000L);
        m.checkDrivers();
        String body = captureAlertBody(notifications, "采集通道离线");
        assertTrue(body.contains("终端 PC-XJH 槽位 search"), body);
    }

    /** 终端离线已超过 5 分钟，按当天有效排班（手动优先 + 周规则/节假日推导）决定是否告警。 */
    private AlertMonitor offlineMonitor(NotificationRepository notifications, String effectiveStatus) throws Exception {
        CdpTerminalStore terminals = mock(CdpTerminalStore.class);
        CdpWebSocketHandler handler = mock(CdpWebSocketHandler.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ScheduleService schedules = mock(ScheduleService.class);
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("code", "PC-XJH");
        t.put("owner_code", "INTERN01XJH");
        when(terminals.list()).thenReturn(List.of(t));
        when(terminals.probe(t)).thenReturn(Map.of("online", false));
        when(schedules.effectiveStatusByUserCode(eq("INTERN01XJH"), any(LocalDate.class)))
                .thenReturn(effectiveStatus);
        AlertMonitor m = new AlertMonitor(terminals, handler, notifications, jdbc, schedules);
        Field f = AlertMonitor.class.getDeclaredField("terminalOfflineSince");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Long> since = (Map<String, Long>) f.get(m);
        since.put("PC-XJH", System.currentTimeMillis() - 6 * 60_000L);
        return m;
    }

    @Test
    void terminalOfflineRaisedWhenOwnerScheduledWork() throws Exception {
        NotificationRepository notifications = mock(NotificationRepository.class);
        offlineMonitor(notifications, "work").probeTerminals();
        String body = captureAlertBody(notifications, "终端离线");
        assertTrue(body.contains("PC-XJH"), body);
    }

    @Test
    void terminalOfflineSkippedWhenOwnerOnLeaveOrVacation() throws Exception {
        for (String status : List.of("leave", "vacation")) {
            NotificationRepository notifications = mock(NotificationRepository.class);
            offlineMonitor(notifications, status).probeTerminals();
            verifyNoInteractions(notifications);
        }
    }

    @Test
    void terminalOfflineSkippedWhenOwnerNotScheduled() throws Exception {
        NotificationRepository notifications = mock(NotificationRepository.class);
        offlineMonitor(notifications, null).probeTerminals();
        verifyNoInteractions(notifications);
    }
}
