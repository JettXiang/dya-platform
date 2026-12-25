package com.collect.platform.cdp;

import com.collect.platform.notify.NotificationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AccountBreakerServiceTest {

    private JdbcTemplate jdbc;
    private NotificationRepository notifications;
    private AccountBreakerService service;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        notifications = mock(NotificationRepository.class);
        service = new AccountBreakerService(jdbc, notifications);
    }

    @Test
    void trippedYesterdayLooksAtRealBlockedEventsInsteadOfBreakerRows() {
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq("PC-XJH"))).thenReturn(2);

        assertTrue(service.trippedYesterday("PC-XJH"));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForObject(sql.capture(), eq(Integer.class), eq("PC-XJH"));
        assertTrue(sql.getValue().contains("cdp_driver_events"));
        assertFalse(sql.getValue().contains("FROM account_breakers"));
    }

    @Test
    void trippedYesterdayRequiresReachingThreshold() {
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq("PC-XJH"))).thenReturn(1);
        assertFalse(service.trippedYesterday("PC-XJH"));

        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq("PC-XJH"))).thenReturn(3);
        assertTrue(service.trippedYesterday("PC-XJH"));
    }

    @Test
    void releaseRecoversBreakerAlert() {
        when(jdbc.update(contains("UPDATE account_breakers"), any(Object[].class))).thenReturn(1);

        service.release("PC-XJH");

        verify(notifications).recoverAlert("account_breaker:PC-XJH");
    }

    @Test
    void releaseWithoutActiveBreakerDoesNotTouchAlert() {
        when(jdbc.update(contains("UPDATE account_breakers"), any(Object[].class))).thenReturn(0);

        service.release("PC-XJH");

        verify(notifications, never()).recoverAlert(anyString());
    }
}
